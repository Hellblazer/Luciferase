# Sentry Test Suite Overview

**Last Updated**: 2026-12-16
**Status**: Current

This describes the test classes in `sentry/src/test/java/com/hellblazer/sentry` and the methods they contain at HEAD. Method names were checked against the sources on 2026-12-16. The suite was not run for this revision, so no pass or fail results are recorded here.

## Test files

### MutableGridTest.java

Tests `MutableGrid` as a whole:

- `smokin()`: smoke test over a motion sequence
- `testBasicTracking()`: insertion and tracking
- `testContainment()`: points inside and outside the bounding tetrahedron
- `testDelaunayPropertySmallSet()`: Delaunay checks on a small point set
- `testRebuild()`: rebuild after vertices move
- `testTetrahedronProperties()`: per-tetrahedron checks
- `testVertexConnectivity()`: vertex neighbour relations
- `testLocationQueries()`: point location
- `testEdgeCases()`: collinear and coplanar input
- `testFlipOperations()`: flips keep the Delaunay property
- `testModeratePerformance()`: scaling at moderate size
- `testVoronoiRegions()`: Voronoi region output
- `testManualFlipValidation()`: hand-picked configurations

### DelaunayValidationTest.java

Delaunay checks with hand-computed configurations:

- `testRegularTetrahedron()`, `testCoSphericalPoints()`, `testGridPoints()`
- `testDegenerateCases()`, `testFlipScenarios()`, `testVertexMetrics()`, `testScalingBehavior()`

### FlipAlgorithmValidationTest.java

Flip-level tests:

- `test1to4Flip()`, `testFlipTopology()`, `testCascadingFlips()`, `testEarQueueManagement()`, `testDegenerateFlipCases()`
- `flip4to1` is exercised through a subclass that counts calls.

### VertexTest.java and TetrahedralizationTest.java

- `VertexTest.testFlip4to1` calls `flip4to1` directly.
- `TetrahedralizationTest` also calls `flip4to1`.

### Other test classes

`AggressiveReleaseTest`, `AllocationPerformanceTest`, `AllocationStrategyTest`, `CachedHilbertSortingTest`, `HilbertSortingTest`, `LandmarkIndexHullExitTest`, `OrientedFaceTest`, `RebuildPerformanceTest`, `RebuildTest`, `TestCases`, `TestTimeInsert`, `TetrahedronPoolTest`, `TetrahedronTest`, and `WalkingDistanceBenchmark` (a `main` class). The `benchmark` package is described in `benchmark/README.md`.

## Methods the tests rely on

Helper methods that exist for validation:

- `Tetrahedron`: `circumsphereRadius()`, `volume()`, `isDegenerate()`, `minDihedralAngle()`, `isDelaunay(Iterable<Vertex>)`, `getValidationMetrics()`
- `Vertex`: `getStarSize()`, `isOnConvexHull()`, `getAverageEdgeLength()`, `getValidationMetrics()`, `hasValidStar()`

## Validation approach

1. **Delaunay property**: for each tetrahedron, no other vertex lies inside its circumsphere.
2. **Topology**: neighbour links are symmetric, and each vertex's adjacent tetrahedron contains it.
3. **Geometry**: degenerate (near-zero volume) tetrahedra are reported.
4. **Flips**: each flip keeps the topology and the Delaunay property.

## Running

```bash
mvn test -pl sentry
mvn test -pl sentry -Dtest=MutableGridTest
mvn test -pl sentry -Dtest=DelaunayValidationTest
mvn test -pl sentry -Dtest=FlipAlgorithmValidationTest
mvn test -pl sentry -Dtest=MutableGridTest#testDelaunayPropertySmallSet
```
