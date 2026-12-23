# Bulk operations API

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

Bulk operations insert many entities in one call. They are available on every `AbstractSpatialIndex` subclass (`Octree`,
`Tetree`, `SFCArrayIndex`, `Prism`, `PyramidIndex`). This document lists the methods, the configuration object, and the
presets as they are in the code at HEAD. It does not give timings. Measured numbers are in
[PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md).

## Methods

All methods are declared on `AbstractSpatialIndex` in `lucien/src/main/java/com/hellblazer/luciferase/lucien/`.

| Method | Returns | Notes |
| ------ | ------- | ----- |
| `insertBatch(List<Point3f> positions, List<Content> contents, byte level)` | `List<ID>` | Same order as the inputs |
| `insertBatchWithSpanning(List<EntityBounds> bounds, List<Content> contents, byte level)` | `List<ID>` | Entities may span several nodes |
| `insertBatchParallel(List<Point3f> positions, List<Content> contents, byte level)` | `ParallelBulkOperations.ParallelOperationResult<ID>` | Declares `throws InterruptedException` |

`ParallelOperationResult` has `getInsertedIds()`, `getFailedInputs()`, `getErrors()`, `hasErrors()`,
`getStatistics()`, `getTimings()`, `getTotalTime()` and `getThroughput()`.

```java
List<Point3f> positions = new ArrayList<>();
List<String> contents = new ArrayList<>();
for (int i = 0; i < 100_000; i++) {
    positions.add(new Point3f(random.nextFloat() * 1000, random.nextFloat() * 1000, random.nextFloat() * 1000));
    contents.add("Entity " + i);
}
List<LongEntityID> ids = index.insertBatch(positions, contents, (byte) 10);
```

For parallel insertion, check `hasErrors()` on the result rather than assuming every entity was inserted:

```java
ParallelBulkOperations.ParallelOperationResult<LongEntityID> result =
    index.insertBatchParallel(positions, contents, (byte) 10);
if (result.hasErrors()) {
    log.warn("{} errors during parallel insert", result.getErrors().size());
}
```

An `insertBatch` that throws stores nothing: it takes out what it had stored, and so does each region of a parallel
insert. `insertBatchWithSpanning` and `insertAll` do not. `getFailedInputs()` lists the positions in the input of the entities that were not inserted, whether or not the
index tracks ids. None of them is in the index, so they can be inserted again.

A parallel insert of fewer than `threadCount * taskThreshold` inputs is one `insertBatch` call on the calling thread,
which waits for the index's lock however long it takes. The lock timeout (`ParallelConfig.withLockTimeout`) does not
apply to it. A larger batch is split into regions. A region that has not begun to store is given up, and stores nothing,
when the call has made no progress for the lock timeout, that is, none of its regions stored or finished. A region that
has begun is waited for without a timeout.

An interrupt of the caller gives up the regions that have not begun, waits for those that have, and leaves the thread's
interrupt status set. `insertBatchParallel` declares `InterruptedException` but does not throw it.

For a batch split into regions, change listeners run on the pool's threads, so a caller that holds a monitor which a
change listener also takes will hang.

## Configuration

`BulkOperationConfig` (package `lucien`) holds the settings. It is passed to `configureBulkOperations`.

```java
index.configureBulkOperations(
    BulkOperationConfig.highPerformance()
        .withBatchSize(10_000)
        .withDeferredSubdivision(true)
        .withPreSortByMorton(true)
        .withParallelProcessing(true)
        .withParallelThreshold(100_000)
        .withStackBasedBuilder(true)
        .withDynamicLevelSelection(true)
        .withAdaptiveSubdivision(true));
```

The `with*` methods return the config for chaining. The setters that exist are: `withBatchSize`,
`withDeferredSubdivision`, `withPreSortByMorton`, `withParallelProcessing`, `withMaxThreads`, `withParallelThreshold`,
`withStackBasedBuilder`, `withStackBuilderThreshold`, `withStackBuilderConfig`, `withDynamicLevelSelection`,
`withAdaptiveSubdivision`.

### Presets

| Preset | Deferred subdivision | Morton pre-sort | Parallel | Batch size | Other |
| ------ | -------------------- | --------------- | -------- | ---------- | ----- |
| `highPerformance()` | yes | yes | yes | 5000 | stack-based builder above a threshold of 10000, dynamic level selection, adaptive subdivision |
| `memoryEfficient()` | yes | yes | no | 500 | |
| `lowLatency()` | no | no | no | 100 | |

The code has no `balanced()` preset.

A new `BulkOperationConfig` defers nothing and sorts nothing, so `insertBatch` and `insertAll` build the index that
inserting the same entities one by one in the same order builds. A preset that defers subdivision or pre-sorts builds a
different tree: a deferred node is split once, by one level, after the load, and the order of insertion decides which
nodes split.

### Bulk loading mode

```java
index.enableBulkLoading();
for (DataChunk chunk : dataChunks) {
    index.insertBatch(chunk.positions, chunk.contents, level);
}
index.finalizeBulkLoading();
```

`finalizeBulkLoading()` runs any subdivision that was deferred.

## Level and node pre-allocation

`LevelSelector.selectOptimalLevel(List<Point3f> positions, int maxEntitiesPerNode)` returns a starting level for the data.

`preAllocateNodes(int expectedEntityCount, NodeEstimator.SpatialDistribution distribution)` reserves node storage.
`NodeEstimator.SpatialDistribution` has the constants `UNIFORM`, `CLUSTERED_MODERATE` and others. `preAllocateAdaptive`
and `preAllocateUniformGrid` are the other two pre-allocation methods.

```java
index.preAllocateNodes(expectedCount, NodeEstimator.SpatialDistribution.UNIFORM);
```

## Use cases

### Point cloud load

```java
BulkOperationConfig config = BulkOperationConfig.highPerformance()
    .withBatchSize(50_000)
    .withStackBasedBuilder(true)
    .withDynamicLevelSelection(true);
index.configureBulkOperations(config);
index.enableBulkLoading();
while (file.hasMorePoints()) {
    PointBatch batch = file.readBatch(50_000);
    index.insertBatch(batch.positions, batch.colors, batch.suggestedLevel);
}
index.finalizeBulkLoading();
```

### Bounded entities

Use `insertBatchWithSpanning` for entities with extents. The example below turns deferred subdivision off for this
load. This document does not verify whether that setting is required for spanning.

```java
index.configureBulkOperations(BulkOperationConfig.highPerformance().withDeferredSubdivision(false));
List<LongEntityID> ids = index.insertBatchWithSpanning(boundsList, contents, (byte) 8);
```

## Batch size

`BulkOperationConfig.highPerformance()` uses 5000. Choose the batch size from the data and memory limits. This
document does not give a recommended size, because no measurement backs one.

## Related

- [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md): single-entity insert, update and remove
- [ENTITY_MANAGEMENT_API.md](ENTITY_MANAGEMENT_API.md): entity lifecycle
- [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md): measured performance
