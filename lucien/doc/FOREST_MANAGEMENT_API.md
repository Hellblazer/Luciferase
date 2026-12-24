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

`AdaptiveForest` subdivides a tree when it grows past a threshold, and merges trees that become small (below). It decides from per-tree density counts that are updated only by `trackEntityInsertion`, `trackEntityRemoval` and `trackEntityMovement`. Nothing in the main code calls those for entities added through a `ForestEntityManager`, so a caller that wants adaptation has to call them itself. The thresholds are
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

The three-argument constructor assigns a random forest ID. The four-argument form takes the forest ID as a `String`,
and a five-argument form also takes the seed of the `K_MEANS` strategy (default 42). A k-means split depends only on the
entity positions and that seed.

A split or a merge moves every entity the source index holds, whether or not it was tracked, with its content, position,
bounds, level and collision shape; `ForestEntityManager` follows the move. A move that DSOC has deferred is applied
first. Velocity history (dynamics) is not carried.

Nothing locks the forest during a split or a merge. An entity added to, removed from or updated in a tree while that
tree is being split or merged can be lost, can come back, or can have the update undone. The splits and merges run on a
thread of the forest's own, and its periodic analysis runs there every ten seconds, so a caller that uses the forest
from one thread is exposed too while automatic subdivision or merging is on.

`ForestEntityManager.insert` and `updatePosition` never put an entity into a split tree, except while that tree is being split: they go to the leaf below it
whose bounds contain the position, or failing that the nearest. When a tree is removed, the manager forgets the entities
it still had in it.

A child tree, or the new tree of a pairwise merge, gets an index of the source's kind (`Octree`, `Tetree`, `SFCArrayIndex`, `PyramidIndex` or
`Prism`; the tetrahedra of a cube are `Tetree`s) with these settings of the source:

- node capacity, maximum depth and spanning policy
- the subdivision strategy (a copy; not carried to the `Tetree`s of another kind of index, whose keys differ)
- bulk operation, locking, parallel operation and tree builder configurations (copies)
- the balancing strategy (the same object, since it has no copy) and whether balancing is automatic
- ghost type and ghost creation algorithm
- the DSOC configuration and buffer size, when DSOC is on
- the clock (a clock set on the forest takes precedence)

What an index holds or is wired to stays with the source: ghost elements, the distributed ghost manager and element
owners (bound to a channel, a tree ID and keys of the source), change listeners, a bulk load in progress, and the
camera, frames and statistics of DSOC.

A tree whose index is not one of those classes itself, a subclass included, is not split, by any strategy:
`checkAndAdapt()` throws, and the background checks log it once. Two trees are merged pairwise only when their indexes
are of one
kind, agree on the settings above other than the clock (and, for `Prism`, on world size) and hold no entity ID in
common; any other pair is left alone and logged once. A balancing strategy of a class outside this project agrees only
with one that `equals` it.

The children of a split merge only as a complete set, back into the tree they were split from, which keeps its ID,
index, bounds and settings and is a leaf again. The set merges when every child the split made is still there and is a
leaf, and the entities it holds, N, are under `minEntitiesPerTree`, at most `maxEntitiesPerTree / 2`, and under a tenth
of `densityThreshold` per unit of the parent's volume. A set that holds one entity ID in two of its children is not
merged, reported once. Listeners get one `TreesMerged` event that names the parent as
`mergedId` and the whole set as `sourceIds`. A merge that fails leaves the children as they were and the parent split.

Trees that are not children of a split can merge two at a time, and this is the only pairwise merge. The new tree takes
the box around the two, and keeps it as its `CubicBounds` when both trees had `CubicBounds`. The two are not merged when
that box holds space of a third tree that neither covers, as for two diagonal octants, or when either has
`TetrahedralBounds`. Merging runs in the periodic density analysis. See
[TETRAHEDRAL_HIERARCHICAL_FOREST.md](TETRAHEDRAL_HIERARCHICAL_FOREST.md#merging).

Runtime controls: `setAdaptationEnabled(boolean)`, `checkAndAdapt()`, `whenAdaptationQuiescent()`,
`getSubdivisionCount()`, `getMergeCount()`, `getAdaptationStatistics()`, `getLeaves()`, `getTreesAtLevel(int)`,
`shutdown()`.

Adaptation runs on a thread of the forest's own, so `checkAndAdapt()` returns before the trees are split. One call
splits the trees that are over `1.5 * maxEntitiesPerTree` when it is made, and none of the children it creates; a
crowded child is split by the next call. `whenAdaptationQuiescent()` returns a `CompletableFuture` that completes when
no adaptation is queued or running, and the tree structure is safe to read then:

```java
forest.checkAndAdapt();
forest.whenAdaptationQuiescent().join();
```

The `TETRAHEDRAL` strategy splits only a cube that is a Tetree grid cell. `addTree` throws for `initialBounds` that
are not one, so `DynamicForestManager.addTree` throws for such bounds too, and `checkAndAdapt()` throws for a tree it
finds it cannot split. See
[TETRAHEDRAL_HIERARCHICAL_FOREST.md](TETRAHEDRAL_HIERARCHICAL_FOREST.md).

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
