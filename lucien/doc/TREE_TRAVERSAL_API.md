# Tree Traversal API Documentation

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

## Overview

The traversal API visits the nodes and entities of a spatial index with a visitor. It serves analysis, debugging,
serialization and visualization. The types are in `lucien/src/main/java/com/hellblazer/luciferase/lucien/visitor/`,
and the entry points are on `SpatialIndex` and implemented by `AbstractSpatialIndex`.

## Core types

### TreeVisitor

`TreeVisitor<Key extends SpatialKey<Key>, ID extends EntityID, Content>` receives the traversal callbacks.

| Method | Required | Default | Purpose |
| ------ | -------- | ------- | ------- |
| `boolean visitNode(SpatialIndex.SpatialNode<Key, ID> node, int level, Key parentIndex)` | yes | none | Called for each node. Under `POST_ORDER` it is called after the node's children. Under the other strategies it is called before them. Return `false` to skip the node's entities and children (other strategies), or only its entities and `leaveNode` (`POST_ORDER`). |
| `void visitEntity(ID entityId, Content content, Key nodeIndex, int level)` | no | no-op | Called for each entity in a visited node. |
| `void leaveNode(SpatialIndex.SpatialNode<Key, ID> node, int level, int childCount)` | no | no-op | Called after a node's children are processed (under `BREADTH_FIRST` and `LEVEL_ORDER`: once its children are queued, before they are visited). Not called when `visitNode` returned `false`. |
| `void beginTraversal(int totalNodes, int totalEntities)` | no | no-op | Called once at the start. |
| `void endTraversal(int nodesVisited, int entitiesVisited)` | no | no-op | Called once at the end. |
| `boolean shouldVisitEntities()` | no | `true` | Return `false` to skip `visitEntity`. |
| `int getMaxDepth()` | no | `-1` | Nodes more than this many levels below the start node are skipped. The start node is at depth 0. `-1` means no limit. |

`SpatialIndex.SpatialNode<Key, ID>` is a record with two accessors: `sfcIndex()` returns the node's key, and
`entityIds()` returns a copy of its entity IDs.

`beginTraversal` receives `-1` for both counts in `traverseFrom` and for the entity count in `traverseRegion`, because
those totals are not known in advance.

### TraversalStrategy

`TraversalStrategy` (in `visitor/`) has six values:

- `DEPTH_FIRST`: visits a node, then descends into each child in turn.
- `PRE_ORDER`: the same visiting order as `DEPTH_FIRST`.
- `POST_ORDER`: visits a node's children first, then `visitNode` for the node, then its entities, then `leaveNode`. Because the children are already visited, a `false` from `visitNode` cannot skip them. It skips only that node's entity visits and `leaveNode`.
- `IN_ORDER`: treated as `PRE_ORDER`, because spatial trees have no left and right child.
- `BREADTH_FIRST` and `LEVEL_ORDER`: a FIFO queue of pending nodes. `traverse` queues every root before it drains the queue once, so the reported levels never decrease across roots. `traverseRegion` queues all the region's nodes, shallowest first, and drains once. A region node reports its own key level, unless it is the nearest present descendant of an earlier region node. That node's visit queues it again as a child, and it is then reported one level below the level reported for that node, with that node as parent, as under the depth-first strategies. Children follow in queue order. `traverseFrom` queues its one start node. A node's children are queued when the node is visited, so `leaveNode` runs before they are visited, and `childCount` counts the children queued. `visitNode` receives the same `parentIndex` as under the other strategies.

Under every strategy except `POST_ORDER`, `visitNode` runs before the node's children are processed, so it sees a parent
before its children. Under `POST_ORDER` the order is reversed.

### TraversalContext

`TraversalContext<Key, ID>` (in `visitor/`) is created once per traversal. It holds:

- the set of visited node keys, which prevents a node from being visited twice;
- the FIFO queue used by the breadth-first strategies, with the reported level, parent and start level of each queued node;
- counters for nodes and entities visited.

Callers do not create a context. The index does, and the context is not part of the public traversal API.

## Entry points

All three methods take the read lock of the index for the whole traversal, so several traversals can run at once. A
writer waits until they finish.

