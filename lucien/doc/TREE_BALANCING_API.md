# Tree Balancing API Documentation

**Last Updated**: 2026-12-25
**Status**: Current
**Owner**: Project Maintainers

## Overview

The balancing API redistributes entities across nodes of a spatial index. It splits overfull nodes, merges
underfull siblings, and can rebalance a whole tree. `Octree` and `Tetree` use their own balancers (`OctreeBalancer`,
`TetreeBalancer`). `PyramidIndex` uses the default balancer that `AbstractSpatialIndex` provides. `SFCArrayIndex` and
`Prism` return `NoOpTreeBalancer`, so their balancing calls do nothing (`SFCArrayIndex` is a flat array and never
subdivides).

Types live in `lucien/src/main/java/com/hellblazer/luciferase/lucien/balancing/`.

## Core types

### TreeBalancingStrategy

`TreeBalancingStrategy<ID extends EntityID>` decides when a node splits or merges, how entities are distributed to
children, and when a full rebalance runs.

| Method | Purpose |
| ------ | ------- |
| `shouldSplit(int entityCount, byte nodeLevel, int maxEntitiesPerNode)` | Split decision for one node |
| `shouldMerge(int entityCount, byte nodeLevel, int[] siblingEntityCounts)` | Merge decision for a node and its siblings |
| `getSplitThreshold(byte nodeLevel, int maxEntitiesPerNode)` | Entity count at which a node splits |
| `getMergeThreshold(byte nodeLevel, int maxEntitiesPerNode)` | Entity count below which a node is a merge candidate |
| `distributeEntities(Set<ID> entities, int childCount)` | Partition entities among child nodes |
| `shouldRebalanceTree(TreeBalancingStats stats)` | Whether to run a full rebalance |
| `getMinRebalancingInterval()` | Minimum time between automatic rebalances, in milliseconds |

`TreeBalancingStrategy.TreeBalancingStats` is a record with `totalNodes`, `underpopulatedNodes`,
`overpopulatedNodes`, `emptyNodes`, `maxDepth`, `averageEntityLoad` and `loadVariance`. It also provides the helper
methods `imbalanceFactor()`, `underpopulatedPercentage()` and `overpopulatedPercentage()`.

### TreeBalancer

`TreeBalancer<Key extends SpatialKey<Key>, ID extends EntityID>` performs the operations:

- `BalancingAction checkNodeBalance(Key nodeIndex)`: returns `NONE`, `SPLIT`, `MERGE` or `REDISTRIBUTE`.
- `List<Key> splitNode(Key nodeIndex, byte nodeLevel)`: returns the keys of the new child nodes.
- `boolean mergeNodes(Set<Key> nodeIndices, Key parentIndex)`.
- `int rebalanceSubtree(Key rootNodeIndex)`.
- `RebalancingResult rebalanceTree()`.
- `TreeBalancingStats getBalancingStats()`, `isAutoBalancingEnabled()`, `setAutoBalancingEnabled(boolean)`,
  `setBalancingStrategy(TreeBalancingStrategy<ID>)`.

`RebalancingResult` is a record with `nodesCreated`, `nodesRemoved`, `nodesMerged`, `nodesSplit`,
`entitiesRelocated`, `timeTaken` (nanoseconds, on the clock of the index) and `successful`. It also has
`hasChanges()` and `totalModifications()`.

On Octree and Tetree a node that has split stays in the tree as long as it has children, whether or not it holds
entities. `checkNodeBalance` returns `NONE` for it, `splitNode` returns an empty list for it and for a node whose
entities all span cells, `mergeNodes` returns false when one of the nodes to merge has split, and `emptyNodes` does not
count it. A split node whose last descendant goes, by removal, a move or a merge, is removed if it holds nothing and is
a leaf again if it holds a spanning entity; `trimEmptyNodes` leaves split nodes in place.

`NoOpTreeBalancer` implements the interface with no effect.

## Index methods

`AbstractSpatialIndex` exposes the balancing configuration directly:

- `void setBalancingStrategy(TreeBalancingStrategy<ID> strategy)` and `TreeBalancingStrategy<ID> getBalancingStrategy()`.
- `void setAutoBalancingEnabled(boolean enabled)` and `boolean isAutoBalancingEnabled()`.
- `TreeBalancer.RebalancingResult rebalanceTree()`.
- `TreeBalancingStrategy.TreeBalancingStats getBalancingStats()`.

## Usage

### Enable automatic balancing

```java
spatialIndex.setAutoBalancingEnabled(true);
spatialIndex.insert(entityId, position, level, content); // may trigger a balance check
```

When automatic balancing is on, the index checks the strategy after updates. A rebalance does not run again until
`getMinRebalancingInterval()` has elapsed since the last one.

### Manual rebalance

```java
TreeBalancer.RebalancingResult result = spatialIndex.rebalanceTree();
log.info("Rebalance: created={} removed={} relocated={} ns={}",
         result.nodesCreated(), result.nodesRemoved(), result.entitiesRelocated(), result.timeTaken());
```

