# Prism spatial index tests

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This directory holds the JUnit tests for the prism spatial index (`lucien/src/main/java/com/hellblazer/luciferase/lucien/prism`). Counts below are grep counts of `@Test` and `@Tag("performance")` in the 30 Java files, taken on 2026-12-20. A grep count can include a commented-out annotation, so treat the totals as approximate.

## Test classes

| Area | Classes (`@Test` count) |
|------|-------------------------|
| Keys and SFC | `PrismKeyTest` (19), `PrismKeyTmSfcTest` (5), `PrismKeyVolumeTest` (1) |
| Triangle elements | `TriangleTest` (3), `TriangleTmSfcTest` (10), `TriangleBeyTypeTest` (12), `TriangleNeighborDeprecationTest` (1) |
| Subdivision and coverage | `PrismSubdivisionStrategyTest` (4), `PrismSubdivisionTilingTest` (6), `PrismFullCubeCoverageTest` (6), `PrismStackBuilderBothHalvesTest` (1), `PrismPhase4CompilationTest` (2) |
| Neighbors and queries | `PrismNeighborFinderTest` (5), `PrismCrossDiagonalNeighborTest` (5), `PrismCrossDiagonalQueryTest` (4), `PrismSpatialQueriesSimpleTest` (4), `PrismRayIntersectorTest` (10), `PrismSparseKnnCompletenessTest` (4), `PrismUnsupportedQueryTest` (1) |
| Collision, balancing, distribution | `PrismCollisionDetectorTest` (14), `PrismCollisionSweepTest` (7), `PrismBalancerTest` (2), `PrismDistributedTest` (7) |
| Comparisons and integration | `PrismVsOctreeComparisonTest` (5), `PrismVsTetreeComparisonTest` (5), `SimplePrismIntegrationTest` (10), `PrismCrossIndexCompatibilityTest` (5) |
| Stress and edge cases | `PrismStressTest` (9 in the default run, 2 tagged `performance`), `PrismEdgeCaseTest` (12), `PrismTest` (14) |

The total is 195 `@Test` matches across the 30 files.

## Performance tagging

Seven files carry `@Tag("performance")`: `PrismCollisionDetectorTest`, `PrismDistributedTest`, `PrismStressTest`, `PrismTest`, `PrismVsOctreeComparisonTest`, `PrismVsTetreeComparisonTest` and `SimplePrismIntegrationTest`. In `PrismTest` the tag sits on one method, and in `PrismStressTest` on two, not on the class. The tag marks tests that are timing-sensitive, and the default test cycle excludes them.

The default exclusion comes from `${test.excluded.groups}`, which the root `pom.xml` sets to `performance` (line 23). The surefire block in `lucien/pom.xml` reads that property. Passing `-DexcludedGroups=performance` on the command line does not change the exclusion, because the pom sets `excludedGroups` explicitly. The exclusion is already the default, so no flag is needed.

## Running the tests

Run the prism tests in the default cycle, which skips the performance-tagged methods and classes:

```bash
mvn test -pl lucien -Dtest='Prism*Test'
```

Run only the performance-tagged tests with the `performance` profile:

```bash
mvn test -pl lucien -Pperformance -Dtest='Prism*Test'
```

These commands were written from the pom and the test names. They have not been run from this README on 2026-12-16.

A single class works the same way, for example `mvn test -pl lucien -Dtest=TriangleTest`.

## Timing expectations

No benchmark in this directory produces per-call timings for the SFC and geometry operations. Timing-sensitive checks live in the performance-tagged tests listed above.

The same tagging pattern is used for `TetreeLocateMethodTest.testPerformanceImprovement` in the tetree tests.
