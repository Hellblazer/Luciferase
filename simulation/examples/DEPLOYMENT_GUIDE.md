# TwoNodeExample Deployment Guide

**Last Updated**: 2026-12-16
**Status**: Development and test use. Not a production deployment guide. The TLS, health, metrics and persistence pieces of production use are described below with their current state.
**Owner**: Project Maintainers

## Overview

TwoNodeExample runs two JVM processes that exchange entities over gRPC. Node 1 owns x in 0-50 and spawns 50 entities; Node 2 owns x in 50-100. An entity that crosses x = 50 is sent to the peer with an `EntityDepartureEvent`, and the source removes it after the send returns true.

- Source: `simulation/src/main/java/com/hellblazer/luciferase/simulation/examples/TwoNodeExample.java`
- Network layer: `simulation/src/main/java/com/hellblazer/luciferase/simulation/distributed/network/GrpcBubbleNetworkChannel.java`
- Test: `simulation/src/test/java/com/hellblazer/luciferase/simulation/examples/TwoNodeExampleTest.java`

The example is described in more detail in [distributed/README.md](distributed/README.md).

---

## Running

Build, then run the test:

```bash
cd /path/to/Luciferase
mvn clean install -DskipTests
mvn test -Dtest=TwoNodeExampleTest -pl simulation
```

The test is disabled when the `CI` environment variable is `true` (reason recorded in the test: flaky under CI load).

Manual, in two terminals:

```bash
cd simulation
mvn process-classes exec:java \
  -Dexec.mainClass="com.hellblazer.luciferase.simulation.examples.TwoNodeExample" \
  -Dexec.args="Node1 9000 9001"
```

```bash
cd simulation
mvn process-classes exec:java \
  -Dexec.mainClass="com.hellblazer.luciferase.simulation.examples.TwoNodeExample" \
  -Dexec.args="Node2 9001 9000"
```

`process-classes` is required for PrimeMover bytecode transformation.

### Exit when stdin closes, and the shutdown watchdog

A node reads control lines (`FREEZE`, `REPORT`) from stdin. By default end of input only ends the reader: a node run in the background or under a service manager has an empty stdin and must keep running. With `-Dtwonode.exitOnStdinEof=true` the node shuts down when stdin reaches end of input, so that a controlling process that dies (a killed test JVM) leaves no orphan child. `TwoNodeExampleTest` starts its nodes that way; `TwoNodeExampleStdinEofTest` covers it.

The shutdown hook stops the controller and closes the network channel. If that takes longer than `-Dtwonode.shutdownGraceMs` (default 10000 ms) a watchdog halts the JVM with exit status 1 (`Runtime.halt`), so a hung `controller.stop()` cannot keep the process alive after SIGTERM or a closed stdin.

### Command-line arguments

`TwoNodeExample <nodeName> <serverPort> <peerPort>`

| Argument | Description |
|----------|-------------|
| `nodeName` | `Node1` or `Node2`. Node 1 spawns the entities. |
| `serverPort` | Port this node's gRPC server listens on |
| `peerPort` | Port of the peer's gRPC server (`localhost`) |

---

## Startup and runtime behavior

1. Each node creates a `GrpcBubbleNetworkChannel` in plaintext mode (`new GrpcBubbleNetworkChannel(true)`), initializes it on `localhost:<serverPort>`, and registers the peer at `localhost:<peerPort>`.
2. Each node waits for the peer to become reachable: up to 30 checks, 500 ms apart (15 seconds). If the peer is still unreachable, the node logs a warning and continues.
3. The node prints `READY`. Node 1 spawns its entities and prints `ENTITIES_SPAWNED`.
4. The simulation ticks every 50 ms (20 TPS). Each tick, an entity that crosses x = 50 is sent to the peer. The peer prints `ENTITY_ARRIVED` when an entity lands.

The velocity of each entity has a random direction and a magnitude up to `PreyBehavior`'s maximum speed (18.0 by default, `DEFAULT_MAX_SPEED` in `behavior/PreyBehavior.java`).

Over time entities spread across both nodes. The example does not record a distribution or a timing; run it to see one.

---

## Failure behavior

These values are in `GrpcBubbleNetworkChannel`:

- **Deadline**: each outbound RPC has a 5-second deadline (`DEFAULT_TIMEOUT_SECONDS`).
- **Retries**: transient failures (`UNAVAILABLE`, `DEADLINE_EXCEEDED`) are retried up to 3 times with exponential backoff starting at 50 ms.
- **Dispatch, not delivery**: `sendEntityDeparture` returns true once the RPC is dispatched. The source then removes the entity. If the RPC fails after the retries, the event is dropped and the entity exists on neither node. The boolean is a dispatch signal, not a delivery guarantee. The interface Javadoc in `distributed/network/BubbleNetworkChannel.java` (around line 48) says so, and `GrpcBubbleNetworkChannel.sendEntityDeparture` (line 265) returns it. This is a known gap.
- **Unreachable marking**: after 3 consecutive terminal failures to one node (`UNREACHABLE_FAILURE_THRESHOLD`), the channel treats that node as unreachable (`isNodeReachable` returns false).
- **Simulated faults**: `setNetworkLatency(ms)` and `setPacketLoss(rate)` inject latency and loss for tests. Both default to 0.

