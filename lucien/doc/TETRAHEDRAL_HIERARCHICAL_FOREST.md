# Tetrahedral Hierarchical Forest

**Last Updated**: 2026-12-25
**Status**: Active
**Owner**: Project Maintainers

## Overview

`AdaptiveForest` (lucien/src/main/java/com/hellblazer/luciferase/lucien/forest/AdaptiveForest.java) can split a tree in two ways. A box splits into six tetrahedra. A tetrahedral region splits into eight Bey children. Each split records the parent-child links, so the forest holds a subdivision hierarchy that can be walked. Each split also emits a `ForestEvent`, which a listener can use to assign servers. The design was written for epic Luciferase-dlm7 (2026-02-12).

The hierarchy is a spatial partition. Each child covers a part of its parent's region at the same geometry, and no child is a simplified copy of the parent.

## Bounds

`TreeBounds` (forest/TreeBounds.java) is a sealed interface with two records:

- `CubicBounds(EntityBounds bounds)` wraps an axis-aligned box.
- `TetrahedralBounds(v0, v1, v2, v3, domain)` holds a tetrahedron by its four vertices, as doubles, and the box it was cut from.

Both implement `containsPoint(float x, float y, float z)`, `toAABB()` and `volume()`. `toAABB()` gives the box used for ghost-layer broad-phase tests. `TetrahedralBounds.centroid()` is the average of the four vertices, not the cube-centre formula.

### The six tetrahedra of a box

A cube is tiled by six Kuhn tetrahedra, one for each order of the three coordinates. The affine map from the unit cube onto any axis-aligned box carries them to six tetrahedra that tile the box, and midpoint subdivision survives the map. `TetrahedralBounds.ofBox(box)` returns the six in the order of the tetrahedron types 0 to 5; a box does not have to be a cell of the tetrahedral grid, and its coordinates may be negative. On a grid cell the six are that cell's `Tet`s, and `subdivide()` returns the cell's Bey children.

The vertices run from the low corner to the high one, so `v0 <= v1 <= v2 <= v3` in every coordinate.

### Containment

`containsPoint` asks whether the point is in the sub-box from `v0` to `v3`, then whether its coordinates, each as a share of the sub-box's extent on that axis, are in the order of the tetrahedron's three steps. That works because a Bey child of one of the six is again one of the six of an octant. It partitions: each point of the closed box is held by exactly one of the six, and each point of a tetrahedron by exactly one of its eight children. A point on a shared face, edge or vertex is decided as if it were moved by an infinitesimal step, the same for every tetrahedron of the box: towards increasing coordinates, except in a coordinate where it lies on the box's high face, and by far more in x than in y, and in y than in z. The constructor refuses four vertices that do not step up from `v0` to `v3` one axis at a time.

The answer is exact. The arithmetic is double when the point's differences from the sub-box's low corner and the sub-box's extents are exact in double, and `BigDecimal` when one is not, which takes two values more than 53 bits apart (1e-30 in a box that starts at -1048576). The limit is in `subdivide()`: a midpoint that needs more than 53 bits is rounded, after about 29 halvings of a box whose corners are of like size, or at once when they are very far apart. The tetrahedra of one level still partition the box, but a point next to a face may then be held by a child of the tetrahedron across it.

## Subdivision

`subdivideTetrahedral` (AdaptiveForest.java) pattern-matches on the tree's `TreeBounds`:

- `CubicBounds` goes to `subdivideTetrahedral`, which makes six children from `TetrahedralBounds.ofBox`. The box may be any axis-aligned box.
- `TetrahedralBounds` goes to the same method, which makes eight children from `TetrahedralBounds.subdivide()`.

Each entity goes to the child that holds its position. An entity whose position is outside the split region goes to the child with the nearest centroid; forest queries reach it, since they skip a tree by the extent of the positions written to it.

A tree with no `TreeBounds` is split into octants.

The box a split divides is the tree's `TreeBounds`, read when the forest splits it, so bounds set after `addTree` count. A tree made by a merge without `TreeBounds` has the box around its sources. A tree added without bounds has the default box, [0, 100] on each axis, while that box holds the positions of all its entities, and otherwise the cube at the low corner of those positions that contains them all.

