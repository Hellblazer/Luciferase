# Lucien Module Project Status

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

## Overview

The lucien module provides 3D spatial indexing. Its index types are Octree (cubic), Tetree (tetrahedral), SFCArrayIndex
(flat Morton-sorted array), Prism (triangle-by-interval cells) and the hybrid Pyramid index (`PyramidIndex`, RDR-010).
The module also has a Forest layer for multi-tree coordination, ghost support for distributed use, and collision,
occlusion and physics support.

## Current state

### Features

- Multi-entity support: several entities per spatial location
- Entity spanning: entities that cover several nodes
- k-nearest neighbor search (`kNearestNeighbors`)
- Range queries (`entitiesInRegion`, `bounding`)
- Ray queries (`rayIntersectAll`, `rayIntersectFirst`, `rayIntersectWithin`)
- Plane queries (`planeIntersectAll` and related methods on `AbstractSpatialIndex`)
- Frustum queries (`frustumCullVisible` and related methods)
- Collision detection in `collision/`, with the physics response in `collision/physics/`
- Dynamic scene occlusion culling (DSOC) in `occlusion/`, disabled by default
- Ghost layer in `forest/ghost/`. The gRPC clients live in the `lucien-distributed` module.

### Architecture

- Base class: `AbstractSpatialIndex<Key, ID, Content>`, with `SpatialIndex` as its interface
- Spatial keys: `MortonKey` (Octree, SFCArrayIndex), `TetreeKey` (Tetree), `PrismKey` (Prism), `PyramidKey` (Pyramid)
- Node storage: a `ConcurrentNavigableMap` keyed by spatial key
- Entity management: `EntityManager` in `entity/`
- Concurrency: a read-write lock in `AbstractSpatialIndex`
- Ghost layer: `GhostLayer`, `GhostCoordinator` and related classes in `forest/ghost/`

## Performance

Benchmark figures are in [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md), the single source for this
module. Performance index: [PERFORMANCE_INDEX.md](PERFORMANCE_INDEX.md). Tuning guide:
[SPATIAL_INDEX_PERFORMANCE_GUIDE.md](SPATIAL_INDEX_PERFORMANCE_GUIDE.md).

## Known limitations

1. Prism coordinates must lie in `[0, worldSize)` on each axis. Points outside the range throw `IllegalArgumentException`.
2. Tetree face neighbors are the non-conforming Bey-SFC neighbors. They share zero to three vertices with the tetrahedron,
   so geometric adjacency checks on them are not valid. Reciprocity checks are.
3. The hex-tet partition gap is closed by the hybrid pyramid construction (RDR-010). Deep tetrahedron cross-shape
   topology is implemented but is infrastructure only; the live index inserts shallow tetrahedra (RDR-012).
4. Open critique items are tracked in beads under the label `critique-2026-06-02`, with the full list in
   [SUBSTANTIVE_CRITIQUE_2026-06-02.md](SUBSTANTIVE_CRITIQUE_2026-06-02.md). Clock injection, fault-recovery balancing and
   a few test gaps are the largest groups.

## Documentation

### API references

- [Core spatial index API](./CORE_SPATIAL_INDEX_API.md)
- [K-nearest neighbors API](./K_NEAREST_NEIGHBORS_API.md)
- [Collision detection API](./COLLISION_DETECTION_API.md)
- [Ray intersection API](./RAY_INTERSECTION_API.md)
- [Plane intersection API](./PLANE_INTERSECTION_API.md)
- [Prism API](./PRISM_API.md)
- [Physics response system](./PHYSICS_RESPONSE_SYSTEM.md)
- [Ghost API](./GHOST_API.md)

### Architecture guides

- [Lucien architecture overview](./LUCIEN_ARCHITECTURE.md)
- [Architecture summary](./ARCHITECTURE_SUMMARY.md)

### Performance

- [Performance metrics](./PERFORMANCE_METRICS_MASTER.md)
- [Performance index](./PERFORMANCE_INDEX.md)
- [Optimization guide](./SPATIAL_INDEX_PERFORMANCE_GUIDE.md)

## Open work

Open work is tracked in beads, not in this file. The `lucien` beads that match the critique items are listed with
`bd list --label=critique-2026-06-02 --limit 0`. Change history is in `git log` for the module.
