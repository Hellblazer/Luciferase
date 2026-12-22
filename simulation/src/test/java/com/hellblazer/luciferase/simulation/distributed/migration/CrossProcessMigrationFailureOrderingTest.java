/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3d;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.hellblazer.luciferase.simulation.distributed.migration.MigrationAwait.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Two properties of the end of a cross-process migration (Luciferase-jv5rh): a failure is counted after the entity
 * is back at the source, and the completion step releases the lock, decrements the gauge once and completes the
 * future whatever throws inside it.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class CrossProcessMigrationFailureOrderingTest {

    private static final String ENTITY = "ordering-entity";

    @TempDir
    Path tempDir;

    private TestClock               clock;
    private MigrationLogPersistence wal;
    private CrossProcessMigration   migration;
    private ClockedBubble           source;
    private ClockedBubble           dest;

    @BeforeEach
    void setUp() {
        clock = new TestClock(1_000L);
        source = new ClockedBubble(clock);
        dest = new ClockedBubble(clock);
        source.put(ENTITY);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (migration != null) {
            migration.stop();
        }
        if (wal != null) {
            wal.close();
        }
    }

    private void start(MigrationMetrics metrics, IdempotencyStore dedup) throws Exception {
        wal = new MigrationLogPersistence(UUID.randomUUID(), tempDir);
        migration = new CrossProcessMigration(dedup, metrics, MigrationConfig.defaults(), wal);
        migration.setClock(clock);
    }

    /** Records whether the source held the entity at the moment a failure was counted. */
    private final class OrderRecordingMetrics extends MigrationMetrics {
        final AtomicInteger failures      = new AtomicInteger();
        final AtomicBoolean sourceHeldAtFailure = new AtomicBoolean();

        @Override
        public void recordFailure(String reason) {
            sourceHeldAtFailure.set(source.holds(ENTITY));
            failures.incrementAndGet();
            super.recordFailure(reason);
        }
    }

    /** The entity left the source and the PREPARE overran its timeout: it is restored, then the failure is counted. */
    @Test
    void prepareTimeoutCountsTheFailureAfterTheRestore() throws Exception {
        var metrics = new OrderRecordingMetrics();
        start(metrics, new IdempotencyStore());
        source.removeCostMs = MigrationConfig.defaults().phaseTimeoutMs() + 1;

        var result = await(migration.migrate(ENTITY, source, dest));

        assertEquals("TIMEOUT", result.reason());
        assertEquals(1, metrics.failures.get(), "counted once");
        assertTrue(metrics.sourceHeldAtFailure.get(), "the entity was back at the source when the failure was counted");
        assertEquals(1, source.addCalls.get(), "the restore ran");
    }

    /** The destination refused the add: the rollback restores the entity, then the failure is counted. */
    @Test
    void refusedCommitCountsTheFailureAfterTheRollback() throws Exception {
        var metrics = new OrderRecordingMetrics();
        start(metrics, new IdempotencyStore());
        dest.rejectAdds = true;

        var result = await(migration.migrate(ENTITY, source, dest));

        assertEquals("COMMIT_FAILED", result.reason());
        assertEquals(1, metrics.failures.get(), "counted once");
        assertTrue(metrics.sourceHeldAtFailure.get(), "the entity was back at the source when the failure was counted");
    }

    /** A remove that threw after taking the entity: restored from the snapshot, then the failure is counted. */
    @Test
    void thrownRemoveCountsTheFailureAfterTheRestore() throws Exception {
        var metrics = new OrderRecordingMetrics();
        start(metrics, new IdempotencyStore());
        source.throwOnRemove = true;
        source.removeBeforeThrow = true;

        var result = await(migration.migrate(ENTITY, source, dest));

        assertEquals("PREPARE_FAILED", result.reason());
        assertEquals(1, metrics.failures.get(), "counted once");
        assertTrue(metrics.sourceHeldAtFailure.get(), "the entity was back at the source when the failure was counted");
    }

    // ---- the completion step under a fault ----

    /** The gauge is decremented once, after a double fault in the completion step. */
    @Test
    void metricsThatThrowOnDecrementStillCompleteTheFutureAndCountOnce() throws Exception {
        var decrements = new AtomicInteger();
        var metrics = new MigrationMetrics() {
            @Override
            public void decrementConcurrent() {
                decrements.incrementAndGet();
                throw new IllegalStateException("injected metrics failure");
            }
        };
        start(metrics, new IdempotencyStore());

        var result = await(migration.migrate(ENTITY, source, dest));

        assertTrue(result.success(), "the destination acknowledged: " + result.reason());
        assertEquals(1, decrements.get(), "the gauge is decremented once, never twice");
        assertTrue(dest.holds(ENTITY) && !source.holds(ENTITY));
    }

    /** An Error while the idempotency key is released after the ack must not leave the lock held. */
    @Test
    void errorWhileReleasingTheKeyAfterTheAckCompletesTheFutureAndReleasesTheLock() throws Exception {
        var metrics = new MigrationMetrics();
        var armed = new AtomicBoolean(true);
        var dedup = new IdempotencyStore() {
            @Override
            public boolean removeMigration(IdempotencyToken token) {
                var removed = super.removeMigration(token);
                if (armed.getAndSet(false)) {
                    throw new AssertionError("injected Error from the idempotency store");
                }
                return removed;
            }
        };
        start(metrics, dedup);

        var result = await(migration.migrate(ENTITY, source, dest));

        assertTrue(result.success(), "the destination holds the entity: " + result.reason());
        assertEquals(0, metrics.getConcurrentMigrations(), "the gauge is back to zero");
        assertEquals(0, migration.getActiveEntityCount());
        assertFalse(migration.isEntityLocked(ENTITY), "the entity lock is free");

        // the entity migrates back
        var back = await(migration.migrate(ENTITY, dest, source));
        assertTrue(back.success(), "the lock was released: " + back.reason());
        assertEquals(0, metrics.getConcurrentMigrations());
    }

    // ---- the result is built from state captured before the destination can fail ----

    /** A destination whose id lookup throws once armed; the entity store is the delegate's. */
    private static final class ThrowingIdBubble implements BubbleReference, EntityStoreOperations {
        final ClockedBubble delegate;
        volatile boolean    armed;

        ThrowingIdBubble(ClockedBubble delegate) {
            this.delegate = delegate;
        }

        @Override public boolean isLocal() { return true; }
        @Override public LocalBubbleReference asLocal() { return null; }
        @Override public RemoteBubbleProxy asRemote() { throw new IllegalStateException("Not remote"); }
        @Override public Point3d getPosition() { return delegate.getPosition(); }
        @Override public Set<UUID> getNeighbors() { return new HashSet<>(); }
        @Override public boolean isReachable() { return true; }
        @Override public EntitySnapshot getEntitySnapshot(String entityId) { return delegate.getEntitySnapshot(entityId); }
        @Override public Holding holding(String entityId) { return delegate.holding(entityId); }
        @Override public boolean addEntity(EntitySnapshot snapshot) { return delegate.addEntity(snapshot); }
        @Override public boolean removeEntity(String entityId) { return delegate.removeEntity(entityId); }

        @Override
        public UUID getBubbleId() {
            if (armed) {
                throw new IllegalStateException("injected bubble id failure");
            }
            return delegate.getBubbleId();
        }
    }

    /** The destination's id cannot be read after the add: the migration still completes and frees everything. */
    @Test
    void destinationIdThatThrowsAfterTheAddStillCompletesAndReleasesTheLock() throws Exception {
        var metrics = new MigrationMetrics();
        start(metrics, new IdempotencyStore());
        var flaky = new ThrowingIdBubble(dest);
        dest.onAdd = () -> flaky.armed = true;

        var result = await(migration.migrate(ENTITY, source, flaky));

        assertTrue(result.success(), "the destination holds the entity: " + result.reason());
        assertTrue(dest.holds(ENTITY) && !source.holds(ENTITY), "exactly one holder, the destination");
        assertFalse(migration.isEntityLocked(ENTITY), "the entity lock is free");
        assertEquals(0, metrics.getConcurrentMigrations(), "the gauge is back to zero");
    }

    // ---- an Error after a good restore ----

    /** The ABORT bookkeeping throws an Error after the entity is back at the source: no orphan. */
    @Test
    void errorAfterAGoodRestoreIsNotAnOrphan() throws Exception {
        var metrics = new MigrationMetrics() {
            @Override
            public void recordAbort(String reason) {
                throw new AssertionError("injected Error from the abort counter");
            }
        };
        start(metrics, new IdempotencyStore());
        dest.rejectAdds = true;

        var result = await(migration.migrate(ENTITY, source, dest));

        assertFalse(result.success());
        assertTrue(source.holds(ENTITY), "restored");
        assertTrue(migration.getOrphanedEntities().isEmpty(), "a good restore must not be reported as lost");
        assertEquals(0, metrics.getRollbackFailures());
        assertTrue(wal.loadOrphaned().isEmpty());
        assertTrue(wal.loadIncomplete().isEmpty(), "the entity is home: ABORT was written");
        assertFalse(migration.isEntityLocked(ENTITY), "the entity lock is free");
        assertEquals(0, metrics.getConcurrentMigrations());
    }

    // ---- an Error between the destination's ack and the completion ----

    /** The WAL COMMIT write throws an Error after the ack: success, one holder, lock free, COMMIT queued. */
    @Test
    void errorFromTheWalCommitAfterTheAckEndsAsSuccessWithAPendingCommit() throws Exception {
        var metrics = new MigrationMetrics();
        var failing = new MigrationLogPersistence(UUID.randomUUID(), tempDir) {
            @Override
            public void recordCommit(UUID transactionId) throws IOException {
                throw new AssertionError("injected Error from the WAL commit");
            }
        };
        wal = failing;
        migration = new CrossProcessMigration(new IdempotencyStore(), metrics, MigrationConfig.defaults(), wal);
        migration.setClock(clock);

        var result = await(migration.migrate(ENTITY, source, dest));

        assertTrue(result.success(), "the destination holds the entity: " + result.reason());
        assertTrue(dest.holds(ENTITY) && !source.holds(ENTITY), "exactly one holder, the destination");
        assertEquals(0, source.addCalls.get(), "nothing was restored");
        assertFalse(migration.isEntityLocked(ENTITY), "the entity lock is free");
        assertEquals(0, metrics.getConcurrentMigrations());
        assertEquals(1, metrics.getSuccessfulMigrations(), "the success is recorded");
        var pending = migration.getPendingWalRecords();
        assertEquals(1, pending.size());
        assertEquals(TransactionState.MigrationPhase.COMMIT, pending.getFirst().phase());
        assertEquals(ENTITY, pending.getFirst().entityId());
    }

    /** The success metrics throw an Error once after the ack: the success is still recorded, no COMMIT is queued. */
    @Test
    void errorFromTheSuccessMetricsAfterTheAckStillRecordsTheSuccess() throws Exception {
        var failuresLeft = new AtomicInteger(1);
        var metrics = new MigrationMetrics() {
            @Override
            public void recordSuccess(long latencyMs) {
                if (failuresLeft.getAndDecrement() > 0) {
                    throw new AssertionError("injected Error from the success metrics");
                }
                super.recordSuccess(latencyMs);
            }
        };
        start(metrics, new IdempotencyStore());

        var result = await(migration.migrate(ENTITY, source, dest));

        assertTrue(result.success(), "the destination holds the entity: " + result.reason());
        assertTrue(dest.holds(ENTITY) && !source.holds(ENTITY), "exactly one holder, the destination");
        assertFalse(migration.isEntityLocked(ENTITY), "the entity lock is free");
        assertEquals(0, metrics.getConcurrentMigrations());
        assertEquals(1, metrics.getSuccessfulMigrations(), "the success is recorded once");
        assertTrue(migration.getPendingWalRecords().isEmpty(), "the COMMIT was written before the Error");
        assertTrue(wal.loadIncomplete().isEmpty());
    }

    // ---- an Error while waiting for the entity lock ----

    /** The lock is held elsewhere and the already-migrating counter throws an Error: the future still completes. */
    @Test
    void errorWhileWaitingForTheEntityLockCompletesTheFuture() throws Exception {
        var metrics = new MigrationMetrics() {
            @Override
            public void recordAlreadyMigrating() {
                throw new AssertionError("injected Error from the already-migrating counter");
            }
        };
        wal = new MigrationLogPersistence(UUID.randomUUID(), tempDir);
        migration = new CrossProcessMigration(new IdempotencyStore(), metrics, new MigrationConfig(100L, 300L, 1_000_000L, 1), wal);
        migration.setClock(clock);

        var held = new CountDownLatch(1);
        var releaseHold = new CountDownLatch(1);
        var holder = new Thread(() -> {
            try (var hold = migration.tryHold(ENTITY)) {
                if (hold != null) {
                    held.countDown();
                    assertTrue(releaseHold.await(60, TimeUnit.SECONDS), "timed out");
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "entity-holder");
        holder.start();
        try {
            assertTrue(held.await(10, TimeUnit.SECONDS), "the entity lock is held");

            var result = await(migration.migrate(ENTITY, source, dest));

            assertFalse(result.success());
            assertEquals("INTERNAL_ERROR", result.reason(), "the throw is reported, not lost");
            assertTrue(source.holds(ENTITY), "nothing moved");
        } finally {
            releaseHold.countDown();
            holder.join(60_000);
            assertFalse(holder.isAlive(), "thread did not finish");
        }
        assertFalse(migration.isEntityLocked(ENTITY), "the holder released the lock and the migration never held it");
        assertEquals(0, migration.getActiveEntityCount());
    }

    // ---- abort()'s catch: a throw with and without a good restore ----

    /** The rollback's re-add throws: the entity is not known to be home, so the transaction is orphaned. */
    @Test
    void abortThatThrowsBeforeTheRestoreIsAnOrphan() throws Exception {
        var metrics = new MigrationMetrics();
        start(metrics, new IdempotencyStore());
        dest.rejectAdds = true;
        source.throwAfterAdd = true;  // the source's re-add throws

        var result = await(migration.migrate(ENTITY, source, dest));

        assertFalse(result.success());
        assertEquals("ROLLBACK_FAILED", result.reason());
        assertEquals(Set.of(ENTITY), migration.getOrphanedEntities());
        assertEquals(1, metrics.getRollbackFailures());
        assertEquals(1, wal.loadOrphaned().size(), "the transaction is recorded for an operator");
        assertFalse(migration.isEntityLocked(ENTITY), "the entity lock is free");
        assertEquals(0, metrics.getConcurrentMigrations());
    }

    /** The abort counter throws after the entity is back at the source: bookkeeping, not an orphan. */
    @Test
    void abortThatThrowsAfterAGoodRestoreIsNotAnOrphan() throws Exception {
        var metrics = new MigrationMetrics() {
            @Override
            public void recordAbort(String reason) {
                throw new IllegalStateException("injected metrics failure");
            }
        };
        start(metrics, new IdempotencyStore());
        dest.rejectAdds = true;

        var result = await(migration.migrate(ENTITY, source, dest));

        assertFalse(result.success());
        assertEquals("COMMIT_FAILED", result.reason());
        assertTrue(source.holds(ENTITY), "restored");
        assertTrue(migration.getOrphanedEntities().isEmpty(), "a good restore must not be reported as lost");
        assertEquals(0, metrics.getRollbackFailures());
        assertTrue(wal.loadOrphaned().isEmpty());
        assertFalse(migration.isEntityLocked(ENTITY), "the entity lock is free");
        assertEquals(0, metrics.getConcurrentMigrations());
    }
}
