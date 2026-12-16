# Sentry Module

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

Incremental 3D Delaunay tetrahedralization for tracking moving points in Luciferase.

## Overview

Sentry builds a 3D Delaunay tetrahedralization of a set of tracked points. Points are inserted one at a time (`MutableGrid.track`), located by a walk from a starting tetrahedron, and the mesh is restored to the Delaunay property with bistellar flips. When tracked points move, their coordinates are changed directly and `MutableGrid.rebuild` rebuilds the mesh from the current positions. Topology is kept, relative position is the goal, and exact geometry is not.

The module is small and self-contained. Its only consumer in the repository is the `portal` module, which imports `com.hellblazer.sentry.Grid`, `MutableGrid`, `Tetrahedron` and `Vertex` in its mesh explorer classes. Nothing else in the repository imports sentry, and the `cast` package has no consumer.

## Implementation details

- **Coordinates**: `Vertex` extends `javax.vecmath.Vector3f`, so coordinates are `float`.
- **Universe**: `Grid` builds an initial bounding tetrahedron from four corners at (±1, ±1, ±1) scaled by 2^24 (`Grid.java`, `SCALE`). `MutableGrid.track` returns `null` for a point outside that tetrahedron.
- **Predicates**: `Vertex.inSphere` and `Vertex.orientation` call `GeometryAdaptive` (module `common`). `GeometryAdaptive` evaluates a floating-point error bound first and recomputes only when the filter cannot decide (`GeometryAdaptive.java`, `inSphereAdaptive`). `Tetrahedron.orientation` uses `GeometryAdaptive.leftOfPlaneAdaptive`. The circumcenter and circumradius code uses plain double arithmetic from `Geometry`.
- **Memory**: `MutableGrid` allocates tetrahedra through a `TetrahedronAllocator`. The default strategy is `AllocationStrategy.POOLED`, which uses `TetrahedronPool`. The `sentry.allocation.strategy` system property can override it. `DIRECT` allocates each tetrahedron. A thread-local `TetrahedronPoolContext` gives flip code access to the active allocator.
- **Point location**: `Tetrahedron.locate` walks from a start tetrahedron through faces. `MutableGrid.locate` first asks a `LandmarkIndex` for a start tetrahedron and falls back to the walk from `last`.
- **Threading**: `MutableGrid` is not thread-safe. Its class Javadoc requires one thread or external synchronization. `FlipOptimizer` keeps its scratch state in a `ThreadLocal`.

## Architecture

Classes in `sentry/src/main/java/com/hellblazer/sentry/` (25 files, counted 2026-12-16):

```
com.hellblazer.sentry/
├── Grid.java                     # Base class: bounding tetrahedron, locate, iteration
├── MutableGrid.java              # Insertion (track), rebuild, flips, allocation strategy
├── Vertex.java                   # Vector3f point; one adjacent tetrahedron; implements Cursor
├── Tetrahedron.java              # Four vertices, four neighbours, flips, predicates
├── OrientedFace.java             # Abstract face of a tetrahedron; flip2to3 and flip3to2
├── FlipOptimizer.java            # Inlined flip2to3/flip3to2 with ThreadLocal scratch space
├── Cursor.java                   # Interface: location, moveBy/moveTo, neighbours
├── StarVisitor.java              # Functional interface for visiting a vertex star
├── V.java                        # Enum of the four vertex ordinals A, B, C, D
├── HilbertVertex.java            # Vertex subclass
├── LandmarkIndex.java            # Landmark tetrahedra used as walk start points
├── GridValidator.java            # Checks and repairs vertex-to-tetrahedron references
├── ValidationManager.java        # Mesh validation reports
├── TetrahedronAllocator.java     # Allocation interface
├── TetrahedronPool.java          # Object pool of tetrahedra
├── PooledAllocator.java          # Allocator backed by TetrahedronPool
├── DirectAllocator.java          # Allocator with no pooling
├── DirectAllocatorSingleton.java # Enum singleton of DirectAllocator
├── TetrahedronPoolContext.java   # Thread-local allocator and release collector
├── DeferredReleaseCollector.java # Collects tetrahedra marked for later release
└── cast/                         # Spatial publish/subscribe classes (no consumers)
    ├── AbstractSpatial.java
    ├── SpatialPublish.java
    ├── SpatialSubscription.java  # abstract
    ├── SphericalPublish.java
    └── SphericalSubscription.java
```

## Usage

### Tracking points

