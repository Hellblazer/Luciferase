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

import com.hellblazer.luciferase.common.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3d;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Instrumentation regressions for the 2PC orchestrator (Luciferase-0frcy.30/.31/.32).
 *
 * <ul>
 *   <li>.30 — WAL (MigrationLogPersistence) is actually invoked: a successful migration writes a
 *       PREPARE then a COMMIT record (so recovery sees a resolved transaction); an aborted
 *       migration writes a PREPARE then an ABORT record.</li>
 *   <li>.31 — the total-2PC timeout guard in abort() measures from the transaction start, not the
 *       ABORT-phase start.</li>
 *   <li>.32 — the success totalLatency metric measures the full PREPARE→COMMIT span, not just the
 *       COMMIT phase.</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
class CrossProcessMigration2PCInstrumentationTest {

    /** Test subclass exposing the protected base-dir constructor. */
    static final class TestWal extends MigrationLogPersistence {
        TestWal(UUID processId, Path baseDir) throws IOException {
            super(processId, baseDir);
        }
    }

    /**
     * A clock that advances a fixed delta on every read. Each phase of the state machine reads the
     * clock several times, so a successful 2PC spans many reads — guaranteeing the captured
     * transaction-start time precedes the COMMIT-phase start.
     */
    private static final class TickingClock implements Clock {
        private final AtomicLong now;
        private final long       deltaPerRead;

        TickingClock(long start, long deltaPerRead) {
            this.now = new AtomicLong(start);
            this.deltaPerRead = deltaPerRead;
        }

        @Override
        public long currentTimeMillis() {
            return now.getAndAdd(deltaPerRead);
        }
    }

    private static final class Source implements BubbleReference, TestableEntityStore {
        private final UUID           bubbleId;
        private final EntitySnapshot stored;
        final AtomicReference<EntitySnapshot> restored = new AtomicReference<>();
        volatile boolean addSucceeds = true;

        Source(UUID bubbleId, EntitySnapshot stored) {
            this.bubbleId = bubbleId;
            this.stored = stored;
        }

        @Override public boolean isLocal() { return true; }
        @Override public LocalBubbleReference asLocal() { return null; }
        @Override public RemoteBubbleProxy asRemote() { throw new IllegalStateException(); }
        @Override public UUID getBubbleId() { return bubbleId; }
        @Override public Point3d getPosition() { return new Point3d(); }
        @Override public Set<UUID> getNeighbors() { return new HashSet<>(); }
        @Override public boolean isReachable() { return true; }
        @Override public EntitySnapshot getEntitySnapshot(String entityId) {
            return stored.entityId().equals(entityId) ? stored : null;
        }
        @Override public boolean removeEntity(String entityId) { return true; }
        @Override public boolean addEntity(EntitySnapshot snapshot) { restored.set(snapshot); return addSucceeds; }
    }

    private static final class Dest implements BubbleReference, TestableEntityStore {
        private final UUID    bubbleId;
        private final boolean commitSucceeds;

        Dest(UUID bubbleId, boolean commitSucceeds) {
            this.bubbleId = bubbleId;
            this.commitSucceeds = commitSucceeds;
        }

        @Override public boolean isLocal() { return true; }
        @Override public LocalBubbleReference asLocal() { return null; }
        @Override public RemoteBubbleProxy asRemote() { throw new IllegalStateException(); }
        @Override public UUID getBubbleId() { return bubbleId; }
        @Override public Point3d getPosition() { return new Point3d(); }
        @Override public Set<UUID> getNeighbors() { return new HashSet<>(); }
        @Override public boolean isReachable() { return true; }
        @Override public boolean removeEntity(String entityId) { return true; }
        @Override public boolean addEntity(EntitySnapshot snapshot) { return commitSucceeds; }
    }

    private static EntitySnapshot snapshotFor(String entityId, UUID sourceId) {
        return new EntitySnapshot(entityId, new Point3d(1, 2, 3), "payload", sourceId, 5L, 2L, 1000L);
    }

    // ---- .30: WAL is actually wired ----

