# Tetrahedral Hierarchical Forest

**Last Updated**: 2026-12-23
**Status**: Active
**Owner**: Project Maintainers

## Overview

`AdaptiveForest` (lucien/src/main/java/com/hellblazer/luciferase/lucien/forest/AdaptiveForest.java) can split a tree in two ways. A cubic region splits into six tetrahedra. A tetrahedral region splits into eight Bey children. Each split records the parent-child links, so the forest holds a subdivision hierarchy that can be walked. Each split also emits a `ForestEvent`, which a listener can use to assign servers. The design was written for epic Luciferase-dlm7 (2026-02-12).

The hierarchy is a spatial partition. Each child covers a part of its parent's region at the same geometry, and no child is a simplified copy of the parent.

## Bounds

`TreeBounds` (forest/TreeBounds.java) is a sealed interface with two records:

- `CubicBounds(EntityBounds bounds)` wraps an axis-aligned box.
- `TetrahedralBounds(Tet tet)` wraps a tetrahedron.

Both implement `containsPoint(float x, float y, float z)`, `toAABB()` and `volume()`. `toAABB()` gives the box used for ghost-layer broad-phase tests. `TetrahedralBounds.containsPoint` uses `Tet.contains12DOP`, so it is exact. `TetrahedralBounds.centroid()` is the average of the four vertices, not the cube-centre formula.

## Subdivision

`subdivideTetrahedral` (AdaptiveForest.java) pattern-matches on the tree's `TreeBounds`:

- `CubicBounds` goes to `subdivideCubicToTets`. The cube must be a Tetree grid cell (below). Six children are created, one for each Tet type 0 to 5, all with the cube's anchor and the cube's own level, so they tile exactly the cube. Entities are assigned to the first child, in child order, whose `containsPoint` is true. An entity that no child contains goes to the child with the nearest centroid.
- `TetrahedralBounds` goes to `subdivideTetToSubTets`. `BeySubdivision.subdivide(Tet)` returns eight child tetrahedra, and each becomes a child tree.

### The cube must be a grid cell

A `TETRAHEDRAL` forest splits a `CubicBounds` only when it is a Tetree grid cell: a cube whose edge is a power of two from 1 to 2^20, anchored at non-negative multiples of that edge, inside the domain [0, 2^21]. The whole domain is the level 0 cell, which has a tetrahedron of type 0 only, so it is refused. Every other region is refused too; there is no fallback to another strategy.

- `addTree` throws `IllegalArgumentException`, and adds nothing, when the tree's `initialBounds` are not a grid cell.
- A tree merged from tetrahedra is never split, by this or any other strategy (see Merging).
- A tree whose index is not an `Octree`, `Tetree`, `SFCArrayIndex`, `PyramidIndex` or `Prism` itself, a subclass of one included, is never split, by this or any other strategy. A cube's tetrahedra are plain `Tetree`s with the node capacity, depth, spanning policy and other settings of the cube's index.
- A tree with no bounds, or with bounds changed after it was added, is refused when it is to be split. `checkAndAdapt()` throws `IllegalStateException` after queuing the splits of the other trees. The check after an insertion and the periodic analysis log an error instead: once per tree, and again only if the reason changes or the tree stops being crowded and becomes so again. The tree stays unsplit.
- A tetrahedron at level 21 is left unsplit.

To get tetrahedra over an arbitrary box, snap its bounds to a cell before adding the tree: take an edge that is a power of two, put the anchor on multiples of it, and double the edge until the cell covers the box.

A split tree is not split again while it has a child. `TreeNode.tryMarkSubdivided()` is a compare-and-set on an `AtomicBoolean`, and a split that loses the race returns without doing anything. A tree whose children have all been removed is a leaf again and can be split again.

Starting from a cube, the first split is cubic-to-tetrahedra. Every later split of a child is tetrahedral-to-Bey.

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
    // Merging is on by default, and trees under minEntitiesPerTree (100) are merged. A tree merged from tetrahedra is
    // never split again, so turn merging off, or set a small minEntitiesPerTree, to keep the tetrahedra
    .enableAutoMerging(false)
    .minTreeVolume(1000.0f)
    .build();

var forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), adaptation, idGenerator, "my-forest");

// [0, 1024]^3 is a grid cell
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

A merge replaces two underused trees with one. What the merged tree covers is decided in one place, `AdaptiveForest.planMerge`:

- If either tree is a tetrahedron, or was merged from one, the merged tree has no `TreeBounds` and is never split. The box around tetrahedra holds space of other tetrahedra: all six tets of a cube have the cube as their box.
- Otherwise the merged tree takes the box around the two. They are not merged if that box holds space of a third tree that neither of the two covers, as the box around two diagonal octants does.
- The box becomes the merged tree's `CubicBounds` only if both trees had `CubicBounds`.

The two indexes must also be of one kind and agree on their settings, or the pair is left alone and logged once (see [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md)).

## Concurrency

Split guards use `AtomicBoolean`. Fields that are read across threads are `volatile`. Child and listener lists are `CopyOnWriteArrayList`, and parent links are `AtomicReference`. `TreeNode.expandGlobalBounds` uses a `synchronized (this)` block.

Nothing locks the forest during a split or a merge. An entity added to, removed from or updated in a tree while that tree is being split or merged can be lost, can come back, or can have the update undone. Subdivisions run on the forest's own thread, and its periodic analysis runs there every ten seconds, so a caller that uses the forest from one thread is exposed too while automatic subdivision or merging is on. `setAdaptationEnabled(false)` stops the periodic analysis, but not the checks that `trackEntityInsertion` and `checkAndAdapt()` make. A caller that needs its writes kept has to make them when no split or merge is queued or running (`whenAdaptationQuiescent()`), with nothing that could start one in between.

## Known limitations

- Only a grid cell can be split into tetrahedra, as described above.
- A tree merged from tetrahedra is never split again, however crowded, even when the merged trees were all the children of one split.
- Nothing locks the forest during a split or a merge (see Concurrency).
- `DensityRegion.bounds` is a `final` field captured when the tree is added. If the bounds change after `addTree`, the density region keeps the old volume, which skews `considerSubdivision`. Set the bounds before calling `addTree`.
- `TetrahedralForestE2ETest` covers the end-to-end path. This document does not record its current pass state.
- Benchmarks: `SubdivisionPerformanceBenchmark` is in lucien/src/test/java/com/hellblazer/luciferase/lucien/forest/. Figures are not kept in this file; see `PERFORMANCE_METRICS_MASTER.md`.

## Tests

Counts are `@Test` annotations in each file, taken 2026-12-16. This is not a pass count.

| Test class | `@Test` count | Covers |
|------------|---------------|--------|
| `TetrahedralSubdivisionForestTest` | 30 | bounds, both split paths, redistribution, cascade |
| `HierarchyNavigationForestTest` | 15 | parent and child links, navigation, queries, the split guard |
| `ForestTumblerBridgeTest` | 8 | events, listeners, server assignment |
| `TetrahedralForestE2ETest` | not counted | end-to-end path |
| `AdaptiveForestEventEmissionTest` | not counted | event emission |
| `AdaptiveForestMergeGeometryTest` | not counted | what a merged tree covers and whether it is split |

All are in lucien/src/test/java/com/hellblazer/luciferase/lucien/forest/. The Tet geometry is tested in the tetree package; see `S0_S5_TETRAHEDRAL_SUBDIVISION.md`.

## Open work

- End-to-end tests for the `DensityRegion.bounds` case.
- Benchmarks for split time, redistribution and traversal. The original design set targets of under 10 ms per split, under 5 ms per 1000 entities for redistribution, and under 1 ms per root-to-leaf traversal. No measurement against them is recorded.
- Checking `TreeBounds.toAABB()` against the ghost layer.
- Merging a complete set of sibling tetrahedra back into their parent, so that the parent can be split again.
- Locking the forest during a split or a merge.
