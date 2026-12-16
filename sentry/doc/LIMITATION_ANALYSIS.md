# Limitation Analysis

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This document analyses the limitations of the `sentry` mesh at HEAD, with the design alternatives for each. For the list of resolved and open items with their status, see `IMPLEMENTATION_LIMITATIONS.md`.

## 1. Predicate precision

### Current state

`Vertex.inSphere`, `Vertex.orientation` and `Tetrahedron.orientation` use `GeometryAdaptive` from the `common` module. It evaluates a floating-point result with an error bound and recomputes in double precision when the bound cannot decide. The recomputation is not exact arithmetic.

### Why it still matters

- Delaunay correctness depends on the signs of the in-sphere and orientation tests.
- Double-precision recomputation can still give the wrong sign for near-degenerate input. A wrong sign can leave a non-Delaunay face in place, or flip a face that is already Delaunay.

### Alternatives

1. Exact arithmetic for the fallback (for example, expansion arithmetic as in Shewchuk's predicates). This would make the fallback exact, not only the filter.
2. Symbolic perturbation (Simulation of Simplicity), which removes exact degeneracies without changing the predicates.

## 2. Vertex and tetrahedron references

### Current state

A `Vertex` holds one adjacent `Tetrahedron`. `Tetrahedron` holds four vertices and four neighbours. `Tetrahedron.patch` updates neighbour links during flips. `GridValidator.validateAndRepairVertexReferences` finds vertices whose adjacent tetrahedron does not contain them and repairs them.

### Why it still matters

Every flip changes four or more tetrahedra, and each change must update the vertex adjacency of the vertices involved. The repair path exists because that update is not local to one method.

### Alternatives

1. Store only tetrahedron-to-vertex references and compute a vertex's star on demand. This removes the back-references but makes star queries slower.
2. Mark vertices dirty during flips and recompute the adjacency lazily.
3. Use integer indices rather than object references. This is the layout a structure-of-arrays port would use. No such port exists in this module.

## 3. Vertex removal

### Current state

There is no public removal method. `MutableGrid.flip4to1(Vertex)` is protected and only the tests call it.

### Why it still matters

Removing a vertex needs its star replaced by a triangulation of the hole, then a check that no neighbour references the removed tetrahedra. The module has the 4-to-1 flip but none of the surrounding bookkeeping.

### Alternatives

1. Rebuild after a batch of removals. `MutableGrid.rebuild` already does this from the current vertex list, so removal can be a list operation followed by `rebuild`.
2. Mark vertices as removed and skip them on rebuild.

## 4. Degenerate configurations

### Current state

Degenerate tetrahedra are flagged (`isDegenerate`, `isNearDegenerate`) and may be created. The only special handling is the degenerate-pair case in `OrientedFace.flip2to3`.

### Why it still matters

A near-degenerate tetrahedron takes part in the in-sphere checks of its neighbours. Its circumsphere is very large or ill-conditioned, so decisions made against it can be unstable.

### Alternatives

1. Symbolic perturbation of the input (Simulation of Simplicity), which gives a consistent answer for every degeneracy.
2. Quality-based flip selection, which takes the aspect ratio of the affected tetrahedra into account.

## 5. Concurrency

### Current state

`MutableGrid` is documented as single-threaded. Its class Javadoc requires one thread or external synchronization. `FlipOptimizer` keeps its scratch space and `TetrahedronPoolContext` keeps the active allocator in `ThreadLocal`s.

### Alternatives

1. Keep the contract, and let callers use one grid per thread.
2. Read-write locking around `MutableGrid`. Reads (`locate`, iteration) can then run concurrently with each other, not with `track` or `rebuild`.
3. Build the mesh in a snapshot and publish it. Readers keep the old snapshot until the new one is complete.

## 6. Architectural coupling

Vertices know one of their tetrahedra, and tetrahedra hold vertex references rather than indices. The geometric predicates are called directly from `Vertex`, `Tetrahedron` and `OrientedFace`, with no separate geometry layer. This coupling is why the changes in sections 2 to 4 touch several classes at once.
