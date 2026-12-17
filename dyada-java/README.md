# DyAda Java

**Last Updated**: 2026-12-16
**Status**: Active
**Owner**: Project Maintainers

DyAda Java is the Java implementation of dyadic adaptivity primitives in the Luciferase repository: level/index coordinates, Morton linearization, refinement descriptors, an adaptive mesh with entity tracking, coordinate transformations, and bit arrays. It is the Maven module `dyada-java` (artifact version 0.0.5-SNAPSHOT, JPMS module name `com.dyada`). The module has no dependency on other Luciferase modules.

## Overview

### Key mathematical concepts

- Dyadic adaptivity: each dimension can be refined to its own level. `LevelIndex` and `MultiscaleIndex` hold a level and an index per dimension.
- Morton order linearization: `MortonOrderLinearization` maps cells to a space-filling-curve index, and `MortonOptimizer` provides 2D and 3D bit-interleaving helpers.
- Hierarchical addressing: `RefinementDescriptor` and `Branch` describe the refinement tree that `SpatialDiscretizer` uses.
- Adaptive refinement: `AdaptiveMesh.refineAdaptively` applies an `AdaptiveRefinementStrategy` under `RefinementCriteria`.

## Key features

- Adaptive mesh refinement: `AdaptiveMesh` refines and coarsens cells with the bundled `ErrorBasedRefinement` and `GradientBasedRefinement` strategies or with your own strategy.
- Spatial discretization and queries: `SpatialDiscretizer` maps points to cells. `SpatialQueryEngine` answers range, radius, k-nearest-neighbor, cell and collision-candidate queries.
- Coordinate transformations: linear, affine, rotation, scaling, translation and composite transformations behind one interface.
- Bit arrays: `BitArray` is an immutable bit set. `OptimizedBitArray` is a mutable variant with cardinality, next-set-bit and range operations.
- Visualization data: the `visualization` packages hold data records and renderer interfaces. The module contains no renderer implementation.
- Profiling and benchmarks: `PerformanceProfiler`, `DyAdaBenchmark` (which has a `main` method) and `DyAdaCache`.

## Language and design notes

### Java features in use

- Records with validating compact constructors: `Coordinate`, `Bounds`, `CoordinateInterval`, `LevelIndex`, `MultiscaleIndex`, `RefinementCriteria`.
- One sealed hierarchy: `DyadaException` permits `DyadaTooFineException` and `InvalidLevelIndexException`.
- Nested records and enums carry results: `AdaptiveMesh.RefinementResult`, `AdaptiveMesh.MeshStatistics`, `AdaptiveRefinementStrategy.RefinementDecision`.

### Design patterns

1. Strategy: `AdaptiveRefinementStrategy` with `ErrorBasedRefinement` and `GradientBasedRefinement` as implementations.
2. Builder: `RefinementCriteria.Builder` and `CompositeTransformation.Builder`.
3. Static factories: `RefinementCriteria.errorBased(...)`, `LinearTransformation.scale(...)`, `AffineTransformation.translation(...)`, `SpatialQueryEngine.forBounds(...)`.
4. Immutable values: `BitArray.set` and `MultiscaleIndex.withLevel` return new instances. `AdaptiveMesh` and `SpatialQueryEngine` are mutable.

### Exceptions

- `DyadaException` (package `com.dyada.core.coordinates`) extends `Exception` and is sealed. Its permitted subclasses are `DyadaTooFineException` and `InvalidLevelIndexException`.
- `SpatialQueryException` (same package) extends `RuntimeException` and is not a `DyadaException`.
- `CoordinateTransformation.TransformationException` is a nested class of the transformation interface. The transformation methods declare it.
- `com.dyada.exceptions.TransformationException` is a separate top-level class. Nothing in the module imports it.

### Concurrency and caching

- `AdaptiveMesh` and `SpatialQueryEngine` store cells and entities in `ConcurrentHashMap`. `SpatialQueryEngine.QueryStats` counters are `synchronized`.
- `DyAdaCache` is a bounded cache. Build it with `DyAdaCache.create(maxSize, ttl)` for time-to-live expiry or `DyAdaCache.createLRU(maxSize)` for LRU eviction.
- `MortonOptimizer` has cached 2D and 3D encoders (`encode2DCached`, `encode3DCached`). Clear them with `clearCaches()`.

