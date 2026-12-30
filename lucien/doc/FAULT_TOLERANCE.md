# Fault tolerance framework

**Last Updated**: 2026-12-16
**Status**: Detection and monitoring implemented. Recovery is simulation-only (see Status).
**Owner**: Project Maintainers

## Status

Read this first. The detection, status and monitoring code is real. The recovery path is not.

- `DefaultPartitionRecovery`, `BarrierRecoveryImpl` and `CascadingRecoveryImpl` do not restore partition state. Their
  redistribution, state-transfer and rebalancing phases are stubs. By default, `recover()` returns a failed
  `RecoveryResult` with the message "Real partition recovery is not implemented". The phase walk runs only after
  `enableSimulatedRecovery()` is called, and it uses `Thread.sleep` to stand in for the work.
- `NoOpRecoveryImpl` is a testing stub. It succeeds after an optional delay.
- The 18 end-to-end tests in `Phase45E2EValidationTest` run on the simulated path. They show that the state machine and
  the coordination code run. They do not show that a real partition is recovered.

No recovery times are given here. Any time a simulated walk reports is a sleep duration, not a measurement of recovery.

## Components

Package: `com.hellblazer.luciferase.lucien.balancing.fault`, unless noted.

| Component | Role |
| --------- | ---- |
| `FaultHandler` (interface) | Health reporting, status queries, recovery registration, change subscriptions |
| `DefaultFaultHandler` | Implementation: barrier, sync and heartbeat failure tracking; status transitions |
| `SimpleFaultHandler` | Smaller handler, same interface |
| `PartitionRecovery` (interface) | Recovery strategy for one partition |
| `DefaultPartitionRecovery`, `BarrierRecoveryImpl`, `CascadingRecoveryImpl`, `NoOpRecoveryImpl` | Strategies. See Status. |
| `RecoveryPhase` | Phases: `IDLE`, `DETECTING`, `REDISTRIBUTING`, `REBALANCING`, `VALIDATING`, `COMPLETE`, `FAILED` |
| `PartitionStatus` | `HEALTHY`, `SUSPECTED`, `FAILED` |
| `FaultConfiguration` | Record of timeouts and limits |
| `GhostLayerValidator` | Checks ghost layer consistency after recovery |
| `ForestMonitor`, `ForestHealthSnapshot` | Health aggregation, alerts and dashboard data |
| `FaultMetrics` | Counts and latencies, immutable |

Two classes outside this package take part:

- `balancing.TwoOneBalanceChecker` finds 2:1 level violations between local elements and ghosts.
  `findViolations(GhostLayer, Forest)` returns `BalanceViolation` records.
- `balancing.CrossPartitionBalancePhase` runs the cross-partition refinement exchange. It is built from a
  `RefinementExchange`, a `ParallelBalancer.PartitionRegistry` and a `BalanceConfiguration`. Use one phase, or one
  `DefaultParallelBalancer`, per registry: the numbers given to the registry's barrier are counted per instance.

## Detection

`DefaultFaultHandler` moves a partition through these states:

- `HEALTHY` to `SUSPECTED` after 2 consecutive barrier timeouts (`CONSECUTIVE_TIMEOUT_THRESHOLD`). It also moves to
  `SUSPECTED` when a majority of a partition's nodes report heartbeat failure.
- `SUSPECTED` to `FAILED` after `failureConfirmationMs` has passed since the suspicion.
- A partition returns to `HEALTHY` through `markHealthy(UUID)`.

Status changes are published to subscribers of `subscribeToChanges(Consumer<PartitionChangeEvent>)`.

Time comes from an injected `Clock` (`setClock`), and the default is `Clock.system()`. `checkTimeouts()` applies the
suspect and failure rules at the current time. Nothing calls it on a timer: the caller must call it periodically.
`startMonitoring()` sets the monitoring flag and creates health state for the topology's partitions. `start()` calls it.

```java
var handler = new DefaultFaultHandler(FaultConfiguration.defaultConfig(), topology);
handler.setClock(testClock);
handler.subscribeToChanges(event ->
    log.info("Partition {} {} -> {}", event.partitionId(), event.oldStatus(), event.newStatus()));
handler.start();

handler.reportBarrierTimeout(partitionId);
handler.reportBarrierTimeout(partitionId);      // second timeout: SUSPECTED
PartitionStatus status = handler.checkHealth(partitionId);
```

## Recovery

`PartitionRecovery` runs one partition's recovery. Register it with the handler and then start it:

```java
var recovery = new DefaultPartitionRecovery(partitionId, topology, config);
recovery.enableSimulatedRecovery();   // without this, recover() fails with "not implemented"
handler.registerRecovery(partitionId, recovery);
CompletableFuture<Boolean> done = handler.initiateRecovery(partitionId);
```

`DefaultPartitionRecovery` has these constructors: `(UUID, PartitionTopology, FaultConfiguration)` and
`(UUID, PartitionTopology)`, which uses `FaultConfiguration.defaultConfig()`. Its `recover(UUID, FaultHandler)` returns
`CompletableFuture<RecoveryResult>`. `RecoveryResult` has `partitionId()`, `success()` and `durationMs()`.

Phase order on the simulated path: `DETECTING`, `REDISTRIBUTING`, `REBALANCING`, `VALIDATING`, `COMPLETE`. Any active phase can
move to `FAILED`. A `FAILED` recovery returns to `IDLE` on retry.

