# Spatial index performance tests

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This package holds the shared performance harness for the Octree and Tetree spatial indexes, plus the abstract test classes that the concrete Octree and Tetree tests extend. Test and class counts below were taken on 2026-12-16.

## Classes

- `AbstractSpatialIndexPerformanceTest<Key, ID, Content>`: base class. Provides `measure()` and `measureAverage()`, the `performanceResults` list, the CSV export and the environment gate.
- `PerformanceMetrics`: one timing result (operation, entity count, elapsed time, memory delta). Writes the CSV.
- `SpatialDistribution`: entity layouts: `UNIFORM_RANDOM`, `CLUSTERED`, `DIAGONAL`, `SURFACE_ALIGNED`, `WORST_CASE`.
- `SpatialIndexCreationPerformanceTest`, `SpatialIndexQueryPerformanceTest`, `SpatialIndexMemoryPerformanceTest`: abstract test classes for creation, queries and memory.
- `PerformanceReportGenerator`, `PerformanceMetricsTest`, `RobustPerformanceUpdater`, `TestResultExtractor`: report and extraction helpers.

The concrete classes that extend the abstract tests are in `octree/` and `tetree/`:

- `octree/OctreeCreationPerformanceTest`, `octree/OctreeQueryPerformanceTest`, `octree/OctreeMemoryPerformanceTest`
- `tetree/TetreeCreationPerformanceTest`, `tetree/TetreeQueryPerformanceTest`, `tetree/TetreeMemoryPerformanceTest`

## Test methods

Each abstract class defines its test methods, and every concrete subclass inherits them:

- Creation (`SpatialIndexCreationPerformanceTest`): `testCreationPerformance`, `testCreationScalability`, `testCreationMemoryUsage`, `testOptimizationEffectiveness`, `testSortedVsRandomInsertion`, `testWorstCaseCreation`.
- Queries (`SpatialIndexQueryPerformanceTest`): `testRangeSearchPerformance`, `testKNNSearchPerformance`, `testRayIntersectionPerformance`, `testFrustumCullingPerformance`, `testEmptyResultQueries`, `testQueryScaling`.
- Memory (`SpatialIndexMemoryPerformanceTest`): `testMemoryUsageScaling`, `testEmptyNodeOverhead`, `testMemoryFragmentation`, `testDenseVsSparseMemoryEfficiency`, `testMemoryWithDifferentDistributions`.

This package has no update-operation tests and no collision tests. Collision timing lives in `octree/OctreeCollisionPerformanceTest` and `tetree/TetreeCollisionPerformanceTest`.

## Running the tests

The default test cycle excludes the classes tagged `performance`. No environment variable enables them; `RUN_SPATIAL_INDEX_PERF_TESTS` no longer exists.

```bash
mvn test -pl lucien -Dtest=OctreeCreationPerformanceTest
```

Run all query classes:

```bash
mvn test -pl lucien -Dtest='*QueryPerformanceTest'
```

`mvn test -pl lucien -Pperformance` runs the classes tagged `performance`, except `performance-long`. Use `-Pperformance-long` for the long ones.

## Configuration

Set in `AbstractSpatialIndexPerformanceTest`:

- `WARMUP_ITERATIONS`: 3 untimed runs before measurement.
- `TEST_ITERATIONS`: 10 timed runs, averaged by `measureAverage()`.
- `TEST_SIZES`: entity counts for scalability tests, from 50 to 50000 (17 values). `getFilteredTestSizes()` trims the array to `MAX_ENTITY_COUNT`.
- `SMOKE_TEST_SIZES`: `{ 50, 100, 500, 1000, 5000 }`.
- `DEFAULT_BOUNDS`: a 1000 x 1000 x 1000 volume.
- `DEFAULT_MAX_DEPTH`: 10.
- `MAX_ENTITY_COUNT`: read from the system property `performance.max.entities` (default 10000).

## Results and output

`measure()` records the elapsed time with `System.nanoTime()` and the change in used heap around the task. `measureAverage()` runs the setup and the task `WARMUP_ITERATIONS` times untimed, then `TEST_ITERATIONS` times timed, and averages the timed runs.

When the class finishes, `saveResults()` writes one CSV per test class to the directory named by the system property `performance.output.dir`. That property defaults to `target/performance-output` and is set to `${project.build.directory}/performance-output` by the profiles in `lucien/pom.xml`. The file name is `<implementation>_<ClassName>_<runId>.csv`.

Columns in each CSV: `Operation`, `EntityCount`, `ElapsedMs`, `OpsPerSec`, `NanosPerOp`, `MemoryUsedMB`, `MemoryPerEntity`, `Implementation`.

The `performance-archive` profile in `lucien/pom.xml` copies `performance-data.csv` into `lucien/performance-results/`. That directory is not in the tree at 2026-12-16, and the profile creates it when it runs.

## Adding a test

1. Extend one of the abstract test classes, or extend `AbstractSpatialIndexPerformanceTest` for a new group.
2. Use `measure()` for a single timed run or `measureAverage()` for a warmed, averaged run. Both return a `PerformanceMetrics`.
3. Add the result to `performanceResults` so that it is exported.

```java
public abstract class MyNewPerformanceTest<Key extends SpatialKey<Key>, ID extends EntityID, Content>
extends AbstractSpatialIndexPerformanceTest<Key, ID, Content> {

    @Test
    void testMyOperation() {
        PerformanceMetrics metrics = measure("my_operation", entityCount, () -> {
            // operation under test
        });
        performanceResults.add(metrics);
    }
}
```

## Interpreting results

Use the CSV files to compare Octree and Tetree on the same operation, to track changes between runs, and to find the operations that cost the most memory per entity. The numbers depend on the machine and on heap size, so compare runs from the same host.
