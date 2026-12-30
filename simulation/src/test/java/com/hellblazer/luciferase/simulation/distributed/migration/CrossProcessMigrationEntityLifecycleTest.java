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

import com.hellblazer.luciferase.common.time.TestClock;
import javax.vecmath.Point3d;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test suite for entity lifecycle tracking in CrossProcessMigration (Luciferase-77tn).
 * <p>
 * Verifies that:
 * - All entities are tracked with strong references
 * - Cleanup occurs on future completion (success or failure)
 * - No memory leaks after 1000 migrations
 * - Periodic cleanup handles orphaned entities
 * - getActiveEntityCount() accurately reflects lifecycle state
 *
 * @author hal.hildebrand
 */
class CrossProcessMigrationEntityLifecycleTest {

    private CrossProcessMigration migration;
    private IdempotencyStore      dedup;
    private MigrationMetrics      metrics;
    private BubbleReference       source;
    private BubbleReference       dest;

    @BeforeEach
    void setUp() {
        dedup = new IdempotencyStore(300_000); // 5 min TTL
        metrics = new MigrationMetrics();
        migration = new CrossProcessMigration(dedup, metrics);
        migration.setClock(new TestClock(1_000L));  // stands still: no stall can time a phase out

        source = createMockBubbleReference(UUID.randomUUID(), true);
        dest = createMockBubbleReference(UUID.randomUUID(), true);
    }

    private BubbleReference createMockBubbleReference(UUID bubbleId, boolean reachable) {
        return new TestBubbleReference(bubbleId, reachable);
    }

    @AfterEach
    void tearDown() {
        if (migration != null) {
            migration.stop();
        }
    }

    /**
     * Test: Entities tracked during migration, cleaned up on success.
     */
    @Test
    void testEntityTrackedAndCleanedOnSuccess() throws Exception {
        var entityId = "entity1";
        var clock = new TestClock(1_000L);
        var from = new ClockedBubble(clock);
        var to = new ClockedBubble(clock);
        from.put(entityId);
        var held = new HeldAdd(to);

        var future = migration.migrate(entityId, from, to);

        held.awaitArrival();
        assertEquals(1, migration.getActiveEntityCount(), "the migration is tracked while it runs");
        held.release();

        var result = future.get(60, TimeUnit.SECONDS);
        assertTrue(result.success(), "Migration should succeed");
        awaitIdle();
        assertFalse(from.holds(entityId), "the entity left the source");
        assertTrue(to.holds(entityId), "the entity arrived");
        assertEquals(1, metrics.getSuccessfulMigrations());
        assertEquals(0, metrics.getFailedMigrations());
    }

    /**
     * Test: Entities cleaned up on failure.
     */
    @Test
    void testEntityCleanedOnFailure() throws Exception {
        var entityId = "entity2";
        var clock = new TestClock(1_000L);
        var from = new ClockedBubble(clock);
        var to = new ClockedBubble(clock);
        from.put(entityId);
        to.rejectAdds = true;   // the destination refuses, after the source has given the entity up
        var held = new HeldAdd(to);

        var future = migration.migrate(entityId, from, to);

        held.awaitArrival();
        assertEquals(1, migration.getActiveEntityCount(), "the migration is tracked while it runs");
        assertFalse(from.holds(entityId), "the entity is out of the source while the destination is asked");
        held.release();

        var result = future.get(60, TimeUnit.SECONDS);
        assertFalse(result.success(), "Migration should fail (destination refused the entity)");
        awaitIdle();
        assertTrue(from.holds(entityId), "the entity is back at the source");
        assertFalse(to.holds(entityId), "the destination does not hold it");
        assertEquals(0, metrics.getSuccessfulMigrations());
        assertEquals(1, metrics.getFailedMigrations());
    }

