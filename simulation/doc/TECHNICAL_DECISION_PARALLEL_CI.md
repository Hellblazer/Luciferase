# Technical Decision Record: Parallel CI Test Workflow

**Last Updated**: 2026-12-28
**Status**: Implemented. In use for all runs of `.github/workflows/maven.yml`.
**Decision date**: 2026-01-13
**Owner**: Project Maintainers
**Impact**: see Results (January 2026)

Each section heading says whether the section is history (as of 2026-01-13) or current (`.github/workflows/maven.yml` and `simulation/pom.xml` as they are on 2026-12-28). The timings in this record are from the first clean run (commit 94e31da, 2026-01-13) and describe that day's workflow; current job times are in [CI_PERFORMANCE_METRICS.md](../../.github/CI_PERFORMANCE_METRICS.md).

---

## Context (history, 2026-01-13)

### Problem statement

The CI workflow ran the test suite sequentially, which gave:

- 20-30+ minute CI runs for the full test suite
- A 10-12 minute compile phase, dominated by dependency resolution through GitHub Packages
- A slow feedback loop during test stabilization

The simulation module had 221 test files at the time of the decision (2026-01-13). It has 686 test Java files on 2026-12-28.

### Additional context

Sprint A required five consecutive clean CI runs. Run sequentially, that was 2-2.5 hours of waiting before any investigation.

---

## Decision (current, 2026-12-28)

Run compile once, then run the test batches in parallel, following the Delos repository pattern:

1. **One compile job** builds all modules once and saves the Maven cache under a commit-specific key.
2. **Six test jobs** run in parallel: five simulation batches and one job for the other modules. A fifth batch of consensus and ghost tests was folded into batch 4 on 2026-12-20 (Luciferase-8znoq.85). The fifth batch of today holds the `consensus/choam` cluster scenes, which have their own job because they run for about twelve minutes on one test JVM.
3. **One aggregator job** (`build-status`) reports the combined result. It runs with `if: always()`.
4. **Maven Central first** in the repository list, so dependency resolution does not wait on GitHub Packages.

### Architecture

```
compile (saves cache luciferase-maven-${{ github.sha }})
   |-> test-batch-1  (simulation, -Pci-batch-1)
   |-> test-batch-2  (simulation, -Pci-batch-2)
   |-> test-batch-3  (simulation, -Pci-batch-3)
   |-> test-batch-4  (simulation, -Pci-batch-4)
   |-> test-batch-5  (simulation, -Pci-batch-5)
   `-> test-other-modules  (grpc, common, lucien, lucien-distributed, sentry, render, portal)
          |
          v
       build-status  (needs changes and all six; if: always())
