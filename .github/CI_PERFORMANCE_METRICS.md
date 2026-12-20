# CI Performance Metrics

**Last Updated**: 2026-12-20
**Purpose**: Track GitHub Actions workflow performance over time

---

## Current Performance (Parallel Workflow)

### Overall Metrics

| Metric | Value | Baseline | Improvement |
|--------|-------|----------|-------------|
| **Total Runtime** | 9-12 minutes | 20-30+ minutes | **3-4x faster** |
| **Compile Time** | 54 seconds | 10-12 minutes | **12-13x faster** |
| **Longest Test Batch** | 8-9 minutes | N/A (sequential) | Parallelized |
| **Feedback Loop** | ~12 minutes | ~25 minutes | **52% reduction** |

### Workflow Architecture

**Job Structure**:

- 1 `changes` job (about 10 s): classifies the changed files; a documentation-only change skips everything below except `build-status`
- 1 compile job (caches to SHA-specific key)
- 6 parallel test jobs (restore from compile cache): `test-batch-1` to `test-batch-5` (each runs `-pl simulation -Pci-batch-N -Dtest.forks=4`) and `test-other-modules` (`-Dtest.forks=4`)
- 1 aggregator job, `build-status` (collects results; asserts that every test job was skipped on a documentation-only change)

**Total Jobs**: 9 (1 classifier + 7 execution + 1 status)

