# Ghost API

**Last Updated**: 2026-12-25
**Status**: Current
**Owner**: Project Maintainers

A ghost layer holds copies of elements that sit on the boundary of a neighboring partition, so that queries near a partition
edge can see entities owned elsewhere. The local classes are in `lucien/src/main/java/.../lucien/forest/ghost`. The gRPC
transport and its client are in the `lucien-distributed` module, under `forest/ghost/grpc`.

## Classes

| Class | Module | Role |
| ----- | ------ | ---- |
| `GhostLayer<Key, ID, Content>` | lucien | Stores ghost elements and remote elements, indexed by spatial key and by remote rank |
| `GhostElement` | lucien | One ghost: spatial key, entity ID, content, owner rank |
| `GhostType` | lucien | Which boundary elements to copy: `NONE`, `FACES`, `EDGES`, `VERTICES` |
| `GhostAlgorithm` | lucien | How to choose ghosts: `MINIMAL`, `DEEP_COVERAGE`, `AGGRESSIVE`, `ADAPTIVE` |
| `GhostCoordinator` | lucien | Creates and updates the ghost layer for one index |
| `DistributedGhostManager` | lucien | Keeps ghost layers in sync with other processes |
| `GhostChannel`, `GhostExchange` | lucien | Transport abstraction used by the distributed manager |
| `ServiceDiscovery` | lucien | Maps a process rank to its endpoint |
| `ContentSerializer` | lucien | Converts content to bytes for transfer |
| `GhostCommunicationManager` | lucien-distributed | gRPC server and client for ghost requests and syncs |
| `SimpleServiceDiscovery` | lucien-distributed | A `ServiceDiscovery` implementation |

## Single-process ghost layer

`GhostCoordinator` builds the local layer. It is constructed from a `SpatialIndexCore`, a `KnnProvider` and the index facade.

```java
coordinator.setGhostType(GhostType.FACES);
coordinator.setGhostCreationAlgorithm(GhostAlgorithm.MINIMAL);
coordinator.createGhostLayer();
coordinator.updateGhostLayer();

GhostLayer<MortonKey, LongEntityID, String> layer = coordinator.getGhostLayer();
List<LongEntityID> withGhosts = coordinator.findEntitiesIncludingGhosts(key);
```

`triggerGhostUpdateAfterBulkInsert()` and `triggerGhostUpdateAfterAdaptation()` rebuild the layer after those operations.

`GhostLayer` is filled by hand or by the coordinator:

```java
var layer = new GhostLayer<MortonKey, LongEntityID, String>(GhostType.FACES);
layer.addGhostElement(element);
layer.removeGhostElementsAt(key);
layer.getGhostElementsInRange(fromKey, toKey);
layer.getRemoteRanks();
```

## Distributed ghost layer

`DistributedGhostManager` holds the sync logic. Its constructor takes a `SpatialIndex`, a `GhostChannel` and a
`GhostBoundaryDetector`. `initialize(ServiceDiscovery)` is the setup call that connects it to the other ranks.

```java
manager.initialize(serviceDiscovery);
manager.createDistributedGhostLayer();
manager.synchronizeWithAllProcesses();       // or synchronizeWithProcess(rank)
manager.setAutoSyncEnabled(true);
manager.setSyncInterval(1000);               // milliseconds
manager.shutdown();
```

A synchronization waits 30 seconds by default (`setSyncTimeout`, or a `Duration` passed to a synchronize method) and
cancels the flushes still out. `synchronizeWithAllProcesses`, `synchronizeWithProcess` and
`updateDistributedGhostLayer(Duration)` return a `SyncOutcome` naming the ranks that timed out or failed, and throw
nothing for that. `initialize`, `createDistributedGhostLayer`, `updateDistributedGhostLayer()`, `synchronizeIfDue` and
the index's `synchronizeDistributedGhosts` return nothing and throw a `CompletionException` when the synchronization was
not complete. An incomplete synchronization is owed (`isSyncOwed`): the next `synchronizeIfDue` runs whatever the sync
interval.

