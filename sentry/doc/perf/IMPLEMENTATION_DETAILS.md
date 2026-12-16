# Sentry Implementation Details: Performance-Related Code

**Last Updated**: 2026-12-16
**Status**: Current

This describes the code paths in `sentry` that exist for performance, as they are at HEAD. It does not give timings, because the repository has no source for any timing figure. The code paths below are the ones present at HEAD.

## Rebuild

`MutableGrid.rebuild(Random)` snapshots the vertex list and calls `rebuildOptimized` (`MutableGrid.java`, around line 269).

- **Allocator choice**: `useDirectForRebuild` is true when the list has 256 vertices or fewer, or when the `sentry.rebuild.direct` system property is `true`. In that case a fresh `DirectAllocator` is used. Otherwise the grid's allocator is used.
- **Reset**: all tetrahedra are released, each vertex's adjacency is cleared, the four corners are reset, and the landmark index is cleared.
- **Reinsertion**: for each vertex, `locate` runs from the new `last`, and the vertex is inserted with `insertDirectly` (direct path) or `insertOptimized` (pooled path, inside one `TetrahedronPoolContext.withAllocator` block). A vertex that cannot be located raises `IllegalStateException`.
- **Warm-up**: the grid's allocator is warmed with 128 tetrahedra after the reset.

`insertDirectly` skips the context switch. It calls `insertCoreWithAllocator` with the allocator it is given.

## Insertion and the ear loop

`insertCoreWithAllocator` sets the thread's allocator with `TetrahedronPoolContext.setAllocator`, calls `Tetrahedron.flip1to4`, and then processes the ears. Each ear is passed to `FlipOptimizer.flipOptimized`. The allocator is cleared in a `finally` block.

`FlipOptimizer` keeps a `ThreadLocal` working set, reset for each call. It checks each ear once: a face is flipped only when its incident tetrahedron's circumsphere contains the adjacent vertex. It then chooses `flip2to3` when the face has no reflex edges, or `flip3to2` when it has one reflex edge and the two tetrahedra share the next neighbour. Otherwise it does nothing. The decision logic is in `FlipOptimizer.processValidFace`.

`FlipOptimizer.batchFlip(List<List<OrientedFace>>, List<Vertex>)` is public and applies the same decision to several ear lists. Nothing in the module calls it at HEAD.

## Pool

`TetrahedronPool` holds released tetrahedra up to `maxSize`. The default maximum is 1024 (`DEFAULT_MAX_SIZE`). Operations:

- `acquire(a, b, c, d)` or `acquire(fourCorners)` takes a pooled tetrahedron, or creates one, and calls `reset`.
- `release(t)` ignores `null`, tetrahedra that are not deleted, and releases when the pool is full. Otherwise it clears the tetrahedron with `clearForReuse` and adds it to the pool.
- `releaseBatch(batch, count)` does the same for several tetrahedra.
- `warmUp(n)` pre-creates tetrahedra.
- `getStatistics()` and `getReuseRate()` report usage counts.

`DeferredReleaseCollector` holds tetrahedra with `markForRelease` and gives them to the allocator in one `releaseBatch` call with `releaseAll`.

## Context

`TetrahedronPoolContext` holds the current allocator and release collector in `ThreadLocal`s. `withAllocator` and `withPool` run a task with a given allocator and restore the previous one afterwards. Flip code (`Tetrahedron.flip1to4`, `OrientedFace`) reads the allocator from this context, so the allocator does not have to be passed down the call chain.

## Point location

`MutableGrid.locate(Tuple3f, Random)` asks the `LandmarkIndex` for a start tetrahedron. If it gets one, it updates `last` and returns the result of the walk from there. If not, it walks from `last` (`Tetrahedron.locate`). `LandmarkIndex` keeps a list of landmark tetrahedra, adds a tetrahedron every 10 ears during cascades, and cleans up when the size is a multiple of 100 (`MutableGrid.insertCoreWithAllocator`). The default landmark random seed is in `MutableGrid.DEFAULT_LANDMARK_SEED`.

## Predicates

`Vertex.inSphere`, `Vertex.orientation` and `Tetrahedron.orientation` call `GeometryAdaptive` in the `common` module. That class filters with a floating-point error bound and falls back to a double-precision computation when the filter cannot decide. See `DELAUNAY_ALGORITHMS.md`.

## Memory layout

`Tetrahedron` holds four vertex references and four neighbour references as fields. `Vertex` extends `Vector3f`, so its coordinates are fields inherited from `Vector3f`.
