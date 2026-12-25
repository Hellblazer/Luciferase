# Multi-Process Integration Tests

**Last Updated**: 2026-12-16
**Status**: Active source. Skipped in the push/PR workflow (each class is skipped when the `CI` environment variable is `true`, listed in `simulation/doc/DISABLED_TESTS_POLICY.md`); run weekly and on demand, gating on test failures, by `.github/workflows/weekly-integration.yml` with `CI=false`.

## Overview

These tests run distributed simulation behavior across real JVM processes. Each test starts `MigrationTestNode` in child JVMs with `ProcessBuilder`, and the nodes exchange entities over `GrpcBubbleNetworkChannel` (real gRPC on TCP). Unit tests in `src/test` use `FakeNetworkChannel` instead.

Counts as of 2026-12-16: 5 test classes, 11 `@Test` annotations, 1 node class (`MigrationTestNode`), all in this directory.

## Test classes

| Class | Scenario |
|-------|----------|
| `TwoProcessMigrationTest` | Entity migration between two processes: conservation, bidirectional moves, Lamport clock ordering |
| `ThreeProcessTopologyTest` | Three-node cluster formation, split (node disconnect), merge (node reconnect) |
| `ProcessCrashTest` | Crash of a child process and detection |
| `NetworkPartitionTest` | Network partition and recovery |
| `ByzantineNodeTest` | Malformed or adversarial messages from a node |

Each class carries `@DisabledIfEnvironmentVariable(named = "CI", matches = "true")` with the reason "CI scheduling makes timing assertions non-deterministic. See simulation/doc/DISABLED_TESTS_POLICY.md."

## Running

Failsafe runs these tests; surefire excludes them (see `simulation/pom.xml`, `**/integration/multiprocess/**/*Test.java`).

```bash
# One integration test class (failsafe, verify phase)
mvn verify -pl simulation -Dit.test=TwoProcessMigrationTest
mvn verify -pl simulation -Dit.test=ThreeProcessTopologyTest

# Unit tests only (these classes are excluded from surefire)
mvn test -pl simulation
```

The `CI` variable must be unset or not `true`, or the classes are skipped.

## Node process

`MigrationTestNode` is the child process. Per `MigrationTestNode.java`:

- It creates a `GrpcBubbleNetworkChannel`.
- It runs a single-thread scheduled executor every 10 ms (100 Hz) to tick the simulation and increment a Lamport clock (`AtomicLong`).
- It prints log markers on stdout.
- An entity it sends to the peer stays in its count until the peer says it took it, and is sent again if the send fails (`examples/benchmarks/Departures`), so a dead peer costs no entity.

```
Test Process (JUnit)
  startNodeProcess("Node1", port1, port2, entityCount)
    java MigrationTestNode Node1 <port1> <port2> <entityCount>
      GrpcBubbleNetworkChannel (gRPC, TCP)
      scheduled executor, 10 ms tick
  startNodeProcess("Node2", port2, port1, 0)
    java MigrationTestNode Node2 <port2> <port1> 0
```

Each child's output is redirected to a temporary log file created with `Files.createTempFile` in the JVM temp directory. `TwoProcessMigrationTest` deletes these files in its cleanup.

### Log markers

The tests poll node logs for these markers (strings printed by `MigrationTestNode`):

- `READY`: node initialized
- `ENTITIES_SPAWNED`: initial entities created
- `ENTITY_ARRIVED`: an entity migrated from the peer
- `ENTITY_MIGRATED: <id>`: the peer took an entity this node sent, which it now drops
- `MIGRATION_FAILED: <id>`: a send of an entity failed; printed once per entity, which the node keeps and sends again
- `ENTITY_COUNT: N`: current entity count, printed every 100 ticks and after each arrival, used for conservation checks. Counts of two nodes are compared on a matched cut (`NodeLogs.matchedTotal`)
- `LAMPORT_CLOCK: N`: printed every 100 ticks, used for causality checks

### Ports

The tests call `findAvailablePort()` to get dynamic ports. Do not hardcode ports.

## Status and gaps

- The five test classes exist and are compiled from `src/integration-test/java`. The push/PR workflow (`maven.yml`) does not run them. `.github/workflows/weekly-integration.yml` runs them with failsafe once a week and on `workflow_dispatch`, with `CI=false`, and reports results in the job summary; a failing test turns that week's run red.
- `NetworkPartitionTest`, `ProcessCrashTest` and `ByzantineNodeTest` depend on child-process timing. On 2026-12-16 all five classes (11 tests) passed on a lab host with `CI=false`, in about 190 seconds of test time (30 to 44 seconds per class).

## References

- `simulation/src/test/java/com/hellblazer/luciferase/simulation/integration/TwoJvmGrpcTest.java`
- `simulation/src/test/java/com/hellblazer/luciferase/simulation/examples/TwoNodeExampleTest.java`
- `simulation/src/main/java/com/hellblazer/luciferase/simulation/distributed/network/GrpcBubbleNetworkChannel.java`