This file carries no benchmark figures. Run `DyAdaBenchmark` to measure on your own hardware.

## Architecture

### Package structure

Source counts on 2026-12-16: 56 Java types under `src/main/java/com/dyada`, plus `module-info.java`.

```
com.dyada
├── core/                              # MultiscaleIndex (record)
│   ├── coordinates/                   # Coordinate, Bounds, CoordinateInterval, LevelIndex,
│   │                                  # DyadaException, DyadaTooFineException,
│   │                                  # InvalidLevelIndexException, SpatialQueryException
│   ├── descriptors/                   # RefinementDescriptor, Branch, Grid
│   ├── linearization/                 # Linearization (interface), MortonOrderLinearization,
│   │                                  # LinearRange
│   └── bitarray/                      # BitArray
├── discretization/                    # SpatialDiscretizer, SpatialQueryEngine
├── refinement/                        # AdaptiveMesh, AdaptiveRefinementStrategy,
│                                      # ErrorBasedRefinement, GradientBasedRefinement,
│                                      # RefinementCriteria
├── transformations/                   # CoordinateTransformation (interface),
│                                      # LinearTransformation, AffineTransformation,
│                                      # RotationTransformation, ScalingTransformation,
│                                      # TranslationTransformation, CompositeTransformation
├── visualization/                     # BoundingBox, MeshRenderer, GridVisualizer,
│   │                                  # RefinementVisualizer, Renderable, RenderingProperties
│   └── data/                          # 13 records and interfaces: MeshVisualizationData,
│                                      # GridVisualizationData, RefinementVisualizationData, ...
├── performance/                       # DyAdaBenchmark, DyAdaCache, MortonOptimizer,
│                                      # OptimizedBitArray, ParallelDyAdaOperations,
│                                      # PerformanceProfiler
└── exceptions/                        # TransformationException (see Exceptions above)
```

`module-info.java` requires `java.base`, `java.desktop`, `java.management` and `org.slf4j`. It exports `core`, `core.coordinates`, `core.descriptors`, `core.linearization`, `core.bitarray`, `discretization`, `refinement`, `transformations`, `visualization`, `visualization.data`, `performance` and `exceptions`.

The `examples` directory holds two classes, `BasicMeshExample` and `TransformationExample`, outside `src/`.

## Quick start

### Mesh setup

```java
import com.dyada.core.coordinates.Bounds;
import com.dyada.refinement.AdaptiveMesh;

var bounds = new Bounds(new double[]{0.0, 0.0}, new double[]{10.0, 10.0});

// Arguments: bounds, initialResolution = 4, maxRefinementLevel = 8, minCellSize = 0.1
var mesh = new AdaptiveMesh(bounds, 4, 8, 0.1);
```

### Entity management

```java
import com.dyada.core.coordinates.Coordinate;

mesh.insertEntity("sensor1", Coordinate.of(2.5, 3.7));
mesh.insertEntity("sensor2", Coordinate.of(7.2, 1.8));
mesh.insertEntity("sensor3", Coordinate.of(5.0, 5.0));

mesh.updateEntityPosition("sensor1", Coordinate.of(3.0, 4.0));
boolean removed = mesh.removeEntity("sensor2");

var stats = mesh.computeStatistics();
System.out.printf("Active cells: %d, entities: %d, max level: %d%n",
    stats.activeCells(), mesh.getEntityCount(), stats.maxLevel());
```

`AdaptiveMesh.queryEntitiesInRange(center, radius)` returns the entity ids within a radius. `containsEntity` and `getEntityPosition` look up one entity. Use `SpatialQueryEngine` for range and nearest-neighbor queries.

### Adaptive refinement

```java
import com.dyada.refinement.ErrorBasedRefinement;
import com.dyada.refinement.GradientBasedRefinement;
import com.dyada.refinement.RefinementCriteria;

var criteria = RefinementCriteria.builder()
    .refinementThreshold(0.01)
    .coarseningThreshold(0.001)
    .maxRefinementLevel(10)
    .minRefinementLevel(2)
    .build();

// ErrorBasedRefinement(errorTolerance, refinementThreshold, coarseningThreshold)
var errorStrategy = new ErrorBasedRefinement(0.1, 0.05, 0.01);

// GradientBasedRefinement(gradientThreshold, refinementThreshold, coarseningThreshold)
var gradientStrategy = new GradientBasedRefinement(1.0, 0.5, 0.1);

var result = mesh.refineAdaptively(errorStrategy, criteria);
System.out.printf("Refined %d cells, %d new active cells%n",
    result.cellsRefined(), result.newActiveCells());
```