```

---

## Test distribution (current, 2026-12-28)

The simulation tests are in five Maven profiles, `ci-batch-1` to `ci-batch-5` in `simulation/pom.xml`, one job for each. Each profile sets surefire `<include>` patterns. The batches are run with `surefire:test`, after the compile job has built the classes.

| Batch | Profile | Test packages (surefire includes) |
|-------|---------|-----------------------------------|
| 1 | `ci-batch-1` | bubble, behavior, animals, metrics (including topology/metrics), validation, tumbler, viz, spatial, lifecycle, config, events (including topology/events), and `SingleBubble*Test` in the top-level simulation package |
| 2 | `ci-batch-2` | von, transport |
| 3 | `ci-batch-3` | causality, distributed/migration, distributed/grid |
| 4 | `ci-batch-4` | distributed (top level), distributed/integration, distributed/network, delos, consensus/committee, consensus/ownership, ghost, integration (the top-level simulation/integration package), topology (top-level classes only), animation, entity, persistence, scheduling, tick, examples |
| 5 | `ci-batch-5` | consensus/choam, in one surefire JVM (the profile pins it) |
| Other | none (module list) | grpc, common, lucien, lucien-distributed, sentry, render, portal |

Timings from the first clean run (commit 94e31da, 2026-01-13): batch 1 1m07s, batch 2 8m42s, batch 3 4m31s, batch 4 8m28s, batch 5 48s, other modules 3m15s. Batches 2 and 4 set the total then. Batch 5 in that list was the former consensus and ghost batch. On run 52423710348 (2026-12-29) `test-batch-5` set the total.

---

## Implementation details (current, 2026-12-28)

### 1. Compile job caching

The compile job saves the Maven cache under `luciferase-maven-${{ github.sha }}`. The compile job's own `restore-keys` fall back to the same branch, then `main`, then any `luciferase-maven-` key, to speed up its build. The test jobs restore only the exact key, with `fail-on-cache-miss: true` and no `restore-keys` (changed 2026-12-20, Luciferase-8znoq.62 and .83): `surefire:test` does not compile, so a fallback entry from another commit would run that commit's classes.

The cache holds `~/.m2/repository` and `**/target/`, so test jobs do not recompile.

### 2. Maven Central first (history, 2026-01-13)

Before the change, Maven tried the GitHub Packages repositories first. Dependency resolution then waited for timeouts of 5 to 10 minutes or more. The fix puts Maven Central first in the repository list.

On the first clean run the compile step went from 10-12 minutes to 54 seconds.

### 3. Maven modules, not packages

The `-pl` arguments take Maven module names (directories with a `pom.xml`). The Java package names under `simulation` (`von`, `transport`, `causality`, and so on) are not modules, so the batches select them with surefire includes, not with `-pl`. `von` is a package inside `simulation`.

### 4. Workflow structure

- `needs: compile` on every test job, and `compile` needs `changes`, which skips both on a documentation-only change.
- `timeout-minutes` set per job (15 for batches 1 to 4, 30 for `test-batch-5` and for the other modules).
- `if: always()` on the aggregator, so it reports even when a test job fails.
- `xvfb-run -a` on the test commands, for the JavaFX and portal tests, except `test-batch-5`.
- Test commands: `./mvnw -batch-mode surefire:test -pl simulation -Pci-batch-N`. The other-modules job runs `-pl grpc,common,lucien,lucien-distributed,sentry,render,portal`, with the excluded groups passed as `-Drender.excludedGroups` and `-Dportal.excludedGroups`.

### 5. Module list correction (history, 2026-01-13)

The first version of the workflow named modules that do not exist: `von`, `e2e-test` and `gpu-test-framework`. `von` is a package in `simulation`; `e2e-test` is not in the repository; `gpu-test-framework` is an external dependency. The list was corrected to the modules in the root `pom.xml`.

### 6. Aggregator

`build-status` checks the result of each test job and fails if any of them is not `success`, or, on a documentation-only change, not `skipped`. The step prints the per-job results. It then checks the tests executed per module against `.github/test-floors.json`.

---

## Results (history, 2026-01-13)

### Performance (first clean run, commit 94e31da, 2026-01-13)

| Step | Before (sequential) | After (parallel) |
|------|---------------------|------------------|
| Total | 20-30+ minutes | about 12 minutes (set by the longest batch) |
| Compile | 10-12 minutes | 54 seconds |
| Tests | 10-15 minutes | about 8.5 minutes (longest batch) |

Per-job timings for that run are under Test distribution. These figures come from one run on one day. They were not re-measured for this update.

### Developer experience

Sprint A's five-run wait was estimated at 2-2.5 hours sequential against about 1 hour in parallel. The estimate is from the decision date and was not measured on later runs.

---

## Consequences (current, 2026-12-28)

### Positive

1. Faster feedback during test stabilization.
2. Per-batch results in one aggregator status.
3. SHA-specific caching keeps each run tied to its commit.

### Negative

1. Failures are spread across several jobs, so a developer must read more than one log.
2. A cache miss fails the test jobs; they do not compile. "Re-run failed jobs" fails again on a miss, and "Re-run all jobs" runs the compile job again and saves the entry.
3. Six concurrent test jobs use more runner minutes than one job.
4. After compile, the longest test job sets the total time, and it need not be a simulation batch: it is `test-other-modules` on some runs and `test-batch-5` on others. Job times have to be reviewed as tests are added.

### Mitigation

- The architecture is documented here and in the workflow comments.
- A cache miss is not covered by a fallback: the test jobs need the exact key and fail without it. The compile job's `restore-keys` only speed up its own build.
- Batch membership is set in the `ci-batch-N` profiles in `simulation/pom.xml`. Rebalance there.

---

## Alternatives considered (history, 2026-01-13)

### 1. Surefire parallel execution in one job

Rejected. Output is interleaved, one hung test blocks the job, and there is no per-batch progress.

### 2. Run only affected tests

Rejected. Dependency analysis is complex, and integration failures can be missed. Sprint A needed the full suite.

### 3. Fewer, larger batches

Rejected. Longer batches, coarser failure reporting, and less visibility into slow categories.

### 4. Keep sequential execution

Rejected. The wait was too long for the stabilization work.

---

## Lessons learned (history, 2026-01-13)

1. Dependency resolution mattered more than test execution. The repository order gave the largest compile speedup.
2. SHA-specific cache keys with a fallback chain gave deterministic caching with few misses.
3. The module list must be checked against `pom.xml`, not assumed. The first version did not match it.
4. The Delos workflow pattern transferred with small changes for the module structure.
5. With parallel jobs, the slowest batch sets the total.

---

## Future improvements (history, with status as of 2026-12-28)

These were proposed on 2026-01-13. Status on 2026-12-28 is noted for each.

1. **Split batches 2 and 4** (the longest then, about 8.5 minutes each). The batches have since been rebalanced: on 2026-12-28 eight package groups moved from batch 2 to batch 4, and the CHOAM scenes got their own job.
2. **Cache warming** for common dependencies in the compile job. Done for the surefire provider: the compile job runs one test of `common` before it saves the cache.
3. **Flaky test monitoring** with retries or flake detection. Some tests are disabled in CI with `@DisabledIfEnvironmentVariable(named = "CI", ...)`. No rerun or retry setting was found in the workflow or in the root and `simulation` poms.
4. **Test categorization** with tags for fast, integration and slow tests. Not done.
5. **Per-batch runtime tracking** and regression alerts. Not done.

---

## References (current, 2026-12-28)

- Delos workflow (reference implementation): `Delos/.github/workflows/maven.yml` in the sister repository
- Sprint A epic: Luciferase-k91e
- Commits: 3d143a7 (parallel workflow), 20f6664 (Maven Central first), 94e31da (module list correction, first clean run)
- Current workflow: `.github/workflows/maven.yml`; batch profiles: `simulation/pom.xml`

---

## Approval and review (history, 2026-01-13)

**Decision approved by**: Development team
**Implementation**: 2026-01-13
**First successful run**: commit 94e31da, all jobs passed
**Status**: In use
