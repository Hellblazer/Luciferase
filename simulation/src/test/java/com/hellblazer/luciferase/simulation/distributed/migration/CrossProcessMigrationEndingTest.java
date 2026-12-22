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
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.runtime.Kairos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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
    private static final String STOPPED    = "COORDINATOR_STOPPED";
    private static final String ORPHANED   = "ORPHANED_CLEANUP";
    private static final long   ORPHAN_AGE = 5 * 60_000L;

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
    void tearDown() {
        migration.stop();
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
        migration.stop();
        coordinator(new IdempotencyStore(60_000L), new MigrationConfig(100L, 60_000L, 5_000_000L, 10));
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var future = migration.migrate(UUID.randomUUID(), ENTITY, a, b);
        assertTrue(inAdd.await(30, TimeUnit.SECONDS));

        var stopper = new Thread(migration::stop, "stopper");
        stopper.start();
        try {
            poll(() -> stopper.getState() == Thread.State.TERMINATED || waitsOnAFuture(stopper));
            assertTrue(stopper.isAlive(), "stop waits for the migration that is running");
        } finally {
            release.countDown();
        }
        stopper.join(TimeUnit.SECONDS.toMillis(30));

        assertTrue(future.isDone(), "and its future is complete when stop returns");
        assertTrue(await(future).success(), "with its real result");
    }

    @Test
    void stopGivesUpOnAStuckMigrationButKeepsItsId() throws Exception {
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        assertTrue(inAdd.await(30, TimeUnit.SECONDS));
        try {
            migration.stop();

            assertRefused(future, STOPPED);
            assertEquals(1, store.requestCount(), "it may still move the entity: the id stays claimed");
        } finally {
            release.countDown();
        }
        poll(() -> migration.getActiveEntityCount() == 0);

        var later = store.claimRequest(id, ENTITY, a.id, b.id);
        assertFalse(later.owner());
        assertTrue(later.future().join().success(), "the real outcome was recorded");
    }

    @Test
    void aRepeatOfAnOrphanedMigrationThatIsStillRunningIsNotLeftWaiting() throws Exception {
        var inAdd = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        b.onAdd = () -> block(inAdd, release);
        var id = UUID.randomUUID();
        var future = migration.migrate(id, ENTITY, a, b);
        assertTrue(inAdd.await(30, TimeUnit.SECONDS));
        try {
            clock.advance(ORPHAN_AGE + 1);
            migration.triggerOrphanCleanupForTesting();

            assertRefused(future, ORPHANED);
            assertRefused(migration.migrate(id, ENTITY, a, b), ORPHANED);
            assertEquals(1, migration.getActiveEntityCount(), "it is still running, so still tracked");
            assertNull(migration.tryHold(ENTITY));
        } finally {
            release.countDown();
        }
        poll(() -> migration.getActiveEntityCount() == 0);

        assertTrue(await(migration.migrate(id, ENTITY, a, b)).success(), "its real outcome is what was recorded");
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

    private static void assertRefused(CompletableFuture<MigrationResult> future, String reason) {
        assertTrue(future.isDone(), "the future is complete");
        var result = future.join();
        assertFalse(result.success());
        assertEquals(reason, result.reason());
    }

    private static void block(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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

    /** Wait for another thread, with a hang guard. */
    private static void poll(BooleanSupplier condition) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out waiting");
            Thread.onSpinWait();
        }
    }
}
