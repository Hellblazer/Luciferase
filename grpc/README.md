# gRPC Module

**Last Updated**: 2026-12-20
**Status**: Active
**Owner**: Project maintainers

Protocol Buffer definitions and gRPC service contracts for distributed spatial-index coordination: ghost-layer exchange, bubble migration, committee voting, and balance coordination. It also holds the message schema of the VoN socket wire (`von.proto`), which has no gRPC service. The module holds only `.proto` sources. Java classes are generated at build time by `protobuf-maven-plugin`.

## Files

Under `grpc/src/main/proto/lucien/` (counts as of 2026-12-16; `von.proto` added 2026-12-20):

| File | Package | Messages | Services |
|------|---------|----------|----------|
| `ghost.proto` | `lucien.ghost` | 15 (plus the `GhostType` enum) | `GhostExchange` |
| `migration.proto` | `lucien.migration` | 10 | `BubbleMigrationService` |
| `committee.proto` | `lucien.committee` | 3 | `CommitteeService` |
| `balance.proto` | `lucien.balance` | 8 | `BalanceCoordinator` |
| `von.proto` | `lucien.von` | 8 | none |

Each file sets its own Java package with `option java_package`:

- `ghost.proto`: `com.hellblazer.luciferase.lucien.forest.ghost.proto`
- `migration.proto`: `com.hellblazer.luciferase.lucien.distributed.migration.proto`
- `committee.proto`: `com.hellblazer.luciferase.simulation.consensus.committee.proto`
- `balance.proto`: `com.hellblazer.luciferase.lucien.balancing.proto`
- `von.proto`: `com.hellblazer.luciferase.lucien.von.proto`

## Ghost layer (`ghost.proto`)

### Messages

- `Point3f`: position (x, y, z)
- `EntityBounds`: bounding box
- `SpatialKey`: `type_id` string plus `payload` bytes. It is a generic envelope, not a oneof over the key types.
- `MortonKey`: `morton_code` (uint64) and `level`
- `TetreeKey`: `low`, `high` (uint64) and `level`
- `GhostElement`: one ghost entity, with spatial key, entity id, serialized content, position, bounds, owner rank, tree id, timestamp, level, and a refinement flag
- `GhostBatch`: repeated `GhostElement` with source rank, source tree id, and timestamp
- `GhostRequest`: requester rank and tree id, a `GhostType`, and boundary keys (`SpatialKey`)
- `GhostUpdate`: a oneof of insert, update, or remove
- `GhostRemoval`: entity id and source tree id
- `GhostAck`: entity id, success flag, error message
- `SyncRequest` and `SyncResponse`: sync since a timestamp; the response holds batches, sync time, and total element count
- `StatsRequest` and `StatsResponse`

`GhostType` values: `NONE` (0), `FACES` (1), `EDGES` (2), `VERTICES` (3). Higher values give more complete coverage and cost more memory and network.

### Service

```protobuf
service GhostExchange {
    rpc RequestGhosts(GhostRequest) returns (GhostBatch);
    rpc StreamGhostUpdates(stream GhostUpdate) returns (stream GhostAck);
    rpc SyncGhosts(SyncRequest) returns (SyncResponse);
    rpc GetGhostStats(StatsRequest) returns (StatsResponse);
}
```

Generated names: `GhostExchangeGrpc` (stub and `GhostExchangeImplBase`).

### Client example

```java
import com.hellblazer.luciferase.lucien.forest.ghost.proto.*;
import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;

ManagedChannel channel = ManagedChannelBuilder
    .forAddress("remote-host", 50051)
    .usePlaintext()    // use TLS in any real deployment; see GrpcCredentialFactory in common
    .build();

var stub = GhostExchangeGrpc.newBlockingStub(channel);

var request = GhostRequest.newBuilder()
    .setRequesterRank(0)
    .setRequesterTreeId(12345L)
    .setGhostType(GhostType.FACES)
    .addBoundaryKeys(SpatialKey.newBuilder()
        .setTypeId("morton")
        .setPayload(ByteString.copyFrom(mortonKeyBytes))  // encode the key yourself; see below
        .build())
    .build();

GhostBatch batch = stub.requestGhosts(request);
for (GhostElement ghost : batch.getElementsList()) {
    System.out.println("Ghost entity: " + ghost.getEntityId());
}
```

`SpatialKey` carries its key as bytes, so `MortonKey` and `TetreeKey` are separate messages that the caller serializes into the payload. Check the lucien side for how the payload is encoded before relying on a format.