### Spatial discretization

```java
import com.dyada.core.coordinates.Coordinate;
import com.dyada.core.coordinates.CoordinateInterval;
import com.dyada.core.coordinates.LevelIndex;
import com.dyada.core.descriptors.RefinementDescriptor;
import com.dyada.discretization.SpatialDiscretizer;

var descriptor = RefinementDescriptor.regular(2, new int[]{4, 4});
var interval = CoordinateInterval.of(new double[]{0.0, 0.0}, new double[]{100.0, 100.0});
var discretizer = new SpatialDiscretizer(descriptor, interval);

LevelIndex cell = discretizer.discretize(Coordinate.of(25.7, 63.2));
```

### Spatial queries

```java
import com.dyada.core.coordinates.Coordinate;
import com.dyada.core.coordinates.CoordinateInterval;
import com.dyada.discretization.SpatialQueryEngine;

var engine = SpatialQueryEngine.<String>forBounds(
    CoordinateInterval.of(new double[]{0.0, 0.0}, new double[]{100.0, 100.0}), 6);

engine.insert("item1", Coordinate.of(25.0, 30.0));
engine.insert("item2", Coordinate.of(75.0, 60.0));

var region = CoordinateInterval.of(Coordinate.of(1.0, 1.0), Coordinate.of(4.0, 4.0));
var inRegion = engine.rangeQuery(region);
var inRadius = engine.radiusQuery(Coordinate.of(5.0, 5.0), 2.0);
var nearest = engine.kNearestNeighbors(Coordinate.of(25.7, 63.2), 5);
```

### Coordinate transformations

The transformation methods declare `CoordinateTransformation.TransformationException`, so the snippet below runs inside a method that declares it.

```java
import com.dyada.core.coordinates.Coordinate;
import com.dyada.transformations.AffineTransformation;
import com.dyada.transformations.CompositeTransformation;
import com.dyada.transformations.LinearTransformation;
import com.dyada.transformations.RotationTransformation;

// Scale by 2 in x and 3 in y
var scaling = LinearTransformation.scale(2.0, 3.0);
var scaled = scaling.transform(Coordinate.of(1.0, 1.0));

// Rotate 90 degrees counterclockwise
var rotation = RotationTransformation.rotation2D(Math.PI / 2);
var rotated = rotation.transform(Coordinate.of(1.0, 0.0));

// Scale, then rotate
var composite = CompositeTransformation.of(scaling, rotation);
var compositeResult = composite.transform(Coordinate.of(1.0, 1.0));

// Affine map: matrix plus translation
var affine = new AffineTransformation(
    new double[][]{{2.0, 0.0}, {0.0, 3.0}},
    new double[]{1.0, 1.0});
var affineResult = affine.transform(Coordinate.of(1.0, 1.0));
```

### Morton order

```java
import com.dyada.performance.MortonOptimizer;

long code = MortonOptimizer.encode2D(15, 23);
int x = MortonOptimizer.decodeX2D(code);   // 15
int y = MortonOptimizer.decodeY2D(code);   // 23
```

`MortonOrderLinearization` implements the `Linearization` interface. It linearizes a `LevelIndex` or a `Coordinate` at a given maximum level:

```java
import com.dyada.core.coordinates.Coordinate;
import com.dyada.core.linearization.MortonOrderLinearization;

var morton = new MortonOrderLinearization();
long index = morton.linearize(Coordinate.of(0.25, 0.75), (byte) 10);
```

### Bit arrays

```java
import com.dyada.core.bitarray.BitArray;

var a = BitArray.of(true, false, true, true, false);
var b = BitArray.of(5).set(1, true).set(3, true);

var and = a.and(b);
var or = a.or(b);
var xor = a.xor(b);
var not = a.not();

boolean bit2 = a.get(2);     // true
int setBits = a.count();     // number of set bits
a.stream().forEach(bit -> { /* process each bit */ });
```

Every operation returns a new `BitArray`. `a` and `b` are unchanged.

### Multiscale indices

