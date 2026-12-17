# Disabled Tests Policy - Simulation Module

**Last Updated**: 2026-12-17
**Status**: Current. Inventory counted from `simulation/src/test` on 2026-12-17.
**Scope**: Simulation module. The project-wide policy is in [TEST_FRAMEWORK_GUIDE.md](../../TEST_FRAMEWORK_GUIDE.md#flaky-test-handling).

## Summary

On 2026-12-17 the simulation test tree had:

- 34 `@DisabledIfEnvironmentVariable(named = "CI", matches = "true", ...)` annotations in 22 test files. These tests run locally and are skipped in CI.
- 3 `@Disabled` annotations, all on manual benchmarks. They run through `main()` or with JUnit's condition override.

## Policy

A test may be skipped in CI with `@DisabledIfEnvironmentVariable` when its result depends on the runner: probabilistic failure injection or GC behavior. The `disabledReason` must say which of these applies.

An assertion on wall-clock time, throughput or a heap or other host-dependent resource bound does not use the CI skip. It carries `@Tag("performance")`, which the default build and CI exclude and `-Pperformance` runs (Luciferase-8znoq.56, owner decision of 2026-12-17). A test that also checks correctness is split in two: the correctness half stays in the default run and in CI, the timing half is tagged. A `@Timeout` that only guards against a hang is not a performance assertion; give it a limit far above the expected run time.

```java
@DisabledIfEnvironmentVariable(named = "CI", matches = "true",
    disabledReason = "Flaky: probabilistic test with 30% packet loss")
@Test
void testFailureRecovery() {
    // Runs locally, skipped in CI
}
```

A test that only needs a fixed clock should use `TestClock` instead of a CI skip. Clock injection is described in [H3_DETERMINISM_EPIC.md](H3_DETERMINISM_EPIC.md).

Manual benchmarks use class- or method-level `@Disabled` with a reason that says how to run them.

## Inventory

The 22 files that carry `@DisabledIfEnvironmentVariable`, relative to `simulation/src/test/java/com/hellblazer/luciferase/simulation/`:

```
animation/VolumeAnimatorGhostTest.java
bubble/EntityRetentionTest.java
bubble/FourBubbleGridMigrationTest.java
bubble/MultiBubbleSimulationTest.java
bubble/SimulationBubblePerformanceTest.java
bubble/SimulationBubbleTest.java
causality/EntityMigrationStateMachineConcurrencyTest.java
causality/EntityMigrationTimeoutIntegrationTest.java
distributed/grid/GridMultiBubbleSimulationTest.java
distributed/grid/MultiBubbleGhostSyncTest.java
distributed/grid/MultiBubbleLoadTest.java
distributed/grid/PerformanceBenchmark.java
distributed/integration/GCPauseMeasurementTest.java
distributed/integration/HeapMonitorTest.java
distributed/migration/MigrationOracleTest.java
distributed/migration/OptimisticMigratorTest.java
distributed/network/FailureRecoveryTest.java
examples/TwoNodeExampleTest.java
ghost/P2PGhostChannelTest.java
lifecycle/LifecycleCoordinatorTest.java
viz/render/EntityStreamConsumerTest.java
von/transport/SocketTransportCompositionTest.java
```

Run this to list the exact reasons:

```bash
grep -rn -A3 "@DisabledIfEnvironmentVariable" simulation/src/test/java
```

The three `@Disabled` benchmarks:

- `von/SpatialNeighborIndexBaselineBenchmark.java` (JMH benchmark, run manually)
- `von/TetreeKNearestColdCacheBenchmark.java` (JMH benchmark, run manually)
- `animation/VolumeAnimatorBenchmark.java` (performance benchmark, run manually)
## Review

Re-count the annotations when this document is updated. The count is `grep -rn "@DisabledIfEnvironmentVariable" simulation/src/test/java | wc -l`.
