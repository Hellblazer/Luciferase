# CLAUDE.md

**Last Updated**: 2026-12-16
**Status**: Current

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Session Initialization

First, read the MCP guide: memory-bank-mcp:memory_bank_read({projectName: 'MCP_Documentation', fileName: 'complete-mcp-guide.md'})
<!-- UNVERIFIED on 2026-12-16: no memory-bank-mcp server is configured in ~/.claude.json, ~/.claude/settings.json or the project .mcp.json, and no memory_bank tools are listed in this session. Confirm the server exists, then keep or delete this line. -->


Spawn multiple parallel subtasks of claude whenever applicable. Leverage the capabilities of the configured MCP servers where applicable.

## Build Commands

- **Build the project**: `mvn clean install`
- **Run tests**: `mvn test`
- **Run a specific test**: `mvn test -Dtest=ClassName`
- **Skip tests during build**: `mvn clean install -DskipTests`

## Quick Commands

- **Run specific module tests**: `mvn test -pl <module-name>`
- **Performance benchmarks**: `mvn test -Pperformance` (excludes `performance-long`; `mvn test -Pperformance-long` runs those)
- **Specific benchmark**: `mvn test -pl lucien -Dtest=OctreeVsTetreeVsPrismBenchmark`
- **Single test without retries**: `mvn test -pl <module> -Dtest=TestName -Dsurefire.rerunFailingTestsCount=0`
- **Check compilation errors**: Use `mcp jetbrains.findProjectProblems` (no need to compile when IDE is available)
- **Run PrimeMover demos**: `mvn process-classes exec:java -pl simulation -Dexec.mainClass=ClassName -Dexec.args="args"` (process-classes phase required for bytecode transformation)

## CI/CD

The project uses **parallel GitHub Actions workflow** for fast feedback:

- **Total Runtime**: 9-12 minutes (vs 20-30+ min sequential)
- **Compile**: 54 seconds (Maven Central first optimization)
- **Architecture**: 1 compile job + 5 simulation test batches + test-other-modules (6 parallel test jobs) + 1 aggregator (`build-status`)
- **Test Distribution** (batch contents in `TEST_FRAMEWORK_GUIDE.md`; durations from the 2026-01-13 runs in `.github/CI_PERFORMANCE_METRICS.md`):
  - test-batch-1 (`-Pci-batch-1`): bubble, behavior, metrics, validation, tumbler, viz, spatial, lifecycle, config, events - 1 min
  - test-batch-2 (`-Pci-batch-2`): von, transport, integration, topology, animation, entity, persistence, scheduling, tick - 8-9 min
  - test-batch-3 (`-Pci-batch-3`): causality, distributed/migration, distributed/grid - 4-5 min
  - test-batch-4 (`-Pci-batch-4`): distributed, distributed/integration, distributed/network, delos - 8-9 min
  - test-batch-5 (`-Pci-batch-5`): consensus, ghost - 45-60 sec
  - test-other-modules: grpc, common, lucien, lucien-distributed, sentry, render, portal, dyada-java - 3-4 min (the geometry module is in no job)

**Performance Metrics**: See `.github/CI_PERFORMANCE_METRICS.md`
**Implementation Details**: See `simulation/doc/TECHNICAL_DECISION_PARALLEL_CI.md`

**Key Optimization**: Maven repositories reordered to place Maven Central first, avoiding 10-12 minute GitHub Packages dependency resolution timeouts.

## Requirements

- Java 25 (no `src/main` file imports `java.lang.foreign` as of 2026-12-16; the FFM API is not in use)
- Maven 3.9.1+
- JavaFX 25 (for visualization)
- LWJGL 3 (for OpenGL rendering)
- Project is licensed under AGPL v3.0

## Logging

The project uses SLF4J for logging with Logback as the implementation:

- Main implementation classes use `private static final Logger log = LoggerFactory.getLogger(ClassName.class);`
- Test classes have logback-test.xml configuration in `lucien/src/test/resources/`
- Debug logging enabled for spatial index operations, performance metrics, and construction progress
- Test and benchmark classes retain System.out for direct console output
- **Important**: SLF4J doesn't support Python-style format specifiers like {:.2f}, use correct SLF4J format specifiers

## Architecture Overview

Luciferase is a 3D spatial data structure and visualization library with these core modules:

### Module Structure

| Module | Description |
| -------- | ------------- |
| **common** | `Clock` interface, `MortonCurve`, optimized collections (`FloatArrayList`, `OaHashSet`), geometry utilities |
| **grpc** | Protocol buffer definitions (`src/main/proto/lucien`: balance, committee, ghost, migration); no Java sources |
| **lucien** | Core spatial indexing (Octree, Tetree, SFCArrayIndex, Prism, Pyramid) - 299 Java files, 28 directories |
| **lucien-distributed** | gRPC balancing and ghost-exchange clients and servers (12 Java files) |
| **geometry** | RD coordinate utilities (one class) |
| **render** | ESVO and ESVT rendering with LWJGL and OpenCL paths - 264 Java files |
| **sentry** | Delaunay tetrahedralization for kinetic point tracking |
| **portal** | JavaFX 3D visualization and mesh handling - 130 Java files |
| **simulation** | Distributed simulation with deterministic testing support (Clock interface) - 321 Java files |
| **dyada-java** | Mathematical utilities and data structures - 57 Java files |

Counts are main-source `.java` files, recounted 2026-12-16. The module list is from the root `pom.xml` `<modules>` section.

> **Note**: `von` is a package inside the simulation module (not a separate module). `gpu-test-framework` and `resource` are external dependencies from `com.hellblazer.gpu-support`. `e2e-test` does not exist in this repository.

### Lucien Module - Spatial Indexing

**Total**: 299 Java files in 28 directories under `lucien/src/main/java` (recounted 2026-12-16 with find; the previous figure of 267 was from 2026-05-24).

Counts below are files per package tree, recounted 2026-12-16. The number after "+" is the files in the subpackage.

- **Root Package** (39 classes): Core abstractions, spatial types, geometry utilities, performance optimization
- **Entity Management** (`entity`, 16 classes): Complete entity lifecycle management
- **Octree** (`octree`, 5 + internal/1 = 6 classes): Morton curve-based cubic subdivision
- **Tetree** (`tetree`, 32 + internal/1 = 33 classes): Tetrahedral subdivision with six Kuhn types (0-5), 21-level support
- **Prism** (`prism`, 9 classes): Anisotropic spatial subdivision with triangular/linear elements
- **Pyramid** (`pyramid`, 10 classes): Hybrid pyramid cells that connect hexahedral and tetrahedral partitions (RDR-010)
- **SFC** (`sfc`, 5 classes): SFCArrayIndex flat Morton-sorted array, LITMAX/BIGMIN optimization
- **Collision** (`collision`, 20 direct, 31 with ccd, physics and physics/constraints): Collision detection with CCD and physics subpackages
- **Balancing** (`balancing`, 32 direct + fault/40 = 72 classes): Tree balancing strategies and fault-recovery subsystem. The gRPC balancing client (`GrpcBalanceExchange`, `BalanceCoordinatorClient`, `BalanceCoordinatorServer`) lives in the **lucien-distributed** module, not lucien.
- **Visitor** (`visitor`, 6 classes): Tree traversal visitor pattern
- **Forest** (`forest`, 22 + ghost/13 = 35 classes): Multi-tree coordination, ghost layer, distributed support. The gRPC ghost client (`forest/ghost/grpc`) lives in the **lucien-distributed** module, not lucien.
- **Neighbor** (`neighbor`, 3 classes): Topological neighbor detection
- **Cache** (`cache`, 5 classes): KNN result cache with version-tracked invalidation
- **Occlusion** (`occlusion`, 13 classes): Dynamic Scene Occlusion Culling (DSOC) with adaptive Z-buffer
- **Cull** (`cull`, 3 classes): Frustum and visibility culling
- **Debug** (`debug`, 4 classes): Debugging utilities for all spatial index types
- **Internal** (`internal`, 5 classes): Entity caching and object pool utilities (`ObjectPools`)
- **Geometry** (`geometry`, 1 class): AABB intersection utilities
- **Migration** (`migration`, 1 class): Spatial index type conversion utilities
- **Profiler** (`profiler`, 1 class): Performance profiling utilities
- **SIMD** (`simd`, 1 class): SIMD-accelerated geometry primitives