```java
import com.hellblazer.sentry.MutableGrid;
import com.hellblazer.sentry.Tetrahedron;
import com.hellblazer.sentry.Vertex;
import javax.vecmath.Point3f;
import java.util.Random;

var grid = new MutableGrid();
var random = new Random(42);

Vertex v = grid.track(new Point3f(10.0f, 20.0f, 30.0f), random);
float x = v.x;                       // Vector3f field
Tetrahedron t = v.getAdjacent();     // one tetrahedron that contains v

for (Vertex tracked : grid) {        // Grid implements Iterable<Vertex>
    System.out.println(tracked.x + " " + tracked.y + " " + tracked.z);
}
```

`MutableGrid` has no public removal method. The class does not support deleting a tracked vertex.

### Moving points

`Vertex.moveTo` and `Vertex.moveBy` change coordinates only. They do not update the mesh, so the Delaunay property can be violated until the mesh is rebuilt.

```java
for (Vertex v : vertices) {
    v.moveBy(new Point3f(dx, dy, dz));   // Tuple3f delta
}
grid.rebuild(random);                    // rebuilds the mesh from the current positions
```

`rebuild` throws `IllegalStateException` if a vertex cannot be located, which happens when a vertex has moved outside the bounding tetrahedron.

### Visiting a vertex star

`Vertex.visitNeighbors(StarVisitor)` visits the tetrahedra around a vertex. The visitor receives the centre vertex ordinal, the tetrahedron, and the other three vertices in counterclockwise order.

```java
v.visitNeighbors((center, t, a, b, c) -> {       // center is a V (A, B, C or D)
    // a, b and c are the other vertices of tetrahedron t
});
```

### Choosing an allocation strategy

```java
var pooled = new MutableGrid();                                    // POOLED is the default
var direct = new MutableGrid(MutableGrid.AllocationStrategy.DIRECT);
```

### Spatial publish and subscribe

The `cast` classes store a location, and the spherical classes add a radius. They do no lookups in the mesh.

```java
var publisher = new SphericalPublish(new Point3f(0, 0, 0), 10.0f);
var subscription = new SphericalSubscription(new Point3f(5, 5, 5), 5.0f);
```

## Degeneracies and limits

- **Degenerate tetrahedra**: `Tetrahedron.isDegenerate()` and `isNearDegenerate()` report them. Nothing prevents their creation. Symbolic perturbation is not implemented.
- **Coordinate range**: The bounding tetrahedron spans ±2^24 per axis. The coordinates themselves are `float`.
- **Vertex removal**: Not supported. No public method removes a tracked vertex.
- **Threading**: Single-threaded. See Implementation details.
- **Voronoi regions**: `Vertex.getVoronoiRegion()` returns the faces of the Voronoi cell around a vertex, computed from the star. `MutableGridTest.testVoronoiRegions` covers it. Whether that test passes was not checked for this revision.

## Integration

- **portal**: `GraphicsView`, `GridInspector`, `GridView` and related classes under `portal/src/main/java/com/hellblazer/luciferase/portal/mesh/explorer/` use `Grid`, `MutableGrid`, `Tetrahedron` and `Vertex`.
- **simulation and von**: no imports of sentry at this revision. The von package lives in `simulation`.

## Testing

Test sources are in `sentry/src/test/java/com/hellblazer/sentry/`. Counts on 2026-12-16: 32 Java files under `src/test` (including the `benchmark` package), and 83 `@Test` annotations in those files.

```bash
mvn test -pl sentry
mvn test -pl sentry -Dtest=RebuildTest
mvn test -pl sentry -Dtest=DelaunayValidationTest
mvn test -pl sentry -Dtest=RebuildPerformanceTest
mvn test -pl sentry -Dtest=AllocationPerformanceTest
```

Benchmarks are in `src/test/java/com/hellblazer/sentry/benchmark` and are described in `doc/perf/BENCHMARK_FRAMEWORK.md`.

## Dependencies

From `sentry/pom.xml`: `common` (provides `GeometryAdaptive` and `IdentitySet`; `javax.vecmath` comes in through `common`), `grpc`, and `slf4j-api`. Test scope: `logback-classic`, `junit-jupiter`, `jmh-core`, `jmh-generator-annprocess`.

## Further reading

- `doc/SENTRY_ARCHITECTURE.md`: architecture and flip sequences
- `doc/DELAUNAY_ALGORITHMS.md`: algorithm background
- `doc/DELAUNAY_INVARIANTS.md`: invariants checked by the tests
- `doc/perf/`: performance guides and benchmark framework

## License

AGPL-3.0. See [LICENSE](../LICENSE).
