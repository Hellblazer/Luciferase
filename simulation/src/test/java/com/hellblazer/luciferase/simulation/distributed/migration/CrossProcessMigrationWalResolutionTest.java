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
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.hellblazer.luciferase.simulation.distributed.migration.MigrationAwait.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Every way a migration can end leaves the WAL with a resolution record that says where the entity is
 * (Luciferase-jv5rh): COMMIT when it is at the destination, ABORT when it is at the source, ORPHANED when it may
 * be in neither. No ending leaves a PREPARE dangling unless the WAL itself refused the record, and that is counted.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class CrossProcessMigrationWalResolutionTest {

    private static final String ENTITY = "wal-entity";

    @TempDir
    Path tempDir;

    private TestClock                 clock;
    private UUID                      processId;
    private MigrationLogPersistence   wal;
    private MigrationMetrics          metrics;
    private CrossProcessMigration     migration;
    private ClockedBubble             source;
    private ClockedBubble             dest;

    @BeforeEach
    void setUp() {
        clock = new TestClock(1_000L);
        processId = UUID.randomUUID();
        metrics = new MigrationMetrics();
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

    private void start(MigrationLogPersistence log) {
        wal = log;
        migration = new CrossProcessMigration(new IdempotencyStore(), metrics, MigrationConfig.defaults(), wal);
        migration.setClock(clock);
    }

    private void startWith(IdempotencyStore dedup, java.util.function.Supplier<com.hellblazer.luciferase.common.time.Clock> clockSource)
    throws IOException {
        wal = new MigrationLogPersistence(processId, tempDir);
        migration = new CrossProcessMigration(dedup, metrics, MigrationConfig.defaults(), wal);
        migration.setClock(clockSource.get());
    }

    private void startPlain() throws IOException {
        start(new MigrationLogPersistence(processId, tempDir));
    }

    private void assertResolvedAsAbort() throws Exception {
        assertTrue(wal.loadIncomplete().isEmpty(), "no dangling PREPARE, got " + wal.loadIncomplete());
        assertTrue(wal.loadOrphaned().isEmpty(), "not orphaned, got " + wal.loadOrphaned());
        assertTrue(migration.getUnresolvedWalEntities().isEmpty());
    }

    // ---- the entity never left the source: ABORT ----

    @Test
    void refusedRemoveWritesAbort() throws Exception {
        startPlain();
        source.rejectRemoves = true;

        var result = await(migration.migrate(ENTITY, source, dest));

        assertEquals("PREPARE_FAILED", result.reason());
        assertTrue(source.holds(ENTITY));
        assertResolvedAsAbort();
    }

    @Test
    void removeThatThrewWhileTheSourceStillHoldsTheEntityWritesAbort() throws Exception {
        startPlain();
        source.throwOnRemove = true;

        var result = await(migration.migrate(ENTITY, source, dest));

        assertEquals("PREPARE_FAILED", result.reason());
        assertTrue(source.holds(ENTITY));
        assertEquals(0, source.addCalls.get(), "the entity never left: nothing is re-added");
        assertResolvedAsAbort();
    }

    @Test
    void removeThatThrewAfterTakingTheEntityRestoresItAndWritesAbort() throws Exception {
        startPlain();
        source.throwOnRemove = true;
        source.removeBeforeThrow = true;

        await(migration.migrate(ENTITY, source, dest));

        assertTrue(source.holds(ENTITY), "restored");
        assertResolvedAsAbort();
    }

    @Test
    void removeOutcomeThatCannotBeCheckedIsRecordedOrphaned() throws Exception {
        startPlain();
        source.throwOnRemove = true;
        source.untracked = true;

        await(migration.migrate(ENTITY, source, dest));

        assertEquals(0, source.addCalls.get());
        assertTrue(wal.loadIncomplete().isEmpty());
        var orphaned = wal.loadOrphaned();
        assertEquals(1, orphaned.size());
        assertTrue(orphaned.getFirst().reason().startsWith("REMOVE_OUTCOME_UNKNOWN"), orphaned.getFirst().reason());
        assertTrue(migration.getOrphanedEntities().contains(ENTITY));
    }

    // ---- the WAL itself refuses a record ----

    private static final class FailingWal extends MigrationLogPersistence {
        final AtomicInteger commitFailuresLeft = new AtomicInteger();
        volatile boolean    failAbort;
        volatile boolean    failReads;

        FailingWal(UUID processId, Path dir) throws IOException {
            super(processId, dir);
        }

        @Override
        public void recordCommit(UUID transactionId) throws IOException {
            if (commitFailuresLeft.getAndDecrement() > 0) {
                throw new IOException("injected COMMIT failure");
            }
            super.recordCommit(transactionId);
        }

        @Override
        public void recordAbort(UUID transactionId) throws IOException {
            if (failAbort) {
                throw new IOException("injected ABORT failure");
            }
            super.recordAbort(transactionId);
        }

        @Override
        public RecoveryView loadRecoveryView() throws IOException {
            if (failReads) {
                throw new IOException("injected WAL read failure");
            }
            return super.loadRecoveryView();
        }
    }

    @Test
    void commitRecordThatFailsOnceIsRetriedAndResolved() throws Exception {
        var failing = new FailingWal(processId, tempDir);
        failing.commitFailuresLeft.set(1);
        start(failing);

        var result = await(migration.migrate(ENTITY, source, dest));

        assertTrue(result.success());
        assertTrue(wal.loadIncomplete().isEmpty(), "the retry wrote COMMIT");
        assertTrue(migration.getUnresolvedWalEntities().isEmpty());
    }

    @Test
    void commitRecordThatFailsTwiceStillCompletesAndIsCounted() throws Exception {
        var failing = new FailingWal(processId, tempDir);
        failing.commitFailuresLeft.set(3);  // the migration's two attempts and the retry recovery runs first
        start(failing);

        var result = await(migration.migrate(ENTITY, source, dest));

        assertTrue(result.success(), "the entity is at the destination: success");
        assertTrue(dest.holds(ENTITY) && !source.holds(ENTITY));
        assertEquals(1, wal.loadIncomplete().size(), "the PREPARE stays open: the WAL refused COMMIT");
        assertEquals(Set.of(ENTITY), migration.getUnresolvedWalEntities());

        var txn = wal.loadIncomplete().getFirst().transactionId();

        // recovery settles it from the stores, and the coordinator stops counting the transaction (Luciferase-jv5rh)
        var recovery = new MigrationRecovery(wal, () -> Map.of(source.id, source, dest.id, dest), migration);
        assertEquals(MigrationRecovery.Outcome.COMMITTED_AT_DESTINATION, recovery.recover().getFirst().outcome());
        assertTrue(wal.loadIncomplete().isEmpty());
        assertTrue(migration.getUnresolvedWalEntities().isEmpty(), "a record recovery wrote is no longer unresolved");
        assertEquals(Map.of(txn, TransactionState.MigrationPhase.COMMIT), wal.loadResolutions(),
                     "COMMIT, not ABORT: the entity is at the destination");
    }

    /** The WAL refused COMMIT twice: the record is queued and written by the next retry (Luciferase-jv5rh). */
    @Test
    void refusedCommitRecordIsWrittenByALaterRetry() throws Exception {
        var failing = new FailingWal(processId, tempDir);
        failing.commitFailuresLeft.set(2);
        start(failing);

        assertTrue(await(migration.migrate(ENTITY, source, dest)).success());
        assertEquals(Set.of(ENTITY), migration.getUnresolvedWalEntities());

        assertTrue(migration.retryUnresolvedWal(), "the WAL takes the record now");

        assertTrue(migration.getUnresolvedWalEntities().isEmpty());
        assertTrue(wal.loadIncomplete().isEmpty(), "COMMIT written");
        assertEquals(1, wal.loadResolutions().size());
        assertEquals(TransactionState.MigrationPhase.COMMIT, wal.loadResolutions().values().iterator().next());
    }

    /** An entity with a refused record cannot migrate again while the WAL still refuses it. */
    @Test
    void entityWithARefusedRecordDoesNotMigrateAgainUntilItIsWritten() throws Exception {
        var failing = new FailingWal(processId, tempDir);
        failing.commitFailuresLeft.set(2);
        start(failing);
        assertTrue(await(migration.migrate(ENTITY, source, dest)).success());
        assertEquals(Set.of(ENTITY), migration.getUnresolvedWalEntities());
        failing.commitFailuresLeft.set(Integer.MAX_VALUE);  // the WAL still refuses

        var back = await(migration.migrate(ENTITY, dest, source));

        assertFalse(back.success());
        assertEquals("WAL_UNRESOLVED", back.reason());
        assertTrue(dest.holds(ENTITY) && !source.holds(ENTITY), "nothing moved");
        assertEquals(1, wal.loadIncomplete().size(), "no second PREPARE was written");

        failing.commitFailuresLeft.set(0);
        var again = await(migration.migrate(ENTITY, dest, source));

        assertTrue(again.success(), "the retry wrote the old COMMIT first: " + again.reason());
        assertTrue(migration.getUnresolvedWalEntities().isEmpty());
        assertTrue(wal.loadIncomplete().isEmpty());
    }


    @Test
    void abortRecordThatFailsAfterAGoodRestoreIsNotAnOrphan() throws Exception {
        var failing = new FailingWal(processId, tempDir);
        failing.failAbort = true;
        start(failing);
        dest.rejectAdds = true;

        var result = await(migration.migrate(ENTITY, source, dest));

        assertEquals("COMMIT_FAILED", result.reason());
        assertTrue(source.holds(ENTITY), "restored");
        assertTrue(migration.getOrphanedEntities().isEmpty(), "a good restore must not be reported as lost");
        assertEquals(0, metrics.getRollbackFailures());
        assertEquals(Set.of(ENTITY), migration.getUnresolvedWalEntities());

        failing.failAbort = false;
        assertTrue(migration.retryUnresolvedWal());
        assertTrue(migration.getUnresolvedWalEntities().isEmpty());
        assertTrue(wal.loadIncomplete().isEmpty(), "the retry wrote ABORT");
        assertEquals(TransactionState.MigrationPhase.ABORT, wal.loadResolutions().values().iterator().next());
    }

    // ---- an Error inside a phase ----

    /** A source whose removal fails with an Error, not an Exception. */
    private static final class ErrorOnRemove implements BubbleReference, EntityStoreOperations {
        final ClockedBubble delegate;

        ErrorOnRemove(ClockedBubble delegate) {
            this.delegate = delegate;
        }

        @Override public boolean isLocal() { return true; }
        @Override public LocalBubbleReference asLocal() { return null; }
        @Override public RemoteBubbleProxy asRemote() { throw new IllegalStateException("Not remote"); }
        @Override public UUID getBubbleId() { return delegate.getBubbleId(); }
        @Override public Point3d getPosition() { return delegate.getPosition(); }
        @Override public Set<UUID> getNeighbors() { return new HashSet<>(); }
        @Override public boolean isReachable() { return true; }
        @Override public EntitySnapshot getEntitySnapshot(String entityId) { return delegate.getEntitySnapshot(entityId); }
        @Override public boolean addEntity(EntitySnapshot snapshot) { return delegate.addEntity(snapshot); }

        @Override
        public boolean removeEntity(String entityId) {
            throw new AssertionError("injected Error from removeEntity");
        }
    }

    @Test
    void errorInsideAPhaseCompletesTheFutureReleasesTheLockAndRecordsAnOrphan() throws Exception {
        startPlain();
        var failing = new ErrorOnRemove(source);

        var result = await(migration.migrate(ENTITY, failing, dest));

        assertFalse(result.success());
        assertEquals("INTERNAL_ERROR", result.reason());
        assertEquals(0, metrics.getConcurrentMigrations(), "the concurrency gauge is back to zero");
        assertEquals(0, migration.getActiveTransactionCount());
        assertTrue(wal.loadIncomplete().isEmpty());
        var orphaned = wal.loadOrphaned();
        assertEquals(1, orphaned.size(), "the removal may have happened: the tombstone says so");
        assertTrue(orphaned.getFirst().reason().startsWith("INTERNAL_ERROR"));

        assertFalse(migration.isEntityLocked(ENTITY), "the entity lock is free");

        // the entity can be migrated again: the lock was released
        var retry = await(migration.migrate(ENTITY, source, dest));
        assertTrue(retry.success(), retry.reason());
    }

    // ---- an Error before the phases run ----

    /** The idempotency store throws an Error: the lock is already held, and it must not stay held. */
    @Test
    void errorBeforePrepareStillReleasesTheLockAndCompletesTheFuture() throws Exception {
        var failOnce = new AtomicInteger(1);
        var dedup = new IdempotencyStore() {
            @Override
            public boolean checkAndStoreMigration(IdempotencyToken token) {
                if (failOnce.getAndDecrement() > 0) {
                    throw new AssertionError("injected Error from the idempotency store");
                }
                return super.checkAndStoreMigration(token);
            }
        };
        startWith(dedup, () -> clock);

        var result = await(migration.migrate(ENTITY, source, dest));

        assertFalse(result.success());
        assertEquals("INTERNAL_ERROR", result.reason());
        assertEquals(0, metrics.getConcurrentMigrations(), "the gauge was incremented and is back to zero");
        assertTrue(source.holds(ENTITY), "nothing moved");
        assertTrue(wal.loadIncomplete().isEmpty());
        assertEquals(0, migration.getActiveEntityCount());
        assertFalse(migration.isEntityLocked(ENTITY), "the entity lock is free");

        var retry = await(migration.migrate(ENTITY, source, dest));
        assertTrue(retry.success(), "the lock was released: " + retry.reason());
    }

    // ---- the commit point ----

    /** The clock throws right after the destination's add: the entity is at the destination, so it is a success. */
    @Test
    void clockThatThrowsAfterTheAddStillCompletesAsSuccessWithOneHolder() throws Exception {
        var throwsLeft = new AtomicInteger();
        var throwingClock = (com.hellblazer.luciferase.common.time.Clock) () -> {
            if (throwsLeft.getAndDecrement() > 0) {
                throw new IllegalStateException("injected clock failure");
            }
            return clock.currentTimeMillis();
        };
        startWith(new IdempotencyStore(), () -> throwingClock);
        dest.onAdd = () -> throwsLeft.set(1);  // the first clock read after the add throws

        var result = await(migration.migrate(ENTITY, source, dest));

        assertTrue(result.success(), "the destination acknowledged the add: " + result.reason());
        assertTrue(dest.holds(ENTITY) && !source.holds(ENTITY), "exactly one holder, the destination");
        assertEquals(0, source.addCalls.get(), "the source was not restored");
        assertEquals(TransactionState.MigrationPhase.COMMIT, wal.loadResolutions().values().iterator().next());
    }

    /** A refused remove that overran the phase timeout resolves the PREPARE as ABORT: the entity never left. */
    @Test
    void refusedRemoveThatOverranTheTimeoutWritesAbort() throws Exception {
        startPlain();
        source.rejectRemoves = true;
        source.removeCostMs = MigrationConfig.defaults().phaseTimeoutMs() + 1;

        var result = await(migration.migrate(ENTITY, source, dest));

        assertEquals("TIMEOUT", result.reason());
        assertTrue(source.holds(ENTITY));
        assertEquals(0, source.addCalls.get(), "the entity never left: nothing is re-added");
        assertEquals(1, wal.loadResolutions().size());
        assertEquals(TransactionState.MigrationPhase.ABORT, wal.loadResolutions().values().iterator().next());
        assertResolvedAsAbort();
    }

    // ---- recovery beside a running migration ----

    /**
     * Recovery runs while a migration is blocked in the destination's add. The PREPARE is open, the source has
     * given the entity up and the destination has not answered. Recovery must not rebuild the entity at the source
     * (two holders) and must write nothing (Luciferase-jv5rh).
     */
    @Test
    void recoveryDuringAnInFlightMigrationWritesNothingAndLeavesOneHolder() throws Exception {
        startPlain();
        var inAdd = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        dest.onAdd = () -> {
            inAdd.countDown();
            try {
                assertTrue(release.await(60, TimeUnit.SECONDS), "timed out");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        var running = java.util.concurrent.CompletableFuture.supplyAsync(
        () -> migration.migrate(ENTITY, source, dest).join());
        assertTrue(inAdd.await(60, TimeUnit.SECONDS), "the migration reached the destination's add");
        var recovery = new MigrationRecovery(wal, () -> Map.of(source.id, source, dest.id, dest), migration);

        var resolutions = recovery.recover();

        assertEquals(1, resolutions.size(), "the open PREPARE was seen");
        assertEquals(MigrationRecovery.Outcome.IN_FLIGHT, resolutions.getFirst().outcome());
        assertEquals(0, source.addCalls.get(), "nothing was rebuilt at the source");
        assertTrue(wal.loadResolutions().isEmpty(), "nothing was written");

        release.countDown();
        assertTrue(running.get(60, TimeUnit.SECONDS).success());
        assertTrue(dest.holds(ENTITY) && !source.holds(ENTITY), "exactly one holder, the destination");
        assertEquals(TransactionState.MigrationPhase.COMMIT, wal.loadResolutions().values().iterator().next());
        assertEquals(0, source.addCalls.get());
    }

    /**
     * The migration's COMMIT record was refused, then the entity despawned from the destination. Recovery must
     * close the transaction with the COMMIT the migration owed, not read an empty destination as a lost entity and
     * rebuild it at the source.
     */
    @Test
    void refusedCommitThenDespawnIsClosedAsCommitNotRebuilt() throws Exception {
        var failing = new FailingWal(processId, tempDir);
        failing.commitFailuresLeft.set(2);
        start(failing);
        assertTrue(await(migration.migrate(ENTITY, source, dest)).success());
        var txn = wal.loadIncomplete().getFirst().transactionId();
        dest.entities.remove(ENTITY);  // the entity despawned
        var recovery = new MigrationRecovery(wal, () -> Map.of(source.id, source, dest.id, dest), migration);

        var resolutions = recovery.recover();

        assertTrue(resolutions.isEmpty(), "the retry closed the transaction before recovery read the WAL");
        assertEquals(0, source.addCalls.get(), "no ghost was rebuilt at the source");
        assertFalse(source.holds(ENTITY));
        assertEquals(Map.of(txn, TransactionState.MigrationPhase.COMMIT), wal.loadResolutions());
    }

    /** A source store that answers only getEntitySnapshot and returns null: the remove outcome stays UNKNOWN. */
    @Test
    void nullSnapshotAfterAThrownRemoveIsUnknownNotAbsent() throws Exception {
        startPlain();
        source.untracked = true;     // getEntitySnapshot returns null although the entity is held
        source.throwOnRemove = true;

        var result = await(migration.migrate(ENTITY, source, dest));

        assertEquals("PREPARE_FAILED", result.reason());
        assertEquals(0, source.addCalls.get(), "a null snapshot is not proof of absence: nothing is re-added");
        assertTrue(source.holds(ENTITY));
        assertEquals(1, wal.loadOrphaned().size());
    }

    // ---- recovery on the maintenance pass ----

    private void openTransaction(UUID txn, String entityId, UUID sourceBubble, UUID destBubble, boolean orphan)
    throws Exception {
        var snap = new EntitySnapshot(entityId, new Point3d(1, 2, 3), "payload", sourceBubble, 5L, 2L, 1_000L,
                                      new javax.vecmath.Vector3f(0.25f, -0.5f, 4f),
                                      com.hellblazer.luciferase.simulation.entity.EntityType.PREDATOR, 6f, 77L);
        wal.recordPrepare(new TransactionState(txn, entityId, sourceBubble, destBubble, sourceBubble, destBubble,
                                               TransactionState.SerializedSnapshot.from(snap), UUID.randomUUID(),
                                               TransactionState.MigrationPhase.PREPARE, 1_000L));
        if (orphan) {
            wal.recordOrphaned(txn, "test orphan");
        }
    }

    private java.util.function.Supplier<Map<UUID, EntityStoreOperations>> bothStores() {
        return () -> Map.of(source.id, source, dest.id, dest);
    }

    /** An orphaned transaction is retried on the maintenance pass, with the injected clock and no sleeping. */
    @Test
    void maintenancePassRetriesAnOrphanedTransactionUntilItSettles() throws Exception {
        startPlain();
        migration.enableRecovery(bothStores(), 10);
        source.entities.remove(ENTITY);
        openTransaction(UUID.randomUUID(), ENTITY, source.id, dest.id, true);
        source.rejectAdds = true;

        migration.triggerMaintenanceForTesting();
        assertEquals(1, metrics.getRecoveryEscalated(), "the restore is refused: still needs attention");
        assertEquals(1, wal.loadOrphaned().size());

        clock.advance(60_000L);
        source.rejectAdds = false;
        migration.triggerMaintenanceForTesting();

        assertEquals(0, metrics.getRecoveryEscalated());
        assertTrue(wal.loadOrphaned().isEmpty(), "ABORT resolved the orphan");
        assertTrue(source.holds(ENTITY), "rebuilt from the WAL record, whole");
        assertEquals(com.hellblazer.luciferase.simulation.entity.EntityType.PREDATOR,
                     source.entities.get(ENTITY).type());
        assertEquals(6f, source.entities.get(ENTITY).sensingRadius());
        assertEquals(new javax.vecmath.Vector3f(0.25f, -0.5f, 4f), source.entities.get(ENTITY).velocity());
    }

    /**
     * Each pass looks at no more than the bound, and the next pass starts where it stopped. The transaction that
     * cannot be settled (its destination bubble is outside this process) is at the head of the list the WAL
     * returns, so a pass that always started at the head would look at it forever and never reach the other one.
     */
    @Test
    void maintenancePassIsBoundedAndRotates() throws Exception {
        startPlain();
        migration.enableRecovery(bothStores(), 1);
        source.entities.remove(ENTITY);
        // The WAL lists transactions in the iteration order of a HashMap keyed by the transaction id; find which of
        // two fixed ids comes first and make that one the stuck transaction
        var one = new UUID(0L, 1L);
        var two = new UUID(0L, 2L);
        var order = new java.util.HashMap<UUID, String>();
        order.put(one, "");
        order.put(two, "");
        var stuck = order.keySet().iterator().next();
        var settleable = stuck.equals(one) ? two : one;
        openTransaction(stuck, "stuck", source.id, UUID.randomUUID(), true);  // its destination is outside this process
        openTransaction(settleable, "settleable", source.id, dest.id, true);
        assertEquals(stuck, wal.loadOrphaned().getFirst().state().transactionId(), "the stuck one heads the list");

        migration.triggerMaintenanceForTesting();
        assertFalse(source.holds("settleable"), "pass 1 looked at the stuck transaction only");
        assertEquals(2, wal.loadOrphaned().size());

        migration.triggerMaintenanceForTesting();
        assertTrue(source.holds("settleable"), "pass 2 started after where pass 1 stopped, and settled the other one");
        assertFalse(source.holds("stuck"), "the stuck one is never settled by guessing");
        assertEquals(1, wal.loadOrphaned().size());
        assertEquals(stuck, wal.loadOrphaned().getFirst().state().transactionId());
    }

    /**
     * A transaction with a bubble outside this process is reported on every pass and never settled by guessing:
     * the WAL is untouched, the gauge says 1, and the pass logs the line an operator looks for.
     */
    @Test
    void transactionWithABubbleOutsideThisProcessIsReportedOnEveryPass() throws Exception {
        startPlain();
        migration.enableRecovery(bothStores(), 10);
        source.entities.remove(ENTITY);
        var remote = UUID.randomUUID();
        var txn = UUID.randomUUID();
        openTransaction(txn, ENTITY, source.id, remote, false);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(CrossProcessMigration.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int pass = 1; pass <= 3; pass++) {
                migration.triggerMaintenanceForTesting();

                assertEquals(1, metrics.getRecoveryEscalated(), "pass " + pass + ": the transaction is still reported");
                assertEquals(1, wal.loadIncomplete().size(), "pass " + pass + ": the PREPARE is still open");
                assertTrue(wal.loadResolutions().isEmpty(), "pass " + pass + ": nothing is written");
                assertFalse(source.holds(ENTITY), "pass " + pass + ": nothing is rebuilt from a guess");
                assertEquals(pass, appender.list.stream()
                                                .filter(e -> e.getFormattedMessage().startsWith("Migration recovery: 1 transaction(s) need attention"))
                                                .count(), "one operator line per pass");
            }
        } finally {
            logger.detachAppender(appender);
        }

        // the bubble's store becomes available here: the next pass settles it
        migration.enableRecovery(() -> Map.of(source.id, source, remote, dest), 10);
        migration.triggerMaintenanceForTesting();
        assertEquals(0, metrics.getRecoveryEscalated());
        assertTrue(wal.loadIncomplete().isEmpty());
    }

    // ---- a start that throws ----

    /** A RuntimeException after the lock was taken (here the clock) fails the migration and releases lock and gauge. */
    @Test
    void runtimeExceptionAfterTheLockFailsTheMigrationAndReleasesIt() throws Exception {
        // read 1 is the request claim in migrate(); read 2 is the entity's first step under the lock
        var reads = new AtomicInteger();
        var throwingClock = (com.hellblazer.luciferase.common.time.Clock) () -> {
            if (reads.incrementAndGet() == 2) {
                throw new IllegalStateException("injected clock failure");
            }
            return clock.currentTimeMillis();
        };
        startWith(new IdempotencyStore(), () -> throwingClock);

        var result = await(migration.migrate(ENTITY, source, dest));

        assertFalse(result.success());
        assertEquals("INTERNAL_ERROR", result.reason());
        assertEquals(0, metrics.getConcurrentMigrations(), "the gauge is back to zero");
        assertEquals(0, migration.getActiveEntityCount());
        assertTrue(source.holds(ENTITY), "nothing moved");
        assertTrue(await(migration.migrate(ENTITY, source, dest)).success(), "the lock was released");
    }

    /** The start itself throws (seam): the future completes exceptionally and the claim, slot and lock are free. */
    @Test
    void startThatThrowsCompletesTheFutureExceptionallyAndFreesEverything() throws Exception {
        var dedup = new IdempotencyStore();
        startWith(dedup, () -> clock);
        migration.setEntityStarterForTesting(entity -> {
            throw new IllegalStateException("injected start failure");
        });
        var id = UUID.randomUUID();

        var future = migration.migrate(id, ENTITY, source, dest);

        assertTrue(future.isCompletedExceptionally());
        assertEquals(0, dedup.requestCount(), "the request id was freed");
        assertEquals(0, migration.getActiveEntityCount(), "the active slot was freed");
        assertEquals(0, metrics.getConcurrentMigrations());
        assertTrue(source.holds(ENTITY), "nothing moved");

        migration.setEntityStarterForTesting(entity -> entity.startMigration());
        assertTrue(await(migration.migrate(id, ENTITY, source, dest)).success(),
                   "the same id runs afterwards: the claim and the lock were free");
    }

    // ---- the failure is counted once, after the restore ----

    @Test
    void failureIsCountedExactlyOncePerFailedMigration() throws Exception {
        startPlain();
        dest.rejectAdds = true;

        await(migration.migrate(ENTITY, source, dest));

        assertEquals(1, metrics.getFailedMigrations());
        assertEquals(1, metrics.getAborts());
    }

    // ---- the gauge says what is true (round 4) ----

    /** A migration running at the pass is not a transaction that needs attention: its own count, not the gauge. */
    @Test
    void aMigrationRunningAtThePassIsCountedInFlightNotEscalated() throws Exception {
        startPlain();
        migration.enableRecovery(bothStores(), 10);
        var inAdd = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        dest.onAdd = () -> {
            inAdd.countDown();
            try {
                assertTrue(release.await(60, TimeUnit.SECONDS), "timed out");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        var running = java.util.concurrent.CompletableFuture.supplyAsync(
        () -> migration.migrate(ENTITY, source, dest).join());
        assertTrue(inAdd.await(60, TimeUnit.SECONDS), "the migration reached the destination's add");

        migration.triggerMaintenanceForTesting();

        assertEquals(0, metrics.getRecoveryEscalated(), "a running migration does not need attention");
        assertEquals(1, metrics.getRecoveryInFlight());
        release.countDown();
        assertTrue(running.get(60, TimeUnit.SECONDS).success());
        migration.triggerMaintenanceForTesting();
        assertEquals(0, metrics.getRecoveryInFlight(), "the next pass finds it done");
    }

    /** A transaction the pass orphans is one transaction needing attention, however many halves of the pass meet it. */
    @Test
    void aTransactionOrphanedAndRetriedInOnePassCountsOnce() throws Exception {
        startPlain();
        migration.enableRecovery(bothStores(), 10);
        // two copies of the entity: the open half records it ORPHANED, and the orphaned half would meet it again
        dest.put(ENTITY);
        openTransaction(UUID.randomUUID(), ENTITY, source.id, dest.id, false);

        migration.triggerMaintenanceForTesting();

        assertEquals(1, metrics.getRecoveryEscalated(), "one transaction, counted once");
        assertEquals(1, wal.loadOrphaned().size());
    }

    /** A pass that cannot read the WAL says so; the figure of the last good pass stays, flagged as not current. */
    @Test
    void aPassThatCannotReadTheWalSetsTheFailedFlag() throws Exception {
        var failing = new FailingWal(processId, tempDir);
        start(failing);
        migration.enableRecovery(() -> Map.of(source.id, source, dest.id, dest), 10);
        openTransaction(UUID.randomUUID(), "stuck", source.id, UUID.randomUUID(), false);
        migration.triggerMaintenanceForTesting();
        assertEquals(1, metrics.getRecoveryEscalated());
        assertFalse(metrics.isRecoveryPassFailed());

        failing.failReads = true;
        migration.triggerMaintenanceForTesting();

        assertTrue(metrics.isRecoveryPassFailed(), "the pass failed and the gauge says so");
        assertEquals(1, metrics.getRecoveryEscalated(), "the escalated figure is the last completed pass's");

        failing.failReads = false;
        migration.triggerMaintenanceForTesting();
        assertFalse(metrics.isRecoveryPassFailed(), "a completed pass clears it");
    }

    // ---- request ids are released on every way out (round 4) ----

    /** A RuntimeException between the claim and the start (here a null metrics sink) frees the request id. */
    @Test
    void aThrowBeforeTheStartFreesTheRequestId() throws Exception {
        var dedup = new IdempotencyStore();
        migration = new CrossProcessMigration(dedup, null, MigrationConfig.defaults());
        migration.setClock(clock);
        var id = UUID.randomUUID();

        var future = migration.migrate(id, ENTITY, source, dest);

        assertTrue(future.isCompletedExceptionally(), "the failure is reported through the future");
        assertEquals(0, dedup.requestCount(), "the request id was freed");
        assertEquals(0, migration.getActiveEntityCount());
        assertTrue(dedup.claimRequest(id, ENTITY, source.id, dest.id).owner(), "the same id is a new request");
        assertTrue(source.holds(ENTITY), "nothing moved");
    }

    private static final class FailingMetrics extends MigrationMetrics {
        volatile boolean failAlreadyMigrating;
        volatile boolean failRollbackFailure;

        @Override
        public void recordAlreadyMigrating() {
            if (failAlreadyMigrating) {
                throw new IllegalStateException("injected metrics failure");
            }
            super.recordAlreadyMigrating();
        }

        @Override
        public void recordRollbackFailure() {
            if (failRollbackFailure) {
                throw new IllegalStateException("injected metrics failure");
            }
            super.recordRollbackFailure();
        }
    }

    /** A RuntimeException in the lock-retry branch (the entity is held elsewhere) frees the request id too. */
    @Test
    void aThrowWhileWaitingForTheEntityLockFreesTheRequestId() throws Exception {
        var failing = new FailingMetrics();
        failing.failAlreadyMigrating = true;
        var dedup = new IdempotencyStore();
        migration = new CrossProcessMigration(dedup, failing, new MigrationConfig(100L, 300L, 1_000_000L, 1));
        migration.setClock(clock);
        var id = UUID.randomUUID();

        // The lock is held by another thread: the same thread would take a reentrant lock again
        var held = new java.util.concurrent.CountDownLatch(1);
        var releaseHold = new java.util.concurrent.CountDownLatch(1);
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
            assertTrue(held.await(60, TimeUnit.SECONDS), "the entity lock is held");

            var result = await(migration.migrate(id, ENTITY, source, dest));

            assertFalse(result.success());
            assertEquals("INTERNAL_ERROR", result.reason(), "the throw is reported, not lost");
        } finally {
            releaseHold.countDown();
            holder.join(60_000);
            assertFalse(holder.isAlive(), "thread did not finish");
        }

        assertEquals(0, dedup.requestCount(), "the request id was freed");
        assertEquals(0, migration.getActiveEntityCount());
        assertTrue(dedup.claimRequest(id, ENTITY, source.id, dest.id).owner(), "the same id is a new request");
    }

    /**
     * The add threw and the destination cannot say whether it holds the entity, and then the orphan bookkeeping
     * itself throws (here the metrics sink). The migration still fails with the transaction left for an operator;
     * it is not read as "the commit failed" and rolled back into the source on a guess.
     */
    @Test
    void anOrphanThatThrowsInAnUnknownAddIsNotAbortedOnAGuess() throws Exception {
        var failing = new FailingMetrics();
        failing.failRollbackFailure = true;
        wal = new MigrationLogPersistence(processId, tempDir);
        migration = new CrossProcessMigration(new IdempotencyStore(), failing, MigrationConfig.defaults(), wal);
        migration.setClock(clock);
        dest.throwAfterAdd = true;
        dest.untracked = true;  // cannot say whether the add landed

        var result = await(migration.migrate(ENTITY, source, dest));

        assertFalse(result.success());
        assertEquals("COMMIT_FAILED", result.reason());
        assertEquals(0, source.addCalls.get(), "nothing was re-added to the source on a guess");
        assertEquals(Set.of(ENTITY), migration.getOrphanedEntities(), "the entity is remembered as orphaned");
        assertEquals(1, wal.loadOrphaned().size(), "the transaction is recorded for an operator");
        assertEquals(0, failing.getConcurrentMigrations(), "the lock and the gauge were released");
    }
}