An index with distributed ghosts and auto-sync on (the default) synchronizes after `insertBatch` and
`insertBatchWithSpanning` (outside the stack-based builder and a caller's bulk load), after an `insertAll` of at least the
configured batch size outside a bulk load, and in `finalizeBulkLoading`. It does so when there has been no complete
synchronization for the sync interval (30 seconds) or one is owed. While a rank does not answer, such a call waits the
sync timeout and fails: `insertBatch` and `insertBatchWithSpanning` take the batch out again, and `insertAll` and
`finalizeBulkLoading` throw with everything stored. An `insertAll` that had already failed on an entry throws that
failure, with the synchronization's suppressed in it, and what it stored before that entry stays. The synchronization
stays owed, so every later such call does the same until the rank answers, is removed (`removeDistributedProcess`) or
auto-sync is turned off (`setDistributedGhostAutoSync(false)`). The index sets the timeout with
`setDistributedGhostSyncTimeout`. It keeps both settings, so either can be set before `setupDistributedGhosts` and holds
for a later setup. It has no setting for the interval.

A complete outcome means every flush succeeded. Over `GrpcGhostChannel` today a flush sends the keys of the queued ghosts
as a ghost request and drops the reply, so no ghost content moves in either direction. The other rank answers only from a
ghost layer registered with `GhostCommunicationManager.addGhostLayer`, which nothing in this library does.

Ownership is recorded per key: `setElementOwner(key, rank)` and `getElementOwner(key)`. Known processes are added with
`addKnownProcess(rank)` and removed with `removeKnownProcess(rank)`. `getStatistics()` returns a map of counters.

The manager takes a clock through `setClock`.

## gRPC transport

`GhostCommunicationManager` is in `lucien-distributed`. It runs a gRPC server for this rank and makes requests to others.

```java
// mutual TLS: the server credentials with the interceptor that verifies each caller, and the client credentials
// that verify each server (build both from a member with FirefliesGrpcSecurity.forMember in the simulation module)
var serverAuth = GrpcCredentialFactory.serverAuth(key, certificate, verifier);
var channelCredentials = GrpcCredentialFactory.mtlsChannel(key, certificate, verifier);

var comm = new GhostCommunicationManager<MortonKey, LongEntityID, String>(
    currentRank, bindAddress, port, contentSerializer, LongEntityID.class, serviceDiscovery,
    serverAuth, channelCredentials);
comm.start();                                // throws IOException
comm.addGhostLayer(treeId, layer);

GhostBatch batch = comm.requestGhosts(targetRank, treeId, GhostType.FACES, ...);
SyncResponse sync = comm.syncGhosts(targetRank, List.of(treeId), GhostType.FACES);
comm.shutdown();
```

The credentials are required: a `null` is refused. For tests and loopback development, plaintext is an explicit opt-out
that logs a warning: pass `GrpcCredentialFactory.ServerAuth.insecure()` and `GrpcCredentialFactory.insecureChannel()`
in place of the two credentials.

The constructor shown has eight arguments. There are two more overloads, with nine and ten: the ninth is the inbound
message size limit in bytes, the tenth the largest rank a request or response may carry. All three take `serverAuth` and
`channelCredentials`; the constructors that took no credentials were removed. The
`requestGhostsAsync` method returns a `CompletableFuture<GhostBatch>`. `getRemoteStats(rank)` and `getLocalStats()`
report statistics.

Endpoints come from a `ServiceDiscovery`: `getEndpoint(rank)`, `registerEndpoint(rank, endpoint)`, `getAllEndpoints()`.

## Content serialization

Ghost content crosses the network as bytes. Implement `ContentSerializer<Content>`:

```java
public interface ContentSerializer<Content> {
    byte[] serialize(Content content) throws SerializationException;
    Content deserialize(byte[] bytes) throws SerializationException;
    String getContentType();
}
```

Pass the serializer to the constructor of `GhostCommunicationManager`, `GhostServiceClient` or `GhostExchangeServiceImpl`
(all in `lucien-distributed`). There is no registry: each component holds the one serializer it was given.

## Tests

Ghost tests are under `lucien/src/test/java/.../forest/ghost` and in `lucien-distributed/src/test`. Run
`rg -l Ghost lucien/src/test lucien-distributed/src/test` for the current list.

## See also

- [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md)
- [FAULT_TOLERANCE.md](FAULT_TOLERANCE.md)
- [GHOST_LAYER_PERFORMANCE_ANALYSIS.md](GHOST_LAYER_PERFORMANCE_ANALYSIS.md)
