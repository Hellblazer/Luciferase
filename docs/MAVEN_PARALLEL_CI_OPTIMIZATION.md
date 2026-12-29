# Maven Parallel Test Execution and CI Optimization

**Last Updated**: 2026-12-28
**Status**: Active
**Owner**: Project Maintainers

This document describes the CI workflow in `.github/workflows/maven.yml` (workflow name "Java CI") as it stands at HEAD, and how to run the same batches locally. It replaces the January 2026 description, which named modules that do not exist in this repository.

---

## Workflow Overview

The workflow runs on pushes to `main` and on pull requests targeting `main`. It has a `changes` job that classifies the changed files, one compile job, five simulation test batches, one test job for the other modules, and a status job. A documentation-only change skips compile and the test jobs.

```mermaid
graph TD
    A["compile<br/>graalvm 25, mvnw test-compile install -DskipTests,<br/>one warm-up test, cache save"]
    B["test-batch-1<br/>-Pci-batch-1 (simulation)"]
    C["test-batch-2<br/>-Pci-batch-2 (simulation)"]
    D["test-batch-3<br/>-Pci-batch-3 (simulation)"]
    E["test-batch-4<br/>-Pci-batch-4 (simulation)"]
    F["test-batch-5<br/>-Pci-batch-5 (simulation)"]
    G["test-other-modules<br/>grpc, common, lucien, lucien-distributed, sentry, render, portal"]
    H["build-status<br/>fails unless all six succeed"]

    A --> B
    A --> C
    A --> D
    A --> E
    A --> F
    A --> G
    B --> H
    C --> H
    D --> H
    E --> H
    F --> H
    G --> H
```

Every test job `needs: compile`, restores the Maven cache and `**/target/` written by the compile job (keyed on the commit SHA), and runs with `CI: true`. All but `test-batch-5` run their tests under `xvfb-run`. The status job is `if: always()` and exits 1 if any test job did not succeed (on a documentation-only change, if any was not skipped).

---

## Compile Job

The compile job sets up GraalVM Java 25, writes `~/.m2/settings.xml` with the `github` and `github-prime-mover` server credentials, and runs:

```bash
./mvnw -batch-mode clean test-compile install -DskipTests --file pom.xml
```

It then runs one small test of `common` (`surefire:test -pl common -Dtest=IntArrayListTest`) so that surefire resolves its JUnit provider and the Maven cache holds it: `-DskipTests` never resolves the provider, and without this step the test jobs all fetched it from Maven Central at once (HTTP 429, Luciferase-8znoq.57). The step deletes `common/target/surefire-reports` afterwards, because the test jobs restore `**/target/` and the floor check sums every report under it; `scripts/check_ci_coverage.py` fails when a `-Dtest` run in a job that does not summarize its reports has no such `rm`. Last, the job saves the Maven repository and `target/` directories to the cache.

---

## Test Batches

### Simulation batches (test-batch-1 to test-batch-5)

Each batch job runs one Maven profile from `simulation/pom.xml`. The profile adds surefire `<includes>`; `ci-batch-5` also pins one test JVM. The module's `excludedGroups` (the `performance` tag from the root pom) and its multiprocess `<excludes>` still apply.

```bash
xvfb-run -a ./mvnw -batch-mode surefire:test -pl simulation -Pci-batch-N --file pom.xml
```

`test-batch-5` runs the same command without `xvfb-run`.

| Job | Profile | Test packages included (`**/<pkg>/**/*Test.java`) |
|-----|---------|------------------------------------------------|
| test-batch-1 | ci-batch-1 | bubble, behavior, metrics (including topology/metrics), validation, tumbler, viz, spatial, lifecycle, config, events (including topology/events), SingleBubble*Test (top-level simulation package) |
| test-batch-2 | ci-batch-2 | von, transport |
| test-batch-3 | ci-batch-3 | causality, distributed/migration, distributed/grid |
| test-batch-4 | ci-batch-4 | distributed (top-level tests), distributed/integration, distributed/network, delos, consensus/committee, consensus/ownership, ghost, integration (the top-level simulation/integration package), topology (top-level classes only), animation, entity, persistence, scheduling, tick, examples |
| test-batch-5 | ci-batch-5 | consensus/choam, in one surefire JVM (the profile pins it) |

Each simulation batch has `timeout-minutes: 15`.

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

Pull request run 52406328352 (2026-12-28, commit `048088514`) took about 21 minutes: compile (221 s), then `test-other-modules` (1026 s), the longest job. The job times of that run and of `main`, and the times since `test-batch-5` became its own job, are in `.github/CI_PERFORMANCE_METRICS.md`.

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
- `.github/CI_PERFORMANCE_METRICS.md`: job times, what the guards check, how to measure again
