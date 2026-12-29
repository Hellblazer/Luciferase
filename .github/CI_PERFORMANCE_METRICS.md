# CI performance metrics

Last Updated: 2026-12-28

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
| test-batch-5 | simulation, `-Pci-batch-5`: the CHOAM cluster scenes in one test JVM | 15 min |
| test-other-modules | grpc, common, lucien, lucien-distributed, sentry, render, portal | 20 min |
| build-status | the verdict and the per-module test floors | none set |

The six test jobs run in parallel after compile. The package list of each simulation batch is in [TEST_FRAMEWORK_GUIDE.md](../TEST_FRAMEWORK_GUIDE.md#cicd-test-distribution).

A documentation-only change (every changed file `*.md`, under `.beads/`, `LICENSE` or a markdown lint configuration) skips compile and the test jobs. `build-status` still runs and asserts that they were skipped.

The test jobs restore the compile job's cache, `~/.m2/repository` and every `target/`, by its exact key `luciferase-maven-<sha>`, and fail on a miss: `surefire:test` does not compile, so an entry from another commit would run that commit's classes. If the entry has been evicted, "Re-run all jobs" rebuilds it; "Re-run failed jobs" fails on the same miss. `.github/workflows/cache-cleanup.yml` deletes a pull request's cache entries when it closes.

## Job times

One pull request run of the current packages, and the median and range of five successful pushes to `main` before PR 516, all on 2026-12-28. None of the six includes the split: `test-batch-5` was not yet its own job, and the CHOAM scenes were the second step of `test-batch-2`.

| Job | Run 52406328352 (commit `048088514`) | Five runs of `main` before PR 516, median (range) |
|-----|--------------------------------------|---------------------------------------------------|
| changes | 6 s | 9 s (8 to 12) |
| compile | 221 s | 195 s (150 to 227) |
| test-batch-1 | 231 s | 279 s (268 to 320) |
| test-batch-2, both steps | 765 s | not comparable |
| test-batch-3 | 187 s | 186 s (176 to 194) |
| test-batch-4 | 121 s | not comparable |
| test-other-modules | 1026 s | 994 s (654 to 1018) |
| build-status | 12 s | 13 s (11 to 17) |

The five `main` runs are 52298798501, 52314654767, 52327236040, 52349246285 and 52376176379. They ran Delos 0.5.3, not 0.5.5, and had eight package groups in `test-batch-2` that PR 516 moved to `test-batch-4`, so their figures for those two jobs and for the CHOAM step are left out.

Three later `main` runs, 52409718055, 52415279926 and 52416123307, failed in `test-batch-3` on `CrossProcessMigrationTest.testWeakReferenceGCRace`: a migration phase ran over its 100 ms bound. The change that splits `test-batch-2` also fixes that test.

Run 52406328352 took 21 min 26 s from the start of `changes` to the end of `build-status`, along the path changes, compile, `test-other-modules`, `build-status`. `test-other-modules` used 1026 s of its 1200 s limit; in its Maven reactor lucien took 10:20 and render 4:30. The compile job's "Check CI test coverage" step took 120 s of the 221 s. In `test-batch-2` the von and transport step took 16 s (498 tests) and the CHOAM step 689 s (124 tests).

## The split of test-batch-2

The split had not run when this was written. `test-batch-2` without the consensus step and `test-batch-5` are not yet measured.

The estimate for `test-batch-5` is the consensus step's measured time plus the job's setup, from the step times of run 52406328352: 689 s for the CHOAM step plus 33 s (set up job 2, checkout 3, GraalVM 19, Maven wrapper 3, cache restore 5, post-restore 1; the new job has no apt step) is 722 s. With the seconds between steps and variation between runners, that is 720 to 750 s of its 900 s limit.

The split leaves the end-to-end time unchanged on a run like 52406328352, where compile then `test-other-modules` (1026 s of its 1200 s limit) is the longest path. `test-other-modules` is not always that long: on `main` run 52298798501 it took 654 s and the old `test-batch-2`, at 746 s, ended last. On such a run `test-batch-5` ends last, and the split saves only what left the job, the 16 s von and transport step and the 21 s apt step.

## What the guards check

The compile job runs these before it builds. Each script also has a fixture suite that runs in the same step.

- `scripts/check-ci-coverage.sh`: every module with tests is in a CI test command; every simulation `*Test.java` is in exactly one `ci-batch-N` profile or on a listed exclusion, and every profile is run; `consensus/choam` runs only in `ci-batch-5`, which pins one JVM; every job that runs tests is in the `needs` of `build-status`; every test that does not execute in CI is recorded in `.github/ci-gated-tests.json`. It also fails on test selection configuration it does not model, and when it examined fewer modules, batches or files than its floors. The full rules are in [TEST_FRAMEWORK_GUIDE.md](../TEST_FRAMEWORK_GUIDE.md#cicd-test-distribution).
- `scripts/check_selfhosted_workflows.py`: a job on a self-hosted runner may run only on a schedule or a manual dispatch, in this repository, with read-only contents permission.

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

The default build and `maven.yml` exclude `@Tag("performance")`. `.github/workflows/weekly-performance.yml` runs those tests with `./mvnw test -Pperformance -Dtest.forks=4` on the self-hosted hellmini pool (`lab-mac-m`, 6 cores and 10 GB), Sundays at 12:00 UTC and on manual dispatch, with a 60 minute limit. `scripts/perf_baseline_check.py` then compares the reports with `.github/perf-baseline-hellmini.json`, which holds 477 tests from runs 50666711196 and 50668572780 (2026-12-20); its `about` text says which tests are known failures and which durations were replaced since. The baseline is valid for hellmini at `lab-mac-m` only.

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
