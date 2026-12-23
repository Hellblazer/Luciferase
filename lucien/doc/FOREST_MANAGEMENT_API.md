# Forest management API

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

A forest is a set of spatial index trees, each with metadata, managed as one unit. The classes are in
`com.hellblazer.luciferase.lucien.forest`. Each tree is an `AbstractSpatialIndex` (Octree, Tetree, Prism or Pyramid).

## Forest classes

| Class | Purpose |
| ----- | ------- |
| `Forest<Key, ID, Content>` | Holds trees, routes queries, tracks neighbor relationships |
| `GridForest` | Trees laid out on a regular grid; factories `createOctreeGrid` and `createTetreeGrid` |
| `AdaptiveForest` | Subdivides and merges trees on entity count, density and volume |
| `HierarchicalForest` | Trees grouped into levels by distance from a viewer |
| `ForestEntityManager` | Entity lifecycle across the trees of one `Forest` |
| `DynamicForestManager` | Splits and merges trees, with pluggable split and merge strategies |
| `ForestLoadBalancer` | Identifies overloaded and underloaded trees and plans migrations |
| `TreeConnectivityManager` | Records connections between trees and finds connected components |

## Forest

```java
var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
String treeId = forest.addTree(octree, metadata);   // returns the tree ID
TreeNode<MortonKey, LongEntityID, String> node = forest.getTree(treeId);
List<LongEntityID> near = forest.findKNearestNeighbors(point, 10);
List<LongEntityID> inRegion = forest.findEntitiesInRegion(region);
Stream<TreeNode<MortonKey, LongEntityID, String>> hits = forest.routeQuery(queryBounds);
```

`Forest` has a no-argument constructor and a `ForestConfig` constructor. `addTree` has two forms: one takes a
`TreeMetadata`, the other only the index. `refine(Key)` refines a tree at a key. `getAllTrees()` returns every
`TreeNode`. `getTreeCount()` and `getTotalEntityCount()` return counts.

Entities are not inserted into a `Forest` directly. Use a `ForestEntityManager`.

## Entity management

```java
var manager = new ForestEntityManager<MortonKey, LongEntityID, String>(forest, idGenerator);
String treeId = manager.insert(entityId, content, position, bounds);
manager.updatePosition(entityId, newPosition);
manager.remove(entityId);
```

Constructors:

- `ForestEntityManager(Forest, EntityIDGenerator<ID>)`
- `ForestEntityManager(Forest, EntityIDGenerator<ID>, ForestEntityManager.TreeAssignmentStrategy)`. The strategy can also
  be set later with `setAssignmentStrategy`.

`insert` takes the entity ID, the content, the position and the `EntityBounds`, and returns the ID of the tree that
received the entity. Lookups: `getEntityLocation`, `getEntityPosition`, `getEntityContent`, `getEntitiesInTree`,
`getEntityDistribution`, `containsEntity`, `getAllEntityIds`, `getEntityCount`.

## Adaptive forest

`AdaptiveForest` subdivides a tree when it grows past a threshold, and merges trees that become small. It decides from per-tree density counts that are updated only by `trackEntityInsertion`, `trackEntityRemoval` and `trackEntityMovement`. Nothing in the main code calls those for entities added through a `ForestEntityManager`, so a caller that wants adaptation has to call them itself. The thresholds are
set on an `AdaptiveForest.AdaptationConfig`, which has a `builder()`:

```java
var adaptation = AdaptiveForest.AdaptationConfig.builder()
    .maxEntitiesPerTree(10_000)
    .minEntitiesPerTree(100)
    .densityThreshold(0.5f)
    .enableAutoSubdivision(true)
    .enableAutoMerging(true)
    .build();

var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(
    ForestConfig.defaultConfig(), adaptation, idGenerator);
forest.setClock(clock);
```

The three-argument constructor assigns a random forest ID. The four-argument form takes the forest ID as a `String`.

Runtime controls: `setAdaptationEnabled(boolean)`, `checkAndAdapt()`, `getSubdivisionCount()`, `getMergeCount()`,
`getAdaptationStatistics()`, `getLeaves()`, `getTreesAtLevel(int)`, `shutdown()`.

`createForestGhostLayers()` builds ghost layers for the forest's trees. See [GHOST_API.md](GHOST_API.md).

## Hierarchical forest

`HierarchicalForest` places trees in levels, and moves them between levels as the viewer moves. Its configuration is
`HierarchicalForest.HierarchyConfig`, with a `builder()` that has `maxLevels(int)` and `levelDistances(float...)`.

```java
var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(
    ForestConfig.defaultConfig(), hierarchyConfig, idGenerator);

forest.updateViewerPosition(new Point3f(100, 100, 100));
forest.insertAtLevel(entityId, content, position, preferredLevel, metadata);
List<LongEntityID> near = forest.hierarchicalKNN(queryPoint, 10);
List<LongEntityID> within = forest.hierarchicalQuery(queryPoint, radius, mode);
int level = forest.getEntityLevel(entityId);
```

