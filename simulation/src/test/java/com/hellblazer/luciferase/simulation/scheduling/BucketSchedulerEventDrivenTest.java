package com.hellblazer.luciferase.simulation.scheduling;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.primeMover.controllers.RealTimeController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * Tests for BucketScheduler event-driven advancement (Phase 3).
 * <p>
 * Validates the Prime-Mover @Entity pattern with event-driven polling:
 * <ul>
 *   <li>Bucket advancement via events (not blocking calls)</li>
 *   <li>1ms polling for barrier synchronization</li>
 *   <li>200ms timeout handling with graceful degradation</li>
 *   <li>CausalRollback integration (checkpoint creation)</li>
 *   <li>Neighbor synchronization during polling</li>
 * </ul>
 * <p>
 * The barrier timeout is read from an injected {@link TestClock} that stands still unless a test moves it, so a
 * bucket advances only when the neighbors are ready or the test says the time has passed. No test sleeps.
 *
 * @author hal.hildebrand
 */
class BucketSchedulerEventDrivenTest {

    // Simple EntityID implementation for testing
    static class TestEntityID implements EntityID {
        private final String id;

        TestEntityID(String id) {
            this.id = id;
        }

        @Override
        public String toDebugString() {
            return id;
        }

        @Override
        public int compareTo(EntityID other) {
            return id.compareTo(other.toDebugString());
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TestEntityID that)) return false;
            return id.equals(that.id);
        }

        @Override
        public int hashCode() {
            return id.hashCode();
        }
    }

    // Simple test content
    static class TestEntityState {
        private final String data;
        private final long version;

        TestEntityState(String data, long version) {
            this.data = data;
            this.version = version;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof TestEntityState that)) return false;
            return version == that.version && data.equals(that.data);
        }

        @Override
        public int hashCode() {
            return Objects.hash(data, version);
        }
    }

    /** A hang guard on every wait, not a performance bound. */
    private static final Duration HANG_GUARD = Duration.ofSeconds(60);

    /** A {@link TestClock} that counts its reads: the scheduler reads it on every poll that finds it must wait. */
    private static final class PolledClock implements Clock {
        final TestClock     time  = new TestClock(1_000L);
        final AtomicInteger reads = new AtomicInteger();

        @Override
        public long currentTimeMillis() {
            reads.incrementAndGet();
            return time.currentTimeMillis();
        }
    }

    private BucketScheduler<TestEntityID, TestEntityState> scheduler;
    private CausalRollback<TestEntityID, TestEntityState>  rollback;
    private BucketBarrier                                  barrier;
    private RealTimeController                             controller;
    private PolledClock                                    clock;
    private UUID                                           neighborId1;
    private UUID                                           neighborId2;
    private final List<Long>                               checkpointed = new CopyOnWriteArrayList<>();
    private final List<Long>                               processed    = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        rollback = new CausalRollback<>();
        neighborId1 = UUID.randomUUID();
        neighborId2 = UUID.randomUUID();
        barrier = new BucketBarrier(Set.of(neighborId1, neighborId2));
        controller = new RealTimeController("EventDrivenTest");
        clock = new PolledClock();
        checkpointed.clear();
        processed.clear();
        scheduler = newScheduler(processed::add);
    }

    private BucketScheduler<TestEntityID, TestEntityState> newScheduler(java.util.function.LongConsumer physics) {
        var created = new BucketScheduler<>(rollback, barrier, this::createCheckpoint, physics, controller);
        created.setClock(clock);
        return created;
    }

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.shutdown();
        }
    }

    // Checkpoint callback for testing
    private void createCheckpoint(long bucket) {
        var entityId = new TestEntityID("entity-1");
        var state = new TestEntityState("data-" + bucket, bucket);
        rollback.checkpoint(bucket, Map.of(entityId, state), Set.of());
        checkpointed.add(bucket);
    }

    private void bothReadyThrough(long bucket) {
        barrier.recordNeighborReady(neighborId1, bucket);
        barrier.recordNeighborReady(neighborId2, bucket);
    }

    /** Wait until the scheduler has polled the barrier a few more times without being able to move. */
    private void awaitMorePolls() {
        var seen = clock.reads.get();
        await().atMost(HANG_GUARD).until(() -> clock.reads.get() >= seen + 5);
    }

    private void awaitCheckpoints(int count) {
        await().atMost(HANG_GUARD).until(() -> checkpointed.size() >= count);
    }

    /**
     * Test 1: Event-driven advancement - verify buckets advance via events.
     */
    @Test
    void testEventDrivenAdvancement() {
        bothReadyThrough(0L);

        scheduler.start();
        assertThat(scheduler.isRunning()).isTrue();

        awaitCheckpoints(2);
        awaitMorePolls(); // on bucket 1, whose neighbors are not ready, with the clock standing still

        scheduler.stop();
        assertThat(scheduler.isRunning()).isFalse();

        assertThat(scheduler.getCurrentBucket()).isEqualTo(1L);
        assertThat(checkpointed).containsExactly(0L, 1L);
        assertThat(processed).containsExactly(1L);
    }

    /**
     * Test 2: Barrier polling - the scheduler keeps polling while it waits and moves as soon as the neighbors are
     * ready. How soon is {@link #barrierPollingDetectsReadyNeighborsQuickly()}.
     */
    @Test
    void testBarrierPolling() {
        scheduler.start();

        awaitMorePolls();
        assertThat(processed).isEmpty();
        assertThat(scheduler.getCurrentBucket()).isZero();

        bothReadyThrough(0L);

        await().atMost(HANG_GUARD).until(() -> !processed.isEmpty());
        scheduler.stop();

        assertThat(processed).containsExactly(1L);
    }

    /**
     * Wall-clock half of {@link #testBarrierPolling()}: with 1ms polling, ready neighbors are seen within 50ms.
     */
    @Test
    @Tag("performance")
    void barrierPollingDetectsReadyNeighborsQuickly() {
        var seenAt = new AtomicReference<Long>();
        scheduler.shutdown();
        scheduler = newScheduler(bucket -> seenAt.compareAndSet(null, System.nanoTime()));
        scheduler.start();
        awaitMorePolls();

        var readyAt = System.nanoTime();
        bothReadyThrough(0L);
        await().atMost(HANG_GUARD).until(() -> seenAt.get() != null);

        assertThat((seenAt.get() - readyAt) / 1_000_000)
            .as("Should detect ready neighbors within 50ms (1ms polling)")
            .isLessThan(50L);
    }

    /**
     * Test 3: Timeout handling - the scheduler waits out 200ms of its clock and then moves without the missing
     * neighbor.
     */
    @Test
    void testTimeoutHandling() {
        // Only one neighbor ready (second neighbor missing)
        barrier.recordNeighborReady(neighborId1, 0L);

        scheduler.start();
        awaitMorePolls();

        clock.time.advance(200); // exactly the timeout: not yet over it
        awaitMorePolls();
        assertThat(processed).isEmpty();

        clock.time.advance(1);
        await().atMost(HANG_GUARD).until(() -> !processed.isEmpty());
        awaitCheckpoints(2);
        awaitMorePolls(); // the wait for bucket 1 starts again from the time it began

        scheduler.stop();

        assertThat(processed).containsExactly(1L);
        assertThat(checkpointed).containsExactly(0L, 1L);
    }

    /**
     * Test 4: Checkpoint integration - verify CausalRollback integration.
     */
    @Test
    void testCheckpointIntegration() {
        bothReadyThrough(4L); // ready for buckets 0 to 4

        scheduler.start();
        awaitCheckpoints(6);
        awaitMorePolls();
        scheduler.stop();

        assertThat(scheduler.getCurrentBucket()).isEqualTo(5L);
        assertThat(checkpointed).containsExactly(0L, 1L, 2L, 3L, 4L, 5L);
        // CausalRollback keeps the last 2 checkpoints
        assertThat(rollback.hasCheckpointForBucket(5L)).isTrue();
        assertThat(rollback.hasCheckpointForBucket(4L)).isTrue();
        assertThat(rollback.hasCheckpointForBucket(3L)).isFalse();
    }

    /**
     * Test 5: Neighbor synchronization - simulate neighbor arrivals during polling.
     * <p>
     * This test simulates a distributed scenario where neighbors arrive at different times.
     */
    @Test
    void testNeighborSync() {
        scheduler.start();
        awaitMorePolls();

        barrier.recordNeighborReady(neighborId1, 0L);
        awaitMorePolls();
        assertThat(processed).as("one neighbor is still missing").isEmpty();

        barrier.recordNeighborReady(neighborId2, 0L);
        awaitCheckpoints(2);
        awaitMorePolls();
        scheduler.stop();

        assertThat(processed).containsExactly(1L);
        assertThat(checkpointed).as("one checkpoint for each bucket").containsExactly(0L, 1L);
    }

    /**
     * Test lifecycle methods.
     */
    @Test
    void testLifecycle() {
        assertThat(scheduler.isRunning()).isFalse()
            .describedAs("Should not be running initially");

        assertThat(scheduler.getCurrentBucket()).isEqualTo(0L)
            .describedAs("Initial bucket should be 0");

        scheduler.start();
        assertThat(scheduler.isRunning()).isTrue()
            .describedAs("Should be running after start");

        scheduler.stop();
        assertThat(scheduler.isRunning()).isFalse()
            .describedAs("Should not be running after stop");
    }

    /**
     * Test constructor validation.
     */
    @Test
    void testConstructorValidation() {
        assertThatThrownBy(() ->
            new BucketScheduler<TestEntityID, TestEntityState>(
                null, barrier, this::createCheckpoint, processed::add, controller))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Rollback cannot be null");

        assertThatThrownBy(() ->
            new BucketScheduler<TestEntityID, TestEntityState>(
                rollback, null, this::createCheckpoint, processed::add, controller))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Barrier cannot be null");

        assertThatThrownBy(() ->
            new BucketScheduler<TestEntityID, TestEntityState>(
                rollback, barrier, null, processed::add, controller))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Checkpoint callback cannot be null");

        assertThatThrownBy(() ->
            new BucketScheduler<TestEntityID, TestEntityState>(
                rollback, barrier, this::createCheckpoint, null, controller))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Physics callback cannot be null");

        assertThatThrownBy(() ->
            new BucketScheduler<TestEntityID, TestEntityState>(
                rollback, barrier, this::createCheckpoint, processed::add, null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Controller cannot be null");
    }

    /**
     * Test getters.
     */
    @Test
    void testGetters() {
        assertThat(scheduler.getRollback()).isSameAs(rollback);
        assertThat(scheduler.getBarrier()).isSameAs(barrier);
        assertThat(scheduler.getController()).isSameAs(controller);
    }

    /**
     * Test multiple start/stop cycles: the second run takes up where the first stopped.
     */
    @Test
    void testMultipleStartStopCycles() {
        bothReadyThrough(1L);

        scheduler.start();
        awaitCheckpoints(3);
        scheduler.stop();
        assertThat(scheduler.getCurrentBucket()).isEqualTo(2L);

        bothReadyThrough(3L);
        scheduler.start();
        await().atMost(HANG_GUARD).until(() -> processed.size() >= 4);
        scheduler.stop();

        assertThat(scheduler.getCurrentBucket()).isEqualTo(4L);
        assertThat(processed).containsExactly(1L, 2L, 3L, 4L);
    }

    /**
     * A scheduler runs on its own controller, also when another scheduler has been made on the same thread since.
     */
    @Test
    void aLaterSchedulerDoesNotTakeOverTheFirst() {
        var other = new BucketScheduler<>(new CausalRollback<TestEntityID, TestEntityState>(), barrier,
                                          this::createCheckpoint, processed::add,
                                          new RealTimeController("EventDrivenTestOther"));
        bothReadyThrough(0L);

        scheduler.start();

        await().atMost(HANG_GUARD).until(() -> !processed.isEmpty());
        scheduler.stop();
        assertThat(scheduler.getCurrentBucket()).isEqualTo(1L);
        assertThat(other.getCurrentBucket()).isZero();
    }

    /**
     * A scheduler stopped while it waited gives the neighbors the whole wait again when it restarts: the time it
     * stood stopped does not count against them.
     */
    @Test
    void timeStoodStoppedIsNotPartOfTheWait() {
        scheduler.start();
        awaitMorePolls();
        scheduler.stop();

        clock.time.advance(10_000);
        scheduler.start();
        awaitMorePolls();
        assertThat(processed).as("no neighbor is ready and no time has passed since the restart").isEmpty();

        clock.time.advance(201);
        await().atMost(HANG_GUARD).until(() -> !processed.isEmpty());
        awaitCheckpoints(2);
        scheduler.stop();
        assertThat(checkpointed).as("the interrupted wait did not checkpoint its bucket again").containsExactly(0L, 1L);
    }

    /**
     * A scheduler that had run for an hour before it was stopped starts again at once. Its events carry the
     * controller's simulated time, which a restart must take up and not count from zero.
     */
    @Test
    void restartDoesNotWaitOutThePreviousRun() {
        controller.advance(TimeUnit.HOURS.toNanos(1));
        bothReadyThrough(0L);

        scheduler.start();

        await().atMost(HANG_GUARD).until(() -> !processed.isEmpty());
        scheduler.stop();
        assertThat(processed).containsExactly(1L);
    }

    /**
     * Stopping while a poll is running leaves that poll to schedule the next one. A restart must not run it beside its
     * own: two chains of polls would poll twice each millisecond, and one more for every such restart.
     */
    @Test
    void restartAfterAStopInsideAPollRunsOneChain() throws Exception {
        var holdOnce = new AtomicBoolean(true);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var poller = new AtomicReference<Thread>();
        scheduler.shutdown();
        scheduler = newScheduler(bucket -> {
            processed.add(bucket);
            if (holdOnce.compareAndSet(true, false)) {
                poller.set(Thread.currentThread());
                held.countDown();
                try {
                    release.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        bothReadyThrough(0L);
        scheduler.start();
        assertThat(held.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).isTrue();
        scheduler.stop();
        release.countDown();
        // PrimeMover throws on the poll's thread when its controller was stopped meanwhile; the poll itself has run
        assertThat(poller.get().join(HANG_GUARD)).as("the held poll ends").isTrue();

        var eventsBefore = controller.getTotalEvents();
        var timeBefore = controller.getCurrentTime();
        scheduler.start();
        await().atMost(HANG_GUARD)
               .until(() -> controller.getCurrentTime() - timeBefore >= TimeUnit.MILLISECONDS.toNanos(200));
        scheduler.stop();
        var polls = controller.getTotalEvents() - eventsBefore;
        var simulatedMillis = (controller.getCurrentTime() - timeBefore) / 1_000_000;

        assertThat((long) polls)
            .as("one poll for each simulated millisecond over %d ms", simulatedMillis)
            .isLessThanOrEqualTo(simulatedMillis * 3 / 2);
    }
}
