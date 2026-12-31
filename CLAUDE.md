# CLAUDE.md

**Last Updated**: 2026-12-30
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
- **Before any `-pl` run**: `./mvnw install -DskipTests` once, and again after changing a class in the `common` test-jar (`TestClock`, `CIEnvironmentCheck`, `TestCredentials`). A `-pl` run without `-am` resolves `common` and its test-jar from the local repository, so a stale install gives stale test support.
- **Performance benchmarks**: `mvn test -Pperformance` (excludes `performance-long`; `mvn test -Pperformance-long` runs those)
- **Specific benchmark**: `mvn test -pl lucien -Dtest=OctreeVsTetreeVsPrismBenchmark`
- **Single test without retries**: `mvn test -pl <module> -Dtest=TestName -Dsurefire.rerunFailingTestsCount=0`
- **Check compilation errors**: Use `mcp jetbrains.findProjectProblems` (no need to compile when IDE is available)
- **Run PrimeMover demos**: `mvn process-classes exec:java -pl simulation -Dexec.mainClass=ClassName -Dexec.args="args"` (process-classes phase required for bytecode transformation)

## CI/CD

The project uses **parallel GitHub Actions workflow** for fast feedback:

- **Total Runtime**: about 22 minutes (pull-request run 52861184170, commit `b6e268bc6`, 2026-12-30): compile, then `test-other-modules`, the longest job on that run.
- **Compile**: 206 seconds on that run
- **Architecture**: 1 `changes` job + 1 compile job + 5 simulation test batches + test-other-modules (6 parallel test jobs) + 1 aggregator (`build-status`). A documentation-only change skips compile and the test jobs. The test jobs restore the compile job's exact cache key and fail on a miss.
- **The longest path** is compile, then the longer of `test-other-modules` and `test-batch-5`; job times vary by minutes between runs. `test-batch-5` and `test-other-modules` have a 30 minute limit, a hang guard.
- **Guards** (added 2026-12-16 to 2026-12-20):
  - `scripts/check_ci_coverage.py` runs in the compile job's "Check CI test coverage" step, after the fixture suites and `check_selfhosted_workflows.py` and before the build. It fails when a module with tests is in no CI test command, when a simulation test matches no `ci-batch` profile, or when the module, batch or test counts fall below its floors.
  - `build-status` runs `scripts/check_test_floors.py` against `.github/test-floors.json`: the tests executed per module must equal the floor. A count below the floor always fails. A count above it fails on a PR that touches test sources, a `pom.xml` or `maven.yml`, and warns elsewhere, so a PR that adds tests raises the floor in the same PR. A PR that lowers a floor names a bead and needs the owner's approval.
  - The compile job runs one small test before it saves the Maven cache, so the surefire provider is cached and the test jobs download nothing from Maven Central.
  - `.github/workflows/weekly-integration.yml` runs the failsafe multiprocess tests in simulation once a week, then the long predator-prey oracle tests. A failed multiprocess test is rerun once and turns the run red only if it fails again; an oracle test is not rerun. The run is also red when either step verified too little (too few tests or reports, or any test skipped).
  - `.github/ci-gated-tests.json` lists every test that an annotation or assumption keeps out of CI, each with a proposed or owner-accepted decision. `scripts/check_ci_coverage.py` fails when the file and the sources disagree; `scripts/check-ci-coverage.sh --write-ci-gates` regenerates it, and puts an accepted entry back to proposed when its gate's counts or reasons change.
  - `scripts/check_selfhosted_workflows.py` runs in the compile job: a job on a self-hosted runner may run only on a schedule or a manual dispatch, in this repository, with read-only contents permission.
  - `.github/workflows/weekly-performance.yml` runs `-Pperformance` on the hellmini pool (`runs-on: lab-mac-m`), Sundays at 12:00 UTC and on manual dispatch only, against `.github/perf-baseline-hellmini.json`.
