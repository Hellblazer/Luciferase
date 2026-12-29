# Luciferase

**Last Updated**: 2026-12-16

![Build Status](https://github.com/hellblazer/Luciferase/actions/workflows/maven.yml/badge.svg)

3D spatial indexing, collision detection, and visualization for Java 25.

## What It Does

Luciferase provides five spatial index types that partition 3D space for entity lookup, collision detection, ray casting, and nearest-neighbor search:

| Index | Geometry | Best For |
|-------|----------|----------|
| Octree | Cubic (Morton SFC) | Range queries, static scenes |
| Tetree | Tetrahedral (TM-index SFC) | High-density insertion, exact containment |
| SFCArrayIndex | Flat Morton array | Small static datasets |
| Prism | Triangular/linear | Terrain, stratified data |
| PyramidIndex | Hybrid pyramid cells (`PyramidKey`) | Joining hexahedral and tetrahedral partitions (RDR-010) |

Octree, Tetree, Prism, SFCArrayIndex and PyramidIndex all extend `AbstractSpatialIndex`. Keys go up to 21 refinement levels (`MortonCurve.MAX_REFINEMENT_LEVEL`, in the common module). The shared base class provides multi-entity locations, k-NN search, ray intersection and frustum culling.

### 12-DOP Exact Containment

The Tetree uses a 12-DOP (discrete oriented polytope) derived from the permutohedron structure of Kuhn/Freudenthal tetrahedra. The 6 axes {x, y, z, x-y, x-z, y-z} give exact containment tests with no multiplications and no extra storage.

| Operation | Method | Cost |
|-----------|--------|------|
| Point containment | `Tet.contains12DOP` | 11 ops |
| AABB-vs-tet intersection | `Tet.intersects12DOP` | 21 ops (12 comparisons, 9 subtractions) |
| Tet-vs-tet filter | `Tet.mayIntersectTet12DOP` | 18 ops (12 comparisons, 6 anchor differences). Conservative: it never reports a false negative, but it can report disjoint tets as intersecting (see Performance) |

See [12-DOP theory](lucien/doc/AABT_12DOP_EXACT_CONTAINMENT.md) and [slab ranges](lucien/doc/12DOP_SLAB_RANGES.md).

## Modules

The root `pom.xml` lists eight modules. The dependency graph below is taken from the `<dependencies>` of each module's `pom.xml`, counting only Luciferase modules.

```mermaid
graph TD
    portal[portal<br/>JavaFX visualization]
    simulation[simulation<br/>bubbles, migration, consensus]
    lucienDist[lucien-distributed<br/>gRPC balancing and ghost clients]
    render[render<br/>ESVO/ESVT, LWJGL, OpenCL]
    sentry[sentry<br/>Delaunay tetrahedralization]
    lucien[lucien<br/>spatial indexing]
    common[common<br/>collections, Clock, Morton curve]
    grpc[grpc<br/>protobuf definitions]

    portal --> sentry
    portal --> lucien
    portal --> common
    portal --> render
    simulation --> common
    simulation --> lucien
    simulation --> render
    simulation --> grpc
    simulation --> lucienDist
    lucienDist --> lucien
    lucienDist --> common
    lucienDist --> grpc
    render --> common
    render --> lucien
    sentry --> common
    lucien --> common
```

| Module | Description |
|--------|-------------|
| **common** | Clock interface, Morton curve, optimized collections (`FloatArrayList`, `OaHashSet`), geometry utilities, RD coordinate kernel (`RDGCoordinates`) |
| **lucien** | Core spatial indexing: Octree, Tetree, Prism, SFCArrayIndex, collision, forest, occlusion |
| **lucien-distributed** | gRPC client and server pieces for balancing and ghost exchange, split out of lucien |
| **render** | ESVO and ESVT voxel rendering, LWJGL and OpenCL paths |
| **sentry** | Delaunay tetrahedralization for kinetic point tracking |
| **portal** | JavaFX 3D visualization, mesh handling, spatial inspector |
| **simulation** | Distributed simulation bubbles, entity migration, VON perception (the `von` package), committee consensus |
| **grpc** | Protobuf definitions (`src/main/proto/lucien`): balance, committee, ghost, migration, von |

`dyada-java` (mathematical utilities and data structures) used to be a module of this repository; it now lives in its own repository, [Hellblazer/dyada-java](https://github.com/Hellblazer/dyada-java), and nothing here depends on it.

External dependencies: [gpu-support](https://github.com/Hellblazer/gpu-support) provides `resource` and `gpu-test-framework` (used by render). `e2e-test` is not a module in this repository.

## Requirements

- Java 25 (`java.target.version` in the root pom; the enforcer plugin requires JDK 25 or later)
- Maven 3.9.1 or later (enforced)
- JavaFX 25 (`javafx.version` follows `java.target.version`)
- LWJGL 3.3.6 (`lwjgl.version`)
- PrimeMover 1.0.6 (`prime-mover.version`)

## Build

```bash
git clone https://github.com/Hellblazer/Luciferase.git
cd Luciferase
mvn clean install
mvn test                          # default test cycle; @Tag("performance") tests are excluded
mvn test -pl lucien               # one module
mvn test -Pperformance            # runs the performance-tagged tests, except performance-long (about 8 minutes on 16 cores)
mvn test -Pperformance-long       # the multi-hour performance classes (tagged performance-long)
mvn test -pl lucien -Dtest=ClassName  # a tagged performance class by name, no profile needed
```

## Quick Start

```java
// Octree
var octree = new Octree<LongEntityID, String>(
    new SequentialLongIDGenerator(), 10, (byte) 10);

octree.insert(new Point3f(10, 20, 30), (byte) 5, "entity");
var neighbors = octree.kNearestNeighbors(new Point3f(10, 20, 30), 5, Float.MAX_VALUE);
var hits = octree.rayIntersectAll(new Ray3D(new Point3f(0, 0, 0), new Vector3f(1, 0, 0)));

// Tetree: exact tetrahedral containment
var tet = new Tet(0, 0, 0, (byte) 10, (byte) 0);
boolean inside = tet.contains12DOP(px, py, pz);                                // 11 ops
boolean intersects = tet.intersects12DOP(minX, minY, minZ, maxX, maxY, maxZ);  // six AABB bounds
```

## Performance

Figures come from [lucien/doc/PERFORMANCE_METRICS_MASTER.md](lucien/doc/PERFORMANCE_METRICS_MASTER.md). Each section of that file names its source and date. The figures depend on hardware.

| Benchmark | Result | Section of PERFORMANCE_METRICS_MASTER.md |
|-----------|--------|----------------|
| Tetree insertions vs Octree | 1.8x to 5.7x faster, 100 to 10,000 entities. History: 2025-08-03 run, which predates later code changes | "Octree, Tetree and Prism comparison (2025-08-03)", Insertion table |
| Octree range queries vs Tetree | 3.2x to 8.3x faster, same run. History | "Octree, Tetree and Prism comparison (2025-08-03)", Range query table |
| k-NN cache hit | No figure. The 50-102x of 2025-12-06 came from a cache that returned other points' answers (noted 2026-12-22); a hit now needs the same query point repeated with no write in between, and has not been re-measured | "k-NN results and caching (2025-12-06)" |
| 12-DOP tet-vs-tet filter (`mayIntersectTet12DOP`) | No speedup claim. The 27.5x figure compared a conservative filter with an exact SAT test, and no benchmark in the tree reproduces it | "12-DOP exact containment (RDR-002, March 2026)" |
| 12-DOP point containment | About 4.2 ns (11 ops). Unverified, as above | "12-DOP exact containment (RDR-002, March 2026)" |
| CI test jobs | 5 simulation test batches plus one job for the other modules, run in parallel; about 21 minutes end to end | [.github/CI_PERFORMANCE_METRICS.md](.github/CI_PERFORMANCE_METRICS.md); run 52406328352, 2026-12-28, made before the fifth batch became its own job |

## Simulation

The simulation module builds bubbles (`von.Manager`, `von.Bubble`, `bubble.EnhancedBubble`) that exchange messages over an in-process transport (`von.LocalServerTransport`) and keep ghost state with dead reckoning (`ghost.GhostStateManager`). Multi-node socket operation is not finished. `simulation/doc/ARCHITECTURE_DISTRIBUTED.md` gives the status of each layer.

Entity migration (`CrossProcessMigration`), the causality and scheduling classes, committee consensus (`ViewCommitteeConsensus`, `TopologyConsensusCoordinator`) and the VON join, move and leave protocols are library classes with tests. No code in `simulation/src/main` constructs them. Application code has to construct them.

The module also uses:

- Ghost messages in `grpc/src/main/proto/lucien/ghost.proto`.
- The `Clock` interface (`common/src/main/java/com/hellblazer/luciferase/common/time/Clock.java`) in place of direct system-time calls.
- PrimeMover 1.0.6 for bytecode-transformed discrete event simulation.

## Key Architecture

- Generic spatial index: `AbstractSpatialIndex<Key extends SpatialKey<Key>, ID, Content>`.
- Key types: `MortonKey` (Octree, SFCArrayIndex), `TetreeKey` (Tetree), `PyramidKey` (PyramidIndex), `PrismKey` (Prism).
- Storage: `ConcurrentSkipListMap` in `AbstractSpatialIndex`.
- Kuhn decomposition: six tetrahedra of types 0-5 tile each cube cell. `Tet.contains12DOP` is the coordinate-ordering test for each type. Type numbering matches t8code's dtet types.
- Tetrahedral refinement: `BeySubdivision` splits a tetrahedron into eight children.

## Documentation

| Category | Documents |
|----------|-----------|
| Architecture | [Architecture overview](ARCHITECTURE.md), [Lucien architecture](lucien/doc/LUCIEN_ARCHITECTURE.md), [Architecture summary](lucien/doc/ARCHITECTURE_SUMMARY.md), [CLAUDE.md](CLAUDE.md) |
| Spatial indexing | [12-DOP containment](lucien/doc/AABT_12DOP_EXACT_CONTAINMENT.md), [slab ranges](lucien/doc/12DOP_SLAB_RANGES.md), [S0-S5 subdivision](lucien/doc/S0_S5_TETRAHEDRAL_SUBDIVISION.md) |
| Performance | [Metrics master](lucien/doc/PERFORMANCE_METRICS_MASTER.md) |
| Testing | [Test framework guide](TEST_FRAMEWORK_GUIDE.md), [H3 determinism](simulation/doc/H3_DETERMINISM_EPIC.md) |
| Contributing | [Contributing](CONTRIBUTING.md), [Documentation standards](DOCUMENTATION_STANDARDS.md) |
| CI/CD | [Maven parallel CI](docs/MAVEN_PARALLEL_CI_OPTIMIZATION.md), [Dependency versions](docs/DEPENDENCY_VERSIONS_CONSOLIDATED.md) |
| Design records | [RDR-001](docs/rdr/RDR-001-axis-aligned-bounding-tetrahedra.md), [RDR-002](docs/rdr/RDR-002-12dop-exact-containment.md) |

## License

AGPL-3.0. See [LICENSE](LICENSE).

## Acknowledgments

- ESVO: Laine & Karras 2010, "Efficient Sparse Voxel Octrees"
- Tetrahedral indexing inspired by [t8code](https://github.com/DLR-AMR/t8code)
- 12-DOP containment: Kuhn/Freudenthal simplicial decomposition via the A₂ root system