    /**
     * Test: No memory leaks after 1000 migrations.
     */
    @Test
    @Timeout(60)
    void testNoLeaksAfter1000Migrations() throws Exception {
        var entityCount = 1000;
        var futures = new ArrayList<CompletableFuture<MigrationResult>>(entityCount);

        // Run 1000 migrations (TestBubbleReference handles entity storage automatically)
        for (int i = 0; i < entityCount; i++) {
            var entityId = "entity" + i;
            var future = migration.migrate(entityId, source, dest);
            futures.add(future);
        }

        // Wait for all to complete
        for (var future : futures) {
            future.get(60, TimeUnit.SECONDS);
        }

        // Allow cleanup to complete
        awaitIdle();

        // All entities should be cleaned up
        assertEquals(0, migration.getActiveEntityCount(),
                    "No entities should be active after all migrations complete (no memory leak)");

        // Verify metrics show successful migrations
        assertTrue(metrics.getSuccessfulMigrations() > 0, "Some migrations should have succeeded");
    }

    /**
     * Test: Concurrent migrations tracked independently.
     */
    @Test
    void testConcurrentMigrationsTrackedIndependently() throws Exception {
        // Start 10 concurrent migrations (TestBubbleReference handles entity storage)
        var futures = new ArrayList<CompletableFuture<MigrationResult>>(10);
        for (int i = 0; i < 10; i++) {
            var entityId = "entity" + i;
            var future = migration.migrate(entityId, source, dest);
            futures.add(future);
        }

        // Wait for all to complete
        for (var future : futures) {
            future.get(60, TimeUnit.SECONDS);
        }

        // All should be cleaned up
        awaitIdle();
        assertEquals(0, migration.getActiveEntityCount(),
                    "All entities should be cleaned up after concurrent migrations");
    }

    /**
     * Test: getActiveEntityCount() reflects current state accurately.
     */
    @Test
    void testGetActiveEntityCountAccuracy() throws Exception {
        assertEquals(0, migration.getActiveEntityCount(), "Initially no entities");

        // a source that holds the migration in its PREPARE step
        var removing = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var held = new TestBubbleReference(UUID.randomUUID(), true) {
            @Override
            public boolean removeEntity(String entityId) {
                removing.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.removeEntity(entityId);
            }
        };

        var future = migration.migrate("entity1", held, dest);
        assertTrue(removing.await(60, TimeUnit.SECONDS), "the migration reached the source");
        assertEquals(1, migration.getActiveEntityCount(), "one migration is under way");
        release.countDown();
        future.get(60, TimeUnit.SECONDS);

        awaitIdle();
    }

    /**
     * Test: Cleanup future chain handles exceptions gracefully.
     */
    @Test
    void testCleanupHandlesExceptions() throws Exception {
        // Simulate exceptional completion by making destination unreachable
        dest = createMockBubbleReference(UUID.randomUUID(), false);

        var entityId = "entity1";
        var future = migration.migrate(entityId, source, dest);
        future.get(60, TimeUnit.SECONDS);

        // Cleanup should still occur despite failure
        awaitIdle();
        assertEquals(0, migration.getActiveEntityCount(),
                    "Entity should be cleaned up even after exceptional completion");
    }

    /**
     * Test: A repeated migration doesn't leak (entity cleaned up when the repeat fails). The idempotency
     * key is released on success (Luciferase-2yer2), so the repeat is stopped by PREPARE, not the key.
     */
    @Test
    void testDuplicateMigrationCleansUp() throws Exception {
        var entityId = "entity1";
        var clock = new com.hellblazer.luciferase.common.time.TestClock(1_000L);
        var trackedSource = new ClockedBubble(clock);
        var trackedDest = new ClockedBubble(clock);
        trackedSource.put(entityId);

        // First migration
        var future1 = migration.migrate(entityId, trackedSource, trackedDest);
        var result1 = future1.get(60, TimeUnit.SECONDS);
        assertTrue(result1.success(), "First migration should succeed");

        awaitIdle();
        assertEquals(0, migration.getActiveEntityCount(), "First migration cleaned up");

        // Second migration of the same triple: the entity is already at the destination
        var future2 = migration.migrate(entityId, trackedSource, trackedDest);
        var result2 = future2.get(60, TimeUnit.SECONDS);
        assertFalse(result2.success(), "Repeated migration should fail");
        assertEquals("PREPARE_FAILED", result2.reason(), "Entity is no longer at the source");

        // Cleanup should still occur
        awaitIdle();
        assertEquals(0, migration.getActiveEntityCount(),
                    "Repeated migration should also be cleaned up");
    }

