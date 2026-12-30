# Disabled Tests Policy

**Last Updated**: 2026-12-20
**Status**: Current. The inventory is `.github/ci-gated-tests.json`, generated from the test sources and checked by `scripts/check_ci_coverage.py` (check 13).
**Scope**: Every module. The project-wide policy is in [TEST_FRAMEWORK_GUIDE.md](../../TEST_FRAMEWORK_GUIDE.md#flaky-test-handling) and in CLAUDE.md, "Timing-Dependent and Flaky Tests".

## Summary

A test does not execute in CI when it carries a `@DisabledIfEnvironmentVariable(named = "CI")`, an unconditional `@Disabled`, an `@EnabledIfEnvironmentVariable` for a variable CI does not set (`RUN_GPU_TESTS`, `GPU_VENDOR`), `@RequiresJavaFX`, or a platform or version condition (`@DisabledOnOs`, `@EnabledOnOs`, `@DisabledOnJre`, `@EnabledOnJre`, `@EnabledForJreRange`, `@DisabledForJreRange`, `@EnabledIfSystemProperty`, `@DisabledIfSystemProperty`, `@EnabledInNativeImage`, `@DisabledInNativeImage`, `@EnabledIf`, `@DisabledIf`); when it reads `CI` or `GITHUB_ACTIONS` itself (`System.getenv` or `CIEnvironmentCheck.isRunningInCI()`) and returns early; or when it skips through `Assumptions.assumeTrue`, `assumeFalse`, `assumingThat` or `abort` on a hardware probe (an OpenCL, GPU, GLFW, display or vendor check).

On 2026-12-20 the inventory held 62 files: render 35, portal 10, simulation 9, lucien 7, common 1. They carry 12 `@DisabledIfEnvironmentVariable(named = "CI")` annotations in 10 files, 10 reads of `CI` in 7 files, 22 `@Disabled` in 15 files, 160 `@EnabledIfEnvironmentVariable` in 26 files (almost all in the GPU classes of render), 3 `@RequiresJavaFX`, 31 hardware assumptions in 14 files and 18 platform or version conditions in 3 files. Two more reads, in `GLInitFailurePolicy` and its test, choose between failing and skipping for tests that run in CI; they carry a `// ci-policy-read: <reason>` comment and are counted, not recorded. The marker is refused when the method that holds the read, or a method in the same file that calls it, can also skip (`assumeTrue`, `abort`, a bare `return;`).

Four entries are helpers with no `@Test` of their own: `CIEnvironmentCheck`, `JavaFXTestBase`, `JavaFXTestCondition` and `GPUTestExtension`. They are listed because the scan matches the source forms, so the heading below says "each file with one of these forms", not "each test that does not run". Of the 38 classes that executed 0 tests on main run 50617075626 of 2026-12-20, 14 now execute tests in CI (`GPUVendorDetectorTest`, `TetrahedralForestE2ETest`, `bubble.EntityRetentionTest`, `GCPauseMeasurementTest`, `EntityStreamConsumerTest`, and in render `DAGOpenCLRendererBuildOptionsTest`, `ESVOOpenCLRendererBuildOptionsTest`, `ESVOStackOptimizationTest`, `StackDepthOverflowTest`, `DAGRayTraversalKernelTest`, `StreamCPhase5aValidationTest`, `DAGOpenCLRendererBeamIntegrationTest`, `F314MultiVendorValidationTest`, `GPUAddressingModeTest`), one is tagged `performance` (`DAGBaselineProfileTest`), and the other 23 were in the inventory when it was first written. Eight entries have left it since, because none of their tests skips itself any more (`BubbleMergerTest`, `HeapMonitorTest`, `MultiBubbleGhostSyncTest`, `MultiBubbleLoadTest`, `SocketTransportCompositionTest`, `LifecycleCoordinatorTest`, `P443DistributedFailureScenarioTest`, and `SimulationBubbleTest`, which lost its last gate). A ninth, `GLComputeTestSupport`, left when its annotation, which gated nothing, was removed.

The gates that PRs 383, 386, 388 and 390 removed took their entries out of the inventory when `scripts/check-ci-coverage.sh --write-ci-gates` was run on the branch that combines them. Five multiprocess entries (`ByzantineNodeTest`, `NetworkPartitionTest`, `ProcessCrashTest`, `ThreeProcessTopologyTest`, `TwoProcessMigrationTest`) had their reason text changed by PR 384 (merged).

Every entry has a `decision` that says why the test may stay out of CI. It starts with `proposed:` while it is the author's proposal, and with `accepted:` and ends with `(owner, <date>)` once the owner has agreed to it. Merging a PR that carries a proposal does not accept it, and the owner may send any entry back. On 2026-12-22 the owner accepted 25 entries (JavaFX toolkit, child JVMs the weekly run covers, helpers, manual benchmarks and JMH runners, macOS-only skips, the node viewer test) and did not accept the GPU gates: hellmini and qwent have GPUs and can run those tests as self-hosted runners on a schedule. Regenerating the file turns an accepted decision back into a proposal, without the owner mark, when any count or reason text of its gate has changed, a removed gate included: the owner accepted the gate as it was. A test that can run in CI is fixed and leaves the list: a timing bound takes `@Tag("performance")`, a sleep becomes a latch or a long poll, a random failure source gets a seed. Luciferase-8znoq.61 removed 53 CI-gate annotations from 42 test files (82 on main, 29 after it, 12 on the branch that combines it with PRs 386, 388, 390 and 393, which removed gates of their own), and fixed or tagged the tests the 2026-12-20 reviews named. Luciferase-8znoq.72 (PR 386) tagged the timing tests of `LifecycleCoordinatorTest` `performance` and removed its six gates (the race test, whose fully qualified gate the pattern did not count, runs everywhere), and `SimulationBubbleTest` lost the gate of its 31 s cleanup test, which two deterministic tests replaced.

## The `javafx` tag

A `@Tag("javafx")` is not one of the gates above and is not in the inventory: `maven.yml` excludes the tag from portal, and `.github/workflows/weekly-javafx.yml` runs those tests weekly on hellmini with the native toolkit. Two tagged test classes, `ViewportControllerTest` and `MetricsIntegrationTest`, are also in the inventory (as is their tagged helper `JavaFXTestBase`): that job's `CI: 'false'` lifts their `@DisabledIfEnvironmentVariable(named = "CI")`, which still holds everywhere `CI=true`, the weekly performance run included.

## Inventory and its check

`.github/ci-gated-tests.json` lists each test source file, in every module, with one of the forms above (a test that does not execute in CI, or a helper that holds them). Each entry has the counts per kind (`annotations`, `env_reads`, `disabled`, `enabled_if_env`, `requires_javafx`, `assumes`, `conditions`), the reason text of each annotation in source order, and the hand-written `decision`. `scripts/check_ci_coverage.py` (run first in the compile job of `maven.yml`) regenerates the facts from the sources and fails when a file is missing from the inventory, is listed but has nothing left to skip, has a different count or reason, has no decision, or has a `@DisabledIfEnvironmentVariable(named = "CI")` without a `disabledReason`. After adding or changing a gate run:

```bash
scripts/check-ci-coverage.sh --write-ci-gates
```

It keeps the decision of each entry, drops entries whose tests no longer skip, and lists the entries that still need a decision. Add the decision (`"proposed: <why>"`) by hand and commit the file. Only the owner's agreement changes `proposed:` to `accepted:`.

## GPU tests

A GPU test skips on a GitHub-hosted runner and runs in one of these places (Luciferase-8znoq.71):

- `.github/workflows/weekly-gpu.yml`, Saturdays 14:00 UTC and on manual dispatch, on hellmini (Apple GPU, OpenCL). The job sets `CI=false`, `RUN_GPU_TESTS=true` and `GPU_VENDOR=Apple`, which opens the gates without changing a test. The classes it runs, and how many tests of each must execute and how many skip, are in `.github/gpu-test-floors.json`; `scripts/gpu_test_floors.py` fails the job on a failing test or a count that differs. `scripts/check_ci_coverage.py` fails a change that adds a GPU-gated test class to `render` or `portal` without naming it in that file, under `classes` or, with the reason the job does not run it, under `not_run`. It reads the class's own source for the gates listed as check 18 in its docstring; a gate hidden in a helper of another file is not seen. The job leaves out the tests tagged `wall-clock` (bounds on elapsed time and frame rate, also tagged `performance`), which run under `-Pperformance` with `RUN_GPU_TESTS=true`.
- `.github/workflows/weekly-performance.yml`, Sundays 12:00 UTC and on manual dispatch, on hellmini. It sets `RUN_GPU_TESTS=true` (owner, 2026-12-23), so the performance-tagged, GPU-gated tests of `render` run there, the `wall-clock` bounds among them. It leaves `CI=true` and sets no `GPU_VENDOR`.
- The `mesa-software-test` job of `gpu-shader-validation.yml`, under Mesa software OpenGL: the OpenGL compute and ESVT shader tests, which need more than the OpenGL 4.1 of macOS.
- Nowhere: the tests that need an NVIDIA, AMD or Intel GPU. qwent has an NVIDIA GPU but no runner label in this repository.

## Policy

A test may be skipped in CI with `@DisabledIfEnvironmentVariable` when it needs something the runner cannot supply (a GPU, which a GitHub-hosted runner lacks: such a test runs on a self-hosted GPU runner on a schedule, see GPU tests below, and its entry stays a proposal, owner decision of 2026-12-22; a display, child JVMs the weekly run covers, or child-JVM start-up and scheduling on a shared runner: the five multiprocess classes in `simulation/src/integration-test`, described at the end of this document) or when its failure comes from inherent non-determinism that is not a timing bound, such as random failure injection or packet loss. The `disabledReason` says which. Seed the generator first: a seeded `Random` or `FakeNetworkChannel.setSeed` makes the failure sequence reproducible and the test runs everywhere.

An assertion on wall-clock time, throughput or a heap or other host-dependent resource figure, including a heap or GC figure, carries `@Tag("performance")`, which the default build and CI exclude and `-Pperformance` runs (Luciferase-8znoq.56, owner decision of 2026-12-17). It needs no CI skip. A test that also checks correctness is split in two: the correctness half stays in the default run and in CI, the timing half is tagged. A `@Timeout` that only guards against a hang is not a performance assertion; give it 60 s.

A test that waits for another thread polls with a deadline of 10 s or uses a latch; it does not sleep a fixed interval and then assert. A test that needs a fixed clock uses `TestClock` ([H3_DETERMINISM_EPIC.md](H3_DETERMINISM_EPIC.md)).

The multiprocess integration tests (`simulation/src/integration-test`) are skipped in the PR build and run once a week by `.github/workflows/weekly-integration.yml` through failsafe with `CI=false`. A failure there fails the weekly run. Their `disabledReason` text points to this file (PR 384); Luciferase-8znoq.54 is the open bead for the weekly job and its flakiness.

## `@Disabled` sites

Unconditional `@Disabled` annotations are listed here with their reasons; the inventory holds the same text. List them with the scan that the inventory uses (comments and string contents ignored):

```bash
python3 -I -c "import json; d = json.load(open('.github/ci-gated-tests.json'))['files']; print(sum(v['disabled'] for v in d.values()), 'sites in', sum(1 for v in d.values() if v['disabled']), 'files')"
```

or, for a rough text search that also finds imports and comments, with both spellings (a grep for `@Disabled` alone misses the fully qualified `@org.junit.jupiter.api.Disabled(`): `git grep -nE '@(org\.junit\.jupiter\.api\.)?Disabled\b' -- '*.java'`.

On 2026-12-23 there are 4 sites in 4 files:

| Module | File | Sites | Reason |
| --- | --- | --- | --- |
| lucien | `DSOCBenchmarkRunner.java` | 1 | Manual benchmark - run explicitly when needed |
| lucien | `DSOCPerformanceBenchmark.java` | 1 | JMH benchmark - run manually |
| simulation | `SpatialNeighborIndexBaselineBenchmark.java` | 1 | JMH benchmark — run manually via main() or -Djunit.jupiter.conditions.deactivate=* |
| simulation | `TetreeKNearestColdCacheBenchmark.java` | 1 | JMH benchmark — run manually via main() or -Djunit.jupiter.conditions.deactivate=* |

No `@Disabled` site is left in `render`. The four in `GPUAddressingModeTest` were removed on 2026-12-23: the tests never initialized their renderer, and with that fixed they run on a device.

`BeyRefinementValidationTest` and `TetGeometricSubdivisionTest` are enabled: their reasons were stale, since the Tet types were aligned with t8code dtet (`T8codeDtetOracleTest`), and the stale `testSubdivisionCoordinatesMethod` became `testSubdivisionCoordinatesMatchCoordinates` (`subdivisionCoordinates()` now delegates to `coordinates()`). The containment test runs for all six types at six levels and the round trip follows seeded descents to level 20. `ConcurrentAccessTest.multipleSeparateSessions` is enabled with a seeded `Random` and with failures, stack frames included, reported in the assertion messages; its original failure did not reproduce in 2000 repetitions of five sessions, nor in 270 fresh-JVM first-use races of five Tetrees, with and without CPU load. Reading the server found a different race, fixed with `deleteRacingWithTouchesLeavesNoSession`: a request that touched a session put it back after a racing DELETE had removed it. PR 388 enabled `BubbleMergerTest.testMergeDetectsDuplicates` (Luciferase-fy4fu; its reason, that `EntityAccountant` prevents registering one entity in two bubbles, had gone stale). PR 393 enabled `BubbleMoverTest.testMoveOfEmptyBubbleFailsAsNotYetImplemented` (now `testMoveOfEmptyBubbleFailsForWantOfBounds`), and deleted `ESVOCrossValidationTest` and `topology/MoveIntegrationTest` (owner decision 2026-12-20: relocation is not implemented and nothing plans it, so the six tests could not pass).

## Review

Regenerate `.github/ci-gated-tests.json` when a gate is added, changed or removed; the check fails until it is. `grep -rn "@DisabledIfEnvironmentVariable" simulation/src/test/java | wc -l` counts a javadoc mention and the name inside a `disabledReason` string as well, so it is higher than the inventory.

## Multiprocess integration tests (`simulation/src/integration-test`)

Five classes under `simulation/src/integration-test/java/com/hellblazer/luciferase/simulation/integration/multiprocess/` start child JVMs, kill or isolate them, and assert on what the survivors see: `ByzantineNodeTest`, `NetworkPartitionTest`, `ProcessCrashTest`, `ThreeProcessTopologyTest` and `TwoProcessMigrationTest`. They are failsafe integration tests (`@Tag("integration")`), so `mvn test` and the CI jobs in `maven.yml` never select them, and each also carries `@DisabledIfEnvironmentVariable(named = "CI", matches = "true", ...)`.

Why they are skipped under `CI=true`: the time a child JVM takes to start, bind its port and reach READY, and the time a killed node takes to be seen as gone, depend on the scheduling of a shared 4-vCPU runner. The assertions wait for those events with fixed deadlines, so a slow start looks like a protocol failure. The skip says nothing about the code being correct.

Where they run: `.github/workflows/weekly-integration.yml` runs `failsafe:integration-test failsafe:verify -pl simulation` once a week (Sundays 05:17 UTC) with `CI: 'false'` set on the job, which overrides the runner's `CI=true` so the annotation does not skip them. They run nowhere else in CI.

Rerun-once rule: the weekly run passes `-Dfailsafe.rerunFailingTestsCount=1`. A test that fails and passes on the rerun is a flaky pass: it does not fail the job, and the job summary lists it ("Report flaky passes"). A test that fails twice fails the job.

What a red weekly run means: a test failed twice in a row on a quiet runner, so treat it as a real defect until shown otherwise: read the failsafe report, run the class by hand on a lab host (`lab-remote --host hellmini -c lab-mac-m`), and file the cause. A flaky pass is a sign that a deadline is tight; if the same test shows one in two weekly runs in a row, look for the cause (a missing readiness wait, a port that is not released) and do not widen the deadline. Do not remove the skip to make the pull request run them: the cost and the noise belong to the weekly run.

The `disabledReason` of each of the five classes ends with "See simulation/doc/DISABLED_TESTS_POLICY.md."
