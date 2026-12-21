# DSOC performance testing guide

**Last Updated**: 2026-12-20
**Status**: Current
**Owner**: Project Maintainers

## Overview

The DSOC performance tests are disabled in normal builds. They take a long time and depend on the host, so they are run
by hand or through the `performance` Maven profile. This guide lists the tests, how to run them, and what the output
contains. It gives no reference timings, because the tests depend on the host.

## The tests

### Occlusion timing test (run in the weekly job, not disabled)

- Class: `DsocOcclusionTimingTest` (`lucien/src/test/java/com/hellblazer/luciferase/lucien/occlusion/`), methods
  `dsocAgainstTheStandardCullOnASceneWithOccluders` and `whereTheOcclusionPathSpendsItsTime`, both
  `@Tag("performance")`. Run one with `mvn test -pl lucien -Dtest=DsocOcclusionTimingTest`.
- The scene is `DsocOcclusionScene`: seeded slab occluders between the camera and the entities, on Octree, Tetree and
  Prism, 1,000, 10,000 and 50,000 entities, 4, 16 and 48 occluders. Three copies of each index (standard cull, DSOC as
  shipped, DSOC forced on) are timed in alternating windows and compared by the median of the paired ratios, the method
  `DSOCPerformanceRegressionTest` uses for its frustum-culling case.
- It prints the table and asserts only what the measurement needs (the occlusion path returned fewer entities than the
  standard cull, so the scene occludes). It asserts no speed bound, because DSOC wins nowhere on the laptop the figures
  were taken on; the figures are in [DSOC_CURRENT_STATUS.md](DSOC_CURRENT_STATUS.md). Add a bound where a win is
  measured.
- `DsocOcclusionCorrectnessTest` is the untagged half: it checks that DSOC never drops an entity that an independent
  oracle calls visible.

### Basic performance tests

- Class: `DSOCPerformanceTest` (`lucien/src/test/java/com/hellblazer/luciferase/lucien/occlusion/`)
- Methods, each annotated `@Tag("performance")` and `@Disabled`:
  - `testDSOCPerformanceComparison()`: DSOC against no DSOC across entity counts and occlusion ratios
  - `testDynamicScenePerformance()`: a scene with moving entities

### JMH benchmarks

- Class: `DSOCPerformanceBenchmark` (`lucien/src/test/java/com/hellblazer/luciferase/lucien/benchmark/`), annotated
  `@Tag("benchmark")` and `@Disabled`.
- Benchmark methods: `benchmarkOctreeWithDSOC()`, `benchmarkOctreeWithoutDSOC()`, `benchmarkTetreeWithDSOC()`,
  `benchmarkTetreeWithoutDSOC()`.
- Parameters, from the `@Param` annotations: entity counts 1000, 10000 and 100000; occlusion ratios 0.1, 0.3, 0.5, 0.7
  and 0.9; dynamic entity ratios 0.0, 0.2 and 0.5; Z-buffer resolutions 512, 1024 and 2048.

### JMH runner

- Class: `DSOCBenchmarkRunner`, method `runDSOCBenchmarks()`. It is a JUnit wrapper that runs the JMH benchmarks above.
  It is annotated `@Disabled` and `@Tag("benchmark")`.

## Running

Run one class with Surefire. The `@Disabled` annotation must be removed or the class must be run through an IDE, because
Surefire skips disabled tests.

```bash
mvn test -Dtest=DSOCPerformanceTest
mvn test -Dtest=DSOCBenchmarkRunner
```

Run the `performance` profile from the root `pom.xml`. It clears the excluded test groups so tests tagged `performance`
run:

```bash
mvn test -Pperformance
```

The `performance` profile in the root `pom.xml` runs the classes tagged `performance` and excludes `performance-long`. The `performance` profile in `lucien/pom.xml` sets a performance output directory. No environment variable is read. Read the profile before using it, because it is shared with other spatial index performance tests.

## Output

`DSOCPerformanceTest` prints a comparison for each index type. Each block gives the frame time with and without DSOC,
the speedup, the occlusion rate, the active TBV count and the TBV hit rate. The JMH runner prints the standard JMH
table. Output depends on the host and on the JVM, so this guide does not show sample numbers.

## Interpreting results

- Frame time: average time for one frustum cull call.
- Speedup: frame time without DSOC divided by frame time with DSOC. Above 1.0 means DSOC is faster.
- Occlusion rate: fraction of entities culled by occlusion.
- Active TBVs: temporal bounding volumes in use.
- TBV hit rate: fraction of TBV predictions that held.

Compare runs on one host with the same parameters. Run the no-DSOC case first to get a baseline. Use a fixed random seed
in the test when comparing two runs.

## Test host

- Give the test JVM enough heap for the largest entity count (100000 in the benchmark). The Z-buffer size grows with the
  resolution parameter.
- Stop other heavy work on the host while a timing run is in progress.
- Heavy runs go through the lab wrapper described in the project CLAUDE.md (`lab-run` or `lab-remote`), not on a shared
  CI host.

## CI

The performance tests are excluded from the normal test run. Run them on a schedule or on a dedicated host. Keep the
results with their date and host, so later runs can be compared with them.

## Updating this guide

When a test changes, update the class and method names here, and the parameter values if the `@Param` annotations
change. Do not add timings without the host, the date and the command that produced them.
