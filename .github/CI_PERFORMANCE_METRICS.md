# CI Performance Metrics

**Last Updated**: 2026-12-20
**Purpose**: Track GitHub Actions workflow performance over time

---

## Current Performance (Parallel Workflow)

### Overall Metrics

Measured 2026-12-20 over the seven successful main push runs of the latest window (run ids in the
fork-count section): compile 76 to 105 s (median 98 s); `test-other-modules` 353 to 575 s (median 436 s),
which is the critical path: compile, then `test-other-modules`, so a run is about 9 minutes end to end. Every
simulation batch finishes in under 4 minutes (batch 3, the longest, has a median of 186 s).

The figures below are from January 2026 and are kept as history. They describe the workflow of that month,
before the simulation batches were rebalanced and `lucien-distributed` and `render` grew:

| Metric (2026-01-13) | Value | Baseline | Improvement |
|---------------------|-------|----------|-------------|
| **Total Runtime** | 9-12 minutes | 20-30+ minutes | **3-4x faster** |
| **Compile Time** | 54 seconds | 10-12 minutes | **12-13x faster** |
| **Longest Test Batch** | 8-9 minutes (batches 2 and 4 then) | N/A (sequential) | Parallelized |
| **Feedback Loop** | ~12 minutes | ~25 minutes | **52% reduction** |

### Workflow Architecture

**Job Structure**:

- 1 `changes` job (about 10 s): classifies the changed files; a documentation-only change skips everything below except `build-status`
- 1 compile job (caches to SHA-specific key)
- 5 parallel test jobs (restore from compile cache; `test-batch-5` was folded into `test-batch-4` on 2026-12-20, Luciferase-8znoq.85, so the January and December tables below that list a batch 5 describe the former layout): `test-batch-1` to `test-batch-4` (each runs `-pl simulation -Pci-batch-N -Dtest.forks=4`) and `test-other-modules` (`-Dtest.forks=4`)
- 1 aggregator job, `build-status` (collects results; asserts that every test job was skipped on a documentation-only change)

**Total Jobs**: 9 (1 classifier + 7 execution + 1 status)

