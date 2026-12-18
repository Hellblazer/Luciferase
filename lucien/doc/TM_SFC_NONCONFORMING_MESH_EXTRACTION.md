# TM-SFC Non-Conforming Meshes: Knowledge Extraction

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

**Paper**: "A tetrahedral space-filling curve for non-conforming adaptive meshes"
**Implemented in**: t8code, and the Tetree in `lucien` (`Tet.java` cites the paper in its class javadoc)

This document extracts the parts of the paper that the Luciferase Tetree uses, and states where each one lives in the
code. It does not describe features the tree lacks, except where noting the gap is useful.

---

## 1. Hanging nodes

### 1.1 Definition

A hanging node appears in a non-conforming mesh when an element is refined and its neighbor is not. The neighbor's
face then has vertices on one side that the other side does not share.

```
Conforming mesh:            Non-conforming (hanging node H):
+---+---+                   +-------+
|   |   |                   |       |  refined neighbor
+---+---+                   +---+---+
|   |   |                   |   | H |  H lies on the coarse face
+---+---+                   +---+---+
```

### 1.2 Bey refinement inside one parent

Bey's refinement splits a tetrahedron into 8 children. It uses the 6 edge midpoints of the parent: 4 corner
tetrahedra, one per vertex, and 4 interior tetrahedra from the octahedron the midpoints form. The children are
complete tetrahedra that tile the parent, so no hanging node arises between siblings.

Hanging nodes arise between a refined parent and an unrefined neighbor. The Tetree allows this, and the ghost layer
(section 3) keeps the neighbor relations visible to local computation.

### 1.3 Luciferase implementation

- `Tet.child(int)` returns one child. It checks that the index is in `[0, 7]` and delegates to
  `BeySubdivision.getMortonChild(this, childIndex)`.
- `Tet.geometricSubdivide()` returns all 8 children in TM order. Its javadoc states that every child lies inside the
  parent.
- `TetreeConnectivity.getBeyChildId(parentType, childIndex)` and `getBeyVertex(beyId)` give the vertex used for each
  child.

The tree has no separate "TM reordering" table. The index order of children follows the type walk described in
`TETREE_IMPLEMENTATION_GUIDE.md`.

---

## 2. Refinement strategies

### 2.1 Red refinement (isotropic)

Bey's split is the red refinement for tetrahedra: each element becomes 8 congruent children that cover the parent.
`Tet.geometricSubdivide()` and `Tet.child(int)` implement it.

### 2.2 Green refinement (bisection)

Green refinement, which bisects one element through its longest edge, is not implemented in `lucien`.

### 2.3 Adaptive refinement decisions

