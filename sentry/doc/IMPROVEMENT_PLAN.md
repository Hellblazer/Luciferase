# Sentry Improvement Plan: Status

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This is the status of the improvement items for `sentry`, checked against the code at HEAD on 2026-12-16. Each item is marked done, not done, or abandoned, with the evidence. Test pass status was not run for this revision.

## Status summary

| Item | Status | Evidence |
|------|--------|----------|
| Adaptive predicates | Done | `GeometryAdaptive` calls in `Vertex.java` (inSphere, orientation) and `Tetrahedron.java` (orientation) |
| Rebuild | Done | `MutableGrid.rebuild`, `rebuildOptimized`; `RebuildTest` |
| Memory management | Done | `TetrahedronPool`, `PooledAllocator`, `DirectAllocator`, `TetrahedronPoolContext` |
| Validation | Done | `GridValidator.validateAndRepairVertexReferences` |
| Single-threaded contract | Done (documentation only) | `MutableGrid` class Javadoc. No synchronization is in the code. |
| Spatial indexing for point location | Done | `LandmarkIndex`, used by `MutableGrid.locate` |
| Voronoi region computation | Done | `Vertex.getVoronoiRegion`, `Tetrahedron.traverseVoronoiFace`; `MutableGridTest.testVoronoiRegions` |
| Degenerate configuration handling | Not done | No perturbation code. `isDegenerate` and `isNearDegenerate` only detect. |
| Performance optimizations | Partly done | See `doc/perf/PERFORMANCE_GUIDE.md`. No current measurements are kept in the repository. |
| Parallel insertion | Not done | No code and no plan at HEAD |
| Cache-friendly data structures | Not done | No code and no measurement at HEAD |
| `untrack` or vertex removal | Abandoned | No public method. Not on the roadmap. |

## Completed items

### Adaptive predicates

`Vertex.inSphere` and `Vertex.orientation` call `GeometryAdaptive.inSphereAdaptive` and `leftOfPlaneAdaptive`. `Tetrahedron.orientation` calls `leftOfPlaneAdaptive`. The fallback is double-precision arithmetic, not exact arithmetic (see `DELAUNAY_ALGORITHMS.md`).

### Rebuild

`MutableGrid.rebuild(Random)` reinserts all tracked vertices from their current coordinates. If `locate` fails for any vertex, `rebuildOptimized` throws `IllegalStateException` rather than dropping it.

### Memory management

Tetrahedra are acquired from and released to a `TetrahedronAllocator`. `MutableGrid.clear` and `rebuild` release all tetrahedra. The allocator and pool statistics are available through `getStatistics`.

### Validation

`GridValidator.validateAndRepairVertexReferences` checks vertex-to-tetrahedron references and repairs them.

### Voronoi regions

`Vertex.getVoronoiRegion()` returns the faces of the Voronoi cell around a vertex. It builds them from the vertex star. The shapes it returns are not checked against an independent Voronoi computation in this revision.

## Items not done

### Degenerate configuration handling

Symbolic perturbation is not implemented. No `DegeneracyHandler` class exists. `OrientedFace.flip2to3` returns fewer than three tetrahedra for one degenerate pair, and that is the only special case. Otherwise the support is the detection flags on `Tetrahedron`.

### Performance

The plan has three areas: spatial indexing, parallel insertion, and cache-friendly structures. Spatial indexing is covered by `LandmarkIndex`. The other two are not started. The repository has no performance figures for this plan. See `doc/perf/PERFORMANCE_GUIDE.md`.

## Abandoned items

- **`untrack`**: No such method exists. Vertex removal is not supported.

## Test coverage

Counted 2026-12-16: 83 `@Test` annotations in 17 test files under `sentry/src/test` (that tree holds 32 Java files in total).
