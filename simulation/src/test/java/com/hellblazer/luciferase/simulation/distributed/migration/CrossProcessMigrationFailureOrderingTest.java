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

import java.nio.file.Path;
import java.util.UUID;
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

        // the entity lock is free: the entity migrates back
        var back = await(migration.migrate(ENTITY, dest, source));
        assertTrue(back.success(), "the lock was released: " + back.reason());
        assertEquals(0, metrics.getConcurrentMigrations());
    }
}