### Key Architecture (Current State)

- **Generic SpatialKey Design**: `AbstractSpatialIndex<Key extends SpatialKey<Key>, ID, Content>` with type-safe spatial keys
- **Key Types**: `MortonKey` for Octree and SFCArrayIndex, `TetreeKey` for Tetree, `PrismKey` for Prism, `PyramidKey` for the pyramid index - all implement `SpatialKey<Key>`
- **Shared logic**: most index logic lives in `AbstractSpatialIndex` (the former "95%" figure was not re-measured on 2026-12-16)
- **Thread-Safe**: ConcurrentSkipListMap for ordered concurrent access (`AbstractSpatialIndex`)
- **Multi-Entity Support**: Multiple entities per spatial location with CopyOnWriteArrayList
- **Feature Complete**: Ray intersection, collision detection, frustum culling, spatial range queries, k-NN search
- **12-DOP tests**: `contains12DOP` (point in tet, exact, 11 ops) and `intersects12DOP` (AABB vs tet, exact, 21 ops: 12 comparisons and 9 subtractions) are exact. `mayIntersectTet12DOP` (tet vs tet, 18 ops) is a conservative filter: it never misses an intersection but reports some disjoint pairs as intersecting, because edge-edge separating axes are not tested (bead `Luciferase-qv0vf`). No speedup is claimed for it. See `lucien/doc/AABT_12DOP_EXACT_CONTAINMENT.md` and `lucien/doc/12DOP_SLAB_RANGES.md`

### Critical Context Files

When working with Octree implementation, use the C++ code in the Octree directory at the repository root as the reference implementation.

The Java implementation uses a unified generic architecture:

- **Generic Base**: `AbstractSpatialIndex<Key extends SpatialKey<Key>, ID, Content>`
- **Type-Safe Keys**: `MortonKey` (Octree) and `TetreeKey` (Tetree) provide spatial indexing
- **Shared Operations**: ConcurrentSkipListMap storage, k-NN search, range queries, collision detection
- **Multi-Entity Support**: Built-in support for multiple entities per spatial location
- **Update Operations**: Efficient entity movement and spatial reorganization
- **Code Reuse**: most functionality is shared through generic inheritance

For accurate architecture documentation, see:

- `lucien/doc/LUCIEN_ARCHITECTURE.md` - Complete architecture overview
- `lucien/doc/ARCHITECTURE_SUMMARY.md` - Complete class inventory
- `lucien/doc/PERFORMANCE_METRICS_MASTER.md` - Current performance metrics
- `render/src/test/java/com/hellblazer/luciferase/esvo/ESVO_COMPLETION_SUMMARY.md` - ESVO implementation status (this file is in the test tree; `render/doc/` does not exist)

Active remediation backlog:

- `lucien/doc/SUBSTANTIVE_CRITIQUE_2026-06-02.md` - Full reference for the 2026-06-02 8-agent substantive critique of lucien (20 Critical / 38 Significant). Tracking epic `Luciferase-yzrg0`, bead label `critique-2026-06-02` (`bd list --label=critique-2026-06-02 --limit 0`). Cross-cutting themes: Clock-injection violations (175 direct system-time call sites across src/main outside common on 2026-12-16, 48 in lucien; bead `mt7hi`), hollow balancing/fault recovery stubs (`yogvu`), vacuous tests, RDR-004-class ghost silent-data-loss (`c1ka5`/`7pias`). The T3 indexing and catalog tumbler are not verified here.

Historical reference:

- `HISTORICAL_FIXES_REFERENCE.md` is not in the repository as of 2026-12-16. Restore it or remove this entry.

### Dependencies

- **JavaFX 25**: For 3D visualization
- **LWJGL 3**: OpenGL, GLFW, OpenCL bindings
- **javax.vecmath**: Vector mathematics
- **gRPC/Protobuf**: For distributed communication
- **JUnit 5**: Testing framework
- **JMH**: Benchmarking framework
- **PrimeMover**: Custom simulation framework dependency

## PrimeMover 1.0.6 Upgrade

**Current Version**: 1.0.6 (updated from 1.0.5, January 2026)

**Key Improvements in 1.0.6**:
- **Clock Drift Fixes**: InjectableClockTest now passing, improved deterministic time handling
- **Virtual Time Improvements**: Enhanced RealTimeController with better synchronization
- **Bytecode Transformation Enhancements**: Improved ClassFile API transformation reliability and performance
- **Better Error Handling**: Improved exception propagation in event evaluation

**Configuration** (in pom.xml):
```xml
<prime-mover.version>1.0.6</prime-mover.version>
```

**Usage in Simulation Module**:
- `RealTimeController`: Wall-clock-correlated simulation timing
- `Kronos.sleep()` / `Kronos.blockingSleep()`: Deterministic time advancement
- `@Entity` annotation: Transform classes into simulation entities
- `@Blocking`: Mark methods as blocking with continuation support

**See Also**: Prime-Mover GitHub repository for complete documentation and examples

## Performance Testing

- **Process**: Follow `lucien/doc/PERFORMANCE_METRICS_MASTER.md` for standardized benchmarking
- **Run benchmarks**: `mvn clean test -Pperformance` (tagged `performance` classes except `performance-long`; about 8 minutes on 16 cores, some tests currently fail)
- **Long classes**: `mvn test -Pperformance-long` (tagged `performance-long`, 4 hour timeout)
- **One class**: `mvn test -pl lucien -Dtest=ClassName` runs a tagged class with no profile
- **Full workflow**: `mvn clean verify -Pperformance-full` is known not to produce metrics (bead `ro3k6`)
- **Key benchmark**: Run `OctreeVsTetreeBenchmark` for comparative metrics
- **Important**: Disable Java assertions when running performance tests to reduce overhead
- **Last recorded comparison** (2025-08-03 table in PERFORMANCE_METRICS_MASTER.md, not re-measured since): Tetree 1.8x-5.7x faster for insertion, Octree 3.2x-8.3x faster for range queries

## Critical Architecture Notes

### Geometric Distinctions

**CUBE vs TETRAHEDRON Center Calculations:**

- **CUBE CENTER**: `origin.x + cellSize / 2.0f` (simple offset from origin)
- **TETRAHEDRON CENTROID**: `(v0 + v1 + v2 + v3) / 4.0f` (average of 4 vertices)
- **NEVER** use cube center formula for tetrahedron calculations
- **ALWAYS** use `tet.coordinates()` to get actual tetrahedron vertices for centroid calculation
- **Octree uses cubes**: center = origin + cellSize/2 in each dimension
- **Tetree uses tetrahedra**: centroid = average of the 4 vertices from tet.coordinates()

### S0-S5 Tetrahedral Subdivision

- **S0-S5 Pattern**: 6 tetrahedra perfectly tile a cube using specific vertex combinations
- **Coordinate System**: All types share V0 (origin) and V7 (opposite corner)
- **Containment**: Uses `contains12DOP()` — 11-op coordinate ordering test based on Kuhn simplex vertex geometry; no mirroring needed, each type is a simple 2-comparison ordering test
- **Reference**: `lucien/doc/AABT_12DOP_EXACT_CONTAINMENT.md`
- **Location**: Tet.java coordinates() method
- **Validation**: No test named `TetS0S5SubdivisionTest` exists (checked 2026-12-16). The subdivision is checked by `T8codeDtetOracleTest` (`lucien/src/test/java/com/hellblazer/luciferase/lucien/tetree/`), an independent t8code port.