`mortonKeyBytes` is a `byte[]` you build. The message shape is fixed by `ghost.proto`; the byte encoding of the payload is not defined in this module.

### Server side

`GhostExchangeServiceImpl` in the `lucien-distributed` module (`lucien-distributed/src/main/java/com/hellblazer/luciferase/lucien/forest/ghost/grpc/`) extends `GhostExchangeGrpc.GhostExchangeImplBase`. It takes a `GhostLayerProvider`, which returns the local ghost layer for a tree ID. The `GhostLayer` class in `lucien` (`lucien/src/main/java/com/hellblazer/luciferase/lucien/forest/ghost/GhostLayer.java`) is the ghost store behind that provider. The client side is `GhostServiceClient` and `GrpcGhostChannel`, in the same package.

## VoN socket wire (`von.proto`)

`von.proto` (package `lucien.von`, Java package `com.hellblazer.luciferase.lucien.von.proto`) is the wire format of the VoN socket transport in `simulation` (RDR-004 Direction B, Luciferase-irh). It defines messages only and no service; the socket is not gRPC. A frame is a 4-byte big-endian length (1 to 262144) followed by one serialized `VonEnvelope`, read and written by `simulation/src/main/java/com/hellblazer/luciferase/simulation/von/transport/VonWire.java`.

- `VonEnvelope`: a `oneof body` with one member, `VonMessage`.
- `VonMessage`: the `TransportVonMessage` record. `type` selects which of the other fields are meaningful.
- `VonGhostList`, `VonNeighborList`: repeated `VonGhostData` and `VonNeighborInfo`, each limited to 1024 entries per frame.
- `VonGhostData`: a ghost entity (the position and velocity are `lucien.ghost.Point3f`, imported from `ghost.proto`).
- `VonBubbleBounds`: a bubble's tetree bounds (level, key bits, and RDG min and max).
- `VonMigrationMessage`: the two-phase migration messages flattened to scalars.

The schema is closed: no `Any`, no bytes holding a serialized object. A frame is accepted only through `VonWireConverter`, which validates the ids, numbers, lists and bounds that `MessageConverter.fromTransport` reads and caps each free string value (`VonWireConverter.MAX_CONTENT_CHARS`, `MAX_REASON_CHARS`, `MAX_MESSAGE_TEXT_CHARS`, and `MAX_ID_CHARS` for id-like strings). The socket has no peer authentication or transport security (Luciferase-ah3 tracks that), so it accepts loopback addresses only.

## Other services

Each service is defined in this module and implemented in one of the modules below.

- `BubbleMigrationService` (`migration.proto`, Java package `com.hellblazer.luciferase.lucien.distributed.migration.proto`): entity migration, view-synchrony acks, deferred updates, streaming migration events, and a health check. The server is the private `BubbleMigrationServiceImpl` inside `GrpcBubbleNetworkChannel` in the `simulation` module (`simulation/src/main/java/com/hellblazer/luciferase/simulation/distributed/network/GrpcBubbleNetworkChannel.java`), which also creates the client stubs.
- `CommitteeService` (`committee.proto`, Java package `com.hellblazer.luciferase.simulation.consensus.committee.proto`): proposals, votes, and quorum queries. Implemented by `CommitteeServiceImpl` in `simulation` (`simulation/src/main/java/com/hellblazer/luciferase/simulation/consensus/committee/CommitteeServiceImpl.java`).
- `BalanceCoordinator` (`balance.proto`, Java package `com.hellblazer.luciferase.lucien.balancing.proto`): refinement requests, balance coordination, statistics, and violation exchange. The server is `BalanceCoordinatorServer`, the client is `BalanceCoordinatorClient`, and `GrpcBalanceExchange` wraps the client. All three are in `lucien-distributed` (`lucien-distributed/src/main/java/com/hellblazer/luciferase/lucien/balancing/grpc/`).

The `lucien` module contains no gRPC service implementations.

## Build

```bash
mvn compile -pl grpc      # runs protobuf generation and compiles
mvn test -pl grpc
```

Generated sources are under `grpc/target/generated-sources/protobuf/`.

## Dependencies

From `grpc/pom.xml`: `grpc-protobuf`, `grpc-stub`, and `annotations-api`. `protobuf-maven-plugin` and `build-helper-maven-plugin` run the generation.

## Not in this module

`RemoteGhostProvider` and `GhostLayerSynchronizer` do not exist in the repository (checked 2026-12-16). For the current ghost-layer wiring, see `lucien/doc/GHOST_API.md`.

## License

AGPL-3.0. See the root `LICENSE` file.