- **Test Distribution** (batch contents in `TEST_FRAMEWORK_GUIDE.md`; job times from run 52861184170; for more see `.github/CI_PERFORMANCE_METRICS.md`):
  - test-batch-1 (`-Pci-batch-1`): bubble, behavior, animals, metrics, validation, tumbler, viz, spatial, lifecycle, config, events, SingleBubble*Test - 217 s
  - test-batch-2 (`-Pci-batch-2`): von, transport - 46 s
  - test-batch-3 (`-Pci-batch-3`): causality, distributed/migration, distributed/grid - 183 s
  - test-batch-4 (`-Pci-batch-4`): distributed, distributed/integration, distributed/network, delos, consensus/committee, consensus/ownership, ghost, integration, topology, animation, entity, persistence, scheduling, tick, examples - 160 s
  - test-batch-5 (`-Pci-batch-5`): consensus/choam, on one test JVM - 996 s
  - test-other-modules: grpc, common, lucien, lucien-distributed, sentry, render, portal - 1078 s

**Performance Metrics**: See `.github/CI_PERFORMANCE_METRICS.md`
**Implementation Details**: See `simulation/doc/TECHNICAL_DECISION_PARALLEL_CI.md`

**Key Optimization**: the root `pom.xml` lists Maven Central first, so common dependencies do not wait on GitHub Packages.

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
| **common** | `Clock` interface, `MortonCurve`, optimized collections (`FloatArrayList`, `OaHashSet`), geometry utilities, RD coordinates (`geometry/rd/RDGCoordinates`, moved from the former `geometry` module). An enforcer rule bans JavaFX and LWJGL from this module's dependency graph. |
| **grpc** | Protocol buffer definitions (`src/main/proto/lucien`: balance, committee, ghost, migration, von); no handwritten Java sources |
| **lucien** | Core spatial indexing (Octree, Tetree, SFCArrayIndex, Prism, Pyramid) - 289 Java files, 28 directories |
| **lucien-distributed** | gRPC balancing and ghost-exchange clients and servers, plus the TLS transport (16 Java files, recounted 2026-12-20) |
| **render** | ESVO and ESVT rendering with LWJGL and OpenCL paths - 233 Java files (recounted 2026-12-22) |
| **sentry** | Delaunay tetrahedralization for kinetic point tracking |
| **portal** | JavaFX 3D visualization and mesh handling - 117 Java files |
| **simulation** | Distributed simulation with deterministic testing support (Clock interface) - 424 Java files (recounted 2026-12-29) |

Counts are main-source `.java` files, recounted 2026-12-20 (render and simulation on 2026-12-22). On 2026-12-18, 84 classes were deleted (76 with no reference, 8 used only by their own tests) across lucien, render, portal, simulation and sentry. The module list is the eight entries of the root `pom.xml` `<modules>` section. The `geometry` module was merged into `common` on 2026-12-17, and `dyada-java` moved to its own repository, https://github.com/Hellblazer/dyada-java.

> **Note**: `von` is a package inside the simulation module (not a separate module). `gpu-test-framework` and `resource` are external dependencies from `com.hellblazer.gpu-support`. `e2e-test` does not exist in this repository.

### Lucien Module - Spatial Indexing

**Total**: 289 Java files in 28 directories under `lucien/src/main/java` (recounted 2026-12-20).

Counts below are files per package tree, recounted 2026-12-20. The number after "+" is the files in the subpackage.