```java
import com.dyada.core.MultiscaleIndex;
import com.dyada.core.coordinates.LevelIndex;

var index = new MultiscaleIndex(new byte[]{2, 4, 6}, new int[]{1, 7, 23});

LevelIndex levelIndex = index.toLevelIndex();
boolean uniform = index.isUniform();
byte level0 = index.getLevel(0);
int index1 = index.getIndex(1);

var relevelled = index.withLevel(0, (byte) 3);
var reindexed = index.withIndex(2, 45);
```

### Custom refinement strategy

`AdaptiveRefinementStrategy` has one abstract method. The `RefinementDecision` enum and `RefinementContext` record are nested in that interface, so an implementing class refers to them without a qualifier.

```java
import com.dyada.refinement.AdaptiveRefinementStrategy;
import com.dyada.refinement.RefinementCriteria;

import java.util.Map;

public final class ThresholdStrategy implements AdaptiveRefinementStrategy {
    private final double refineAbove;

    public ThresholdStrategy(double refineAbove) {
        this.refineAbove = refineAbove;
    }

    @Override
    public RefinementDecision analyzeCell(RefinementContext context,
                                          Map<String, Double> fieldValues,
                                          RefinementCriteria criteria) {
        double value = fieldValues.getOrDefault("field", 0.0);
        if (value > refineAbove) {
            return RefinementDecision.REFINE;
        }
        if (value < criteria.coarseningThreshold()) {
            return RefinementDecision.COARSEN;
        }
        return RefinementDecision.MAINTAIN;
    }
}
```

### Custom coordinate transformation

`CoordinateTransformation` has no default methods. An implementation must provide `transform`, `transformBounds`, `inverseTransform`, `inverse`, `compose`, `determinant`, `isIsometric`, `isConformal`, `isInvertible`, `getSourceDimension`, `getTargetDimension` and `getDescription`. For an affine map, use `AffineTransformation` or `LinearTransformation` instead of writing one.

### Caching and parallel helpers

```java
import com.dyada.performance.DyAdaCache;
import com.dyada.performance.ParallelDyAdaOperations;

import java.time.Duration;

var cache = DyAdaCache.<String, Integer>create(10_000, Duration.ofMinutes(10));
Integer length = cache.get("sensor1", key -> key.length());

int[] xs = {1, 2, 3};
int[] ys = {4, 5, 6};
long[] codes = ParallelDyAdaOperations.encodeMorton2DParallel(xs, ys);
```

### Benchmarks

```java
import com.dyada.core.coordinates.Coordinate;
import com.dyada.core.coordinates.CoordinateInterval;
import com.dyada.discretization.SpatialDiscretizer;
import com.dyada.performance.DyAdaBenchmark;

var discretizer = SpatialDiscretizer.forBounds(
    CoordinateInterval.unitCube(2), 6);
var point = Coordinate.of(0.3, 0.7);

var suite = new DyAdaBenchmark.BenchmarkSuite();
suite.runBenchmark("discretize", 1_000, () -> discretizer.discretize(point));
suite.printSummary();
```

## Build requirements

The module needs Java 25. `java.target.version` in the root `pom.xml` is 25, and the enforcer plugin requires Java 25 or later. The enforcer also requires Maven 3.9.1 or later.

The root `pom.xml` passes `--enable-preview` to the compiler and to the Surefire `argLine`. The Surefire `argLine` also adds `--add-modules jdk.incubator.vector` and `--enable-native-access=ALL-UNNAMED`.

### Dependencies

`dyada-java/pom.xml` declares these dependencies. Versions come from the root `pom.xml`.

| Dependency | Scope | Version |
| ---------- | ----- | ------- |
| `org.junit.jupiter:junit-jupiter` | test | 5.11.4 |
| `net.jqwik:jqwik` | test | 1.8.4 |
| `org.slf4j:slf4j-api` | compile | 2.0.16 |
| `ch.qos.logback:logback-classic` | compile | 1.5.13 |

The module pom also configures the JaCoCo Maven plugin 0.8.10. It runs `prepare-agent` and binds the `report` goal to the `test` phase.

## Build commands

Run the commands from the Luciferase repository root, or from `dyada-java/`.

