# Luciferase Architecture Overview

**Last Updated**: 2026-12-16
**Status**: Current
**Owner**: Project Maintainers

This document gives a high-level overview of the Luciferase spatial data structure and visualization library. Counts were taken from the source tree on 2026-12-16 with grep and find. Performance figures keep their source document and date.

---

## Table of Contents

- [System Overview](#system-overview)
- [Module Architecture](#module-architecture)
- [Key Design Principles](#key-design-principles)
- [Spatial Indexing](#spatial-indexing)
- [Distributed Simulation](#distributed-simulation)
- [Rendering and Visualization](#rendering-and-visualization)
- [Cross-Cutting Concerns](#cross-cutting-concerns)
- [Architecture Decisions](#architecture-decisions)

---

## System Overview

Luciferase is a 3D spatial data structure library with these parts:

- Spatial indexing: Octree, Tetree, Prism, SFCArrayIndex and PyramidIndex, in the `lucien` module.
- Collision and occlusion: collision detection, continuous collision detection and dynamic scene occlusion culling, in `lucien`.
- Distributed simulation: bubbles, entity migration and committee consensus, in `simulation`, with gRPC balancing and ghost clients in `lucien-distributed`. Which parts run in a live bubble is described under Distributed Simulation.
- Rendering: ESVO and ESVT voxel rendering with LWJGL and OpenCL, in `render`.
- Visualization: JavaFX 3D views, meshes and a spatial inspector, in `portal`.
- Tetrahedralization: Delaunay tetrahedralization for kinetic points, in `sentry`.

### Target Use Cases

- Spatial simulations of many entities
- Distributed virtual environments
- Collision detection
- Voxel rendering on the GPU
- Kinetic point tracking and Delaunay tetrahedralization

---

## Module Architecture

The root `pom.xml` lists eight modules. The graph is drawn from the `<dependencies>` of each module's `pom.xml`, counting Luciferase modules only. Third-party dependencies are left out.

```mermaid
graph TD
    portal[portal<br/>JavaFX visualization]
    simulation[simulation<br/>bubbles, migration, consensus]
    lucienDist[lucien-distributed<br/>gRPC balancing and ghost clients]
    render[render<br/>ESVO/ESVT, LWJGL, OpenCL]
    sentry[sentry<br/>Delaunay tetrahedralization]
    lucien[lucien<br/>spatial indexing]
    common[common<br/>Clock, Morton curve, collections]
    grpc[grpc<br/>protobuf definitions]

    portal --> sentry
    portal --> lucien
    portal --> common
    portal --> render
    simulation --> common
    simulation --> lucien
    simulation --> render
    simulation --> grpc
    lucienDist --> lucien
    lucienDist --> common
    lucienDist --> grpc
    render --> common
    render --> lucien
    sentry --> common
    lucien --> common
```

`grpc` contains only `.proto` files and declares none. `common` declares no JavaFX or LWJGL dependency, and a `maven-enforcer-plugin` `bannedDependencies` rule (`ban-ui-toolkits`) fails the build if `org.openjfx:*` or `org.lwjgl:*` appears in the dependency tree of `common`, `lucien`, `lucien-distributed`, `sentry` or `simulation`, so none of them can pick up either. `simulation` reaches `render` and keeps both off its classpath through the exclusions on that dependency. `render` and `portal` carry both by design and have no rule.

### Module Dependencies

| Module | Luciferase dependencies | Purpose |
|--------|-------------------------|---------|
| **common** | none | `Clock` interface, `MortonCurve`, optimized collections, geometry utilities, RD coordinate kernel (`RDGCoordinates`) |
| **lucien** | common | Spatial indexes, collision, forest, occlusion, ghost layer logic |
| **lucien-distributed** | lucien, common, grpc | gRPC balancing and ghost exchange (client and server) |
| **render** | common, lucien | ESVO and ESVT rendering |
| **sentry** | common | Delaunay tetrahedralization, kinetic tracking |
| **portal** | sentry, lucien, common, render | JavaFX visualization, mesh generation |
| **simulation** | common, lucien, render, grpc | Distributed simulation, entity migration, bubbles, VON perception (`von` package) |
| **grpc** | none | Protocol buffer definitions (`src/main/proto/lucien`) |

`dyada-java`, the adaptive-refinement math library that used to be a module here, now lives in its own repository: [Hellblazer/dyada-java](https://github.com/Hellblazer/dyada-java). Nothing in this repository depends on it.

In `src/main`, only `portal` imports the `com.hellblazer.sentry` package, and only three of its files do: `GraphicsView`, `GridInspector` and `GridView` (grep, 2026-12-16). No other module's `src/main` imports it.

---

## Key Design Principles

### 1. Generic Spatial Index Design

Octree, Tetree, Prism, SFCArrayIndex and PyramidIndex all extend one generic base class:

```java
AbstractSpatialIndex<Key extends SpatialKey<Key>, ID, Content>
```

Most index logic (storage, k-NN, range queries, ray intersection, culling) lives in the base class. Each index supplies its key type: `MortonKey` (Octree, SFCArrayIndex), `TetreeKey` (Tetree), `PrismKey` (Prism) or `PyramidKey` (PyramidIndex).

### 2. Concurrency

- `ConcurrentSkipListMap` holds the spatial node storage in `AbstractSpatialIndex`.
- `CopyOnWriteArrayList` holds entity lists, which are iterated while other threads write.
- An injected `Clock` goes in a `final` field set by a constructor overload (see Deterministic Testing Infrastructure); a `volatile` field with a setter is the exception there.
- `synchronized` is still used in production code. A grep on 2026-12-16 found 166 lines in `src/main` across all modules that contain the keyword, excluding comment-only lines. The concurrent collections above are preferred where they fit, but this is not a ban.

### 3. Memory

- No FFM code. No file under any module's `src/main` imports `java.lang.foreign` (grep, 2026-12-16). `render/src/main/java/com/hellblazer/luciferase/esvo/gpu/GPUMemoryAccountant.java` names `MemorySegment` only in comments. It tracks a byte quota and creates no GPU handles. The GPU code uses the LWJGL OpenCL and OpenGL bindings; see `render/README.md`.
- Optimized collections: `FloatArrayList` and `OaHashSet` in `common`.
- Object pools: `ObjectPools` in `lucien/internal`.
- LITMAX/BIGMIN: the range query helper `LitmaxBigmin` in `lucien/sfc`.

### 4. Deterministic Testing

- `Clock` (`common/src/main/java/com/hellblazer/luciferase/common/time/Clock.java`): `currentTimeMillis()` is abstract, `nanoTime()` has a default, and `Clock.system()` and `Clock.fixed(long)` are factories.
- `TestClock`: there is no `TestClock` in main code. The one `TestClock` is `com.hellblazer.luciferase.common.time.TestClock`, in the `common` test-jar (`common/src/test/java/com/hellblazer/luciferase/common/time/TestClock.java`). A module uses it by adding `common` with `<type>test-jar</type>` and `<scope>test</scope>` to its test dependencies.

### 5. Distributed by Design

- Ghost layer: boundary entity state is kept per bubble. Which parts run in a live bubble is listed under Distributed Simulation.
- Migration: the two-phase protocol (prepare, then commit) is implemented by `CrossProcessMigration` and its message types. It is a library path; see Distributed Simulation.
- Bubbles: groups of interacting entities that tick on their own, driven by a `RealTimeController`.

---

## Spatial Indexing

### Lucien Module Architecture

288 Java files in 28 directories under `lucien/src/main/java` (299 on 2026-12-16, before 11 unreferenced classes were removed). The root package holds 38 files.

#### Core Spatial Index Types

| Type | Space-filling curve | Geometry | Use case |
|------|---------------------|----------|----------|
| Octree | Morton Z-curve | Cubic subdivision | General-purpose 3D indexing |
| Tetree | TM-index | Tetrahedral subdivision | Anisotropic data, mesh-aligned |
| Prism | Prism key (`PrismKey`) | Triangular/linear | Terrain, stratified data |
| SFCArrayIndex | Morton (flat, sorted array) | Cubic | Static or batch-loaded data |
| PyramidIndex | Pyramid key (`PyramidKey`) | Hybrid pyramid cells | Joins hexahedral and tetrahedral partitions (RDR-010) |

#### Key Components

Counts are files per package tree, from the 2026-12-16 recount.

- Entity management (`entity`, 16 files): entity lifecycle, multi-entity locations, ID generators.
- Collision (`collision`, 31 files including `ccd` and `physics`): shapes, continuous collision detection, physics constraints.
- Forest (`forest`, 35 files including `ghost`): multi-tree coordination and the ghost layer. The gRPC ghost client is in `lucien-distributed`.
- Balancing (`balancing`, 72 files including `fault`): tree balancing and fault detection. Partition recovery is stubbed; see below. The gRPC balancing client is in `lucien-distributed`.
- Occlusion (`occlusion`, 13 files): dynamic scene occlusion culling.
- Pyramid (`pyramid`, 10 files): hybrid pyramid cells that connect hexahedral and tetrahedral partitions (RDR-010).
- Tetree (`tetree`, 33 files including `internal`): `Tet`, `BeySubdivision`, `TetreeConnectivity` and related classes.

#### Fault Recovery

`balancing/fault` detects and reports partition faults: heartbeat, sync and barrier failure tracking, status transitions and forest health snapshots. Partition recovery is not a working feature. `DefaultPartitionRecovery`, `BarrierRecoveryImpl` and `CascadingRecoveryImpl` return a failed `RecoveryResult` unless `enableSimulatedRecovery()` is called on them, and then they run a simulated phase walk that restores no partition state. `lucien/doc/FAULT_TOLERANCE.md` has the details.

#### Performance Characteristics

The figures below come from [lucien/doc/PERFORMANCE_METRICS_MASTER.md](lucien/doc/PERFORMANCE_METRICS_MASTER.md), section "Octree, Tetree and Prism comparison (2025-08-03)". That run predates later code changes, so these are historical figures, not a current measurement.

- Insertion, Tetree against Octree: Tetree was 1.8x to 5.7x faster across 100 to 10,000 entities (Insertion table).
- Range queries, Octree against Tetree: Octree was 3.2x to 8.3x faster across the same entity counts (Range query table).

Keys use up to 21 refinement levels (`MortonCurve.MAX_REFINEMENT_LEVEL`).

Dynamic Scene Occlusion Culling is disabled by default (`DSOCConfiguration`, `enabled = false`). When enabled, `DsocController` disables it if it costs more than 20% overhead (`PERFORMANCE_THRESHOLD_MULTIPLIER = 1.2`). The Z-buffer ranges from 128x128 (`AdaptiveZBufferConfig.MINIMAL`) to 2048x2048 (`AdaptiveZBufferConfig.MAXIMUM`).

---

## Distributed Simulation

### Simulation Module Architecture

The `simulation` module runs on the PrimeMover discrete event simulation framework (1.0.6). Its classes are of two kinds. Some are constructed by the running bubble. Others are library classes that have tests but no construction site in `src/main`. `simulation/doc/ARCHITECTURE_DISTRIBUTED.md` has the full status table.

#### Constructed by the running bubble

- `von.Manager` builds bubbles, sends JOIN and LEAVE messages, and broadcasts MOVE through the transport registry. `von.NodeBootstrap` is the assembly seam for a node.
- `von.Bubble`, `bubble.EnhancedBubble` and `von.LocalServerTransport` (in-process transport) carry the bubble runtime.
- `EnhancedBubble` constructs a `BubbleGhostCoordinator`, which constructs a `GhostStateManager`. This is the ghost state with dead reckoning.
- Multi-node operation over the socket transport is not finished (`simulation/doc/ARCHITECTURE_DISTRIBUTED.md`).

#### Library classes (no construction site in `src/main`)

These classes have tests. A grep for `new X(` in `simulation/src/main` on 2026-12-16 finds no construction site in code for any of them. Where a match exists, it is in Javadoc:

- Migration: `CrossProcessMigration`, `EntityMigrationStateMachine`, `MigrationCoordinator`
- Causality and scheduling: `BucketScheduler`, `CausalRollback`, `EventReprocessor`, `FirefliesViewMonitor`
- Consensus and topology: `ViewCommitteeConsensus`, `TopologyConsensusCoordinator`, `BubbleDynamicsManager`
- VON protocols: `JoinProtocol`, `MoveProtocol`, `LeaveProtocol`, and `ghost.GhostSyncVONIntegration`

Application code that wants them must construct them itself. `simulation/doc/ARCHITECTURE_DISTRIBUTED.md` gives the status of each layer, and `simulation/doc/ADR_001_MIGRATION_CONSENSUS_ARCHITECTURE.md` records the migration consensus decision.

#### Entity migration

- `CrossProcessMigration` implements the two-phase protocol, prepare and then commit. Its message types are in `simulation/von/MigrationProtocolMessages.java`.
- `EntityMigrationStateMachine` has six states: `OWNED`, `MIGRATING_OUT`, `DEPARTED`, `GHOST`, `MIGRATING_IN` and `ROLLBACK_OWNED`. Listeners implement `MigrationStateListener`. A migration that times out or sees a view change rolls back, except that a view change leaves an outbound entity recovered from a log (no migration context) in `MIGRATING_OUT`. A rolled-back outbound entity returns to `OWNED` once the listeners have been told; an inbound one becomes `GHOST`. After `1 + maxRetries` rolled-back migrations (4 by default) an entity stays `OWNED` and is not sent again until `onViewChange()` or `resetRetries()`; nothing in `src/main` calls either yet (`Luciferase-ut59r`).
- The default migration timeout is 8 seconds (`EntityMigrationStateMachine.Configuration`, `migrationTimeoutMs = 8000`).
- `MigrationCoordinator` bridges the state machine and the two-phase protocol.
- `EventReprocessor` detects gaps with a default gap timeout of 30 seconds (`Configuration.gapTimeoutMs`), keeps a bounded lookahead window (100 to 500 ms in its class example), and replays events in causal order.

#### Scheduling

- `BucketScheduler` advances bubbles in 100 ms buckets (`BUCKET_DURATION_MS = 100`).
- `CausalRollback` keeps a checkpoint window of two buckets (`MAX_ROLLBACK_BUCKETS = 2`).

#### Deterministic Testing Infrastructure

The `Clock` interface is described under Key Design Principles, section 4. The H3 determinism epic, `simulation/doc/H3_DETERMINISM_EPIC.md`, records the design. Its own phase counts predate the recount below.

Raw time reads: on 2026-12-20, after bead `Luciferase-c79fg`, `src/main` outside `Clock.java` holds 57 raw reads of the wall or monotonic clock, all in 18 lucien files: 49 of `System.currentTimeMillis()` or `System.nanoTime()` and 8 of a no-argument `Instant.now()`, `LocalDateTime.now()` or similar. Render, portal, simulation, common, sentry, lucien-distributed and grpc have none. `NoRawSystemTimeGuardTest` in `common` scans every module in the root pom, comments and string literals excluded, and fails on a read that matches its patterns and is not in its allowance. The patterns are listed in the Javadoc of `NoRawSystemTimeGuardTest`, which is the one list; reflection and a runtime bean held in a variable are not matched. The allowance is a map from file to the exact count it may keep (`Clock.java` 3, and the lucien files for `Luciferase-mt7hi`). The allowance can only shrink: a file whose count drops below its entry fails the test until the entry is lowered.

Pattern (standard Clock injection for new code): a constructor overload that delegates with `Clock.system()`, and a `final` field.

```java
public class MyService {
    private final Clock clock;

    public MyService() {
        this(Clock.system());
    }

    public MyService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
    }

    public void doWork() {
        long now = clock.currentTimeMillis();  // NOT System.currentTimeMillis()
    }
}
```

A `volatile Clock` field with a `setClock` method is the form only where a class hierarchy cannot take the clock in a constructor (`AbstractOptimizationPipeline`); `DAGBuilder.withClock` is the builder form. Existing setter-style classes keep their setter.

#### Network Simulation

`FakeNetworkChannel` implements `BubbleNetworkChannel` for tests, with a configurable packet loss rate (`packetLossRate`) and a fixed latency in milliseconds (`networkLatencyMs`). It lives in the simulation module's test sources (`src/test/.../distributed/network`) and is not part of the shipped jar; `BubbleNetworkChannel.deliverPending()` is the production hook it uses to deliver queued messages on a node tick.

`GhostStateManager` (`ghost` package) holds boundary entity state and cross-bubble visibility.

---

## Rendering and Visualization

### ESVO and ESVT

ESVO (Efficient Sparse Voxel Octrees) is based on Laine & Karras 2010. ESVT (Efficient Sparse Voxel Tetrahedra) is a tetrahedral variant in the `esvt` packages.

The `render` module has 214 Java files in 36 directories under `src/main/java` (counted 2026-12-18).

#### ESVO Nodes and Traversal

- 8-byte unified node (`esvo/core/ESVONodeUnified.java`): a 32-bit child descriptor (leaf mask, child mask, child pointer) and a 32-bit contour descriptor (contour mask, contour pointer).
- Ray traversal: `esvo/traversal` (`StackBasedRayTraversal`).
- CPU reference: `esvo/cpu/ESVOCPUTraversal`.

#### GPU Path

- LWJGL and OpenCL kernels under `esvo/gpu` and `esvt/gpu`.
- GPU memory accounting in `esvo/gpu/GPUMemoryAccountant.java`.
- Multi-frame rendering and profiling (`esvo/gpu/profiler`).

### JavaFX Visualization (Portal)

Capabilities: 3D mesh generation and rendering, collision visualization, spatial index visualization, and interactive camera controls.

Components:

- `collision/CollisionVisualizer`, `collision/CollisionDebugViewer` and `collision/CollisionProfiler` show collisions.
- `collision/SpatialIndexDebugVisualizer` shows spatial indexes.
- `mesh` and `inspector` hold mesh handling and the spatial inspector.
- `web/SpatialInspectorServer` serves a web view of the spatial index.

---

## Cross-Cutting Concerns

### Concurrency Model

See Key Design Principles, section 2. Prefer the concurrent collections there; `synchronized` appears in production code.

### Error Handling

Logging uses SLF4J with Logback. Each class declares `private static final Logger log = LoggerFactory.getLogger(ClassName.class);`. Test sources in `lucien/src/test/resources` carry a `logback-test.xml`. SLF4J placeholders are `{}`. Python-style specifiers such as `{:.2f}` are not supported.

Precondition checks throw `IllegalArgumentException`.

### Performance Profiling

JMH benchmarks: `lucien/pom.xml` defines the `performance`, `performance-full` and related profiles. `lucien/doc/PERFORMANCE_METRICS_MASTER.md` is the record of figures.

### Testing Strategy

Unit tests: about 9,800 test annotation lines (`@Test`, `@ParameterizedTest`, `@RepeatedTest`, `@Property`, `@Example`) in 1,184 of the 1,323 Java files under `src/test` (grep, 2026-12-16). This counts annotations, not executed tests.

Integration tests: distributed scenarios and multi-bubble simulations in `simulation`.

Performance tests: tagged `@Tag("performance")` and run with `-Pperformance`. Tests tagged `@Tag("performance-long")` run with `-Pperformance-long`. The default test cycle excludes both (root `pom.xml`, `test.excluded.groups`).

Deterministic tests: `Clock`-based time control.

Flaky test handling uses `@DisabledIfEnvironmentVariable` with a reason that names the cause:

```java
@DisabledIfEnvironmentVariable(named = "CI", matches = "true",
    disabledReason = "Flaky: probabilistic test")
```

---

## Architecture Decisions

### Key Decisions

Spatial indexing:

- Generic `AbstractSpatialIndex<Key, ID, Content>` for code reuse.
- `ConcurrentSkipListMap` for node storage.
- Six-tetrahedron Kuhn decomposition of each cube cell, with tetrahedron types matching t8code's dtet types (RDR-010).
- Exact 12-DOP containment, from March 2026: `Tet.contains12DOP()` (11 ops) replaced the determinant-based test, `Tet.intersects12DOP()` (AABB against tet, 21 ops: 12 comparisons and 9 subtractions) replaced the SAT test for AABBs, and `Tet.mayIntersectTet12DOP()` (tet against tet, 18 ops: 12 comparisons and 6 anchor differences) is a conservative filter: it never misses an intersection, but it can report disjoint tets as intersecting.

Distributed simulation:

- `Clock` interface for deterministic testing (H3 epic).
- Two-phase protocol for entity migration, in the library path `CrossProcessMigration`.
- 100 ms bucket time coordination in `BucketScheduler`, a library class.
- Ghost layer for boundary synchronization, constructed by `EnhancedBubble`.

Rendering:

- ESVO 8-byte unified nodes (Laine & Karras 2010).
- Stack-based ray traversal.
- CPU reference implementation for validation.

Performance:

- GPU memory accounting by byte quota in `GPUMemoryAccountant`. There is no FFM code in `src/main`.
- Object pools for hot paths.
- Concurrent collections for shared state.

---

**License**: see the [LICENSE](LICENSE) file.