- **Root Package** (38 classes): Core abstractions, spatial types, geometry utilities, performance optimization
- **Entity Management** (`entity`, 16 classes): Complete entity lifecycle management
- **Octree** (`octree`, 5 + internal/1 = 6 classes): Morton curve-based cubic subdivision
- **Tetree** (`tetree`, 29 + internal/1 = 30 classes): Tetrahedral subdivision with six Kuhn types (0-5), 21-level support
- **Prism** (`prism`, 9 classes): Anisotropic spatial subdivision with triangular/linear elements
- **Pyramid** (`pyramid`, 10 classes): Hybrid pyramid cells that connect hexahedral and tetrahedral partitions (RDR-010)
- **SFC** (`sfc`, 5 classes): SFCArrayIndex flat Morton-sorted array, LITMAX/BIGMIN optimization
- **Collision** (`collision`, 19 direct, 30 with ccd, physics and physics/constraints): Collision detection with CCD and physics subpackages
- **Balancing** (`balancing`, 32 direct + fault/39 = 71 classes): Tree balancing strategies and fault-recovery subsystem. The gRPC balancing client (`GrpcBalanceExchange`, `BalanceCoordinatorClient`, `BalanceCoordinatorServer`) lives in the **lucien-distributed** module, not lucien.
- **Visitor** (`visitor`, 6 classes): Tree traversal visitor pattern
- **Forest** (`forest`, 20 + ghost/12 = 32 classes): Multi-tree coordination, ghost layer, distributed support. The gRPC ghost client (`forest/ghost/grpc`) lives in the **lucien-distributed** module, not lucien.
- **Neighbor** (`neighbor`, 3 classes): Topological neighbor detection
- **Cache** (`cache`, 5 classes): KNN result cache with version-tracked invalidation
- **Occlusion** (`occlusion`, 13 classes): Dynamic Scene Occlusion Culling (DSOC) with adaptive Z-buffer, node-level occlusion tests and deferred moves of hidden entities
- **Cull** (`cull`, 3 classes): Frustum and visibility culling
- **Debug** (`debug`, 4 classes): Debugging utilities for all spatial index types
- **Internal** (`internal`, 4 classes): Entity caching and object pool utilities (`ObjectPools`)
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
- **Standard cull cost**: a cell the frustum rejects is still admitted when the union of its entities' boxes meets the frustum, so an entity whose box reaches out of its cell is not missed. On an index with bounded entities this costs 20% to 30% at a narrow frustum (laptop, 50,000 entities); an index that has never held a bounded entity skips the check.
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

Active remediation backlog:

- `lucien/doc/SUBSTANTIVE_CRITIQUE_2026-06-02.md` - Full reference for the 2026-06-02 8-agent substantive critique of lucien (20 Critical / 38 Significant). Tracking epic `Luciferase-yzrg0`, bead label `critique-2026-06-02` (`bd list --label=critique-2026-06-02 --limit 0`). Cross-cutting themes: Clock-injection violations (57 raw clock reads in src/main outside `Clock.java` on 2026-12-20, all in lucien: 49 `System.currentTimeMillis`/`nanoTime` reads and 8 no-argument `Instant.now()`-style reads; render, portal, simulation, common, sentry and lucien-distributed have none, and `NoRawSystemTimeGuardTest` in common fails on a new one; bead `mt7hi`), hollow balancing/fault recovery stubs (`yogvu`), vacuous tests, RDR-004-class ghost silent-data-loss (`c1ka5`/`7pias`). The T3 indexing and catalog tumbler are not verified here.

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

## Prime-Mover 1.3.0

**Current Version**: 1.3.0 (Prime-Mover release v1.3.0, published 2026-12-30). Luciferase moved from 1.0.6 to 1.1.0 in PR 548 (merged to main as c52711dc8), to 1.2.0 in PR 552 (a1afcf213), and to 1.3.0 in PR 553.