Queued replay of migrations during a partition is not implemented.

---

## Troubleshooting

### Address already in use

Another process holds the port. Find it with `lsof -i :9000`, then use other ports on both nodes:

```bash
mvn process-classes exec:java -Dexec.mainClass="...TwoNodeExample" -Dexec.args="Node1 9010 9011"
mvn process-classes exec:java -Dexec.mainClass="...TwoNodeExample" -Dexec.args="Node2 9011 9010"
```

### Peer not reachable

The log shows `Waiting for peer to be reachable...`, then either `Peer is reachable` or the warning after 15 seconds. Start both nodes within about 15 seconds of each other.

### No migration

An entity migrates when a move takes it across the x = 50 boundary between the two nodes (`shouldMigrate` in `TwoNodeExample`). Wait, and check the log for `Failed to migrate entity` warnings, which mean a departure send returned false.

### `should have been rewritten` error

Run `process-classes` before `exec:java`. `mvn test` handles it for the test.

---

## Security

### What the code supports

`GrpcBubbleNetworkChannel` has two modes:

- **Plaintext** (`new GrpcBubbleNetworkChannel(true)`, or `setAllowPlaintext(true)`): used by the example and the test. Not for use between hosts.
- **Mutual TLS with peer verification** (the peer is an active member; ids and ranks in requests are not bound to it, Luciferase-ah3): `setCredentials(serverAuth, channelCredentials)`, called before `initialize` on the server and before the first send on a client. The `GrpcCredentialFactory` in the `common` module (`common/src/main/java/com/hellblazer/luciferase/common/grpc/`) builds the server credentials and a `PeerAuthInterceptor`. The Javadoc recommends `GrpcCredentialFactory.serverAuth(...)`, which pairs the credentials with the verifying interceptor. When mTLS is configured, plaintext is bypassed on that side.

The example does not configure mTLS. Its `TwoNodeExample` main uses plaintext.

### What the code does not provide

- No environment variable or configuration file is read for TLS or node settings. Paths and ports come from the command line only.
- No migration-specific authorization interceptor exists. Peer checks are done by `PeerAuthInterceptor` (`common/src/main/java/com/hellblazer/luciferase/common/grpc/PeerAuthInterceptor.java`).
- No firewall, secrets management or certificate rotation is implemented in the repository. Those are operator tasks.

---

## Production readiness: current state

| Area | State in the code |
|------|-------------------|
| Transport | gRPC with optional mTLS and peer-identity checks (see Security) |
| Entity migration | Departure event, acknowledgement and rollback sends exist. Migration is not verified under partition |
| Health endpoint | The viz servers expose `/api/health`. The TwoNode example has no health endpoint |
| Metrics export | No Prometheus exporter. Metrics are in-process (`ObservabilityMetrics`, `TopologyMetrics`) or JSON at `/api/metrics` on the viz servers |
| Tracing | No OpenTelemetry or Jaeger integration in `simulation/src/main` |
| Persistence | `persistence/` has a write-ahead log and checkpoint classes (`WriteAheadLog`, `PersistenceManager`). The TwoNode example does not use them |
| Container and orchestration | See [docker/README.md](docker/README.md). No Kubernetes manifests exist in the repository |

Before a production deployment, these need work: wiring persistence into the node, exporting metrics, adding a health endpoint, closing the dispatch-versus-delivery gap above, and running the mTLS path end to end. This guide cites no load or soak results.

---

## JVM settings

The Docker compose file sets `-Xms2g -Xmx2g` with G1 and a 20 ms pause target. Those are starting values, not tuned results. Use `-XX:+UseG1GC` and size the heap to the entity count you need; the repository has no measured heap figures for TwoNodeExample.

---

## References

- Bead: Luciferase-xxge (TwoNodeExample implementation), as recorded in the original guide
- `TwoJvmGrpcTest` (`simulation/src/test/java/.../integration/`): the process-spawning pattern
- gRPC protocol definitions: `grpc/` module
- [docker/README.md](docker/README.md): compose stack and its known gaps
- Performance figures: `simulation/doc/PERFORMANCE_DISTRIBUTED.md` (check its source and date before quoting)

---

**Status**: Development example. See the production readiness table above.
