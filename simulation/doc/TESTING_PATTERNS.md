# Simulation Module Testing Patterns

**Last Updated**: 2026-12-16
**Status**: Current
**Scope**: Simulation-module testing patterns. General test framework guidance is in `TEST_FRAMEWORK_GUIDE.md` at the repository root.

This document covers the patterns the simulation tests use for time, the network fake, migration, ghost state and concurrency. For performance thresholds, flaky-test policy and CI batching, see the guide. For the list of disabled tests, see `DISABLED_TESTS_POLICY.md`.

Test counts as of 2026-12-16: 454 test Java files under `simulation/src/test/java`.

---

## Table of contents

1. [Deterministic time with TestClock](#deterministic-time-with-testclock)
2. [Flaky tests and CI](#flaky-tests-and-ci)
3. [Network simulation with FakeNetworkChannel](#network-simulation-with-fakenetworkchannel)
4. [Migration tests](#migration-tests)
5. [Ghost layer tests](#ghost-layer-tests)
6. [Concurrency tests](#concurrency-tests)
7. [Do's and don'ts](#dos-and-donts)

---

## Deterministic time with TestClock

Production code takes a `Clock` (`com.hellblazer.luciferase.common.time.Clock`, in the `common` module). `Clock.system()` delegates to the system clock. Tests inject `TestClock`, which is in `common/src/test/java/com/hellblazer/luciferase/common/time/TestClock.java` and reaches this module through the `common` test-jar.

```java
@BeforeEach
void setUp() {
    testClock = new TestClock(1000L);   // T=1000ms
    service.setClock(testClock);        // any component with setClock(Clock)
}

@Test
void testTimeBasedBehavior() {
    var first = service.doWork();       // at T=1000ms
    testClock.advance(500);             // T=1500ms
    var second = service.doWork();
    // assert on the timestamps the component recorded
}
```

`TestClock` API:

- `new TestClock()` (starts at the system time) and `new TestClock(long initialTime)`
- `setTime(long)`: set absolute milliseconds; `nanoTime()` becomes `millis * 1_000_000`
- `advance(long deltaMs)`: move forward by a delta; both counters move
- `advanceNanos(long)` and `setNanos(long)`: move `nanoTime()` only
- `currentTimeMillis()` and `nanoTime()`

The class uses `AtomicLong` for its time, so reads and advances are safe across threads. It has no skew mode, and there is no `setSkew` method.

Components that take a clock include `CrossProcessMigration`, `GhostStateManager`, `FakeNetworkChannel`, `GrpcBubbleNetworkChannel` and `VolumeAnimator`. Check for `setClock(Clock)` on the class before you use it.

---

## Flaky tests and CI

Tests that are probabilistic, timing-sensitive or sensitive to CI load are disabled under CI with:

```java
@DisabledIfEnvironmentVariable(
    named = "CI",
    matches = "true",
    disabledReason = "Flaky: <specific reason>"
)
@Test
void testProbabilisticBehavior() {
    // Runs locally, skipped when CI=true
}
```

The `disabledReason` should name the cause. The annotation is used per test method (for example the "Recovery from transient packet loss" test in `distributed/network/FailureRecoveryTest`, with 40% loss), and on the class for the multi-process tests in `src/integration-test`. The policy and the list of disabled tests are in `DISABLED_TESTS_POLICY.md`; the general guidance is in `TEST_FRAMEWORK_GUIDE.md` under "Flaky Test Handling".

| Aspect | Local | CI (`CI=true`) |
|--------|-------|----------------|
| Tests with `@DisabledIfEnvironmentVariable` | Run | Skipped |
| Other tests | Run | Run |

To run a CI-skipped test locally, run it with `CI` unset or set to something other than `true`:

```bash
mvn test -pl simulation -Dtest=FailureRecoveryTest
CI=true mvn test -pl simulation     # reproduce CI skipping
```

Simulation-specific tips:

1. Use `TestClock`, not the system time.
2. `FakeNetworkChannel` delivers queued messages when `flushPendingMessages()` (or `deliverPending()`, which a `DistributedBubbleNode` calls on every `processTick()`) runs and the clock has reached their delivery time. Assert after advancing the clock and ticking or flushing.
3. Ghost updates are applied in `GhostStateManager.tick(currentTime)`. Advance the clock and call `tick` before asserting.

---

## Network simulation with FakeNetworkChannel

`FakeNetworkChannel` (`simulation/src/test/java/com/hellblazer/luciferase/simulation/distributed/network/FakeNetworkChannel.java`, test sources only since Luciferase-uxsji) implements `BubbleNetworkChannel` in memory. It supports:

- `setClock(Clock)`: delivery times come from the injected clock
- `setNetworkLatency(long latencyMs)`: fixed delivery delay
- `setPacketLoss(double lossRate)`: drop rate
- `setSeed(long seed)`: fixed seed for the loss decisions
- `sendEntityDeparture`, `sendViewSynchronyAck`, `sendEntityRollback`: the send calls, with listeners set through `setEntityDepartureListener` and related methods
- `flushPendingMessages()`, `deliverPending()` (the `BubbleNetworkChannel` hook the node tick calls, which flushes), `getPendingMessageCount()`: deliver or count queued messages
- `FakeNetworkChannel.getOrCreate(UUID)` and `clearNetwork()`: a shared in-process registry

A deterministic reliable-network test:

```java
var testClock = new TestClock(0L);
var node1 = new FakeNetworkChannel(node1Id);
node1.setClock(testClock);
node1.setNetworkLatency(0);
node1.setPacketLoss(0.0);
node1.initialize(node1Id, "node1");
node1.registerNode(node2Id, "node2");

node1.sendEntityDeparture(node2Id, event);
node1.flushPendingMessages();
// assert on the listener registered on node 2's channel
```

Tests with packet loss should call `setSeed` so the outcome is the same on each run, or be disabled under CI as flaky. Existing tests in `distributed/network` (for example `FakeNetworkChannelIsolationTest`, `FakeNetworkChannelVolatileListenerTest`) show the setup.

---

## Migration tests

`CrossProcessMigration` (`simulation/src/main/java/com/hellblazer/luciferase/simulation/distributed/migration/`) runs migrations and returns a future:

```java
public CompletableFuture<MigrationResult> migrate(String entityId, BubbleReference source, BubbleReference dest)
```

Its constructors take an `IdempotencyStore` and `MigrationMetrics`, and it accepts a clock through `setClock`:

```java
var migration = new CrossProcessMigration(dedup, metrics);
migration.setClock(testClock);
var result = migration.migrate(entityId, source, dest).get(5, TimeUnit.SECONDS);
```

Test points:

- **Timeouts**: the phase timeout is measured with the injected clock. Find the timeout constant in `CrossProcessMigration` before writing a timeout test, then advance the clock past it.
- **Idempotency**: `IdempotencyToken` (a record in the same package) identifies a migration. `IdempotencyStore` records tokens that have been applied. Send the same token twice and assert that the second call is a no-op.
- **Rollback**: failure injection for a destination depends on the test double used. Check the existing migration tests for the double before you write one.

---

## Ghost layer tests

`GhostStateManager` (`simulation/src/main/java/com/hellblazer/luciferase/simulation/ghost/`) holds ghost copies of entities that live in neighboring bubbles. The public methods include:

- `updateGhost(UUID sourceBubbleId, EntityUpdateEvent event)`: apply an update from another bubble
- `tick(long currentTime)`: expire stale ghosts
- `isStale(entityId, currentTime)`, `getGhostPosition(entityId, currentTime)`, `getActiveGhostCount()`
- `removeGhost(entityId)`, `getActiveGhosts()`
- `setClock(Clock)` for deterministic time

Pattern:

```java
var testClock = new TestClock(1000L);
var ghosts = new GhostStateManager(bounds, 100);  // (BubbleBounds, maxGhosts)
ghosts.setClock(testClock);

ghosts.updateGhost(sourceBubbleId, event);        // event created at T=1000
testClock.advance(500);
ghosts.tick(testClock.currentTimeMillis());
assertTrue(ghosts.isStale(entityId, testClock.currentTimeMillis()));
```

Ghost boundary detection lives in lucien (`GhostBoundaryDetector`, `GhostCoordinator`, package `forest.ghost`), not in this module.

---

## Concurrency tests

Concurrency tests check thread-safe behavior under concurrent access. The usual setup:

```java
@Test
void testConcurrentOperations() throws InterruptedException {
    int threads = 10;
    var latch = new CountDownLatch(threads);
    var executor = Executors.newFixedThreadPool(threads);
    try {
        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                try {
                    sharedObject.modify();
                } finally {
                    latch.countDown();
                }
            });
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS), "operations did not complete");
    } finally {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }
    assertEquals(threads, sharedObject.getCount());
}
```

Points that matter:

- `countDown()` in a `finally` block and a bounded `await` make the test fail fast instead of hanging.
- A `countDown()` that happens-before the `await()` return makes the worker's writes visible to the asserting thread. No sleep is needed for that. A `Thread.sleep` before an assertion does not add visibility; it only hides a missing ordering edge.
- Shut the executor down and wait for it to stop before asserting, so no worker touches the state during the check.
- Use a poll for an expected state only when the test is about eventual consistency. Poll with a bounded number of iterations or with the injected clock. Do not poll on `System.currentTimeMillis()`.

### Sleep in existing concurrency tests

`EntityMigrationStateMachineConcurrencyTest` (`causality/`) calls `Thread.sleep(50)` before some assertions. The sleep is a timing workaround that the current test history does not justify, and it conflicts with the "no sleep in tests" rule below. Replace it with a join on the executor, a bounded `awaitTermination`, or a latch that counts the final transitions. The file is not changed by this document.

### Common mistakes

1. Asserting right after `await` without `countDown()` in a `finally`, so a failed worker is silently counted as finished.
2. Calling `executor.shutdown()` after the assertions, so workers are still running during the check.
3. Using a fixed sleep to wait for a worker instead of waiting on the worker.

---

## Do's and don'ts

Do:

- Use the `Clock` interface for all time reads in production code, and inject `TestClock` in tests.
- Use `FakeNetworkChannel` for in-memory network tests, with `setSeed` when loss is involved.
- Use dynamic ports in tests (port 0, or `findAvailablePort()` as the multi-process tests do).
- Give every `@DisabledIfEnvironmentVariable` a `disabledReason` that names the cause.
- Bound every `await` with a timeout.

Don't:

- Call `System.currentTimeMillis()` or `System.nanoTime()` in production code or new tests.
- Use `Thread.sleep()` to wait for work. Wait on the work, or advance a `TestClock`.
- Hardcode ports.
- Leave executors running at the end of a test.
- Hide a flaky test without recording why.

---

## References

- `TEST_FRAMEWORK_GUIDE.md` (repository root): test execution, performance thresholds, flaky tests, concurrent test constraints, CI test distribution
- `DISABLED_TESTS_POLICY.md`: inventory and policy for disabled tests
- `H3_DETERMINISM_EPIC.md`: the Clock conversion work
- `ARCHITECTURE_DISTRIBUTED.md`: distributed design
- `TECHNICAL_DECISION_PARALLEL_CI.md`: how CI runs the test batches
