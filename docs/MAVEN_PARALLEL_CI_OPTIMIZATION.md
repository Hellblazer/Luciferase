# Maven Parallel Test Execution and CI Optimization

**Last Updated**: 2026-12-20
**Status**: Active
**Owner**: Project Maintainers

This document describes the CI workflow in `.github/workflows/maven.yml` (workflow name "Java CI") as it stands at HEAD, and how to run the same batches locally. It replaces the January 2026 description, which named modules that do not exist in this repository.

---

## Workflow Overview

The workflow runs on pushes to `main` and on pull requests targeting `main`. It has one compile job, four simulation test batches, one test job for the other modules, and a status job.

```mermaid
graph TD
    A["compile<br/>graalvm 25, mvnw test-compile install -DskipTests,<br/>one warm-up test, cache save"]
    B["test-batch-1<br/>-Pci-batch-1 (simulation)"]
    C["test-batch-2<br/>-Pci-batch-2 (simulation)"]
    D["test-batch-3<br/>-Pci-batch-3 (simulation)"]
    E["test-batch-4<br/>-Pci-batch-4 (simulation)"]
    G["test-other-modules<br/>grpc, common, lucien, lucien-distributed, sentry, render, portal"]
    H["build-status<br/>fails unless all five succeed"]

    A --> B
    A --> C
    A --> D
    A --> E
    A --> G
    B --> H
    C --> H
    D --> H
    E --> H
    G --> H
```

Every test job `needs: compile`, restores the Maven cache and `**/target/` written by the compile job (keyed on the commit SHA), and runs under `xvfb-run` with `CI: true`. The status job is `if: always()` and exits 1 if any test job did not succeed.

---

## Compile Job

The compile job sets up GraalVM Java 25, writes `~/.m2/settings.xml` with the `github` and `github-prime-mover` server credentials, and runs:

```bash
./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml
```

It then runs one small test of `common` (`surefire:test -pl common -Dtest=IntArrayListTest`) so that surefire resolves its JUnit provider and the Maven cache holds it: `-DskipTests` never resolves the provider, and without this step all six test jobs fetched it from Maven Central at once (HTTP 429, Luciferase-8znoq.57). The step deletes `common/target/surefire-reports` afterwards, because the test jobs restore `**/target/` and the floor check sums every report under it; `scripts/check_ci_coverage.py` fails when a `-Dtest` run in a job that does not summarize its reports has no such `rm`. Last, the job saves the Maven repository and `target/` directories to the cache.

---

## Test Batches

### Simulation batches (test-batch-1 to test-batch-4)

Each batch job runs one Maven profile from `simulation/pom.xml`, except `test-batch-2`, which runs `ci-batch-2` and then `ci-batch-5`. The profile adds surefire `<includes>` only. The module's `excludedGroups` (the `performance` tag from the root pom) and its multiprocess `<excludes>` still apply.

```bash
xvfb-run -a ./mvnw -batch-mode surefire:test -pl simulation -Pci-batch-N --file pom.xml
```

| Job | Profile | Test packages included (`**/<pkg>/**/*Test.java`) |
|-----|---------|------------------------------------------------|
| test-batch-1 | ci-batch-1 | bubble, behavior, metrics (including topology/metrics), validation, tumbler, viz, spatial, lifecycle, config, events (including topology/events), SingleBubble*Test (top-level simulation package) |
| test-batch-2 | ci-batch-2 | von, transport |
| test-batch-2, second step | ci-batch-5 | consensus/choam, in one surefire JVM (the profile pins it); runs after a failed first step too |
| test-batch-3 | ci-batch-3 | causality, distributed/migration, distributed/grid |
| test-batch-4 | ci-batch-4 | distributed (top-level tests), distributed/integration, distributed/network, delos, consensus (including consensus/committee/integration, without consensus/choam), ghost (folded in from the former test-batch-5, Luciferase-8znoq.85), integration (the top-level simulation/integration package), topology (top-level classes only), animation, entity, persistence, scheduling, tick, examples |

Batch 4 sets `timeout-minutes: 15` like the other simulation batches.

### Other modules (test-other-modules)

```bash
xvfb-run -a ./mvnw -batch-mode surefire:test \
  -pl grpc,common,lucien,lucien-distributed,sentry,render,portal \
  "-Drender.excludedGroups= | memory-intensive" "-Dportal.excludedGroups= | javafx" \
  --file pom.xml
```

The render and portal overrides add `memory-intensive` (render) and `javafx` (portal) to the excluded tags. The job has `timeout-minutes: 20`.

---

## Timings

The figures are the job times of the run of `main` at commit 8892c807 on 2026-12-20 (workflow run 50617075626). One run is one sample; the batch times vary with the runner.

| Job | Duration (2026-12-20 run) |
|-----|---------------------------|
| compile | 105 s |
| test-batch-1 | 113 s |
| test-batch-2 | 72 s |
| test-batch-3 | 189 s |
| test-batch-4 | 49 s |
| test-batch-5 (since folded into test-batch-4) | 39 s |
| test-other-modules | 546 s (the long pole) |
| build-status | 7 s |

The test jobs run in parallel after compile, so the wall-clock time is the compile job plus `test-other-modules`, about 11 minutes. The batch times in `.github/CI_PERFORMANCE_METRICS.md` (January 2026) describe an older split of the tests and no longer apply.

---

## Local Runs

The Maven `-T` option runs modules in parallel on one machine:

```bash
mvn clean test -T 4            # four threads
mvn clean test -T 1C           # one thread per core
mvn test -pl lucien            # one module
mvn test -pl simulation -Pci-batch-1   # one CI batch, as CI runs it
```

Use `-pl '!module'` to leave a module out of a reactor build.

Local timings were not re-measured for this revision, so no local speedup figure is given.

---

## Repository Resolution Order

The root `pom.xml` lists Maven Central first, then the three GitHub Packages repositories (`gpu-support`, `Prime-Mover`, `Delos`). Central comes first so that the common artifacts resolve before any GitHub Packages request. The CI settings file uses the `github` and `github-prime-mover` server ids for the Packages repositories.

---

## Troubleshooting

**A batch times out.** The batch's `timeout-minutes` is 15 (simulation batches) or 20 (other modules). Raise it in `.github/workflows/maven.yml`, or split the batch's `<includes>` in the matching `ci-batch-N` profile.

**Tests pass in parallel locally but fail in CI.** Run the same batch locally with `-Pci-batch-N` and without `-T`, then check the test for shared static state or wall-clock use. Production code takes time from the `Clock` interface in `common`, not from `System.currentTimeMillis()`.

**Dependency resolution is slow.** Check the Maven log for the repository that answers: `mvn -X clean install | grep -i "central\|github"`.

---

## Related Files

- `.github/workflows/maven.yml`: the workflow described here
- `simulation/pom.xml`: the `ci-batch-1` to `ci-batch-5` profiles
- `pom.xml`: `excludedGroups` default and repository order
- `.github/CI_PERFORMANCE_METRICS.md`: the January 2026 timing record (older batch split)
