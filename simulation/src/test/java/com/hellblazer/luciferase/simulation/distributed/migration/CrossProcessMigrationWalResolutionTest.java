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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertEquals("PREPARE_FAILED", result.reason());
        assertTrue(source.holds(ENTITY));
        assertResolvedAsAbort();
    }

    @Test
    void removeThatThrewWhileTheSourceStillHoldsTheEntityWritesAbort() throws Exception {
        startPlain();
        source.throwOnRemove = true;

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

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

        migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertTrue(source.holds(ENTITY), "restored");
        assertResolvedAsAbort();
    }

    @Test
    void removeOutcomeThatCannotBeCheckedIsRecordedOrphaned() throws Exception {
        startPlain();
        source.throwOnRemove = true;
        source.untracked = true;

        migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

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
    }

    @Test
    void commitRecordThatFailsOnceIsRetriedAndResolved() throws Exception {
        var failing = new FailingWal(processId, tempDir);
        failing.commitFailuresLeft.set(1);
        start(failing);

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertTrue(result.success());
        assertTrue(wal.loadIncomplete().isEmpty(), "the retry wrote COMMIT");
        assertTrue(migration.getUnresolvedWalEntities().isEmpty());
    }

    @Test
    void commitRecordThatFailsTwiceStillCompletesAndIsCounted() throws Exception {
        var failing = new FailingWal(processId, tempDir);
        failing.commitFailuresLeft.set(2);
        start(failing);

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertTrue(result.success(), "the entity is at the destination: success");
        assertTrue(dest.holds(ENTITY) && !source.holds(ENTITY));
        assertEquals(1, wal.loadIncomplete().size(), "the PREPARE stays open: the WAL refused COMMIT");
        assertEquals(Set.of(ENTITY), migration.getUnresolvedWalEntities());

        // recovery settles it from the stores
        var recovery = new MigrationRecovery(wal, id -> id.equals(source.id) ? source : dest);
        assertEquals(MigrationRecovery.Outcome.COMMITTED_AT_DESTINATION, recovery.recover().getFirst().outcome());
        assertTrue(wal.loadIncomplete().isEmpty());
    }

    @Test
    void abortRecordThatFailsAfterAGoodRestoreIsNotAnOrphan() throws Exception {
        var failing = new FailingWal(processId, tempDir);
        failing.failAbort = true;
        start(failing);
        dest.rejectAdds = true;

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertEquals("COMMIT_FAILED", result.reason());
        assertTrue(source.holds(ENTITY), "restored");
        assertTrue(migration.getOrphanedEntities().isEmpty(), "a good restore must not be reported as lost");
        assertEquals(0, metrics.getRollbackFailures());
        assertEquals(Set.of(ENTITY), migration.getUnresolvedWalEntities());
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

        var result = migration.migrate(ENTITY, failing, dest).get(5, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertEquals("INTERNAL_ERROR", result.reason());
        assertEquals(0, metrics.getConcurrentMigrations(), "the concurrency gauge is back to zero");
        assertEquals(0, migration.getActiveTransactionCount());
        assertTrue(wal.loadIncomplete().isEmpty());
        var orphaned = wal.loadOrphaned();
        assertEquals(1, orphaned.size(), "the removal may have happened: the tombstone says so");
        assertTrue(orphaned.getFirst().reason().startsWith("INTERNAL_ERROR"));

        // the entity can be migrated again: the lock was released
        var retry = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);
        assertTrue(retry.success(), retry.reason());
    }

    // ---- the failure is counted once, after the restore ----

    @Test
    void failureIsCountedExactlyOncePerFailedMigration() throws Exception {
        startPlain();
        dest.rejectAdds = true;

        migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertEquals(1, metrics.getFailedMigrations());
        assertEquals(1, metrics.getAborts());
    }
}
