# Forest test coverage

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This document describes the forest tests that exercise more than one spatial index type. Counts were taken from the tree on
2026-12-16. They will drift as tests are added.

## Main test class

`ForestMultiIndexTest` (`lucien/src/test/java/com/hellblazer/luciferase/lucien/forest/`) has 23 test methods. The tests
are plain `@Test` methods, grouped by tree type. The class does not use `@ParameterizedTest` or a `@MethodSource`
provider.

| Group | Methods | Examples |
| ----- | ------- | -------- |
| Octree | 7 | `testOctreeBasicForestOperations`, `testOctreeConcurrentOperations`, `testOctreeScalability` |
| Tetree | 7 | `testTetreeBasicForestOperations`, `testTetreeMultiTreeDistribution`, `testTetreeScalability` |
| Prism | 7 | `testPrismBasicForestOperations`, `testPrismSpatialQueries`, `testPrismScalability` |
| Cross-type | 2 | `testTreeMetadataSupportsAllTypes`, `testFrameworkReadinessForAllTypes` |

Each of the three groups covers the same operations: basic forest operations, entity management, spatial queries, direct
tree operations, multi-tree distribution and concurrent operations. The Tetree group
uses raw types in places, as noted in the test source.

## Other forest tests

Other test classes in the same package cover the forest types, the adaptive and hierarchical forests, the load balancer,
and the ghost layer. Run `rg -l "Forest" lucien/src/test` to list them. This document does not list them, so the list
does not go stale.

## What the tests show

- The test names show that entity insertion and removal, k-nearest and region queries, and concurrent operations run through
  the forest for each of the three index types. Assertions are in the test bodies, which this document does not summarize.
- The cross-type tests cover `TreeMetadata.TreeType` for the three types.

The tests do not show that the forest is correct under real distributed conditions, and they do not measure coverage.
For coverage numbers, run the JaCoCo report on a single module, on a lab host, following the project CLAUDE.md.

## Known gaps

- `TreeType.PYRAMID` is not used in `ForestMultiIndexTest`.
- The cross-type tests check that the types are accepted. They do not check query results for every type.

## See also

- [FOREST_MANAGEMENT_API.md](FOREST_MANAGEMENT_API.md)
- [TREE_BALANCING_API.md](TREE_BALANCING_API.md)
