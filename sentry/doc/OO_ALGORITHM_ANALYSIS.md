# Object-Oriented Delaunay Algorithm Analysis

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This describes the object model of the `sentry` mesh at HEAD and the algorithms that run on it. Field and method names are from `sentry/src/main/java/com/hellblazer/sentry`.

## Core data structures

### Vertex

- **Purpose**: A tracked point. Extends `javax.vecmath.Vector3f`, so `x`, `y` and `z` are public `float` fields.
- **Fields**: `adjacent`, one `Tetrahedron` that contains the vertex. There is no per-vertex linked-list pointer.
- **Methods used by the algorithms**: `getAdjacent()`, `getStar()` (the faces around the vertex), `locate(query, entropy)`, `visitNeighbors(StarVisitor)`, `getVoronoiRegion()`, `moveTo` and `moveBy` (coordinate changes only).

### Tetrahedron

- **Purpose**: One cell of the mesh.
- **Fields**: `a`, `b`, `c`, `d` (private `Vertex`), and `nA`, `nB`, `nC`, `nD` (private `Tetrahedron`, the neighbour across the face opposite each vertex).
- **Methods used by the algorithms**: `orientationWrt(V face, Tuple3f query)`, `locate(query, entropy)`, `flip1to4(Vertex, List<OrientedFace>)`, `patch(...)`, `getNeighbor(V)`, `inSphere(Vertex)`, `reset(a, b, c, d)`, `clearForReuse()`.

### OrientedFace

- **Purpose**: One face of a tetrahedron, seen from a known side.
- **Form**: `abstract class OrientedFace implements Iterable<Vertex>`. Four concrete inner classes of `Tetrahedron` extend it: `FaceADB`, `FaceBCA`, `FaceCBD` and `FaceDAC`.
- **Methods**: `getAdjacent()` (abstract), `flip2to3()`, `flip3to2(int reflexEdge)`, and the reflex-edge tests.

### Grid and MutableGrid

- **Grid** fields: `fourCorners` (the four corners of the bounding tetrahedron at ±2^24), `head` (a vertex from which iteration starts), and `size`. `Grid` implements `Iterable<Vertex>`. Iteration walks the mesh from `head.getAdjacent()` and collects its vertices.
- **MutableGrid** fields: `vertices` (a list), `last` (the most recent tetrahedron, used as a walk hint), `landmarkIndex` (a `LandmarkIndex`, optional), and the allocator.

## Algorithm flow

### Initialization

1. Create four corner vertices at (±1, ±1, ±1) scaled by 2^24, forming the bounding tetrahedron (`Grid.java`).
2. Create the initial tetrahedron from these four corners.
3. Every point inside the bounding tetrahedron can be inserted.

### Point insertion: `track`

1. **Bounds**: `contains(p)` checks the bounding tetrahedron. If it fails, `track` returns `null`.
2. **Locate**: `MutableGrid.locate` tries the `LandmarkIndex` first. If that returns nothing, it calls `Tetrahedron.locate` from `last`.
3. **Insert**: `flip1to4` splits the located tetrahedron. The outer faces it creates go into an ear list. The ear loop calls `FlipOptimizer.flipOptimized` on each ear until the list is empty. Each ear is flipped with `flip2to3` or `flip3to2` when it is non-Delaunay.

### Locate

`Tetrahedron.locate` tests the faces in `Grid.VERTICES` order. The first face with the query on its negative side is the exit face. The walk moves across it. The face order for each step is chosen with the caller's `Random`. The walk returns `null` when it reaches a hull face. Full detail is in `ALGORITHM_DETAILED_FLOW.md`.

### Flip operations

- **`flip1to4`** (`Tetrahedron.java`): one tetrahedron becomes four around the new vertex. The original is released to the allocator. The method returns one of the new tetrahedra and adds the outer faces to the ear list.
- **`flip2to3`** (`OrientedFace.java`): two tetrahedra sharing a face become three sharing an edge.
- **`flip3to2`** (`OrientedFace.java`): three tetrahedra sharing an edge become two sharing a face.
- **`flip4to1`** (`MutableGrid.java`, protected): four tetrahedra around a vertex become one. Only the tests call it.

## Invariants

### Mesh connectivity

- Each tetrahedron has four neighbour slots. A slot is `null` only on the convex hull.
- Neighbour links are symmetric. `patch` maintains them during flips.
- Pooled tetrahedra are cleared with `clearForReuse` (`TetrahedronPool.java`) when they are returned to the pool.

### Delaunay property

No vertex lies strictly inside the circumsphere of any tetrahedron. The ear loop after each insertion restores the property for the faces it visits. `DELAUNAY_INVARIANTS.md` lists the checks.

### Orientation

Each tetrahedron's vertices are set by `reset(a, b, c, d)`, which runs on creation and on pool reuse.

### Encompassing

The four corners of the bounding tetrahedron enclose every point that `track` accepts. Flips inside the mesh keep the mesh inside that tetrahedron.

### Vertex-tetrahedron adjacency

Each vertex keeps one adjacent tetrahedron that contains it. `GridValidator` repairs references that have gone stale.

## Memory

- Tetrahedra come from a `TetrahedronAllocator`. The default is `PooledAllocator` over `TetrahedronPool`. `DirectAllocator` allocates directly.
- Tetrahedra released by flips and clears go back to the allocator. A pooled allocator keeps them for reuse.
- `TetrahedronPoolContext` gives flip code the allocator for the current thread.

## Edge cases

- Points exactly on a face or edge are not handled as separate cases. See `ALGORITHM_DETAILED_FLOW.md`.
- Coplanar points can produce zero-volume tetrahedra. They are flagged, not removed.
- Duplicate points are not checked on insertion.
- Floating-point error in the predicates is bounded by `GeometryAdaptive`'s filter but not eliminated (see `DELAUNAY_ALGORITHMS.md`).

## Hypothetical structure-of-arrays port

The points below apply to a port of this design to flat arrays. No such port exists in this repository at HEAD.

1. Object references would become indices, and each neighbour link would be a pair of index and face.
2. Bidirectional updates would need a lookup from a tetrahedron to the tetrahedron that points back to it.
3. Deletion would need a free list, because indices must stay valid.
4. Face objects would become an index and a face number.
5. Memory layout would be chosen for cache access, not for object identity.
6. Concurrent access would need a locking or snapshot design (see `LIMITATION_ANALYSIS.md`, section 5).