A tetrahedron whose box is no wider than 1 on every axis, the width of a level 21 grid cell, is left unsplit.

A tree whose index the forest's `ForestIndexFactory` does not support is never split, by this or any other strategy. The default factory supports `Octree`, `Tetree`, `SFCArrayIndex`, `PyramidIndex` and `Prism` themselves, not subclasses. A box's tetrahedra are `Tetree`s (plain ones from the default factory) with the node capacity, depth, spanning policy and other settings of the box's index. See [Index factory](FOREST_MANAGEMENT_API.md#index-factory). `checkAndAdapt()` throws `IllegalStateException` after queuing the splits of the other trees. The check after an insertion and the periodic analysis log an error instead: once per tree, and again only if the reason changes or the tree stops being crowded and becomes so again. The tree stays unsplit.

A split tree is not split again while it has a child. `TreeNode.tryMarkSubdivided()` is a compare-and-set on an `AtomicBoolean`, and a split that loses the race returns without doing anything. A tree whose children have all been removed, or have merged back into it, is a leaf again and can be split again.

Starting from a box, the first split is box-to-tetrahedra. Every later split of a child is tetrahedral-to-Bey.

The tetrahedra of a box, and of a tetrahedron, have `Tetree`s for indexes. An entity handed down to a child keeps its content, position, level, box, collision shape and velocity history. The indexes take only non-negative coordinates.

## Hierarchy

`TreeNode` (forest/TreeNode.java) holds:

- `AtomicReference<String> parentTreeId`
- `CopyOnWriteArrayList<String> childTreeIds`
- `volatile int hierarchyLevel`, zero at the root
- `volatile TreeBounds treeBounds`
- `AtomicBoolean subdivided`

`AdaptiveForest` provides these queries:

- `getAncestors(String treeId)`: the chain from a tree up to its root
- `getDescendants(String treeId)`
- `getSubtree(String treeId)`: the tree and its descendants
- `getLeaves()`: trees with no children
- `getTreesAtLevel(int level)`: trees whose hierarchy level equals `level`
- `queryHierarchy(Predicate<TreeNode>)`
- `findLeavesUnder(String rootId)`

## Events

`ForestEvent` (forest/ForestEvent.java) is a sealed interface with five records: `TreeAdded`, `TreeRemoved`, `TreeSubdivided`, `TreesMerged` and `EntityMigrated`. `TreeSubdivided` carries the parent tree ID, the child tree IDs, the `AdaptiveForest.AdaptationConfig.SubdivisionStrategy` that made the children, and a `RegionShape`. The strategy is the one that ran: the axis that `ADAPTIVE` chose, and `OCTANT` for a `K_MEANS` split of fewer than eight entities.

Listeners implement `ForestEventListener` and register with `AdaptiveForest.addEventListener` or remove with `removeEventListener`. `ForestToTumblerBridge` (forest/ForestToTumblerBridge.java) is one such listener. The internal split and merge paths emit their own parented events, so a child tree gets one announcement, not two.

## Configuration

`AdaptiveForest.AdaptationConfig.builder()` sets the split thresholds, including `maxEntitiesPerTree`, `minTreeVolume` and `densityCheckInterval`, and the strategy through `subdivisionStrategy(...)`. The strategy enum `AdaptiveForest.AdaptationConfig.SubdivisionStrategy` has these values: `OCTANT`, `BINARY_X`, `BINARY_Y`, `BINARY_Z`, `ADAPTIVE`, `K_MEANS` and `TETRAHEDRAL`. `TETRAHEDRAL` uses the dispatch above.

## Usage