The decision interface lives in the separate [dyada-java](https://github.com/Hellblazer/dyada-java) repository (it was a module of this repository until 2026-12-17), not in `lucien`:

- `com.dyada.refinement.AdaptiveRefinementStrategy` declares a nested enum `RefinementDecision` with the values
  `REFINE`, `COARSEN` and `MAINTAIN`.
- `GradientBasedRefinement` and `ErrorBasedRefinement` implement `analyzeCell(...)`.

A depth limit on hanging nodes is not in the tree. A strategy that needs one must add it.

---

## 3. Ghost layer

### 3.1 Purpose

A ghost layer stores copies of neighboring elements that belong to another tree or process. Local computation can then
read neighbor data without a remote call during the computation phase. Ghost data moves at synchronization points.

### 3.2 Classes

- `forest/ghost/GhostType`: an enum that selects which neighbors count, including `FACES` and `NONE`.
- `neighbor/NeighborDetector<Key>`: finds neighbors. `findNeighbors(Key, GhostType)` is a default method, and
  `findNeighborsWithOwners(Key, GhostType)` is abstract.
- `forest/ghost/GhostBoundaryDetector<Key, ID, Content>`: finds boundary elements, creates the ghost layer with
  `createGhostLayer()`, refreshes one element with `updateElementGhosts(Key)`, and reports boundary elements with
  `getBoundaryElements()`. It also tracks element owners by rank.
- `forest/ghost/GhostLayer<Key, ID, Content>`: holds `ghostElements`, a `ConcurrentNavigableMap` from key to the
  list of ghost elements, and `remoteElements`, keyed by remote rank.
- `forest/ghost/GhostAlgorithm`: an enum with four values, `MINIMAL`, `DEEP_COVERAGE`, `AGGRESSIVE` and `ADAPTIVE`.
  Each value's javadoc states how far it creates ghosts beyond direct neighbors.

`AbstractSpatialIndex.createGhostLayer()` is the entry point for an index.

### 3.3 Distributed clients

The gRPC ghost client lives in the `lucien-distributed` module, under `forest/ghost/grpc`, not in `lucien`.

---

## 4. Balancing

### 4.1 Why it matters

Unbounded refinement increases the number of hanging nodes, the ghost storage and the ghost traffic. Balancing keeps
the tree within thresholds.

### 4.2 Interface and default

`balancing/TreeBalancingStrategy<ID>` declares these methods:

- `shouldSplit(int entityCount, byte nodeLevel, int maxEntitiesPerNode)`
- `shouldMerge(int entityCount, byte nodeLevel, int[] siblingEntityCounts)`
- `getSplitThreshold(byte nodeLevel, int maxEntitiesPerNode)`
- `getMergeThreshold(byte nodeLevel, int maxEntitiesPerNode)`
- `distributeEntities(Set<ID> entities, int childCount)`
- `shouldRebalanceTree(TreeBalancingStats stats)`
- `getMinRebalancingInterval()`

`DefaultBalancingStrategy` implements it. Its thresholds are constructor arguments, so read the constructor in
`DefaultBalancingStrategy.java` for the values in use. `TREE_BALANCING_API.md` describes the API.

Only `DefaultBalancingStrategy` is in the tree. `AggressiveBalancingStrategy` and `ConservativeBalancingStrategy` do not exist.

### 4.3 Wiring

- `AbstractSpatialIndex.setBalancingStrategy(TreeBalancingStrategy<ID>)` and
  `setAutoBalancingEnabled(boolean)` configure the index.
- `AbstractSpatialIndex.rebalanceTree()` returns `TreeBalancer.RebalancingResult`. `TreeBalancer` is in
  `balancing/TreeBalancer.java`, and `NoOpTreeBalancer` is its no-op counterpart.

Interval gating uses `getMinRebalancingInterval()`.

---

## 5. Conformity levels

The paper's terms are useful for discussing refinement depth:

- 1-irregular: neighboring elements differ by at most one level.
- 2-irregular and higher: neighbors may differ by more.

The tree does not enforce a particular irregularity bound. A balancing strategy controls depth through its split and
merge thresholds, and the ghost algorithm controls how far ghosts reach.

---

## 6. Tetree versus Octree for adaptive meshes

`Octree` and `Tetree` do not convert into each other. Neither `fromTetree` nor `fromOctree` exists. A caller that
needs both index types builds each one from the entities.

---

## 7. Code locations

- Bey refinement: `lucien/src/main/java/com/hellblazer/luciferase/lucien/tetree/Tet.java` and `BeySubdivision.java`
- Connectivity tables: `lucien/src/main/java/com/hellblazer/luciferase/lucien/tetree/TetreeConnectivity.java`
- Ghost layer: `lucien/src/main/java/com/hellblazer/luciferase/lucien/forest/ghost/GhostLayer.java`
- Ghost boundary detection: `lucien/src/main/java/com/hellblazer/luciferase/lucien/forest/ghost/GhostBoundaryDetector.java`
- Neighbor detection: `lucien/src/main/java/com/hellblazer/luciferase/lucien/neighbor/NeighborDetector.java`
- Balancing: `lucien/src/main/java/com/hellblazer/luciferase/lucien/balancing/`
- Adaptive refinement decisions: `com.dyada.refinement.AdaptiveRefinementStrategy` in [dyada-java](https://github.com/Hellblazer/dyada-java)

## 8. Related documents

- `TETREE_IMPLEMENTATION_GUIDE.md`: the Tetree reference.
- `BEY_TETRAHEDRAL_SUBDIVISION.md`: Bey subdivision details.
- `GHOST_API.md`: ghost layer and distributed operations.
- `TREE_BALANCING_API.md`: balancing strategies.
- `FOREST_MANAGEMENT_API.md`: forest management.
- `TM_INDEX_LIMITATIONS_AND_SOLUTIONS.md`: limits of the TM-index key.
