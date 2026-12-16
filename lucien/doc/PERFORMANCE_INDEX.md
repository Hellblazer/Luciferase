# Performance Documentation Index

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Lucien Module Team

## Master Performance Reference

All performance figures for the lucien module are in [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md). This index does not repeat any figure. Check the master for the date and benchmark behind a number before you rely on it.

## Overview

This index points to the performance documents for the Luciferase spatial indexing library.

## Main Performance Documents

### [SPATIAL_INDEX_PERFORMANCE_COMPARISON.md](SPATIAL_INDEX_PERFORMANCE_COMPARISON.md)

Three-way comparison of Octree, Tetree and Prism: insertion, query, update, memory, collision and ray results, and use case notes.

### [SPATIAL_INDEX_PERFORMANCE_GUIDE.md](SPATIAL_INDEX_PERFORMANCE_GUIDE.md)

Tuning guide: configuration options, optimization strategies and practices.

### [DSOC_PERFORMANCE_TESTING_GUIDE.md](DSOC_PERFORMANCE_TESTING_GUIDE.md)

DSOC (dynamic spatial occlusion culling) performance testing: test categories and benchmark classes.

## Specialized Performance Records

Other specialized measurements are consolidated in [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md). Bulk operation notes are in [BULK_OPERATIONS_API.md](BULK_OPERATIONS_API.md).

## Choosing an Index by Workload

The mapping below gives the direction of each result. The magnitudes and their dates are in PERFORMANCE_METRICS_MASTER.md.

- Insertion-heavy: Tetree was faster than Octree in the master's insertion table.
- Range query-heavy: Octree was faster than Tetree in the master's range query table.
- k-NN search: the master shows Tetree ahead at small and medium sizes and Octree ahead at the largest size measured.
- Memory-constrained: the master shows the two trees within about 1 percent to 20 percent of each other in memory.
- Update-heavy: Tetree was faster than Octree in the master's update table.
- Anisotropic data: Prism is the lucien index for directional data.
- High occlusion scenes: DSOC can be enabled. See DSOC_PERFORMANCE_TESTING_GUIDE.md for the measurement setup.

## Running Benchmarks

The benchmark classes are in `lucien/src/test/java/com/hellblazer/luciferase/lucien/benchmark/`. The performance test classes are in the package directories under `lucien/src/test/java/com/hellblazer/luciferase/lucien/`.

```bash
# Three-way comparison (Octree vs Tetree vs Prism)
mvn test -pl lucien -Dtest=OctreeVsTetreeVsPrismBenchmark

# Two-way comparison (Octree vs Tetree)
mvn test -pl lucien -Dtest=OctreeVsTetreeBenchmark

# Single performance test class by name pattern
mvn test -pl lucien -Dtest=OctreeQueryPerformanceTest
```

Performance test classes match `*PerformanceTest` (23 classes under `lucien/src/test/java`, counted 2026-12-16). Two of them carry `@Disabled`: `DSOCPerformanceTest` in the `occlusion` package (both methods, with the message "run manually with -Dtest=DSOCPerformanceTest") and `TetreeKeyCachePerformanceTest`. The other 21 have no `@Disabled` annotation. No environment variable gates these tests in the tree.

No class in the tree matches `*PrismPerformanceTest`, `*AnisotropicTest` or `QuickPerformanceTest` (checked 2026-12-16), so none is listed.