### TET SFC Level Encoding

- **consecutiveIndex()** method: Builds the SFC index by encoding the path from root, adding 3 bits per level
- **Returns**: long, O(1) with caching, unique only within a level
- **tmIndex()**: Returns TetreeKey, O(level) due to parent chain walk, globally unique across all levels
- **Performance Impact**: tmIndex() is O(level), cannot be fixed (required for global uniqueness)

### Tet type numbering: aligned to t8code dtet (RDR-010 Luciferase-4pd, supersedes Findings #15/#16)

**Luciferase `Tet` type k IS t8code dtet type k** — identical in geometry (`coordinates()` uses the t8code ei/ej Kuhn formula, v3 = opposite cube corner) AND connectivity (`PARENT_TYPE_TO_CHILD_TYPE` = t8code `type_of_child`, `CID_TYPE_TO_PARENTTYPE` = t8code `t8_dtet_cid_type_to_parenttype`). The old S0-S5 labeling and the `T8_TO_LUC`/`LUC_TO_T8` translation arrays were **DELETED** (commit 59bce4a3). When porting t8code pyramid/dtet tables, consume their typed values **directly — no translation**.

- Per-type interior ordering (matches `contains12DOP`/`coordinates()`): t0 x≥z≥y, t1 x≥y≥z, t2 y≥x≥z, t3 y≥z≥x, t4 z≥y≥x, t5 z≥x≥y.
- **Type is computed by an UPWARD walk** via `TetreeConnectivity.CID_TYPE_TO_PARENTTYPE[cubeId][type]` (in `computeType`, `computeParentType`, `consecutiveIndex`, `tmIndex`). Do **NOT** reintroduce the old downward root-trace (`TYPE_CID_TO_BEYID[parentType][cubeId]` → `PARENT_TYPE_TO_CHILD_TYPE`): it mis-indexed the bey table by parent type and was not t8code-consistent (it produced wrong types at depth ≥ 2 in `tmIndex`/`locatePointS0Tree` — caught by review, now fixed).
- Finding #16's Bey-subdivision divergence is **RESOLVED**: the subdivision now matches t8code exactly (verified by `T8codeDtetOracleTest`, an independent t8code port checking coords/child/parent over a DFS). Multi-level t8code tables now apply directly.
- **Deep cross-shape is IMPLEMENTED (not guarded).** Deep pyramid-rooted tet `faceNeighborElement` (`l > minTetLevel`) is implemented via the ported `t8_dpyramid_tet_boundary` corner-walk (`Tet.tetBoundary`, cjwr A), deep tet SFC keys (`encode(Tet)`/`elementFromKey` accept `minTetLevel < level`, cjwr B), and full-depth edge/vertex neighbors (`allShapeNeighbors`, 2l04). There is **no fail-loud guard** — the earlier "deferred to a separate RDR" framing was superseded by `Luciferase-4pd` (tet type alignment). Shallow (`l == minTetLevel`) cross-type face neighbors are also supported.
- **Scope caveat (infrastructure-only — RDR-012 D2 decided):** the deep-tet path is validated topology but **not consumed in production** — `PyramidIndex`'s locate stops at the shallowest tet leaf, so deep tet keys are never inserted by normal index operation. It is reachable only via direct refinement / tests. **RDR-012 (accepted 2026-05-31) decided D2: keep it infrastructure-only** (no productionization absent a deep-insertion workload; D1 reopen-only). The shallow-only-live contract is now pinned by `PyramidBoundaryPinningTest` (D2.2) — locate/insert never emits a tet with `0 ≤ minTetLevel < level`. The pyramid-source face path has an independent t8code parity oracle (`T8codeDpyramidFaceOracleTest`, RDR-012 D0.2); the deep tet-return branch oracle is RDR-012 D3.1 (`Luciferase-dk12`). Port baseline: t8code `main@76a5347b` (Feb 2024).

### Face-neighbor testing caveat (non-conforming SFC)

