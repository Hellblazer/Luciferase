# Test Framework & Configuration Guide

**Last Updated**: 2026-12-20
**Status**: Reference. Consolidates test patterns and recent fixes; thresholds checked against test sources on 2026-12-16.
**Scope**: Luciferase test framework, performance test thresholds, CI/CD integration
**Version**: 1.2

> **Note**: This is the reference for test framework documentation. Other test-related documents (`simulation/doc/TESTING_PATTERNS.md`, `simulation/doc/DISABLED_TESTS_POLICY.md`) refer to this guide and cover domain-specific topics.

---

## Executive Summary

This guide covers test configuration, performance test thresholds and their justification, flaky test handling, CI test batching, timeout values, and the Clock-based deterministic testing pattern. Thresholds and file references were checked against the test sources on 2026-12-16. Commit hashes were checked against git history on the same date.

---

## Table of Contents

1. [Test Execution](#test-execution)
2. [Performance Test Thresholds](#performance-test-thresholds)
3. [Flaky Test Handling](#flaky-test-handling)
4. [Deterministic Testing Patterns](#deterministic-testing-patterns)
5. [Concurrent Test Constraints](#concurrent-test-constraints)
6. [CI/CD Test Distribution](#cicd-test-distribution)
7. [Recent Fixes & Threshold Adjustments](#recent-fixes--threshold-adjustments)
8. [Troubleshooting](#troubleshooting)

---

## Test Execution

### Standard Commands

```bash
# Run all tests (tests tagged "performance" are excluded by default)
mvn test

# Run specific module tests
mvn test -pl <module-name>

# Run specific test class
mvn test -Dtest=ClassName

# Run single test without retries
mvn test -Dtest=TestName -Dsurefire.rerunFailingTestsCount=0

# Run tests with output visible
VERBOSE_TESTS=true mvn test

# Run performance-tagged tests, except performance-long (about 8 minutes on 16 cores)
mvn test -Pperformance

# Run the multi-hour performance-long classes
mvn test -Pperformance-long

# Run one tagged performance class by name, with no profile
mvn test -pl lucien -Dtest=OctreeVsTetreeBenchmark

# Full verify with metrics extraction (profile defined in lucien/pom.xml); writes lucien/target/performance-output/performance-data.csv
# -Dperformance.max.entities=100 makes a smoke run; the doc rewrite is opt-in with -Dperformance.docs.skip=false
mvn clean verify -pl lucien -Pperformance-full
```

### Test Output

Test output is suppressed only in tests that use `TestOutputSuppressor`, which is in the lucien module (3 test files use it). Enable verbose output with `VERBOSE_TESTS=true`. The flag is parsed with `Boolean.parseBoolean`, so `VERBOSE_TESTS=1` does not enable it.

```bash
VERBOSE_TESTS=true mvn test
```

---

## Performance Test Thresholds

### Overview

Performance tests in Luciferase have specific thresholds that vary based on execution context:
- **Local execution**: Stricter thresholds validate optimal performance
- **CI execution under full test suite load**: Relaxed thresholds accommodate system contention
- **Isolated CI execution**: Medium thresholds balance safety and performance

### Test-Specific Thresholds

#### 1. ForestConcurrencyTest (lucien module)

**Location**: `lucien/src/test/java/com/hellblazer/luciferase/lucien/forest/ForestConcurrencyTest.java`

**Configuration** (`testConcurrentEntityOperations`):
```java
// Lines 87-88
int numThreads = 5;              // Reduced from default for CI stability
int operationsPerThread = 30;    // Reduced load to avoid timeout
// Comment: "Under full test suite load, further reduction needed to avoid timeout"
assertTrue(latch.await(45, TimeUnit.SECONDS), ...);  // Line 164: 45-second timeout
```

This test method carries `@DisabledIfEnvironmentVariable(named = "CI", matches = "true")` (line 78), so it is skipped in CI. The second concurrency method in the same class (`numThreads = 10`, line 186) has no CI annotation.

**Recent Fix** (commit efad4be3):
- Problem: Timeout under full test suite execution
- Solution: Reduced thread count (5) and operations per thread (30)
- Context: Tests run concurrently with other test batches in CI

**Threshold Values**:
- Thread count: 5
- Operations per thread: 30
- Timeout: 45 seconds
- Lock contention: high. `ForestEntityManager` uses a `ReentrantReadWriteLock`.

**When to Adjust**:
- If test consistently times out in CI: Reduce numThreads to 3-4
- If local execution is too slow: Increase to 8-10 threads
- If test completes in <30s consistently: Can increase operations

#### 2. VolumeAnimatorGhostTest (simulation module)

**Location**: `simulation/src/test/java/com/hellblazer/luciferase/simulation/animation/VolumeAnimatorGhostTest.java`

**Threshold**: `testNoPerformanceRegression` requires that a live ghost cost less than 400 ns a frame, on the median of 21 passes (owner's decision of 2026-12-25, Luciferase-8znoq.71). It replaces a ratio: 100 ghosts added less than 150% to the cost of an animated frame. The method is tagged `performance`, so the default build and CI exclude it; the other tests in the class run in both. Run it locally with `mvn test -pl simulation -Dtest=VolumeAnimatorGhostTest`.

**What it protects**: this bounds `GhostStateManager` and `EnhancedVolumeAnimator`. The demo's ghosts go through `BubbleExchange` and `GhostStore`, which this test does not time.

**What it times**: a frame receives every ghost again (`GhostStateManager.updateGhost`), calls `animator.tick` and `bubble.tickGhosts`, and reads `animator.getAnimatedEntities`. One bubble holds 100 owned entities and 250 ghosts, another the same 100 entities and no ghost. A pass is 500 frames; after 20 warm-up passes of each, 21 passes of each are timed in alternation, and a pass's cost of a ghost is the difference divided by 250. The test counts the live ghosts before timing and the animated entities in every pass. Those counts hold even if a resend or a tick does nothing, so after the timed passes the test also checks that every ghost holds the last frame's resend and that a tick past the ghosts' lifetime leaves none. The ghosts move where their velocity says, so no correction is pending. Of the 250, 104 lie inside the receiving bubble's bounds and are read where they are; the other 146 lie outside and are clamped. The log line and the failure message give the median, minimum and maximum.

**Figures**: a probe of the same frames, which took the difference of the two medians of 21 passes, read on hellmini on 2026-12-25 a median of 189 ns at main `135f4466b` and 185 ns at `04fbad3c4`, this branch before PR 485 was merged in (20 JVM runs each, one fork). Most of that is receiving the ghost. What the three ghost-path cuts buy shows on a tick and read of a ghost that is not resent: about 38.1 to 32.7 ns per ghost per frame between the same two commits. `04fbad3c4` also carried the expiry-race fix. The test itself, run on hellmini at `1e0aad133` with the weekly job's command (`-Pperformance -Dtest.forks=4`), one run with a one-minute load of 8.8 at the start, read a median of 198.4 ns (minimum 184.4, maximum 246.1), passed and took 1.333 s.

**Why the ratio went**: until this change (Luciferase-8znoq.71) it added its ghosts at simulation time 0 and a warm-up ticked them past their 500 ms lifetime, so it compared two loops with no ghost. With live ghosts it read about 160% to 190% on hellmini, and the ratio also moved with the cost of reading the owned entities.

#### 3. MultiBubbleLoadTest (simulation module)

**Location**: `simulation/src/test/java/com/hellblazer/luciferase/simulation/distributed/grid/MultiBubbleLoadTest.java`

**Test 1: testBasic3x3GridLoad** (450 entities, 1000 ticks)
```java
// Line 147
assertTrue(maxFrameMs < 50.0, "Max tick latency should be <50ms, got " + maxFrameMs + "ms");
```

**Test 2: testHeavyLoad500Entities** (500 entities, correctness only, runs in CI)
Since Luciferase-8znoq.73 it asserts only that no entity is lost over 1000 ticks. The bounds moved to
`testHeavyLoad500EntitiesLatencyAndHeap` (`@Tag("performance")`): p99 tick latency <50ms and heap growth <50MB.

**Test 3: testLatencyDistribution** (`@Tag("performance")`, no CI skip)
```java
assertTrue(p99Ms < 25.0, "P99 must be <25ms, got " + p99Ms + "ms");            // fails under full suite load
assertTrue(p999Ms < 50.0, "P99.9 must be <50ms (acceptable spike), got " + p999Ms + "ms");
```

**Recent Fixes** (commits d61f26e2, b1084c26, then Luciferase-8znoq.73):
- Problem: P99 latency threshold of 25ms unrealistic under full test suite load
- First solution: disabled the tests in CI by environment variable and relaxed testHeavyLoad500Entities to 50ms (39.1ms P99 measured during concurrent test execution)
- Now: the two environment-variable skips are gone. The bounds are tagged `performance`, and the 500-entity zero-loss check is its own untagged test. `waitForTicks` never uses a deadline under 120 s, so a loaded runner does not fail a test that asserts on entities.

**Threshold Summary**:

| Test | Configuration | Threshold | Runs in CI | Notes |
|------|---------------|-----------|------------|-------|
| Basic 3x3 | 450 entities, 1000 ticks | Max <50ms | Only `testBasic3x3GridLoad` (retention); the frame-time bound is `testBasic3x3GridMaxFrameTime`, tagged | |
| Heavy 500 | 500 entities | no timing (correctness half) | Yes | Zero entity loss |
| Heavy 500 latency and heap | 500 entities | P99 <50ms, heap growth <50MB | No (tagged) | Was <25ms, relaxed for contention |
| Latency Distribution | Not re-verified | P99 <25ms, P99.9 <50ms | No (tagged) | Unrealistic under full load |
| Ghost Sync | Not re-verified | Mean <20ms | No (tagged) | |
| Scaling 4vs9 | Not re-verified | Cost ratio between 0.3 and 3.0 | No (tagged) | A timing ratio |

**When to Adjust**:
- If full suite still times out: Reduce entity counts further
- If local tests perform well: Increase thresholds for consistency
- If CI finishes early: Verify system resources and consider stricter thresholds
- After Phase 7B.5 optimization: re-measure testLatencyDistribution against its <25ms threshold under `-Pperformance`

#### 4. Phase5IntegrationTest (simulation module)

**Location**: `simulation/src/test/java/com/hellblazer/luciferase/simulation/metrics/Phase5IntegrationTest.java`

**Test: testLatencyTrackingEndToEndWithinBounds** (10 samples; with 10 samples, p99 is the maximum sample)
```java
assertThat(stats.avgLatencyMs()).isLessThan(10.0);   // Regression guard: avg dilutes one hiccup ~10x
assertThat(stats.p99LatencyMs()).isLessThan(100.0);  // System target only (was <10ms p99, flaked)
```

**Test: testGhostLatencyUnder100ms** (100 samples; p99 is rank 99)
```java
assertThat(stats.p99LatencyMs()).isLessThan(100.0);  // Target: <100ms
assertThat(stats.avgLatencyMs()).isLessThan(5.0);    // Replaces former <1ms p99 (flake-prone tail)
```

**Recent Fix** (Luciferase-d5afj):
- Problem: `<10ms` p99 assertion on an InMemoryGhostChannel flaked at 28.16ms in CI batch-1 under runner contention (run 27443289525, on a portal-only PR, so no simulation code changed)
- Solution: **average-based regression bounds** instead of tight p99 bounds. A single scheduler hiccup dominates a small-sample p99 (with 10 samples, p99 = max), but is diluted about N-fold in the average. The average bound stays stable under CI contention and still fails on a uniform hot-path regression, such as an accidental blocking call in `InstrumentedGhostChannel.sendBatch` or `LatencyTracker.record`. p99 assertions keep only the 100ms system target (`SimulationConfig.latencyAlertThresholdMs`, default 100).
- Same contention class as MultiBubbleLoadTest P99 (above), different remedy: avg bounds instead of tight p99 bounds, because the smoothed statistic is robust at these sample counts. Since Luciferase-8znoq.56 these bounds run under `-Pperformance` only (see below).

**Threshold Values**:
- testLatencyTrackingEndToEndWithinBounds: avg <10ms, p99 <100ms (one 28ms spike over 10 samples gives an avg of about 2.8ms)
- testGhostLatencyUnder100ms: avg <5ms, p99 <100ms (one 28ms spike over 100 samples adds about 0.28ms to the avg)

**When to Adjust**:
- Since Luciferase-8znoq.56 the latency bounds run under `-Pperformance` only: `testGhostLatencyUnder100ms` is tagged, and the bounds of `testLatencyTrackingEndToEnd` moved to the tagged `testLatencyTrackingEndToEndWithinBounds`. The sample count and metric recording checks of `testLatencyTrackingEndToEnd` still run everywhere
- If avg bounds ever flake under `-Pperformance` (would require sustained contention across most samples, not a single hiccup): re-diagnose before relaxing, since that pattern looks like a real regression
- Root-cause alternative: Clock injection (`InstrumentedGhostChannel.setClock`) would make latency deterministic; covered by the Clock-injection sweep (Luciferase-mt7hi)

#### 5. Bounds measured on the weekly run's host (simulation module)

Owner decision of 2026-12-23 (Luciferase-8znoq.71): three bounds set when the tests were written, and failing on hellmini, were set again from measurements there.

**Rule**: the bound is twice the median of the samples on the host of the weekly run, rounded up to one significant figure, and above the worst sample seen. A sample is what one JVM asserts on. Take at least ten.

**Samples**: hellmini, `lab-mac-m`, 2026-12-23, 12 JVM runs for each test, one fork. The `processTimeouts` samples ran `testPerformance1000QueueOps`, `testTimeoutPerformanceScalingCheck` and `benchmarkMemoryUsage` together; the memory samples ran that test alone (it reads less, 0.27 MB, when it follows the timing tests in one JVM). The queue samples were taken again after the migrator stopped logging every overflowing update. Runs of the simulation module's tagged tests as the weekly job runs them (`-Pperformance -Dtest.forks=4`) were made before that change to the migrator: `processTimeouts()` was at worst 12.0 ms in seven of them, and the retained heap 0.20 MB in each of the three that used the present memory measure. The queue bound of 0.8 ms has not been checked under the weekly job's four forks: no such run has been made on hellmini since the change.

| Test | Asserts on | Median | Worst | Bound (before) |
|------|------------|--------|-------|----------------|
| `PerformanceRegressionTest.testPerformance1000QueueOps` | median of 11 timed passes of 1,000 queue operations | 0.36 ms | 0.37 ms | 0.8 ms (50 ms) |
| `EntityMigrationTimeoutIntegrationTest.testTimeoutPerformanceScalingCheck` | median `processTimeouts()` of 11 timed passes, 400 rollbacks each | 8.9 ms | 9.3 ms | 20 ms (50 ms) |
| `PerformanceBenchmark.benchmarkMemoryUsage` | retained heap growth over 1,000 driven ticks, 500 entities | 0.42 MB | 0.42 MB | 0.9 MB (50 MB) |

**What changed in the measurements**:
- The two timing tests took one pass in a cold JVM. They now run 5 untimed passes first and assert on the median of 11.
- The memory test read used heap 100 ms after `System.gc()` while the simulation was still ticking, so it counted whatever had been allocated since the collection (2 to 77 MB across the weekly runs of 2026-12-20 to 22). It now drives the ticks with `GridMultiBubbleSimulation.tick()` and, with nothing running, sums the reachable objects in the JVM's class histogram, which collects first.
- Used heap after a full collection is not that sum. It also holds the dead space the collection leaves uncompacted (`jdk.internal.vm.FillerElement`), which read 0.44 MB of growth in one JVM and 0.70 MB in the next. The histogram lists the filler too, so the test leaves it out; five JVMs then agreed within 2 KB.

The queue figure was 26 ms until `OptimisticMigratorImpl` stopped logging two warnings for each update that overflowed a queue; it now logs when an overflow episode starts, a count at most once a minute, and when it ends. The `processTimeouts` figure is mostly console logging (one line for each rollback), so a change to the log configuration moves it.

---

## Flaky Test Handling

### The Problem

Probabilistic tests cause non-deterministic CI failures:
- **Network simulation**: Packet loss injection causes timing variance
- **Performance tests**: System load affects measurement consistency
- **Race condition tests**: Timing-dependent assertions fail randomly

### The Solution Pattern: @DisabledIfEnvironmentVariable

```java
@DisabledIfEnvironmentVariable(
    named = "CI",
    matches = "true",
    disabledReason = "Flaky: [specific reason]"
)
@Test
void testProbabilisticBehavior() {
    // Test runs locally for development
    // Skips in CI to prevent false failures
}
```

### Examples in Codebase

The annotation is applied per method in these examples. Each `disabledReason` string is copied from the source.

**1. ForestConcurrencyTest (Lock contention)**
```java
@Test
@DisabledIfEnvironmentVariable(
    named = "CI",
    matches = "true",
    disabledReason = "Flaky: High lock contention under CI load causes timeout (45s). ForestEntityManager uses ReentrantReadWriteLock with write contention during concurrent insert/update/remove operations."
)
void testConcurrentEntityOperations() { ... }
```

**2. and 3. testHeavyLoad500Entities, testLatencyDistribution** carried `@DisabledIfEnvironmentVariable(named = "CI", ...)` for a P99 bound until Luciferase-8znoq.73. The skips are removed: the bounds are tagged `performance` (see MultiBubbleLoadTest above).

### Wall-clock and Resource Bounds: Tag Them

Owner decision of 2026-12-17 (Luciferase-8znoq.56): every assertion on elapsed wall-clock time, throughput or a host-dependent resource bound (a heap delta from `Runtime.totalMemory() - freeMemory()`, a thread count) carries `@Tag("performance")`. The default build and the PR build (`maven.yml`) exclude the group (root pom `test.excluded.groups`); `-Pperformance` runs it. `weekly-integration.yml` runs one tagged class, `PredatorPreyGridOracleLongTest`, by name, and `weekly-performance.yml` runs the whole `-Pperformance` group every Sunday on the self-hosted hellmini pool (`-Dtest.forks=4`) and compares it with `.github/perf-baseline-hellmini.json` through `scripts/perf_baseline_check.py` (see `.github/CI_PERFORMANCE_METRICS.md`): a new failing performance test fails that run, and a run that started on a loaded host is advisory. Do not widen the bound, add retries or sleeps.

- A test that also checks correctness is split in two. The correctness half is untagged and runs in the default cycle and in CI, with no CI skip. The timing half is tagged. Example: `HilbertCurveComparatorTest.testLargeDatasetSortOrder` and `testLargeDatasetPerformance`.
- A `@Timeout` that guards against a hang is not a performance assertion. Give it a limit far above the expected run time and state the reason. Every 5 s `@Timeout` guard in the tree is 60 s (46 methods, owner decision of 2026-12-17): at 5 s `CrossPartitionBalancePhaseTest` and `DistributedForestImplTest` failed on a runner that stalled the JVM for 5-6 s inside a method that only logs. `testIdentifyRefinementNeeds_AsyncTimeout` used to wait out a 5 s request timeout under a 10 s guard, the same 5 s margin that failed elsewhere; it now reads the wait the phase asks for, ends it at once, and keeps the class's 60 s guard (Luciferase-8znoq.73). `PredatorPreyGridDefaultsTest.theShippedThresholdsSplitAtTheFirstCheckAndCollapseAtTheMeasuredTick` has the 60 s guard: it runs 600 ticks of 2,000 entities, a few seconds on a laptop (it ran 1,340 ticks under a 180 s guard until Luciferase-rfxk9 moved the first collapse).
- A heap delta read from `totalMemory() - freeMemory()` moves in TLAB-sized steps and depends on the GC and heap size, so it is not a measure of what the code allocated. `CausalRollbackPrototypeTest.testMemoryFootprint` read 2097152 against a `< 2_000_000` bound on one host and 0 under other flags on another.
- Moving tests behind the tag lowers the per-module executed counts in `.github/test-floors.json`. Lower the floor in the same PR and name the bead.

### When to Use @DisabledIfEnvironmentVariable

Apply this pattern for tests with **inherent non-determinism**:

- **Probabilistic tests**: Random failure injection (30% packet loss)
- **Timing-sensitive tests**: Race conditions, timeout windows
- **Performance tests**: Overhead measurements vary with system load
- **Network simulation tests**: Timing-dependent assertion windows
- **System-resource tests**: Fail when CI runner has contention

### When NOT to Use

Do NOT apply for tests with **fixable non-determinism**:
- Tests missing deterministic Clock injection (use Clock interface instead)
- Tests with insufficient retry logic
- Tests with race conditions in synchronization (fix the race)
- Tests with timing dependencies (use TestClock)

### Diagnostic Procedure

If a test suspected of flakiness:

1. **Collect evidence**: Run in isolation, run repeatedly, check for timing patterns
   ```bash
   mvn test -Dtest=SuspectTest
   for i in {1..10}; do mvn test -Dtest=SuspectTest; done
   ```

2. **Analyze root cause**:
   - Look for `System.currentTimeMillis()`, `Thread.sleep()`, `Random` usage
   - Check for assertions on timing or order-dependent operations
   - Examine performance measurement code

3. **Choose solution**:
   - If **inherent randomness**: Apply @DisabledIfEnvironmentVariable with clear reason
   - If **missing determinism**: Inject Clock interface or use TestClock
   - If **race condition**: Fix synchronization before disabling

4. **Document clearly**: Reason must be specific and actionable
   - Bad: "Flaky performance test"
   - Good: "Flaky: P99 latency <25ms unrealistic under concurrent test load (39.1ms measured)"

---

## Deterministic Testing Patterns

### Clock Interface

Status (scan on 2026-12-20): 57 raw clock reads remain in `src/main` outside `Clock.java`, all in lucien: 49 of `System.currentTimeMillis()` or `System.nanoTime()` and 8 of a no-argument `Instant.now()` or `LocalDateTime.now()`. The breakdown is in the H3 Epic Phase Breakdown below. `NoRawSystemTimeGuardTest` (`common`) fails on a read that matches its patterns (listed in the test class's Javadoc, the one list) in any module, and on a lucien file whose count is not exactly its allowance. Code it does not match, such as `System.currentTimeMillis` reached through reflection or a runtime bean held in a variable, is not caught.

**Core Abstraction** (`common/src/main/java/com/hellblazer/luciferase/common/time/Clock.java`):
```java
public interface Clock {
    long currentTimeMillis();
    default long nanoTime() { return System.nanoTime(); }
    static Clock system() { ... }        // production clock
    static Clock fixed(long fixedTime) { ... }
}
```

**Standard Pattern (new code)**: a constructor overload that delegates with `Clock.system()`, and a `final` field.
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
        long now = clock.currentTimeMillis();  // Not System.currentTimeMillis()
    }
}

// In tests:
@Test
void testTimeBasedBehavior() {
    var testClock = new TestClock(1000L);
    var service = new MyService(testClock);
    service.doWork();
    testClock.advance(500);  // Time travel!
    service.doWork();
}
```

**Setter form (only where the constructor cannot take the clock)**: a `volatile Clock` field with a `setClock` method, for a class hierarchy where constructor chaining is impractical (`AbstractOptimizationPipeline`). `DAGBuilder.withClock` is the builder form. Read the volatile field once into a local for each timed interval so both ends of the interval use one clock. A class that already has a setter keeps it.

**TestClock**: one class, `com.hellblazer.luciferase.common.time.TestClock`, in the `common` test-jar. A module uses it by adding `common` with `<type>test-jar</type>` and `<scope>test</scope>` to its test dependencies. It has one constructor, `TestClock(long)` (start time in milliseconds; there is no wall-clock constructor), and `advance(long)`, `setTime(long)`, `advanceNanos(long)` and `setNanos(long)`. `advance` and `setTime` move `currentTimeMillis()` and `nanoTime()` together (`nanoTime() == millis * 1_000_000`); `advanceNanos` and `setNanos` move `nanoTime()` only. A module built alone with `-pl` resolves the test-jar from the local Maven repository, so run `./mvnw install -DskipTests` once first (the compile job in `maven.yml` does).

**Record classes**: a record cannot hold a mutable `Clock` field. Pass a `Clock` to an overloaded constructor that computes the timestamp, as described in [CONTRIBUTING.md](CONTRIBUTING.md#record-classes). `VonMessageFactory` is not in the tree.

### H3 Epic Phase Breakdown

The H3 epic plan (`simulation/doc/H3_DETERMINISM_EPIC.md`) has its own phase counts from an earlier date. They are not re-checked here. The current recount, from `src/main` outside `Clock.java`, comments and string literals excluded, on 2026-12-20 (the guard's patterns, as listed in the Javadoc of `NoRawSystemTimeGuardTest`):

- lucien: 57 (49 `System` reads, 8 `now()` reads), in 18 files; bead `Luciferase-mt7hi`
- render, portal, simulation, common, sentry, lucien-distributed, grpc: 0
- Total: 57

On 2026-12-16 the count was 175: lucien 48, render 104, portal 19, simulation 4. Bead `Luciferase-c79fg` converted render and portal to an injected `Clock`. In simulation, the example nodes `TwoNodeExample`, `SimpleCapacityNode` and `SimpleMigrationNode` read a fixed `Clock.system()` constant (nothing can inject there), and `GrpcBubbleNetworkChannel` stamps its responses from its clock.

### Best Practices

1. **Constructor overload that delegates with `Clock.system()`**: the form for new code. The class takes its clock in a `final` field, so there is no visibility question and no window where the clock is unset. Use a `volatile Clock` field with a setter only where a class hierarchy needs it (`AbstractOptimizationPipeline`), `DAGBuilder.withClock` as the builder form, and leave existing setter-style classes as they are. Read a volatile clock once into a local for each timed interval so both ends of the interval use one clock
2. **Keep the old constructor**: the overload that adds a `Clock` sits beside the existing one, which passes `Clock.system()`, so existing callers do not change
3. **Default to Clock.system()**: Production defaults to system clock
4. **For records**: Take the timestamp from a `Clock` passed to the constructor (see CONTRIBUTING.md)

### Testing Page Scripts (GraalJS)

The demo page's logic is tested without a browser: `PageScript` (in the `viz` test package) runs the ES modules from `simulation/src/main/resources/web` under GraalJS (`org.graalvm.polyglot`, test scope in simulation, not distributed) from JUnit, and the test calls the module's exports with fakes for `fetch`, the timers, the checkbox and the scene (`PredatorPreyGridPageBoxesTest`, `PredatorPreyGridPageStatusPollTest`). There is no DOM, no `window`, no `fetch` and no Three.js, so a module that touches them at its top level (`predator-prey-grid.js`) cannot be loaded; put the logic in `predator-prey-grid-boxes.js`, which imports nothing, take what it needs as arguments, and keep the page script to wiring. The page script's wiring is covered only by text checks (`PredatorPreyGridStatusTest`); a mistake they do not match breaks the page without failing a test. A test of CSS or of that wiring is a text check on the served file and says so. `PredatorPreyGridPageMotionTest` runs `predator-prey-grid-motion.js`, which places entities between frames, with the times passed in.

The viewer page is covered the same way: `RenderClientPageTest` drives `render-client.js` with a fake WebSocket and `fetch` (ticket URL for `ws` and `wss` with a path and a query, the ticket exchange, a 404 from a keyless server, the 4003 close), and `ViewerCameraPageTest` runs `viewer-camera.js`, the import-free module that holds `voxel-viewer.html`'s camera wiring (`worldSize` parsing with the 1024 fallback, the starting eye and look-at, and the controls' `change` event reaching `SceneManager.setCamera`). `client-test.html` is a manual browser page, run by opening it; it keeps its own ticket-URL and `setCamera` cases, which the GraalJS tests now cover in the build, and it is not part of any CI count.

The engine runs on Truffle's interpreter runtime (`truffle.TruffleRuntime=DefaultTruffleRuntime` and `engine.WarnInterpreterOnly=false`, set by `PageScript`, which fails if the engine reports another runtime). The tests were run with GraalVM 25.0.1, 25.0.2 and 25.0.3 against the 25.0.3 artifacts; no non-Graal JDK was available to try. Close each `PageScript` in the test that opened it.

---

## Concurrent Test Constraints

### Lock Contention in ForestConcurrencyTest

**Issue**: `ReentrantReadWriteLock` in `ForestEntityManager` causes high contention

**Symptom**: Test timeout when thread count too high or full test suite load

**Solution**:
- Reduce thread count: 5 threads (from default ~8-10)
- Reduce operations: 30 per thread (from default ~50-100)
- Increase timeout: 45 seconds (from default ~30 seconds)

**Configuration**:
```java
int numThreads = 5;              // Tuned for CI
int operationsPerThread = 30;    // Tuned for CI
assertTrue(latch.await(45, TimeUnit.SECONDS), ...);
```

**When Contention Increases**: Reduce thread count further (3-4) or operations (20)

### Ghost Animation Overhead

A live ghost cost about 190 ns a frame on hellmini on 2026-12-25 (received, ticked and read; 189 ns at main `135f4466b`, 185 ns at `04fbad3c4`, both before PR 485 was merged in), against a bound of 400 ns. See "2. VolumeAnimatorGhostTest" above.

### Network Simulation Timing

**Issue**: Probabilistic tests (packet loss injection) cause non-deterministic failures

**Pattern**: @DisabledIfEnvironmentVariable with clear reason

**Example**:
```java
@DisabledIfEnvironmentVariable(named = "CI", matches = "true",
    disabledReason = "Flaky: probabilistic test with 30% packet loss")
void testFailureRecovery() { ... }
```

---

## CI/CD Test Distribution

### Parallel GitHub Actions Workflow

The workflow is `.github/workflows/maven.yml`. Its jobs are `changes`, `compile`, five `test-batch-N` jobs, `test-other-modules` and `build-status`. The `changes` job (`scripts/classify-changes.sh`) skips `compile` and every test job when each changed file is documentation (`*.md`, under `.beads/`, `LICENSE` or a markdown lint config); on a push it classifies the diff since the last commit whose run had both `compile` and `build-status` succeed. `build-status` still runs and asserts that every test job was skipped.

**Architecture**:
1. **Compile job**: `./mvnw clean test-compile install -DskipTests`, then one warm-up test of `common` (so the surefire provider is cached; its report is deleted before the cache is saved), with Maven Central first in the repository order (54 seconds in the 2026-01-13 run recorded in `.github/CI_PERFORMANCE_METRICS.md`)
2. **Test jobs**: four simulation batch jobs, which between them run the five `ci-batch-N` profiles of `simulation/pom.xml` (`test-batch-2` runs two, one after the other), plus `test-other-modules`. The jobs run in parallel and restore the compile job's cache by its exact key (`fail-on-cache-miss`); they do not compile.
3. **Aggregator job** (`build-status`): fails if any test job failed, and on a documentation-only change asserts that every test job was skipped (`scripts/check-build-status.sh`)

**Test batches** (composition from the current workflow and `simulation/pom.xml`, checked 2026-12-18). Each simulation test class is in exactly one batch: `scripts/check-ci-coverage.sh` fails when two `ci-batch-N` profiles include the same class. It also fails when a test source's `package` statement differs from its directory: the `ci-batch` includes match the compiled class path, so a class in the wrong package is selected by no batch and never runs (`SimRemediationWave4Test`, Luciferase-8znoq.84). Further checks of the same script: a test file's top-level class must carry the file's name (surefire selects by class name, the includes match the file name; Luciferase-vhgu7); every module's effective surefire `<excludes>` must keep `**/*$*` (a module's own `<excludes>` replaces the root list; Luciferase-8znoq.70); the default run of every module must select each of its test classes: a class that an `<exclude>` matches, or whose name no `<includes>` matches, fails unless it carries a class-level `@Tag("performance")` and a name `-Pperformance` selects (the default patterns or `*Benchmark.java`), or is listed with a reason in the script; so do an abstract test class or test interface that nothing concrete extends, and a member class with tests that is not a non-static `@Nested` class (Luciferase-8znoq.70); failsafe must keep its `<skipTests>${skipTests}</skipTests>` binding and the weekly workflow must run it; every job that runs tests is in the `needs` of `build-status`; a `-Dtest` run in a job whose reports are not summarized must be followed by an `rm -rf <module>/target/surefire-reports`; and every test source with a test that does not execute in CI (`@DisabledIfEnvironmentVariable(named = "CI")`, a read of `CI` or `GITHUB_ACTIONS`, `@Disabled`, `@EnabledIfEnvironmentVariable`, `@RequiresJavaFX`, a platform or version condition such as `@DisabledOnOs`, an `assumeTrue`, `assumeFalse` or `assumingThat` on a hardware probe, or `Assumptions.abort`) is in `.github/ci-gated-tests.json` with its reasons and a hand-written `decision` that starts with `proposed:` (regenerate with `scripts/check-ci-coverage.sh --write-ci-gates`, which keeps the decisions; Luciferase-8znoq.61, Luciferase-8znoq.85); and `MAVEN_ARGS` or a `-DexcludedGroups` argument outside a `run:` line of `maven.yml` or `weekly-integration.yml` fails, because the guards read `-D` arguments only from `run:` commands.

**Selection configuration the guard does not model fails it** (Luciferase-8znoq.70). The guard models the root and module surefire `<includes>`, `<excludes>` and `<excludedGroups>` as path globs, the `ci-batch-N` includes and excludes of `simulation/pom.xml` (a `ci-batch-N` profile anywhere else may not select), and the properties that `ci-build` and `env.CI` activation give CI. It fails on: any other surefire selection element (`excludesFile`, `includesFile`, `test`, `groups`, `skip`, `suiteXmlFiles`, `excludeJUnit5Engines`, any surefire `<properties>` and the like), the same elements in an `<execution>` or in a profile other than `performance*`, `ci-batch-N` and `explicit-test-selection`, compiler `testExcludes`/`testIncludes`, a `%regex`, `!`, `#` or `[...]` pattern, a surefire user property in a pom, `-Dsurefire.excludes*`, `-Dsurefire.includesFile`, `-Dgroups` and the like (or their `--define` form) on a workflow line or in `.mvn/`, a `-s`/`--settings` file outside `.github`, a `-f` other than `pom.xml`, a profile in a `.github` settings file or in one a workflow writes, a `-P` other than `ci-batch-N` or `ci-build` on a CI test command, a class that only CI commands with a `-P` run and that `-P` leaves out, a `@Tag` whose value is not a string literal, and an excluded tag that no profile's `<groups>` runs unless `UNRUN_GROUPS` names, per module, every class that carries it (today the `memory-intensive` class of render and the twelve `javafx` classes of portal). A class that a CI property excludes must be in `.github/ci-gated-tests.json`. A class listed as an exception may hold only `@Disabled` test methods, methods the entry names as launchers, or tagged methods `-Pperformance` runs. To add a new way of selecting tests, teach the guard about it in the same change.

| Job | Selection | Packages |
|-----|-----------|----------|
| test-batch-1 | `-pl simulation -Pci-batch-1` | bubble, behavior, metrics (including topology/metrics), validation, tumbler, viz, spatial, lifecycle, config, events (including topology/events), SingleBubble*Test (top-level simulation package) |
| test-batch-2 | `-pl simulation -Pci-batch-2` | von, transport, integration (the top-level simulation/integration package), topology (top-level classes only), animation, entity, persistence, scheduling, tick, examples |
| test-batch-2, second step | `-pl simulation -Pci-batch-5` | consensus/choam, in one surefire JVM (the profile pins it; its clusters are CPU-bound). Runs after the step above, and when that step fails too |
| test-batch-3 | `-pl simulation -Pci-batch-3` | causality, distributed/migration, distributed/grid |
| test-batch-4 | `-pl simulation -Pci-batch-4` | distributed (top level), distributed/integration, distributed/network, delos, consensus (including consensus/committee/integration, without consensus/choam), ghost |
| test-other-modules | `-pl grpc,common,lucien,lucien-distributed,sentry,render,portal` | All tests in those modules, with `render.excludedGroups` and `portal.excludedGroups` overridden to exclude memory-intensive and JavaFX tests |

The portal tests tagged `javafx` run in `.github/workflows/weekly-javafx.yml`, not in `maven.yml`: Saturdays 10:23 UTC and on manual dispatch, on the macOS pool runner (`lab-mac-m`, hellmini), with `CI=false` and `-Dgroups=javafx`. The job fails on any failure or skip and when the executed count is not the `EXACT_EXECUTED_TESTS` it states, so a PR that adds or removes a `javafx` test changes that figure; `scripts/check-ci-coverage.sh` fails when the figure is not the number of `javafx`-tagged test methods in portal, without the `@Disabled` and `performance`-tagged ones, when `MIN_REPORT_FILES` is not the number of classes that hold one, or when one of those counted is not a plain `@Test`. `ViewportControllerTest` and `MetricsIntegrationTest` carry the tag and also `@DisabledIfEnvironmentVariable(named = "CI")`, which the `CI=false` of that job satisfies. The `performance` bounds on the same path are in `MetricsPerformanceTest`, which needs no toolkit, has no gate and runs in the weekly performance run. A test that only builds scene-graph nodes (`CellViewsTest`, `ScaledCellViewsTest`, `VoxelRendererTest`) needs no started toolkit and no display, and runs in the default build and in CI.

Job times in main run 50617075626 (2026-12-20, commit 8892c807): test-other-modules 546 s, test-batch-3 189 s, test-batch-1 113 s, test-batch-2 72 s, test-batch-4 49 s, and the former test-batch-5 39 s (compile 105 s). test-batch-5 was folded into test-batch-4 on 2026-12-20 (Luciferase-8znoq.85): both were mostly job set-up, and the merged job has to stay under test-batch-3's 189 s to leave the run's length unchanged. test-other-modules is the long pole, so rebalancing the simulation batches does not shorten the run; the 2026-01-13 figures in `.github/CI_PERFORMANCE_METRICS.md` (batches 2 and 4 at 8-9 minutes) predate the current batch composition.

### Executed-Test Floors

`.github/test-floors.json` holds, per module, the number of tests one CI run must execute (tests minus skipped, read from the surefire XML). Each test job publishes its counts; `build-status` sums them per module and compares them with the file. It fails when a job's reports are missing or empty, when a module with reports has no floor, and when a module is below its floor. It also fails on every run when a test class in the source tree has no surefire report in any job and is not expected to be absent (abstract, an interface, `@Disabled`, a class-level or all-methods `@Tag` the module excludes, or matching the module's surefire `<excludes>`; the excludes and groups are read per module from the poms and the `-D` arguments of `maven.yml`): a total cannot show a class that stopped running while another count rose (Luciferase-8y5eb). This catches tests lost by selection (a tag, an excluded group, a module `<excludes>`, a rename, `@Disabled`), which the reachability check `scripts/check-ci-coverage.sh` cannot see. The figures are executions summed over the jobs, not distinct tests.

The floors are exact. Below its floor a module lost tests, and that always fails. Above its floor, tests were added without recording them, and the unrecorded headroom would hide a later loss of the same size. That fails only on a pull request that changes test sources (`*/src/test/*`), any `pom.xml` or `.github/workflows/maven.yml`, because such a PR is the usual way the count moves (a main-source change can also move it, for example a new enum constant under `@EnumSource`; that shows as a warning on main and is recorded by the next PR). On a push to `main`, and on a PR that touches none of those, a count above the floor is a `::warning::` annotation with the module, the count, the floor and the line to write. The result table prints `executed`, `floor` and `headroom` (executed minus floor) for every module.

A test that skips itself by an assumption can move a count by one without any change to the tree. Render has done this: a GL test skipped when LWJGL failed to extract its natives (Luciferase-8znoq.77).

To change a floor, edit the file in your PR. A PR that lowers or removes a floor must name a bead (`Luciferase-<id>`) in the PR title or description: on pull requests `build-status` compares the file with the base branch's (the first parent of the merge commit, checked out with depth 2) and fails when a floor is lower and no bead id is present. The text reaches the check through the event payload, and a re-run of an old run reuses the old payload. After you add the id to the description, push a commit. Name the bead in the commit message too.

When a module is below its floor, the failure names the usual causes (a deleted or renamed test, a test newly tagged `performance`, a test newly skipped in CI, a changed exclude, a module dropped from a job) and, for that module:

- the test classes in the source tree that have no report in any job, the ones your PR changed first, and a count of the classes left out because CI is expected not to run them (a class-level `@Tag("performance")`, `memory-intensive` or `javafx`, directly or inherited from a base class in the module; `abstract`; class-level `@Disabled`; a name that surefire excludes or never selects; the failsafe-only multiprocess tests);
- the classes whose reports executed nothing, after the same filter and without classes that skip themselves by an annotation or an assumption;
- the test sources the PR deleted or renamed;
- for a module with no report at all, that all N of its test classes have no report.

The filter is a hand-kept mirror of the root `pom.xml` surefire configuration and the `test-other-modules` command (`EXPECTED_ABSENT` in `scripts/check_test_floors.py`): change it when those change. The script takes the verdict from the type named after the file and reads `@Tag("x")`, `@Tag(value = "x")`, a fully qualified `@Tag` or `@Test`, an annotation that carries the tag as a meta-annotation, a tag on an enclosing class and on a `@Nested` class, a tag after `@CsvSource({...})`, and a class whose only tests are `@ParameterizedTest`, `@RepeatedTest`, `@TestFactory` or `@TestTemplate`; an enum named `*Test` is expected absent. Where it cannot tell (a class annotation it does not know, a `@Tag` whose argument is not a string literal, a base class outside the module's test sources), the FAIL line for the class says `cannot tell` and names the reason, so the author knows what to check by hand. Every run also prints the executed count of each test class in a collapsed log group. A class that lost some but not all of its tests shows up as a difference between that group in the failing run's log and in the last green `main` run's log; there is no stored per-class baseline.

What to do:

| Situation | Action |
|-----------|--------|
| A count above the floor and you added no tests | Rebase. Another PR may have raised the floor or the count. Take the count from the run's table. If `main` itself warns, tell the owner. |
| A merge conflict in `.github/test-floors.json` | Rebase, then set each conflicted floor to the count in the run's table. |
| `main` warns ABOVE after two PRs each added tests | Open a one-line PR that raises the floor to the count the warning names. |
| A module is below its floor by one and the missing test is a GL test | Do not re-run it as a fix. A GL test that skips on the CI runner is a defect: GLFW could not initialise (Luciferase-8znoq.82). Record the run on that bead. The native-extraction race (Luciferase-8znoq.77) was fixed in PR #334. |
| You lowered a floor and the check asks for a bead | Put `Luciferase-<id>` in the PR description and push a commit. |

Two files hold floors, and they measure different things. `.github/test-floors.json` is the count of tests executed in CI. `FLOORS` in `scripts/check_ci_coverage.py` is a non-vacuity minimum on what that script examines (modules, `ci-batch` profiles, simulation test files, test sources checked for package against directory, test classes checked for selection). Merging or removing a module, or deleting many tests, can need a change to both; each file's header points at the other. Tool: `scripts/check_test_floors.py`; fixtures: `scripts/test-check-test-floors.sh`.

The coverage step of the `compile` job runs the fixture suites (`scripts/test-check-ci-coverage.sh`, `test-check-test-floors.sh`, `test-refcheck.sh`, `test-weekly-report-summary.sh`) before `scripts/check_ci_coverage.py`. It cost 25 s on run 50617075626 (main) and 49 s on run 50641892019 (the green run of this PR's previous head). `scripts/check_ci_coverage.py` also compares `.github/ci-gated-tests.json` with the test sources (check 13): each file with a gate, a CI read, a `@Disabled`, an `@EnabledIfEnvironmentVariable`, a `@RequiresJavaFX`, a platform or version condition (`@DisabledOnOs` and the like) or an assumption on a hardware probe (`assumeTrue`, `assumeFalse`, `assumingThat`, `Assumptions.abort`) is listed with its reason and a decision. The assumption scan reads the first argument of the call for a probe word (OpenCL, GPU, GLFW, display, vendor, the CI variable); it misses a condition held in a variable or a field, an `assumeTrue(false, <variable message>)`, and a skip reached through a helper whose name carries no probe word. A CI read that chooses between failing and skipping carries a `// ci-policy-read: <reason>` comment that names the method holding the read; it is refused when that method, or a method in the same file that calls it, can also skip, and a skip reached through two calls or another file is not seen. After adding or changing such a form, run `scripts/check-ci-coverage.sh --write-ci-gates` and commit the file. Policy: `simulation/doc/DISABLED_TESTS_POLICY.md`.

### Reference Check Before Deleting a Class or File

`scripts/refcheck.sh <SimpleName|path>` runs steps 2 to 4 of the shape-up R-CHECK and prints one markdown row per subject: counts of text hits in `src/main`, `src/test`, non-Java files (a binary file that contains the name counts), the fully qualified name, and `*.md` files, plus a verdict. `--header` adds the table header and a line saying what was searched (working tree or commit, short id, clean or dirty). `--verbose` lists the excluded own file and own tests, the hit locations and the markdown hits with line numbers. `--all` prints every file when a simple name is ambiguous (otherwise exit 3). `--at <rev>` searches a commit, so a deletion PR can check the class at the commit before its deletion. Exit 1 is a usage error (methods and `Outer.Inner` are rejected), 2 means the subject is not in the tree, 4 means git failed. `scripts/refcheck.sh --help` has the counting rules.

Verdicts are inputs to the plan's DEAD / TEST-ONLY / LIVE decision, not that decision: `text-refs` points at LIVE, `test-text-refs` at TEST-ONLY, `no-text-refs` at DEAD, and a resource with no literal hit is `not-checked` (names built at run time, such as `String.format("/tuning/%s-profile.json", v)`, are invisible). When markdown mentions the subject the cell ends with `(docs: N)`. The symbol-aware search (step 1) and a green build are still required.

Limits: reflection, `Class.forName`, ServiceLoader file names, string-built class and resource names and PrimeMover transformation are invisible. Matching is case-sensitive, and comment and javadoc mentions count, so it can over-report. The FQN column has no word boundary and can over-count. Only tracked files are searched (not untracked files, not submodules). Files under `src/integration-test/` count as main. The own test of `Foo.java` is `FooTest.java` in the same module (same top-level directory); `FooTests`, `FooIT`, `TestFoo` and a `FooTest` in another module count as test references. Other classes with the same simple name are counted in each row, so for a duplicated simple name only the symbol-aware step decides. The script does not check whether code lists a directory (resource rows say "directory listing: not checked"). Fixtures: `scripts/test-refcheck.sh`, run in the `compile` job next to the other script fixtures.

### Performance Metrics

**Reference**: `.github/CI_PERFORMANCE_METRICS.md`

**Key Optimization**: Maven repositories reordered to place Maven Central first. In the 2026-01-13 runs, compile time fell from 10-12 minutes to 54 seconds.

---

## Recent Fixes & Threshold Adjustments

### Summary of Recent Changes

Changes made during the PrimeMover 1.0.6 upgrade and the test framework consolidation. Commit hashes were checked against git history on 2026-12-16. Each entry describes the commit at the time it was made.

**Commit: d61f26e2** "Adjust performance test thresholds for full test suite execution"
- Updated MultiBubbleLoadTest thresholds
- Context: Full test suite load causes higher latency
- Changes: testHeavyLoad500Entities P99 relaxed to 50ms

**Commit: efad4be3** "Reduce ForestConcurrencyTest load to prevent timeout in CI"
- Reduced threads: 5, operations: 30 per thread
- Context: High write contention under test batching
- Changes: Timeout adjusted to 45 seconds

**Commit: b1084c26** "Adjust ghost animation performance threshold to accommodate system load variance"
- Disabled the performance test `testNoPerformanceRegression` in CI (that annotation is no longer in the source; the method is tagged `performance`)
- Context: 189% overhead varies with CI runner
- Changes: Performance threshold increased to 150% (temporary)

**Commit: 5e550044** "Fix bubble split plane partitioning by using correct centroid API"
- Topology splitting centroid calculation fix
- Context: TetrahedralCentroid vs cube center confusion
- Changes: Uses correct `tet.coordinates()` method

The changes above let the tests pass reliably in CI. The cost is that some tests are disabled in CI and some performance assertions are relaxed. The remaining work is Phase 7B.5 (ghost animation caching and batching, target under 100% overhead), re-enabling the latency distribution tests after Phase 7B.5, and Phases H3.7.2 to H3.7.4 (the remaining Clock conversions).

---

## Troubleshooting

### ForestConcurrencyTest Times Out

**Symptom**: Test exceeds 45-second timeout

**Cause**: High lock contention from other concurrent tests

**Solution**:
```java
// Reduce further
int numThreads = 3;
int operationsPerThread = 20;
assertTrue(latch.await(60, TimeUnit.SECONDS), ...);
```

### VolumeAnimatorGhostTest Fails Under -Pperformance

**Symptom**: `testNoPerformanceRegression` reports a median of 400 ns or more per ghost per frame

**Cause**: the path a ghost takes in a frame has become slower, or the host is loaded; see "2. VolumeAnimatorGhostTest" above

**Run it**: `mvn test -pl simulation -Dtest=VolumeAnimatorGhostTest` (naming a class clears the tag exclusion)

### MultiBubbleLoadTest P99 Exceeds Threshold

**Symptom**: P99 latency >50ms when other tests run

**Cause**: CI test batches create system contention

**Solution**: Check if test batch is overloaded
- Review `.github/CI_PERFORMANCE_METRICS.md`
- Consider splitting batch if consistently slow
- Increase timeout or reduce entity count

### Test Output Suppressed

**Symptom**: Can't see test logs

**Solution**: Enable verbose output (only `TestOutputSuppressor` tests are affected; `1` is not accepted)
```bash
VERBOSE_TESTS=true mvn test
```

### Clock Interface Not Injected

**Symptom**: Test using `System.currentTimeMillis()` instead of Clock

**Cause**: Code not yet migrated (H3 Epic Phases 2-4)

**Solution**:
1. Add a `final Clock clock` field and a constructor overload that takes it; the existing constructor delegates with `Clock.system()`
2. Only where a class hierarchy cannot take it in the constructor, use `private volatile Clock clock = Clock.system();` and `public void setClock(Clock clock) { this.clock = clock; }`
3. Use in code: `clock.currentTimeMillis()` instead of `System.currentTimeMillis()`
4. Update tests with TestClock injection (`com.hellblazer.luciferase.common.time.TestClock`)

---

## Cross-References

### Related Documentation

- **H3_DETERMINISM_EPIC.md** (`simulation/doc/`): Clock interface implementation plan
- **CLAUDE.md**: General development guidance
- **.github/CI_PERFORMANCE_METRICS.md**: CI/CD performance data
- **simulation/doc/TECHNICAL_DECISION_PARALLEL_CI.md**: Parallel CI architecture

### Test Files with Recent Fixes

- `lucien/src/test/java/com/hellblazer/luciferase/lucien/forest/ForestConcurrencyTest.java` (efad4be3)
- `simulation/src/test/java/com/hellblazer/luciferase/simulation/animation/VolumeAnimatorGhostTest.java` (b1084c26)
- `simulation/src/test/java/com/hellblazer/luciferase/simulation/distributed/grid/MultiBubbleLoadTest.java` (d61f26e2)

### Modules Affected

- **lucien**: ForestConcurrencyTest, spatial indexing tests
- **simulation**: VolumeAnimatorGhostTest, MultiBubbleLoadTest, topology tests, and the `von` package (network integration and distributed tests)
- **Clock interface conversion**: 57 raw reads remain in `src/main`, outside `Clock.java`, all in lucien (2026-12-20)

---

**Document Version**: 1.2
**Last Updated**: 2026-12-20
**Status**: Reference. Next review when Phase 7B.5 (ghost animation optimization) completes.
