# Tetrahedral Hierarchical Forest

**Last Updated**: 2026-12-23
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

`containsPoint` is exact: it takes the sign of each face's determinant, in double arithmetic when the sign is certain and in `BigDecimal` otherwise. It partitions: each point of the closed box is held by exactly one of the six, and each point of a tetrahedron by exactly one of its eight children. A point on a shared face, edge or vertex is decided as if it were moved by an infinitesimal step, the same for every tetrahedron of the box: towards increasing coordinates, except in a coordinate where it lies on the box's high face, and by far more in x than in y, and in y than in z.

## Subdivision

`subdivideTetrahedral` (AdaptiveForest.java) pattern-matches on the tree's `TreeBounds`:

- `CubicBounds` goes to `subdivideCubicToTets`, which makes six children from `TetrahedralBounds.ofBox`.
- `TetrahedralBounds` goes to `subdivideTetToSubTets`, which makes eight children from `TetrahedralBounds.subdivide()`.

Each entity goes to the child that holds its position. An entity whose position is outside the split region goes to the child with the nearest centroid, and that child's global bounds grow to include the position, so forest queries still reach it.

A tree with no `TreeBounds` is split into octants.

The box a split divides is the tree's `TreeBounds`, read when the forest splits it, so bounds set after `addTree` count. A tree added without bounds has the box of what it holds: the cube at the low corner of its tracked entities' positions that contains them all. A tree made by a merge has the union of its sources' boxes if either was given one, and otherwise the box of what it holds. `trackEntityInsertion` and `trackEntityMovement` grow a tree's global bounds to the position they are given. A tree added without bounds also starts with global bounds of [0, 100] on each axis, which routing and merge adjacency read until it holds entities and after; it is not the box a split divides.

A tree is split at most once. `TreeNode.tryMarkSubdivided()` is a compare-and-set on an `AtomicBoolean`, and a split that loses the race returns without doing anything.

Starting from a box, the first split is box-to-tetrahedra. Every later split of a child is tetrahedral-to-Bey.

Each child has its own index, an `Octree` for a box and a `Tetree` for a tetrahedron. The child index covers the whole coordinate domain; redistributed entities are inserted at level 0, and the level 0 node of either index is the whole root cube, so range, ray, frustum and nearest neighbour queries reach them. The indexes take only non-negative coordinates.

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

`ForestEvent` (forest/ForestEvent.java) is a sealed interface with five records: `TreeAdded`, `TreeRemoved`, `TreeSubdivided`, `TreesMerged` and `EntityMigrated`. `TreeSubdivided` carries the parent tree ID, the child tree IDs, the `AdaptiveForest.AdaptationConfig.SubdivisionStrategy` used, and a `RegionShape`.

Listeners implement `ForestEventListener` and register with `AdaptiveForest.addEventListener` or remove with `removeEventListener`. `ForestToTumblerBridge` (forest/ForestToTumblerBridge.java) is one such listener. The internal split and merge paths emit their own parented events, so a child tree gets one announcement, not two.

## Configuration

`AdaptiveForest.AdaptationConfig.builder()` sets the split thresholds, including `maxEntitiesPerTree`, `minTreeVolume` and `densityCheckInterval`, and the strategy through `subdivisionStrategy(...)`. The strategy enum `AdaptiveForest.AdaptationConfig.SubdivisionStrategy` has these values: `OCTANT`, `BINARY_X`, `BINARY_Y`, `BINARY_Z`, `ADAPTIVE`, `K_MEANS` and `TETRAHEDRAL`. `TETRAHEDRAL` uses the dispatch above.

## Usage

```java
var adaptation = AdaptiveForest.AdaptationConfig.builder()
    .subdivisionStrategy(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL)
    .maxEntitiesPerTree(100)
    .minTreeVolume(1000.0f)
    .build();

var forest = new AdaptiveForest<>(ForestConfig.defaultConfig(), adaptation, idGenerator, "my-forest");

var treeId = forest.addTree(new Octree<>(idGenerator),
                            TreeMetadata.builder()
                                        .name("RootRegion")
                                        .treeType(TreeMetadata.TreeType.OCTREE)
                                        .build());

forest.getTree(treeId).setTreeBounds(new CubicBounds(
    new EntityBounds(new Point3f(0, 0, 0), new Point3f(1000, 1000, 1000))));

forest.addEventListener(new ForestToTumblerBridge());
```

`ForestToTumblerBridge` also has a constructor that takes a `ToLongFunction<String>` weigher for tree IDs.

Set the tree's bounds before the forest splits it. A split reads `treeBounds` to decide between the cubic and tetrahedral paths.

## Concurrency

Split guards use `AtomicBoolean`. Fields that are read across threads are `volatile`. Child and listener lists are `CopyOnWriteArrayList`, and parent links are `AtomicReference`. `TreeNode.expandGlobalBounds` uses a `synchronized (this)` block, so the tree node is not fully lock-free. `AdaptiveForest` itself has no `synchronized` blocks.

## Known limitations

- Vertices are exact while the midpoints fit a double. A midpoint that had to be rounded is still shared bit for bit by the tetrahedra around it.
- `TetrahedralForestE2ETest` covers the end-to-end path. This document does not record its current pass state.
- Benchmarks: `SubdivisionPerformanceBenchmark` is in lucien/src/test/java/com/hellblazer/luciferase/lucien/forest/. Figures are not kept in this file; see `PERFORMANCE_METRICS_MASTER.md`.

## Tests

Counts are test methods in each file, taken 2026-12-23. This is not a pass count.

| Test class | Methods | Covers |
|------------|---------|--------|
| `TetrahedralBoundsPartitionTest` | 4 | the six tetrahedra of a box and their children partition it |
| `TetrahedralSubdivisionForestTest` | 30 | bounds, both split paths, redistribution, cascade |
| `AdaptiveForestSubdivisionTest` | 11 | no entity is lost to a split |
| `AdaptiveForestRootRegionTest` | 4 | the region a root tree covers, with and without bounds of its own |
| `AdaptiveForestQueryCompletenessTest` | 2, over every strategy | queries find every entity, boxed or not, after splits and merges, and it keeps its box, shape and velocity history |
| `HierarchyNavigationForestTest` | 15 | parent and child links, navigation, queries, the split guard |
| `ForestTumblerBridgeTest` | 8 | events, listeners, server assignment |
| `TetrahedralForestE2ETest` | 9 | end-to-end path |
| `AdaptiveForestEventEmissionTest` | 6 | event emission |

All are in lucien/src/test/java/com/hellblazer/luciferase/lucien/forest/. The Tet geometry is tested in the tetree package; see `S0_S5_TETRAHEDRAL_SUBDIVISION.md`.

## Open work

- Benchmarks for split time, redistribution and traversal. The original design set targets of under 10 ms per split, under 5 ms per 1000 entities for redistribution, and under 1 ms per root-to-leaf traversal. No measurement against them is recorded.
- Checking `TreeBounds.toAABB()` against the ghost layer.
- Tree merging, which would undo a split.
