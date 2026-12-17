# Distributed Performance Benchmarks

**Last Updated**: 2026-12-16
**Status**: One measured result set (migration throughput, 2026-02-10). Other benchmarks are described but not run.
**Owner**: Simulation module maintainers
**Bead**: Luciferase-dugk

---

## Overview

This document records the distributed benchmarks in the `simulation` module, what each one measures, and the one measured result set. The targets in `ARCHITECTURE_DISTRIBUTED.md` have no source. They are not claims about the code.

Checked on 2026-12-16 against the tree at HEAD:

| Benchmark | File | Status |
|-----------|------|--------|
| Migration throughput (JMH) | `simulation/src/test/java/com/hellblazer/luciferase/simulation/benchmarks/distributed/DistributedMigrationBenchmark.java` | Present. Not run for this document. |
| Entity capacity (JMH) | `simulation/src/test/java/com/hellblazer/luciferase/simulation/benchmarks/distributed/DistributedCapacityBenchmark.java` | Present. Not run for this document. |
| Scaling driver | `simulation/scripts/test-migration-scaling.sh` and `simulation/scripts/test-migration-scaling-extended.sh` | Present. Writes results to `/tmp`, which is not kept. |
| Two-node process | `simulation/src/main/java/com/hellblazer/luciferase/simulation/examples/benchmarks/SimpleMigrationNode.java` (a copy is in the test tree under `benchmarks/distributed/`) | Present. |
| Capacity node | `examples/benchmarks/SimpleCapacityNode.java` (main) and a copy in the test tree | Present. |

The JMH classes use `@Fork` and `@Warmup`/`@Measurement` settings from their source. Read those in the file before quoting a configuration.

---

## Unsourced targets

These targets have no source and no benchmark is tied to them.

| Metric | Target |
|--------|----------------|
| Migrations per second per node | 100 or more |
| Entities per bubble | 10,000 or more |
| Ghost sync updates per second | 1000 or more |
| Concurrent migrations | 50 or more |
| Bucket processing | under 100 ms |
| Entity migration (2PC) | under 300 ms |
| Ghost synchronization | under 10 ms |

Status of each target against measured data:

- Migrations per second: measured in the 2026-02-10 run below.
- Entities per bubble: measured in that run as the number of entities the two-node process ran with, not per bubble in a cluster.
- Ghost sync, concurrent migrations, bucket processing, 2PC latency: not measured.

---

## Measured: migration throughput, 2026-02-10

**Source**: `simulation/scripts/test-migration-scaling.sh` (100 to 6400 entities) and `simulation/scripts/test-migration-scaling-extended.sh` (up to 51200 entities), run on 2026-02-10. Each run used `SimpleMigrationNode` pairs on localhost for 60 seconds. The driver wrote results to `/tmp/migration-scaling-results.txt`, which is not in the repository, so these figures cannot be re-read from a file.

**Hardware and JVM**: not recorded in the run. Do not compare with other hardware.

**Setup**: `SimpleMigrationNode` with `GrpcBubbleNetworkChannel` on localhost. Entities oscillate between two nodes. The run had no `BucketScheduler`, no ghost layer and no migration batching.

| Entity count | Total migrations/sec | Per-node migrations/sec | Scaling efficiency | Against 100+ target |
|--------------|---------------------|-------------------------|--------------------|---------------------|
| 100 | 45.3 | 22.6 | 88% | below |
| 200 | 79.9 | 40.0 | 87% | below |
| 400 | 139.5 | 69.8 | 76% | below |
| 800 | 210.95 | 105.5 | 73% | met |
| 1600 | 307.85 | 153.9 | 71% | met |
| 3200 | 436.06 | 218.0 | 70% | met |
| 6400 | 613.31 | 306.7 | 70% | met |
| 12800 | 857.16 | 428.6 | 39% | met |
| 25600 | 1193.05 | 596.5 | 39% | met |
| 51200 | 454.58 (node 1 hung during spawning) | 227.3 | -62% | not met |

What the run shows:

- Throughput rose with entity count up to 25600 entities. At 51200 the run did not complete.
- Scaling efficiency fell as the count rose. Per-node throughput at 25600 is about 39% of the ideal doubling.
- The run was not steady-state at the top counts. Its numbers say nothing about a deployed cluster.

Limits of this result:

- It is localhost only. No network latency was added.
- It does not include the ghost layer, batching or the consensus step. The 2PC migration in `CrossProcessMigration` was not part of this run.
- The entity counts are not per-bubble capacity figures.

---

## Benchmark descriptions

### Migration throughput

`DistributedMigrationBenchmark` has three JMH methods, `migrationThroughput50Entities`, `migrationThroughput100Entities` and `migrationThroughput200Entities`. Each starts two node processes and measures migrations over a window. Run with:

```bash
mvn -pl simulation test -Dtest=DistributedMigrationBenchmark
```

### Entity capacity

`DistributedCapacityBenchmark` runs one node per process and reports tick latency and heap use at the entity counts in its Javadoc. Run with:

```bash
mvn -pl simulation test -Dtest=DistributedCapacityBenchmark
```

No measured capacity figures are recorded here.

### Process markers

The node processes print markers that the benchmark reads from their logs: `READY`, `MIGRATION_COUNT: N`, `P99_LATENCY_MS: X.XX`, `HEAP_MB: N`. Check the node source for the exact text before parsing.

---

## Not measured

- Ghost synchronization overhead.
- Bucket processing latency.
- Concurrent migration capacity.
- Network latency comparison (LAN and WAN). No setup for it exists in the tree.
- Memory scaling. No source exists for a per-entity memory figure.
- CPU use by entity count. No measurement exists.
- Network bandwidth by configuration. No measurement exists.

---

## Remaining work

- Add a ghost synchronization benchmark.
- Add a bucket processing benchmark.
- Add a concurrent migration benchmark.
- Record hardware and JVM version in each result set.
- Keep the raw driver output in the repository or in a bead, not in `/tmp`.
