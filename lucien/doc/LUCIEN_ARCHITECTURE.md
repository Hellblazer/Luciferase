# Lucien Module Architecture

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

## Overview

The lucien module provides spatial indexing through one abstract base class, `AbstractSpatialIndex`, with
five concrete indexes: Octree (cubic, Morton keys), SFCArrayIndex (flat Morton-sorted array), Tetree
(tetrahedral, `TetreeKey`), Prism (anisotropic, `PrismKey`) and PyramidIndex (hybrid pyramid/tet, `PyramidKey`).
The module also contains collision detection, tree balancing, forest management, ghost-layer support and
dynamic scene occlusion culling (DSOC).

Counts below were taken from `lucien/src/main/java` on 2026-12-16: 299 `.java` files in 28 packages; 288 after Luciferase-8znoq.27 removed 11 unreferenced classes, 289 after Luciferase-bhofo added TetLatticeStar.
There are 528 `.java` files under `lucien/src/test/java`. Counts in this file will drift; recount with
`find lucien/src/main/java -name '*.java' | wc -l` before relying on them.

The gRPC clients for tree balancing and ghost exchange are not in lucien. They live in the
`lucien-distributed` module, which depends on lucien. See [Related modules](#related-modules).

## Package Structure

Package directories under `com/hellblazer/luciferase/lucien/`, with main `.java` file counts:

```
lucien/                      38  Root: abstractions, spatial types, geometry helpers, bulk operations
├── balancing/               32  TreeBalancer, DefaultBalancingStrategy, ShapeWeightProvider, violation/refinement exchange
│   └── fault/               39  Fault detection, partition recovery (simulated only; see FAULT_TOLERANCE.md), FaultTolerantDistributedForest
├── cache/                    5  KNNCache, KNNQueryKey, KnnProvider, KnnSearcher, KnnGeometry
├── collision/               19  CollisionSystem, CollisionEngine, shape classes
│   ├── ccd/                  4  ContinuousCollisionDetector, SweptSphere, MovingShape
│   ├── physics/              6  RigidBody, ImpulseResolver, CoulombContact, ContactNewton, PhysicsMaterial, InertiaTensor
│   └── physics/constraints/  3  Constraint, ContactConstraint, DistanceConstraint
├── cull/                     3  Culler, CullGeometry, FrustumCullProvider
├── debug/                    4  SpatialIndexDebugger, OctreeDebugger, TetreeDebugger, PrismDebugger
├── entity/                  16  Entity, EntityID, EntityManager, EntityLifecycleManager, ID types
├── forest/                  22  Forest, GridForest, AdaptiveForest, HierarchicalForest, DynamicForestManager
│   └── ghost/               12  GhostLayer, GhostBoundaryDetector, GhostCoordinator, GhostChannel, GhostExchange
├── geometry/                 1  AABBIntersector
├── internal/                 4  EntityCache, ObjectPools, UnorderedPair, VectorAPISupport
├── migration/                1  SpatialIndexConverter
├── neighbor/                 3  NeighborDetector, MortonNeighborDetector, TetreeNeighborDetector
├── occlusion/               13  DsocController, HierarchicalZBuffer, VisibilityStateManager, DSOCConfiguration, TBV strategies
├── octree/                   5  Octree, MortonKey, Octant, OctreeBalancer, OctreeSubdivisionStrategy
│   └── internal/            1  NodeDistance
├── prism/                    9  Prism, PrismKey, PrismGeometry, Line, Triangle, PrismRayIntersector, PrismNeighborFinder
├── profiler/                 1  SpatialIndexProfiler
├── pyramid/                 10  PyramidIndex, PyramidKey, Pyramid, PyramidNeighborDetector, PyramidKeyCodec
├── sfc/                      5  SFCArrayIndex, LitmaxBigmin, MortonTraversal, SFCTraversal, SFCInterval
├── simd/                     1  SIMDMortonEncoder
├── tetree/                  29  Tetree, Tet, TetreeKey, TetreeConnectivity, TetreeNeighborFinder, ...
│   └── internal/            1  TetDistance
└── visitor/                  6  TreeVisitor, AbstractTreeVisitor, EntityCollectorVisitor, NodeCountVisitor, ...
```

Root package classes (38 `.java` files) include `AbstractSpatialIndex`, `SpatialIndex`, `SpatialIndexFactory`,
`SpatialNodeImpl`, `SpatialNodeStorage`, `SpatialKey`, `SpatialKeySerde`, `Spatial`, `VolumeBounds`, `Frustum3D`,
`Plane3D`, `Ray3D`, `Simplex`, `BulkOperationProcessor`, `ParallelBulkOperations`, `DeferredSubdivisionManager`
and `HybridElement`. The root package also contains two PNG resources (`reference-cube.png`,
`reference-simplexes.png`), which are not counted.

## Class Hierarchy

```
SpatialIndex<Key extends SpatialKey<Key>, ID extends EntityID, Content>      (interface)
    └── AbstractSpatialIndex<Key, ID, Content>                              (public abstract class)
            ├── Octree<ID, Content>            extends AbstractSpatialIndex<MortonKey, ID, Content>
            ├── SFCArrayIndex<ID, Content>     extends AbstractSpatialIndex<MortonKey, ID, Content>
            ├── Tetree<ID, Content>            extends AbstractSpatialIndex<TetreeKey<? extends TetreeKey<?>>, ID, Content>
            ├── Prism<ID, Content>             extends AbstractSpatialIndex<PrismKey, ID, Content>
            └── PyramidIndex<ID, Content>      extends AbstractSpatialIndex<PyramidKey, ID, Content>
```

Node storage is a single navigable map. `AbstractSpatialIndex` holds it in the field
`spatialIndex: ConcurrentNavigableMap<Key, SpatialNodeImpl<ID>>` (a `ConcurrentSkipListMap` in practice).
`SpatialNodeImpl<ID>` is the one node class; it implements the `SpatialNodeStorage<ID>` interface.

## AbstractSpatialIndex

`AbstractSpatialIndex` holds the shared behaviour: insert, remove, update, lookup, bounded queries,
k-nearest-neighbour search, ray, plane and frustum queries, subdivision handling, and the DSOC and ghost hooks.

Each concrete index supplies 16 `protected abstract` hooks. The hooks are:

- `addNeighboringNodes(Key, Queue<Key>, Set<Key>)`
- `calculateSpatialIndex(Point3f, byte)`
- `createDefaultSubdivisionStrategy()`
- `doesFrustumIntersectNode(Key, Frustum3D)`, `doesNodeIntersectVolume(Key, Spatial)`, `doesPlaneIntersectNode(Key, Plane3D)`, `doesRayIntersectNode(Key, Ray3D)`
- `estimateNodeDistance(Key, Point3f)`
- `findNodesIntersectingBounds(VolumeBounds)`
- `getCellSizeAtLevel(byte)`
- `getFrustumTraversalOrder(Frustum3D, Point3f)`, `getPlaneTraversalOrder(Plane3D)`
- `getNodeBounds(Key)` (returns `Spatial`)
- `getRayNodeIntersectionDistance(Key, Ray3D)`
- `isNodeContainedInVolume(Key, Spatial)`
- `shouldContinueKNNSearch(Key, Point3f, ...)`

`getRayTraversalOrder(Ray3D)` is shared: one pass over the occupied nodes, by cell and by the bounds of their entities.
`Octree` overrides it to search from the root cell down while it holds no bounded entity.

Public insert signatures, checked in `AbstractSpatialIndex.java`:

- `ID insert(Point3f position, byte level, Content content)`
- `void insert(ID entityId, Point3f position, byte level, Content content)`
- `void insert(ID entityId, Point3f position, byte level, Content content, EntityBounds bounds)`

Query signatures:

- `List<ID> kNearestNeighbors(Point3f queryPoint, int k, float maxDistance)`
- `Stream<SpatialNode<Key, ID>> boundedBy(Spatial volume)`

## Octree

`Octree` uses Morton (Z-order) keys, `MortonKey`, with eight children per node. The Morton encoding is in
`MortonKey`; `OctreeBalancer` and `OctreeSubdivisionStrategy` implement balancing and subdivision policy.

## SFCArrayIndex

`SFCArrayIndex` stores entities in a flat array sorted by Morton key. It has no tree hierarchy, so
`handleNodeSubdivision` does nothing. Range queries use interval computation from the `sfc` package
(`LitmaxBigmin`, `MortonTraversal`, `SFCTraversal`, `SFCInterval`).

`cellsQ(VolumeBounds, level)` returns the contiguous Morton-code intervals that cover a query box. It calls
`LitmaxBigmin.computeIntervals`, which applies the LITMAX/BIGMIN algorithm. An aligned power-of-two cube gives one
interval. Any other box gives one interval per maximal run of consecutive Morton codes among its cells. There is no
small constant bound: a 3 x 3 x 3 box at the origin gives 13 intervals, and a 6 x 6 x 6 box at offset (1,1,1) gives 104
(the counts in the `SFCArrayIndex.cellsQ` javadoc on origin/main). `cellsQSimple` enumerates every cell and is kept for
comparison.

Choose it for high insertion rates, range-query-heavy loads, and memory-constrained use. It has no tree-specific
operations such as balancing or hierarchy traversal. Performance comparisons are in
[PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md); this file does not restate them.

## SpatialIndexFactory

`SpatialIndexFactory` selects an index from a `WorkloadType` enum: `HIGH_INSERTION_RATE`,
`RANGE_QUERY_HEAVY`, `KNN_HEAVY`, `TREE_TRAVERSAL`, `MEMORY_CONSTRAINED`, `BALANCED` and `AUTO`.
`createForWorkload` returns:

| WorkloadType | Index returned |
|--------------|----------------|
| HIGH_INSERTION_RATE, RANGE_QUERY_HEAVY, MEMORY_CONSTRAINED | SFCArrayIndex |
| KNN_HEAVY, TREE_TRAVERSAL, BALANCED, AUTO | Octree |

```java
SpatialIndex<MortonKey, LongEntityID, String> index =
    SpatialIndexFactory.createForWorkload(SpatialIndexFactory.WorkloadType.HIGH_INSERTION_RATE);
```

`SpatialIndexFactory.recommend(int expectedEntityCount, float insertionRate, float rangeQueryRate,
float knnQueryRate, int memoryConstrainedMB)` returns an `IndexType`. A builder is available through
`SpatialIndexFactory.builder(idGenerator)`.

## Tetree

`Tetree` uses tetrahedral keys, `TetreeKey`, and the `Tet` element type. All coordinates must be positive,
as the Tetree javadoc states, and points are checked by `TetreeValidationUtils.validatePositiveCoordinates`.

### Tet type numbering

`Tet` type `k` is the t8code dtet type `k` (RDR-010, Luciferase-4pd). Geometry and connectivity both follow
t8code:

- `Tet.coordinates()` builds the vertices with the t8code `ei`/`ej` Kuhn formula.
- `PARENT_TYPE_TO_CHILD_TYPE` and `CID_TYPE_TO_PARENTTYPE` in `TetreeConnectivity` follow t8code's
  `type_of_child` and `t8_dtet_cid_type_to_parenttype`.
- A tet's type is computed by an upward walk through `TetreeConnectivity.CID_TYPE_TO_PARENTTYPE`.

Do not describe types with S0-S5 vertex sets.

Per-type interior ordering, from the `Tet` javadoc:

| Type | Ordering |
|------|----------|
| t0 | x >= z >= y |
| t1 | x >= y >= z |
| t2 | y >= x >= z |
| t3 | y >= z >= x |
| t4 | z >= y >= x |
| t5 | z >= x >= y |

### Key widths

`TetreeKey.create(level, lowBits, highBits)` returns a `CompactTetreeKey` for levels 0 to 10 and an `ExtendedTetreeKey`
for levels 11 to 21. Both use 6 bits per level (3 coordinate bits and 3 type bits), with the shallowest level in the most
significant bits and the leaf in bits 0 to 5.

- `CompactTetreeKey` stores the key in one 64-bit long. Level 10 uses 60 bits, so 4 bits are unused.
- `ExtendedTetreeKey` stores the key in two longs. The 21 levels use 126 bits: the low long holds bits 0 to 63 and the
  high long holds bits 64 to 125. Every level uses the same 6-bit layout, with no special packing at level 21.

Both classes are in `lucien/src/main/java/com/hellblazer/luciferase/lucien/tetree/`.

### 12-DOP containment

`Tet` has three tests over the six slab directions (the three axes and the three differences):

- `contains12DOP(float px, float py, float pz)` tests a point. It is exact. About 11 operations.
- `intersects12DOP(float exMin, float eyMin, float ezMin, float exMax, float eyMax, float ezMax)` tests an
  axis-aligned box. It is exact. About 21 operations.
- `mayIntersectTet12DOP(Tet other)` tests tet against tet. It is conservative: it never misses an intersection, but it
  can report an intersection between disjoint tets. About 18 operations.

The operation counts are hand counts (comparisons plus difference subtractions), recounted from `Tet.java` on
2026-12-16. `Tet` also has a package-private, allocation-free `intersects12DOPStatic` helper that the Tetree range
query uses. The argument for exactness and a counterexample for the tet-vs-tet test are in
[12DOP_SLAB_RANGES.md](12DOP_SLAB_RANGES.md). Timing figures for these methods are in
[PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md).

## Prism

`Prism` uses a composite `PrismKey` built from `Triangle` (horizontal) and `Line` (vertical) indices. Its
constructors are `Prism(EntityIDGenerator, float worldSize, int maxLevel)` and
`Prism(EntityIDGenerator, float worldSize, int maxLevel, PrismSubdivisionStrategy)`, where `worldSize` is the size of
the world cube. Prism accepts points in the full cube `[0, worldSize)` on each axis. Prism-specific helpers are `PrismGeometry`, `PrismRayIntersector`, `PrismNeighborFinder`,
`PrismCollisionDetector` and `PrismSubdivisionStrategy`.

## PyramidIndex

`PyramidIndex` (`pyramid/`, 10 files) is the hybrid index that joins hexahedral and tetrahedral partitions
(RDR-010). `PyramidKey` is a 128-bit key (two `long` values). `Pyramid` is the element type;
`PyramidNeighborDetector` finds pyramid and tet neighbours; `PyramidKeyCodec` and `PyramidContainment`
handle encoding and containment. Only the shallow pyramid-tet boundary is used by live locate and insert.
Deep tet cross-shape topology is infrastructure only (RDR-012 D2). The design is in RDR-010 and RDR-012.

`enclosing(Spatial)` answers by cube: the node is the finest occupied one, of those a point at the centre of the
volume's bounding box is filed in, whose cube holds the box, so an empty cell sends the search coarser. The pyramid or
tetrahedron that key names need not hold the box, because the two root pyramids cover two thirds of the domain and the
rest is filed by cube.

## Entity Management

`EntityManager` (in `entity/`) owns entity lifecycle: storage by ID, positions and bounds, multi-location
spanning, and ID generation. The 16 `entity/` files include:

- Types: `Entity`, `EntityBounds`, `EntityData`, `EntityDistance`, `EntityDynamics`, `EntitySpanningPolicy`
- Identity: `EntityID`, `LongEntityID`, `UUIDEntityID`, `EntityIDGenerator`, `SequentialLongIDGenerator`, `UUIDGenerator`
- Lifecycle: `EntityManager`, `EntityLifecycleManager`, `EntityLifecycleHost`, `EntityLifecycleGeometry`

## Dynamic Scene Occlusion Culling (DSOC)

DSOC is integrated at the `AbstractSpatialIndex` level. The occlusion state is held by
`occlusion/DsocController`, created lazily by `enableDSOC`. Relevant public methods on `AbstractSpatialIndex`:

- `enableDSOC(DSOCConfiguration config)` and `enableDSOC(DSOCConfiguration config, int bufferWidth, int bufferHeight)`
- `updateCamera(float[] viewMatrix, float[] projectionMatrix, Point3f cameraPosition)`
- `long nextFrame()`
- `frustumCullVisible(Frustum3D frustum, Point3f cameraPosition)`

`DSOCConfiguration` has static factories `defaultConfig()`, `highPerformance()`, `highQuality()`,
`staticScene()` and `dynamicScene()`. The occlusion package also holds `HierarchicalZBuffer`,
`HierarchicalOcclusionCuller`, `VisibilityStateManager`, and the temporal bounding volume strategies
(`TBVStrategy`, `AdaptiveTBVStrategy`, `FixedDurationTBVStrategy`). The DSOC API reference is
[DSOC_API.md](DSOC_API.md).

### Temporal bounding volumes (TBVs)

`VisibilityStateManager.createTBV` creates a `TemporalBoundingVolume` when an entity becomes hidden
(`VISIBLE` to `HIDDEN_WITH_TBV`). It does so when the entity's speed is at or above `getVelocityThreshold()`, or when
`isAlwaysCreateTbv()` is set. A TBV holds the entity's original bounds, its velocity, its creation frame and a validity
duration from the TBV strategy. Its expanded bounds are the original bounds grown on each axis by the absolute value of
`velocity * validityDuration` plus an expansion factor. The bounds are linear extrapolations, so acceleration is not used.

A TBV is valid for `validityDuration` frames. Its quality falls linearly from 1.0 to 0.0 over that time. While the
entity is hidden behind a valid TBV, `DsocController.tryDeferUpdate` defers its relocation. When quality drops below
`getTbvRefreshThreshold()`, the controller creates a new TBV. `VisibilityStateManager.pruneExpiredTBVs` removes
expired ones.

## Forest

The `forest/` package (22 files) coordinates several spatial indexes. The main types are `Forest` (addTree,
findKNearestNeighbors), `TreeMetadata`, `TreeNode`, `ForestConfig`, `GridForest` (with
`createOctreeGrid(EntityIDGenerator, Point3f origin, Vector3f totalSize, int gridX, int gridY, int gridZ)`),
`AdaptiveForest`, `HierarchicalForest`, `DynamicForestManager` (with `enableAutoManagement(long intervalMs)`),
`ForestEntityManager` and `ForestSpatialQueries`.

The `forest/ghost/` package (12 files) holds element-level ghost support: `GhostLayer`, `GhostElement`,
`GhostType`, `GhostBoundaryDetector`, `GhostCoordinator`, `DistributedGhostManager`, `GhostExchange`,
`GhostChannel` and `ContentSerializer`. The gRPC implementations of `GhostChannel`
are in `lucien-distributed`, not here.

## Balancing

The `balancing/` package (32 files) provides `TreeBalancer`, `TreeBalancingStrategy`,
`DefaultBalancingStrategy`, `ShapeWeightProvider`, `ShapeWeightPartitioner` and `TwoOneBalanceChecker`.
The `balancing/fault/` subpackage (39 files) provides failure detection, `FaultTolerantDistributedForest`, and the
partition recovery classes. Those classes do not restore partition state. `recover()` returns a failed result unless
`enableSimulatedRecovery()` is called, and the simulated walk only stands in for the work. See
[FAULT_TOLERANCE.md](FAULT_TOLERANCE.md). The gRPC balance exchange (`GrpcBalanceExchange`) is in `lucien-distributed`.

Which indexes balance: `Octree` uses `OctreeBalancer` and `Tetree` uses `TetreeBalancer`. `PyramidIndex` uses the
default balancer that `AbstractSpatialIndex` provides. `SFCArrayIndex` and `Prism` return `NoOpTreeBalancer`, so their
balancing calls do nothing. See [TREE_BALANCING_API.md](TREE_BALANCING_API.md).

## Collision

The `collision/` package (19 files) provides `CollisionSystem`, `CollisionEngine`, `CollisionDetector`, and
shape types such as `SphereShape`, `BoxShape`, `CapsuleShape`, `MeshShape`, `HeightmapShape` and
`ConvexHullShape`. The subpackages hold continuous collision detection (`ccd/`, 4 files), rigid-body physics
(`physics/`, 4 files) and constraints (`physics/constraints/`, 3 files).

## Cache

`cache/` (5 files) holds `KNNCache` and `KNNQueryKey`, used by k-nearest-neighbour queries. Cache behaviour
and its measured effect are documented in [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md).

## Related modules

- `lucien-distributed`: gRPC balancing and ghost transport (12 main files). Depends on `lucien`.
- `common`: optimised collections, `com.hellblazer.luciferase.geometry.MortonCurve`, which `lucien` imports, and the headless coordinate kernel `geometry/rd/RDGCoordinates` (moved here from the former `geometry` module). `lucien` depends on `common` and does not use `RDGCoordinates`.

## Testing

`lucien/src/test/java` has 528 `.java` files (counted 2026-12-16). The `src/test/java/com/hellblazer/luciferase/lucien/benchmark/`
directory holds 12 `.java` files directly and 20 in its tree, including `baseline/` and `simd/` (counted 2026-12-16).
Across the whole test tree, 24 files have `Benchmark` in their names (counted 2026-12-16).

## References

- [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md): all performance figures, with source and date
- [ARCHITECTURE_SUMMARY.md](ARCHITECTURE_SUMMARY.md): class inventory
- [TETREE_IMPLEMENTATION_GUIDE.md](TETREE_IMPLEMENTATION_GUIDE.md): Tetree details
- RDR-010 (pyramid index) and RDR-012 (deep tet scope) under `docs/rdr/`
