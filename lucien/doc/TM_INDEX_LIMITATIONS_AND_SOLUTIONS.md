# TM-Index Limitations and Solutions

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

Performance figures are kept in `PERFORMANCE_METRICS_MASTER.md`, not in this document. The Prism index avoids the
parent-chain walk described below, because `PrismKey` is a composite key.

## Overview

The `TetreeKey` (TM-index) is a spatial key that encodes the hierarchical path from the root to a node. It is stored
in two longs, with 6 bits per level (3 bits of coordinate and 3 bits of type) and a maximum of 21 levels
(`TetreeKey.java`). Unlike Morton codes used in Octrees, a TetreeKey encodes tree structure rather than a sequential
index. That creates the limitations below and also gives the key its global uniqueness.

## Core limitations

### 1. Path encoding versus sequential indices

The key encodes the full ancestor chain from the root to the node:

- Each level occupies 6 bits.
- Keys represent hierarchical paths, not arithmetic values.
- The key for the next node in SFC order cannot be computed by adding 1.

**Impact:**

- No arithmetic on keys. `TetreeKey` has no addition operation.
- Range enumeration requires tree traversal (`LazyRangeIterator`, `RangeQueryVisitor`).
- Range sizes cannot be computed arithmetically.

### 2. O(level) key generation

`Tet.tmIndex()` must walk up the ancestor chain to collect the type at each level. The walk uses
`TetreeConnectivity.CID_TYPE_TO_PARENTTYPE`, starting from the leaf type and reading each level's cube ID from the
coordinates. The method allocates no `Tet` objects. Its cost grows with the level, so deep keys are slower to build
than shallow ones. `Tet.tmIndex()` checks `TetreeLevelCache.getCachedTetreeKey` before walking.

The method `Tet.consecutiveIndex()` has the same type walk, but it encodes only the path within a level, so its
result is unique only within that level.

### 3. Limited operations across levels

The following `TetreeKey` operations are defined only for keys at the same level:

- `isAdjacentTo(other)` returns false when the levels differ.
- `canMergeWith(other)` returns false when the levels differ.
- `max(other)` throws `IllegalArgumentException` when the levels differ.

**Impact:**

- Range merging works within a single refinement level.
- Queries that span several levels cannot be merged into one range.

### 4. Type-dependent geometry

Each of the six tetrahedral types has its own vertex arrangement (`Tet.coordinates()`), and each type has its own
interior ordering (see `Tet.java`). Geometric operations therefore need type-specific handling, and they cost more
than the cube arithmetic used by `Octree`.

## Implemented solutions

### 1. Lazy range evaluation

- `LazyRangeIterator`: iterates over a range of `TetreeKey` values with O(1) memory.
- `LazySFCRangeStream`: a `Stream` over a `Tet.SFCRange`, a package-private range that nothing in the tree creates.
- `RangeHandle`: a deferred query for the tetrahedra of one level that meet a box, or lie inside it.
- `RangeQueryVisitor`: tree traversal with early termination.

Memory savings and early-termination speedups are measured in `PERFORMANCE_METRICS_MASTER.md`.

### 2. Caching

- `TetreeLevelCache`: caches level and key lookups for indices and coordinates.
- `TetreeRegionCache`: precomputes spatial regions.

Parent lookups also go through the cache. Hit rates and speedups are in `PERFORMANCE_METRICS_MASTER.md`.

### 3. SFC range records

Several records named `SFCRange` exist, one per index type. The Tetree one is `Tet.SFCRange(TetreeKey start, TetreeKey end)`
in `Tet.java`, which no query produces. `TetreeKey.canMergeWith` decides whether two
keys at the same level are adjacent or equal, so adjacent ranges can be combined.

## Design trade-offs

Relative insertion, k-NN, range query and memory figures for Octree and Tetree are in `PERFORMANCE_METRICS_MASTER.md`.
Those figures depend on the benchmark and the date, so take them from that file, not from this one.

### Why these limitations are not removed

1. Global uniqueness: the TM-index must encode the whole type hierarchy, because each ancestor's type affects every
   descendant.
2. Tetrahedral geometry: there are six tetrahedra per cube, and the type of a child depends on the type of its
   parent. The code computes types by the upward walk, not by a closed formula.
3. Space-filling curve locality: the hierarchical key keeps nearby cells close in the index and supports pruning
   during traversal.

## When to use Tetree versus Octree

Use Tetree when:

- Memory matters more than insertion speed.
- The workload is mostly search (k-NN, range queries).
- Spatial locality matters for the workload.

Use Octree when:

- Insertion speed is the main concern.
- Simple arithmetic on keys is needed.
- Predictable O(1) key operations are needed.

## Future optimization opportunities

1. Bulk loading: sort entities by spatial locality before insertion, and use region caching for batch work.
2. Hybrid indices: Octree for coarse levels and Tetree for fine levels, or a choice made per workload.
3. Hardware acceleration: SIMD bit manipulation and GPU bulk operations. Neither exists in the tree today.
