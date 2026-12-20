# Disabled Tests Policy - Simulation Module

**Last Updated**: 2026-12-20
**Status**: Current. The inventory is `.github/ci-gated-tests.json`, generated from the test sources and checked by `scripts/check_ci_coverage.py`.
**Scope**: Simulation module. The project-wide policy is in [TEST_FRAMEWORK_GUIDE.md](../../TEST_FRAMEWORK_GUIDE.md#flaky-test-handling).

## Summary

On 2026-12-20 the simulation test tree had 36 `@DisabledIfEnvironmentVariable(named = "CI", ...)` annotations in 26 test files, and one more file that reads the `CI` environment variable itself. Across all modules the inventory holds 76 files: simulation 27, render 23, lucien 15, portal 10, common 1 (78 annotations and 46 reads of `CI` or `GITHUB_ACTIONS`). These tests run locally and are skipped in CI. 3 `@Disabled` annotations remain, all on manual benchmarks; they run through `main()` or with JUnit's condition override.

## Inventory and its check

`.github/ci-gated-tests.json` lists every test source file, in every module, that skips itself under CI, with the number of annotations, the number of reads of `CI` or `GITHUB_ACTIONS`, and each annotation's `disabledReason`. `scripts/check_ci_coverage.py` (run first in the compile job of `maven.yml`) regenerates the list from the sources and fails when a file is missing from the inventory, is listed but no longer gated, or has a different count or reason, and when a `@DisabledIfEnvironmentVariable(named = "CI")` has no `disabledReason`. After adding or changing a gate run:

```bash
scripts/check-ci-coverage.sh --write-ci-gates
```

and commit the file. The list is also how to find the reasons: read the `reasons` of an entry, or `grep -rn -A3 "@DisabledIfEnvironmentVariable" simulation/src/test/java`.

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

The three `@Disabled` benchmarks:

- `von/SpatialNeighborIndexBaselineBenchmark.java` (JMH benchmark, run manually)
- `von/TetreeKNearestColdCacheBenchmark.java` (JMH benchmark, run manually)
- `animation/VolumeAnimatorBenchmark.java` (performance benchmark, run manually)

## Review

Regenerate `.github/ci-gated-tests.json` when a gate is added, changed or removed; the check fails until it is. `grep -rn "@DisabledIfEnvironmentVariable" simulation/src/test/java | wc -l` counts a javadoc mention and the name inside a `disabledReason` string as well, so it is higher than the inventory.