**Current `test-other-modules` module list** (`.github/workflows/maven.yml`, checked 2026-12-16): grpc, common, lucien, lucien-distributed, sentry, render, portal (dyada-java moved to its own repository, https://github.com/Hellblazer/dyada-java, on 2026-12-17). The run records below list the modules as they were on their dates, and they do not include `lucien-distributed`. Batch contents are in [TEST_FRAMEWORK_GUIDE.md](../TEST_FRAMEWORK_GUIDE.md#cicd-test-distribution).

---

## Recent CI Runs (Commits)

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

**Longest Poles** (determine overall runtime):

1. **test-batch-2**: 8m41s (von/transport integration tests)
2. **test-batch-4**: 8m22s (distributed systems/network/Delos)

**Fast Batches**:

1. **test-batch-1**: 46s-1m7s (unit tests)
2. **test-batch-5**: 48s-55s (consensus/ghost)

**Optimization Opportunity**: Split batches 2 and 4 to reduce longest pole to 5-6 minutes, targeting 8-9 minute total runtime.

### Cache Performance

**Strategy**: SHA-specific cache keys with multi-level fallback

```yaml
key: luciferase-maven-${{ github.sha }}
restore-keys: |
  luciferase-maven-${{ github.ref }}-
  luciferase-maven-refs/heads/main-
  luciferase-maven-
```

The `restore-keys` fallbacks apply to the compile job only. The six test jobs restore the exact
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
main runs per column: the last seven before PR 357, the first seven after it, and the latest seven.

| Job | 15 forks | 4 forks, first seven | 4 forks, latest seven |
|-----|----------|----------------------|-----------------------|
| test-batch-1 | 84 (79-115) | 72 (66-104) | 113 (101-130) |
| test-batch-2 | 98 (89-106) | 82 (73-90) | 72 (66-75) |
| test-batch-3 | 192 (188-196) | 184 (180-186) | 186 (177-194) |
| test-batch-4 | 59 (45-70) | 57 (44-73) | 46 (44-50) |
| test-batch-5 | 55 (46-58) | 42 (36-62) | 42 (39-52) |

Batch 1 was 72 s in the first seven runs at 4 forks and 113 s in the latest seven. The step is
`PredatorPreyGridOracleTest`, added on 2026-12-20 02:34 UTC (9d1f8bd0): it took 35 to 55 s of class time in
the three batch-1 logs read, and batch 1 had no class that long before. So the batch-1 row does not measure
the fork count. Against 15 forks, batch 2 is 16% faster in the first seven runs and 27% in the latest seven, batch 4 is
3% and 22% faster, batch 5 is 24% and 24% faster (their test lists also changed between the windows). Batch 3 does not change, because one class
sets its length. No job in batches 1, 2, 4 or 5 is on the critical path (compile, about 90 s, then
`test-other-modules`, about 430 s). Decision for 8znoq.90: keep 4. Not shown: whether 6 forks does better on
batch 1.

Failing runs, all main and pull request runs of the workflow that completed (success or failure; cancelled
runs are not counted). Two windows, because PR 339 (2026-12-18 22:30 UTC, bead 8znoq.88) removed the
wall-clock assumptions of three simulation tests and so changes the failure rate by itself:

| Window | Forks | Completed runs | Failed | Failing tests |
|--------|-------|----------------|--------|---------------|
| PR 339 to PR 357 | 15 | 38 | 3 | `PredatorPreyGridSimulationTest.defaultConfigSplitsThenCollapsesWhileConservingEntities` (60 s hang guard hit, 71 to 75 s), three times; PR 356 then cut it |
| after PR 357 | 4 | 72 | 6 | `StreamingE2ETest.phaseCAndBFullFlow` (2, the two runs at the merge), `SingleBubbleWithEntitiesTest.testDeterminismWithSameSeed` (3, a position mismatch of 1 unit, not a timing failure), `BubbleNetworkChannelTest` packet loss (1, in the same run as one of the three), `VonWireHostileInputTest` (1, a pull request's own new test) |

Before PR 339 the same count is 10 failing runs of 67 (since 2026-12-17 20:00 UTC), which includes the three
tests PR 339 fixed. These counts are small and the two windows differ in test list; they show no evidence that
4 forks causes failures, and no proof it prevents them. The fork cap's measured effect is the lab-host
figure above (class time down 2.2 times at equal wall time).

**`test-other-modules` and lucien.** Five main runs of 2026-12-20 at 15 forks, then this change's own pull
request run at 4 forks (lucien module time from the Reactor Summary; summed class time over lucien's 424 to
433 classes, `lucien.distributed` excluded; the longest class):

| Run (UTC) | Forks | lucien | summed class time | PyramidNeighborParityTest |
|-----------|-------|--------|-------------------|---------------------------|
| 05:25 | 15 | 5:33 | 1302 s | 319 s |
| 08:33 | 15 | 7:14 | 1669 s | 418 s |
| 09:27 | 15 | 4:12 | 959 s | 241 s |
| 11:06 | 15 | 6:45 | 1499 s | 389 s |
| 12:32 | 15 | 4:42 | 1042 s | 269 s |
| 12:51 (PR 384) | 4 | 5:11 | 697 s | 298 s |

At 15 forks lucien takes 4:12 to 7:14 (median 5:33). At 4 forks, one run: 5:11, inside that spread. One class
sets the wall time, and its time varies by a factor of 1.7 at 15 forks and was 298 s at 4. What the cap
changed in that run is CPU time, not wall time: summed class time 697 s against 959 to 1669 s. It does not
make lucien faster, and the expectation of "3 to 4 minutes" given when the flag was added was wrong; the
falsifier written with it (lucien at or above 4:12) has already fired and is withdrawn. The flag stays
because it uses less CPU of the shared 4 vCPUs for the same wall time, which should leave the timing
assertions of tests in the same job more room; that is not measured either. The rows fit the bead's alternative
explanation, that the cost is one class and not CPU contention; one run at 4 forks does not prove it.

Rule from here: `test-other-modules` appends lucien's Reactor Summary time, the summed class time and the
`PyramidNeighborParityTest` time to its job summary ("Report lucien timing" step). Read the median lucien time
of the next five main runs; revert `-Dtest.forks=4` on that command if it is above 5:33, the 15-fork median.
The remaining lever is the class: 240 to 420 s in one test is most of the job, and not something a fork
count changes.

### Performance-tagged tests have no scheduled run (Luciferase-8znoq.71)

`git grep -o '@Tag("performance")' -- '*.java'` finds 163 occurrences in 139 files (2026-12-20).
The default build and CI exclude the tag. No workflow runs `-Pperformance`: `weekly-integration.yml`
runs failsafe and one oracle class only. So the tagged bounds are unwatched, and some already fail
(beads uudjf and zxgkf; on a 2-core host five failed: queue ops 193 ms against 50, timeout scaling
619 ms against 50, topology cycle 1.218 ms against 1, two in `OptimisticMigratorTest`).

Nothing is scheduled by this change. A schedule needs the owner's decision on the host and the
cadence: the bounds are host-dependent, so a GitHub-hosted runner would produce failures that mean
nothing, and the owner's rule keeps this off chas. Until that decision, run the group by hand on a lab
host with the wrapper, from a worktree, and diff the failure list against the previous run:

```
lab-remote --host hellmini -c lab-mac-m --fetch performance-reports -- sh -c './mvnw -batch-mode test -Pperformance -Dsurefire.rerunFailingTestsCount=0 -Dmaven.test.failure.ignore=true > performance.log 2>&1; mkdir -p performance-reports && for d in */target/surefire-reports; do mkdir -p performance-reports/$d && cp $d/TEST-*.xml performance-reports/$d/; done'
```

`--host hellmini` is explicit on purpose: with `--host` left off the run can land on chas.

`scripts/perf_baseline_check.py` reads the reports of such a run (`--root performance-reports`) and compares each test's time with a committed baseline taken on the same host. It is report-only by default; `--fail` makes a new failing test or a slower test exit 1. It exits 1 whatever the flag when fewer than `--min-executed` tests executed, so a run that selected nothing cannot pass. `--write-baseline FILE` writes the baseline from a run. Fixtures: `scripts/test-perf-baseline-check.sh` (25 cases). No baseline is committed yet: it needs one run on the chosen host.

A scheduled run waits for the owner's choice of host and cadence.

### Workflow changes of 2026-12-20

- `maven.yml`: documentation-only changes (every changed file `*.md`, under `.beads/`, `LICENSE` or a
  markdown lint config; never a symlink or a submodule) skip compile and the test jobs. `build-status` still
  reports and asserts the skip. On a push the diff is taken from the last commit whose compile job
  succeeded, not from the previous push, because a replaced pending run never built its commit. The rules and
  their 40 fixture cases are `scripts/classify-changes.sh` and `scripts/test-classify-changes.sh`; the
  verdict is `scripts/check-build-status.sh` with 24 cases. Both fixtures run in the compile job. A push to
  main still runs, because nothing requires a pull request to be up to date with main (no branch protection
  is set), so the merge-push is the only run of the merged tree, and it seeds the cache that pull requests
  restore from.
- `cache-cleanup.yml`: deletes a pull request's caches when it closes (`actions: write`, nothing else).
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

**Compile Time**: Highly consistent at 54s (±5s variance)

- Indicates stable dependency resolution
- Maven Central reordering eliminated timeout variability

**Test Batch Variance**:

- **Fast batches** (1, 5): ±10s variance (acceptable)
- **Long batches** (2, 4): ±20s variance (within expected range)
- **Medium batches** (3, other-modules): ±15s variance

**Total Runtime**: 11-13 minutes typical range

### Bottlenecks

1. **Longest Test Batches**: Batches 2 and 4 at 8-9 minutes determine total runtime
2. **No Current Bottlenecks**: Compile cache strategy working well
3. **Optimization Headroom**: Can achieve 8-9 min total by splitting long batches

---

## Benchmarking Methodology

### Tracking New Runs

When adding new CI run data:

1. **Record commit SHA and title**
2. **Capture all 7 job runtimes** from `gh run view <run-id>`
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

### Short-Term (1-2 weeks)

**Target**: 8-9 minute total runtime

**Actions**:

1. Split test-batch-2 into:
   - von tests (~4 min)
   - transport/integration tests (~4 min)

2. Split test-batch-4 into:
   - distributed/network tests (~4 min)
   - Delos integration tests (~4 min)

**Expected Result**:

- 8 test batches (was 6)
- Longest pole: 5-6 minutes
- Total runtime: 8-9 minutes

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
| 2026-12-20 | `test-other-modules` at 4 forks, documentation-only skip, exact-key test caches, pull request cache cleanup | First run: lucien 5:11 against a 15-fork median of 5:33 |

---

**End of CI Performance Metrics**
