# Spatial Index Performance Comparison

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Project Maintainers

This file records why the Octree, Tetree and Prism indices behave differently and how their insertion behaviour changed in July 2025. It does not carry benchmark numbers. The figures, their benchmark sources and their dates are in [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md), which is the only place to update them.

## The July 2025 reversal

Before July 2025 the Octree was faster for insertions, and the Tetree used less memory. After the July 2025 concurrency changes the Tetree was faster for insertions. The changes were:

1. A single `ConcurrentSkipListMap` replaced the separate HashMap and TreeSet storage.
2. Storage was consolidated, which reduced the Octree's advantage in memory layout.
3. Lock-free operations and an object pool reduced allocation and contention.

The July record attributes the reversal to the skip list favouring the Tetree's simpler key comparisons, and to less contention on its operations. Neither attribution was re-measured for this file.

The Tetree still pays for the type walk in its key computation. `Tet.tmIndex()` walks the type chain from the leaf to the root, so its cost grows with the level. The July record says the concurrent storage outweighed that cost.

## Index characteristics

- Octree uses cube subdivision with Morton keys. It is the stronger choice for range queries and for k-nearest-neighbour search at large entity counts, according to the July record. See the master file for current figures.
- Tetree uses tetrahedral subdivision with TM-index keys. It is the stronger choice for insertion and update-heavy workloads in the July record.
- Prism is an index for anisotropic data. The July record measured it as slower for insertion and higher in memory than the other two. It is built with `new Prism(idGenerator, worldSize, maxLevel)`.
- SFCArrayIndex keeps a flat, Morton-sorted array. It is not covered by the July record. Its current figures are in the master file.

## Where the figures live

The July 2025 tables covered insertion, update, range query, k-NN, collision, ray intersection, TM-index cost and optimization effects. Those figures are not copied here. If a figure is needed, take it from `PERFORMANCE_METRICS_MASTER.md` and check its date and benchmark class before using it.

For the choice of index and tuning options, see `SPATIAL_INDEX_PERFORMANCE_GUIDE.md`.
