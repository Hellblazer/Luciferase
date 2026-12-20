# Disabled Tests Policy - Simulation Module

**Last Updated**: 2026-12-20
**Status**: Current. The `@Disabled` inventory was counted on 2026-12-20; the `@DisabledIfEnvironmentVariable` inventory on 2026-12-18.
**Scope**: Simulation module. The project-wide policy is in [TEST_FRAMEWORK_GUIDE.md](../../TEST_FRAMEWORK_GUIDE.md#flaky-test-handling).

## Summary

On 2026-12-20 the simulation test tree had:

- 24 `@DisabledIfEnvironmentVariable(named = "CI", ...)` annotations in 20 test files, counted on 2026-12-20 (31 in 21 on 2026-12-18; `SimulationBubbleTest` lost the gate of its 31 s cleanup test, which two deterministic tests replaced, and `LifecycleCoordinatorTest` lost its six under Luciferase-8znoq.72: the timing tests are tagged `performance`, and the race test, whose fully qualified gate the pattern did not count, runs everywhere), counted with the pattern `scripts/check_ci_coverage.py` uses (`CI_GATE`, applied to the source with comments removed). `TwoNodeExampleTest` lost its gate under Luciferase-8znoq.59. These tests run locally and are skipped in CI.
- `@Disabled` annotations: see [@Disabled sites](#disabled-sites).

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

Manual benchmarks use class- or method-level `@Disabled` with a reason that says how to run them.

## Inventory

The 20 files that carry `@DisabledIfEnvironmentVariable`, relative to `simulation/src/test/java/com/hellblazer/luciferase/simulation/`:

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
viz/render/EntityStreamConsumerTest.java
von/transport/SocketTransportCompositionTest.java
```

Run this to list the exact reasons:

```bash
grep -rn -A3 "@DisabledIfEnvironmentVariable" simulation/src/test/java
```

## @Disabled sites

Counted on 2026-12-20 with a pattern that matches both spellings, `@Disabled(` and the fully qualified `@org.junit.jupiter.api.Disabled(`. A grep for `@Disabled` alone misses four of the seven.

```bash
git grep -nE "@(org\.junit\.jupiter\.api\.)?Disabled\(" -- simulation/src/test/java
```

Paths are relative to `simulation/src/test/java/com/hellblazer/luciferase/simulation/`.

| Site | Level | Reason on the annotation | State |
|------|-------|--------------------------|-------|
| `animation/VolumeAnimatorBenchmark.java` | class | Performance benchmarks, run manually | manual benchmark |
| `bubble/MultiBubbleSimulationGhostSyncTest.java` (two tests) | method | Long-running memory test, and large-scale performance test; enable manually | manual benchmarks |
| `von/SpatialNeighborIndexBaselineBenchmark.java` | method | JMH benchmark, run through `main()` or with `-Djunit.jupiter.conditions.deactivate=*` | manual benchmark |
| `von/TetreeKNearestColdCacheBenchmark.java` | method | JMH benchmark, run through `main()` or with `-Djunit.jupiter.conditions.deactivate=*` | manual benchmark |
| `topology/BubbleMergerTest.java` (`testMergeDetectsDuplicates`) | method | "EntityAccountant prevents registering same entity in multiple bubbles" | the reason is wrong: `EntityAccountant.register` accepts one entity id under two bubbles, and the test only skips registering the duplicate. The test and `BubbleMerger` belong to PR 388 |
| `viz/render/RegionStreamerValidationTest.java` (`testValidMessage_NoError`) | method | "TODO: Investigate session state interaction between tests" | no bead named; Luciferase-8znoq.39 covers disabled reasons without an owner |

The last two rows are not manual benchmarks, so each needs a decision: a `@Disabled` that names a missing feature says which, and a stale reason means the test is enabled or deleted. Luciferase-e1pb1 enabled `BubbleMoverTest.testMoveOfEmptyBubbleFailsAsNotYetImplemented`, whose disabled reason had gone stale. `topology/MoveIntegrationTest` was deleted under Luciferase-e1pb1 (owner decision 2026-12-20): relocation is not implemented and nothing plans it, so its six tests could not pass. The other modules have their own `@Disabled` sites; this list covers simulation only.

## Review

Re-count the annotations when this document is updated. `grep -rn "@DisabledIfEnvironmentVariable" simulation/src/test/java | wc -l` gives 33 on 2026-12-18, because it also counts a javadoc mention (`MultiBubbleSimulationTest`) and the name inside a `disabledReason` string (`P2PGhostChannelTest`, an annotation already counted); the 31 above does not.
