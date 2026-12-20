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
**Cache size** (`gh cache list`, 2026-12-20): 197 MB per `luciferase-maven-<sha>` entry, 60 entries,
10.3 GB in use against the 10 GB repository limit, so GitHub evicts the least recently used entries
continuously. Entries saved under `refs/pull/<n>/merge` are readable only by that pull request, so
after its run each is dead weight that pushes out entries main can still use. Not changed here:
shrinking them means dropping `**/target/` or the installed own-module jars, which the test jobs need
(they run `surefire:test -pl ...` without `-am`).
**Cache Contents**:

- `~/.m2/repository` (Maven dependencies)
- `**/target/` (compiled classes and test classes)

**Benefits**:

- Test jobs skip compilation entirely
- Deterministic builds per commit
- Graceful fallback if cache misses

### Fork count on the 4-vCPU runner (Luciferase-8znoq.90, Luciferase-aubon)

The root pom sets `test.forks=15`; a GitHub `ubuntu-latest` runner on a public repository has 4 vCPUs.
Render caps itself at `render.forkCount=2`. Everything below is from job logs of `maven.yml` runs on
main (`gh run view <id> --json jobs`, `--log`), 2026-12-19 and 2026-12-20. Nothing was measured on a
runner by the person who wrote this section: the A/B the beads describe (about 30 runs per arm on a
scratch branch) was not run.

**Simulation batches.** PR 357 (a70ad11f, 2026-12-19 15:02 UTC) added `-Dtest.forks=4` after a
measurement on a 4-CPU lab host (qwent lab-4c8g): summed class time 357 s at 15 forks, 185 s at 6,
163 s at 4, wall time unchanged (Luciferase-8rfa8). Job wall times, seven successful main runs
before and seven after (median, min-max, seconds):

| Job | 15 forks | 4 forks |
|-----|----------|---------|
| test-batch-1 | 84 (79-115) | 117 (101-142) |
| test-batch-2 | 98 (89-106) | 72 (66-81) |
| test-batch-3 | 192 (188-196) | 186 (177-194) |
| test-batch-4 | 59 (45-70) | 46 (44-50) |
| test-batch-5 | 55 (46-58) | 42 (39-52) |

Batches 2, 4 and 5 are 22-27% faster. Batch 1 is 33 s slower at the median. Batch 3 is the same,
because one class sets its length. The runs on each side are not the same test set (tests were added
and cut between 2026-12-19 and 2026-12-20), so the batch-1 difference is not isolated to the fork
count. No job in batches 1, 2, 4 or 5 is on the critical path (the critical path is compile, about
90 s, then `test-other-modules`, about 430 s), so a few tens of seconds in batch 1 do not change the
run's wall time. Decision for 8znoq.90: keep 4. Not shown: whether 6 forks does better on batch 1,
and whether the 2026-12-18 stalls stop at 4 forks (the three timing-dependent failures of bead
8znoq.88 have not recurred in the 14 runs read here, but 14 runs cannot show absence of a 1-in-N
flake).

**`test-other-modules` and lucien.** Before this change the job ran 15 forks. Three main runs
(2026-12-20 at 05:25, 09:27 and 11:06 UTC) show the lucien module at 5:33, 4:12 and 6:45 of Maven's
total 7:03, 5:25 and 8:30. Over those runs the summed `Time elapsed` of lucien's 424-430 classes is 959-1499 s
for 259-412 s of wall time, which is 3.6 to 3.9 cores busy on a 4-vCPU runner: the runner is saturated. One
class sets the wall time: `PyramidNeighborParityTest` took 241 s, 319 s and 389 s on the same code
(`DecompositionCoverageTest` 99-184 s, `TetreeVertexNeighborTest` 56-93 s, `ConcurrentKNNStressTest`
48-77 s). A 60% spread for one class on identical code is what CPU sharing among 15 JVMs on 4 cores
looks like, and it is the same pattern as the simulation batches. Change: `-Dtest.forks=4` on the
`test-other-modules` command (reaches grpc, common, lucien, lucien-distributed, sentry and portal;
render keeps its 2).

What is inference here: that at 4 forks the pole class runs closer to its uncontended time and the
module's wall time drops. The lab-host figures for simulation (class time down 2.2x at equal wall)
are the only measurement of the effect, and they are for a different module. Expectation: lucien
about 3 to 4 minutes instead of 4:12-6:45. What would show it wrong: the first main runs after this
lands report a Reactor Summary line for lucien at or above 4:12, or `test-other-modules` above its
7:00 median. Read `Lucien - Asset Stewardship ... SUCCESS [mm:ss min]` in that job's log. If lucien
gets slower, revert the flag (one token) and run lucien at 15, 6 and 4 forks on a 4-CPU lab host as
bead aubon first proposed. The bead's alternative explanation (cost is I/O or memory, not CPU) is
not excluded by these logs.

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
lab-remote -c lab-m --fetch performance.log -- sh -c './mvnw -batch-mode test -Pperformance -Dsurefire.rerunFailingTestsCount=0 -Dmaven.test.failure.ignore=true > performance.log 2>&1'
```

When a scheduled run exists, it should be report-only at first, diff its failures against a committed
baseline taken on that host, and carry a minimum-executed-tests guard so a run that selected nothing
cannot pass.

### Workflow changes of 2026-12-20

- `maven.yml`: documentation-only changes (every changed file `*.md`, under `.beads/`, `LICENSE` or
  a markdown lint config) skip compile and the test jobs; `build-status` still reports and asserts the
  skip. A push to main still runs, because nothing requires a pull request to be up to date with main
  (no branch protection is set), so the merge-push is the only run of the merged tree, and it seeds
  the cache that pull requests restore from.
- `gpu-shader-validation.yml`: no run on pushes to feature branches (the pull request run tests the
  same tree); concurrency group; the best-effort ESVT step failed with "No tests matching pattern" in module
  `common` in each of the four runs read (2026-12-18 and 19), so those runs never executed the test; it now passes
  `-Dsurefire.failIfNoSpecifiedTests=false` and its report requires an executed test.
- `weekly-integration.yml`: failsafe reruns a failed test once and the job summary lists the flaky
  passes. Cost: unchanged (one scheduled run a week; a rerun happens only for a failed test).
- `documentation-checks.yml`, `gpu-vendor-tests.yml`, `release.yml`: concurrency groups added.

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
| 2026-12-20 | `test-other-modules` at 4 forks, documentation-only skip, exact-key test caches | Not yet measured in CI |

---

**End of CI Performance Metrics**
