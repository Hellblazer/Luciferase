# Disabled Tests Policy - Simulation Module

**Last Updated**: 2026-12-20
**Status**: Current. Inventory counted from `simulation/src/test` on 2026-12-20.
**Scope**: Simulation module. The project-wide policy is in [TEST_FRAMEWORK_GUIDE.md](../../TEST_FRAMEWORK_GUIDE.md#flaky-test-handling).

## Summary

On 2026-12-20 the simulation test tree had:

- 31 `@DisabledIfEnvironmentVariable(named = "CI", ...)` annotations in 21 test files, counted with the pattern `scripts/check_ci_coverage.py` uses (`CI_GATE`, applied to the source with comments removed). `TwoNodeExampleTest` lost its gate under Luciferase-8znoq.59. These tests run locally and are skipped in CI.
- 4 `@Disabled` annotations (a grep for `@Disabled` alone misses `MoveIntegrationTest`, which writes `@org.junit.jupiter.api.Disabled`). Three are on manual benchmarks, which run through `main()` or with JUnit's condition override. The fourth is class-level on `topology/MoveIntegrationTest`: `BubbleMover.execute()` returns failure until a bubble can be re-keyed in the tetree grid, and these end-to-end tests assert a successful relocation. They come back when relocation is implemented; `BubbleMoverTest` and `TopologyExecutorTest` hold the failure-path contract meanwhile.

## Policy

A test may be skipped in CI with `@DisabledIfEnvironmentVariable` when its result depends on the runner: probabilistic failure injection or GC behavior. The `disabledReason` must say which of these applies.

An assertion on wall-clock time, throughput or a heap or other host-dependent resource bound carries `@Tag("performance")`, which the default build and CI exclude and `-Pperformance` runs (Luciferase-8znoq.56, owner decision of 2026-12-17). It needs no CI skip: the tag already keeps it out of the PR build (`maven.yml`); the weekly workflow runs one tagged class by name. A test that also checks correctness is split in two: the correctness half stays in the default run and in CI, the timing half is tagged. A `@Timeout` that only guards against a hang is not a performance assertion; give it a limit far above the expected run time (60 s for the 5 s guards).

Eight tests that were already CI-skipped for a timing or heap reason now carry both the tag and the skip, and the skip is redundant there: `VolumeAnimatorGhostTest.testNoPerformanceRegression`, `FourBubbleGridMigrationTest.testGridPerformance`, `GridMultiBubbleSimulationTest.testRunFor100Ticks`, `SimulationBubblePerformanceTest.benchmarkSingleBubblePerformance`, `MultiBubbleSimulationTest.testMemoryStability_1000Ticks_Under100mbGrowth`, `MultiBubbleSimulationTest.testLargePopulation_500Entities_deterministicConservation`, `EntityMigrationTimeoutIntegrationTest.testTimeoutPerformanceScalingCheck`, and `EntityRetentionTest.testPerformance1000Entities` (its class is skipped in CI for a hang reason as well, so that gate stays).

```java
@DisabledIfEnvironmentVariable(named = "CI", matches = "true",
    disabledReason = "Flaky: probabilistic test with 30% packet loss")
@Test
void testFailureRecovery() {
    // Runs locally, skipped in CI
}
```

A test that only needs a fixed clock should use `TestClock` instead of a CI skip. Clock injection is described in [H3_DETERMINISM_EPIC.md](H3_DETERMINISM_EPIC.md).

Manual benchmarks use class- or method-level `@Disabled` with a reason that says how to run them. A `@Disabled` on anything else says which missing feature blocks the test; a test that is disabled for a reason that has gone stale gets enabled or deleted. Luciferase-e1pb1 did that for `BubbleMoverTest.testMoveRejectsEmptyBubble` (enabled, with the assertion corrected: a grid-created bubble has bounds before it holds an entity, so an empty bubble gets the unimplemented-relocation failure, not the "no bounds" one) and `BubbleMergerTest.testMergeDetectsDuplicates` (deleted: `EntityAccountant` cannot register one entity in two bubbles, so the scenario cannot be built through the public API).

## Inventory

The 21 files that carry `@DisabledIfEnvironmentVariable`, relative to `simulation/src/test/java/com/hellblazer/luciferase/simulation/`:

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
ghost/P2PGhostChannelTest.java
lifecycle/LifecycleCoordinatorTest.java
viz/render/EntityStreamConsumerTest.java
von/transport/SocketTransportCompositionTest.java
```

Run this to list the exact reasons:

```bash
grep -rn -A3 "@DisabledIfEnvironmentVariable" simulation/src/test/java
```

The `@Disabled` sites:

- `von/SpatialNeighborIndexBaselineBenchmark.java` (JMH benchmark, run manually)
- `von/TetreeKNearestColdCacheBenchmark.java` (JMH benchmark, run manually)
- `animation/VolumeAnimatorBenchmark.java` (performance benchmark, run manually)
- `topology/MoveIntegrationTest.java` (class-level, blocked on bubble relocation, see above)

## Review

Re-count the annotations when this document is updated. `grep -rn "@DisabledIfEnvironmentVariable" simulation/src/test/java | wc -l` gives 33 on 2026-12-18, because it also counts a javadoc mention (`MultiBubbleSimulationTest`) and the name inside a `disabledReason` string (`P2PGhostChannelTest`, an annotation already counted); the 31 above does not.
