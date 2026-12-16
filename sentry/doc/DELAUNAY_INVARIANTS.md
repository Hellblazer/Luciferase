# Delaunay Tetrahedralization Invariants

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This document lists the invariants that the `sentry` mesh should satisfy, says where the code enforces each one, and names the tests that check it. Test pass or fail status was not run for this revision.

## Structural invariants

1. **Tetrahedron structure**: each `Tetrahedron` has four vertices `a`, `b`, `c`, `d`, which are set in `reset(a, b, c, d)`.
2. **Neighbour connectivity**: each tetrahedron has four neighbour slots `nA` to `nD`. The neighbour opposite a vertex shares the face opposite it. Links are symmetric, which `Tetrahedron.patch` maintains during flips. A slot is `null` on the convex hull.
3. **Vertex-tetrahedron adjacency**: each `Vertex` holds one adjacent tetrahedron, and that tetrahedron contains the vertex. The star is found by traversal from that tetrahedron.

Checked by `GridValidator.validateAndRepairVertexReferences`, which reports and repairs vertex references. Tests: `RebuildTest`, `TetrahedronTest`, `VertexTest`.

## Geometric invariants

4. **Delaunay property**: no vertex lies strictly inside the circumsphere of any tetrahedron. Co-spherical vertices are allowed. The ear loop after each insertion enforces this for the faces it visits. The in-sphere test is `Vertex.inSphere`, which uses `GeometryAdaptive` (see `DELAUNAY_ALGORITHMS.md`). Checked by `Tetrahedron.isDelaunay(Iterable<Vertex>)` and by `DelaunayValidationTest`.
5. **Convex hull**: the tetrahedra cover the convex hull of the tracked points, with no gaps or overlaps. The bounding tetrahedron from `Grid` encloses the initial points. Checked by `MutableGridTest` cases on containment.
6. **Orientation consistency**: for a face shared by two tetrahedra, the two sides see it with opposite orientation.

## Algorithmic invariants

7. **Locate**: `Tetrahedron.locate` returns `null` when the query is outside the mesh. Otherwise it returns a tetrahedron that contains the query or has it on its boundary. The walk stops because each step crosses a face that separates the query from the current tetrahedron. Tests: `LandmarkIndexHullExitTest`, `TetrahedralizationTest`.
8. **Flip operations**:
   - `flip1to4` replaces one tetrahedron with four around the new vertex, and the outer faces are queued.
   - `flip2to3` replaces two tetrahedra that share a face with three that share an edge. It can return fewer than three tetrahedra for a degenerate pair (`OrientedFace.java`, near line 70).
   - `flip3to2` replaces three tetrahedra around an edge with two that share a face.
   Tests: `FlipAlgorithmValidationTest`, `OrientedFaceTest`.
9. **Insertion**: after `track(p)` succeeds, `p` is a vertex of at least one tetrahedron, and every tetrahedron the insertion touched satisfies invariants 1 to 3. Test: `MutableGridTest`.

## Special cases

10. **Boundary handling**: tetrahedra on the convex hull have at least one `null` neighbour, and the boundary faces form a closed surface.
11. **Degeneracy handling**: coplanar, collinear and duplicate points are not prevented. `isDegenerate` and `isNearDegenerate` report degenerate tetrahedra. Symbolic perturbation is not implemented. Partial: detection only.

## Memory

12. **No dangling references**: a tetrahedron released to the allocator is cleared (`clearForReuse`) and must not be reachable from a live vertex or neighbour. `DeferredReleaseCollector` holds tetrahedra until they are released.
13. **Reuse**: `TetrahedronPool.acquire` takes a tetrahedron from the pool, or creates one, and calls `reset(a, b, c, d)` on it. Tests: `TetrahedronPoolTest`, `AllocationStrategyTest`.

## Scope

Invariants 12 and 13 describe memory behaviour, not the mesh topology. The module has no structure-of-arrays index invariants and no comparison against an object-oriented reference implementation, so neither is listed.