`Tet.faceNeighbor()` returns the **non-conforming Bey-SFC face neighbor**, which shares **0–3 vertices** with the tet (e.g. pure type 0: face 0 shares 1 vertex, face 3 shares 0). It is NOT a conforming shared-triangle neighbor.

- **Never** validate tet face neighbors with a "shares ≥3 vertices" geometric assertion — even pure-Tetree tets violate it. (This produced a false "confirmed bug" during RDR-010 q3p Phase D.)
- **Pyramid** faces ARE conforming (each shared by exactly two cells in the hybrid partition), so the ≥3-shared / ≥4-for-quad-base check IS valid for `Pyramid.faceNeighbor`.
- The correct validation for face neighbors (tet or cross-shape) is **reciprocity / involution**: `neighbor(neighbor(e, f).dualFace) == e`, exercised by DFS over a refined tree — this is the pattern t8code's own `t8_gtest_face_neigh.cxx` uses.

### Concurrent Architecture

- **Storage**: Single ConcurrentSkipListMap for thread-safe operations
- **Entity Storage**: CopyOnWriteArrayList for thread-safe iteration (15 files in lucien/src/main use it)
- **ObjectPools** (`lucien/internal/ObjectPools.java`): object reuse to reduce GC pressure. The list of callers (k-NN, collision, ray intersection, frustum culling) was not re-verified.
- The "54-61% memory savings" and "lock-free entity updates" statements were removed on 2026-12-16: neither figure nor the lock-free design appears in the sources checked.

### T8code Partition Limitation — CLOSED via PyramidIndex (RDR-010)

- **Historical**: plain t8code tetrahedra do not tile a cube on their own (~48% gaps / ~32% overlaps); long treated as a fundamental limitation.
- **Closed (RDR-010, 2026-05-30)**: the hex↔tet partition gap is closed by the **hybrid pyramid construction** (Knapp 2026). `PyramidIndex` (pyramid SFC, `PyramidKey`) is the hex↔tet transition primitive, with cross-shape pyramid↔tet neighbor finding + distributed ghost wiring (pi1.5) and shape-aware Forest partition weights `N_pyramid(ℓ)=2·8^ℓ−6^ℓ` (pi1.6). See `docs/rdr/RDR-010-pyramid-spatial-index.md`.
- **Scope note**: the shallow pyramid↔tet boundary (`l == minTetLevel`) is the production-live path. Deep-tet cross-shape topology is also implemented (cjwr/2l04) but is infrastructure-only (not consumed by live locate — see RDR-012). The standalone `TETREE_T8CODE_PARTITION_ANALYSIS.md` is retired — RDR-010 is the authoritative record.

### DSOC (Dynamic Spatial Occlusion Culling)

- **Default**: Disabled by default (`DSOCConfiguration.enabled = false`; use `DSOCConfiguration.defaultConfig().withEnabled(true)` to enable)
- **Auto-disable**: `DsocController` disables DSOC when it costs more than 20% overhead (`PERFORMANCE_THRESHOLD_MULTIPLIER = 1.2`)
- **Adaptive Sizing**: Z-buffer ranges from 128x128 (`AdaptiveZBufferConfig.MINIMAL`) to 2048x2048 (`AdaptiveZBufferConfig.MAXIMUM`)
- Removed on 2026-12-16 as unverified: the "3+ occluder lazy allocation" rule (no such threshold found in the occlusion package) and the "2.0x speedup" figure (no source found).

## Fireflies Virtual Synchrony

**Transport ACK Semantics**: `SocketTransport.sendToNeighborAsync()` uses Fireflies virtual synchrony for "with high probability" delivery guarantees.

### Key Concepts

- **Virtual Synchrony**: Delos Fireflies ensures all messages sent within a stable view are delivered to all live members
- **View**: Current set of active cluster members (tracked by FirefliesViewMonitor)
- **View Stability**: No membership changes for N ticks (default 30 ticks = 300ms at 100Hz)
- **ACK Semantics**: Not traditional message-level ACK - uses view stability as proxy for delivery success

