# Disabled Tests Policy - Simulation Module

**Last Updated**: 2026-12-18
**Status**: Current. Inventory counted from `simulation/src/test` on 2026-12-18.
**Scope**: Simulation module. The project-wide policy is in [TEST_FRAMEWORK_GUIDE.md](../../TEST_FRAMEWORK_GUIDE.md#flaky-test-handling).

## Summary

On 2026-12-18 the simulation test tree had:

- 31 `@DisabledIfEnvironmentVariable(named = "CI", ...)` annotations in 21 test files, counted with the pattern `scripts/check_ci_coverage.py` uses (`CI_GATE`, applied to the source with comments removed). `TwoNodeExampleTest` lost its gate under Luciferase-8znoq.59. These tests run locally and are skipped in CI.
- 3 `@Disabled` annotations, all on manual benchmarks. They run through `main()` or with JUnit's condition override.

## Policy

A test may be skipped in CI with `@DisabledIfEnvironmentVariable` when its result depends on the runner and not on the code under test: probabilistic failure injection, GC behavior, or child-JVM start-up and scheduling on a shared runner (the five multiprocess classes in `simulation/src/integration-test`, described at the end of this document). The `disabledReason` must say which of these applies.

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

The three `@Disabled` benchmarks:

- `von/SpatialNeighborIndexBaselineBenchmark.java` (JMH benchmark, run manually)
- `von/TetreeKNearestColdCacheBenchmark.java` (JMH benchmark, run manually)
- `animation/VolumeAnimatorBenchmark.java` (performance benchmark, run manually)
## Review

Re-count the annotations when this document is updated. `grep -rn "@DisabledIfEnvironmentVariable" simulation/src/test/java | wc -l` gives 33 on 2026-12-18, because it also counts a javadoc mention (`MultiBubbleSimulationTest`) and the name inside a `disabledReason` string (`P2PGhostChannelTest`, an annotation already counted); the 31 above does not.

## Multiprocess integration tests (`simulation/src/integration-test`)

Five classes under `simulation/src/integration-test/java/com/hellblazer/luciferase/simulation/integration/multiprocess/` start child JVMs, kill or isolate them, and assert on what the survivors see: `ByzantineNodeTest`, `NetworkPartitionTest`, `ProcessCrashTest`, `ThreeProcessTopologyTest` and `TwoProcessMigrationTest`. They are failsafe integration tests (`@Tag("integration")`), so `mvn test` and the CI jobs in `maven.yml` never select them, and each also carries `@DisabledIfEnvironmentVariable(named = "CI", matches = "true", ...)`.

Why they are skipped under `CI=true`: the time a child JVM takes to start, bind its port and reach READY, and the time a killed node takes to be seen as gone, depend on the scheduling of a shared 4-vCPU runner. The assertions wait for those events with fixed deadlines, so a slow start looks like a protocol failure. The skip says nothing about the code being correct.

Where they run: `.github/workflows/weekly-integration.yml` runs `failsafe:integration-test failsafe:verify -pl simulation` once a week (Sundays 05:17 UTC) with `CI: 'false'` set on the job, which overrides the runner's `CI=true` so the annotation does not skip them. They run nowhere else in CI.

Rerun-once rule: the weekly run passes `-Dfailsafe.rerunFailingTestsCount=1`. A test that fails and passes on the rerun is a flaky pass: it does not fail the job, and the job summary lists it ("Report flaky passes"). A test that fails twice fails the job.

What a red weekly run means: a test failed twice in a row on a quiet runner, so treat it as a real defect until shown otherwise: read the failsafe report, run the class by hand on a lab host (`lab-remote --host hellmini -c lab-mac-m`), and file the cause. A flaky pass is a sign that a deadline is tight; if the same test shows one in two weekly runs in a row, look for the cause (a missing readiness wait, a port that is not released) and do not widen the deadline. Do not remove the skip to make the pull request run them: the cost and the noise belong to the weekly run.

The `disabledReason` of each of the five classes ends with "See simulation/doc/DISABLED_TESTS_POLICY.md."
