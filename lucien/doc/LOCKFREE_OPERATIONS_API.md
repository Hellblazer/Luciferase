# Concurrency Primitives in Lucien

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Lucien Module Team

## Scope

This file describes the concurrency mechanisms the `lucien` module uses. A lock-free movement API (`LockFreeEntityMover`, `AtomicSpatialNode`, `VersionedEntityState`, `EntityMovement`, `BatchUpdateResult`, `MovementContext`) is not in the tree, so it is not documented here. For the public index operations, see [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md).

## Mechanisms in use

### Spatial index storage

`AbstractSpatialIndex` stores its nodes in a `ConcurrentSkipListMap`, a sorted concurrent map. Single-key node operations go to that map directly, per the class javadoc. The index also holds one `ReentrantReadWriteLock`. Its methods take the read or write lock; 75 lines of `AbstractSpatialIndex.java` call `readLock()` or `writeLock()` (counted 2026-12-16). Read the method to see which lock it takes.

Entity-level calls take the lock. For example, `getEntity` takes the read lock, so a single-key entity read can wait for a writer.

`AbstractSpatialIndex` holds a version counter, `spatialVersion` (an `AtomicLong`). `EntityLifecycleManager` increments it on spatial modifications (three call sites, counted 2026-12-16). The k-NN cache does not use it: it compares `EntityManager.modificationCount()`, which every change to an entity advances, with the count stored in each cached result.

### k-NN cache

`cache/KNNCache` stores results keyed by `KNNQueryKey`. The map is a `LinkedHashMap` in access order, so eviction is LRU. A `ReentrantLock` serializes access, including reads, because a read changes the access order. Hits, misses and invalidations are counted in `AtomicLong` fields.

- `get(queryKey, currentVersion)` returns a cached result only when its version matches `currentVersion`.
- `put(queryKey, entityIds, version)` stores a result under a version (the four-argument form also stores distances). The cache holds at most 100,000 ids, and no result of more than 1,000.
- `invalidate(queryKey)`, `invalidatePosition(spatialKey)` and `invalidateAll()` remove entries.

`getHitRate()` calls `getStats()`, which takes the lock.

### Node-level locking

`FineGrainedLockingStrategy<ID, Content>` provides per-node locks. Each internal `NodeLock` holds a `StampedLock` and a `ReentrantReadWriteLock`. The nested `LockingConfig` class configures it. `AbstractSpatialIndex` creates an instance in its constructor. `cache/KnnSearcher` and `collision/CollisionEngine` refer to the strategy in their javadoc and code paths. Check the lock path in each caller before you assume which lock a call takes.

### Object pools

`internal/ObjectPools` holds thread-local pools of scratch collections (`ArrayList`, `HashSet`, `PriorityQueue`). The static methods borrow and return objects, for example `borrowArrayList()` and `returnArrayList(list)`. `withArrayList(fn)` borrows, runs the function and returns the list. Each `return*` method clears the collection before it goes back to the pool. A borrowed object must be returned on the thread that borrowed it. With assertions enabled (`-ea`), `returnArrayList` checks this and throws `AssertionError` on a mismatch.

### Entity cache

`internal/EntityCache<ID>` is a bounded cache of entity bounds and positions. It has `put`, `remove`, `clear` and `getStats()`, which returns a `CacheStats` record with `hits`, `misses` and `size`.

## Thread-safety contract

- Node-map operations on `ConcurrentSkipListMap` do not need the index lock. Entity-level calls such as `getEntity` take the index's read lock.
- Operations that span several nodes take the index's `ReentrantReadWriteLock`. The lock mode for each method is in `AbstractSpatialIndex.java`.
- The k-NN cache is not lock-free. Its public methods take its `ReentrantLock`.
- A cached k-NN result is valid only while its version equals the entity manager's current `modificationCount()`. A result from an older version is not returned as current.

This document makes no claim about linearizability, ABA handling or memory ordering beyond what the mechanisms above provide.

## Usage notes

- Do not hold a read lock while calling a method that takes the write lock. `ReentrantReadWriteLock` does not upgrade a read lock to a write lock, so the thread deadlocks.
- If you cache a k-NN result yourself, store the version it was computed at and compare it on each use.
- Object pools are for scratch space inside a single operation. Do not keep a borrowed object after its return call.

## Performance

No benchmark in the tree measures these primitives directly. The current measured figures, including the k-NN concurrent results (dated December 6, 2025), are in [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md).

## See Also

- [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md): index operations
- [K_NEAREST_NEIGHBORS_API.md](K_NEAREST_NEIGHBORS_API.md): k-NN queries that use the cache
- [ENTITY_MANAGEMENT_API.md](ENTITY_MANAGEMENT_API.md): entity lifecycle
