# Spatial Index Performance Guide

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Project Maintainers

This guide covers how to choose a spatial index in Lucien and which tuning options exist. It does not carry performance figures. For current numbers and their benchmark sources, see [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md). For why the indices differ, see [SPATIAL_INDEX_PERFORMANCE_COMPARISON.md](SPATIAL_INDEX_PERFORMANCE_COMPARISON.md). To measure your own workload, follow [PERFORMANCE_TESTING_PROCESS.md](PERFORMANCE_TESTING_PROCESS.md).

## The indices

- Octree (`octree/Octree.java`) subdivides cubes and keys entities with `MortonKey`.
- Tetree (`tetree/Tetree.java`) subdivides into tetrahedra and keys entities with `TetreeKey`, using the TM-index. See `S0_S5_TETRAHEDRAL_SUBDIVISION.md` for the cell types.
- SFCArrayIndex (`sfc/SFCArrayIndex.java`) keeps a flat array sorted by Morton code.
- Prism (`prism/Prism.java`) is an index for anisotropic data, where resolution needs differ by axis.

Octree, Tetree and SFCArrayIndex take `(EntityIDGenerator)` or `(EntityIDGenerator, int maxEntitiesPerNode, byte maxDepth)`. Octree and Tetree also take an `EntitySpanningPolicy` as a fourth argument. Prism takes `(EntityIDGenerator, float worldSize, int maxLevel)`, with an optional `PrismSubdivisionStrategy` as a fourth argument.

## Choosing an index

`SpatialIndexFactory.createForWorkload(WorkloadType)` picks the index for a workload type:

| WorkloadType | Index |
|--------------|-------|
| `HIGH_INSERTION_RATE`, `RANGE_QUERY_HEAVY`, `MEMORY_CONSTRAINED` | `SFCArrayIndex` |
| `KNN_HEAVY`, `TREE_TRAVERSAL`, `BALANCED`, `AUTO` | `Octree` |

`SpatialIndexFactory.recommend(...)` takes an expected entity count, insertion, range-query and k-NN rates, and a memory limit in MB.

The factory does not cover Tetree or Prism. Choose those directly when the domain calls for tetrahedral cells or anisotropic cells.

## Bulk operations

`BulkOperationConfig` controls bulk insertion. Install it with `configureBulkOperations(config)` on any `SpatialIndex`.

Defaults, from the fields in `BulkOperationConfig.java`:

| Setting | Default | Setter |
|---------|---------|--------|
| batch size | 1000 | `withBatchSize` |
| defer subdivision | false | `withDeferredSubdivision` |
| pre-sort by Morton code | false | `withPreSortByMorton` |
| parallel processing | false | `withParallelProcessing` |
| parallel threshold | 10000 | `withParallelThreshold` |
| stack-based builder | false | `withStackBasedBuilder` |
| stack builder threshold | 10000 | `withStackBuilderThreshold` |

`insertBatch` and `insertAll` build the index that inserting the same entities one by one builds, with the defaults, with deferred subdivision, with pre-sorting and with any of the three presets. Deferred subdivision splits the nodes after the load, each one until it is within capacity or a split would no longer separate its entities. Two settings build a different index and no preset turns either on: dynamic level selection stores a large batch at the level it selects, and the stack-based builder has its own rules for when a node splits. What the builder stores is a tree the index reads: lookups from the level asked for find every entity, and later inserts descend it.

Presets: `BulkOperationConfig.highPerformance()` turns on deferred subdivision, pre-sorting and parallel processing from 50,000 entities, with batch size 5000. `lowLatency()` turns deferral, pre-sorting and parallelism off, with batch size 100. `memoryEfficient()` keeps deferral and pre-sorting on, with parallelism off and batch size 500.

```java
index.configureBulkOperations(BulkOperationConfig.highPerformance());
```

## Node pre-allocation

`AbstractSpatialIndex.preAllocateNodes(int expectedEntityCount, NodeEstimator.SpatialDistribution distribution)` reserves nodes ahead of a bulk load. `NodeEstimator.estimateNodeCount(entityCount, maxEntitiesPerNode, maxDepth, distribution)` gives the count the estimator expects. The distributions are `SpatialDistribution.UNIFORM`, `CLUSTERED_MODERATE`, `CLUSTERED_HIGH` and `SURFACE_THIN`.

`SpatialNodePool` is a pool of `SpatialNodeImpl` objects. It is built from a supplier, optionally with a `PoolConfig`. Its `preAllocate()` and `preAllocate(int count)` fill the pool, and `getStats()` reports use. No index method installs a pool, so a pool is used only where code creates one.

## Parallel bulk loading

`ParallelBulkOperations` takes an index, a `BulkOperationProcessor` and a `ParallelBulkOperations.ParallelConfig`. The config has three presets, `defaultConfig()`, `highPerformanceConfig()` and `largeDatasetConfig()`, and fluent setters for thread count, batch size, task threshold, work stealing, lock timeout and NUMA placement.

Parallel loading suits large batches. Measure the crossover for your entity count, since the thread handoff has a fixed cost.

## Queries

- `entitiesInRegion(Spatial.Cube region)` returns the IDs of entities in a cube: an entity with bounds whose box meets
  it, one without whose position is in it.
- `kNearestNeighbors(Point3f, int k, float maxDistance)` returns the k nearest entities within a distance bound.
- `boundedBy(Spatial)` returns a stream of `SpatialNode` values for the nodes wholly inside a volume.
- `bounding(Spatial)` returns a stream of `SpatialNode` values for the nodes that meet a volume.

`TetreeRegionCache.precomputeRegion(VolumeBounds, byte level)` fills the Tetree region cache for one level. `Tetree` calls it internally. The method is not a public entry point on `Tetree`.

## Tetree notes

`Tet.tmIndex()` walks the type chain from the leaf to the root, so it costs more at deeper levels. `Tet.consecutiveIndex()` gives a value that is unique within one level. Where a key is needed only within a level, use the level-local form.

Containment and intersection use the 12-DOP ordering tests in `Tet.java`. See `AABT_12DOP_EXACT_CONTAINMENT.md`.

## Prism notes

Configure Prism through its constructor. The fourth argument is a `PrismSubdivisionStrategy`. The default is `PrismSubdivisionStrategy.balanced()`.

## Benchmarking

Benchmarks in this repository are JMH classes. The main ones are `OctreeVsTetreeVsPrismBenchmark`, `FourWaySpatialIndexBenchmark` and `PyramidKeyVsMortonKeyBenchmark`, all in `lucien/src/test/java/com/hellblazer/luciferase/lucien/benchmark/`. Record results in the master file with the benchmark class, the command, and the date.

Run benchmarks with assertions disabled (`-da`). Assertions add overhead that distorts timings.

## JVM options for large loads

```bash
java -Xms8g -Xmx8g -XX:+UseG1GC -XX:MaxGCPauseMillis=200 -da YourApplication
```

Size the heap for the entity count. The lucien surefire base argument line sets `-Xmx8g`.

## Troubleshooting

- High memory use: check how many nodes are nearly empty. Pre-allocate with `preAllocateNodes` for a bulk load, and use `SpatialNodePool` where the code creates nodes repeatedly.
- Slow bulk load: measure before turning an option on. The stack-based builder is meant for large batches.
- Slow queries: check whether the workload matches the index chosen in the table above.
- A node over its maximum: a split looks one level down. When every entity of a node falls into the same child, the
  node is not split, even if they would separate further down. Insert at a finer level to separate them.
