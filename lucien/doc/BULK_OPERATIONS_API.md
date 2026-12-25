# Bulk operations API

**Last Updated**: 2026-12-25
**Status**: Current
**Owner**: Project Maintainers

Bulk operations insert many entities in one call. They are available on every `AbstractSpatialIndex` subclass (`Octree`,
`Tetree`, `SFCArrayIndex`, `Prism`, `PyramidIndex`). This document lists the methods, the configuration object, and the
presets as they are in the code at HEAD. It does not give timings: the performance tests that print them are
`SpatialIndexCreationPerformanceTest` (bulk against incremental insertion) and `SplitNodeQueryCostBenchmark` (insert and
query times on one index), under `mvn test -pl lucien -Pperformance`.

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

An `insertBatch` or `insertBatchWithSpanning` that throws stores nothing: it takes out what it had stored, and so does
each region of a parallel insert. `Tetree`'s loaders (`insertBatchParallel(List<EntityData>)`,
`insertBatchWithPrecomputation`, `insertBatchParallelThreshold` and `insertLocalityAware`) store nothing either, and an
id the index held before the call is restored to what it was, with its velocity history and any deferred DSOC move.
A single insert that the index rejects, for its box for example, restores a held id the
same way. The rollback is visible to change listeners, which are
told of the entities as they are added and again as they are removed; a listener that throws again does not stop it.

These batches and loaders update the ghost layer after they have stored, and an update that fails takes the batch out.
The update runs once the batch has let the write lock go, with two exceptions. A batch that defers subdivision
synchronizes under the lock, as `finalizeBulkLoading` does. `insertBatch` then also rebuilds the local boundary set after
letting the lock go; `insertBatchWithSpanning` has no step outside it. A region of a parallel insert runs all of it under
the lock.
One case differs. While any part of the update runs without the lock, the tree of the index can leave its forest, or be
split.
The index then takes no write to remove the batch with, and **the batch stands**: if the update
failed only because the index refused it, the failure is logged and the call returns as for a success; any other
failure is thrown, with the batch still stored. A caller has no public way to detect a standing batch. This happens to a
call made directly, or to a parallel insert small enough to be one batch; a region of a larger one holds the gate until
it is done.

`insertAll` takes the caller's ids and does not roll back the list: the entries before the failing one stay stored and
those after it are not tried. An entry the index refuses is not stored, or keeps what it was before; one at which a
change listener throws is stored, since a listener does not stop a write. Inserting the same list again files the stored
entries again, where they are, which holds none of them twice, and then fails at the same entry unless what refused it
has changed. An entry that has moved since the first call would then be held at its old and its new position; use
`updateEntity` to move one.

The ghost update of a large list, outside a bulk load, follows the inserts, also those before a failing entry. When it
fails and no entry had, `insertAll` throws with every entry stored. Inserting the same list again then adds nothing: it
runs the update again, which fails while a rank does not answer. When an entry had failed, `insertAll` throws the
entry's failure, with the update's suppressed in it.

What a change listener throws during a single insert, an update, a removal, a node split or a rebalance is thrown once
that change is made, so it does not leave a node half split. The listener is still called as each record changes.

For a parallel insert, `getFailedInputs()` lists the positions in the input of the entities that were not inserted,
whether or not the index tracks ids. None of them is in the index, or will be, so they can be inserted again.

A parallel insert of fewer than `threadCount * taskThreshold` inputs is one `insertBatch` call on the calling thread,
which waits for the index's lock however long it takes. The lock timeout (`ParallelConfig.withLockTimeout`) does not
apply to it. A larger batch is split into regions. A region that has not begun to store is given up, and stores nothing,
when the call has made no progress for the lock timeout, that is, none of its regions stored or finished. A region that
has begun is waited for however long it takes, unless it is waiting for the caller (below).

An interrupt of the caller gives up the regions that have not begun, waits for those that have, and leaves the thread's
interrupt status set. `insertBatchParallel` declares `InterruptedException` but does not throw it.

For a batch split into regions, change listeners and the ghost update (`triggerGhostUpdateAfterBulkInsert`) run on the
pool's threads. One that takes a monitor, or an exclusive `java.util.concurrent` lock, that the calling thread holds
cannot go on while the call waits for it. The call finds this within the lock timeout, gives up that region and the ones
not begun, and returns with their inputs failed and an error saying why; regions already stored stay. The stuck region
removes what it stored once the caller releases the lock, before it releases the index's lock, so until then the caller
must not read or write the index. It is not found, and the call hangs, when the lock has no single owner (a read lock, a
semaphore, a latch), when a virtual thread is involved, which the JVM's thread management does not report, or when the
listener or the ghost update waits for the caller by other means.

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
| `highPerformance()` | yes | yes | from 50,000 entities | 5000 | stack builder settings filled in, the builder itself off |
| `memoryEfficient()` | yes | yes | no | 500 | |
| `lowLatency()` | no | no | no | 100 | |

The code has no `balanced()` preset.

`insertBatch` and `insertAll` build the index that inserting the same entities one by one builds, with a new
`BulkOperationConfig` and with each preset. A deferred node is split after the load, as far as a split separates its
entities. Dynamic level selection and the stack-based builder build a different index; no preset turns either on.

`withAdaptiveSubdivision` makes the split threshold grow with depth: down to level 10 it is the index's maximum of
entities per node, and each level deeper than 10 doubles it, up to 1000 (an index whose maximum is higher keeps its
own).
It holds for every split the index decides while the configuration is set, in ordinary and bulk inserts alike, and it
turns on the stack builder's setting of the same name. A balancer splits by its own strategy.

### Bulk loading mode

```java
index.enableBulkLoading();
for (DataChunk chunk : dataChunks) {
    index.insertBatch(chunk.positions, chunk.contents, level);
}
index.finalizeBulkLoading();
```

`finalizeBulkLoading()` runs any subdivision that was deferred. When the set of deferred nodes reaches its limit during
a load, it is processed then; no node is dropped from it.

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

This example turns on the stack-based builder and dynamic level selection, so the index differs from the one that
inserting one by one builds. With the stack builder's `trackInsertedIds` off, `insertBatch` returns an empty list.

### Bounded entities

Use `insertBatchWithSpanning` for entities with extents. Deferred subdivision does not change the index such a load
builds (`BulkIncrementalEquivalenceTest`).

```java
index.configureBulkOperations(BulkOperationConfig.highPerformance());
List<LongEntityID> ids = index.insertBatchWithSpanning(boundsList, contents, (byte) 8);
```

## Batch size

`BulkOperationConfig.highPerformance()` uses 5000. Choose the batch size from the data and memory limits. This
document does not give a recommended size, because no measurement backs one.

## Related

- [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md): single-entity insert, update and remove
- [ENTITY_MANAGEMENT_API.md](ENTITY_MANAGEMENT_API.md): entity lifecycle
- [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md): measured performance of the indexes (it has no bulk
  loading figures)