```bash
# Compile the module
mvn -pl dyada-java clean compile

# Run all module tests
mvn -pl dyada-java test

# Run the jqwik property tests and the integration tests
mvn -pl dyada-java test -Dtest='*PropertyTest'
mvn -pl dyada-java test -Dtest='*IntegrationTest'

# Build the jar and install it to the local repository
mvn -pl dyada-java clean package
mvn -pl dyada-java install
```

The JaCoCo report is written under `dyada-java/target/site/jacoco` during `mvn test`.

## Testing

### Test counts (2026-12-16)

Counted from annotations in `dyada-java/src/test/java`: 38 Java files and 737 annotated test methods.

| Annotation | Count |
| ---------- | ----- |
| `@Test` | 685 |
| `@ParameterizedTest` | 25 |
| `@Property` (jqwik) | 27 |

Annotated methods per package: `core` 228 (11 files), `transformations` 186 (8), `performance` 117 (6), `refinement` 75 (5), `visualization` 90 (4), `discretization` 36 (2), `integration` 5 (1). Parameterized methods run once per argument set, so the number of executed cases is higher than 737.

### Test layout

- `com.dyada.core`: BitArray, coordinates, descriptors, linearization, `MultiscaleIndex`, and the coordinate property test.
- `com.dyada.transformations`: one test per transformation, plus `TransformationTestBase` and `InvertibleTransformationTestBase`, which hold shared checks.
- `com.dyada.refinement`: `AdaptiveMesh`, criteria and the refinement strategies.
- `com.dyada.discretization`: `SpatialDiscretizer` and `SpatialQueryEngine`. Both test classes contain jqwik `@Property` tests.
- `com.dyada.performance`: `DyAdaCache`, `MortonOptimizer`, `OptimizedBitArray`, `ParallelDyAdaOperations`, `PerformanceProfiler`.
- `com.dyada.visualization`: `BoundingBox` and the visualization data records.
- `com.dyada.integration`: `DyAdaIntegrationTest`, the end-to-end workflow test.

The jqwik property tests are `core/CoordinatePropertyTest`, `discretization/SpatialDiscretizerTest` and `discretization/SpatialQueryEngineTest`. The transformation tests share `TransformationTestBase` and `InvertibleTransformationTestBase`. Tolerances are literals in each test, and `1e-10` is the most common. Add a shared property helper only when two or more test classes need the same law check.

## Contributing

- The module lives in the Luciferase repository. Make changes there, under the repository's own contribution rules.
- Run `mvn -pl dyada-java test` before you push. Run the property tests when you change a `*Property*` class or a mathematical operation.
- Document concurrent behavior in the class Javadoc when you change the thread-safety of a class.
- The module pom has no coverage threshold and no formatter plugin. Match the style of the surrounding code.

## License

Licensed under AGPL v3.0. See the LICENSE file at the repository root.

## Related modules

- lucien: spatial indexing (Octree, Tetree, Prism) in the same repository.
- portal: JavaFX 3D visualization components.
- render: ESVO rendering with LWJGL.
- sentry: Delaunay tetrahedralization for kinetic point tracking.

## API reference

Run `mvn -pl dyada-java javadoc:javadoc` for generated API documentation. The module pom does not configure the Javadoc plugin, so Maven resolves its default version.

### Core classes

- `AdaptiveMesh`: adaptive refinement with entity tracking
- `Coordinate`: N-dimensional immutable coordinate
- `CoordinateInterval`, `Bounds`: axis-aligned regions
- `LevelIndex`, `MultiscaleIndex`: level and index addressing
- `SpatialDiscretizer`: maps points to cells
- `SpatialQueryEngine`: range, radius, k-nearest and cell queries
- `BitArray`: immutable bit array
- `OptimizedBitArray`: mutable bit array with cardinality and bit-scan operations

### Key interfaces

- `AdaptiveRefinementStrategy`: refinement strategy with the nested `RefinementDecision` and `RefinementContext` types
- `CoordinateTransformation`: transformation interface
- `Linearization`: linearization interface, implemented by `MortonOrderLinearization`

### Exceptions

- `DyadaException`: sealed base of `DyadaTooFineException` and `InvalidLevelIndexException`
- `SpatialQueryException`: runtime exception for invalid query parameters
- `CoordinateTransformation.TransformationException`: thrown by transformation methods

---

**Version**: 0.0.5-SNAPSHOT
**Java Version**: 25
