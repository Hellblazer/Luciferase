# Sentry Module Architecture

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This document describes the classes in `sentry/src/main/java/com/hellblazer/sentry` as they are at HEAD and the sequence of operations that insert a point. Class and file counts were taken on 2026-12-16.

## Overview

Sentry keeps a 3D Delaunay tetrahedralization of tracked points. `MutableGrid` is the public entry point. It inserts points with `track`, rebuilds the mesh with `rebuild`, and exposes the mesh through `Grid`, `Vertex` and `Tetrahedron`. The `cast` package holds location and radius classes for publish and subscribe. Nothing in the core depends on it, and nothing outside the module uses it.

## Class structure

```mermaid
classDiagram
    class Grid {
        +locate(Tuple3f, Tetrahedron, Random) Tetrahedron
        +size() int
        +iterator() Iterator~Vertex~
    }
    class MutableGrid {
        +track(Point3f, Random) Vertex
        +track(Point3f, Vertex, Random) Vertex
        +rebuild(Random)
        +vertices() List~Vertex~
    }
    class Vertex {
        +getAdjacent() Tetrahedron
        +visitNeighbors(StarVisitor)
        +inSphere(Tuple3f, Tuple3f, Tuple3f, Tuple3f) double
    }
    class HilbertVertex
    class Tetrahedron {
        +flip1to4(Vertex, List~OrientedFace~) Tetrahedron
        +locate(Tuple3f, Random) Tetrahedron
        +inSphere(Vertex) boolean
    }
    class OrientedFace {
        <<abstract>>
        +flip2to3() Tetrahedron[]
        +flip3to2(int) Tetrahedron[]
        +getAdjacent() Tetrahedron
    }
    class FaceADB
    class FaceBCA
    class FaceCBD
    class FaceDAC
    class FlipOptimizer {
        +flipOptimized(OrientedFace, Vertex, List~OrientedFace~) Tetrahedron$
    }
    class LandmarkIndex
    class TetrahedronAllocator {
        <<interface>>
    }
    class PooledAllocator
    class DirectAllocator
    class TetrahedronPool
    class TetrahedronPoolContext {
        <<static>>
    }
    class Cursor {
        <<interface>>
    }
    class AbstractSpatial
    class SpatialPublish
    class SphericalPublish
    class SpatialSubscription
    class SphericalSubscription

    Grid <|-- MutableGrid
    Vertex <|-- HilbertVertex
    Vertex ..|> Cursor
    Tetrahedron o-- Vertex : a b c d
    Tetrahedron o-- Tetrahedron : neighbours
    Tetrahedron ..> OrientedFace : returns faces
    OrientedFace <|-- FaceADB : inner class of Tetrahedron
    OrientedFace <|-- FaceBCA : inner class of Tetrahedron
    OrientedFace <|-- FaceCBD : inner class of Tetrahedron
    OrientedFace <|-- FaceDAC : inner class of Tetrahedron
    MutableGrid o-- Tetrahedron : last
    MutableGrid o-- LandmarkIndex
    MutableGrid --> TetrahedronAllocator
    FlipOptimizer ..> OrientedFace
    TetrahedronPoolContext ..> TetrahedronAllocator
    TetrahedronAllocator <|.. PooledAllocator
    TetrahedronAllocator <|.. DirectAllocator
    PooledAllocator --> TetrahedronPool
    AbstractSpatial <|-- SpatialPublish
    AbstractSpatial <|-- SpatialSubscription
    SpatialPublish <|-- SphericalPublish
    SpatialSubscription <|-- SphericalSubscription
```

`Tetrahedron` has four private vertex fields (`a`, `b`, `c`, `d`) and four private neighbour fields (`nA` to `nD`). Its four face classes (`FaceADB`, `FaceBCA`, `FaceCBD`, `FaceDAC`) are private inner classes that extend `OrientedFace`. The diagram shows the main relationships; it is not a full listing.

## Core classes

- **Grid**: Holds the four corner vertices of the bounding tetrahedron (`fourCorners`, scale 2^24), the head vertex, and a size. `iterator()` walks the mesh from `head` and collects its vertices.
- **MutableGrid**: Adds the insertion path, the `vertices` list, the `last` tetrahedron used as a walk hint, the allocation strategy, and an optional `LandmarkIndex`. It is not thread-safe.
- **Vertex**: A `Vector3f` with one adjacent tetrahedron. Its star is computed from that tetrahedron by traversal. It implements `Cursor` for location and neighbour access.
- **Tetrahedron**: Four vertices, four neighbours, and the geometric predicates. `flip1to4` is defined here.
- **OrientedFace**: One face of a tetrahedron, with the incident and adjacent tetrahedra and the reflex-edge test. `flip2to3` and `flip3to2` are defined here.
- **FlipOptimizer**: Decides the flip for an ear face and performs it through `OrientedFace`. Scratch state is held in a `ThreadLocal`.
- **LandmarkIndex**: A set of landmark tetrahedra that `MutableGrid.locate` tries before the walk from `last`.
- **GridValidator** and **ValidationManager**: Consistency checks. `GridValidator.validateAndRepairVertexReferences` repairs vertex-to-tetrahedron references.

