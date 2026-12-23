# Distributed Performance Benchmarks

**Last Updated**: 2026-12-23
**Status**: No throughput result set for the current benchmark program. The 2026-02-10 figures were produced by a defective version of it (see below). Other benchmarks are described but not run.
**Owner**: Simulation module maintainers
**Bead**: Luciferase-dugk

---

## Overview

This document records the distributed benchmarks in the `simulation` module, what each one measures, and what has been measured. The targets in `ARCHITECTURE_DISTRIBUTED.md` have no source. They are not claims about the code.

Checked on 2026-12-16 against the tree at HEAD:

| Benchmark | File | Status |
|-----------|------|--------|
| Migration throughput (JMH) | `simulation/src/test/java/com/hellblazer/luciferase/simulation/benchmarks/distributed/DistributedMigrationBenchmark.java` | Present. Not run for this document. |
| Entity capacity (JMH) | `simulation/src/test/java/com/hellblazer/luciferase/simulation/benchmarks/distributed/DistributedCapacityBenchmark.java` | Present. Not run for this document. |
| Scaling driver | `simulation/scripts/test-migration-scaling.sh` and `simulation/scripts/test-migration-scaling-extended.sh` | Present. Both drivers write results and node logs to `simulation/target/migration-scaling/` and print the table at the end, and both build with the repository's `./mvnw`. They share `migration-scaling-common.sh`: each node runs under `timeout` and is stopped by pid, and a driver exits non-zero when a node does not become ready or crashes, when a node reports nothing, when a node gives up on a send, or when no migration is reported. Lab command, from the repository root: `lab-remote --host hellmini -c lab-mac-m --fetch simulation/target/migration-scaling -- sh -c './mvnw -B -q install -DskipTests && bash simulation/scripts/test-migration-scaling-extended.sh'` (the install builds the upstream modules the node processes load; `--host hellmini` is explicit so the run cannot land on chas). |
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

- Migrations per second: not established. The only result set, 2026-02-10 below, came from a defective program.
- Entities per bubble: not established. That run's entity counts are what its two-node process was started with, and the process did not keep them all.
- Ghost sync, concurrent migrations, bucket processing, 2PC latency: not measured.

---

## Measured: migration throughput, 2026-02-10

**These figures were produced by a defective program. Do not quote them.** `SimpleMigrationNode` had these faults in the run and until 2026-12-23 (Luciferase-8znoq.64):

- An arriving entity was renamed `entity-<hash % 10000>`, so entities whose ids met overwrote each other. A node held at most 10000, and 7233 of 12800.
- Both nodes used the same region test (`minX < maxX`, true on both), so an entity arriving on Node1 was placed in Node2's half and sent straight back. Each of those departures is in the counts.
- An entity was removed even when its send was refused.
- Above 100 entities, rows were spawned past y = 100 and clamped onto the edge of the world.

The counts, the rates, the efficiency column and the "met" and "below" verdicts in the table are therefore not measurements of migration throughput.

**Source**: `simulation/scripts/test-migration-scaling.sh` (100 to 6400 entities) and `simulation/scripts/test-migration-scaling-extended.sh` (up to 51200 entities), run on 2026-02-10. Each run used `SimpleMigrationNode` pairs on localhost for 60 seconds. The driver wrote results to `/tmp/migration-scaling-results.txt`, which is not in the repository, so these figures cannot be re-read from a file.

**Hardware and JVM**: not recorded in the run. Do not compare with other hardware.

**Setup**: `SimpleMigrationNode` with `GrpcBubbleNetworkChannel` on localhost. Entities were meant to oscillate between two nodes. The run had no `BucketScheduler`, no ghost layer and no migration batching.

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

What the table showed, for the defective program:

- Throughput rose with entity count up to 25600 entities. At 51200 the run did not complete.
- Scaling efficiency fell as the count rose. Per-node throughput at 25600 is about 39% of the ideal doubling.
- The run was not steady-state at the top counts. Its numbers say nothing about a deployed cluster.

