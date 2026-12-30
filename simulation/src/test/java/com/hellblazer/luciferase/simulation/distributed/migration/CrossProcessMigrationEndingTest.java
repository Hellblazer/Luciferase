/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.distributed.migration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.tick.EventEnds;
import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.api.Controller;
import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.EventListener;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.runtime.EventImpl;
import com.hellblazer.primeMover.runtime.Kairos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static com.hellblazer.luciferase.simulation.distributed.migration.MigrationAwait.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * How a migration ends when something other than the migration ends it: the coordinator stops, the orphan pass gives
 * up, the start throws, the store cannot record, or a caller cancels its wait. Also that every migration that has not
 * ended stays tracked.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class CrossProcessMigrationEndingTest {

    private static final String ENTITY     = "ending-entity";
    private static final String OTHER_ENTITY = "other-entity";
    private static final String STOPPED    = "COORDINATOR_STOPPED";
    private static final String ORPHANED   = "ORPHANED_CLEANUP";
    private static final long   ORPHAN_AGE = 5 * 60_000L;

    @TempDir
    Path tempDir;

    private final List<AutoCloseable> closeAfter = new CopyOnWriteArrayList<>();

    private TestClock             clock;
    private MigrationMetrics      metrics;
    private IdempotencyStore      store;
    private CrossProcessMigration migration;
    private ClockedBubble         a;
    private ClockedBubble         b;

    @BeforeEach
    void setUp() {
        clock = new TestClock(10_000_000L);
        metrics = new MigrationMetrics();
        a = new ClockedBubble(clock);
        b = new ClockedBubble(clock);
        a.put(ENTITY);
        coordinator(new IdempotencyStore(60_000L), MigrationConfig.defaults());
    }

    @AfterEach
    void tearDown() throws Exception {
        migration.stop();
        for (var closeable : closeAfter) {
            closeable.close();
        }
    }

    // ---- the store cannot record ----

    @Test
    void aRecordThatThrowsStillAnswersIsLoggedAndTheRequestExpires() throws Exception {
        migration.stop();
        coordinator(new IdempotencyStore(60_000L) {
            @Override
            public void completeRequest(UUID requestId, CompletableFuture<MigrationResult> future,
                                        MigrationResult result) {
                throw new IllegalStateException("store down");
            }
        }, MigrationConfig.defaults());
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(CrossProcessMigration.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        var id = UUID.randomUUID();
        try {
            var result = await(migration.migrate(id, ENTITY, a, b));

            assertTrue(result.success(), "the caller gets the migration's own result: " + result.reason());
            assertTrue(appender.list.stream()
                                    .anyMatch(e -> e.getLevel() == Level.ERROR && e.getFormattedMessage()
                                                                                   .contains(id.toString())),
                       "the lost record is logged with its request id");
            assertSame(result, await(migration.migrate(id, ENTITY, a, b)), "a duplicate gets the stored success");

            store.cleanup();
            assertEquals(1, store.requestCount(), "kept for the time to live");
            clock.advance(60_001L);
            store.cleanup();
            assertEquals(0, store.requestCount(), "and then forgotten, not kept forever");
        } finally {
            logger.detachAppender(appender);
        }
    }

    // ---- stop() and a start that throws ----

    @Test
    void afterStopARequestIsRefusedAndNothingIsRecorded() {
        migration.stop();

        var future = migration.migrate(UUID.randomUUID(), ENTITY, a, b);

        assertRefused(future, STOPPED);
        assertEquals(0, store.requestCount());
        assertTrue(a.holds(ENTITY), "nothing moved");
    }

    @Test
    void stopEndsAQueuedMigration() {
        holdStarts();
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        var repeat = migration.migrate(id, ENTITY, a, b);

        migration.stop();

        assertRefused(future, STOPPED);
        assertRefused(repeat, STOPPED);
        assertEquals(0, store.requestCount(), "it never ran: the id is free");
        assertEquals(0, migration.getActiveEntityCount());
        assertTrue(a.holds(ENTITY));
    }

    @Test
    void stopEndsAMigrationWaitingForTheEntityLock() throws Exception {
        migration.stop();
        coordinator(new IdempotencyStore(60_000L), new MigrationConfig(100L, 300L, 1_000_000L, 1_000_000));
        try (var hold = migration.tryHold(ENTITY)) {
            assertNotNull(hold);
            var future = migration.migrate(UUID.randomUUID(), ENTITY, a, b);

            migration.stop();

            assertRefused(future, STOPPED);
            assertEquals(0, store.requestCount());
        }
    }

    @Test
    void stopWaitsForARunningMigration() throws Exception {
        migration.setStopWaitForTesting(60_000L);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var future = migration.migrate(UUID.randomUUID(), ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));

        var stopper = new Thread(migration::stop, "stopper");
        stopper.start();
        try {
            poll(() -> stopper.getState() == Thread.State.TERMINATED || waitsOnAFuture(stopper));
            assertTrue(stopper.isAlive(), "stop waits for the migration that is running");
        } finally {
            release.countDown();
        }
        stopper.join(TimeUnit.SECONDS.toMillis(60));

        assertTrue(future.isDone(), "and its future is complete when stop returns");
        assertTrue(await(future).success(), "with its real result");
    }

    /**
     * The recorded answer wakes stop() before every caller's future has been completed from it. Here the thread
     * completing them is held inside a later caller's callback, with the first caller still to be told.
     */
    @Test
    void stopReturnsOnlyAfterEveryCallerHasBeenTold() throws Exception {
        migration.setStopWaitForTesting(60_000L);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        var telling = new CountDownLatch(1);
        var carryOn = new CountDownLatch(1);
        migration.migrate(id, ENTITY, a, b).whenComplete((result, exception) -> block(telling, carryOn));

        var stopper = new Thread(migration::stop, "stopper");
        stopper.start();
        try {
            poll(() -> waitsOnAFuture(stopper));
            release.countDown();
            assertTrue(telling.await(60, TimeUnit.SECONDS));
            stopper.join(TimeUnit.SECONDS.toMillis(2)); // a stop() that does not wait is over long before this
            assertTrue(stopper.isAlive() || future.isDone(), "stop returned before the first caller was told");
        } finally {
            release.countDown();
            carryOn.countDown();
        }
        stopper.join(TimeUnit.SECONDS.toMillis(60));
        assertTrue(future.isDone());
    }

    /**
     * A future's callback runs on the thread that is completing the callers' futures, before that thread has said it
     * is done. A stop() made there must not wait for it to say so.
     */
    @Test
    void stopFromAFuturesCallbackDoesNotWaitForItsOwnAttempt() throws Exception {
        migration.setStopWaitForTesting(600_000L);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        var telling = new AtomicReference<Thread>();
        var returned = new CountDownLatch(1);
        migration.migrate(id, ENTITY, a, b).whenComplete((result, exception) -> {
            telling.set(Thread.currentThread());
            migration.stop();
            returned.countDown();
        });
        try {
            release.countDown();
            // either stop() returns, or it is seen waiting on a future
            poll(() -> returned.getCount() == 0 || telling.get() != null && blockedInGet(telling.get()));
            assertEquals(0, returned.getCount(), "stop() waited for the attempt whose callback called it");
            poll(future::isDone); // told when the callback returns
            assertTrue(future.get().success());
        } finally {
            if (returned.getCount() != 0 && telling.get() != null) {
                telling.get().interrupt(); // ends the wait, so that a failure here does not stall the class
            }
        }
    }

    /**
     * A future's callback runs on the event of the migration that completed it. A stop() made there cannot stop the
     * controller under that event, and must not wait for the event to end: it is stopped once it has.
     */
    @Test
    void stopFromAFuturesCallbackDoesNotWaitForItsOwnEvent() throws Exception {
        migration.setControllerStopWaitForTesting(90_000L); // longer than the wait for the callback below
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var future = migration.migrate(ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        var returned = new CountDownLatch(1);
        future.whenComplete((result, exception) -> {
            migration.stop();
            returned.countDown();
        });
        release.countDown();

        assertTrue(returned.await(60, TimeUnit.SECONDS), "stop() waited for the event it was called from");
        poll(() -> !migration.isControllerRunningForTesting());
    }

    /**
     * Two migrations' callbacks, on two threads, each call stop(). Neither migration is told of until its own callback
     * returns, so the two calls must not wait for each other.
     */
    @Test
    void stopsFromCallbacksOnTwoThreadsDoNotWaitForEachOther() throws Exception {
        migration.setStopWaitForTesting(600_000L);
        a.put(OTHER_ENTITY);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var running = migration.migrate(ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        var queued = migration.migrate(OTHER_ENTITY, a, b);
        var onController = new StopInCallback(running);
        var onOrphanPass = new StopInCallback(queued);
        release.countDown();
        assertTrue(onController.entered.await(60, TimeUnit.SECONDS));
        clock.advance(ORPHAN_AGE + 1);
        new Thread(migration::triggerOrphanCleanupForTesting, "orphan-pass").start();
        try {
            assertTrue(onOrphanPass.entered.await(60, TimeUnit.SECONDS));
            onController.go.countDown();
            poll(() -> onController.parked() || onController.done());
            assertTrue(onController.parked(), "it waits for the other migration, which nothing is holding yet");

            onOrphanPass.go.countDown();

            poll(() -> onController.done() && onOrphanPass.done() || onController.parked() && onOrphanPass.parked());
            assertTrue(onController.done() && onOrphanPass.done(), "each stop() waited for the other's migration");
        } finally {
            onController.abandon();
            onOrphanPass.abandon();
        }
    }

    /** Only a stop() made from a callback passes over another's: one made from outside waits for both. */
    @Test
    void stopFromOutsideWaitsForAMigrationWhoseCallbackIsInStop() throws Exception {
        migration.setStopWaitForTesting(600_000L);
        a.put(OTHER_ENTITY);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var running = migration.migrate(ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        var id = UUID.randomUUID();
        var queued = migration.migrate(id, OTHER_ENTITY, a, b);
        var holding = new CountDownLatch(1);
        var letRunningGo = new CountDownLatch(1);
        running.whenComplete((result, exception) -> block(holding, letRunningGo));
        var telling = new AtomicReference<Thread>();
        var stopReturned = new CountDownLatch(1);
        var letQueuedGo = new CountDownLatch(1);
        // registered after the first caller of this id, so it runs before that caller is told
        migration.migrate(id, OTHER_ENTITY, a, b).whenComplete((result, exception) -> {
            telling.set(Thread.currentThread());
            migration.stop();
            block(stopReturned, letQueuedGo);
        });
        release.countDown();
        assertTrue(holding.await(60, TimeUnit.SECONDS));
        clock.advance(ORPHAN_AGE + 1);
        new Thread(migration::triggerOrphanCleanupForTesting, "orphan-pass").start();
        var outside = new Thread(migration::stop, "stopper");
        try {
            poll(() -> telling.get() != null && blockedInGet(telling.get()));
            outside.start();
            poll(() -> blockedInGet(outside));

            letRunningGo.countDown();
            assertTrue(stopReturned.await(60, TimeUnit.SECONDS));
            outside.join(TimeUnit.SECONDS.toMillis(2)); // a stop() that does not wait is over long before this

            assertTrue(outside.isAlive() || queued.isDone(), "stop returned with a caller still to be told");
        } finally {
            letRunningGo.countDown();
            letQueuedGo.countDown();
        }
        outside.join(TimeUnit.SECONDS.toMillis(60));
        assertTrue(queued.isDone());
    }

    /**
     * The orphan pass gives up on migrations on the cleanup thread, so a callback there may call stop(), which must
     * not wait for that thread to end.
     */
    @Test
    void stopOnTheCleanupThreadDoesNotWaitForItself() throws Exception {
        var field = CrossProcessMigration.class.getDeclaredField("cleanupScheduler");
        field.setAccessible(true);
        var cleanup = (ScheduledExecutorService) field.get(migration);

        var interrupted = cleanup.submit(() -> {
            migration.stop();
            return Thread.currentThread().isInterrupted();
        });

        // a wait for itself times out, and the shutdownNow that follows interrupts the thread
        assertFalse(interrupted.get(60, TimeUnit.SECONDS), "stop() waited for the thread it was running on");
    }

    // ---- stop() where a wait for the controller's events could not end ----

    /**
     * A listener of the controller is called on the thread its events run on. A stop() made there cannot wait for the
     * controller, which is waiting for it: the controller is stopped once the listener has returned.
     */
    @Test
    void stopFromAListenerOfTheControllerDoesNotWaitForTheThreadItIsOn() throws Exception {
        migration.setControllerStopWaitForTesting(90_000L); // longer than the wait for the listener below
        a.put(OTHER_ENTITY);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var running = migration.migrate(ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        var queued = migration.migrate(OTHER_ENTITY, a, b);
        var returned = new CountDownLatch(1);
        var called = new AtomicBoolean();
        controller().addEventListener(new EventListener() {
            @Override
            public void ended(Event event, long time) {
                if (called.compareAndSet(false, true)) {
                    migration.stop();
                    returned.countDown();
                }
            }
        });
        release.countDown();

        assertTrue(returned.await(40, TimeUnit.SECONDS), "stop() waited for the thread it was on");
        assertTrue(running.isDone(), "every caller is told");
        assertTrue(running.join().success());
        assertRefused(queued, STOPPED);
        poll(() -> !migration.isControllerRunningForTesting());
    }

    /** An event of the controller that is no migration holds the controller's thread all the same. */
    @Test
    void stopFromAnEventOfTheControllerDoesNotWaitForThatEvent() throws Exception {
        migration.setControllerStopWaitForTesting(90_000L);
        holdStarts();
        var future = migration.migrate(ENTITY, a, b);
        var returned = new CountDownLatch(1);
        controller().submit(() -> {
            migration.stop();
            returned.countDown();
        });

        assertTrue(returned.await(40, TimeUnit.SECONDS), "stop() waited for the event it was called from");
        assertRefused(future, STOPPED);
        poll(() -> !migration.isControllerRunningForTesting());
    }

    /**
     * A migration's own event may call stop(), here from the destination it is adding the entity to. Its callers are
     * told only as that event goes on, so stop() does not wait for them, and the migration reports its real result.
     */
    @Test
    void stopFromTheRunningMigrationsOwnEventDoesNotWaitForIt() throws Exception {
        migration.setStopWaitForTesting(90_000L);
        migration.setControllerStopWaitForTesting(90_000L);
        a.put(OTHER_ENTITY);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var returned = new CountDownLatch(1);
        b.onAdd = () -> {
            block(inAdd, release);
            migration.stop();
            returned.countDown();
        };
        var running = migration.migrate(ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        var queued = migration.migrate(OTHER_ENTITY, a, b);
        release.countDown();

        assertTrue(returned.await(40, TimeUnit.SECONDS), "stop() waited for the migration that called it");
        assertRefused(queued, STOPPED);
        poll(running::isDone);
        assertTrue(running.join().success(), "with its real result: " + running.join().reason());
        poll(() -> !migration.isControllerRunningForTesting());
    }

    /**
     * Listeners hear that an event was posted from under the lock of the controller's queue, on the posting thread, so
     * no event is taken while they run. A stop() made there cannot wait for the controller either.
     */
    @Test
    void stopFromAListenerHearingAPostDoesNotWaitForThatEvent() throws Exception {
        migration.setControllerStopWaitForTesting(90_000L);
        var returned = new CountDownLatch(1);
        var called = new AtomicBoolean();
        controller().addEventListener(new EventListener() {
            @Override
            public void posted(Event event, long time) {
                if (called.compareAndSet(false, true)) {
                    migration.stop();
                    returned.countDown();
                }
            }
        });
        var future = new AtomicReference<CompletableFuture<MigrationResult>>();
        var poster = new Thread(() -> future.set(migration.migrate(ENTITY, a, b)), "poster");
        poster.start();

        assertTrue(returned.await(40, TimeUnit.SECONDS), "stop() waited for the event that was being posted");
        poster.join(TimeUnit.SECONDS.toMillis(60));
        assertRefused(future.get(), STOPPED);
        poll(() -> !migration.isControllerRunningForTesting());
    }

    /**
     * migrate() leaves the coordinator's controller bound to its caller. An event of another controller that calls it
     * and then stop() is not thereby taken for one of the coordinator's: stop() waits for the controller there as on
     * any other thread, and has stopped it when it returns.
     */
    @Test
    void stopFromAnotherControllersEventWaitsForTheController() throws Exception {
        migration.setControllerStopWaitForTesting(90_000L);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        controller().submit(() -> block(held, release));
        assertTrue(held.await(60, TimeUnit.SECONDS));
        var other = new RealTimeController("stop-from-another");
        closeAfter.add(other);
        other.start();
        var stopping = new AtomicReference<Thread>();
        var runningOnReturn = new AtomicBoolean();
        var returned = new CountDownLatch(1);
        try {
            other.submit(() -> {
                migration.migrate(ENTITY, a, b);
                stopping.set(Thread.currentThread());
                migration.stop();
                runningOnReturn.set(migration.isControllerRunningForTesting());
                returned.countDown();
            });
            // either stop() returns, or it is seen waiting for the controller
            poll(() -> returned.getCount() == 0 || stopping.get() != null && waitsForTheController(stopping.get()));
            assertEquals(1, returned.getCount(), "stop() did not wait for the controller");
        } finally {
            release.countDown();
        }

        assertTrue(returned.await(60, TimeUnit.SECONDS));
        assertFalse(runningOnReturn.get(), "stop() returned with the controller running");
    }

    @Test
    void stopGivesUpOnAStuckMigrationButKeepsItsId() throws Exception {
        migration.setStopWaitForTesting(0);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        try {
            migration.stop();

            assertUnknown(future, MigrationResult.OUTCOME_UNKNOWN_STOPPED);
            assertEquals(1, store.requestCount(), "it may still move the entity: the id stays claimed");
        } finally {
            release.countDown();
        }
        poll(() -> migration.getActiveEntityCount() == 0);

        var later = store.claimRequest(id, ENTITY, a.id, b.id);
        assertFalse(later.owner());
        assertTrue(later.future().join().success(), "the real outcome was recorded");
    }

    /**
     * A migration that outlasts stop()'s wait runs to its end afterwards, and nothing is thrown on its event's thread,
     * where no caller could catch it.
     */
    @Test
    void stopUnderARunningMigrationThrowsNothingOnTheEventsThread() throws Exception {
        migration.setStopWaitForTesting(0);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var uncaught = new CopyOnWriteArrayList<Throwable>();
        var previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, thrown) -> uncaught.add(thrown));
        try {
            var future = migration.migrate(UUID.randomUUID(), ENTITY, a, b);
            assertTrue(inAdd.await(60, TimeUnit.SECONDS));
            var ends = EventEnds.of(Kairos.getController());
            try {
                migration.stop();
                assertUnknown(future, MigrationResult.OUTCOME_UNKNOWN_STOPPED);
            } finally {
                release.countDown();
            }
            ends.await();
            poll(() -> !migration.isControllerRunningForTesting()); // left running by stop(), stopped now it is over

            assertEquals(List.of(), ends.failures(), "the event ran to its end without throwing");
            assertEquals(List.of(), uncaught);
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }

    @Test
    void aRepeatOfAnOrphanedMigrationThatIsStillRunningIsNotLeftWaiting() throws Exception {
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        try {
            clock.advance(ORPHAN_AGE + 1);
            migration.triggerOrphanCleanupForTesting();

            assertUnknown(future, MigrationResult.OUTCOME_UNKNOWN_ORPHANED);
            assertUnknown(migration.migrate(id, ENTITY, a, b), MigrationResult.OUTCOME_UNKNOWN_ORPHANED);
            assertEquals(1, migration.getActiveEntityCount(), "it is still running, so still tracked");
            assertNull(migration.tryHold(ENTITY));
        } finally {
            release.countDown();
        }
        poll(() -> migration.getActiveEntityCount() == 0);

        assertTrue(await(migration.migrate(id, ENTITY, a, b)).success(), "its real outcome is what was recorded");
    }

    /**
     * A repeat reads the outcome from the request's record. An attempt that left the count before its record was
     * complete let such a repeat, made once the count had dropped, still be told the outcome was unknown.
     */
    @Test
    void anAttemptIsTrackedUntilARepeatCanReadItsOutcome() throws Exception {
        migration.stop();
        var record = new AtomicReference<CompletableFuture<MigrationResult>>();
        coordinator(new IdempotencyStore(60_000L) {
            @Override
            Claim claim(UUID requestId, String entityId, UUID sourceId, UUID destId, long now) {
                var claim = super.claim(requestId, entityId, sourceId, destId, now);
                if (claim.owner()) {
                    record.set(claim.future());
                }
                return claim;
            }
        }, MigrationConfig.defaults());
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        migration.migrate(UUID.randomUUID(), ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        var tracked = record.get().thenApply(result -> migration.getActiveEntityCount());

        release.countDown();

        assertEquals(1, tracked.get(60, TimeUnit.SECONDS), "left the count before its outcome could be read");
    }

    @Test
    void anErrorFromTheStartFailsTheRequestAndIsRethrown() throws Exception {
        var id = UUID.randomUUID();
        var joined = new AtomicReference<CompletableFuture<MigrationResult>>();
        migration.setEntityStarterForTesting(entity -> {
            joined.set(migration.migrate(id, ENTITY, a, b));
            throw new Error("injected");
        });

        var thrown = assertThrows(Error.class, () -> migration.migrate(id, ENTITY, a, b));

        assertEquals("injected", thrown.getMessage());
        assertTrue(joined.get().isCompletedExceptionally(), "a repeat that joined is not left waiting");
        assertEquals(0, store.requestCount(), "the id is free");
        assertEquals(0, migration.getActiveEntityCount());

        migration.setEntityStarterForTesting(entity -> entity.startMigration());
        assertTrue(await(migration.migrate(id, ENTITY, a, b)).success());
    }

    /** An event that threw is over, although its thread goes on to run others: stop() stops the controller. */
    @Test
    void stopStopsTheControllerAfterAMigrationThrew() throws Exception {
        b.onAdd = () -> {
            throw new Error("injected");
        };
        var future = migration.migrate(UUID.randomUUID(), ENTITY, a, b);
        future.handle((result, failure) -> null).get(60, TimeUnit.SECONDS);
        var controller = Kairos.getController();
        awaitIdle(controller);

        migration.stop();

        assertFalse(migration.isControllerRunningForTesting());
    }

    /** A cancelled event is never evaluated, and is nothing the controller still has to do. */
    @Test
    void theControllerIsIdleOnceItsQueuedEventIsCancelled() {
        holdStarts();
        migration.migrate(UUID.randomUUID(), ENTITY, a, b);
        var controller = (RealTimeController) Kairos.getController();
        var queued = controller.eventOf(TimeUnit.HOURS.toNanos(1), () -> new Asker().ask(() -> {
        }));
        assertFalse(isIdle(controller), "an event is queued");

        queued.cancel();

        assertTrue(isIdle(controller));
    }

    /** A blocking call posts its caller a second time, to resume it, and getTotalEvents() counts that event once. */
    @Test
    void stopStopsTheControllerAfterABlockingCall() throws Exception {
        var resumed = new CountDownLatch(1);
        var resumption = new AtomicBoolean();
        migration.setEntityStarterForTesting(entity -> new Asker().ask(() -> {
            resumption.set(isResumption());
            resumed.countDown();
        }));
        migration.migrate(UUID.randomUUID(), ENTITY, a, b);
        var controller = Kairos.getController();
        assertTrue(resumed.await(60, TimeUnit.SECONDS), "what follows the call ran");
        assertTrue(resumption.get(), "the call blocked: what follows it ran in a resumption");
        awaitIdle(controller);

        migration.stop();

        assertFalse(migration.isControllerRunningForTesting());
    }

    /** The resumed part of an event is not in getTotalEvents(), so that count cannot say whether it is over. */
    @Test
    void stopLeavesTheControllerRunningWhileAResumedEventRuns() throws Exception {
        var resumed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var resumption = new AtomicBoolean();
        migration.setEntityStarterForTesting(entity -> new Asker().ask(() -> {
            resumption.set(isResumption());
            block(resumed, release);
        }));
        migration.migrate(UUID.randomUUID(), ENTITY, a, b);
        var controller = Kairos.getController();
        try {
            assertTrue(resumed.await(60, TimeUnit.SECONDS), "what follows the call ran");
            assertTrue(resumption.get(), "the call blocked: what follows it ran in a resumption");

            migration.stop(); // gives up after its own wait

            assertTrue(migration.isControllerRunningForTesting(), "not stopped under a running event");
        } finally {
            release.countDown();
        }
        awaitIdle(controller);

        migration.stop();

        assertFalse(migration.isControllerRunningForTesting());
    }

    /**
     * A callee that throws to its caller is counted, and the caller, resumed to hear of it, is counted only once: the
     * controller is idle when both are over, and not before.
     */
    @Test
    void theControllerIsIdleOnlyOnceABlockingCallThatThrewIsOver() throws Exception {
        var inCallee = new CountDownLatch(1);
        var releaseCallee = new CountDownLatch(1);
        var inCaller = new CountDownLatch(1);
        var releaseCaller = new CountDownLatch(1);
        var resumption = new AtomicBoolean();
        migration.setEntityStarterForTesting(
        entity -> new Asker().askARefuser(() -> block(inCallee, releaseCallee), () -> {
            resumption.set(isResumption());
            block(inCaller, releaseCaller);
        }));
        migration.migrate(UUID.randomUUID(), ENTITY, a, b);
        var controller = (RealTimeController) Kairos.getController();
        try {
            assertTrue(inCallee.await(60, TimeUnit.SECONDS), "the callee ran");
            assertFalse(isIdle(controller), "the caller is waiting for its answer");

            releaseCallee.countDown();

            assertTrue(inCaller.await(60, TimeUnit.SECONDS), "the caller heard of the throw");
            assertTrue(resumption.get(), "it heard of it in a resumption");
            assertFalse(isIdle(controller), "the resumed caller is still running");
        } finally {
            releaseCallee.countDown();
            releaseCaller.countDown();
        }
        awaitIdle(controller);
        assertEquals(2, controller.getTotalEvents(), "the caller once and the callee once");

        migration.stop();

        assertFalse(migration.isControllerRunningForTesting());
    }

    // ---- an answer never contradicts where the entity ends up ----

    @Test
    void stopNeverReportsAFailureForAMoveThatHappens() throws Exception {
        var wal = useWal();
        migration.setStopWaitForTesting(0);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.beforeAdd = () -> block(inAdd, release);
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        var repeat = migration.migrate(id, ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        try {
            migration.stop();

            assertUnknown(future, MigrationResult.OUTCOME_UNKNOWN_STOPPED);
            assertUnknown(repeat, MigrationResult.OUTCOME_UNKNOWN_STOPPED);
            assertUnknown(migration.migrate(id, ENTITY, a, b), MigrationResult.OUTCOME_UNKNOWN_STOPPED);
            assertRefused(migration.migrate(UUID.randomUUID(), ENTITY, a, b), STOPPED);  // never ran
        } finally {
            release.countDown();
        }
        poll(() -> migration.getActiveEntityCount() == 0);

        assertTrue(b.holds(ENTITY) && !a.holds(ENTITY), "it moved, as the answer allowed for");
        var later = migration.migrate(id, ENTITY, a, b);
        assertTrue(later.isDone() && later.join().success(), "a repeat learns the recorded outcome: " + later);
        assertEquals(1, metrics.getSuccessfulMigrations());
        assertEquals(0, metrics.getFailedMigrations());
        assertEquals(1, metrics.getOutcomeUnknownMigrations());
        assertTrue(wal.loadIncomplete().isEmpty(), "and the log agrees: committed");
    }

    @Test
    void theOrphanPassNeverReportsAFailureForAMoveThatHappens() throws Exception {
        var wal = useWal();
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.beforeAdd = () -> block(inAdd, release);
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        try {
            clock.advance(ORPHAN_AGE + 1);
            migration.triggerOrphanCleanupForTesting();
            migration.triggerOrphanCleanupForTesting();

            assertUnknown(future, MigrationResult.OUTCOME_UNKNOWN_ORPHANED);
        } finally {
            release.countDown();
        }
        poll(() -> migration.getActiveEntityCount() == 0);

        assertTrue(b.holds(ENTITY) && !a.holds(ENTITY));
        assertTrue(await(migration.migrate(id, ENTITY, a, b)).success());
        assertEquals(1, metrics.getSuccessfulMigrations());
        assertEquals(0, metrics.getFailedMigrations());
        assertEquals(1, metrics.getOutcomeUnknownMigrations(), "given up once, however often the pass runs");
        assertTrue(wal.loadIncomplete().isEmpty());
    }

    @Test
    void aGivenUpMigrationThatThenFailsIsCountedOnce() throws Exception {
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.beforeAdd = () -> block(inAdd, release);
        b.rejectAdds = true;
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        try {
            clock.advance(ORPHAN_AGE + 1);
            migration.triggerOrphanCleanupForTesting();
            assertUnknown(future, MigrationResult.OUTCOME_UNKNOWN_ORPHANED);
        } finally {
            release.countDown();
        }
        poll(() -> migration.getActiveEntityCount() == 0);

        assertTrue(a.holds(ENTITY), "rolled back");
        assertEquals(1, metrics.getFailedMigrations());
        assertEquals(0, metrics.getSuccessfulMigrations());
        assertEquals(1, metrics.getOutcomeUnknownMigrations());
        b.rejectAdds = false;
        b.beforeAdd = null;
        dedupPass();

        var learnt = await(migration.migrate(id, ENTITY, a, b));
        assertFalse(learnt.success());
        assertFalse(learnt.outcomeUnknown(), "the outcome, now that there is one: " + learnt);
        assertTrue(a.holds(ENTITY) && !b.holds(ENTITY), "and asking did not move it");
        assertTrue(await(migration.migrate(id, ENTITY, a, b)).success(), "having learnt it, the id may be used again");
    }

    @Test
    void aStartThatThrowsAfterTheMigrationIsRunningDoesNotSayItFailed() throws Exception {
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.beforeAdd = () -> block(inAdd, release);
        migration.setEntityStarterForTesting(entity -> {
            entity.startMigration();
            try {
                assertTrue(inAdd.await(60, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            throw new IllegalStateException("thrown after the start");
        });

        var future = migration.migrate(ENTITY, a, b);
        try {
            assertFalse(future.isDone(), "it is running: nothing is known yet");
        } finally {
            release.countDown();
        }

        assertTrue(await(future).success());
        assertTrue(b.holds(ENTITY));
    }

    @Test
    void aStoppedCoordinatorReportsTheFailureOfAMigrationItGaveUpOn() throws Exception {
        migration.setStopWaitForTesting(0);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.beforeAdd = () -> block(inAdd, release);
        b.rejectAdds = true;
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        try {
            migration.stop();
            assertUnknown(future, MigrationResult.OUTCOME_UNKNOWN_STOPPED);
        } finally {
            release.countDown();
        }
        poll(() -> migration.getActiveEntityCount() == 0);

        var later = await(migration.migrate(id, ENTITY, a, b));

        assertFalse(later.success());
        assertFalse(later.outcomeUnknown());
        assertNotEquals(STOPPED, later.reason(), "the recorded outcome");
        assertTrue(a.holds(ENTITY));
    }

    @Test
    void anUnreadFailureIsForgottenAfterTheTimeToLive() {
        var src = UUID.randomUUID();
        var dst = UUID.randomUUID();
        var id = UUID.randomUUID();
        var claim = store.claim(id, ENTITY, src, dst, store.now());
        var failure = MigrationResult.failure(ENTITY, "COMMIT_FAILED");

        assertTrue(store.holdForRepeat(id, claim.future()));
        store.completeRequest(id, claim.future(), failure);
        claim.future().complete(failure);
        store.cleanup();
        assertEquals(1, store.requestCount(), "kept for the repeat that will ask");
        var other = store.claimRequest(id, ENTITY, src, UUID.randomUUID());
        assertEquals("REQUEST_ID_REUSED", other.future().join().reason(), "another migration's claim does not read it");
        clock.advance(60_001L);
        store.cleanup();

        assertEquals(0, store.requestCount());
        assertFalse(store.holdForRepeat(id, claim.future()), "nothing left to hold");
    }

    // ---- coordinators sharing a store ----

    @Test
    void aRepeatAtAnotherCoordinatorLearnsThatTheOutcomeIsUnknown() throws Exception {
        var other = sharing();
        migration.setStopWaitForTesting(0);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.beforeAdd = () -> block(inAdd, release);
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        try {
            var joinedBefore = other.migrate(id, ENTITY, a, b);
            assertFalse(joinedBefore.isDone(), "it is running");

            migration.stop();

            assertUnknown(future, MigrationResult.OUTCOME_UNKNOWN_STOPPED);
            assertUnknown(joinedBefore, MigrationResult.OUTCOME_UNKNOWN_STOPPED);
            assertUnknown(other.migrate(id, ENTITY, a, b), MigrationResult.OUTCOME_UNKNOWN_STOPPED);
        } finally {
            release.countDown();
        }
        poll(() -> migration.getActiveEntityCount() == 0);

        assertTrue(await(other.migrate(id, ENTITY, a, b)).success(), "and then the outcome");
    }

    @Test
    void stoppingACoordinatorEndsTheRepeatsItHandedOut() throws Exception {
        var other = sharing();
        other.setStopWaitForTesting(0);
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.beforeAdd = () -> block(inAdd, release);
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        assertTrue(inAdd.await(60, TimeUnit.SECONDS));
        try {
            var joined = other.migrate(id, ENTITY, a, b);

            other.stop();

            assertUnknown(joined, MigrationResult.OUTCOME_UNKNOWN_STOPPED);
            assertFalse(future.isDone(), "the coordinator running it was not stopped");
        } finally {
            release.countDown();
        }

        assertTrue(await(future).success());
    }

    // ---- what a caller's future hands its dependents ----

    @Test
    void aStartFailureReachesEveryKindOfDependentUnwrapped() {
        var injected = new IllegalStateException("start refused");
        var id = UUID.randomUUID();
        var seen = new java.util.ArrayList<AtomicReference<Throwable>>();
        Consumer<CompletableFuture<MigrationResult>> observe = future -> {
            var complete = new AtomicReference<Throwable>();
            var handled = new AtomicReference<Throwable>();
            var recovered = new AtomicReference<Throwable>();
            future.whenComplete((result, exception) -> complete.set(exception));
            future.handle((result, exception) -> {
                handled.set(exception);
                return null;
            });
            future.exceptionally(exception -> {
                recovered.set(exception);
                return null;
            });
            seen.add(complete);
            seen.add(handled);
            seen.add(recovered);
        };
        migration.setEntityStarterForTesting(entity -> {
            observe.accept(migration.migrate(id, ENTITY, a, b));  // a repeat, registered while it is pending
            throw injected;
        });

        observe.accept(migration.migrate(id, ENTITY, a, b));  // the first caller, registered after it failed

        assertEquals(6, seen.size());
        for (var reference : seen) {
            assertSame(injected, reference.get());
        }
        assertEquals(1, metrics.getFailedMigrations(), "a request that could not start is a failure, counted once");
    }

    @Test
    void stopReportsTheKnownOutcomeOfAMigrationStillBeingRecorded() throws Exception {
        migration.stop();
        var recording = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        store = new IdempotencyStore(60_000L) {
            @Override
            public void completeRequest(UUID requestId, CompletableFuture<MigrationResult> future,
                                        MigrationResult result) {
                block(recording, release);
                super.completeRequest(requestId, future, result);
            }
        };
        migration = new CrossProcessMigration(store, metrics);
        migration.setClock(clock);
        migration.setStopWaitForTesting(0);
        var future = migration.migrate(ENTITY, a, b);
        assertTrue(recording.await(60, TimeUnit.SECONDS));
        try {
            migration.stop();

            assertTrue(await(future).success(), "it has ended: its outcome is known");
            assertEquals(0, metrics.getOutcomeUnknownMigrations());
        } finally {
            release.countDown();
        }
    }

    @Test
    void aLockWaitRejectionThatAGiveUpRacesIsEndedAndCountedOnce() throws Exception {
        migration.stop();
        metrics = new MigrationMetrics() {
            @Override
            public void recordAlreadyMigrating() {
                clock.advance(ORPHAN_AGE + 1);
                migration.triggerOrphanCleanupForTesting();
                super.recordAlreadyMigrating();
            }
        };
        migration = new CrossProcessMigration(store, metrics, new MigrationConfig(100L, 300L, 1_000_000L, 1));
        migration.setClock(clock);
        try (var hold = migration.tryHold(ENTITY)) {  // the migration's thread cannot take the lock
            assertNotNull(hold);

            assertEquals("ALREADY_MIGRATING", await(migration.migrate(ENTITY, a, b)).reason());
        }

        assertEquals(1, metrics.getAlreadyMigrating());
        assertEquals(0, metrics.getFailedMigrations());
        assertEquals(0, metrics.getOutcomeUnknownMigrations());
    }

    /**
     * The lock wait is a wait. The retries it replaced were posted after {@code Kronos.sleep} from a private method,
     * which ran them at once: a migration that met a held lock was refused without waiting at all.
     */
    @Test
    void aMigrationWaitsForAHeldEntityLockAndGoesOnWhenItIsFreed() throws Exception {
        migration.stop();
        // a wait of 60 s: only a lock never freed, or a wait that is none, ends in a refusal
        migration = new CrossProcessMigration(store, metrics, new MigrationConfig(100L, 300L, 1_000_000_000L, 60));
        migration.setClock(clock);
        var lockFor = CrossProcessMigration.class.getDeclaredMethod("getLockForEntity", String.class);
        lockFor.setAccessible(true);
        var lock = (ReentrantLock) lockFor.invoke(migration, ENTITY);
        CompletableFuture<MigrationResult> result;
        try (var hold = migration.tryHold(ENTITY)) {
            assertNotNull(hold);
            result = migration.migrate(ENTITY, a, b);
            poll(() -> lock.hasQueuedThreads() || result.isDone());
            assertFalse(result.isDone(), "the migration was refused while the lock was only just taken");
        }

        assertTrue(await(result).success());
    }

    // ---- the narrow windows ----

    @Test
    void anEndedMigrationIsUntrackedBeforeItsCallerSeesIt() throws Exception {
        var held = holdStarts();
        var future = migration.migrate(ENTITY, a, b);
        var tracked = new AtomicInteger(-1);
        future.whenComplete((result, exception) -> tracked.set(migration.getActiveEntityCount()));

        runAndWait(held.get(0));

        assertTrue(await(future).success());
        assertEquals(0, tracked.get());
    }

    @Test
    void aStopWhileARequestIsBeingAcceptedEndsIt() {
        var stopping = new java.util.concurrent.atomic.AtomicBoolean(true);
        // the store reads its clock between migrate()'s first look at stopped and the start
        store.setClock(() -> {
            if (stopping.getAndSet(false)) {
                migration.stop();
            }
            return clock.currentTimeMillis();
        });

        var future = migration.migrate(ENTITY, a, b);

        assertRefused(future, STOPPED);
        assertEquals(0, store.requestCount());
        assertTrue(a.holds(ENTITY));
    }

    @Test
    void theOrphanPassAgesFromTheClockThatStampedTheAcceptance() {
        migration.stop();
        store = new IdempotencyStore(60_000L);
        migration = new CrossProcessMigration(store, metrics);
        store.setClock(clock);  // the store's clock only
        holdStarts();
        var future = migration.migrate(ENTITY, a, b);

        migration.triggerOrphanCleanupForTesting();
        assertFalse(future.isDone(), "just accepted");
        clock.advance(ORPHAN_AGE + 1);
        migration.triggerOrphanCleanupForTesting();

        assertRefused(future, ORPHANED);
    }

    // ---- every migration that has not ended is tracked ----

    @Test
    void aMigrationStartedFromTheAnswerOfAnotherIsTracked() throws Exception {
        var held = holdStarts();
        var first = migration.migrate(ENTITY, a, b);
        var second = new AtomicReference<CompletableFuture<MigrationResult>>();
        first.thenRun(() -> second.set(migration.migrate(ENTITY, b, a)));

        runAndWait(held.get(0));

        assertTrue(await(first).success());
        assertNotNull(second.get());
        assertEquals(1, migration.getActiveEntityCount(), "the second migration is tracked");
        assertNull(migration.tryHold(ENTITY), "and the entity cannot be held while it is queued");
        clock.advance(ORPHAN_AGE + 1);
        migration.triggerOrphanCleanupForTesting();
        assertRefused(second.get(), ORPHANED);
    }

    @Test
    void overlappingMigrationsOfOneEntityAreAllTracked() throws Exception {
        var held = holdStarts();
        var first = migration.migrate(ENTITY, a, b);
        var second = migration.migrate(ENTITY, a, b);
        assertEquals(2, migration.getActiveEntityCount());

        runAndWait(held.get(1));  // the second finishes first

        assertTrue(await(second).success());
        assertEquals(1, migration.getActiveEntityCount(), "the first is still tracked");
        assertNull(migration.tryHold(ENTITY));
        clock.advance(ORPHAN_AGE + 1);
        migration.triggerOrphanCleanupForTesting();
        assertRefused(first, ORPHANED);
    }

    // ---- the orphan pass ----

    @Test
    void aQueuedMigrationIsNotOrphanedBeforeItsAge() {
        holdStarts();
        var future = migration.migrate(ENTITY, a, b);

        migration.triggerOrphanCleanupForTesting();
        assertFalse(future.isDone(), "just accepted");
        clock.advance(ORPHAN_AGE);
        migration.triggerOrphanCleanupForTesting();
        assertFalse(future.isDone(), "at exactly the limit");
        clock.advance(1);
        migration.triggerOrphanCleanupForTesting();

        assertRefused(future, ORPHANED);
    }

    @Test
    void anOrphanedMigrationNeverRuns() throws Exception {
        var held = holdStarts();
        var future = migration.migrate(ENTITY, a, b);
        clock.advance(ORPHAN_AGE + 1);
        migration.triggerOrphanCleanupForTesting();
        assertRefused(future, ORPHANED);

        runAndWait(held.get(0));

        assertTrue(a.holds(ENTITY) && !b.holds(ENTITY), "the caller was told it failed: nothing moves");
        assertEquals(0, b.addCalls.get());
        assertEquals(0, metrics.getSuccessfulMigrations());
        assertEquals(0, metrics.getConcurrentMigrations());
    }

    @Test
    void theOrphanIsCountedBeforeItsCallerSeesIt() {
        holdStarts();
        var future = migration.migrate(ENTITY, a, b);
        var seen = new AtomicLong(-1);
        future.whenComplete((result, exception) -> seen.set(metrics.getFailedMigrations()));
        clock.advance(ORPHAN_AGE + 1);

        migration.triggerOrphanCleanupForTesting();

        assertRefused(future, ORPHANED);
        assertEquals(1, seen.get(), "a waiter reads the count that includes its own failure");
    }

    // ---- a caller ends its own wait ----

    @Test
    void cancelLeavesTheMigrationRunningUnderItsId() throws Exception {
        callerEndsItsWait(future -> future.cancel(false));
    }

    @Test
    void completeByTheCallerLeavesTheMigrationRunningUnderItsId() throws Exception {
        callerEndsItsWait(future -> future.complete(MigrationResult.success(ENTITY, UUID.randomUUID(), 0L)));
    }

    @Test
    void completeExceptionallyByTheCallerLeavesTheMigrationRunningUnderItsId() throws Exception {
        callerEndsItsWait(future -> future.completeExceptionally(new IllegalStateException("caller")));
    }

    @Test
    void aCallerTimeoutLeavesTheMigrationRunningUnderItsId() throws Exception {
        callerEndsItsWait(future -> future.orTimeout(1, TimeUnit.MILLISECONDS));
    }

    private void callerEndsItsWait(Consumer<CompletableFuture<MigrationResult>> end) throws Exception {
        var held = holdStarts();
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        end.accept(future);
        poll(future::isDone);

        assertEquals(1, store.requestCount(), "the id stays claimed while the migration runs");
        var repeat = migration.migrate(id, ENTITY, a, b);
        assertEquals(1, held.size(), "a duplicate does not start a second move");
        assertFalse(repeat.isDone(), "it waits for the running one");

        runAndWait(held.get(0));

        var result = await(repeat);
        assertTrue(result.success(), "the running migration's own result: " + result.reason());
        assertTrue(b.holds(ENTITY));
        assertSame(result, await(migration.migrate(id, ENTITY, a, b)), "and it was recorded");
        assertEquals(1, held.size());
    }

    // ---- helpers ----

    /** Answers a call, so that the event that makes it blocks until it has. */
    @Entity
    public static class Answerer {
        public int answer() {
            return 42;
        }
    }

    /** Answers a call by throwing, after running what it was given. */
    @Entity
    public static class Refuser {
        public int refuse(Runnable first) {
            first.run();
            throw new IllegalStateException("refused");
        }
    }

    /** Makes one blocking call, then runs what it was given. */
    @Entity
    public static class Asker {
        public void ask(Runnable resumed) {
            assertEquals(42, new Answerer().answer());
            resumed.run();
        }

        public void askARefuser(Runnable inCallee, Runnable refused) {
            try {
                new Refuser().refuse(inCallee);
            } catch (IllegalStateException e) {
                refused.run();
            }
        }
    }

    /** For a running event: whether it is a resumption, as what follows a blocking call is. */
    private static boolean isResumption() {
        return ((EventImpl) Kairos.getController().getCurrentEvent()).isResumption();
    }

    /** Wait for the controller to read idle, so that no stall can make {@code stop()} give up on it first. */
    private static void awaitIdle(Controller controller) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!isIdle(controller)) {
            assertTrue(System.nanoTime() < deadline, "the controller never read idle");
            Thread.onSpinWait();
        }
    }

    /** Whether the coordinator's controller says it is idle, which is what {@code stop()} waits for. */
    private static boolean isIdle(Controller controller) {
        try {
            var isIdle = controller.getClass().getDeclaredMethod("isIdle");
            isIdle.setAccessible(true);
            return (boolean) isIdle.invoke(controller);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private void coordinator(IdempotencyStore idempotency, MigrationConfig config) {
        store = idempotency;
        migration = new CrossProcessMigration(store, metrics, config);
        migration.setClock(clock);
    }

    /** Accept migrations without starting them: the test starts each one, or leaves it queued. */
    private List<CrossProcessMigration.CrossProcessMigrationEntity> holdStarts() {
        var held = new CopyOnWriteArrayList<CrossProcessMigration.CrossProcessMigrationEntity>();
        migration.setEntityStarterForTesting(held::add);
        return held;
    }

    /**
     * Start a held migration and wait until the controller has run it to its end, completion callbacks included.
     * {@code migrate} left the coordinator's controller set on this thread, so the start is an event of it.
     */
    private static void runAndWait(CrossProcessMigration.CrossProcessMigrationEntity entity) {
        var controller = (RealTimeController) Kairos.getController();
        var before = controller.getTotalEvents();
        entity.startMigration();
        poll(() -> controller.getTotalEvents() > before);
    }

    private MigrationLogPersistence useWal() throws IOException {
        migration.stop();
        var wal = new MigrationLogPersistence(UUID.randomUUID(), tempDir);
        closeAfter.add(wal::close);
        store = new IdempotencyStore(60_000L);
        migration = new CrossProcessMigration(store, metrics, MigrationConfig.defaults(), wal);
        migration.setClock(clock);
        return wal;
    }

    /** What the coordinator's maintenance pass does to the store. */
    private void dedupPass() {
        store.cleanup();
    }

    /** A second coordinator on the same store. */
    private CrossProcessMigration sharing() {
        var other = new CrossProcessMigration(store, new MigrationMetrics(), MigrationConfig.defaults());
        other.setClock(clock);
        closeAfter.add(other);
        return other;
    }

    private static void assertUnknown(CompletableFuture<MigrationResult> future, String reason) {
        assertRefused(future, reason);
        assertTrue(future.join().outcomeUnknown(), "not a failure: the move may still complete");
    }

    private static void assertRefused(CompletableFuture<MigrationResult> future, String reason) {
        assertTrue(future.isDone(), "the future is complete");
        var result = future.join();
        assertFalse(result.success());
        assertEquals(reason, result.reason());
    }

    private static void block(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            release.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A future's callback that waits to be let go, and then calls stop(). */
    private final class StopInCallback {
        final         CountDownLatch entered  = new CountDownLatch(1);
        final         CountDownLatch go       = new CountDownLatch(1);
        private final CountDownLatch returned = new CountDownLatch(1);
        private volatile Thread      thread;

        StopInCallback(CompletableFuture<MigrationResult> future) {
            future.whenComplete((result, exception) -> {
                thread = Thread.currentThread();
                block(entered, go);
                migration.stop();
                returned.countDown();
            });
        }

        boolean done() {
            return returned.getCount() == 0;
        }

        boolean parked() {
            return thread != null && blockedInGet(thread);
        }

        /** End a wait that would otherwise stall the class after a failure. */
        void abandon() {
            go.countDown();
            if (!done() && thread != null) {
                thread.interrupt();
            }
        }
    }

    private static boolean waitsOnAFuture(Thread thread) {
        var state = thread.getState();
        if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING) {
            return false;
        }
        for (var frame : thread.getStackTrace()) {
            if (frame.getClassName().equals(CompletableFuture.class.getName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the thread is parked in a future's {@code get}. A callback's stack holds {@link CompletableFuture} frames
     * whatever it is waiting for, so {@link #waitsOnAFuture} cannot tell there.
     */
    private static boolean blockedInGet(Thread thread) {
        var state = thread.getState();
        if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING) {
            return false;
        }
        for (var frame : thread.getStackTrace()) {
            if (frame.getClassName().equals(CompletableFuture.class.getName())
                && (frame.getMethodName().equals("timedGet") || frame.getMethodName().equals("waitingGet"))) {
                return true;
            }
        }
        return false;
    }

    /** The coordinator's controller, for a test that must reach it before anything is posted to it. */
    private RealTimeController controller() throws ReflectiveOperationException {
        var field = CrossProcessMigration.class.getDeclaredField("controller");
        field.setAccessible(true);
        return (RealTimeController) field.get(migration);
    }

    private static boolean waitsForTheController(Thread thread) {
        for (var frame : thread.getStackTrace()) {
            if (frame.getClassName().equals(CrossProcessMigration.class.getName())
                && frame.getMethodName().equals("stopController")) {
                return true;
            }
        }
        return false;
    }

    /** Wait for another thread, with a hang guard. */
    private static void poll(BooleanSupplier condition) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out waiting");
            Thread.onSpinWait();
        }
    }
}
