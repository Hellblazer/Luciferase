# Sentry Implementation Limitations

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This lists the limitations of `MutableGrid` and `Grid` at HEAD (2026-12-16), with the status of each item. The analysis and alternatives are in `LIMITATION_ANALYSIS.md`. Test pass status was not run for this revision.

## Status

| Area | Status | Current behaviour |
|------|--------|-------------------|
| Predicate precision | Partly addressed | `GeometryAdaptive` filters with an error bound and recomputes in double precision. The fallback is not exact arithmetic. |
| Rebuild | Implemented | `MutableGrid.rebuild` reinserts every vertex from its current coordinates. It throws `IllegalStateException` if a vertex cannot be located. |
| Memory | Implemented | Tetrahedra are pooled by default (`TetrahedronPool`). `DIRECT` allocation is available. |
| Vertex-tetrahedron references | Maintained, with a repair tool | `GridValidator.validateAndRepairVertexReferences` checks and repairs them. |
| Degenerate tetrahedra | Detection only | `isDegenerate` and `isNearDegenerate` flag them. Nothing prevents them. |
| Thread safety | Not supported | `MutableGrid` is single-threaded by contract (class Javadoc). |
| Vertex removal | Not supported | No public method. |
| Voronoi regions | Implemented | `Vertex.getVoronoiRegion()`. |

## Details

### Predicate precision

Vertex and tetrahedron predicates call `GeometryAdaptive` in the `common` module. The filter decides most calls. The fallback computes in double precision. The result can have the wrong sign for near-degenerate input. See `DELAUNAY_ALGORITHMS.md`.

### Rebuild

`MutableGrid.rebuild(Random)` releases all tetrahedra and inserts the vertices again. `RebuildTest` checks vertex-to-tetrahedron consistency after rebuilds.

### Memory

`TetrahedronPool` reuses released tetrahedra. `clear` and `rebuild` release all tetrahedra through the allocator. The pool reuse rate depends on the workload. No reuse rate is kept in the repository for this revision.

### Degenerate configurations

Degenerate tetrahedra can be created. Symbolic perturbation is not implemented. `OrientedFace.flip2to3` handles one degenerate-pair case by returning fewer than three tetrahedra.

### Thread safety

`MutableGrid` requires one thread or external synchronization. `FlipOptimizer` and `TetrahedronPoolContext` keep per-thread state.

### Vertex removal

No public method removes a tracked vertex. `MutableGrid.flip4to1` is a protected 4-to-1 flip used by the tests.

### Voronoi regions

`Vertex.getVoronoiRegion()` returns the faces of the Voronoi cell around a vertex. `MutableGridTest.testVoronoiRegions` covers it.
## Test count

Counted 2026-12-16: 83 `@Test` annotations in 32 Java files under `sentry/src/test`.
