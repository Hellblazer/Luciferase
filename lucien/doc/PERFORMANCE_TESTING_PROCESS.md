# Performance Testing and Documentation Maintenance Process

**Purpose**: Procedure for collecting, validating and recording spatial index performance data in the lucien module documentation.

**Owner**: Development Team
**Review Frequency**: Monthly or after significant performance-impacting changes
**Last Updated**: 2026-12-16
**Status**: Current

## Overview

This document describes how performance data is collected and where it is recorded. All current figures live in [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md). Other documents link to that file and do not copy its numbers.

## When to Run This Process

### Mandatory Triggers

- Before a release, so release notes carry current data
- After a performance optimization, to record the change
- After a spatial index change, to check its effect on every index type
- Monthly, to keep the data current

### Optional Triggers

- Before a performance presentation
- When a performance question needs an authoritative answer
- After a JVM or infrastructure change

## Process

### Phase 1: Pre-test checks

1. Check the toolchain and heap:

   ```bash
   mvn --version
   java -XX:+PrintFlagsFinal -version | grep MaxHeapSize
   ```

2. The `performance` and `performance-full` profiles in `lucien/pom.xml` do not run a separate clean build step. Run `mvn clean` yourself if the build output is stale. The `performance` profile binds a `maven-clean-plugin` execution to `pre-integration-test`.

### Phase 2: Collect data

Performance tests are selected by JUnit tag. The environment variables `RUN_SPATIAL_INDEX_PERF_TESTS` and `RUN_PERFORMANCE_TESTS` no longer exist, and no code reads them.

**Option A: one benchmark**

```bash
mvn test -pl lucien -Dtest=OctreeVsTetreeBenchmark
```

A `-Dtest=<Class>` run names the class, so it runs without a profile, whatever its tag.

**Option B: the performance profile**

```bash
mvn clean test -pl lucien -Pperformance
```

This runs the classes tagged `performance` and excludes those tagged `performance-long`. It takes about 8 minutes on a 16-core host, and some tests in it currently fail. Each test has a 10 minute JUnit timeout. The output goes to `lucien/target/performance-output`.

**Option B2: the long classes**

```bash
mvn test -Pperformance-long
```

This runs only the `performance-long` classes, with a 4 hour timeout.

**Option C: full workflow**

```bash
mvn clean verify -pl lucien -Pperformance-full
```

The profile runs three steps: the `performance` group without `performance-long` (a failing test does not stop the build), then `OctreeVsTetreeVsPrismBenchmark` alone, whose printed tables `TestResultExtractor` parses, then the extraction to `lucien/target/performance-output/performance-data.csv`. The benchmark's entity count is capped by `performance.max.entities` (default 10000); its run time at the default has not been recorded, and the first run of the whole profile on a quiet host should record it here. `-Dperformance.max.entities=100` makes a smoke run, and that is the only size verified so far. Test output goes to `*-output.txt` files in `target/surefire-reports`, which is where the extractor reads it.

What the benchmark measures: Octree, Tetree and Prism, each loaded with the same 100, 1,000 and 10,000 entities at level 10, in a cube of edge 16384 (about 512 level-10 cells in an Octree or a Tetree, so a real tree), for insertion, k-nearest-neighbour queries with a radius of one such cell (2048), heap use, update and removal. An earlier scene used an edge of 100, which is one cell of an Octree or a Tetree: that run measured a list in one node, and its figures say nothing about a tree. Nothing has been measured with the current scene. The whole `performance-full` profile, its `performance` group step with `testFailureIgnore` and its output files, has never run end to end; only the benchmark at `-Dperformance.max.entities=100` has. A first full run on a quiet host should record its time and results here.

The profile does not rewrite `doc/PERFORMANCE_METRICS_MASTER.md`: that file holds dated figures from a known host, and a shared lab host or a loaded laptop would overwrite them. Add `-Dperformance.docs.skip=false` to let `RobustPerformanceUpdater` rewrite it, and review the diff. The benchmark reads the heap with each index still reachable and after collecting on both sides. The extractor keeps a negative memory figure in the CSV, so a bad measurement shows, and it exits with status 2 when it finds no records at all, so a failed benchmark cannot pass as an empty CSV.

**Option D: separate steps**

```bash
mvn clean test -pl lucien -Pperformance        # run the tests
mvn compile -pl lucien -Pperformance-extract   # extract data from existing results
mvn compile -pl lucien -Pperformance-docs      # update documentation from existing data
```

The `performance-archive` profile copies results to `lucien/performance-results/`. The profile list is in `lucien/pom.xml`.

### Tests that the performance profile runs

Selection is by tag. The root `pom.xml` sets the `performance` profile's surefire group to `performance` and excludes `performance-long`. Each class carries `@Tag("performance")`, or `@Tag("performance-long")` for the long ones. The file-name patterns that earlier versions of this section listed do not select tests any more. `PerformanceTagGuardTest` fails the build for a performance-named class without the tag.