```java
void traverse(TreeVisitor<Key, ID, Content> visitor, TraversalStrategy strategy);
void traverseFrom(TreeVisitor<Key, ID, Content> visitor, TraversalStrategy strategy, Key startNodeIndex);
void traverseRegion(TreeVisitor<Key, ID, Content> visitor, Spatial region, TraversalStrategy strategy);
```

- `traverse` visits every non-empty node, and every empty node that has a present node below it, once, in every strategy. It starts from the root nodes (`getRootNodes()`) and
  follows `getChildNodes`. A root is a node with no ancestor in the index, found by walking `parent()`; entities
  inserted at different levels or far apart leave several roots, at different levels. The children of a node are the
  nearest nodes below it that are present, so a child can be several levels below its parent when the levels between hold
  no node. Octree and Tetree work this way. Prism, Pyramid and the flat SFC array keep no node hierarchy, so every node
  in them is a root with no children. An empty node with no present node below it is skipped, as before.
- `traverseFrom` starts at one node. If the node does not exist, the visitor gets `beginTraversal(0, 0)` and
  `endTraversal(0, 0)`, and nothing else.
- `traverseRegion` runs `spatialRangeQuery` for the region and starts a traversal at each node the query returns,
  skipping nodes already visited. A region that yields no bounds produces no visits.

`traverse` reports depth from the root: level 0 for every root node, whatever the root's key level, and each descendant one
more than its parent's reported level. `traverseFrom` reports the start node's key level, and each descendant one more than
its parent's reported level (the depth from the start, not the descendant's key level, when levels are missing).
`traverseRegion` reports a region node at its own key level, unless an earlier region node reaches it as a descendant, under any strategy: it is then reported one level below that node, with that node as parent. So one node can be reported at different levels by different entry
points. That is the contract (owner decision 2026-12-20, bead `y9noe`); `NodeCountVisitor` and depth-limited visitors read
the level from `traverse` as a relative depth. In all three methods, `getMaxDepth()` counts generations below the start
node, not the reported level.

## Examples

### Count nodes and entities

```java
public class StatisticsVisitor<Key extends SpatialKey<Key>, ID extends EntityID, Content>
        implements TreeVisitor<Key, ID, Content> {
    private final Map<Integer, Integer> nodesPerLevel = new HashMap<>();
    private final Map<Integer, Integer> entitiesPerLevel = new HashMap<>();
    private int leafNodes;

    @Override
    public boolean visitNode(SpatialIndex.SpatialNode<Key, ID> node, int level, Key parentIndex) {
        nodesPerLevel.merge(level, 1, Integer::sum);
        return true;
    }

    @Override
    public void visitEntity(ID entityId, Content content, Key nodeIndex, int level) {
        entitiesPerLevel.merge(level, 1, Integer::sum);
    }

    @Override
    public void leaveNode(SpatialIndex.SpatialNode<Key, ID> node, int level, int childCount) {
        if (childCount == 0) {
            leafNodes++;
        }
    }
}

var stats = new StatisticsVisitor<MortonKey, LongEntityID, String>();
spatialIndex.traverse(stats, TraversalStrategy.DEPTH_FIRST);
```

### Skip a subtree

Return `false` from `visitNode` to skip the node's entities and children:

```java
@Override
public boolean visitNode(SpatialIndex.SpatialNode<Key, ID> node, int level, Key parentIndex) {
    return node.entityIds().size() < 100;
}
```

### Limit depth

```java
@Override
public int getMaxDepth() {
    return 4;
}
```

### Region query

```java
Spatial.Sphere region = new Spatial.Sphere(100f, 100f, 100f, 50f);
spatialIndex.traverseRegion(visitor, region, TraversalStrategy.DEPTH_FIRST);
```

`Spatial.Sphere` and `Spatial.Cube` are records nested in the `Spatial` interface.

## Tetree iterator

`tetree/TetreeIterator` has its own order enum, `TetreeIterator.TraversalOrder`, with the values `DEPTH_FIRST_PRE`,
`DEPTH_FIRST_POST`, `BREADTH_FIRST` and `SFC_ORDER`. This enum is separate from the visitor API above.

## Thread safety

`traverse`, `traverseFrom` and `traverseRegion` hold the index's read lock for the whole call. A visitor runs under
that lock, so it must not call a method that takes the write lock on the same index, and it should not run long work
that blocks writers. Traversals can overlap each other.