```java
var adaptation = AdaptiveForest.AdaptationConfig.builder()
    .subdivisionStrategy(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL)
    .maxEntitiesPerTree(100)
    // Merging is on by default: the children of a split merge back into it once they hold few enough between them
    .enableAutoMerging(true)
    .minTreeVolume(1000.0f)
    .build();

var forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), adaptation, idGenerator, "my-forest");

// any axis-aligned box will do
var cell = new CubicBounds(new EntityBounds(new Point3f(0, 0, 0), new Point3f(1024, 1024, 1024)));

var treeId = forest.addTree(new Octree<>(idGenerator),
                            TreeMetadata.builder()
                                        .name("RootRegion")
                                        .treeType(TreeMetadata.TreeType.OCTREE)
                                        .property("initialBounds", cell)
                                        .build());

forest.addEventListener(new ForestToTumblerBridge());
```

`ForestToTumblerBridge` also has a constructor that takes a `ToLongFunction<String>` weigher for tree IDs.

Give the tree its bounds as `initialBounds`. A split reads `treeBounds` to decide between the cubic and tetrahedral paths.

## Merging

Merging runs in the periodic density analysis, every ten seconds, when `enableAutoMerging` is on. An insertion does not start one.

### The children of a split

The children of a split merge only as a complete set, back into the tree they were split from: the six tetrahedra of a box into the box, the eight Bey children of a tetrahedron into the tetrahedron, the eight octants into their cube, and the same for the halves, k-means clusters and SFC, Prism and Pyramid children of the other strategies. No child merges with a part of its set or with any other tree.

A set merges when all of this holds:

- every child the split made is still in the forest (a set that has lost a child to `removeTree` never merges);
- every child is a leaf, so a child that has split again waits for its own set to merge;
- no entity ID is held by two of the children, since the parent could hold it only once (reported once);
- with N the entities the set holds: N is under `minEntitiesPerTree`, N is at most `maxEntitiesPerTree / 2`, and N divided by the parent's volume is under a tenth of `densityThreshold`.

The first and last conditions are the ones a single tree meets to count as underused. The second keeps the parent well under the split threshold when `minEntitiesPerTree` is over it, and the third keeps it well under the splitting density, so a parent is not split again as soon as it is restored. The analysis takes the deepest sets first, so a tree split twice can collapse in one pass.

The parent is restored, not replaced: it has the same tree ID, index, settings and `TreeBounds`, and is a leaf again that the normal rules can split again. Every entity of every child moves into it with its content, position, bounds, level, spanned nodes, collision shape and any move DSOC had deferred. The children are removed, `ForestEntityManager` follows the entities, and listeners get one `TreesMerged` event whose `sourceIds` are the whole set and whose `mergedId` is the parent. There is no `TreeAdded` or `TreeRemoved`. A merge that fails before every entity has been copied, with an `Error` or an exception, takes the copies out of the parent again: the children keep their entities, the parent stays split, and the next analysis tries again.

### Removal and `DynamicForestManager`

`removeTree` returns false, and logs why, for a tree that is split: its children would have no parent to merge into. To remove a split tree, remove its children first; when the last has gone it is a leaf again and can be removed. `DynamicForestManager.removeTree` moves what a child holds to a tree outside every split set, and if there is none it keeps a child that holds entities and returns false; this `removeTree` discards it. A child can be removed, and its set is then incomplete. The manager also refuses a target with `TetrahedralBounds`, or with an index of another kind or settings than the removed tree's, and passes such trees over when it chooses the target itself; so a non-empty tree stays where every other tree has tetrahedral bounds.

`DynamicForestManager` neither merges nor splits a split tree or a child of one, whatever its strategies pick, does not move another tree's entities into either, and `removeEmptyTrees()` leaves both. So only the forest's set merge above puts a set together, and only the forest's split subdivides a child.

### Trees that are not children of a split

Trees added by the caller, a `DynamicForestManager`'s included, can merge two at a time, and this is the only merge of such trees the forest starts itself. `AdaptiveForest.planMerge` decides what the new tree covers:

- The two hold no more than `maxEntitiesPerTree / 2` entities between them, the cap a set has.
- A tree with `TetrahedralBounds` is not merged this way. The box around tetrahedra holds space of other tetrahedra: all six tets of a box have it as their box.
- The merged tree takes the box around the two. They are not merged if that box holds space of a third tree that neither of the two covers, as the box around two diagonal octants does.
- The box becomes the merged tree's `CubicBounds` only if both trees had `CubicBounds`.

