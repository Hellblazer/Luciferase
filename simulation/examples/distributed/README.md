# Distributed Examples (Multi-Process)

**Purpose**: Entity migration between JVM processes over gRPC

**Last Updated**: 2026-12-16

---

## Overview

| Example | Nodes | Network | Status | Source |
|---------|-------|---------|--------|--------|
| **TwoNodeExample** | 2 | gRPC | Working example. Its test runs in CI (ci-batch-2) | `simulation/src/main/java/com/hellblazer/luciferase/simulation/examples/TwoNodeExample.java` |
| **MultiNodeExample** | 3-5 | gRPC | Not implemented. No `MultiNodeExample.java` exists in the tree (checked 2026-12-16) | none |

---

## TwoNodeExample (2 processes)

**Test**: `simulation/src/test/java/com/hellblazer/luciferase/simulation/examples/TwoNodeExampleTest.java`

### Architecture

```mermaid
graph LR
    A["Node 1<br/>EnhancedBubble<br/>x in 0-50<br/>spawns 50 entities"]
    B["Node 2<br/>EnhancedBubble<br/>x in 50-100<br/>receives entities"]

    A <-->|GrpcBubbleNetworkChannel| B
```

- Migration boundary: x = 50 (Node 1 owns 0-50, Node 2 owns 50-100 on the x axis; y and z range 0-50).
- Simulation tick: 50 ms (20 TPS), `TICK_INTERVAL_NS = 50_000_000`.
- Each bubble holds entities in a Tetree index (`EnhancedBubble` uses `TetreeKey`).

### Running the test

```bash
mvn test -Dtest=TwoNodeExampleTest -pl simulation
```

The test starts two child JVMs with `ProcessBuilder` on dynamic ports (`findAvailablePort()`), waits for `READY` on both, checks `ENTITIES_SPAWNED` on node 1, waits for `ENTITY_ARRIVED` on node 2, polls `REPORT` until each node has dispatched 3 departures, and then checks entity accounting across the two nodes (see below). Every wait has a hang-guard ceiling of 30 to 60 seconds, and the whole test has a 600-second timeout; none of them asserts speed. It carried a `CI=true` skip until bead `Luciferase-8znoq.59`; it now runs on GitHub too. Console output and timings vary by machine; this README does not record a sample run.

### Running manually (two terminals)

Terminal 1:
```bash
cd simulation
mvn process-classes exec:java \
  -Dexec.mainClass="com.hellblazer.luciferase.simulation.examples.TwoNodeExample" \
  -Dexec.args="Node1 9000 9001"
```

Terminal 2:
```bash
cd simulation
mvn process-classes exec:java \
  -Dexec.mainClass="com.hellblazer.luciferase.simulation.examples.TwoNodeExample" \
  -Dexec.args="Node2 9001 9000"
```

Arguments: `<nodeName> <myPort> <peerPort>`. Start both nodes; each one waits for its peer before the simulation runs.

### What the example does

- Node 1 creates `EnhancedBubble` and spawns 50 entities; Node 2 starts with none.
- Each node creates `new GrpcBubbleNetworkChannel(true)`, calls `initialize(nodeId, "localhost:<myPort>")`, and calls `registerNode(peerId, "localhost:<peerPort>")`.
- When an entity leaves the bubble's x range, the source sends an `EntityDepartureEvent` through `sendEntityDeparture`. If the send returns true, the source calls `bubble.removeEntity` and drops the local velocity. Acknowledgement and rollback use `sendViewSynchronyAck` and `sendEntityRollback`.
- The example prints `READY` once its peer is reachable, `ENTITIES_SPAWNED` after node 1 spawns, `ENTITY_ARRIVED` when an entity arrives and `ENTITY_COUNT: n` every 500 ms. The test matches these markers.
- Control on stdin, one command per line: `FREEZE` stops migration (the node prints `FROZEN` and its tick loop ends); `REPORT` prints `FINAL_COUNT: n SENT: s RECEIVED: r`, where `n` is the entities in the node's bubble, `s` the departures it dispatched and `r` the arrivals it added to its bubble. Stdin is only read; a node started from a terminal ignores it unless you type a command. With `-Dtwonode.exitOnStdinEof=true` (the test sets it) the node also exits when stdin reaches end of input, so a test JVM that dies leaves no orphan; without the property end of input is ignored, as a node run in the background has an empty stdin.

### How the test checks accounting

About 8 entities per second cross x=50, and the two nodes print `ENTITY_COUNT` on independent schedules, so the last count of each node cannot be summed. The test sends `FREEZE` to both nodes and waits for `FROZEN` from each. That is not yet settled: `sendEntityDeparture` is an asynchronous RPC that returns once dispatched (with retries on transient failure), and the peer adds the entity later on its own executor. The test therefore sends `REPORT` repeatedly until node 1's `SENT` equals node 2's `RECEIVED` and node 2's `SENT` equals node 1's `RECEIVED`, until the counters close or a 30 second ceiling passes. It then asserts that the two counts sum to 50. If the counters do not close, the failure message says how many entities were lost (sent more than the peer received) or duplicated, and both node logs are dumped. With `-Dtwonode.logdir=DIR` the node logs are copied to `DIR` before they are deleted.

### Related code

- `GrpcBubbleNetworkChannel` (`simulation/src/main/java/.../distributed/network/`): gRPC transport, departure/ack/rollback sends, node reachability, optional plaintext and credentials.
- `EntityAccountant` (`simulation/src/main/java/.../distributed/integration/`): entity accounting class. `TwoNodeExampleTest` does its own count in `verifyEntityAccountingConsistent` (FREEZE, then SENT/RECEIVED counters, then a sum of 50) and does not reference this class by name.

---

## MultiNodeExample (3-5 processes): not implemented

No `MultiNodeExample.java` exists. The planned design (multi-peer channel, split/merge/join/leave, partition recovery, load rebalancing) is not in the code. The topology operations that do exist are in the `topology` package and are not wired to a multi-process example; see `simulation/src/test/java/.../topology/README.md`.

---

## Common issues

### Port already in use

Choose free ports and pass the same pair in reverse to the peer:

```bash
mvn process-classes exec:java -Dexec.mainClass="...TwoNodeExample" -Dexec.args="Node1 9100 9101"
mvn process-classes exec:java -Dexec.mainClass="...TwoNodeExample" -Dexec.args="Node2 9101 9100"
```

### Peer not reachable

Start both nodes close together. Check whether the port is already bound with `lsof -i :9000`.

### PrimeMover transformation error

Use the `process-classes` phase. `mvn compile exec:java` skips the bytecode transformation.

### Entity count does not add up

Check the node logs for `Failed to migrate entity` warnings, which the example logs when a departure send returns false.

---

## Next steps

1. Run the test or the manual pair.
2. Read the deployment guide (`../DEPLOYMENT_GUIDE.md`) for configuration and troubleshooting.
3. Read `simulation/doc/ARCHITECTURE_DISTRIBUTED.md` for the design.
4. Read `simulation/doc/PERFORMANCE_DISTRIBUTED.md` for measured figures, and check their source and date there.

---

**Document Version**: 2.0
**Last Updated**: 2026-12-16
**Status**: TwoNodeExample present; MultiNodeExample not implemented
