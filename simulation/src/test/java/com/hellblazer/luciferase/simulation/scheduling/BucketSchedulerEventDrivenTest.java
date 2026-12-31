package com.hellblazer.luciferase.simulation.scheduling;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.simulation.tick.EventEnds;
import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.api.EventListener;
import com.hellblazer.primeMover.api.Kronos;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.runtime.Kairos;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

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
    private final List<Throwable>                          uncaught     = new CopyOnWriteArrayList<>();
    private Thread.UncaughtExceptionHandler                handler;

    /** The system clock, run ahead by {@code skew} nanoseconds. */
    private static Clock aheadBy(AtomicLong skew) {
        return new Clock() {
            @Override
            public long currentTimeMillis() {
                return Clock.system().currentTimeMillis();
            }

            @Override
            public long nanoTime() {
                return Clock.system().nanoTime() + skew.get();
            }
        };
    }

    @BeforeEach
    void setUp() {
        // Prime-Mover evaluates events on threads of its own: what escapes the loop on one reaches only this handler
        handler = Thread.getDefaultUncaughtExceptionHandler();
        uncaught.clear();
        Thread.setDefaultUncaughtExceptionHandler((thread, thrown) -> uncaught.add(thrown));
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
        controller.stop();
        Thread.setDefaultUncaughtExceptionHandler(handler);
    }

    /** Physics that holds the first poll to reach it until the test releases it. */
    private final class HeldPoll implements java.util.function.LongConsumer {
        final CountDownLatch          held     = new CountDownLatch(1);
        final CountDownLatch          release  = new CountDownLatch(1);
        final AtomicBoolean           finished = new AtomicBoolean();
        EventEnds                     ends; // of the held poll, set once it is held
        private final AtomicBoolean   first    = new AtomicBoolean(true);

        @Override
        public void accept(long bucket) {
            processed.add(bucket);
            if (!first.compareAndSet(true, false)) {
                return;
            }
            held.countDown();
            try {
                release.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            finished.set(true);
        }
    }

    private HeldPoll startWithAHeldPoll() throws InterruptedException {
        var poll = new HeldPoll();
        scheduler.shutdown();
        scheduler = newScheduler(poll);
        bothReadyThrough(0L);
        scheduler.start();
        assertThat(poll.held.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).isTrue();
        poll.ends = EventEnds.of(controller);
        return poll;
    }

    /** Over 200 ms of simulated time one chain of polls evaluates one event a millisecond; two would evaluate two. */
    private void assertOneChainOfPolls() {
        var eventsBefore = controller.getTotalEvents();
        var timeBefore = controller.getCurrentTime();
        await().atMost(HANG_GUARD)
               .until(() -> controller.getCurrentTime() - timeBefore >= TimeUnit.MILLISECONDS.toNanos(200));
        var polls = controller.getTotalEvents() - eventsBefore;
        var simulatedMillis = (controller.getCurrentTime() - timeBefore) / 1_000_000;

        assertThat((long) polls)
            .as("one poll for each simulated millisecond over %d ms", simulatedMillis)
            .isLessThanOrEqualTo(simulatedMillis * 3 / 2);
    }

    /** Time moved on by {@code skipped}; a poll for each of its milliseconds would show in the events evaluated. */
    private void assertNoPollsOwed(long eventsBefore, long skipped) {
        assertThat((long) (controller.getTotalEvents() - eventsBefore))
            .as("events across the skipped time")
            .isLessThan(TimeUnit.NANOSECONDS.toMillis(skipped) / 4);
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

    /** A poll that throws schedules no next one: the next start() begins a new run instead of doing nothing. */
    @Test
    void startAfterAPollThrewPollsAgain() throws Exception {
        var ends = startWithAThrowingPoll();

        scheduler.start();

        await().atMost(HANG_GUARD).until(() -> !processed.isEmpty());
        assertThat(ends.failures()).as("only the first poll threw").hasSize(1);
    }

    /** A poll that throws ends the run: the scheduler says it is not running until start() begins another. */
    @Test
    void aSchedulerWhosePollThrewIsNotRunning() throws Exception {
        startWithAThrowingPoll();

        assertThat(scheduler.isRunning()).as("no poll follows the one that threw").isFalse();

        scheduler.start();
        assertThat(scheduler.isRunning()).isTrue();
    }

    /** Start a scheduler whose first poll throws out of its physics, and wait for that poll to be over. */
    private EventEnds startWithAThrowingPoll() throws InterruptedException {
        var thrown = new AtomicBoolean();
        scheduler.shutdown();
        scheduler = newScheduler(bucket -> {
            if (thrown.compareAndSet(false, true)) {
                throw new IllegalStateException("the poll fails");
            }
            processed.add(bucket);
        });
        bothReadyThrough(1L);
        var ends = EventEnds.of(controller);
        scheduler.start();
        ends.await();
        assertThat(ends.failures()).as("the premise: the poll threw").hasSize(1);
        return ends;
    }

    /** stop() returns only once the poll in flight has run to its end. */
    @Test
    void stopWaitsForThePollInFlight() throws Exception {
        var poll = startWithAHeldPoll();
        scheduler.setStopWaitForTesting(HANG_GUARD);
        var finishedWhenStopReturned = new AtomicBoolean();
        var stopper = new Thread(() -> {
            scheduler.stop();
            finishedWhenStopReturned.set(poll.finished.get());
        });
        stopper.start();
        // Either stop() is waiting, or it has already returned without doing so
        await().atMost(HANG_GUARD)
               .until(() -> stopper.getState() == Thread.State.TIMED_WAITING || !stopper.isAlive());

        poll.release.countDown();

        assertThat(stopper.join(HANG_GUARD)).isTrue();
        assertThat(finishedWhenStopReturned).as("the poll in flight finished before stop() returned").isTrue();
        poll.ends.await();
        assertThat(poll.ends.failures()).as("the held poll ran to its end without throwing").isEmpty();
        assertThat(uncaught).isEmpty();
    }

    /**
     * A stop that gives up on a poll in flight leaves the controller running, so a restart queues its first poll behind
     * that one: one chain of polls runs.
     */
    @Test
    void restartWhileAPollIsInFlightRunsOneChain() throws Exception {
        var poll = startWithAHeldPoll();
        scheduler.setStopWaitForTesting(Duration.ofMillis(1));
        scheduler.stop(); // gives up: the poll is held
        scheduler.start();

        poll.release.countDown();
        poll.ends.await(); // the held poll ends
        assertThat(poll.ends.failures()).isEmpty();

        assertOneChainOfPolls();
        scheduler.setStopWaitForTesting(HANG_GUARD);
        scheduler.stop();
        assertThat(uncaught).isEmpty();
    }

    /** The controller is its maker's: shutdown() waits for its own polls and leaves it running. */
    @Test
    void shutdownLeavesACallersControllerRunning() {
        var stops = countStopsOfANewController();
        var mine = newScheduler(processed::add);
        var other = newScheduler(processed::add);
        var otherClock = new PolledClock();
        other.setClock(otherClock);
        try {
            mine.start();
            other.start();
            awaitMorePolls();

            mine.shutdown();

            assertThat(stops).as("the other scheduler runs on this controller").hasValue(0);
            var seen = otherClock.reads.get();
            await().atMost(HANG_GUARD).until(() -> otherClock.reads.get() >= seen + 5);
        } finally {
            other.shutdown();
        }
        controller.stop(); // the owner, once both have shut down: no poll is left for it to catch
        assertThat(stops).hasValue(1);
        assertThat(uncaught).isEmpty();
    }

    /** So the controller's owner may stop it as soon as shutdown() returns. */
    @Test
    void shutdownReturnsWithNoPollQueued() throws Exception {
        var held = new AtomicBoolean(true);
        var offset = new AtomicLong();
        var idle = new RealTimeController("EventDrivenTest") {
            @Override
            public void start(long from) {
                offset.set(from);
                if (!held.get()) {
                    super.start(from);
                }
            }
        };
        controller = idle;
        var mine = newScheduler(processed::add);
        mine.setStopWaitForTesting(Duration.ofMinutes(10));
        mine.start(); // the first poll is queued, and nothing runs it yet
        var shutdown = new Thread(mine::shutdown);
        shutdown.start();
        await().atMost(HANG_GUARD)
               .until(() -> shutdown.getState() == Thread.State.TIMED_WAITING || !shutdown.isAlive());

        assertThat(shutdown.isAlive()).as("shutdown() waits while a poll is queued").isTrue();
        held.set(false);
        idle.start(offset.get());
        assertThat(shutdown.join(HANG_GUARD)).isTrue();
        assertThat(idle.getTotalEvents()).isEqualTo(1);
    }

    private AtomicInteger countStopsOfANewController() {
        var stops = new AtomicInteger();
        controller = new RealTimeController("EventDrivenTest") {
            @Override
            public void stop() {
                stops.incrementAndGet();
                super.stop();
            }
        };
        return stops;
    }

    /** The controller runs on after stop(); a restart moves its time on, so no polls are owed for the time stopped. */
    @Test
    void aRestartOwesNoPollsForTheTimeStoodStopped() {
        var skew = new AtomicLong();
        scheduler = new BucketScheduler<>(rollback, barrier, this::createCheckpoint, processed::add, controller,
                                          aheadBy(skew));
        scheduler.setClock(clock);
        scheduler.start();
        awaitMorePolls();
        scheduler.stop();
        var before = controller.getCurrentTime();
        var eventsBefore = controller.getTotalEvents();
        var hour = TimeUnit.HOURS.toNanos(1);

        skew.set(hour);
        try {
            scheduler.start();

            await().atMost(HANG_GUARD).until(() -> controller.getCurrentTime() - before >= hour);
        assertNoPollsOwed(eventsBefore, hour);
        } finally {
            skew.set(0);
        }
    }

    /**
     * The same when two schedulers share the controller and both were stopped: the other's polls after this one's
     * stop() do not make the restart think the controller has been kept up to date.
     */
    @Test
    void aRestartOnASharedControllerOwesNoPollsEither() {
        var skew = new AtomicLong();
        scheduler = new BucketScheduler<>(rollback, barrier, this::createCheckpoint, processed::add, controller,
                                          aheadBy(skew));
        scheduler.setClock(clock);
        var other = newScheduler(processed::add);
        var otherClock = new PolledClock(); // so that awaitMorePolls counts the polls of the first one only
        other.setClock(otherClock);
        try {
            scheduler.start();
            other.start();
            awaitMorePolls();
            scheduler.stop();
            var seen = otherClock.reads.get();
            await().atMost(HANG_GUARD).until(() -> otherClock.reads.get() >= seen + 5);
            other.stop();
            var before = controller.getCurrentTime();
            var eventsBefore = controller.getTotalEvents();
            var hour = TimeUnit.HOURS.toNanos(1);

            skew.set(hour);
            scheduler.start();

            await().atMost(HANG_GUARD).until(() -> controller.getCurrentTime() - before >= hour);
            assertNoPollsOwed(eventsBefore, hour);
        } finally {
            skew.set(0);
            other.shutdown();
        }
    }

    /** A controller that has run before is taken up where its time stands, not waited for from zero. */
    @Test
    void aControllerUsedBeforeDoesNotHoldBackTheFirstPoll() {
        controller.setCurrentTime(TimeUnit.HOURS.toNanos(1));

        scheduler.start();

        awaitMorePolls();
    }

    /** A callback that stops, restarts and stops again is the poll in flight: no stop() of it waits for itself. */
    @Test
    void aPollMayStopAndRestartItsOwnScheduler() throws Exception {
        var once = new AtomicBoolean(true);
        var returned = new CountDownLatch(1);
        scheduler = newScheduler(bucket -> {
            if (once.compareAndSet(true, false)) {
                scheduler.stop();
                scheduler.start();
                scheduler.stop();
                returned.countDown();
            }
        });
        scheduler.setStopWaitForTesting(Duration.ofMinutes(10));
        bothReadyThrough(0L);

        scheduler.start();

        assertThat(returned.await(HANG_GUARD.toMillis(), TimeUnit.MILLISECONDS))
            .as("a stop() within the poll waited for that poll").isTrue();
        assertThat(uncaught).isEmpty();
    }

    /** shutdown() is final: the owner may stop the controller, and one started again at once could lose a poll. */
    @Test
    void aShutDownSchedulerDoesNotStartAgain() {
        scheduler.start();
        awaitMorePolls();
        scheduler.shutdown();

        assertThatThrownBy(scheduler::start).isInstanceOf(IllegalStateException.class);
        assertThat(scheduler.isRunning()).isFalse();
    }

    /** A callback that stops the scheduler is not waited for by its own stop(), and the scheduler restarts. */
    @Test
    void aPollMayStopItsOwnScheduler() throws Exception {
        var stopped = new CountDownLatch(1);
        scheduler.shutdown();
        scheduler = newScheduler(bucket -> {
            processed.add(bucket);
            if (bucket == 1L) {
                scheduler.stop();
                stopped.countDown();
            }
        });
        scheduler.setStopWaitForTesting(HANG_GUARD.multipliedBy(2));
        bothReadyThrough(0L);
        scheduler.start();

        assertThat(stopped.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS))
            .as("stop() from a poll returns without waiting for that poll").isTrue();
        assertThat(scheduler.isRunning()).isFalse();

        bothReadyThrough(1L);
        scheduler.start();
        await().atMost(HANG_GUARD).until(() -> processed.contains(2L));
        scheduler.stop();
        assertThat(processed).containsExactly(1L, 2L);
        assertThat(uncaught).isEmpty();
    }

    /** A shutdown on the controller's thread before the first poll cannot wait there for that poll. */
    @Test
    void shutdownOnTheControllersThreadBeforeTheFirstPollDoesNotWaitForIt() throws Exception {
        scheduler.setStopWaitForTesting(HANG_GUARD.multipliedBy(2));
        var returned = new CountDownLatch(1);
        controller.start();

        controller.submit(() -> {
            scheduler.start(); // queues the first poll, which runs only once this event has returned
            scheduler.shutdown();
            returned.countDown();
        });

        assertThat(returned.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS))
            .as("shutdown() held the controller's thread").isTrue();
        assertThat(processed).isEmpty();
        assertThat(uncaught).isEmpty();
    }

    /** A poll that throws ends its chain, so shutdown() has nothing left to wait for. */
    @Test
    void shutdownDoesNotWaitForAPollThatThrew() throws Exception {
        scheduler.shutdown();
        scheduler = newScheduler(bucket -> {
            throw new IllegalStateException("the poll fails");
        });
        bothReadyThrough(0L);
        scheduler.setStopWaitForTesting(Duration.ofSeconds(120));
        var ends = EventEnds.of(controller);
        scheduler.start();
        ends.await();
        assertThat(ends.failures()).hasSize(1);
        var down = new CountDownLatch(1);
        var failed = scheduler;
        try {
            Thread.ofVirtual().start(() -> {
                failed.shutdown();
                down.countDown();
            });

            assertThat(down.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).as("shutdown() waited for the poll")
                                                                           .isTrue();
        } finally {
            failed.setStopWaitForTesting(Duration.ofMillis(1)); // for tearDown, if the chain was left open
        }
    }

    /** shutdown() takes the scheduler's listener off the caller's controller, which others go on using. */
    @Test
    void shutdownTakesItsListenerOffTheCallersController() {
        var listening = new CopyOnWriteArrayList<EventListener>();
        var callers = new RealTimeController("EventDrivenTestListeners") {
            @Override
            public synchronized void addEventListener(EventListener listener) {
                listening.add(listener);
                super.addEventListener(listener);
            }

            @Override
            public synchronized void removeEventListener(EventListener listener) {
                listening.remove(listener);
                super.removeEventListener(listener);
            }
        };
        var first = new BucketScheduler<>(rollback, barrier, this::createCheckpoint, processed::add, callers);
        var second = new BucketScheduler<>(rollback, barrier, this::createCheckpoint, processed::add, callers);
        assertThat(listening).hasSize(2);

        first.shutdown();
        assertThat(listening).hasSize(1);
        second.shutdown();
        assertThat(listening).isEmpty();
    }


    /**
     * A scheduler built by an event of a controller that is already running has not seen that event start, and knows
     * its thread for the controller's all the same: shutdown() made there does not wait for a poll that cannot run.
     */
    @Test
    void shutdownInTheEventThatBuiltTheSchedulerDoesNotWaitForItsPoll() throws Exception {
        scheduler.shutdown();
        scheduler = null;
        controller.start();
        var returned = new CountDownLatch(1);

        controller.submit(() -> {
            var built = newScheduler(processed::add);
            built.setStopWaitForTesting(Duration.ofSeconds(120));
            built.start(); // queues the first poll, which runs only once this event has returned
            built.shutdown();
            returned.countDown();
        });

        assertThat(returned.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).as("shutdown() held the controller")
                                                                           .isTrue();
        assertThat(checkpointed).isEmpty();
    }

    /** An event of a caller's own which blocks: {@code before} runs while it is blocked, {@code after} once resumed. */
    @Entity
    public static class Blocker {
        public void hold(Runnable before) {
            before.run();
        }

        public void blockThen(Runnable before, Runnable after) {
            this.hold(before); // due now, so it runs before the sleep ends
            Kronos.blockingSleep(TimeUnit.MILLISECONDS.toNanos(1));
            after.run();
        }
    }

    /**
     * An event that blocked before the scheduler was built started unseen, and resumes on a thread no start was heard
     * on. shutdown() made there knows it for the controller's and does not wait for a poll that cannot run.
     */
    @Test
    void shutdownInAnEventThatBlockedBeforeTheSchedulerWasBuiltDoesNotWaitForItsPoll() throws Exception {
        scheduler.shutdown();
        scheduler = null;
        var built = new AtomicReference<BucketScheduler<TestEntityID, TestEntityState>>();
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        var blocker = new Blocker();
        controller.start();
        try {
            controller.submit(() -> blocker.blockThen(() -> {
                held.countDown();
                hold(release);
            }, () -> {
                built.get().start(); // queues the first poll, which runs only once this event has returned
                built.get().shutdown();
                returned.countDown();
            }));
            assertThat(held.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).as("the event did not block").isTrue();
            built.set(newScheduler(processed::add));
            built.get().setStopWaitForTesting(HANG_GUARD.multipliedBy(2));
        } finally {
            release.countDown();
        }

        assertThat(returned.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).as("shutdown() held the controller")
                                                                           .isTrue();
        assertThat(checkpointed).isEmpty();
    }

    /**
     * An event of another controller that has bound this one to build a scheduler is not taken for an event of this one
     * once it has returned: shutdown() in a later event of the other controller waits for the queued poll.
     */
    @Test
    void shutdownInALaterEventOfAnotherControllerWaitsForTheQueuedPoll() throws Exception {
        scheduler.shutdown();
        scheduler = null;
        var other = new RealTimeController("EventDrivenTestOther");
        var built = new AtomicReference<BucketScheduler<TestEntityID, TestEntityState>>();
        var builtOn = new AtomicReference<Thread>();
        var shutOn = new AtomicReference<Thread>();
        var waited = new AtomicLong();
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        var bound = Duration.ofMillis(500);
        controller.start();
        other.start();
        try {
            controller.submit(() -> {
                held.countDown();
                hold(release); // the poll queued behind this one cannot run
            });
            assertThat(held.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).isTrue();
            other.submit(() -> {
                builtOn.set(Thread.currentThread());
                Kairos.setController(controller);
                built.set(newScheduler(processed::add));
                built.get().setStopWaitForTesting(bound);
            });
            other.submit(() -> {
                shutOn.set(Thread.currentThread());
                built.get().start();
                var from = System.nanoTime();
                built.get().shutdown();
                waited.set(System.nanoTime() - from);
                returned.countDown();
            });

            assertThat(returned.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(shutOn.get()).as("the premise: both events ran on one thread").isSameAs(builtOn.get());
            // A lower bound: a shutdown that waited for the poll took at least the wait it was given
            assertThat(waited.get()).as("shutdown() did not wait for the queued poll")
                                    .isGreaterThanOrEqualTo(bound.toNanos());
        } finally {
            release.countDown();
            other.close();
        }
    }

    /**
     * Today's limit: while an event of another controller has bound this one itself, and no event of this one has
     * started on its thread, shutdown() there is taken for one on this controller's thread and does not wait for the
     * queued poll.
     */
    @Test
    void shutdownInAnotherControllersEventThatHasThisOneBoundDoesNotWaitForTheQueuedPoll() throws Exception {
        scheduler.shutdown();
        scheduler = null;
        var other = new RealTimeController("EventDrivenTestOther");
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        controller.start();
        other.start();
        try {
            controller.submit(() -> {
                held.countDown();
                hold(release); // the poll queued behind this one cannot run
            });
            assertThat(held.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).isTrue();
            other.submit(() -> {
                Kairos.setController(controller);
                var built = newScheduler(processed::add);
                built.setStopWaitForTesting(HANG_GUARD.multipliedBy(2));
                built.start();
                built.shutdown();
                returned.countDown();
            });

            assertThat(returned.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).as("shutdown() waited for the poll")
                                                                               .isTrue();
            assertThat(checkpointed).as("the poll was still queued").isEmpty();
        } finally {
            release.countDown();
            other.close();
        }
    }

    /**
     * The constructor leaves the controller bound to the thread that calls it. An event of another controller that
     * builds a scheduler is not thereby taken for an event of this one: shutdown() made in it waits for the queued
     * poll.
     */
    @Test
    void shutdownInTheEventOfAnotherControllerThatBuiltTheSchedulerWaitsForTheQueuedPoll() throws Exception {
        var bound = Duration.ofMillis(500);

        var waited = shutdownTimeInAnotherControllersEvent(bound, () -> newScheduler(processed::add));

        // A lower bound: a shutdown that waited for the poll took at least the wait it was given
        assertThat(waited).as("shutdown() did not wait for the queued poll").isGreaterThanOrEqualTo(bound.toNanos());
    }

    /**
     * A second scheduler built by the same event finds this controller bound already, by the first one's constructor.
     * The event is another controller's all the same.
     */
    @Test
    void shutdownOfASecondSchedulerBuiltInAnotherControllersEventWaitsForTheQueuedPoll() throws Exception {
        var bound = Duration.ofMillis(500);

        var waited = shutdownTimeInAnotherControllersEvent(bound, () -> {
            newScheduler(processed::add); // leaves this controller bound to the event
            return newScheduler(processed::add);
        });

        assertThat(waited).as("shutdown() did not wait for the queued poll").isGreaterThanOrEqualTo(bound.toNanos());
    }

    /**
     * How long shutdown() takes in an event of another controller, for the scheduler {@code build} makes there, while
     * this controller is held so that the poll queued on it cannot run.
     */
    private long shutdownTimeInAnotherControllersEvent(
    Duration stopWait, Supplier<BucketScheduler<TestEntityID, TestEntityState>> build) throws Exception {
        scheduler.shutdown();
        scheduler = null;
        var other = new RealTimeController("EventDrivenTestOther");
        var waited = new AtomicLong();
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        controller.start();
        other.start();
        try {
            controller.submit(() -> {
                held.countDown();
                hold(release); // the poll queued behind this one cannot run
            });
            assertThat(held.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).isTrue();
            other.submit(() -> {
                var built = build.get();
                built.setStopWaitForTesting(stopWait);
                built.start();
                var from = System.nanoTime();
                built.shutdown();
                waited.set(System.nanoTime() - from);
                returned.countDown();
            });

            assertThat(returned.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).isTrue();
            return waited.get();
        } finally {
            release.countDown();
            other.close();
        }
    }

    /**
     * The other side of that: an event of this controller which has another one bound when it builds a scheduler cannot
     * be told from an event of that other one. shutdown() made in it holds the controller for the wait it is given, and
     * returns with the poll queued.
     */
    @Test
    void shutdownInAnEventThatHadAnotherControllerBoundWhenItBuiltTheSchedulerWaitsOutItsBound() throws Exception {
        scheduler.shutdown();
        scheduler = null;
        var other = new RealTimeController("EventDrivenTestOther"); // bound only, never started
        var waited = new AtomicLong();
        var returned = new CountDownLatch(1);
        var bound = Duration.ofMillis(500);
        controller.start();
        try {
            controller.submit(() -> {
                Kairos.setController(other);
                var built = newScheduler(processed::add);
                built.setStopWaitForTesting(bound);
                built.start();
                var from = System.nanoTime();
                built.shutdown();
                waited.set(System.nanoTime() - from);
                returned.countDown();
            });

            assertThat(returned.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).isTrue();
            assertThat(waited.get()).as("shutdown() knew the event for this controller's")
                                    .isGreaterThanOrEqualTo(bound.toNanos());
        } finally {
            other.close();
        }
    }

    /**
     * An event that was taken for another controller's does not mark its thread for good while a user of the
     * controller is still listening: once an event of this controller has been seen to start there, a scheduler built
     * while a later one runs knows that one for this controller's.
     */
    @Test
    void shutdownInALaterEventOfTheThreadKnowsItAgain() throws Exception {
        scheduler.shutdown();
        scheduler = null;
        var other = new RealTimeController("EventDrivenTestOther"); // bound only, never started
        var later = new AtomicReference<BucketScheduler<TestEntityID, TestEntityState>>();
        var builtOn = new AtomicReference<Thread>();
        var shutOn = new AtomicReference<Thread>();
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        controller.start();
        try {
            controller.submit(() -> {
                builtOn.set(Thread.currentThread());
                Kairos.setController(other);
                newScheduler(processed::add); // takes this thread for another controller's, and listens from here on
            });
            controller.submit(() -> {
                shutOn.set(Thread.currentThread());
                held.countDown();
                hold(release);
                later.get().start(); // queues the first poll, which runs only once this event has returned
                later.get().shutdown();
                returned.countDown();
            });
            assertThat(held.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).isTrue();
            later.set(newScheduler(processed::add)); // has not seen the running event start
            later.get().setStopWaitForTesting(HANG_GUARD.multipliedBy(2));
            release.countDown();

            assertThat(returned.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS)).as("shutdown() held the controller")
                                                                               .isTrue();
            assertThat(shutOn.get()).as("the premise: both events ran on one thread").isSameAs(builtOn.get());
        } finally {
            release.countDown();
            other.close();
        }
    }

    private static void hold(CountDownLatch release) {
        try {
            release.await(HANG_GUARD.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

}
