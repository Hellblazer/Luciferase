# Lucien API Documentation Index

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Project Maintainers

This page lists the lucien API documents, says what each covers, and suggests a reading order. It does not describe the
APIs itself. Each linked document is the reference for its own API.

## Start here

1. [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md): insert, lookup, update, remove on `SpatialIndex` and
   `AbstractSpatialIndex`.
2. [ENTITY_MANAGEMENT_API.md](ENTITY_MANAGEMENT_API.md): `EntityManager`, entity IDs, and entity lifecycle.
3. [K_NEAREST_NEIGHBORS_API.md](K_NEAREST_NEIGHBORS_API.md): proximity queries.
4. [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md): several trees coordinated as a forest.

## Documents by area

### Foundation

| Document | Covers | Main types |
| -------- | ------ | ---------- |
| [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md) | Basic spatial operations | `SpatialIndex`, `AbstractSpatialIndex`, `Octree` |
| [ENTITY_MANAGEMENT_API.md](ENTITY_MANAGEMENT_API.md) | Entity lifecycle | `EntityManager`, `EntityBounds`, ID generators |
| [BULK_OPERATIONS_API.md](BULK_OPERATIONS_API.md) | Batch insert and update | `BulkOperationProcessor`, `BulkOperationConfig` |
| [PRISM_API.md](PRISM_API.md) | Anisotropic indexing | `Prism`, `PrismKey` |

### Queries

| Document | Covers | Main types |
| -------- | ------ | ---------- |
| [K_NEAREST_NEIGHBORS_API.md](K_NEAREST_NEIGHBORS_API.md) | k-NN and radius queries | `AbstractSpatialIndex.kNearestNeighbors` |
| [RAY_INTERSECTION_API.md](RAY_INTERSECTION_API.md) | Ray casting | `Ray3D`, `SpatialIndex.RayIntersection` |
| [PLANE_INTERSECTION_API.md](PLANE_INTERSECTION_API.md) | Plane queries | `Plane3D`, `PlaneIntersection` |
| [FRUSTUM_CULLING_API.md](FRUSTUM_CULLING_API.md) | View frustum visibility | `Frustum3D`, `Culler` |

### Advanced

| Document | Covers | Main types |
| -------- | ------ | ---------- |
| [COLLISION_DETECTION_API.md](COLLISION_DETECTION_API.md) | Collision broad and narrow phase | `CollisionSystem`, shape classes |
| [LOCKFREE_OPERATIONS_API.md](LOCKFREE_OPERATIONS_API.md) | Concurrent update paths | See the document |
| [TREE_TRAVERSAL_API.md](TREE_TRAVERSAL_API.md) | Visitor traversal | `TreeVisitor`, `AbstractTreeVisitor` |
| [TREE_BALANCING_API.md](TREE_BALANCING_API.md) | Balancing strategies | `TreeBalancer`, `TreeBalancingStrategy` |
| [GHOST_API.md](GHOST_API.md) | Ghost layer for distributed trees | `GhostLayer`, `GhostCoordinator`, `GhostBoundaryDetector` |
| [NEIGHBOR_DETECTION_API.md](NEIGHBOR_DETECTION_API.md) | Topological neighbors | `NeighborDetector` and implementations |
| [DSOC_API.md](DSOC_API.md) | Occlusion culling | `DsocController`, `HierarchicalZBuffer` |

### Forest

| Document | Covers | Main types |
| -------- | ------ | ---------- |
| [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md) | Multi-tree coordination | `Forest`, `GridForest`, `AdaptiveForest`, `HierarchicalForest`, `DynamicForestManager` |

## Choosing an index type

- `Octree` (package `octree`) is the cubic index and the one used in the examples of
  [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md).
- `Tetree` (package `tetree`) is the tetrahedral index. See
  [TETREE_IMPLEMENTATION_GUIDE.md](TETREE_IMPLEMENTATION_GUIDE.md) and
  [BEY_TETRAHEDRAL_SUBDIVISION.md](BEY_TETRAHEDRAL_SUBDIVISION.md).
- `Prism` (package `prism`) suits data that is fine horizontally and coarse vertically. See [PRISM_API.md](PRISM_API.md).
- `Forest` types (package `forest`) hold several trees. See [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md).

Measured performance differences between these types are in
[PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md), with their own dates. This index does not repeat them.

## Code example

The example below uses signatures that exist in the code at HEAD (checked 2026-12-16): the `Octree` constructor
`Octree(EntityIDGenerator<ID>, int maxEntitiesPerNode, byte maxDepth)`, `insert(Point3f, byte, Content)`, and
`kNearestNeighbors(Point3f, int, float)`.

```java
EntityIDGenerator<LongEntityID> idGen = new SequentialLongIDGenerator();
Octree<LongEntityID, GameObject> index = new Octree<>(idGen, 10, (byte) 20);

LongEntityID id = index.insert(new Point3f(1f, 2f, 3f), (byte) 5, gameObject);
List<LongEntityID> nearest = index.kNearestNeighbors(new Point3f(1f, 2f, 3f), 10, 50f);
```

## Support

- [LUCIEN_ARCHITECTURE.md](LUCIEN_ARCHITECTURE.md): architecture guide
- [ARCHITECTURE_SUMMARY.md](ARCHITECTURE_SUMMARY.md): package and class map
- [SPATIAL_INDEX_PERFORMANCE_GUIDE.md](SPATIAL_INDEX_PERFORMANCE_GUIDE.md): tuning
- [SPATIAL_INDEX_PERFORMANCE_COMPARISON.md](SPATIAL_INDEX_PERFORMANCE_COMPARISON.md): comparison of index types
- [LAZY_EVALUATION_USAGE_GUIDE.md](LAZY_EVALUATION_USAGE_GUIDE.md): lazy range evaluation
- [TM_INDEX_LIMITATIONS_AND_SOLUTIONS.md](TM_INDEX_LIMITATIONS_AND_SOLUTIONS.md): known limits of the Tetree index key
- [PROJECT_STATUS.md](PROJECT_STATUS.md): project status
- [DSOC_PERFORMANCE_TESTING_GUIDE.md](DSOC_PERFORMANCE_TESTING_GUIDE.md): DSOC performance tests