### Implementation (Option B - Round Timer Integration)

```java
// SocketTransport hooks into Fireflies round timer (100Hz)
public CompletableFuture<Message.Ack> sendToNeighborAsync(UUID neighborId, Message message) {
    1. Send message immediately via socket
    2. Capture current Fireflies view ID
    3. Register RealTimeController.TickListener (checks every 10ms)
    4. On each tick:
       - If view changed → complete exceptionally (delivery uncertain)
       - If view stable → complete successfully (delivery guaranteed)
    5. Auto-cleanup: Remove listener when future completes
    6. Timeout: 5 seconds if view never stabilizes
}
```

### Benefits

- **Simpler**: No message correlation, no explicit ACK messages
- **Stronger guarantees**: Virtual synchrony ensures delivery within stable view
- **Automatic failure detection**: Fireflies handles all member failure detection
- **Zero overhead**: No additional threads, hooks into existing 100Hz tick timer
- **Deterministic testing**: Compatible with TestClock for reproducible tests

### Design Trade-offs

- **"With high probability" delivery**: Not 100% guarantee (view may change during send)
- **Latency**: ACK waits for view stability (typical 300ms), not immediate
- **Fireflies dependency**: Requires Fireflies membership view and view monitor

### Testing Pattern

```java
// Create test infrastructure with Fireflies components
var controller = new RealTimeController(bubbleId, "test", 100);  // 100Hz
var mockView = new MockFirefliesView<>();
var viewMonitor = new FirefliesViewMonitor(mockView);  // Default 30 tick threshold
var membership = new FirefliesMembershipView(mockedDelosView);

// Create transport with Fireflies integration
var transport = new SocketTransport(bubbleId, address, membership, viewMonitor, controller);

// Register viewMonitor for tick notifications
controller.addTickListener((simTime, lamportClock) -> viewMonitor.onTick(simTime));

// Start controller and wait for ticks
controller.start();
Thread.sleep(50);  // Ensure controller has started ticking

// Send with ACK
var ackFuture = transport.sendToNeighborAsync(neighborId, message);
var ack = ackFuture.get(500, TimeUnit.MILLISECONDS);  // Waits for view stability
```

**See**: `SocketTransportFirefliesAckTest.java` for complete test examples

## Testing Configuration

**Comprehensive Test Framework Documentation**: See `TEST_FRAMEWORK_GUIDE.md` for complete guidance on:
- Performance test thresholds (recent adjustments for PrimeMover 1.0.6)
- Flaky test handling patterns
- Concurrent test constraints
- CI/CD test distribution and optimization

**Quick Reference**:
- **Dynamic Ports**: Always use dynamic (random) listening ports in tests to avoid port conflicts
- **GPU Tests**: Require `dangerouslyDisableSandbox: true` since sandbox blocks GPU/OpenCL access
- **Test Output**: Output is suppressed only in tests that use `TestOutputSuppressor` (lucien). Use `VERBOSE_TESTS=true` to show it (`1` does not work).
- **Port Conflicts**: Design interfaces/functions so dynamic port assignments are easily configured
- **Deterministic Testing**: Use Clock interface injection instead of System.currentTimeMillis() or System.nanoTime()

**Recent Performance Test Adjustments** (PrimeMover 1.0.6):
- ForestConcurrencyTest: Reduced to 5 threads, 30 ops/thread (high lock contention)
- VolumeAnimatorGhostTest: `testNoPerformanceRegression` is disabled in CI (the class is not; 189% overhead recorded under test load)
- MultiBubbleLoadTest: P99 threshold relaxed to 50ms from 25ms (system contention)

See TEST_FRAMEWORK_GUIDE.md for full threshold values and justifications.

### Deterministic Time Handling

**CRITICAL**: Never use `System.currentTimeMillis()` or `System.nanoTime()` directly in production code.

**Standard Pattern (Regular Classes)**:

```java
import com.hellblazer.luciferase.common.time.Clock;

public class MyService {
    private volatile Clock clock = Clock.system();

    public void setClock(Clock clock) {
        this.clock = clock;
    }

    public void doWork() {
        long now = clock.currentTimeMillis();  // Not System.currentTimeMillis()
        // ... business logic
    }
}
```

**Record Classes**:

`VonMessageFactory` does not exist in the tree (checked 2026-12-16). Records take a `timestamp` component, and an overloaded constructor takes a `Clock`, as in `simulation/.../von/MigrationProtocolMessages.java` (`PrepareRequest`). Tests pass a `TestClock`, for example `new TestClock(1000L)` in the simulation copy.

**Benefits**:

- Reproducible time-dependent tests
- Time-travel debugging capabilities
- Elimination of timing-dependent flakiness
- Consistent CI/CD results

**See**: simulation/doc/H3_DETERMINISM_EPIC.md for complete architecture and patterns

### Flaky Test Handling

**Pattern**: Use `@DisabledIfEnvironmentVariable` for tests with inherent non-determinism

```java
@DisabledIfEnvironmentVariable(
    named = "CI",
    matches = "true",
    disabledReason = "Flaky: [specific reason - must be actionable]"
)
@Test
void testProbabilisticBehavior() {
    // Runs locally for development, skips in CI
}
```

**Real examples from codebase**:
- VolumeAnimatorGhostTest::testNoPerformanceRegression: "Flaky performance test: Ghost animation overhead varies with CI runner performance"
- MultiBubbleLoadTest::testHeavyLoad500Entities: "Flaky performance test: P99 tick latency exceeds required <25ms threshold in CI environment"
- ForestConcurrencyTest::testConcurrentEntityOperations (lock contention)
- (A `testFailureRecovery` example, which earlier revisions cited, does not exist in the tree.)

**When to use**:
- Probabilistic tests (random failure injection, packet loss)
- Performance tests (overhead varies with system load)
- Timing-sensitive tests (race conditions, timeout windows)
- System-resource tests (fail under CI contention)

**When NOT to use**:
- Tests with fixable non-determinism (missing Clock injection, race conditions)
- Tests that should be refactored (use TestClock instead)

See TEST_FRAMEWORK_GUIDE.md §Flaky Test Handling for diagnostic procedure.

## Common Development Patterns

### Maven Dependency Management

When adding dependencies to this multi-module project:

1. For multiple artifacts from same groupId: Create version property in root pom.xml (e.g., `<jmh.version>1.37</jmh.version>`)
2. For single dependencies: Use version directly in dependencyManagement (no property needed)
3. Add all dependencies to root pom.xml `<dependencyManagement>` section with versions
4. In module pom.xml files, reference dependencies WITHOUT version tags
5. This ensures consistent versions across modules

### JavaFX Applications

- **Always use Launcher inner class pattern** for Application.launch()
- **Never use -XstartOnFirstThread** in module-level configuration (conflicts with JavaFX threading). Note: `render/pom.xml` line 216 sets it in a macOS-only GPU test profile for GLFW, which this rule does not cover.

### Correctness Validation

- **Morton Curve**: Use `MortonValidationTest` to validate SFC constraints before doubting implementation
- **Tetrahedral Geometry**: Use tetrahedral geometry, not AABB approximations for Tet and Tetree
- **Documentation**: `TETREE_CUBE_ID_GAP_ANALYSIS_CORRECTED.md` is not in the tree (checked 2026-12-16); the Tet.cubeId correctness proof reference is unresolved.

## Historical Reference

For detailed historical bug fixes and implementation notes (not essential for day-to-day development), see:

- **HISTORICAL_FIXES_REFERENCE.md** - not present in the repository as of 2026-12-16 (see Architecture Overview)

This includes detailed information about:

- T8CODE parent-child cycle fix (June 2025)
- Cache key collision fix (June 2025)
- Performance optimizations (June-July 2025)
- Concurrent architecture refactoring (July 2025)
- Lock-free entity updates (July 2025)
- DSOC optimization (July 2025)
- Render module test fixes (August 2025)
