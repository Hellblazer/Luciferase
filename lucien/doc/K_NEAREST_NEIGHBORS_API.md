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
  entities are found. A negative `maxDistance` throws `IllegalArgumentException`.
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

## The answer

The entities no farther than `maxDistance` from the query point, nearest first, equal distances in ascending entity id
order (`EntityID.compareTo`), cut to `k`. Distances are between the query point and the entity's position. A
`maxDistance` of 0 asks for the entities at the query point.

## Search strategy

`KnnSearcher` finds candidate nodes in one of two ways and measures every entity they hold. Candidates are kept in a
bounded max-heap of size `k`, taken from `ObjectPools`.

1. SFC ranges (`MortonKey`, `TetreeKey`): the index's first key supplies, through `SpatialKey.sfcRangesForKNN`, ranges
   that hold every node whose cell comes within `maxDistance`. The radius is not widened and there is no second pass.
2. Nearest cells first (`PrismKey`, `PyramidKey`, and every key type when `maxDistance >= Constants.MAX_COORD`): the
   cells are visited in order of the distance from the query point to their boxes, until a box is farther than
   `maxDistance` or than the k-th candidate.

An entity whose position is in none of the cells that hold it is recorded by `EntityManager` and measured in every
search: a spanning entity stored by its bounds, or one whose position was written through `getEntityManager()`, which
does not move it between nodes. The entity range, ray, frustum, plane and collision queries test such an entity on its
own too. Queries that answer from node membership do not see the new position until `updateEntity` files the entity
again.

## Cache

Results are cached in `cache.KNNCache`, keyed by `KNNQueryKey`: the exact query point (the bits of its three `float`
values), `k` and `maxDistance`. A hit therefore needs the same query repeated with no write in between.

- Each cached entry carries the version it was computed at, `EntityManager.modificationCount()`. Every change to an
  entity, its position, bounds or locations advances it, whether it came through the index or through
  `getEntityManager()`, and empties the cache.
- The cache holds at most 10,000 results with at most 100,000 entity ids between them, and evicts the least recently
  used. A result of more than 1,000 ids is not cached.
- A query made by a thread that holds the index's write lock is neither answered from the cache nor stored in it.
- `invalidate(KNNQueryKey)`, `invalidatePosition(Key)` and `invalidateAll()` remove entries explicitly.

The searcher counts cache hits and misses, and SFC-pruning use, in counters exposed through
`getKNNPerformanceMetrics()`. This document does not quote values for them.

## Not implemented: a cache that tolerates a moved query point

Fetching k+m candidates at q would let a query at q', a distance δ away, re-measure them and accept the answer when
d_k(q') < d_{k+m}(q) - δ (with a radius R and fewer than k results: fetch to R+s and accept only for δ ≤ s). It would
need a version per region to be of use under writes every tick.

## Forest

```java
List<ID> ids = forest.findKNearestNeighbors(point, k);
```

`Forest.findKNearestNeighbors(Point3f, int)` searches across the trees.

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