### Re-check of the 12800-entity step, 2026-12-20 (Luciferase-8znoq.64)

This check and the hellmini run after it used the defective program described above. What they say about whether a node reports at all still holds; their counts do not.

On 2026-12-17 the extended driver printed READY at 12800 entities and then no `MIGRATION_COUNT` line for the 60 s window, which the 2026-02-10 run did not do. The 2026-12-20 check ran the same two-node pair by hand (nodes started from the worktree's own `target/classes`, one 50 s window per count), not through the driver, on a 16-CPU laptop whose load average was 65 at the start and 207 at 12800 entities. That host is not quiet, so these are not throughput figures. What they show:

| Entities | READY to first `MIGRATION_COUNT` (Node1) | First count reported |
|----------|------------------------------------------|----------------------|
| 800 | 1 s | 800 (reaches 1561 four seconds later) |
| 3200 | 2.5 s | 3200 |
| 12800 | 24.6 s | 12800, with `ENTITY_COUNT: 0` |

A node reports `MIGRATION_COUNT` only every 100 ticks. At 12800 entities every entity starts 5 units from the boundary moving at 25 units/s, so all of them cross within the first ticks, and each crossing is one `sendEntityDeparture` call inside the tick (it dispatches an asynchronous gRPC call with retry bookkeeping, so the tick does not wait for the reply, but it does the dispatch work for each entity). The first report ends up behind a burst of 12800 such calls, 24.6 s here at a load of 13 times the CPU count; where the time goes inside the burst was not profiled. The stall of 2026-12-17 did not reproduce: the first report arrived after 24.6 s on a host loaded more heavily than a laptop normally is, well inside a 60 s window. The load on 2026-12-17 was not recorded, so the cause of that stall is not established. Candidates the 2026-12-17 driver could not tell apart: a busier host than this one, and the driver's fixed timing (it started the 60 s window 15 s after launching `mvn process-classes exec:java`, so Maven's own start-up and the 12800-entity spawn came out of the window). As of 2026-12-20, `SimpleMigrationNode` had not changed since 0320554c except the channel constructor (`new GrpcBubbleNetworkChannel(true)`), and that commit was not a plausible cause. A per-send cost increase in `GrpcBubbleNetworkChannel` since February is not excluded: that needs the driver run on a quiet 4-CPU lab host, which was not available to this check.

The driver now records the load average and CPU count of each step, waits for READY on both nodes instead of sleeping a fixed 15 or 30 s, and reports `STALLED` (both nodes alive, none reported 100 ticks) separately from `CRASHED`, so a loaded host is no longer read as the code failing.

Limits of this result:

- It is localhost only. No network latency was added.
- It does not include the ghost layer, batching or the consensus step. The 2PC migration in `CrossProcessMigration` was not part of this run.
- The entity counts are not per-bubble capacity figures.

### The extended driver end to end on hellmini, 2026-12-20 (Luciferase-8znoq.64)

`lab-remote --host hellmini -c lab-mac-m --fetch simulation/target/migration-scaling -- sh -c './mvnw -B -q install -DskipTests && bash simulation/scripts/test-migration-scaling-extended.sh'`, head 7e75ccea, a shared macOS host (the driver reported 15 CPUs; the class grants 6 cores and 10 GB, and macOS does not enforce them). The load average at the start of each step was 5.2 to 6.1, so the host was busy with other jobs. The driver ran through its steps, wrote `extended-results.txt` and the node logs to `simulation/target/migration-scaling/`, and stopped by its own rule.