## Insertion

`MutableGrid.track(Point3f, Random)` runs this sequence:

1. `contains(p)` checks the point against the bounding tetrahedron. A point outside it returns `null`.
2. `locate(p, entropy)` finds a tetrahedron that contains `p`. It tries the `LandmarkIndex` first and then walks from `last`. If both fail for a contained point, the method throws `IllegalStateException`.
3. `add(v, located)` runs `insertCore`, which sets the thread's allocator and calls `Tetrahedron.flip1to4` on the located tetrahedron. That call replaces it with four tetrahedra around the new vertex and adds the faces that may violate the Delaunay property to the `ears` list.
4. The ear loop pops a face and calls `FlipOptimizer.flipOptimized(face, v, ears)` until `ears` is empty.

```mermaid
flowchart TD
    A["track(p): contains(p)?"] -->|no| R["return null"]
    A -->|yes| B["locate(p) via LandmarkIndex, then walk from last"]
    B --> C["flip1to4: four tetrahedra around v; ears = external faces"]
    C --> D{"ears empty?"}
    D -->|no| E["pop face; FlipOptimizer.flipOptimized(face, v, ears)"]
    E --> F{"incident.inSphere(adjacent vertex)?"}
    F -->|no| D
    F -->|yes| G{"reflex edges of face"}
    G -->|0| H["flip2to3; new faces pushed to ears"]
    G -->|1, shared neighbour| I["flip3to2; new faces pushed to ears"]
    G -->|other| D
    H --> D
    I --> D
    D -->|yes| J["done: v is in the mesh"]
```

The initial flip is always `flip1to4`, because `locate` returns a tetrahedron that contains the point. `flip2to3` and `flip3to2` run only inside the ear loop, to restore the Delaunay property. The `flip2to3` method returns fewer than three tetrahedra when a degenerate pair is involved (`OrientedFace.java`, near line 70).

## Rebuild

`MutableGrid.rebuild(Random)` copies the current vertex list and calls `rebuild(List<Vertex>, Random)`, which calls `rebuildOptimized`. For 256 vertices or fewer, or when `sentry.rebuild.direct` is `true`, it uses direct allocation (`MutableGrid.java`, near line 271). Rebuild discards the tetrahedra and inserts the vertices again from their current coordinates.

## Vertex removal

Not implemented as an operation. `MutableGrid` has no public removal method. `MutableGrid.flip4to1(Vertex)` is `protected`, and only the test sources call it (`VertexTest`, `TetrahedralizationTest`, `FlipAlgorithmValidationTest`).

## Spatial publish and subscribe (cast)

The `cast` package has five classes. `AbstractSpatial` holds a `Point3f` location with `getLocation`, `moveBy` and `setLocation`. `SpatialPublish` and `SpatialSubscription` extend it, and `SphericalPublish` and `SphericalSubscription` add a radius. `SpatialSubscription` is abstract. The classes import only `javax.vecmath` and have no dependency on the mesh.

## Design decisions

- **Float coordinates**: Vertices store `float` coordinates. The predicates are evaluated in `double` through `GeometryAdaptive`.
- **Random-walk location with a landmark index**: `Tetrahedron.locate` walks through faces. `LandmarkIndex` supplies a start point near the query.
- **Thread confinement**: `MutableGrid` documents single-threaded use. `FlipOptimizer` and `TetrahedronPoolContext` keep per-thread state.

## Known gaps

- Symbolic perturbation is not implemented. Degenerate tetrahedra are detected (`isDegenerate`, `isNearDegenerate`) but not prevented.
- Vertex removal is not implemented.
- No parallel construction, GPU predicates, persistence, or serialization exist in the module.

## Related documents

- `DELAUNAY_ALGORITHMS.md` for the algorithms and the predicate definitions
- `DELAUNAY_INVARIANTS.md` for the invariants the tests check
- `ALGORITHM_DETAILED_FLOW.md` for the flip and locate code paths
- `OO_ALGORITHM_ANALYSIS.md` for the object model