    @Test
    void successfulMigrationWritesPrepareThenCommitToWal(@TempDir Path tempDir) throws Exception {
        var processId = UUID.randomUUID();
        var wal = new TestWal(processId, tempDir);
        var entityId = UUID.randomUUID().toString();
        var sourceId = UUID.randomUUID();
        var destId = UUID.randomUUID();

        var migration = new CrossProcessMigration(new IdempotencyStore(), new MigrationMetrics(),
                                                  MigrationConfig.defaults(), wal);
        // Deterministic clock (constant: delta-per-read 0) so the wall-clock 2PC timeout guards
        // (100ms phase / 300ms total) can never fire under CI load and spuriously short-circuit the
        // PREPARE→COMMIT path before COMMIT is recorded — this test asserts WAL contents, not timing
        // (Luciferase-f5nj7). The total-timeout semantics are exercised separately by the .31 test.
        migration.setClock(new TickingClock(1000L, 0L));
        var source = new Source(sourceId, snapshotFor(entityId, sourceId));
        var dest = new Dest(destId, true);

        var result = migration.migrate(entityId, source, dest).get(60, TimeUnit.SECONDS);
        assertTrue(result.success(), "migration should succeed");
        wal.close();

        // PREPARE was recorded, then COMMIT — so recovery sees a resolved (not incomplete) txn.
        var recovered = new TestWal(processId, tempDir);
        var incomplete = recovered.loadIncomplete();
        recovered.close();
        assertTrue(incomplete.isEmpty(),
                   "A committed migration must leave NO incomplete transaction in the WAL "
                   + "(PREPARE + COMMIT must both have been recorded), got: " + incomplete);
    }

    @Test
    void abortedMigrationWritesPrepareThenAbortToWal(@TempDir Path tempDir) throws Exception {
        var processId = UUID.randomUUID();
        var wal = new TestWal(processId, tempDir);
        var entityId = UUID.randomUUID().toString();
        var sourceId = UUID.randomUUID();
        var destId = UUID.randomUUID();

        var migration = new CrossProcessMigration(new IdempotencyStore(), new MigrationMetrics(),
                                                  MigrationConfig.defaults(), wal);
        // Deterministic clock (constant: delta-per-read 0) so the 2PC timeout guards never fire under
        // CI load: a slow runner blows the 100ms/300ms budget and the 2PC fails with a timeout reason
        // instead of COMMIT_FAILED (Luciferase-f5nj7). With the clock pinned, the
        // COMMIT_FAILED → successful-rollback → walRecordAbort path is taken deterministically.
        migration.setClock(new TickingClock(1000L, 0L));
        var source = new Source(sourceId, snapshotFor(entityId, sourceId));
        var dest = new Dest(destId, false); // COMMIT fails -> ABORT

        var result = migration.migrate(entityId, source, dest).get(60, TimeUnit.SECONDS);
        assertFalse(result.success(), "migration should fail (commit rejected)");
        wal.close();

        // PREPARE + ABORT both recorded -> recovery treats txn as resolved.
        var recovered = new TestWal(processId, tempDir);
        var incomplete = recovered.loadIncomplete();
        recovered.close();
        assertTrue(incomplete.isEmpty(),
                   "An aborted migration must leave NO incomplete transaction in the WAL "
                   + "(PREPARE + ABORT must both have been recorded), got: " + incomplete);
    }

    @Test
    void prepareTimeoutWithSuccessfulRestoreWritesAbort(@TempDir Path tempDir) throws Exception {
        // A PREPARE that overruns its budget after removing the entity restores it to the source
        // (Luciferase-icedt). The entity is home, so the WAL must say so with an ABORT record; a dangling
        // PREPARE would make crash recovery roll back an entity that is already at the source.
        var processId = UUID.randomUUID();
        var wal = new TestWal(processId, tempDir);
        var entityId = UUID.randomUUID().toString();
        var sourceId = UUID.randomUUID();

        var migration = new CrossProcessMigration(new IdempotencyStore(), new MigrationMetrics(),
                                                  MigrationConfig.defaults(), wal);
        // 500ms per clock read >> 100ms phase budget -> the PREPARE-phase timeout fires right after
        // PREPARE is durably written, before COMMIT is entered.
        migration.setClock(new TickingClock(1000L, 500L));
        var source = new Source(sourceId, snapshotFor(entityId, sourceId));
        var dest = new Dest(UUID.randomUUID(), true);

        var result = migration.migrate(entityId, source, dest).get(60, TimeUnit.SECONDS);
        assertFalse(result.success(), "a migration that blows its timeout budget must fail");
        assertNotNull(source.restored.get(), "the entity must have been restored to the source");
        wal.close();

        var recovered = new TestWal(processId, tempDir);
        var incomplete = recovered.loadIncomplete();
        recovered.close();
        assertTrue(incomplete.isEmpty(),
                   "a PREPARE timeout whose restore succeeded must be resolved by an ABORT record, got: "
                   + incomplete);
    }