### Read statistics and rebalance on demand

```java
TreeBalancingStrategy.TreeBalancingStats stats = spatialIndex.getBalancingStats();
if (stats.loadVariance() > 100) {
    spatialIndex.rebalanceTree();
}
```

The threshold of 100 is an example, not a default in the code.

### Set a strategy

```java
spatialIndex.setBalancingStrategy(new DefaultBalancingStrategy<>(0.25, 0.9, 0.3, 60_000, 100));
```

## DefaultBalancingStrategy

`DefaultBalancingStrategy<ID extends EntityID>` is the built-in implementation. It has a no-argument constructor and
a constructor that takes `(mergeFactor, splitFactor, imbalanceThreshold, minRebalancingInterval, maxEntitiesPerNode)`.
The no-argument constructor uses 0.25, 0.9, 0.3, 60000 ms and 100 entities per node.

The thresholds it computes:

- Split threshold: `maxEntitiesPerNode * splitFactor * levelFactor`, where `levelFactor` drops by 1% per level and
  is floored at 0.7.
- Merge threshold: `maxEntitiesPerNode * mergeFactor * levelFactor`, where `levelFactor` drops by 2% per level and
  is floored at 0.5.
- `shouldMerge` never merges the root (level 0). It merges when the combined count of a node and its siblings fits in
  the parent's capacity times `splitFactor`.
- `shouldRebalanceTree` returns true when `imbalanceFactor()` exceeds `imbalanceThreshold`, when more than 50% of
  nodes are underpopulated, when more than 20% are overpopulated, or when more than 30% are empty.

## Custom strategies

Extend `DefaultBalancingStrategy` and override the one method that needs to change:

```java
public class EarlySplitStrategy<ID extends EntityID> extends DefaultBalancingStrategy<ID> {
    @Override
    public int getSplitThreshold(byte nodeLevel, int maxEntitiesPerNode) {
        return (int) (maxEntitiesPerNode * 0.6);
    }
}
```

Implement `TreeBalancingStrategy` directly only when every decision is different. Note that the interface's
`shouldSplit` and `shouldMerge` have no default implementation, so a direct implementation must provide them.

## Balancing operations

### Splitting

`splitNode(nodeIndex, nodeLevel)` creates the child nodes and returns their keys. The strategy's
`distributeEntities` method decides which entities go to each child.

### Merging

`mergeNodes(siblingKeys, parentKey)` combines sibling nodes into the parent. It returns `true` when the merge
succeeds.

### Full rebalance

`rebalanceTree()` evaluates the tree and applies splits, merges and redistributions. The returned
`RebalancingResult` reports the counts.

## Batch inserts

Disable automatic balancing during a bulk insert, then rebalance once:

```java
boolean wasEnabled = spatialIndex.isAutoBalancingEnabled();
spatialIndex.setAutoBalancingEnabled(false);
try {
    for (var entity : entities) {
        spatialIndex.insert(entity.id(), entity.position(), entity.level(), entity.content());
    }
    spatialIndex.rebalanceTree();
} finally {
    spatialIndex.setAutoBalancingEnabled(wasEnabled);
}
```

## Cross-partition balance over ghosts

`DefaultParallelBalancer` balances across partitions in rounds (`CrossPartitionBalancePhase`): a round looks for 2:1
violations between local elements and ghosts, subdivides for them, and ends at a barrier. A partition reports success
when a round finds no violation and it has nothing left to synchronize.

A partition sees another's refinement only in that partition's ghosts. Over a plain `GhostChannel` the partition that
subdivides pushes its boundary after the round. Over a `PublishingGhostChannel` it only publishes, so every partition
fetches at the start of each round after the first, before it looks for violations; `DefaultParallelBalancer` sets that
up when its ghost manager `isPublishing()`. Every publication made in a round precedes that round's barrier, so the next
round's fetch sees it, and the partitions agree on nothing further.

Over a publishing channel:

- the first round claims no balance, since nothing orders a partition's ghosts at that point after the others'
  publications, so a balanced forest takes two rounds and `maxRounds` has to be at least 2;
- a round whose fetch is not complete claims no balance;
- each fetch is given at most a quarter of the round timeout.

Changes made to an index before the balance must have been published on every partition before it starts, or a partition
may judge itself balanced against a publication from before them. `DefaultParallelBalancer.balance` publishes them in its
ghost exchange (Phase 2). `crossPartitionBalance` on its own, and `CrossPartitionBalancePhase` used directly, do not:
call `publish` (`publishDistributedGhosts` on an index) on every partition first.

See [GHOST_API.md](GHOST_API.md) for what a fetch takes and what it refuses.

## Performance

This document contains no timing figures. Benchmark results for the indices are in `PERFORMANCE_METRICS_MASTER.md`.
Two things are worth knowing from the code: a full rebalance walks the tree, so its cost grows with node count, and
`getMinRebalancingInterval()` is the only throttle on automatic rebalances.
