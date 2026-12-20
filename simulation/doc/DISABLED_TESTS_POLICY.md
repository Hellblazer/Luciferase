# Disabled Tests Policy

**Last Updated**: 2026-12-20
**Status**: Current. The inventory is `.github/ci-gated-tests.json`, generated from the test sources and checked by `scripts/check_ci_coverage.py` (check 13).
**Scope**: Every module. The project-wide policy is in [TEST_FRAMEWORK_GUIDE.md](../../TEST_FRAMEWORK_GUIDE.md#flaky-test-handling) and in CLAUDE.md, "Timing-Dependent and Flaky Tests".

## Summary

A test does not execute in CI when it carries a `@DisabledIfEnvironmentVariable(named = "CI")`, an unconditional `@Disabled`, an `@EnabledIfEnvironmentVariable` for a variable CI does not set (`RUN_GPU_TESTS`), or `@RequiresJavaFX`, when it reads `CI` or `GITHUB_ACTIONS` itself (`System.getenv` or `CIEnvironmentCheck.isRunningInCI()`) and returns early, or when it skips through `Assumptions.assumeTrue` or `assumeFalse` on a hardware probe (an OpenCL, GPU, GLFW, display or vendor check). On 2026-12-20 the inventory held 81 files: render 42, simulation 19, portal 10, lucien 9, common 1. They carry 38 `@DisabledIfEnvironmentVariable(named = "CI")` annotations, 10 reads of `CI`, 30 `@Disabled` in 21 files, 160 `@EnabledIfEnvironmentVariable` (almost all in the GPU classes of render), 3 `@RequiresJavaFX` and 31 hardware assumptions in 14 files. Two more reads, in `GLInitFailurePolicy` and its test, choose between failing and skipping for tests that run in CI; they carry a `// ci-policy-read: <reason>` comment and are counted, not recorded.

Five entries are helpers with no `@Test` of their own: `CIEnvironmentCheck`, `JavaFXTestBase`, `JavaFXTestCondition`, `GPUTestExtension` and `GLComputeTestSupport`. They are listed because the scan matches the source forms, so the heading below says "each file with one of these forms", not "each test that does not run". The 38 classes that executed 0 tests on main run 50617075626 of 2026-12-20 are not the inventory: 31 of them are in it, six now run in CI and one is tagged `performance`.

Entries whose gate another open PR removes carry a decision that names that PR (383, 386, 388, 390); the PR regenerates its entry when it merges.

Every entry has a `decision` that starts with `accepted:` and says why the test may stay out of CI. A test that can run in CI is fixed and leaves the list: a timing bound takes `@Tag("performance")`, a sleep becomes a latch or a long poll, a random failure source gets a seed. Luciferase-8znoq.61 fixed the ones the 2026-12-20 review named and removed 24 gates that the tag or an exclude already made redundant.

## Inventory and its check

`.github/ci-gated-tests.json` lists each test source file, in every module, with one of the forms above (a test that does not execute in CI, or a helper that holds them). Each entry has the counts per kind (`annotations`, `env_reads`, `disabled`, `enabled_if_env`, `requires_javafx`, `assumes`), the reason text of each annotation in source order, and the hand-written `decision`. `scripts/check_ci_coverage.py` (run first in the compile job of `maven.yml`) regenerates the facts from the sources and fails when a file is missing from the inventory, is listed but has nothing left to skip, has a different count or reason, has no decision, or has a `@DisabledIfEnvironmentVariable(named = "CI")` without a `disabledReason`. After adding or changing a gate run:

```bash
scripts/check-ci-coverage.sh --write-ci-gates
```

It keeps the decision of each entry, drops entries whose tests no longer skip, and lists the entries that still need a decision. Add the decision (`"accepted: <why>"`) by hand and commit the file.

## Policy

A test may be skipped in CI with `@DisabledIfEnvironmentVariable` when it needs something the runner cannot supply (a GPU, a display, child JVMs the weekly run covers) or when its failure comes from inherent non-determinism that is not a timing bound, such as random failure injection or packet loss. The `disabledReason` says which. Seed the generator first: a seeded `Random` or `FakeNetworkChannel.setSeed` makes the failure sequence reproducible and the test runs everywhere.

An assertion on wall-clock time, throughput or a heap or other host-dependent resource figure, including a heap or GC figure, carries `@Tag("performance")`, which the default build and CI exclude and `-Pperformance` runs (Luciferase-8znoq.56, owner decision of 2026-12-17). It needs no CI skip. A test that also checks correctness is split in two: the correctness half stays in the default run and in CI, the timing half is tagged. A `@Timeout` that only guards against a hang is not a performance assertion; give it 60 s.

A test that waits for another thread polls with a deadline of 10 s or uses a latch; it does not sleep a fixed interval and then assert. A test that needs a fixed clock uses `TestClock` ([H3_DETERMINISM_EPIC.md](H3_DETERMINISM_EPIC.md)).

The multiprocess integration tests (`simulation/src/integration-test`) are skipped in the PR build and run once a week by `.github/workflows/weekly-integration.yml` through failsafe with `CI=false`. A failure there fails the weekly run.

## `@Disabled` sites

Unconditional `@Disabled` annotations are listed here with their reasons; the inventory holds the same text. List them with the scan that the inventory uses (comments and string contents ignored):

```bash
python3 -I -c "import json; d = json.load(open('.github/ci-gated-tests.json'))['files']; print(sum(v['disabled'] for v in d.values()), 'sites in', sum(1 for v in d.values() if v['disabled']), 'files')"
```

or, for a rough text search that also finds imports and comments: `git grep -nE '@(org\.junit\.jupiter\.api\.)?Disabled\b' -- '*.java'`.

On 2026-12-20 there were 30 sites in 21 files:

| Module | File | Sites | Reason |
| --- | --- | --- | --- |
| lucien | `PhaseA2FaultTolerantDistributedForestTest.java` | 1 | Failover coordinator not yet implemented |
| lucien | `DSOCBenchmarkRunner.java` | 1 | Manual benchmark - run explicitly when needed |
| lucien | `DSOCPerformanceBenchmark.java` | 1 | JMH benchmark - run manually |
| lucien | `BeyRefinementValidationTest.java` | 1 | t8code has known parent-child consistency issues |
| lucien | `TetGeometricSubdivisionTest.java` | 2 | t8code geometric subdivision has known containment issues |
| lucien | `TetreeSFCRayTraversalTest.java` | 1 | Performance tests disabled in CI - enable manually for benchmarking |
| portal | `ConcurrentAccessTest.java` | 1 | Flaky concurrent test: Race condition where one of five concurrent sessions intermittently fails under load |
| render | `BatchKernelValidationTest.java` | 1 | ByteBuffer epsilon tolerance comparison needs refinement - skipping for now |
| render | `DAGTraversalCorrectnessTest.java` | 2 | Tree depth calculation has issues with complex tree structures in test infrastructure |
| render | `GPUAddressingModeTest.java` | 4 | GPU tests require OpenGL context and OpenCL hardware not available in CI; GPU tests require OpenCL hardware not available in CI |
| render | `ESVOAlgorithmValidationTest.java` | 1 | Pending gpu-framework integration - OpenCL not functional on Apple Silicon |
| render | `ESVOCrossValidationTest.java` | 3 | GPU context methods not available in base class |
| render | `Phase5a5BenchmarkTest.java` | 2 | CameraMovementScene generates identical static frames — cache-hit/invalidation assertions require real camera movement; see CameraMovementScene.generateFrames() TODO |
| simulation | `VolumeAnimatorBenchmark.java` | 1 | Performance benchmarks - run manually |
| simulation | `MultiBubbleSimulationGhostSyncTest.java` | 2 | Long-running memory test - enable manually for performance validation; Large-scale performance test - enable manually for stress testing |
| simulation | `BubbleMergerTest.java` | 1 | EntityAccountant prevents registering same entity in multiple bubbles - duplicate scenario not realistic |
| simulation | `BubbleMoverTest.java` | 1 | Empty bubble handling not implemented in MVP - TODO for Phase 9D |
| simulation | `MoveIntegrationTest.java` | 1 | BubbleMover relocation is deferred / not yet implemented (Luciferase-0frcy.123). These end-to-end move tests assert a successful relocation that does not occur; re-enable when bubble re-keying lands. Unit contract is covered by BubbleMoverTest (deferred-failure assertions). |
| simulation | `RegionStreamerValidationTest.java` | 1 | TODO: Investigate session state interaction between tests |
| simulation | `SpatialNeighborIndexBaselineBenchmark.java` | 1 | JMH benchmark — run manually via main() or -Djunit.jupiter.conditions.deactivate=* |
| simulation | `TetreeKNearestColdCacheBenchmark.java` | 1 | JMH benchmark — run manually via main() or -Djunit.jupiter.conditions.deactivate=* |

## Review

Regenerate `.github/ci-gated-tests.json` when a gate is added, changed or removed; the check fails until it is. `grep -rn "@DisabledIfEnvironmentVariable" simulation/src/test/java | wc -l` counts a javadoc mention and the name inside a `disabledReason` string as well, so it is higher than the inventory.
