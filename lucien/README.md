# Lucien Module

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

Spatial indexing for Luciferase: Octree, Tetree, Prism, SFCArrayIndex and PyramidIndex, with collision
detection, tree balancing, forests, ghost layers and occlusion culling.

## Overview

Lucien provides five spatial index types behind one generic base class, `AbstractSpatialIndex<Key, ID, Content>`.
Each index uses its own key type (`MortonKey`, `TetreeKey`, `PrismKey`, `PyramidKey`). The key type is part of the
generic signature, so indexes with incompatible keys cannot be mixed by accident.

Counts are from `lucien/src/main/java` on 2026-12-16: 299 `.java` files in 28 packages (288 after 11 unreferenced classes were removed, Luciferase-8znoq.27; 289 after Luciferase-bhofo added TetLatticeStar). See
[doc/LUCIEN_ARCHITECTURE.md](doc/LUCIEN_ARCHITECTURE.md) for the full layout.

## Index types

- Octree: Morton-key cubic subdivision. Use it for general 3D data and for range queries.
- Tetree: tetrahedral subdivision with `TetreeKey`. All coordinates must be positive.
  Tet type numbering follows t8code (RDR-010).
- Prism: anisotropic triangle-and-line subdivision with `PrismKey`, for height-stratified data.
  Constructor: `Prism(idGenerator, worldSize, maxLevel)`.
- SFCArrayIndex: flat array sorted by Morton key. Suited to high insertion rates and range-heavy loads.
- PyramidIndex: pyramid and tet hybrid with `PyramidKey` (RDR-010). The live path is the shallow
  pyramid-tet boundary.

`SpatialIndexFactory.createForWorkload(WorkloadType)` picks Octree or SFCArrayIndex from a workload type.

## Package structure

```
com.hellblazer.luciferase.lucien/
├── (root)          38 classes   AbstractSpatialIndex, SpatialIndex, SpatialIndexFactory, bulk operations
├── balancing/      32 classes   tree balancing; fault/ has 39 more (failure detection; partition recovery is simulated only, see doc/FAULT_TOLERANCE.md)
├── cache/           5 classes   KNN cache and k-NN searcher
├── collision/      19 classes   CollisionSystem and shapes; ccd/ (4), physics/ (4), physics/constraints/ (3)
├── cull/            3 classes   frustum culling
├── debug/           4 classes   per-index debuggers
├── entity/         16 classes   entities, IDs, EntityManager
├── forest/         20 classes   multi-tree coordination; ghost/ has 12 more
├── geometry/        1 class     AABBIntersector
├── internal/        4 classes   pools and helpers
├── migration/       1 class     index type conversion
├── neighbor/        3 classes   neighbour detection
├── occlusion/      13 classes   DSOC (doc/DSOC_CURRENT_STATUS.md has the measured status)
├── octree/          5 classes   Octree, MortonKey; internal/ has 1 more
├── prism/           9 classes   Prism and its helpers
├── profiler/        1 class     profiling
├── pyramid/        10 classes   PyramidIndex, PyramidKey, Pyramid
├── sfc/             5 classes   SFCArrayIndex and LITMAX/BIGMIN helpers
├── simd/            1 class     SIMD Morton encoding
├── tetree/         29 classes   Tetree, Tet, TetreeKey; internal/ has 1 more
└── visitor/         6 classes   tree traversal visitors
```

## Usage

Create an index, insert an entity, and query it. The entity ID is a `LongEntityID`, and the content type is
`String` in this example.

```java
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import javax.vecmath.Point3f;

var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 20);

var id = new LongEntityID(1);
octree.insert(id, new Point3f(10, 20, 30), (byte) 10, "entity data");

var neighbors = octree.kNearestNeighbors(new Point3f(10, 20, 30), 5, 1000.0f);
```

Range query over a cube (`Spatial.Cube` is a record with origin and extent):

```java
var nodes = octree.boundedBy(new Spatial.Cube(0, 0, 0, 500));
```

`Tetree` and `SFCArrayIndex` use the same constructor and `insert` shape. `Tetree` requires positive coordinates.

## Performance

Performance figures are kept in one place: [doc/PERFORMANCE_METRICS_MASTER.md](doc/PERFORMANCE_METRICS_MASTER.md).
Each figure there names its source benchmark and date.

## Thread safety

The node map is a `ConcurrentNavigableMap` (a `ConcurrentSkipListMap`). The per-node entity lists in
`SpatialNodeImpl` use `CopyOnWriteArrayList`. `FineGrainedLockingStrategy` provides finer-grained locking. The details of each
operation are in the class javadoc.

## Dependencies

From `lucien/pom.xml`:

- `common`: optimised collections and geometry helpers. It also brings in `javax.vecmath`.
- `slf4j-api`
- Test scope: `logback-classic`, `junit-jupiter`, `mockito-core`, `assertj-core`, JMH, Jackson

`lucien-distributed` depends on this module and adds the gRPC transport.

## Testing

```bash
# All lucien tests
mvn test -pl lucien

# One test class
mvn test -pl lucien -Dtest=OctreeTest

# Benchmark profile (see lucien/pom.xml for the profile definitions)
mvn test -pl lucien -Pperformance
```

`lucien/src/test/java` has 528 `.java` files (counted 2026-12-16).

## Documentation

- [Architecture](doc/LUCIEN_ARCHITECTURE.md)
- [Performance metrics](doc/PERFORMANCE_METRICS_MASTER.md)
- [Documentation index](doc/README.md)

## License

AGPL-3.0. See [LICENSE](../LICENSE).
