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

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Entity-safety invariants of the 2PC coordinator under phase timeouts (Luciferase-icedt): after any
 * timeout path exactly one bubble holds the entity. Time is driven by an injected {@link TestClock};
 * the bubbles advance it per operation, so no test sleeps.
 *
 * @author hal.hildebrand
 */
class CrossProcessMigrationTimeoutSafetyTest {

    private static final String ENTITY = "timeout-entity";

    private TestClock             clock;
    private MigrationMetrics      metrics;
    private CrossProcessMigration migration;
    private ClockedBubble         source;
    private ClockedBubble         dest;

    @BeforeEach
    void setUp() {
        clock = new TestClock(1_000L);
        metrics = new MigrationMetrics();
        // defaults(): phase timeout 100ms, total timeout 300ms
        migration = new CrossProcessMigration(new IdempotencyStore(), metrics, MigrationConfig.defaults());
        migration.setClock(clock);
        source = new ClockedBubble(clock);
        dest = new ClockedBubble(clock);
        source.put(ENTITY);
    }

    @AfterEach
    void tearDown() {
        migration.stop();
    }

    private void assertExactlyOneHolder(String message) {
        var holders = (source.holds(ENTITY) ? 1 : 0) + (dest.holds(ENTITY) ? 1 : 0);
        assertEquals(1, holders, message + " (source holds=" + source.holds(ENTITY) + ", dest holds="
                                 + dest.holds(ENTITY) + ")");
    }

    /** PREPARE removed the entity but the phase overran: the entity must go back to the source. */
    @Test
    void prepareTimeoutRestoresEntityToSource() throws Exception {
        source.removeCostMs = 150; // > 100ms phase timeout

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertEquals("TIMEOUT", result.reason());
        assertTrue(source.holds(ENTITY), "PREPARE timeout must restore the entity to the source");
        assertFalse(dest.holds(ENTITY), "PREPARE timeout must not leave the entity at the destination");
        assertExactlyOneHolder("after PREPARE timeout");
    }

    /** failAndUnlock drops the dedup key, so after the restore a retry must be able to proceed. */
    @Test
    void retryAfterPrepareTimeoutMigratesTheEntity() throws Exception {
        source.removeCostMs = 150;
        var first = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);
        assertFalse(first.success());

