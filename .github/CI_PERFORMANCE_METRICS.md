# CI performance metrics

Last Updated: 2026-12-30

This file describes the workflow in `.github/workflows/maven.yml` (name "Java CI"), how long its jobs take, what its guards check and how to measure it again.

## Job layout

The workflow runs on pushes to `main` and on pull requests to `main`. A new push to a pull request cancels that pull request's run. A run on `main` is never cancelled once it has started: later runs queue behind it, and GitHub keeps only the newest pending one.

| Job | What it runs | Time limit |
|-----|--------------|------------|
| changes | classifies the changed files (`scripts/classify-changes.sh`) | 5 min |
| compile | the guard scripts, then `test-compile install -DskipTests`, then saves the Maven cache | none set |
| test-batch-1 | simulation, `-Pci-batch-1` | 15 min |
| test-batch-2 | simulation, `-Pci-batch-2` | 15 min |
| test-batch-3 | simulation, `-Pci-batch-3` | 15 min |
| test-batch-4 | simulation, `-Pci-batch-4` | 15 min |
| test-batch-5 | simulation, `-Pci-batch-5`: the CHOAM cluster scenes in one test JVM | 30 min |
| test-other-modules | grpc, common, lucien, lucien-distributed, sentry, render, portal | 30 min |
| build-status | the verdict and the per-module test floors | none set |

`test-batch-5` and `test-other-modules` have longer limits than the other batches. The scenes of `test-batch-5` take about 12 minutes on one JVM and carry 60-second hang guards, and the job took 16.4 minutes on PR 550, too close to its earlier limit of 20. `test-other-modules` took 14 to 17 minutes on its runs of 2026-12-29, and a slow runner on 2026-12-30 reached 20 minutes while render's tests were still passing. The limits guard against a hang and are not performance bounds.

