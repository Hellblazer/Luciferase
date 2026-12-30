# Lucien Architecture Summary

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

## Purpose

This document is a short map of the lucien module: what the spatial index types are, how they share a base class, and
how the packages are laid out. For design detail see [LUCIEN_ARCHITECTURE.md](./LUCIEN_ARCHITECTURE.md).

## Counts

Counted 2026-12-16 from `lucien/src/main/java` (HEAD):

- 289 Java source files in 28 packages (root package plus 27 subpackages). It was 299 before Luciferase-8znoq.27
  removed 11 unreferenced classes.
- 12 further classes under `lucien-distributed/src/main/java` (3 in `balancing/grpc`, 9 in `forest/ghost/grpc`). These are
  not part of the lucien module jar.
- 528 test source files under `lucien/src/test/java`. 450 of them contain `@Test`; there are 3,110 `@Test` annotations
  and 86 `@ParameterizedTest` annotations.

Counts drift. Recount with `find lucien/src/main/java -name '*.java' | wc -l` before quoting them elsewhere.

## Spatial index types

All concrete indices extend `AbstractSpatialIndex<Key, ID, Content>`, which implements `SpatialIndex<Key, ID, Content>`.

```mermaid
classDiagram
    class SpatialIndex~Key, ID, Content~ {
        <<interface>>
    }
    class AbstractSpatialIndex~Key, ID, Content~ {
        <<abstract>>
    }
    class Octree~ID, Content~
    class SFCArrayIndex~ID, Content~
    class Tetree~ID, Content~
    class Prism~ID, Content~
    class PyramidIndex~ID, Content~
    SpatialIndex <|.. AbstractSpatialIndex
    AbstractSpatialIndex <|-- Octree : MortonKey
    AbstractSpatialIndex <|-- SFCArrayIndex : MortonKey
    AbstractSpatialIndex <|-- Tetree : TetreeKey
    AbstractSpatialIndex <|-- Prism : PrismKey
    AbstractSpatialIndex <|-- PyramidIndex : PyramidKey
```

- `Octree` (package `octree`): cubic subdivision, keys are `MortonKey`.
- `SFCArrayIndex` (package `sfc`): a flat array sorted by Morton key, with LITMAX/BIGMIN range traversal. Same key type
  as `Octree`.
- `Tetree` (package `tetree`): tetrahedral subdivision of each cube into six Kuhn tetrahedra. Keys are `TetreeKey`
  (`CompactTetreeKey` up to level 10, `ExtendedTetreeKey` beyond). Tet type numbering follows the t8code dtet
  convention; see `LUCIEN_ARCHITECTURE.md`, "Tet type numbering".
- `Prism` (package `prism`): anisotropic subdivision with triangular and linear elements, keys are `PrismKey`.
- `PyramidIndex` (package `pyramid`): hybrid hex/tet index. Pyramids fill the boundary between cubic and tetrahedral
  regions. Keys are `PyramidKey`. Only the shallow pyramid-to-tet boundary is live in normal operation; see RDR-012 for
  the deep-tet scope.

## Packages

Counts are main-source file counts at HEAD, 2026-12-16.