## Ghost layer validation

`GhostLayerValidator.validate(Object ghostLayer, Set<Integer> activeRanks, int failedRank)` returns a
`ValidationResult` with `valid()`, `duplicateCount()`, `orphanCount()`, `boundaryGapCount()` and `errors()`.

```java
var result = new GhostLayerValidator().validate(ghostLayer, topology.activeRanks(), failedRank);
if (!result.valid()) {
    log.error("Ghost layer validation failed: {}", result.errors());
}
```

## Balance violations

```java
var checker = new TwoOneBalanceChecker<MortonKey, LongEntityID, Content>();
List<TwoOneBalanceChecker.BalanceViolation<MortonKey>> violations =
    checker.findViolations(ghostLayer, forest);
```

`BalanceViolation` fields: `localKey`, `ghostKey`, `localLevel`, `ghostLevel`, `levelDifference`, `sourceRank`.

## Configuration

`FaultConfiguration` is a record with these components:

| Component | Meaning | Default |
| --------- | ------- | ------- |
| `suspectTimeoutMs` | time before `HEALTHY` is treated as suspect | 3000 |
| `failureConfirmationMs` | time from `SUSPECTED` to `FAILED` | 5000 |
| `maxRecoveryRetries` | retries per recovery | 3 |
| `recoveryTimeoutMs` | timeout for one recovery | 30000 |
| `autoRecoveryEnabled` | start recovery when a partition fails | true |
| `maxConcurrentRecoveries` | concurrent recoveries allowed | 3 |

`FaultConfiguration.defaultConfig()` gives these values. The `with...` methods return a new record:
`withSuspectTimeout`, `withFailureConfirmation`, `withMaxRetries`, `withRecoveryTimeout`, `withAutoRecovery`,
`withMaxConcurrentRecoveries`.

Detection after a silent failure takes `suspectTimeoutMs + failureConfirmationMs` with the default values, which is 8000 ms.
That sum is a property of the timeouts, not a measurement.

## Monitoring

`ForestMonitor` collects health from a fault handler, a topology and one or more forests. Build it with
`ForestMonitor.Builder`:

```java
var monitor = new ForestMonitor.Builder()
    .withFaultHandler(faultHandler)
    .withTopology(topology)
    .withForest(forest)
    .withAlertThresholds(ForestHealthSnapshot.AlertThresholds.defaultThresholds())
    .withAlertCallback(snapshot -> log.warn("Alert: {}", snapshot.toSummary()))
    .withHistorySize(100)
    .build();

monitor.start(executor, 1, TimeUnit.SECONDS);
ForestHealthSnapshot snapshot = monitor.getHealthSnapshot();
Map<String, Object> dashboard = monitor.exportDashboardData();
monitor.stop();
```

The builder also has `withFaultTolerantForest`, `withTimeSource`, `withClock` and `withHistorySize`. `poll()` takes one
sample, and `getHistory()` returns the stored snapshots.

`ForestHealthSnapshot` is an immutable snapshot. `healthLevel()` returns a `HealthLevel`: `HEALTHY`, `DEGRADED`,
`CRITICAL` or `QUORUM_LOST`. `toSummary()` gives one line of text.

`ForestHealthSnapshot.AlertThresholds` is a record with `maxFailedPartitions`, `maxSuspectedPartitions`,
`maxDetectionLatencyMs`, `maxRecoveryLatencyMs` and `minRecoverySuccessRate`. Its two factories:

| Factory | Failed | Suspected | Detection ms | Recovery ms | Success rate |
| ------- | ------ | --------- | ------------ | ----------- | ------------ |
| `defaultThresholds()` | 0 | 2 | 500 | 5000 | 0.9 |
| `relaxedThresholds()` | 1 | 5 | 2000 | 30000 | 0.5 |

## Tests

- `Phase45E2EValidationTest`: 18 tests on the simulated recovery path. Names include `testSinglePartitionHeartbeatFailure`,
  `testTwoPartitionSequentialFailure_500msDelay`, `testFourPartitionConcurrentFailure_StressTest` and
  `testClockDrift_SlowClock_1000ppm`.
- `ForestMonitorTest`: monitoring.
- `P416PerformanceValidationTest`: throughput and overhead checks, tagged `performance`.
- `FaultDetectionBenchmark`: JMH benchmarks, tagged `benchmark`. See
  [FAULT_TOLERANCE_BENCHMARKS.md](FAULT_TOLERANCE_BENCHMARKS.md).
- `testinfra/FaultScenarioBuilder`: builds timed fault scenarios on a clock.

Test directory: `lucien/src/test/java/com/hellblazer/luciferase/lucien/balancing/fault/`.

## Troubleshooting

- A partition stays `HEALTHY` after failures: `checkTimeouts()` is not being called. Nothing schedules it; add a periodic
  call.
- A recovery returns "Real partition recovery is not implemented": the recovery strategy has no simulated mode enabled, and
  real recovery does not exist. Read Status.
- `GhostLayerValidator` reports orphans or gaps: check the ghost layer update path before the validation step.
- A partition is marked `SUSPECTED` during normal operation: raise `suspectTimeoutMs` for the network in use.

## See also

- [FAULT_TOLERANCE_BENCHMARKS.md](FAULT_TOLERANCE_BENCHMARKS.md)
- [GHOST_API.md](GHOST_API.md)
- [TREE_BALANCING_API.md](TREE_BALANCING_API.md)