    /**
     * Test: Concurrent migration of same entity cleans up both attempts.
     */
    @Test
    void testConcurrentSameEntityCleansUpBoth() throws Exception {
        var entityId = "entity1";

        // Start two migrations of same entity concurrently
        var clock = new com.hellblazer.luciferase.common.time.TestClock(1_000L);
        var trackedSource = new ClockedBubble(clock);
        var trackedDest = new ClockedBubble(clock);
        trackedSource.put(entityId);
        var future1 = migration.migrate(entityId, trackedSource, trackedDest);
        var future2 = migration.migrate(entityId, trackedSource, trackedDest);

        // One should succeed, the other fails (the entity can only leave the source once)
        var result1 = future1.get(60, TimeUnit.SECONDS);
        var result2 = future2.get(60, TimeUnit.SECONDS);

        // Exactly one should succeed
        var successCount = (result1.success() ? 1 : 0) + (result2.success() ? 1 : 0);
        assertEquals(1, successCount, "Exactly one migration should succeed");

        // Both should be cleaned up
        awaitIdle();
        assertEquals(0, migration.getActiveEntityCount(),
                    "Both concurrent attempts should be cleaned up");
    }

    /** The clean-up can run after the future completes: wait for it, with a hang guard. */
    private void awaitIdle() throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (migration.getActiveEntityCount() != 0) {
            assertTrue(System.nanoTime() < deadline,
                       migration.getActiveEntityCount() + " migrations are still active");
            Thread.sleep(5);
        }
    }

    // ===== Luciferase-7wzml.41 tests =====

    /**
     * Luciferase-7wzml.41: Orphan cleanup must complete resultFuture so blocked callers unblock.
     * <p>
     * Scenario: an entity is stuck in activeEntities with a phaseStartTime >5 min ago (simulates
     * a programming-error orphan). When triggerOrphanCleanupForTesting() fires:
     * - The returned future must be done (isDone() == true).
     * - future.get(timeout) must return immediately (not hang).
     * - The result must be a failure with reason "ORPHANED_CLEANUP".
     * - The entity must be removed from activeEntities.
     */
    @Test
    void testOrphanCleanupCompletesFuturePromptly() throws Exception {
        var testClock = new TestClock(1_000L);
        migration.setClock(testClock);

        var entityId = "orphan-entity";
        var future = new CompletableFuture<MigrationResult>();

        // Build a minimal entity; supply a no-op lock (already unlocked) and a clock
        // that returns the current testClock time.
        var lock = new ReentrantLock();
        var entity = new CrossProcessMigration.CrossProcessMigrationEntity(
            entityId,
            source, dest,
            future,
            lock,
            testClock::currentTimeMillis,
            () -> {}, // incrementConcurrent
            () -> {}, // decrementConcurrent
            token -> {}, // checkAndStoreMigration
            () -> {}, // recordDuplicateRejection
            reason -> {}, // recordFailure
            latency -> {}, // recordSuccess
            () -> {}, // recordAlreadyMigrating
            () -> {}, // recordRollbackFailure
            reason -> {}, // recordAbort
            dedup,
            id -> {}, // recordOrphanedEntity
            MigrationConfig.defaults(),
            state -> {}, // walRecordPrepare
            txnId -> {}, // walRecordCommit
            txnId -> {}, // walRecordAbort
            (txnId, reason) -> {}, // walRecordOrphaned
            pending -> {}, // recordUnresolvedWal
            id -> true // walClearFor
        );

        // Back-date phaseStartTime to 6 minutes ago (well past the 5-min orphan threshold).
        long sixMinutesAgoMs = testClock.currentTimeMillis() - (6 * 60 * 1000);
        entity.phaseStartTime = sixMinutesAgoMs;

        // Inject the stuck entity directly (simulates the "orphan" bug scenario).
        migration.injectActiveEntityForTesting(entityId, entity);
        assertFalse(future.isDone(), "Future must be incomplete before cleanup");

        // Trigger cleanup — must complete the future before returning.
        migration.triggerOrphanCleanupForTesting();

        // Future must be done immediately (no blocking).
        assertTrue(future.isDone(), "Orphan cleanup must complete the resultFuture");

        // Bounded get — if this hangs the fix regressed (fail fast, not hang the suite).
        var result = future.get(60, TimeUnit.SECONDS);
        assertNotNull(result, "Result must not be null");
        assertFalse(result.success(), "Orphaned entity result must be a failure");
        assertEquals("ORPHANED_CLEANUP", result.reason(),
                     "Failure reason must be ORPHANED_CLEANUP");

        // Entity must be removed from active tracking.
        assertEquals(0, migration.getActiveEntityCount(),
                     "Orphaned entity must be removed from activeEntities after cleanup");
    }

    /**
     * Luciferase-7wzml.41: phaseStartTime must be declared volatile.
     * Verifies the field annotation via reflection so a refactor that drops volatile is caught.
     */
    @Test
    void testPhaseStartTimeIsVolatile() throws Exception {
        var field = CrossProcessMigration.CrossProcessMigrationEntity.class
                        .getDeclaredField("phaseStartTime");
        int modifiers = field.getModifiers();
        assertTrue(java.lang.reflect.Modifier.isVolatile(modifiers),
                   "CrossProcessMigrationEntity.phaseStartTime must be volatile for cross-thread visibility");
    }

    // ===== Helper Classes =====

    /** Holds a migration inside the destination's addEntity until released. */
    private static final class HeldAdd {
        private final java.util.concurrent.CountDownLatch arrived  = new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.CountDownLatch released = new java.util.concurrent.CountDownLatch(1);

        HeldAdd(ClockedBubble destination) {
            destination.beforeAdd = () -> {
                arrived.countDown();
                try {
                    released.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
        }

        void awaitArrival() throws InterruptedException {
            assertTrue(arrived.await(60, TimeUnit.SECONDS), "the migration reached the destination");
        }

        void release() {
            released.countDown();
        }
    }

    /**
     * Test bubble reference that implements TestableEntityStore.
     */
    private static class TestBubbleReference implements BubbleReference, TestableEntityStore {
        private final UUID    bubbleId;
        private final boolean reachable;

        TestBubbleReference(UUID bubbleId, boolean reachable) {
            this.bubbleId = bubbleId;
            this.reachable = reachable;
        }

        @Override
        public boolean isLocal() {
            return true;
        }

        @Override
        public LocalBubbleReference asLocal() {
            return null;
        }

        @Override
        public RemoteBubbleProxy asRemote() {
            throw new IllegalStateException("Not remote");
        }

        @Override
        public UUID getBubbleId() {
            return bubbleId;
        }

        @Override
        public Point3d getPosition() {
            return new Point3d(0, 0, 0);
        }

        @Override
        public Set<UUID> getNeighbors() {
            return new HashSet<>();
        }

        @Override
        public boolean removeEntity(String entityId) {
            return reachable;
        }

        @Override
        public boolean addEntity(EntitySnapshot snapshot) {
            return reachable;
        }

        @Override
        public boolean isReachable() {
            return reachable;
        }
    }
}