    @Test
    void prepareTimeoutWithFailedRestoreIsRecordedOrphanedNotLeftDangling(@TempDir Path tempDir) throws Exception {
        // Failed restore: the entity is in neither bubble. The transaction is resolved with an ORPHANED
        // tombstone (Luciferase-jv5rh), so it is not a PREPARE that recovery would roll back blindly, and
        // it is listed for the operator with its reason.
        var processId = UUID.randomUUID();
        var wal = new TestWal(processId, tempDir);
        var entityId = UUID.randomUUID().toString();
        var sourceId = UUID.randomUUID();

        var migration = new CrossProcessMigration(new IdempotencyStore(), new MigrationMetrics(),
                                                  MigrationConfig.defaults(), wal);
        migration.setClock(new TickingClock(1000L, 500L));
        var source = new Source(sourceId, snapshotFor(entityId, sourceId));
        source.addSucceeds = false;
        var dest = new Dest(UUID.randomUUID(), true);

        var result = migration.migrate(entityId, source, dest).get(60, TimeUnit.SECONDS);
        assertFalse(result.success());
        assertTrue(migration.getOrphanedEntities().contains(entityId), "a failed restore must record an orphan");
        wal.close();

        var recovered = new TestWal(processId, tempDir);
        var incomplete = recovered.loadIncomplete();
        var orphaned = recovered.loadOrphaned();
        recovered.close();
        assertTrue(incomplete.isEmpty(), "an orphaned transaction is resolved, not incomplete, got: " + incomplete);
        assertEquals(1, orphaned.size(), "exactly one orphaned transaction, got: " + orphaned);
        assertEquals(entityId, orphaned.getFirst().state().entityId());
        assertEquals(TransactionState.MigrationPhase.PREPARE, orphaned.getFirst().state().phase(),
                     "the PREPARE record, with the entity's snapshot, is what the tombstone points at");
        assertEquals("PREPARE_TIMEOUT_RESTORE_FAILED", orphaned.getFirst().reason());
    }

    @Test
    void abortWithFailedRestoreIsRecordedOrphanedNotAborted(@TempDir Path tempDir) throws Exception {
        // An ABORT record means "the entity is back at the source". When the rollback's re-add fails the
        // entity is in neither bubble, so the transaction is recorded ORPHANED, never ABORT.
        var processId = UUID.randomUUID();
        var wal = new TestWal(processId, tempDir);
        var entityId = UUID.randomUUID().toString();
        var sourceId = UUID.randomUUID();

        var migration = new CrossProcessMigration(new IdempotencyStore(), new MigrationMetrics(),
                                                  MigrationConfig.defaults(), wal);
        migration.setClock(new TickingClock(1000L, 0L));
        var source = new Source(sourceId, snapshotFor(entityId, sourceId));
        source.addSucceeds = false;
        var dest = new Dest(UUID.randomUUID(), false); // COMMIT refused -> ABORT -> restore fails

        var result = migration.migrate(entityId, source, dest).get(60, TimeUnit.SECONDS);
        assertFalse(result.success());
        assertTrue(migration.getOrphanedEntities().contains(entityId));
        wal.close();

        var recovered = new TestWal(processId, tempDir);
        var incomplete = recovered.loadIncomplete();
        var orphaned = recovered.loadOrphaned();
        recovered.close();
        assertTrue(incomplete.isEmpty(), "got: " + incomplete);
        assertEquals(1, orphaned.size(), "a failed rollback must be recorded ORPHANED, got: " + orphaned);
        assertEquals(entityId, orphaned.getFirst().state().entityId());
        assertTrue(orphaned.getFirst().reason().startsWith("ROLLBACK_REFUSED"), orphaned.getFirst().reason());
    }