**Upgrade rules** (from the v1.1.0, v1.2.0 and v1.3.0 release notes, checked 2026-12-30):
- Events share threads (since 1.2.0). An event's thread does not end with the event; it goes on to run other events. Code that waits for an event's thread to end (`join`, `isAlive`) gets no error and waits to its limit, or for ever. Use an `EventListener`. Interrupting a thread that an event kept a reference to can hit a later event. An event that is interrupted while blocked, and carries on, cannot block again: its next blocking call throws `SimulationEnd`.
- A `ThreadLocal` that an event sets, or a lock it does not release, is still there for later events on the same thread. The current controller, the context class loader and the interrupt status are set back after each event.
- Only an event can make a blocking call, and only on its own thread. An event that runs its own controller again, or calls `clear()` or `reset()` on it, gets an `IllegalStateException`.
- A running `SimulationController` refuses `Kronos.sleep` and `advance` from a thread that does not run one of its events, also one that an event started (since 1.3.0). Hand such calls to `submit(Runnable)`. No `src/main` file uses `SimulationController` (checked 2026-12-30).
- `controller.run(call)` is new (1.3.0), on `Devi`, the superclass of the controllers. It runs the call at once with that controller bound and then puts back what the thread had; unlike `Kronos.run`, it does not post the call as an event. A controller subclass that has its own `run(Runnable)` now overrides it, and does not compile unless its method is public and returns nothing. Inside a controller subclass, also an anonymous one, an unqualified `run(x)` means a method of the controller.
- Entities built with 1.1.0 or 1.2.0 need no rebuild for 1.3.0. Entities built before 1.1.0 do not work: after a change from such a version, clean and rebuild everything that has `@Entity` classes, including libraries whose entities this project extends.
- A subclass of an entity class needs its own `@Entity`. Without it, the subclass's overrides run as direct calls, and the plugin warns about this.
- The Maven plugin's `transform` and `transform-test` goals bind to `process-classes` and `process-test-classes` by default. `simulation/pom.xml` names both goals with no `<phase>`.
- Event counts are `long`: `getTotalEvents()`, the values of `getSpectrum()`, and the same in `ControllerReport` and `Simulation.SimulationResult`. Since 1.2.0 they include events that fail and the event of `Kronos.endSimulation()`. Code that keeps a count in an `int`, an `Integer` or an `IntSupplier` must change.
- `RealTimeController` has a public `isRunning()` (since 1.2.0). A subclass that declares its own must make it public and return `boolean`.
- Results recorded on 1.0.6 do not compare with later ones: 1.1.0 changed the order of events at the same time and the event counts. 1.2.0 runs events in the order of 1.1.0 and much faster, so timings recorded on 1.1.0 do not compare with later ones.
- The desmoj-ish and Janus changes of 1.1.0 do not affect this project. No Java source imports either module (checked 2026-12-30).