The six test jobs run in parallel after compile. The package list of each simulation batch is in [TEST_FRAMEWORK_GUIDE.md](../TEST_FRAMEWORK_GUIDE.md#cicd-test-distribution).

A documentation-only change (every changed file `*.md`, under `.beads/`, `LICENSE` or a markdown lint configuration) skips compile and the test jobs. `build-status` still runs and asserts that they were skipped.

The test jobs restore the compile job's cache, `~/.m2/repository` and every `target/`, by its exact key `luciferase-maven-<sha>`, and fail on a miss: `surefire:test` does not compile, so an entry from another commit would run that commit's classes. If the entry has been evicted, "Re-run all jobs" rebuilds it; "Re-run failed jobs" fails on the same miss. `.github/workflows/cache-cleanup.yml` deletes a pull request's cache entries when it closes.

## Job times

Run 52423710348 (pull request, commit `34cd74095`, 2026-12-29 UTC) is the first run of the current layout. The other two columns are from the layout before the split, when the CHOAM scenes were the second step of `test-batch-2`.

| Job | Run 52423710348, current layout | Before the split: run 52406328352 (commit `048088514`) | Before the split: five runs of `main` before PR 516, median (range) |
|-----|---------------------------------|--------------------------------------------------------|---------------------------------------------------------------------|
| changes | 8 s | 6 s | 9 s (8 to 12) |
| compile | 204 s | 221 s | 195 s (150 to 227) |
| test-batch-1 | 257 s | 231 s | 279 s (268 to 320) |
| test-batch-2 | 46 s | 765 s, both steps | not comparable |
| test-batch-3 | 182 s | 187 s | 186 s (176 to 194) |
| test-batch-4 | 104 s | 121 s | not comparable |
| test-batch-5 | 723 s | part of test-batch-2 | not comparable |
| test-other-modules | 684 s | 1026 s | 994 s (654 to 1018) |
| build-status | 14 s | 12 s | 13 s (11 to 17) |

Run 52423710348 took 16 min 13 s from the start of `changes` to the end of `build-status`, along the path changes, compile, `test-batch-5`, `build-status`; `test-other-modules` finished 40 s before `test-batch-5`. The `test-batch-5` test step took 697 s (124 tests) and the `test-batch-2` step 19 s (498 tests). The estimate for the `test-batch-5` job before it had run was 722 s. The compile job's "Check CI test coverage" step took 108 s of the 204 s. The first push to `main` with the split, run 52441048998, took 707 s for `test-batch-5`.

The split took `test-batch-2` from 765 to 790 s (runs 52406328352 and 52417619474) down to 46 s. The longest path is still compile, then the longer of `test-other-modules` and `test-batch-5`.

Job times vary by minutes between runs. `test-other-modules` took 684 s on run 52423710348, and 1026, 1008 and 989 s on runs 52406328352, 52416123307 and 52417619474, with no change to the sources or poms of its modules between those commits.

The five `main` runs are 52298798501, 52314654767, 52327236040, 52349246285 and 52376176379. They ran Delos 0.5.3, not 0.5.5, and had eight package groups in `test-batch-2` that PR 516 moved to `test-batch-4`, so their figures for those two jobs and for the CHOAM scenes are left out.

Four later `main` runs, 52409718055, 52415279926, 52416123307 and 52434477949, failed in `test-batch-3` on `CrossProcessMigrationTest.testWeakReferenceGCRace`: a migration phase ran over its 100 ms bound. PR 524, which split `test-batch-2`, also fixed that test.

## What the guards check

The compile job runs these before it builds. Each script also has a fixture suite that runs in the same step.

- `scripts/check-ci-coverage.sh`: every module with tests is in a CI test command; every simulation `*Test.java` is in exactly one `ci-batch-N` profile or on a listed exclusion, and every profile is run; `consensus/choam` runs only in `ci-batch-5`, which pins one JVM; every job that runs tests is in the `needs` of `build-status`; every test that does not execute in CI is recorded in `.github/ci-gated-tests.json`. It also fails on test selection configuration it does not model, and when it examined fewer modules, batches or files than its floors. The full rules are in [TEST_FRAMEWORK_GUIDE.md](../TEST_FRAMEWORK_GUIDE.md#cicd-test-distribution).
- `scripts/check_selfhosted_workflows.py`: a job on a self-hosted runner may run only on a schedule or a manual dispatch, in this repository, with read-only contents permission.
- `scripts/gpu_test_floors.py list`: `.github/gpu-test-floors.json`, the class list of the weekly GPU job (`weekly-gpu.yml`), can be read. That job runs on no pull request; `check-ci-coverage.sh` also fails when a GPU-gated test class of `render` or `portal` is missing from the file.

After compiling, the compile job runs one test of `common` so that the saved cache holds the surefire provider and the test jobs do not all fetch it from Maven Central at once.

`build-status` then runs:

- `scripts/check-build-status.sh`: every test job succeeded, or the change is documentation only and every test job was skipped.
- `scripts/check-test-floors.sh check`: tests executed per module, summed over the test jobs, against `.github/test-floors.json`. A count below the floor fails. A count above it fails on a pull request that changes test sources, a `pom.xml` or `maven.yml`, and warns elsewhere. A missing or empty set of reports from any test job fails.
- On a pull request, `scripts/check-test-floors.sh lowered`: a lowered floor needs a bead id in the title or description.

## Maven Central first

The root `pom.xml` lists Maven Central first: before the GitHub Packages repositories of gpu-support, Prime-Mover and Delos for dependencies, and before that of Prime-Mover for plugins. Common artifacts resolve without a GitHub Packages request.

## Fork count

A GitHub `ubuntu-latest` runner has 4 vCPUs, and the root `pom.xml` sets `test.forks=15`. CI passes `-Dtest.forks=4` to batches 1 to 4 and to `test-other-modules`. Render sets `render.forkCount=2` itself, and `ci-batch-5` pins one JVM. `simulation.forkCount` follows `test.forks`; a literal value there would override `-Dtest.forks` for the simulation module, the weekly performance run included, so do not merge one.

The measurements behind 4 (Luciferase-8rfa8, Luciferase-8znoq.90, Luciferase-aubon):

- Batch 1 on 4 enforced CPUs (qwent `lab-4c8g`, 2026-12-23, three runs each): 6 forks took 4% more wall time than 4 (mean 96.4 s against 92.4 s) and 48% more summed class time (462 s against 313 s), which brings a test closer to its hang guard.
- lucien on a runner (2026-12-20): five `main` runs at 15 forks took 4:12 to 7:14, with 959 to 1669 s of summed class time. Pull request runs at 4 forks took a similar wall time on about 700 s of class time. The "Report lucien timing" step of `test-other-modules` prints these figures for each run.

## Weekly performance run

The default build and `maven.yml` exclude `@Tag("performance")`. `.github/workflows/weekly-performance.yml` runs those tests with `./mvnw test -Pperformance -Dtest.forks=4` on the self-hosted hellmini pool (`lab-mac-m`, 6 cores and 10 GB), Sundays at 12:00 UTC and on manual dispatch, with a 60 minute limit. `scripts/perf_baseline_check.py` then compares the reports with `.github/perf-baseline-hellmini.json`, which holds 477 tests from runs 50666711196 and 50668572780 (2026-12-20); its `about` text says which tests are known failures and which durations were replaced since. The baseline is valid for hellmini at `lab-mac-m` only. The job sets `RUN_GPU_TESTS=true` (owner, 2026-12-23), which turns on the performance-tagged, GPU-gated tests of `render` on hellmini's Apple GPU; `-Dtest.forks=4` does not reach `render`, whose pom sets `render.forkCount`, 2.

A new failing test, fewer than 90% of the baseline's executed tests or a failed build fails the run. A slower test fails it only when the one-minute load at the start was 12 or less. The scheduled run of 2026-12-27 (52106451012) failed.

To run the same tests by hand:

```
lab-remote --host hellmini -c lab-mac-m --fetch performance-reports -- sh -c './mvnw -batch-mode test -Pperformance -Dtest.forks=4 -Dsurefire.rerunFailingTestsCount=0 -Dmaven.test.failure.ignore=true > performance.log 2>&1; mkdir -p performance-reports && for d in */target/surefire-reports; do mkdir -p performance-reports/$d && cp $d/TEST-*.xml performance-reports/$d/; done'
```

## How to measure again

```
gh run list --workflow maven.yml --branch main --limit 10 --json databaseId,conclusion,createdAt,headSha
gh run view <run-id> --json jobs --jq '.jobs[] | [.name, ((.completedAt|fromdate) - (.startedAt|fromdate))] | @tsv'
gh run view <run-id> --log | grep 'test-summary\['
```

The first lists runs, the second prints each job's time in seconds (replace `.jobs[]` with `.jobs[].steps[]` for steps), and the third prints the tests each job executed. Use successful runs, name them by id and date, and replace the table above rather than adding a second one.