    @Test
    void noWalConfiguredStillMigratesSuccessfully(@TempDir Path tempDir) throws Exception {
        // Backward-compat: the 3-arg constructor (no WAL) must keep working.
        var entityId = UUID.randomUUID().toString();
        var sourceId = UUID.randomUUID();
        var migration = new CrossProcessMigration(new IdempotencyStore(), new MigrationMetrics());
        migration.setClock(new TickingClock(1000L, 0L));
        var source = new Source(sourceId, snapshotFor(entityId, sourceId));
        var dest = new Dest(UUID.randomUUID(), true);
        var result = migration.migrate(entityId, source, dest).get(60, TimeUnit.SECONDS);
        assertTrue(result.success());
    }

    // ---- .32: totalLatency spans PREPARE->COMMIT ----

    @Test
    void successLatencyMeasuresFullTransactionNotJustCommitPhase() throws Exception {
        var metrics = new MigrationMetrics();
        var migration = new CrossProcessMigration(new IdempotencyStore(), metrics);
        // Each clock read advances 10ms. The full ACQUIRE->PREPARE->COMMIT path reads the clock
        // many times; if latency were measured only from COMMIT-phase start it would be a small
        // fraction of the total. We assert the recorded latency is at least the PREPARE+COMMIT
        // span (strictly more than a single phase's worth of reads).
        migration.setClock(new TickingClock(0, 10));

        var entityId = UUID.randomUUID().toString();
        var sourceId = UUID.randomUUID();
        var source = new Source(sourceId, snapshotFor(entityId, sourceId));
        var dest = new Dest(UUID.randomUUID(), true);

        var result = migration.migrate(entityId, source, dest).get(60, TimeUnit.SECONDS);
        assertTrue(result.success());

        // The success path captures txnStartTime at PREPARE entry and several clock reads occur
        // before COMMIT completes. With a COMMIT-phase-only measurement the latency would be the
        // span across just the commit() reads (<= ~30ms). The end-to-end span is strictly larger.
        var latency = result.latencyMs();
        assertTrue(latency >= 40,
                   "totalLatency must span PREPARE->COMMIT (>=40ms with 10ms/read), got " + latency
                   + "ms — a COMMIT-phase-only measurement would be much smaller");
    }

    // ---- .31: abort total-timeout guard measures from transaction start ----

    @Test
    void abortAfterTotalTimeoutStillRestoresToSource() throws Exception {
        // A tiny totalTimeoutMs combined with an advancing clock: by the time abort() runs, the
        // transaction has already consumed more than totalTimeoutMs of clock reads since txn start.
        // With the bug (measuring from ABORT-phase start) the guard would never fire because
        // phaseStartTime was reset at the COMMIT->ABORT transition.
        // phase=50ms, total=150ms (honours the total >= 3*phase invariant). With a 50ms-per-read
        // clock, no single phase's couple of reads trips the 50ms per-phase guard, but by the time
        // abort() runs many reads have elapsed since the transaction start (>150ms).
        var config = new MigrationConfig(50, 150, 10_000_000, 20);
        var metrics = new MigrationMetrics();
        var migration = new CrossProcessMigration(new IdempotencyStore(), metrics, config);
        migration.setClock(new TickingClock(0, 50));

        var entityId = UUID.randomUUID().toString();
        var sourceId = UUID.randomUUID();
        var source = new Source(sourceId, snapshotFor(entityId, sourceId));
        var dest = new Dest(UUID.randomUUID(), false); // force COMMIT failure -> ABORT

        var result = migration.migrate(entityId, source, dest).get(60, TimeUnit.SECONDS);
        assertFalse(result.success());

        // Total time since txn start exceeds totalTimeoutMs, but the rollback must still run: the guard
        // is logged, never a reason to skip the restore (that would turn a recoverable entity into a
        // lost one). The original failure reason is reported and no orphan is recorded.
        assertEquals("COMMIT_FAILED", result.reason(),
                     "abort() must report the original failure even when total 2PC time exceeded the total");
        assertNotNull(source.restored.get(), "the entity must be restored to the source despite the overrun");
        assertEquals(0, metrics.getRollbackFailures(), "a restore that succeeds is not a rollback failure");
        assertTrue(migration.getOrphanedEntities().isEmpty(), "no orphan when the restore succeeded");
    }
}