**Behaviour this project relies on** (checked 2026-12-30 against the 1.3.0 sources and the project's tests). `tick/PrimeMoverContractTest` pins the first five, apart from the last sentence of the fifth:
- Events at the same time run in posting order.
- A running `SimulationController` refuses a direct post from another thread. `controller.submit(call)` hands a call to a controller from another thread.
- `eventLoop()` restores the controller that was bound to the thread before it.
- A negative `Kronos.sleep` throws `IllegalArgumentException`.
- `Controller.isCalledFromEvent()` (public since 1.3.0) is true in an event of the controller, also after it has blocked and resumed, and in a listener called on that event's thread. It is also true in another controller's event while an event of this one runs that controller, and, for a blocked event of the other, while an event of this one closes it. It is false on a thread that an event started, and on a thread that posts or calls `eventLoop()` from outside any event. It does not depend on the bound controller. It is also true in a blocked event of the controller that is ending because the controller was closed or the event was interrupted, although other events can run beside that one (no test covers this).
- A controller's events run one at a time, on one thread until one of them blocks.
- `Kronos.eventOf(dt, call)` and `controller.eventOf(dt, call)` return an `Event` handle with `cancel()`.
- `getTotalEvents()` returns `long`. An event that blocks is counted once, and an event that fails is counted.
- `Controller.addEventListener` reports an event posted, started, blocked, resumed, ended, failed and cancelled. When an event has ended or failed, its own code is over, `finally` blocks included. The events that `stop()` drops are not reported.
- `RealTimeController.stop()` does not wait for the event being evaluated, and drops the queued events.

**Where `isCalledFromEvent()` answers false although the controller is held**: false does not promise that no event of the controller is waiting for the caller. An event that waits for a thread it started, a lock or a latch is not seen. Neither are two waits of Prime-Mover's own, both for the running event of another controller that is running on its own: (1) an event of this controller closes that controller, or (2) an event of this controller waits in that controller's `eventLoop()` for the run under way to end. The method's 1.3.0 Javadoc says true in both. A wait for this controller made in any of these is not refused, so give it a bound. In the simulation module every wait that asks is bounded (`EventChain.awaitEnd`, two seconds a run in its callers): it gives up at its bound, and the waiting events are held until then. `BucketScheduler.shutdown()` and `SimulationBubble.shutdown()` wait twice, up to two seconds for a poll or tick in flight and then up to two seconds for the run to end, so each takes about four seconds when the event of this controller that waits is itself that scheduler's poll or that bubble's tick. Prime-Mover's `close()` waits at most five seconds for the running event; `eventLoop()` waits for its turn without a bound. `PrimeMoverContractTest` pins case 1. Case 2 is from reading 1.3.0's `EventLoop`; no test covers it.

**Luciferase code that depends on it**:
- `tick/EventChain` takes the event count (a `LongSupplier`), a `BooleanSupplier` that says whether the caller is on a thread the controller's events run on, and a `Clock`. A chain's events must not make blocking calls. A tick that throws calls `end()`. `awaitEnd` asks the `BooleanSupplier` once per wait.
- `tick/ControllerThreads` answers that `BooleanSupplier` with `isCalledFromEvent()`. `VolumeAnimator`, `BucketScheduler`, `SimulationBubble` and `examples/TwoNodeExample` use it. `VolumeAnimator.close()` also asks it, to leave an event its own controller binding.
- `CrossProcessMigration`'s controller knows it is idle from a listener that counts events posted, and ended, failed or cancelled.
- `SimulationBubble` keeps the event being evaluated from its listener. At shutdown it drops a queued tick only if no event is being evaluated and the tick is more than a second off, judged by the time the tick is due, which the tick records as it posts it. The controller's current time is not that: an event of a caller's own moves it back to now while the tick is still queued.

**Configuration** (in pom.xml):
```xml
<prime-mover.version>1.3.0</prime-mover.version>
```

**Usage in Simulation Module**:
- `RealTimeController`: Wall-clock-correlated simulation timing
- `Kronos.sleep()` / `Kronos.blockingSleep()`: Deterministic time advancement
- `@Entity` annotation: Transform classes into simulation entities
- `@Blocking`: Mark methods as blocking with continuation support

**See Also**: Prime-Mover GitHub repository for complete documentation and examples

## Performance Testing

- **Process**: Follow `lucien/doc/PERFORMANCE_METRICS_MASTER.md` for standardized benchmarking
- **Run benchmarks**: `mvn clean test -Pperformance` (tests tagged `performance` except `performance-long`; some currently fail). The tree holds about 155 `@Tag("performance")` annotations as of 2026-12-17, and no workflow runs this profile (bead `Luciferase-8znoq.71`).
- **Long classes**: `mvn test -Pperformance-long` (tagged `performance-long`, 4 hour timeout)
- **One class**: `mvn test -pl lucien -Dtest=ClassName` runs a tagged class with no profile
- **Full workflow**: `mvn clean verify -pl lucien -Pperformance-full` runs the performance group without `performance-long` (a failing test does not stop the build), then `OctreeVsTetreeVsPrismBenchmark` alone, then the extraction to `lucien/target/performance-output/performance-data.csv`. The benchmark at `-Dperformance.max.entities=100` has produced records; the whole profile has not run end to end (bead `ro3k6`).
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
- **Activation**: with DSOC enabled, the Z-buffer activates when the index holds at least 50 entities and the standard cull returns at least 3 entities with explicit bounds larger than `minOccluderVolume`. Camera matrices are row-major (`m[row*4+col]`) and must be set with `updateCamera` first; without them the standard cull runs.
- **Measured** (2026-12-22, `lucien/doc/DSOC_CURRENT_STATUS.md`, laptop figures): against an independent oracle, DSOC drops no visible entity and the standard cull misses no entity in the frustum, on Octree, Tetree and Prism. DSOC culls 68.5% to 72.0% of hidden entities in arc-camera slab scenes, 94.3% to 95.0% in wall scenes, 45% to 47% with an orbiting camera and about 39% with the camera inside the scene. It is faster than the standard cull in 8 of 81 scenes, never by 1.2x, and costs more than 1.2x in 51 of 81.
- **Node tests**: a node is tested on the union of its entities' current bounds; nodes are never rendered as occluders.
- **Threading**: each occlusion cull takes the index read lock and then a Z-buffer frame of its own from a pool of four, so concurrent culls do not share frame state; standard culls run in parallel. `frustumCullVisible(frustum, eye, view, projection)` carries the camera per call. The older `HierarchicalOcclusionCuller` methods (`beginFrame`, `renderOccluder` and the rest) act on the culler's own buffer, outside the pool, for single-thread use.
- **Deferred moves**: a move of an entity hidden behind a valid TBV may be deferred, and other queries see the old position while it is. The move is applied when the deferral ends and dropped on remove, re-insert or clear. `enableDSOC` throws for a caller holding the index read lock.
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
    1. Read the installed view (membership.installedView()), before sending
       - If there is no view yet → send nothing, complete exceptionally
    2. Send message via socket
    3. Register RealTimeController.TickListener (checks every 10ms)
    4. On each tick:
       - If the installed view is not the same object as in step 1 → complete
         exceptionally (delivery uncertain). A membership that leaves and returns
         has the same identifier, so identifiers are not compared.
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
var mockView = new MockFirefliesView<>();  // in simulation/src/test since 2026-12-17: usable from simulation tests only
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
- Performance test thresholds (adjustments made when the project took Prime-Mover 1.0.6; not re-measured on 1.1.0, 1.2.0 or 1.3.0)
- Timing-dependent and flaky test rules (the performance tag, hang guards)
- Concurrent test constraints
- CI/CD test distribution and optimization

**Quick Reference**:
- **Dynamic Ports**: Always use dynamic (random) listening ports in tests to avoid port conflicts
- **GPU Tests**: Require `dangerouslyDisableSandbox: true` since sandbox blocks GPU/OpenCL access
- **Test Output**: Output is suppressed only in tests that use `TestOutputSuppressor` (lucien). Use `VERBOSE_TESTS=true` to show it (`1` does not work).
- **Port Conflicts**: Design interfaces/functions so dynamic port assignments are easily configured
- **Deterministic Testing**: Use Clock interface injection instead of System.currentTimeMillis() or System.nanoTime()

**Recent Performance Test Adjustments** (set when the project took Prime-Mover 1.0.6; not re-measured on 1.1.0, 1.2.0 or 1.3.0):
- ForestConcurrencyTest: Reduced to 5 threads, 30 ops/thread (high lock contention)
- VolumeAnimatorGhostTest: `testNoPerformanceRegression` is tagged `performance` and also skipped in CI (the class is not; 189% overhead recorded under test load)
- MultiBubbleLoadTest: its timing bounds (frame time, P99 latency, heap, ghost sync, scaling) are `@Tag("performance")` tests that the default build and CI exclude; the CI environment skips are gone (Luciferase-8znoq.73).

See TEST_FRAMEWORK_GUIDE.md for full threshold values and justifications.

### Deterministic Time Handling

**CRITICAL**: Never use `System.currentTimeMillis()` or `System.nanoTime()` directly in production code.

**Standard Pattern (Regular Classes)**:

```java
import com.hellblazer.luciferase.common.time.Clock;

public class MyService {
    private final Clock clock;

    public MyService() {
        this(Clock.system());
    }

    public MyService(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
    }

    public void doWork() {
        long now = clock.currentTimeMillis();  // Not System.currentTimeMillis()
        // ... business logic
    }
}
```

New classes take the clock in a constructor. Existing classes that already have a volatile field and `setClock` keep them; the setter rejects null.

**Record Classes**:

`VonMessageFactory` does not exist in the tree (checked 2026-12-16). Records take a `timestamp` component, and an overloaded constructor takes a `Clock`, as in `simulation/.../von/MigrationProtocolMessages.java` (`PrepareRequest`). Tests pass a `TestClock`, for example `new TestClock(1000L)`. `TestClock` has one constructor, `TestClock(long)`; there is no no-argument form. There is one `TestClock`, `com.hellblazer.luciferase.common.time.TestClock`, in the `common` test-jar; modules that use it declare `common` with `<type>test-jar</type>` at test scope. A module built alone with `-pl` needs a prior `./mvnw install -DskipTests` so the test-jar is in the local repository.

**Benefits**:

- Reproducible time-dependent tests
- Time-travel debugging capabilities
- Elimination of timing-dependent flakiness
- Consistent CI/CD results

**See**: simulation/doc/H3_DETERMINISM_EPIC.md for complete architecture and patterns

### Timing-Dependent and Flaky Tests

Owner decisions of 2026-12-17 (bead `Luciferase-8znoq.56`). `TEST_FRAMEWORK_GUIDE.md` has the full text.

**Wall-clock and resource bounds carry `@Tag("performance")`.** Any assertion on elapsed time, throughput, or a host-dependent resource figure (a heap delta, a thread count) is tagged. The default build and CI exclude the tag; `mvn test -Pperformance` runs it. When a test also checks correctness, split it: the correctness half stays untagged and runs everywhere, the bound moves to a tagged test.

```java
@Test
void sortsLargeDataset() {            // correctness: runs in the default build and in CI
    // assert order
}

@Test
@Tag("performance")
void sortsLargeDatasetWithinBound() { // wall-clock bound: runs under -Pperformance only
    // assert elapsed < bound
}
```

**A `@Timeout` that guards against a hang is not a performance bound.** Give it 60 seconds. A GitHub runner stalled a whole JVM for 5 seconds on 2026-12-17, which failed two correctness tests whose guards were 5 seconds.

**Do not widen a bound to make a test pass, and do not add sleeps or retries.**

**Make the test deterministic where the code allows it.** Inject a `Clock` and pass a `TestClock`. Drive simulation ticks with `SimulationBubble.step(float)`; do not start a timer and sleep. Seed every `Random`. A test that waits for another thread polls with a long deadline (10 seconds) or uses a latch; it never sleeps a fixed interval and then asserts.

**`@DisabledIfEnvironmentVariable(named = "CI", ...)` is for inherent non-determinism that is not a timing bound** (random failure injection, packet loss) and for tests that need hardware a runner lacks, with a `disabledReason` that says why. It is not the treatment for a timing bound: use the tag. Fixable non-determinism (a missing `Clock` injection, a race) gets fixed, not skipped. Tests skipped in CI are listed in `simulation/doc/DISABLED_TESTS_POLICY.md`.

**A test that keeps failing is a defect.** After a second failure for the same reason, file a bead and fix the cause; do not keep rerunning the job.

Examples in the tree:
- `HilbertCurveComparatorTest`: `testLargeDatasetSortOrder` (untagged) and `testLargeDatasetPerformance` (tagged).
- `SimulationBubbleTest.testDeterminismWithSameSeed` drives two same-seed simulations with `step` and asserts exact equality; `testTimerDrivenTicksMatchStep` shows the timer-driven path matches `step`.
- `VolumeAnimatorGhostTest.testNoPerformanceRegression` is tagged and, for now, also skipped in CI; the skip is redundant.
- `MultiBubbleLoadTest.testHeavyLoad500Entities` runs untagged in CI as a zero-loss check; its latency and heap bounds are a separate `@Tag("performance")` test (bead `Luciferase-8znoq.73`).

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