`OctreeVsTetreeBenchmark` matches `*Benchmark.java`. The `Prism*ComparisonTest` pattern matches `PrismVsOctreeComparisonTest` and `PrismVsTetreeComparisonTest`. The pom also lists `**/LockFreePerformanceTest.java`, but no file of that name exists in the tree.

### Phase 3: Extract and validate data

1. Read the standard metrics from the benchmark output:

   - Insertion: entity count, Octree, Tetree and Prism times in milliseconds, at 100, 1,000 and 10,000 entities
   - k-NN search (k=10): entity count and the three index times
   - Memory: entity count, the three memory figures in MB, and the Tetree/Octree and Prism/Octree ratios

2. Sanity checks:

   - Every timing is greater than zero.
   - Memory grows with entity count.
   - No index changes by more than 10x from the previous run.
   - The ratio between two indexes stays under 10x unless the cause is known.

3. Historical comparison: compare with the previous run. Investigate any change above 25 percent, and record known causes (optimizations, regressions).

### Phase 4: Update documents

1. `PERFORMANCE_METRICS_MASTER.md` is the source of truth. Update its header (date, environment, benchmark version) and replace its tables with the new data. Add a "Historical Context" entry when a change is significant. `scripts/update-performance-docs.sh` at the repository root updates this file from benchmark output. Read the script before you run it.
2. `SPATIAL_INDEX_PERFORMANCE_COMPARISON.md`: make its tables and insight text agree with the master.
3. `PERFORMANCE_INDEX.md`: keep its workload guidance pointed at the master. Do not add figures.
4. Find documents that carry numbers and replace them with a link to the master:

   ```bash
   grep -rnE "[0-9]+(\.[0-9]+)? ?(ms|μs|MB)|[0-9]+(\.[0-9]+)?x (faster|slower)" lucien/doc/ --exclude=PERFORMANCE_METRICS_MASTER.md
   ```

   Each match is either a dated record, a historical note, or a figure to replace with a reference.

### Phase 5: Quality checks

1. Cross-reference check: search the docs for figures that do not match the master. No script performs this check in the tree. Run the grep from Phase 4 by hand.
2. Documentation review: check that the header dates are current and that each performance claim names the master or a dated benchmark.

## Automation

Nothing in this section exists in the tree. These are proposals.

- A run-everything script and a data extraction script under `scripts/`. `scripts/` holds `update-performance-docs.sh` and no other performance script.
- A Maven plugin for performance tracking.
- A scheduled GitHub Actions workflow that runs the suite and opens a pull request.
- Automatic regression alerts, a metric history store, and a release gate.

## File Inventory

### Files to update on every run

- `PERFORMANCE_METRICS_MASTER.md`: all metrics
- `SPATIAL_INDEX_PERFORMANCE_COMPARISON.md`: cross-index comparison
- `PERFORMANCE_INDEX.md`: navigation and workload guidance

### Files to update as needed

- `README.md` in the repository root, if it carries a performance summary
- Release notes, for performance highlights
- Architecture documents, where a design decision depends on a performance figure

### Files to audit

- All `lucien/doc/*.md` files
- Code comments that quote a performance figure
- Test class comments that state a performance expectation

## Success Criteria

The process has worked when:

- Every performance figure in the documentation matches the master.
- The master data is less than 30 days old.
- Every change above 25 percent has a documented cause.
- Repeat runs agree within 10 percent.

The process needs work when:

- Two documents give different figures for the same measurement.
- The master data is more than 60 days old.
- A change above 25 percent has no documented cause.
- Benchmarks fail or give inconsistent results.

## Troubleshooting

**A tagged performance class runs nothing.** Name it with `-Dtest=<Class>`, as in Option A, or use the profile that matches its tag. Check that `CI` is not set in the environment. `CIEnvironmentCheck` (`com.hellblazer.luciferase.common.testing`, in the `common` test-jar) reads CI settings.

**Results differ widely between runs.** Close other programs that use CPU or memory. Run the test several times and average the results. On a laptop, check for thermal throttling.

**Out of memory during large tests.** Raise the heap:

```bash
export MAVEN_OPTS="-Xmx8g -XX:MaxMetaspaceSize=512m"
```

**The run takes too long.** Use a smaller configuration for routine checks, and keep the full suite for releases. Surefire `-Dtest` takes a class or a pattern, for example `-Dtest='OctreeQueryPerformanceTest'`. The full profile is limited to 1800 seconds per forked process.

### Emergency procedures

If the benchmarks fail completely, keep the previous data in the master and label it with its date, for example "Data from [DATE]; current benchmarks under investigation". Record the failure and a date for its resolution.

If a major regression is found, record it in `PERFORMANCE_METRICS_MASTER.md` with a visible flag, open an issue, bisect recent commits, and consider a revert if the regression is severe.

## Process Maintenance

- Monthly: review the process, check that the tests it names still exist, and confirm that a team member can run it.
- Quarterly: review trends and the benchmark method.
- Yearly: review the process and the tooling, and archive historical data.