**Current `test-other-modules` module list** (`.github/workflows/maven.yml`, checked 2026-12-16): grpc, common, lucien, lucien-distributed, sentry, render, portal (dyada-java moved to its own repository, https://github.com/Hellblazer/dyada-java, on 2026-12-17). The run records below list the modules as they were on their dates, and they do not include `lucien-distributed`. Batch contents are in [TEST_FRAMEWORK_GUIDE.md](../TEST_FRAMEWORK_GUIDE.md#cicd-test-distribution).

---

## Recent CI Runs (Commits)

These two runs are from January 2026 (historical). For 2026-12-20 figures see the fork-count section.

### Run 1/5: commit 94e31da (2026-01-13)

**Title**: Fix CI: Remove non-existent modules from test-other-modules job
**Result**: PASS
**Total Runtime**: ~12 minutes

```
compile:             54s
test-batch-1:        1m7s   (bubble/behavior/metrics)
test-batch-2:        8m42s  (von/transport) ← longest pole
test-batch-3:        4m31s  (causality/migration)
test-batch-4:        8m28s  (distributed)
test-batch-5:        48s    (consensus/ghost)
test-other-modules:  3m15s  (grpc/common/lucien/sentry/render/portal/dyada-java)
build-status:        2s
```

**Notes**: First clean run after fixing non-existent module references (von, e2e-test, gpu-test-framework)

---

### Run 2/5: commit 8908d03 (2026-01-13)

**Title**: Document parallel CI workflow implementation in TDR
**Result**: PASS
**Total Runtime**: ~12 minutes

```
compile:             54s
test-batch-1:        46s    (bubble/behavior/metrics)
test-batch-2:        8m41s  (von/transport) ← longest pole
test-batch-3:        4m28s  (causality/migration)
test-batch-4:        8m22s  (distributed)
test-batch-5:        55s    (consensus/ghost)
test-other-modules:  3m29s  (grpc/common/lucien/sentry/render/portal/dyada-java)
build-status:        3s
```

**Notes**: Consistent performance with Run 1/5

---

## Performance Analysis

### Compile Job Optimization

**Key Improvement**: Reordered Maven repositories to place Maven Central first (commit 20f6664)

**Impact**:

- **Before**: 10-12 minutes (GitHub Packages dependency resolution timeouts)
- **After**: 54 seconds
- **Speedup**: 12-13x

**Root Cause**: Maven checked GitHub Packages repositories for every dependency before falling back to Maven Central, causing 5-10+ minute timeouts for commons, Jakarta EE, and standard Java dependencies.

**Solution**: Placed Maven Central first in `pom.xml` repository list:

```xml
<repositories>
  <repository>
    <id>central</id>
    <url>https://repo.maven.apache.org/maven2</url>
  </repository>
  <!-- GitHub Packages repositories after -->
</repositories>
```

### Test Batch Distribution

January 2026 (historical): batch 2 took 8m41s and batch 4 8m22s and were the longest poles, batch 1 46 s to
1m7s, batch 5 48 to 55 s. That is no longer the shape. On 2026-12-20 (medians of the seven main runs,
see the fork-count section) batch 3 is the longest simulation batch at 186 s, batches 2, 1, 4 and 5 take
72, 113, 46 and 42 s, and `test-other-modules` (436 s) is longer than all of them. The January suggestion
to split batches 2 and 4 is obsolete.

### Cache Performance

**Strategy**: SHA-specific cache keys with multi-level fallback

```yaml
key: luciferase-maven-${{ github.sha }}
restore-keys: |
  luciferase-maven-${{ github.ref }}-
  luciferase-maven-refs/heads/main-
  luciferase-maven-
```

The `restore-keys` fallbacks apply to the compile job only. The five test jobs restore the exact
`luciferase-maven-<sha>` key with `fail-on-cache-miss: true` (Luciferase-8znoq.62 and .83 session,
2026-12-20): `surefire:test` does not compile, so a fallback entry from another commit would run
that commit's classes. The Mesa job in `gpu-shader-validation.yml` restores the same entry
(restore-only, same path list), after waiting up to four minutes for the compile job to save it.

**Cache Hit Rate**: ~100% (test jobs restore from compile job)
**Cache size** (`gh cache list` and the cache usage API, read twice on 2026-12-20): about 172 to 206 MB per
`luciferase-maven-<sha>` entry, 59 to 63 entries, 9.9 to 10.9 GB in use against the 10 GB repository limit,
so GitHub evicts the least recently used entries continuously. 34 to 38 of the entries (6.3 to 6.5 GB) are
saved under `refs/pull/<n>/merge`. Only that pull request can read them, and they are dead once its run is
over, yet they push out entries main can still use. `.github/workflows/cache-cleanup.yml` now deletes a pull
request's caches when it closes. Shrinking an entry is not possible without dropping `**/target/` or the
installed own-module jars, which the test jobs need (they run `surefire:test -pl ...` without `-am`).

**Benefits**:

- Test jobs skip compilation entirely
- Deterministic builds per commit
- Graceful fallback if cache misses

### Fork count on the 4-vCPU runner (Luciferase-8znoq.90, Luciferase-aubon)

The root pom sets `test.forks=15`; a GitHub `ubuntu-latest` runner on a public repository has 4 vCPUs.
Render caps itself at `render.forkCount=2`. Everything below is read from job logs of `maven.yml` runs
(`gh run view <id> --json jobs`, `--log`), 2026-12-19 and 2026-12-20. Nothing was run on a runner by the
author: the A/B the beads describe (about 30 runs per arm on a scratch branch) was not done.

**Simulation batches.** PR 357 (a70ad11f, merged 2026-12-19 15:02 UTC) added `-Dtest.forks=4` after a
measurement on a 4-CPU lab host (qwent lab-4c8g): summed class time 357 s at 15 forks, 185 s at 6, 163 s at
4, wall time unchanged (Luciferase-8rfa8). Job wall time in seconds, median (min-max) of seven successful
main push runs per column (`gh run view <id> --json jobs`, completedAt minus startedAt of a successful job):

- 15 forks: 50502222420 and the six successful main push runs before it, 50469823729, 50451942051,
  50451063209, 50426372868, 50425215497, 50420590080. Run 50502222420 (created 15:01:23 UTC) was pushed before
  PR 357 merged (15:02:40 UTC), so it ran at 15 forks.
- 4 forks, first seven: the first seven successful main push runs after the merge, 50506890117,
  50508129877, 50511644825, 50518033252, 50533525124, 50538565600, 50540757875. The merge push itself,
  50502356809, failed (`StreamingE2ETest`) and is excluded.
- 4 forks, latest seven: 50625629329, 50617075626, 50607577463, 50603912401, 50602979733, 50602401068,
  50585832870.

The selection rule is "the successful main push runs, in order, around the boundary"; failed runs and pull
request runs are not in the columns. Job durations are `completed_at` minus `started_at` from
`gh api repos/Hellblazer/Luciferase/actions/runs/<id>/jobs`.

| Job | 15 forks | 4 forks, first seven | 4 forks, latest seven |
|-----|----------|----------------------|-----------------------|
| compile | 95 (72-113) | 80 (73-101) | 98 (76-105) |
| test-batch-1 | 85 (79-115) | 72 (66-104) | 113 (101-130) |
| test-batch-2 | 98 (95-106) | 82 (73-90) | 72 (66-75) |
| test-batch-3 | 192 (188-196) | 184 (180-186) | 186 (177-194) |
| test-batch-4 | 63 (45-70) | 57 (44-73) | 46 (44-50) |
| test-batch-5 | 55 (46-61) | 42 (36-62) | 42 (39-52) |
| test-other-modules | 453 (358-581) | 453 (413-583) | 436 (353-575) |

Batch 1 was 72 s in the first seven runs at 4 forks and 113 s in the latest seven. The step is
`PredatorPreyGridOracleTest`, added on 2026-12-20 02:34 UTC (9d1f8bd0): it took 35 to 55 s of class time in
the three batch-1 logs read, and batch 1 had no class that long before. So the batch-1 row does not measure
the fork count. Against the 15-fork median, batch 2 is 16% lower in the first seven runs and 27% lower in
the latest seven; batch 4 is 10% and 27% lower; batch 5 is 24% lower in both. The test lists of batches 4 and
5 also changed between the windows, so these rows are not a clean fork-count effect. Batch 3 does not
change (192, 184, 186 s), because one class sets its length. `test-other-modules` does not change either:
453, 453 and 436 s, inside the spread of each column. No job in batches 1 to 5 is on the critical path:
compile (median 80 to 98 s, about 100 s) and then `test-other-modules` (about 440 to 450 s). Decision for
8znoq.90: keep 4. Batch 1 at 4 against 6 forks on 4 CPUs is measured below (2026-12-23), and it keeps 4.

**Batch 1 at 4 and 6 forks on 4 enforced CPUs (2026-12-23).** qwent under `lab-remote -c lab-4c8g` (4 CPUs and
8 GiB, `nproc` 4), three runs per count, interleaved in the order listed, `surefire:test -pl simulation
-Pci-batch-1 -Dtest.forks=N`, 2015 tests and 1 skipped per run. Summed class time adds the surefire time of
every class. Load is the one-minute average at the start and end of the run.

| Run | Forks | Wall time (s) | Summed class time (s) | Load | Failed tests |
|-----|-------|---------------|-----------------------|------|--------------|
| 1 | 4 | 91.6 | 314 | 0.9 to 6.5 | 0 |
| 2 | 6 | 95.0 | 457 | 6.5 to 9.2 | 0 |
| 3 | 4 | 91.9 | 308 | 9.2 to 7.0 | 0 |
| 4 | 6 | 96.5 | 461 | 7.0 to 8.5 | 0 |
| 5 | 4 | 93.8 | 317 | 8.5 to 7.3 | 0 |
| 6 | 6 | 97.6 | 468 | 7.3 to 8.8 | 0 |

On 4 CPUs, 6 forks takes 4% more wall time than 4 (mean 96.4 s against 92.4 s) and 48% more summed class time
(462 s against 313 s), which brings a test closer to its hang guard. Decision: keep 4. Bead 8rfa8 measured
357, 185 and 163 s of summed class time at 15, 6 and 4 forks on the same class of host, with a smaller batch.
A GitHub runner is different hardware, so these wall times do not transfer to it.

**Batch 1 at 4, 6 and 15 forks on a lab host (2026-12-23).** hellmini under `lab-remote -c lab-mac-m`, three
runs per count, interleaved, `surefire:test -pl simulation -Pci-batch-1`, 2015 tests per run. macOS does not
enforce the grant, so the runs saw 15 CPUs, and other work on the host put the one-minute load at 5 to 16.
These figures therefore say nothing about over-commit on 4 vCPUs. Peak RSS is the sum over the Maven process
tree, sampled each second.

| Forks | Wall time (s) | Summed class time (s) | Peak RSS (GiB) | Failed runs |
|-------|---------------|-----------------------|----------------|-------------|
| 4 | 57.3, 55.2, 55.2 | 183, 177, 179 | 3.0 to 3.2 | 0 of 3 |
| 6 | 49.1, 47.0, 48.1 | 206, 200, 203 | 4.0 to 4.1 | 1 of 3 |
| 15 | 48.2, 48.3, 48.3 | 425, 426, 424 | 5.8 to 6.2 | 1 of 3 |

The two failures were test defects, fixed with this measurement: `RenderingServerBindTest` counted the
warnings of a start attempt that lost its port (the failed run at 6 forks), and
`SingleBubbleWithEntitiesTest.testMultipleBubbleIndependence` asserted a tick-rate ratio in the untagged suite
(1.44 where it wanted 1.5 to 2.5, the failed run at 15 forks).

`simulation.forkCount` sets the forks of the simulation module alone. It follows `test.forks`, so CI runs 4
and a local build 15, as before. To try another count on the runner, change its value in `simulation/pom.xml`
in a pull request and read the four batch job times; no workflow edit is needed. Do not merge the value: a
literal there overrides `-Dtest.forks` for simulation, the weekly performance run's 4 included.

Failing runs, all main and pull request runs of the workflow that completed (success or failure; cancelled
runs are not counted). Two windows, because PR 339 (2026-12-18 22:30 UTC, bead 8znoq.88) removed the
wall-clock assumptions of three simulation tests and so changes the failure rate by itself. The post-357 counts
are as of 2026-12-20 13:36 UTC and change with every run:

| Window | Forks | Completed runs | Failed | Failing tests |
|--------|-------|----------------|--------|---------------|
| PR 339 to the PR 357 merge | 15 | 37 | 3 | `PredatorPreyGridSimulationTest.defaultConfigSplitsThenCollapsesWhileConservingEntities` (60 s hang guard hit, 71 to 75 s), three times |
| after the PR 357 merge, as of 2026-12-20 13:36 UTC | 4 | 80 (26 push, 46 pull request successes, 2 push and 6 pull request failures) | 8 | `StreamingE2ETest.phaseCAndBFullFlow` (2, the two runs at the merge), `SingleBubbleWithEntitiesTest.testDeterminismWithSameSeed` (3, see below), `BubbleNetworkChannelTest` packet loss (1, in the same run as one of the three), `VonWireHostileInputTest` (1, a pull request's own new test), `TileBasedDispatcherIntegrationTest` NoClassDefFound `org.lwjgl.opencl.CL` (1, a render branch's pull request run 50629318720), `RegionStreamerSlowReaderTest` 60 s timeout (1, a pull request run 50629853423 of a branch adding that test) |

The 37 is the 38 completed runs between PR 339 and the merge minus PR 357's own pull request run
(50500745392, 4 forks, which is not in the 15-fork window). The 8 failures are 8 failing runs, listed by the
failing test; two tests failed in one run. The last two failures are tests of other branches' pull requests and have nothing to do with the fork count.

`SingleBubbleWithEntitiesTest.testDeterminismWithSameSeed` was a test defect, bead Luciferase-fczya: the test
read `initialTime` after `controller.start()`, so a tick firing before the read shifted the sequence by one
(5044 against 5043). It failed in runs 50508109188, 50520901387 and 50558415432, and PR 370 (4028a00a,
b4b55d22, merged as edadf71a) fixed it. It has not failed since. It is a timing race on a loaded runner, so
it counts against neither 4 nor 15 forks as a cause, but it is a timing failure.

Before PR 339 the same count is 10 failing runs of 67 (since 2026-12-17 20:00 UTC), which includes the three
tests PR 339 fixed. These counts are small and the windows differ in test list; they show no evidence that
4 forks causes failures, and no proof it prevents them.

The strongest evidence for the cap is one test. PR 356 cut `PredatorPreyGridSimulationTest` and CI at 15
forks still took 44.96 s for it (run 50497609909). At 4 forks the same class took 2.137 s and 2.295 s (runs
50502356809 and 50502392334). PR 356 reduced the work but did not end the cost: after it, 15 forks still
spent 45 s on a class that takes about 2 s with four forks. That points to CPU oversubscription by 15 forks
on 4 vCPUs; the two runs are different commits, so it is a strong indication, not a controlled A/B. The lab-host figure above (class time down 2.2 times at equal
wall time) is the second measurement.

**`test-other-modules` and lucien.** Five main runs of 2026-12-20 at 15 forks, then this change's own pull
request runs at 4 forks (`ParityTest` is `PyramidNeighborParityTest`) (lucien module time from the Reactor Summary; summed class time over lucien's 424 to
433 classes, `lucien.distributed` excluded; the longest class):

| Run (UTC) | Forks | lucien | summed class time | longest class |
|-----------|-------|--------|-------------------|---------------|
| 05:25 | 15 | 5:33 | 1302 s | ParityTest 319 s |
| 08:33 | 15 | 7:14 | 1669 s | ParityTest 418 s |
| 09:27 | 15 | 4:12 | 959 s | ParityTest 241 s |
| 11:06 | 15 | 6:45 | 1499 s | ParityTest 389 s |
| 12:32 | 15 | 4:42 | 1042 s | ParityTest 269 s |
| 12:51 (PR 384) | 4 | 5:11 | 697 s | ParityTest 298 s |
| 13:42 (PR 384, five-class split, run 50632698058) | 4 | 5:02 | 708 s | VertexReciprocityTest 275.6 s |
| 14:30 (PR 384, vertex split by root, run 50637920421) | 4 | 2:40 | not read | VertexReciprocityType6Test 142.7 s |

What the numbers show. At 4 forks the summed class time is about 700 s. Spread over four forks that is a lower
bound of 700 / 4 = 175 s for the module, against 311 s observed (the Reactor Summary's 5:11), and the longest class alone is 298 s. So the wall time of lucien is set by one class, not by the fork
count: with that class running in one fork for 298 s, no number of forks brings the module under 298 s.
What the cap changed is CPU time: the summed class time is about 700 s against 959 to 1669 s at 15 forks,
which is 26 to 58% lower (46% against the 15-fork median of 1302 s) at equal wall time (5:11 inside the 4:12 to 7:14 spread of the 15-fork runs). The expectation of "3 to 4 minutes" given when the flag was
added was wrong; its falsifier (lucien at or above 4:12) fired and is withdrawn. The flag stays because it
uses less CPU of the shared 4 vCPUs for the same wall time, which leaves the timing assertions of tests in the
same job more room; that is not measured.

`PyramidNeighborParityTest` is split in this change into classes over a shared helper,
`PyramidNeighborFixtures`: `PyramidNeighborFaceReciprocityTest`, `PyramidNeighborEdgeReciprocityTest`,
`PyramidNeighborGhostSeamTest`, `PyramidNeighborCrossShapeReciprocityTest` and the vertex sweep. Same
assertions, no tag. Pull request run 50632698058 (4 forks, 2026-12-20, the first run with the five-class
split, `test-other-modules` job 156235584508) measured it: lucien 5:02 against 5:11 before, summed class time
708 s over 422 classes, `PyramidNeighborVertexReciprocityTest` 275.6 s, `PyramidNeighborEdgeReciprocityTest`
36.0 s, and face, cross-shape and ghost seam about 1 s together. The vertex sweep is about 92% of the old
298 s class and is the longest class, so the first split removed at most about 35 s and did not move lucien's
wall time. A local run on a laptop had shown the same proportions (vertex 201 s, edge 29 s).

The vertex sweep is therefore split again, by root pyramid type: `PyramidNeighborVertexReciprocityType6Test`
and `PyramidNeighborVertexReciprocityType7Test` each sweep the pairs whose source pyramid lies under the
`TYPE_6` or the `TYPE_7` root (`PyramidNeighborFixtures.validPyramids(rootType, 5)`), with the same
reciprocity and non-vacuity assertions as the unsplit sweep. A pair is determined by its source pyramid, and
the neighbor may lie under either root, so the two halves partition the pairs of the whole sweep;
`PyramidNeighborRootSplitTest` asserts, without running the detector, that the two source lists are the whole
list, in order, so no source pyramid and so no pair is lost. That adds two tests to lucien: the vertex sweep
becomes two tests (+1) and the split test is new (+1): lucien +2, 3212 to 3214 when this was written and 3225 to 3227 on main after PR 396. One local run (laptop, 2026-12-20): the two vertex halves took 73.6 s and 74.4 s, edge 13.4 s, face, cross-shape and ghost seam under 0.3 s each, the root-split test 0.002 s, all 9 `PyramidNeighbor*` classes green. 
Pull request run 50637920421 (4 forks, 2026-12-20 14:30 UTC, head 76a856d0) measured it on a runner: lucien
2:40 against 5:02 and 5:11 in the two earlier 4-fork runs, `PyramidNeighborVertexReciprocityType6Test`
142.7 s, `PyramidNeighborVertexReciprocityType7Test` 138.2 s, `PyramidNeighborEdgeReciprocityTest` 28.3 s,
`DecompositionCoverageTest` 100.3 s, face, cross-shape, ghost seam and the root-split test under 0.5 s each;
`test-other-modules` took 243 s. The two halves together take 281 s, about the 275.6 s of the unsplit class, in two forks at once; the
longest class fell from 275.6 to 142.7 s and lucien's time by more than that (5:02 to 2:40), with a runner's usual spread on top. One run is not a
median: the 15-fork runs ranged 4:12 to 7:14, and the next main runs show whether 2:40 holds. The longest
class is now 143 s; splitting the next slowest classes would be the remaining lever and is not done.
The "Report lucien timing" step prints lucien's Reactor Summary time, the summed class time and the slowest
class in each run's job summary; no pass or fail threshold is attached to it.

**15, 6 and 4 forks on hellmini (Luciferase-aubon).** One run of the lucien module's tests per fork count,
serial, in one lab grant (`scripts/lucien-fork-comparison.sh`, worktree at 7e75ccea plus that script (committed afterwards as 962f2cb3), 2026-12-20 16:20 to 16:27 UTC,
`lab-remote --host hellmini -c lab-mac-m`; the grant is 6 cores and 10 GB, the host reports 15 CPUs and was
busy with other jobs: load average 4.6, 8.3 and 8.4 at the start of the three runs). This is not the 4-vCPU
class of a GitHub runner, and each count was run once, so a difference of a few seconds is noise.

| Forks | lucien wall (Reactor Summary) | whole command wall | summed class time | longest class |
|-------|-------------------------------|--------------------|-------------------|---------------|
| 15 | 1:25 | 88 s | 478 s | `PyramidNeighborVertexReciprocityType7Test` 81 s |
| 6 | 1:23 | 86 s | 388 s | `PyramidNeighborVertexReciprocityType7Test` 76 s |
| 4 | 1:31 | 94 s | 359 s | `PyramidNeighborVertexReciprocityType6Test` 70 s |

The wall time does not depend on the fork count: 85, 83 and 91 s are inside the noise of a shared host, and
the module cannot finish before its longest class (70 to 81 s here). The summed class time, which is CPU work
the 15 forks do while they wait for each other, falls from 478 s to 388 s to 359 s, 25% lower from 15 to 4
forks. That is the result the lab host gave on 2026-12-19 for the simulation batches (357 s, 185 s, 163 s,
Luciferase-8rfa8), now for lucien. It supports keeping `-Dtest.forks=4` for the CPU cost and shows no wall-time
reason for a larger count. It does not give a wall-time gain for a smaller one either. The pull request
runs of this change measured the runner: lucien 5:11 and 5:02 before the vertex split and 2:40 and 3:37 after it.

### Weekly run of the performance-tagged tests on hellmini (Luciferase-8znoq.71)

`git grep -o '@Tag("performance")' -- '*.java'` finds 163 occurrences in 139 files (2026-12-20). The default
build and `maven.yml` exclude the tag, and `weekly-integration.yml` runs failsafe and one oracle class only,
so before this change nothing ran the tagged bounds.

`.github/workflows/weekly-performance.yml` runs them: `./mvnw test -Pperformance -Dtest.forks=4` on the
self-hosted pool runner (`runs-on: lab-mac-m`, host hellmini, 6 cores and 10 GB, one job at a time),
Sundays 12:00 UTC and on `workflow_dispatch`, then `scripts/perf_baseline_check.py` against
`.github/perf-baseline-hellmini.json`. GitHub runs a schedule only from the default branch, so the first run
happens after the merge to main; no job has run on the pool yet, and the workflow has not run in GitHub
Actions at all. The commands and the numbers below come from the same commands run through `lab-remote`.

- Triggers are `schedule` and `workflow_dispatch` only, the job has `if: github.repository ==
  'Hellblazer/Luciferase'` and `permissions: contents: read`, and the default token is the only secret.
  The repository is public and the runner is self-hosted, so a pull request must not be able to start the
  job. `scripts/check_selfhosted_workflows.py` fails the compile job of `maven.yml` when any workflow with a
  self-hosted job has another trigger, no repository condition or other permissions (21 fixture cases in
  `scripts/test-check-selfhosted-workflows.sh`; it exits 1 when it finds no self-hosted job at all).
- The job cleans its checkout, uses a Maven repository inside the workspace (`-Dmaven.repo.local`) so it
  neither reads nor writes the runner user's `~/.m2/repository` that other jobs share, and installs Java
  through `setup-graalvm` into the tool cache like the other workflows.
- It sets `RUN_GPU_TESTS=true` (owner, 2026-12-23), which turns on the performance-tagged, GPU-gated tests of
  `render` on hellmini's Apple GPU. `-Dtest.forks=4` does not reach `render`: its pom sets `render.forkCount`, 2.
- It records `uptime`, `vm.loadavg`, `memory_pressure` and `vm_stat` at the start into the job summary and
  into the uploaded artifact (30 days), with the surefire reports, `performance.log` and the comparison
  output. If the one-minute load at the start is above 12 (`LOAD_ADVISORY_ABOVE`), the comparison is
  advisory: a slower test is reported and does not fail the run. A new failing test, fewer than 90% of the
  baseline's executed tests, or a build that does not compile fails the run whatever the load.
- 60 minutes (`timeout-minutes`): each of the two baseline runs took 9 minutes of test time on hellmini after
  a build, and a first run starts with an empty Maven repository.

**Baseline.** Two runs of the workflow itself on hellmini at lab-mac-m, 2026-12-20 (runs 50666711196 and 50668572780,
manual dispatch): the same 477 tests executed in both, 12 skipped, about 14 minutes of Maven time in the first.
The one-minute load at the start was 3.14 and 2.49, and the summed test time 1269 s and 1257 s. 18 tests failed in
both runs (the known timing bounds, for example the `DSOCPerformance*` tests, `MultiBubbleLoadTest`'s latency bounds and
`PerformanceBenchmark` in simulation), two only in the first (`OptimisticMigratorTest.testPerformanceQueueing1000Updates`,
one `DSOCPerformanceRegressionTest.testEntityUpdatePerformance` case) and one only in the second
(`PerformanceBenchmark.benchmarkMemoryUsage`), so a test that fails once is not by itself a new regression of the code.
The committed baseline lists the 21 tests that failed in either run as known failures. The file is written by
`scripts/perf_baseline_check.py --root RUN1 --root RUN2 --write-baseline FILE` (the script accepts several roots) and
carries its host, class, runs and dates in its `about` text. It is valid for hellmini at lab-mac-m only: do not replace
it with a baseline from another host or class. Compared with either run, the baseline reports `findings: none`.

The first baseline (3582 tests, taken through `lab-remote` on the branch of PR 384) was wrong: 409 of its 534 test
classes carry no `performance` tag, so default-suite reports had been collected with the performance ones, and it
predated the performance tests that later pull requests added. No workflow run could reach its 90% minimum; run
50666711196 failed on exactly that. The sentence above that each baseline run took 9 minutes refers to those runs.

The beads that own the failing bounds (uudjf, zxgkf) are not fixed by this change; the weekly run lists them
as known failing every week. `scripts/perf_baseline_check.py` (36 fixture cases) exits 1 below
`ceil(0.9 * the baseline's test count)` executed tests, so a run that selected little cannot pass; `--fail` makes a new failing or
a slower test exit 1.

Run it by hand the same way:

```
lab-remote --host hellmini -c lab-mac-m --fetch performance-reports -- sh -c './mvnw -batch-mode test -Pperformance -Dtest.forks=4 -Dsurefire.rerunFailingTestsCount=0 -Dmaven.test.failure.ignore=true > performance.log 2>&1; mkdir -p performance-reports && for d in */target/surefire-reports; do mkdir -p performance-reports/$d && cp $d/TEST-*.xml performance-reports/$d/; done'
```

`--host hellmini` is explicit on purpose: with `--host` left off the run can land on chas, and the class is
`lab-mac-m` because `lab-m` is a Linux class.

### Workflow changes of 2026-12-20

- `maven.yml`: documentation-only changes (every changed file `*.md`, under `.beads/`, `LICENSE` or a
  markdown lint config; never a symlink or a submodule) skip compile and the test jobs. `build-status` still
  reports and asserts the skip. On a push the diff is taken from the last commit whose run had both its
  compile and build-status jobs succeed, not from the previous push, because a replaced pending run never built its commit. The rules and
  their 46 fixture cases are `scripts/classify-changes.sh` and `scripts/test-classify-changes.sh`; the
  verdict is `scripts/check-build-status.sh` with 24 cases. Both fixtures run in the compile job. A push to
  main still runs, because nothing requires a pull request to be up to date with main (no branch protection
  is set), so the merge-push is the only run of the merged tree, and it seeds the cache that pull requests
  restore from.
- `cache-cleanup.yml`: deletes a pull request's caches when it closes (`actions: write`, nothing else).
- `weekly-performance.yml` (new): the weekly `-Pperformance` run on the self-hosted hellmini pool, described in the section above. It runs once a week on the pool, which is outside GitHub's runner minutes.
- `gpu-shader-validation.yml`: no run on pushes to feature branches (the pull request run tests the same
  tree); concurrency group; the best-effort ESVT step failed with "No tests matching pattern" in module
  `common` in each of the four runs read (2026-12-18 and 19), so those runs never executed the test; it now
  passes `-Dsurefire.failIfNoSpecifiedTests=false` and its report requires an executed test. Its cache wait
  fails at once when `gh` fails.
- `weekly-integration.yml`: failsafe reruns a failed test once and the job summary lists the flaky
  passes. Cost: unchanged (one scheduled run a week; a rerun happens only for a failed test).
- `gpu-vendor-tests.yml`: the nightly cron is removed. Its only live job (Tier 1 kernel compilation tests)
  re-tested an unchanged tree every day, and the path-filtered push and pull request triggers cover changes.
- `documentation-checks.yml`: the markdownlint configuration files are pull request paths.
- `documentation-checks.yml`, `gpu-vendor-tests.yml`, `release.yml`: concurrency groups.

---

## Historical Performance (Pre-Parallel)

### Sequential Workflow (Before commit 3d143a7)

**Total Runtime**: 20-30+ minutes

- Compile: 10-12 minutes (GitHub Packages timeouts)
- Tests (sequential): 10-15 minutes
- No parallelization

**Pain Points**:

- Slow feedback loop (25+ minutes)
- Context switching during wait
- Sprint A required 2-2.5 hours for 5 consecutive runs

---

## Trends and Observations

### Consistency

**Compile Time**: 54 s with ±5 s variance in January 2026, after the Maven Central reordering. On 2026-12-20 it is 72 to 113 s (medians 95, 80 and 98 s over the three windows in the fork-count section): the module count and the dependency set grew.

**Test Batch Variance**:

- **Fast batches** (1, 5): ±10s variance (acceptable)
- **Long batches** (2, 4): ±20s variance (within expected range)
- **Medium batches** (3, other-modules): ±15s variance

**Total Runtime**: 11-13 minutes typical range (January 2026; about 9 minutes on 2026-12-20)

### Bottlenecks

As of 2026-12-20 the critical path is compile (about 100 s, medians 80 to 98 s) and then `test-other-modules`
(about 440 s), and inside it lucien. One lucien class, `PyramidNeighborParityTest`, took 241 to 418 s at 15 forks
and set lucien's wall time. Splitting it into five classes left the vertex sweep at 275.6 s (run 50632698058,
lucien 5:02), so the sweep is now split by root pyramid type; see the fork-count section for the result. The
January statement that batches 2 and 4 were the bottleneck (8 to 9 minutes) no longer holds.

---

## Benchmarking Methodology

### Tracking New Runs

When adding new CI run data:

1. **Record commit SHA and title**
2. **Capture all 9 job runtimes** from `gh run view <run-id>`
3. **Note longest pole** (determines total runtime)
4. **Document any anomalies** (cache misses, flaky tests, timeouts)
5. **Update trends section** if patterns change

### Performance Regression Detection

**Red Flags**:

- Compile time > 2 minutes (investigate dependency resolution)
- Any batch > 10 minutes (investigate test slowdown or flakiness)
- Total runtime > 15 minutes (investigate parallelization or cache issues)

**Investigation Steps**:

1. Check for new dependencies causing compile slowdown
2. Review test logs for hung tests or infinite loops
3. Verify cache hit rate (test jobs should restore from compile)
4. Check GitHub Actions runner capacity (timeouts may indicate resource contention)

---

## Future Optimizations

The January 2026 plan (split batches 2 and 4) is obsolete: those batches now take about 72 and 46 s. The
remaining lever on the critical path is `test-other-modules`: see the lucien class split and the 4-CPU
lab comparison in the fork-count section.

### Medium-Term (1-2 months)

**Test Categorization**:

- Tag tests: `@Fast`, `@Integration`, `@Slow`
- Enable selective execution for quick feedback
- Full suite for main branch, fast tests for PRs

**Performance Tracking**:

- Instrument workflow to log runtimes to database/file
- Automated alerts on regressions
- Trend visualization dashboard

### Long-Term (3-6 months)

**Intelligent Test Selection**:

- Run affected tests first based on changed files
- Full suite nightly or on-demand
- Further reduce feedback loop for isolated changes

**Resource Optimization**:

- Right-size GitHub Actions runners (small for fast batches, standard for long)
- Artifact caching (JAR files separate from compiled classes)
- Parallel compile (multi-module compilation)

---

## Sprint A Context

### Goal

Achieve 5 consecutive clean CI runs to validate test stability.

### Progress

- **Run 1/5**: commit 94e31da PASS (2026-01-13)
- **Run 2/5**: commit 8908d03 PASS (2026-01-13)
- **Run 3/5**: Not documented
- **Run 4/5**: Not documented
- **Run 5/5**: Not documented

### Status

**Sprint A Tracking Incomplete**: Runs 3-5 were not documented. As of 2026-02-08, it's unclear if these runs were completed or if the sprint goal was superseded by other work. This goal should either be completed and documented, or formally closed.

### Historical Attempts

**Original Sprint A Sequence** (before parallel workflow):

- Run 1/5: PASS (TOCTTOU fix)
- Run 2/5: PASS (Cache fix)
- Run 3/5: FAIL (Flaky concurrency test)
- Run 4/5: FAIL (Same flaky test)
- Run 5/5: PASS (intermittent)

**Outcome**: Only 1 consecutive clean run, restarted Sprint A

**Restart Sequence** (with parallel workflow):

- Run 1/5: PASS (Module fix)
- Run 2/5: PASS (TDR documentation)
- In progress...

---

## References

- **Parallel Workflow TDR**: `simulation/doc/TECHNICAL_DECISION_PARALLEL_CI.md`
- **Delos Pattern**: `~/.../Delos/.github/workflows/maven.yml`
- **Workflow File**: `.github/workflows/maven.yml`
- **Sprint A Epic**: Luciferase-k91e

---

## Change Log

| Date | Event | Impact |
|------|-------|--------|
| 2026-01-13 | Maven Central first (commit 20f6664) | Compile: 10-12 min → 54s |
| 2026-01-13 | Parallel workflow (commit 3d143a7) | Total: 25 min → 12 min |
| 2026-01-13 | Module list fix (commit 94e31da) | First clean parallel run |
| 2026-01-13 | TDR documentation (commit 8908d03) | Second clean parallel run |
| 2026-12-19 | Simulation batches at 4 forks (a70ad11f, Luciferase-8rfa8) | Batches 2, 4, 5 22-27% faster |
| 2026-12-20 | `test-other-modules` at 4 forks, documentation-only skip, exact-key test caches, pull request cache cleanup | First run: lucien 5:11 against 4:12 to 7:14 at 15 forks |

---

**End of CI Performance Metrics**
