# Detailed Algorithm Flow

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This document follows the code paths of point location, insertion, and flip restoration as they are implemented in `sentry/src/main/java/com/hellblazer/sentry`. Method names and line references are from HEAD on 2026-12-16. Line numbers drift; the method names are the stable reference.

## 1. Locate

`MutableGrid.locate(Tuple3f, Random)` tries the `LandmarkIndex` first. If the index returns nothing, it calls `Tetrahedron.locate(query, entropy)` from `last`.

`Tetrahedron.locate` works like this:

1. For each face in `Grid.VERTICES` order, compute `orientationWrt(face, query)`. Stop at the first face where the query lies on the negative side. If no face qualifies, the query is inside this tetrahedron and the method returns `this`.
2. Take the neighbour across that face. If there is none, the query is outside the mesh and the method returns `null`.
3. Walk the neighbour's faces in an order chosen by `entropy.nextInt(6)` from `Grid.ORDER`. Step through the first face that has the query on its negative side. When three faces in a row have the query on their non-negative side, return the current neighbour.

The randomised face order avoids a fixed worst case. The walk does not keep a history structure.

## 2. The initial flip: `flip1to4`

`Tetrahedron.flip1to4(Vertex n, List<OrientedFace> ears)` splits the located tetrahedron, with vertices `a, b, c, d`, around the new vertex `n`:

- Four tetrahedra are acquired from the thread's allocator (`TetrahedronPoolContext.getAllocator()`): `(a, b, c, n)`, `(a, d, b, n)`, `(a, c, d, n)` and `(b, d, c, n)`.
- Their four internal neighbour links are set.
- The four external faces are reconnected to the original neighbours with `patch`.
- The original tetrahedron is deleted and released to the allocator.
- The outer face of each new tetrahedron that has a neighbour is added to `ears`.
- The method returns the tetrahedron `t1`.

The new tetrahedra are not checked for the Delaunay property here. That happens in the ear loop.

## 3. The ear loop

`MutableGrid.insertCoreWithAllocator` runs this loop until `ears` is empty:

1. Remove the last face from `ears`.
2. Call `FlipOptimizer.flipOptimized(face, v, ears)`.
3. If that returns a tetrahedron, keep it as `last`.

`FlipOptimizer.flipOptimized` returns `null` without flipping when the face has no adjacent tetrahedron (it is on the convex hull) or when either tetrahedron has been deleted. Otherwise it runs `processValidFace`:

| Test | Result |
|------|--------|
| `incident.inSphere(adjacent vertex)` is false | Face is locally Delaunay. No flip. |
| Inside, and no reflex edges | `flip2to3` via the inlined path. New faces go to `ears`. |
| Inside, one reflex edge, and the two tetrahedra share the opposing vertex's neighbour | `flip3to2` via the inlined path. New faces go to `ears`. |
| Inside, and any other combination | No flip. |

`Tetrahedron.inSphere(Vertex)` and `Vertex.inSphere` evaluate the predicate through `GeometryAdaptive.inSphereAdaptive`, which returns a positive value when the point is inside.

```mermaid
flowchart TD
    L["locate: LandmarkIndex, then walk from last"] --> F1["flip1to4: four tetrahedra, ears from outer faces"]
    F1 --> P{"ears empty?"}
    P -->|no| POP["pop face"]
    POP --> V{"incident.inSphere(adjacent vertex)?"}
    V -->|no| P
    V -->|yes| R{"reflex edges"}
    R -->|0| T23["flip2to3 inline"]
    R -->|1, shared neighbour| T32["flip3to2 inline"]
    R -->|other| P
    T23 --> P
    T32 --> P
    P -->|yes| DONE["v is in the mesh; last = most recent tetrahedron"]
```

## 4. `OrientedFace.flip2to3` and `flip3to2`

`OrientedFace.flip2to3()` replaces two tetrahedra that share a face with three that share an edge. It returns the created tetrahedra as an array and can return fewer than three when a degenerate pair is involved (`OrientedFace.java`, near line 70).

`OrientedFace.flip3to2(int reflexEdge)` replaces three tetrahedra around an edge with two that share a face. It returns an array of the created tetrahedra.

Both methods are on `OrientedFace`, and each concrete face class (`FaceADB`, `FaceBCA`, `FaceCBD`, `FaceDAC`) is a private inner class of `Tetrahedron`.

## 5. Vertex star traversal

`Vertex.getStar()` returns the faces around a vertex as a `Deque<OrientedFace>`. `Vertex.visitNeighbors(StarVisitor)` and `Vertex.getVoronoiRegion()` both use `Tetrahedron.visitStar`. That method walks the star with an explicit stack and an `IdentitySet` of visited tetrahedra, and calls the visitor with the centre vertex ordinal, the tetrahedron, and the three other vertices in counterclockwise order.

## 6. Rebuild

`MutableGrid.rebuild(Random)` takes a snapshot of the vertex list and calls `rebuildOptimized`. That method releases every tetrahedron, clears the vertex adjacency, resets the four corner vertices, and reinserts each vertex from its current coordinates. It calls `locate` for each vertex and then `insertDirectly` or `insertOptimized`, depending on the allocator. For 256 vertices or fewer, or when `sentry.rebuild.direct` is `true`, it uses a `DirectAllocator`.

If `locate` returns `null` for any vertex, `rebuildOptimized` logs a warning and throws `IllegalStateException`. A vertex moved outside the bounding tetrahedron triggers this.

## 7. Not implemented

- Vertex deletion by ear removal. `MutableGrid.flip4to1` exists as a protected method, but only the tests call it.
- A history DAG or stochastic walk for location.
- Duplicate handling. Neither `MutableGrid.track` nor `insertCore` checks for an existing vertex at the same position.
- Symbolic perturbation. Degenerate tetrahedra are flagged, not avoided.