| Entities | Node1 | Node2 | Total in 60 s | Per second | Efficiency (driver's measure) | Status | READY after |
|----------|-------|-------|---------------|------------|-------------------------------|--------|-------------|
| 12800 | 30445 | 17680 | 48125 | 802 | 30% | OK | 2 s |
| 25600 | 44766 | 19231 | 63997 | 1067 | 32% | OK | 2 s |
| 51200 | 51200 | 0 | 51200 | 853 | -20% | OK | 2 s |

What this shows: both nodes reported `MIGRATION_COUNT` in every step, including 12800 entities, so the stall seen on 2026-12-17 did not reproduce on this host at a load of 5 to 6. Its cause is still not established. At 51200 entities Node1 reports 51200 migrations and Node2 none: one departure per entity and nothing back, so the count equals the entity count and is not a throughput figure; the driver's efficiency measure on 2026-12-20 compared against a hard-coded 36799 total from the 6400-entity run and said nothing about saturation of a node. The driver's stop rule ("below 20 percent") fired on that step. Whether 12800 stalls on a quiet 4-CPU host remains unmeasured.

---

### The fixed pair at 12800 entities, 2026-12-23 (Luciferase-8znoq.64)

Two node JVMs started by hand from the worktree's `target/classes` (not through the driver), with a 60 s window, on a 16-CPU laptop whose load average was 24 at the start and 19 at the end. The host was not quiet, so these are not throughput figures.

| | Node1 | Node2 |
|---|---|---|
| Last `MIGRATION_COUNT` (departures) | 25833 at 60.7 s | 13092 at 57.5 s |

- Each node in turn held all 12800 entities while the other held none, over two round trips. No node logged an error or a failed send.
- The node holding the entities reported 100 ticks only every 5 to 8 s, not every second, so the counts were set by the tick rate on this host.
- An earlier run the same day with the defective program, at a load average of 6 to 8, counted 29160 and 16331 departures and Node2 first held 7233 entities. The two runs cannot be compared as rates: the loads differ, and the region fault shortened each round trip.

The drivers were run end to end later the same day, below.

### Both drivers with the fixed program on hellmini, 2026-12-23 (Luciferase-8znoq.64)

`lab-remote --host hellmini -c lab-mac-m --fetch simulation/target/migration-scaling -- sh -c './mvnw -B -q install -DskipTests && ...'`, with the node, channel and driver code of commit d3a2b008, on a shared macOS host (the driver reported 15 CPUs; the class grants 6 cores and 10 GB, which macOS does not enforce). Counts are each node's last `MIGRATION_COUNT`, which a node prints every 100 ticks. No node gave up on a send.

`test-migration-scaling.sh`, 60 s windows, ran its whole range and exited 0:

| Entities | 100 | 200 | 400 | 800 | 1600 | 3200 | 6400 |
|----------|-----|-----|-----|-----|------|------|------|
| Node1 | 800 | 1600 | 3200 | 6400 | 12800 | 25600 | 38400 |
| Node2 | 800 | 1600 | 3200 | 6400 | 12800 | 25600 | 32000 |

`test-migration-scaling-extended.sh` exited 0 and stopped at 25600 entities by its "below 20 percent" rule, with a 60 s window and again with `WINDOW_SECONDS=240`:

| Window | Entities | Node1 | Node2 | Total | Per second | Load average, start and end | Status |
|--------|----------|-------|-------|-------|------------|-----------------------------|--------|
| 60 s | 12800 | 27999 | 26016 | 54015 | 900 | 2.6, 3.0 | OK |
| 60 s | 25600 | 25600 | 0 | 25600 | 427 | 2.9, 2.6 | OK |
| 240 s | 12800 | 96990 | 84190 | 181180 | 755 | 3.3, 2.4 | OK |
| 240 s | 25600 | 55928 | 55928 | 111856 | 466 | 2.3, 2.6 | OK |

The measured limit on this host is 25600 entities: the total there is below the total at 12800 in the same time. In 60 s Node2 takes all 25600 in and has sent none back when the window ends; with 240 s both nodes send 55928, so the 60 s zero is the window and not a node that cannot send. The last `ENTITY_COUNT` of the two nodes added up to the entity count in the last step of each driver run (the logs of earlier steps are overwritten). Where the time goes in a tick was not profiled. The extended driver's 51200 and 102400 steps were not run.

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
- Re-run both scaling drivers on a quiet host to replace the 2026-02-10 figures.
- Record hardware and JVM version in each result set.
- Keep the raw driver output in the repository or in a bead, not in `/tmp`.