The two indexes must also be of one kind and agree on their settings, or the pair is left alone and logged once (see [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md)). The two must also overlap or touch.

A `DynamicForestManager` run on the forest picks candidates with its own strategy, and the forest holds them to the same conditions, taken over all the trees of a group. The rule about which box becomes `CubicBounds` does not apply, since the manager makes no new tree: the target keeps its own bounds. A caller's `mergeTrees` is allowed or refused as a whole; the automatic pass merges a whole group the conditions allow, and otherwise a part built up one tree at a time (see [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md)).

## Concurrency

Split guards use `AtomicBoolean`. Fields that are read across threads are `volatile`. Child and listener lists are `CopyOnWriteArrayList`, and parent links are `AtomicReference`. `TreeNode.expandGlobalBounds` uses a `synchronized (this)` block.

A split or a merge holds off writes to its trees: they wait until it has finished or, where waiting could deadlock, are refused (a write made straight to the index of a tree that has been split or removed is refused afterwards too); writes to other trees go on. Reads go on too, except that the entity queries of `Forest` and `ForestSpatialQueries` wait while the entities of an `AdaptiveForest` split or merge are taken out of their old trees. [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md) has the rules, including what a listener may not do. Subdivisions run on the forest's own thread, and its periodic analysis runs there every ten seconds. `setAdaptationEnabled(false)` stops the periodic analysis, but not the checks that `trackEntityInsertion` and `checkAndAdapt()` make.

## Known limitations

- Only an index the factory supports is split, as described above.
- A set of children that has lost one to `removeTree` is never merged back.
- A query made during a split or a merge is not a snapshot (see Concurrency).
- Vertices are exact while the midpoints fit a double. A midpoint that had to be rounded is still shared bit for bit by the tetrahedra around it.
- `TetrahedralForestE2ETest` covers the end-to-end path. This document does not record its current pass state.
- Benchmarks: `SubdivisionPerformanceBenchmark` is in lucien/src/test/java/com/hellblazer/luciferase/lucien/forest/. Figures are not kept in this file; see `PERFORMANCE_METRICS_MASTER.md`.

## Tests

Counts are test methods in each file, taken 2026-12-23. This is not a pass count.

| Test class | Methods | Covers |
|------------|---------|--------|
| `TetrahedralBoundsPartitionTest` | 4 | the six tetrahedra of a box and their children partition it |
| `TetrahedralBoundsContainmentTest` | 6 (11 executions) | `containsPoint` against the determinant oracle (`ExactTetrahedronOracle`) and, inside grid cells, against `Tet.contains12DOP` |
| `TetrahedralSubdivisionForestTest` | 30 | bounds, both split paths, redistribution, cascade |
| `AdaptiveForestSubdivisionTest` | 14 | no entity is lost to a split |
| `AdaptiveForestRootRegionTest` | 4 | the region a root tree covers, with and without bounds of its own |
| `AdaptiveForestQueryCompletenessTest` | 2, over every strategy | queries find every entity, boxed or not, after splits and merges, and it keeps its box, shape and velocity history |
| `HierarchyNavigationForestTest` | 15 | parent and child links, navigation, queries, the split guard |
| `ForestTumblerBridgeTest` | 8 | events, listeners, server assignment |
| `AdaptiveForestSiblingMergeTest` | not counted | the merge of a split's children back into it |
| `AdaptiveForestMergeGeometryTest` | not counted | what a pairwise merge covers, and what it refuses |
| `TetrahedralCubeSplitTest` | 12 | the split of a box, grid cell or not |

All are in lucien/src/test/java/com/hellblazer/luciferase/lucien/forest/. The Tet geometry is tested in the tetree package; see `S0_S5_TETRAHEDRAL_SUBDIVISION.md`.

## Open work

- Benchmarks for split time, redistribution and traversal. The original design set targets of under 10 ms per split, under 5 ms per 1000 entities for redistribution, and under 1 ms per root-to-leaf traversal. No measurement against them is recorded.
- Checking `TreeBounds.toAABB()` against the ghost layer.