        source.removeCostMs = 0;
        var retry = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertTrue(retry.success(), "retry after a PREPARE timeout must proceed, got " + retry.reason());
        assertTrue(dest.holds(ENTITY));
        assertFalse(source.holds(ENTITY));
        assertExactlyOneHolder("after the retry");
    }

    /** If the restore itself fails the entity is reported as orphaned, like a failed ABORT rollback. */
    @Test
    void prepareTimeoutWithFailedRestoreRecordsOrphan() throws Exception {
        source.removeCostMs = 150;
        source.rejectAdds = true;

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertTrue(migration.getOrphanedEntities().contains(ENTITY),
                   "a PREPARE timeout whose restore fails must record the entity as orphaned");
        assertEquals(1, metrics.getRollbackFailures());
        assertFalse(dest.holds(ENTITY));
    }

    /** A slow remove that was refused removed nothing: the entity stays at the source and nothing is restored. */
    @Test
    void slowRefusedRemoveLeavesEntityAtSourceWithoutRestore() throws Exception {
        source.removeCostMs = 150;
        source.rejectRemoves = true; // removeEntity returns false and keeps the entity

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertEquals("TIMEOUT", result.reason());
        assertTrue(source.holds(ENTITY), "the refused remove must leave the entity at the source");
        assertEquals(0, source.addCalls.get(), "nothing was removed, so no restore may be attempted");
        assertFalse(dest.holds(ENTITY));
        assertExactlyOneHolder("after a slow refused remove");
    }

    /**
     * COMMIT's add completed at the destination but took longer than the phase timeout. The destination
     * ack is the commit point, so the migration completes forward: the entity must not also be re-added
     * to the source.
     */
    @Test
    void commitTimeoutAfterCompletedAddLeavesExactlyOneHolder() throws Exception {
        dest.addCostMs = 150; // > 100ms phase timeout, but the add succeeds

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertExactlyOneHolder("after a COMMIT that completed at the destination but exceeded the phase timeout");
        assertTrue(result.success(), "a completed destination add commits the migration, got " + result.reason());
        assertTrue(dest.holds(ENTITY));
        assertFalse(source.holds(ENTITY));
        assertEquals(1, metrics.getSuccessfulMigrations());
        assertEquals(0, metrics.getAborts());
    }

    /** A slow COMMIT whose add was refused is a real abort: rollback to the source. */
    @Test
    void slowRejectedCommitRollsBackToSource() throws Exception {
        dest.addCostMs = 150;
        dest.rejectAdds = true;

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertEquals("COMMIT_TIMEOUT", result.reason());
        assertTrue(source.holds(ENTITY));
        assertFalse(dest.holds(ENTITY));
        assertExactlyOneHolder("after a refused slow COMMIT");
        assertEquals(1, metrics.getAborts());
    }

    /**
     * Luciferase-2yer2: totalTimeoutMs is checked in abort() only. Untimed work (snapshot, WAL) can push a
     * migration whose PREPARE and COMMIT each stay under the phase timeout past the total; once the
     * destination has acknowledged, failing the migration would mean undoing a committed add, so it
     * completes. This pins that documented behavior: 150ms snapshot + 90ms PREPARE + 90ms COMMIT = 330ms,
     * over the 300ms total.
     */
    @Test
    void totalTimeoutBoundsTheAbortPathOnlyNotACommittedMigration() throws Exception {
        source.snapshotCostMs = 150; // untimed: not covered by the phase timeout
        source.removeCostMs = 90;
        dest.addCostMs = 90;

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertTrue(result.success(), "a committed migration is not failed by totalTimeoutMs, got " + result.reason());
        assertEquals(330L, result.latencyMs(), "end-to-end latency spans the snapshot, PREPARE and COMMIT");
        assertTrue(dest.holds(ENTITY));
        assertFalse(source.holds(ENTITY));
    }

    /**
     * A refused COMMIT that arrives after the total timeout has already elapsed (here through untimed
     * snapshot work) must still return the entity to the source: the total-timeout guard in abort()
     * is a log line, never a reason to skip the restore.
     */
    @Test
    void refusedCommitAfterTotalTimeoutStillRestoresToSource() throws Exception {
        source.snapshotCostMs = 350; // > 300ms total timeout before COMMIT even starts
        dest.rejectAdds = true;

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertEquals("COMMIT_FAILED", result.reason());
        assertTrue(source.holds(ENTITY), "abort after the total timeout must still restore the entity");
        assertFalse(dest.holds(ENTITY));
        assertTrue(migration.getOrphanedEntities().isEmpty());
        assertEquals(0, metrics.getRollbackFailures());
    }

    /**
     * The unknown-outcome add (Luciferase-x42ck): the destination applies the add and then fails (here it
     * throws, standing in for a lost reply). commit() asks the destination whether it holds the entity;
     * it does, so the migration completes forward. The entity is in exactly one bubble, the destination.
     * Before, the catch-all aborted and re-added the entity to the source while the destination kept its
     * copy, which left it in both.
     */
    @Test
    void destinationAppliesAddThenFailsCompletesForwardWithOneCopy() throws Exception {
        dest.throwAfterAdd = true;

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertTrue(result.success(), "the add was applied, so the migration is a success: " + result.reason());
        assertTrue(dest.holds(ENTITY), "the destination applied the add");
        assertFalse(source.holds(ENTITY), "the entity must not be re-added to the source");
        assertEquals(0, source.addCalls.get(), "no rollback ran");
    }

    /**
     * The destination's add throws and the destination then fails when asked whether it holds the entity: nothing is
     * restored, because a second copy at the source is worse than a gap, and the migration fails with the
     * entity recorded orphaned for the operator.
     */
    @Test
    void destinationAddThrowsAndCannotBeCheckedRecordsOrphanAndRestoresNothing() throws Exception {
        dest.throwAfterAdd = true;
        dest.snapshotThrowsAfterRemoveAttempt = true;
        dest.removeEntity("arms-the-throw");

        var result = migration.migrate(ENTITY, source, dest).get(5, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertEquals("COMMIT_FAILED", result.reason());
        assertEquals(0, source.addCalls.get(), "an unknown outcome must not be rolled back blindly");
        assertTrue(migration.getOrphanedEntities().contains(ENTITY));
    }
}
