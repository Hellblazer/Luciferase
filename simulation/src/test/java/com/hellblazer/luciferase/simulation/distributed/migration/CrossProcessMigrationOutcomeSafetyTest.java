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
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Outcome-safety invariants (Luciferase-icedt):
 * <ul>
 *   <li>Once the destination's add has returned true the outcome is known: nothing that fails afterwards
 *       (WAL COMMIT record, success metric, idempotency release) may route to abort() and put a second
 *       copy at the source.</li>
 *   <li>A source removeEntity that throws has an unknown outcome: the coordinator must check the source
 *       and restore only if the entity is gone, or record an orphan if it cannot tell.</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
class CrossProcessMigrationOutcomeSafetyTest {

    private static final String ENTITY = "outcome-entity";

    private TestClock             clock;
    private MigrationMetrics      metrics;
    private CrossProcessMigration migration;
    private ClockedBubble         source;
    private ClockedBubble         dest;

    @BeforeEach
    void setUp() {
        clock = new TestClock(1_000L);
        metrics = new MigrationMetrics();
        source = new ClockedBubble(clock);
        dest = new ClockedBubble(clock);
        source.put(ENTITY);
    }

    @AfterEach
    void tearDown() {
        if (migration != null) {
            migration.stop();
        }
    }

    private CrossProcessMigration newMigration(IdempotencyStore dedup, MigrationMetrics m,
                                               MigrationLogPersistence wal) {
        var mig = new CrossProcessMigration(dedup, m, MigrationConfig.defaults(), wal);
        mig.setClock(clock);
        return mig;
    }

    /** After a committed migration the destination alone holds the entity and the lock and key are free. */
    private void assertCommittedAtDestinationOnly(MigrationResult result) throws Exception {
        assertCommittedAtDestinationOnly(result, true);
    }

    private void assertCommittedAtDestinationOnly(MigrationResult result, boolean migrateBack) throws Exception {
        assertTrue(result.success(), "a positive destination ack must report success, got " + result.reason());
        assertTrue(dest.holds(ENTITY), "the destination holds the entity");
        assertFalse(source.holds(ENTITY), "no failure after the ack may re-add the entity to the source");
        assertEquals(0, source.addCalls.get(), "abort() must not have run");
        if (!migrateBack) {
            return;
        }
        // Lock released: the entity can be migrated back (a held lock would answer ALREADY_MIGRATING).
        var back = migration.migrate(ENTITY, dest, source).get(5, TimeUnit.SECONDS);
        assertTrue(back.success(), "lock must be released after the migration, got " + back.reason());
    }

    // ---- 1: roll-forward is sticky ----

    private static final class ThrowingCommitWal extends MigrationLogPersistence {
        ThrowingCommitWal(UUID processId, Path baseDir) throws IOException {
            super(processId, baseDir);
        }

        @Override
        public void recordCommit(UUID transactionId) {
            throw new IllegalStateException("injected WAL COMMIT failure");
        }
    }

    private static final class ThrowingSuccessMetrics extends MigrationMetrics {
        @Override
        public void recordSuccess(long latencyMs) {
            throw new IllegalStateException("injected metrics failure");
        }
    }

    private static final class ThrowingReleaseStore extends IdempotencyStore {
        @Override
        public boolean removeMigration(IdempotencyToken token) {
            throw new IllegalStateException("injected idempotency release failure");
        }
    }

    @Test
    void walCommitRecordFailureAfterAckDoesNotAbort(@TempDir Path tempDir) throws Exception {
        var wal = new ThrowingCommitWal(UUID.randomUUID(), tempDir);
        migration = newMigration(new IdempotencyStore(), metrics, wal);

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertCommittedAtDestinationOnly(result, false);
        assertEquals(java.util.Set.of(ENTITY), migration.getUnresolvedWalEntities(), "the COMMIT record is owed");
        // The WAL still refuses COMMIT, so the entity may not migrate again yet (Luciferase-jv5rh). The refusal is
        // WAL_UNRESOLVED, not ALREADY_MIGRATING: the lock was released.
        var back = migration.migrate(ENTITY, dest, source).get(5, TimeUnit.SECONDS);
        assertEquals("WAL_UNRESOLVED", back.reason());
        assertTrue(dest.holds(ENTITY) && !source.holds(ENTITY), "nothing moved");
        wal.close();
    }

    @Test
    void metricsFailureAfterAckDoesNotAbort() throws Exception {
        migration = newMigration(new IdempotencyStore(), new ThrowingSuccessMetrics(), null);

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertCommittedAtDestinationOnly(result);
    }

    @Test
    void idempotencyReleaseFailureAfterAckDoesNotAbort() throws Exception {
        migration = newMigration(new ThrowingReleaseStore(), metrics, null);

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertCommittedAtDestinationOnly(result);
    }

    // ---- 2: source.removeEntity throwing in PREPARE ----

    /** The remove threw without touching the entity: it is still at the source, so nothing is restored. */
    @Test
    void removeThrowsEntityStillPresentNeedsNoRestore() throws Exception {
        migration = newMigration(new IdempotencyStore(), metrics, null);
        source.throwOnRemove = true;

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertEquals("PREPARE_FAILED", result.reason());
        assertTrue(source.holds(ENTITY));
        assertEquals(0, source.addCalls.get(), "the entity is still there; re-adding could duplicate it");
        assertTrue(migration.getOrphanedEntities().isEmpty());
        assertFalse(dest.holds(ENTITY));
    }

    /** The remove took the entity out and then threw: the checked source no longer holds it, so restore. */
    @Test
    void removeThrowsEntityGoneIsRestored() throws Exception {
        migration = newMigration(new IdempotencyStore(), metrics, null);
        source.throwOnRemove = true;
        source.removeBeforeThrow = true;

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertEquals("PREPARE_FAILED", result.reason());
        assertTrue(source.holds(ENTITY), "the entity must be restored from the snapshot");
        assertEquals(1, source.addCalls.get());
        assertTrue(migration.getOrphanedEntities().isEmpty());
        assertFalse(dest.holds(ENTITY));
    }

    /** The source cannot be checked after the throw: never re-add blindly; record an orphan instead. */
    @Test
    void removeThrowsSourceNotCheckableRecordsOrphan() throws Exception {
        migration = newMigration(new IdempotencyStore(), metrics, null);
        source.throwOnRemove = true;
        source.removeBeforeThrow = true;
        source.snapshotThrowsAfterRemoveAttempt = true;

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertEquals("PREPARE_FAILED", result.reason());
        assertEquals(0, source.addCalls.get(), "no blind re-add when the source cannot be checked");
        assertTrue(migration.getOrphanedEntities().contains(ENTITY), "the unresolved entity must be an orphan");
        assertEquals(1, metrics.getRollbackFailures());
    }

    /** A store that exposes no entity state cannot be checked either (its null snapshot means "unknown"). */
    @Test
    void removeThrowsUntrackedSourceRecordsOrphan() throws Exception {
        migration = newMigration(new IdempotencyStore(), metrics, null);
        source.untracked = true;
        source.throwOnRemove = true;

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertEquals(0, source.addCalls.get());
        assertTrue(migration.getOrphanedEntities().contains(ENTITY));
    }
}
