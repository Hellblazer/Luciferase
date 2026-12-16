# Delaunay Tetrahedralization Algorithms

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This document explains the algorithms behind `sentry`'s 3D Delaunay tetrahedralization: the predicates, point location, the insertion flips, and the rebuild used for moving points. It describes what the code does. The step-by-step code paths are in `ALGORITHM_DETAILED_FLOW.md`.

## Delaunay property

A tetrahedralization is Delaunay when no vertex lies strictly inside the circumsphere of any tetrahedron. Such a mesh avoids slivers as far as the point set allows, and its Voronoi diagram is the dual. Points can lie on a circumsphere (co-spherical points), and those are allowed.

## Predicates

Two predicates drive the algorithm. Both are evaluated by `GeometryAdaptive` in the `common` module, not by the plain double formulas in `Geometry`.

- **Orientation** (`Tetrahedron.orientationWrt`, `Vertex.orientation`): `GeometryAdaptive.leftOfPlaneAdaptive` gives the side of a face's plane on which the query lies. `Tetrahedron.locate` treats a negative value as "outside this face".
- **In-sphere** (`Vertex.inSphere`, `Tetrahedron.inSphere(Vertex)`): `GeometryAdaptive.inSphereAdaptive` returns a positive value when the query is inside the circumsphere, negative when outside, and zero when on it. `Tetrahedron.inSphere` returns `true` for a positive value.

`GeometryAdaptive` computes a floating-point result with an error bound. When the magnitude is below the bound, it recomputes through `Geometry.inSphere` or `Geometry.leftOfPlane`. The fallback is a second computation in double precision, not a symbolic or arbitrary-precision one. The classic reference for the adaptive approach is Shewchuk's "Robust Adaptive Floating-Point Geometric Predicates".

Circumcenter and circumradius, used by `Tetrahedron.circumsphereRadius` and the Voronoi code, use `Geometry.centerSphere` and `Geometry.centerSphereFast` directly.

## Point location

`Tetrahedron.locate` walks from a tetrahedron toward the query. At each tetrahedron it finds a face the query lies outside of and crosses it. The face order is randomised using a `Random` passed by the caller. `MutableGrid.locate` tries a `LandmarkIndex` first, which gives a start tetrahedron close to the query. A walk that reaches a hull face without finding the query returns `null`.

## Insertion

Insertion in `MutableGrid.track` does two things.

1. **Split**: `Tetrahedron.flip1to4` splits the located tetrahedron into four around the new vertex. The four new tetrahedra's outer faces are queued as ears.
2. **Restore**: each ear is checked with the in-sphere predicate on its incident tetrahedron. If the adjacent vertex is inside, the face is non-Delaunay. The face is then flipped with `flip2to3` (no reflex edges) or `flip3to2` (one reflex edge with a shared neighbour), through `FlipOptimizer`. New faces are queued and the loop continues until the queue is empty.

The code always uses `flip1to4` for insertion. A point that falls exactly on a face or edge is not given its own flip case. The located tetrahedron is split as if the point were inside it, so zero-volume tetrahedra can appear for such input. The module does not detect or prevent this.

## Moving points: rebuild

Points are moved by changing their coordinates (`Vertex.moveTo`, `Vertex.moveBy`). The mesh is not updated at that point. `MutableGrid.rebuild` discards the tetrahedra and inserts every vertex again from its current coordinates. Between a move and the next rebuild, the Delaunay property does not hold for the moved points. The module has no incremental kinetic update: there is no delete-and-reinsert operation for a single vertex.

## Vertex star and Voronoi region

The star of a vertex is the set of tetrahedra that contain it. `Vertex.getStar()` returns its faces, and `Vertex.visitNeighbors(StarVisitor)` visits the tetrahedra. `Vertex.getVoronoiRegion()` returns the faces of the Voronoi cell around the vertex. It walks the star and builds each face with `Tetrahedron.traverseVoronoiFace`, so the cell is the dual of the star. A Voronoi vertex is a circumcenter of a tetrahedron.

## Degenerate configurations

- **Coplanar and collinear points**: Four coplanar points give a zero-volume tetrahedron. `Tetrahedron.isDegenerate()` and `isNearDegenerate()` report such tetrahedra. Nothing prevents them, and the module does not remove them.
- **Symbolic perturbation**: Not implemented.
- **Duplicate points**: Not checked on insertion. See `ALGORITHM_DETAILED_FLOW.md`, section 7.

## Stability

Vertex coordinates are `float`, widened to `double` for the predicates. The adaptive filter decides most calls without recomputation. Its fallback is double-precision arithmetic, not exact arithmetic, so a predicate can still return the wrong sign for near-degenerate input. The mesh can therefore contain degenerate tetrahedra, as noted above.

## References

1. Shewchuk, J. R. "Robust Adaptive Floating-Point Geometric Predicates", 1997.
2. Edelsbrunner, H. "Geometry and Topology for Mesh Generation", 2001.
3. de Berg, M. et al. "Computational Geometry: Algorithms and Applications", 3rd edition, 2008.
4. Guibas, L. and Stolfi, J. "Primitives for the Manipulation of General Subdivisions and the Computation of Voronoi Diagrams", 1985.