| Package | Files | Contents |
| ------- | ----- | -------- |
| root | 38 | `AbstractSpatialIndex`, `SpatialIndex`, `SpatialIndexFactory`, `SpatialKey`, `SpatialNodeImpl`, geometry and frustum helpers |
| `entity` | 16 | `EntityManager`, `Entity`, entity ID types, spanning policy, lifecycle manager |
| `octree` | 5 | `Octree`, `MortonKey`, `Octant`, `OctreeBalancer`, `OctreeSubdivisionStrategy` |
| `octree/internal` | 1 | `NodeDistance` |
| `sfc` | 5 | `SFCArrayIndex`, `LitmaxBigmin`, `MortonTraversal`, `SFCInterval`, `SFCTraversal` |
| `tetree` | 29 | `Tetree`, `TetreeKey` and its variants, `Tet`, `BeySubdivision`, `TetreeConnectivity`, range iterators |
| `tetree/internal` | 1 | `TetDistance` |
| `prism` | 9 | `Prism`, `PrismKey`, `Triangle`, `Line`, collision and ray helpers |
| `pyramid` | 10 | `PyramidIndex`, `PyramidKey` and codec/serde classes, `PyramidNeighborDetector`, `Pyramid` |
| `balancing` | 32 | Balancing strategies, `DistributedForestImpl`, violation exchange, refinement requests |
| `balancing/fault` | 39 | Failure detection, partition recovery (simulated only; see `FAULT_TOLERANCE.md`), fault-tolerant forest |
| `collision` | 19 | `CollisionSystem`, shapes, `MeshBVH`, filters, resolvers |
| `collision/ccd` | 4 | `ContinuousCollisionDetector`, `SweptSphere`, `MovingShape` |
| `collision/physics` | 6 | `RigidBody`, `ImpulseResolver`, `CoulombContact`, `ContactNewton`, `PhysicsMaterial`, `InertiaTensor` |
| `collision/physics/constraints` | 3 | `Constraint`, `ContactConstraint`, `DistanceConstraint` |
| `cache` | 5 | `KNNCache`, `KnnSearcher`, `KnnProvider`, `KNNQueryKey` |
| `cull` | 3 | `Culler`, `CullGeometry`, `FrustumCullProvider` |
| `forest` | 22 | `Forest`, `AdaptiveForest`, `GridForest`, `HierarchicalForest`, `ForestConfig`, `ForestIndexFactory`, tree bounds and connectivity |
| `forest/ghost` | 12 | `GhostLayer`, `GhostCoordinator`, `GhostBoundaryDetector`, `DistributedGhostManager`, `ContentSerializer` |
| `neighbor` | 3 | `NeighborDetector` and the Morton and Tetree implementations |
| `occlusion` | 13 | DSOC: `DsocController`, `HierarchicalZBuffer`, TBV strategies, `HierarchicalOcclusionCuller` |
| `visitor` | 6 | `TreeVisitor`, `AbstractTreeVisitor`, traversal strategies |
| `debug` | 4 | `SpatialIndexDebugger`, `OctreeDebugger`, `TetreeDebugger`, `PrismDebugger` |
| `internal` | 4 | `EntityCache`, `ObjectPools`, `UnorderedPair`, `VectorAPISupport` |
| `geometry` | 1 | `AABBIntersector` |
| `migration` | 1 | `SpatialIndexConverter` |
| `profiler` | 1 | `SpatialIndexProfiler` |
| `simd` | 1 | `SIMDMortonEncoder` |

The gRPC balancing client (`balancing/grpc`) and the gRPC ghost client (`forest/ghost/grpc`) are not in lucien. They are
in the `lucien-distributed` module.

## Design points

- Shared base: `AbstractSpatialIndex` holds the operations common to all index types (insert, remove, update, lookup,
  range and k-NN queries). The subclasses supply the key type and the subdivision strategy.
- Storage: the spatial index map is a `ConcurrentSkipListMap` (`AbstractSpatialIndex`, `ConcurrentNavigableMap`).
  A `ReadWriteLock` guards the multi-step operations.
- Entities: `EntityManager` holds multi-entity support per location. Spanning is controlled by `EntitySpanningPolicy`.
- Keys: every index type uses a `SpatialKey` implementation, so keys from different index families cannot be mixed
  without a conversion.
- Ghosts: boundary detection is topology-based and element-level (`GhostBoundaryDetector`, `GhostCoordinator`).
- Forest: `Forest` and its subclasses coordinate several trees, with `ForestConfig` controlling tree bounds.

## Performance

This summary carries no performance figures. For measured numbers see
[PERFORMANCE_METRICS_MASTER.md](./PERFORMANCE_METRICS_MASTER.md) and the dates recorded there.

## Related documents

- [LUCIEN_ARCHITECTURE.md](./LUCIEN_ARCHITECTURE.md): architecture guide
- [CORE_SPATIAL_INDEX_API.md](./CORE_SPATIAL_INDEX_API.md): insert, lookup, update, remove
- [K_NEAREST_NEIGHBORS_API.md](./K_NEAREST_NEIGHBORS_API.md): proximity queries
- [COLLISION_DETECTION_API.md](./COLLISION_DETECTION_API.md): collision detection
- [DSOC_API.md](./DSOC_API.md): occlusion culling
- [GHOST_API.md](./GHOST_API.md): ghost layer
- [TETREE_IMPLEMENTATION_GUIDE.md](./TETREE_IMPLEMENTATION_GUIDE.md): Tetree specifics
