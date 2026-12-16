# Lucien Documentation

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

Documentation index for the lucien spatial indexing module. Start with the module
[README](../README.md) for the overview.

## Architecture

- [LUCIEN_ARCHITECTURE.md](LUCIEN_ARCHITECTURE.md): package layout, class hierarchy, index types
- [ARCHITECTURE_SUMMARY.md](ARCHITECTURE_SUMMARY.md): class inventory
- [PROJECT_STATUS.md](PROJECT_STATUS.md): current state of features
- [API_DOCUMENTATION_INDEX.md](API_DOCUMENTATION_INDEX.md): index of the per-feature API documents

## API references

- Core: [CORE_SPATIAL_INDEX_API.md](CORE_SPATIAL_INDEX_API.md), [ENTITY_MANAGEMENT_API.md](ENTITY_MANAGEMENT_API.md), [BULK_OPERATIONS_API.md](BULK_OPERATIONS_API.md)
- Index types: [PRISM_API.md](PRISM_API.md), [TREE_TRAVERSAL_API.md](TREE_TRAVERSAL_API.md), [TREE_BALANCING_API.md](TREE_BALANCING_API.md)
- Queries: [K_NEAREST_NEIGHBORS_API.md](K_NEAREST_NEIGHBORS_API.md), [RAY_INTERSECTION_API.md](RAY_INTERSECTION_API.md), [PLANE_INTERSECTION_API.md](PLANE_INTERSECTION_API.md), [FRUSTUM_CULLING_API.md](FRUSTUM_CULLING_API.md), [NEIGHBOR_DETECTION_API.md](NEIGHBOR_DETECTION_API.md)
- Collision and physics: [COLLISION_DETECTION_API.md](COLLISION_DETECTION_API.md), [PHYSICS_RESPONSE_SYSTEM.md](PHYSICS_RESPONSE_SYSTEM.md)
- Concurrency: [LOCKFREE_OPERATIONS_API.md](LOCKFREE_OPERATIONS_API.md)
- Occlusion: [DSOC_API.md](DSOC_API.md), [DSOC_CURRENT_STATUS.md](DSOC_CURRENT_STATUS.md)
- Forest and ghost: [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md), [GHOST_API.md](GHOST_API.md)

## Implementation guides

- [TETREE_IMPLEMENTATION_GUIDE.md](TETREE_IMPLEMENTATION_GUIDE.md): Tetree details
- [S0_S5_TETRAHEDRAL_SUBDIVISION.md](S0_S5_TETRAHEDRAL_SUBDIVISION.md): tetrahedral geometry reference
- [BEY_TETRAHEDRAL_SUBDIVISION.md](BEY_TETRAHEDRAL_SUBDIVISION.md): Bey subdivision
- [TETRAHEDRAL_HIERARCHICAL_FOREST.md](TETRAHEDRAL_HIERARCHICAL_FOREST.md): tetrahedral hierarchical forest
- [TM_INDEX_LIMITATIONS_AND_SOLUTIONS.md](TM_INDEX_LIMITATIONS_AND_SOLUTIONS.md): known TM-index limitations
- [TM_SFC_NONCONFORMING_MESH_EXTRACTION.md](TM_SFC_NONCONFORMING_MESH_EXTRACTION.md): mesh extraction from the non-conforming SFC
- [LAZY_EVALUATION_USAGE_GUIDE.md](LAZY_EVALUATION_USAGE_GUIDE.md): lazy range evaluation
- [SIMD_INFRASTRUCTURE.md](SIMD_INFRASTRUCTURE.md): SIMD Morton encoding

## Performance

- [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md): all performance figures, each with source and date
- [PERFORMANCE_INDEX.md](PERFORMANCE_INDEX.md): guide to the performance documents
- [SPATIAL_INDEX_PERFORMANCE_COMPARISON.md](SPATIAL_INDEX_PERFORMANCE_COMPARISON.md): comparison of index types
- [SPATIAL_INDEX_PERFORMANCE_GUIDE.md](SPATIAL_INDEX_PERFORMANCE_GUIDE.md): tuning guide
- [PERFORMANCE_TESTING_PROCESS.md](PERFORMANCE_TESTING_PROCESS.md): how benchmarks are run

## Testing

- [FOREST_TEST_COVERAGE.md](FOREST_TEST_COVERAGE.md): forest test coverage
- [DSOC_TESTING_GUIDE.md](DSOC_TESTING_GUIDE.md): DSOC testing overview
- [DSOC_PERFORMANCE_TESTING_GUIDE.md](DSOC_PERFORMANCE_TESTING_GUIDE.md): DSOC performance testing
- [DSOC_TESTING_COMPREHENSIVE.md](DSOC_TESTING_COMPREHENSIVE.md): DSOC testing patterns

## Where to start

- New to the module: [PROJECT_STATUS.md](PROJECT_STATUS.md), then [ARCHITECTURE_SUMMARY.md](ARCHITECTURE_SUMMARY.md).
- Choosing an index or tuning: [PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md) and [SPATIAL_INDEX_PERFORMANCE_GUIDE.md](SPATIAL_INDEX_PERFORMANCE_GUIDE.md).
- Implementing against Tetree: [TETREE_IMPLEMENTATION_GUIDE.md](TETREE_IMPLEMENTATION_GUIDE.md).

## Conventions

Each document carries its own **Last Updated** date. Performance figures are kept only in
[PERFORMANCE_METRICS_MASTER.md](PERFORMANCE_METRICS_MASTER.md). Other documents link to it rather than copy numbers.
Dated review and critique records, such as `SUBSTANTIVE_CRITIQUE_2026-06-02.md`, are historical and are not updated.
