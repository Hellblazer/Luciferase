# K-nearest neighbors API

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

k-nearest-neighbor (k-NN) search returns the k entities closest to a query point. It is available on every spatial index
through `SpatialIndex`, and on a `Forest` through `findKNearestNeighbors`.

## Signature

```java
List<ID> kNearestNeighbors(Point3f queryPoint, int k, float maxDistance);
```

Declared in `SpatialIndex` and implemented in `AbstractSpatialIndex`, which takes a read lock and delegates to
`cache.KnnSearcher`.

- The result is sorted by distance, closest first.
- If `k <= 0`, the result is an empty list.
- `maxDistance` limits the search radius. Entities farther than `maxDistance` are not returned, even when fewer than `k`
  entities are found.
- The query point is checked by `geometry.validateSpatialConstraints` before the search runs.

```java
Octree<LongEntityID, String> index = new Octree<>(idGenerator, 10, (byte) 20);
index.insert(new Point3f(10, 20, 30), (byte) 5, "tree");

List<LongEntityID> nearest = index.kNearestNeighbors(new Point3f(12, 20, 30), 8, 100.0f);
```

The constructor is `Octree(EntityIDGenerator, int maxEntitiesPerNode, byte maxDepth)`.

## Distances

`kNearestNeighbors` returns IDs only. The distances are not returned by this method.

`EntityDistance<ID>` is a record with `entityId()` and `distance()`. It is `Comparable`. `EntityDistance.minHeapComparator()`
and `maxHeapComparator()` are used internally by `KnnSearcher`. Use `EntityDistance` when you need distances from your own
code. The k-NN method in `SpatialIndex` does not return them.

## Search strategy

`KnnSearcher` runs the search in one of three ways:

1. SFC range pruning. The index's first key supplies the SFC ranges to scan through `SpatialKey.sfcRangesForKNN`. Candidates
   are kept in a bounded max-heap of size `k`.
2. Expanding radius. If pruning finds fewer than `k` entities, the search widens the radius and tries again.
3. Full scan, when `maxDistance` is large enough that pruning does not help.

Candidates are kept in a priority queue from `ObjectPools`, and the queue is returned to the pool after the search.

## Cache

Results are cached in `cache.KNNCache`, keyed by `KNNQueryKey`. The key holds the query position rounded to a level-15
cell, `k` and `maxDistance`.

- Each cached entry carries the spatial version it was computed at. A lookup with a different current version is a miss.
  `EntityLifecycleManager` increments the spatial version on entity changes, so those changes invalidate earlier results.
- The default capacity is 10,000 entries (`KNNCache.DEFAULT_MAX_ENTRIES`). The cache evicts the oldest entries when full.
- `invalidate(KNNQueryKey)`, `invalidatePosition(Key)` and `invalidateAll()` remove entries explicitly.

The searcher counts cache hits and misses, and SFC-pruning use, in counters exposed through its statistics method. Read
those counters from the searcher; this document does not quote values for them.

## Forest

```java
List<ID> ids = forest.findKNearestNeighbors(point, k);
```

`Forest.findKNearestNeighbors(Point3f, int)` searches across the trees. `ForestQuery` also declares
`kNearestNeighbors(Point3f, int)`, `kNearestNeighbors(Point3f, int, float)` and
`kNearestNeighborsMatching(Point3f, int, Predicate<Content>)`. The third form filters by content. Check the implementation
class before relying on a given overload.

## Tetree

`TetrahedralSearchBase` declares `kNearestNeighborsTetrahedral(Point3f, int, TetrahedralSearchConfig)` as an abstract
method for the tetrahedral indexes. It is internal to the tetree search code. Call the public `kNearestNeighbors` on the
index.

## Errors and edge cases

- `k <= 0` returns an empty list.
- The query point is passed to `validateSpatialConstraints` first. Check that method for the cases it rejects.

## Tests

k-NN is exercised by about 40 test files under `lucien/src/test/java` that reference `kNearestNeighbors`. Find them with
`rg -l kNearestNeighbors lucien/src/test`. The list changes with the tree, so it is not kept here.

## See also

- [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md)
- [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md)
- [RAY_INTERSECTION_API.md](RAY_INTERSECTION_API.md)