`hierarchicalQuery` takes a `QueryMode` argument.

## Grid forest

```java
GridForest<MortonKey, LongEntityID, String> grid = GridForest.createOctreeGrid(
    idGenerator, origin, totalSize, gridX, gridY, gridZ);
TreeNode<MortonKey, LongEntityID, String> cell = grid.getTreeAt(x, y, z);
```

`createTetreeGrid` has the same parameters and returns a grid over `TetreeKey`. Grid coordinates are read with
`getGridCoordinates`, `getCellSize`, `getOrigin` and `getTreeType`.

## Dynamic management

`DynamicForestManager` splits trees that hold too many entities and merges groups of small trees.

- `checkAndSplitTrees()` and `checkAndMergeTrees()` run one pass and return the number of trees changed.
- `splitTree(TreeNode)` and `mergeTrees(MergeGroup)` run one operation.
- `enableAutoManagement(long intervalMs)` runs the checks on a schedule. `disableAutoManagement()` stops them.
- `setSplitStrategy` and `setMergeStrategy` replace the default strategies. The built-in split strategy is
  `EntityCountSplitStrategy`; the built-in merge strategy is `UnderutilizedMergeStrategy`.
- `getOperationStatistics()` reports the recorded splits and merges.

`ForestLoadBalancer` finds trees to rebalance and plans moves between them.

- `LoadBalancingStrategy` values: `ENTITY_COUNT`, `QUERY_RATE`, `MEMORY_USAGE`, `COMPOSITE`.
- Thresholds: `setOverloadThreshold`, `setUnderloadThreshold`, `setTargetLoadRatio`, `setMinEntitiesForMigration`,
  `setMaxMigrationBatchSize`. Set the strategy with `setStrategy`.
- Steps: `collectMetrics()`, then `identifyOverloadedTrees()` and `identifyUnderloadedTrees()`, then
  `createMigrationPlans()`, then `executeMigration(...)`.
- Query load is recorded with `recordQuery`. `getMetrics()` returns per-tree `TreeLoadMetrics`.

## Queries, moves and locks

An entity goes from one tree to another in five places: a split or merge of an `AdaptiveForest`, a split, merge or tree
removal by `DynamicForestManager`, a migration by `ForestEntityManager.updatePosition`, a migration by
`ForestLoadBalancer.executeMigration` and a change of level in a `HierarchicalForest`. Each takes the entity out of one
index and puts it in the other inside the forest's `MoveGate`, with its content, box, collision shape and dynamics, and
every query of `Forest`, `ForestSpatialQueries` and `HierarchicalForest` waits out the move in progress. `routeQuery`
returns trees, not entities, and takes no lock.

A query takes the gate and then one index's read lock at a time. A move takes the gate and both indices' write locks,
and gives all of them up and starts again when one is not free in time, so no cycle of waiting threads can pass through
it. A traversal visitor runs under its index's read lock. It may query the forest. It may not change any tree of the
forest (insert, remove, update, split, merge or migrate), and may not call a `ForestEntityManager`; a move out of or into
the tree it is visiting is refused with an `IllegalStateException`, and the other changes would not return.

## Connectivity

`TreeConnectivityManager` records how trees touch each other.

```java
connectivity.addConnection(tree1Id, tree2Id, connectivityType, ...);
TreeConnection c = connectivity.getConnection(tree1Id, tree2Id);
List<TreeConnection> faces = connectivity.getConnectionsByType(treeId, connectivityType);
List<Set<String>> components = connectivity.findConnectedComponents();
```

Other methods: `areNeighbors`, `findTreesWithinDistance`, `findShortestPath`, `findSharedBoundary`, `getSharedBoundary`,
`removeConnection`, `removeAllConnections`. `addConnection` has more parameters than shown; check the signature in
`TreeConnectivityManager.java` before calling it.

## Configuration

`ForestConfig` is built with `ForestConfig.builder()`:

- `withOverlappingTrees(boolean)`
- `withPartitionStrategy(PartitionStrategy)`. Values: `GRID`, `KD_TREE`, `BSP_TREE`, `HILBERT_CURVE`, `CUSTOM`.
- `build()`

`ForestConfig.defaultConfig()` returns the default.

`TreeMetadata.TreeType` has four values: `OCTREE`, `TETREE`, `PRISM`, `PYRAMID`.

## Tests

Forest tests are under `lucien/src/test/java/com/hellblazer/luciferase/lucien/forest/`. See
[FOREST_TEST_COVERAGE.md](FOREST_TEST_COVERAGE.md).

## See also

- [GHOST_API.md](GHOST_API.md)
- [TREE_BALANCING_API.md](TREE_BALANCING_API.md)
- [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md)
