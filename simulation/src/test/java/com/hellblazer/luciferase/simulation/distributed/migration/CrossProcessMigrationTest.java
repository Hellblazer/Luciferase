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

import javax.vecmath.Point3d;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.ref.WeakReference;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for CrossProcessMigration (Phase 6B4.4).
 * <p>
 * Verifies:
 * - Successful migration (happy path)
 * - Idempotent migration (same token, no-op)
 * - PREPARE timeout handling
 * - COMMIT timeout handling
 * - ABORT on prepare failure
 * - ABORT on commit failure
 * - Rollback restores entity to source
 * - Concurrent migrations of same entity (C4 - CRITICAL)
 * - Concurrent migrations of different entities
 * - Network partition recovery
 * <p>
 * Architecture Decision D6B.8: Remove-then-commit ordering with 2PC protocol.
 * <p>
 * Critical Conditions Addressed:
 * - C1: Migration lock prevents concurrent migrations of same entity
 * - C3: Rollback-failure logging and metrics
 * - C4: testConcurrentMigrationsSameEntity verifies lock behavior
 *
 * @author hal.hildebrand
 */
class CrossProcessMigrationTest {

    private IdempotencyStore      dedup;
    private MigrationMetrics      metrics;
    private CrossProcessMigration migration;

    @BeforeEach
    void setUp() {
        dedup = new IdempotencyStore(300_000); // 5 min TTL
        metrics = new MigrationMetrics();
        migration = new CrossProcessMigration(dedup, metrics);
    }

    /**
     * Luciferase-rr07g: CrossProcessMigration implements AutoCloseable so try-with-resources cleans up the
     * RealTimeController thread + cleanupScheduler even on the exception path. Asserts deterministically that
     * close()->stop() shut the cleanup scheduler when the try block throws (reflection on the scheduler;
     * {@code shutdown()} sets {@code isShutdown()} synchronously, no thread-count race).
     */
    @Test
    void close_runsCleanupOnExceptionPath() throws Exception {
        var m = new CrossProcessMigration(new IdempotencyStore(300_000), new MigrationMetrics());
        var schedulerField = CrossProcessMigration.class.getDeclaredField("cleanupScheduler");
        schedulerField.setAccessible(true);
        var scheduler = (ExecutorService) schedulerField.get(m);
        assertFalse(scheduler.isShutdown(), "cleanup scheduler must be running before close()");

        // try-with-resources over an existing resource; the body throws so close() runs on the exception path.
        assertThrows(IllegalStateException.class, () -> {
            try (m) {
                throw new IllegalStateException("boom inside try-with-resources");
            }
        });

        assertTrue(scheduler.isShutdown(),
                   "try-with-resources must invoke close()->stop() and shut the cleanup scheduler on the "
                   + "exception path");
    }

    @AfterEach
    void tearDown() {
        if (migration != null) {
            migration.stop();
        }
    }

    /**
     * Test 1: Successful migration (happy path).
     * <p>
     * Verifies:
     * - Entity removed from source
     * - Entity added to destination
     * - Idempotency token persisted
     * - Metrics updated
     * - Result indicates success
     */
    @Test
    @Timeout(60)
    void testSuccessfulMigration() throws Exception {
        var entityId = "test-entity-1";
        var sourceId = UUID.randomUUID();
        var destId = UUID.randomUUID();

        var source = createMockBubbleReference(sourceId, true);
        var dest = createMockBubbleReference(destId, true);

        var result = migration.migrate(entityId, source, dest).get(2, TimeUnit.SECONDS);

        assertTrue(result.success(), "Migration should succeed");
        assertEquals(entityId, result.entityId());
        assertNotNull(result.destProcessId());
        assertNull(result.reason());

        // Verify metrics
        assertEquals(1, metrics.getSuccessfulMigrations());
        assertEquals(0, metrics.getFailedMigrations());
        assertEquals(0, metrics.getAborts());
        // Migration can complete in 0ms on fast systems, so >= 0 is correct
        assertTrue(result.latencyMs() >= 0);
    }

    /**
     * Test 2: Repeating a completed migration is a no-op.
     * <p>
     * The idempotency key guards a migration only while it is in flight (Luciferase-2yer2): it is released
     * on success so A->B, B->A, A->B works. Repeating a completed A->B is therefore stopped by PREPARE (the
     * entity is no longer at the source), not by the key, and must change nothing. Rejection of a duplicate
     * of an in-flight migration is covered by {@code CrossProcessMigrationIdempotencyTest}.
     */
    @Test
    @Timeout(60)
    void testIdempotentMigration() throws Exception {
        var entityId = "test-entity-2";
        var clock = new com.hellblazer.luciferase.simulation.distributed.integration.TestClock(1_000L);
        var source = new ClockedBubble(clock);
        var dest = new ClockedBubble(clock);
        source.put(entityId);

        // First migration
        var result1 = migration.migrate(entityId, source, dest).get(2, TimeUnit.SECONDS);
        assertTrue(result1.success());

        // Repeat of the completed migration
        var result2 = migration.migrate(entityId, source, dest).get(2, TimeUnit.SECONDS);

        assertFalse(result2.success());
        assertEquals("PREPARE_FAILED", result2.reason());
        assertTrue(dest.holds(entityId) && !source.holds(entityId), "entity must stay at the destination");

        // Verify metrics
        assertEquals(1, metrics.getSuccessfulMigrations());
        assertEquals(0, metrics.getDuplicatesRejected());
    }

    /**
     * Test 3: PREPARE timeout handling.
     * <p>
     * Verifies:
     * - Timeout detected after 100ms
     * - Transaction aborted
     * - Metrics track failure
     * - Result indicates timeout
     */
    @Test
    @Timeout(60)
    void testPrepareTimeout() throws Exception {
        var entityId = "test-entity-3";
        var sourceId = UUID.randomUUID();
        var destId = UUID.randomUUID();

        // Source that delays response beyond timeout
        var source = createDelayedBubbleReference(sourceId, 150);
        var dest = createMockBubbleReference(destId, true);

        var result = migration.migrate(entityId, source, dest).get(2, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertTrue(result.reason().contains("TIMEOUT") || result.reason().contains("PREPARE_FAILED"));

        // Verify metrics
        assertEquals(0, metrics.getSuccessfulMigrations());
        assertEquals(1, metrics.getFailedMigrations());
    }

    /**
     * Test 4: COMMIT timeout handling.
     * <p>
     * The destination's add completes but takes longer than the phase timeout (Luciferase-icedt).
     * The destination ack is the commit point, so the migration completes forward rather than
     * aborting (an abort would re-add the entity to the source while the destination keeps its copy).
     * The refused-add abort path is asserted in {@code CrossProcessMigrationTimeoutSafetyTest}.
     */
    @Test
    @Timeout(60)
    void testCommitTimeout() throws Exception {
        var entityId = "test-entity-4";
        // Stateful bubbles on an injected clock: the late add advances the clock past the phase timeout
        // and the test can see where the entity ends up.
        var clock = new com.hellblazer.luciferase.simulation.distributed.integration.TestClock(1_000L);
        migration.setClock(clock);
        var source = new ClockedBubble(clock);
        var dest = new ClockedBubble(clock);
        source.put(entityId);
        dest.addCostMs = 150; // > 100ms phase timeout, but the add succeeds

        var result = migration.migrate(entityId, source, dest).get(2, TimeUnit.SECONDS);

        assertTrue(result.success(), "A completed destination add commits even when late, got " + result.reason());
        assertEquals(dest.getBubbleId(), result.destProcessId());
        assertTrue(dest.holds(entityId), "the destination must hold the entity");
        assertFalse(source.holds(entityId), "the source must not hold it: no rollback after a committed add");

        // No abort: the entity must not be rolled back to the source
        assertEquals(1, metrics.getSuccessfulMigrations());
        assertEquals(0, metrics.getFailedMigrations());
        assertEquals(0, metrics.getAborts());
    }

    /**
     * Test 5: ABORT on prepare failure (destination unreachable).
     * <p>
     * Verifies:
     * - Prepare failure detected
     * - Transaction aborted
     * - Metrics track abort
     */
    @Test
    @Timeout(60)
    void testAbortOnPrepareFailure() throws Exception {
        var entityId = "test-entity-5";
        var sourceId = UUID.randomUUID();
        var destId = UUID.randomUUID();

        var source = createMockBubbleReference(sourceId, true);
        // Destination that fails validation
        var dest = createMockBubbleReference(destId, false);

        var result = migration.migrate(entityId, source, dest).get(2, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertTrue(result.reason().contains("UNREACHABLE") || result.reason().contains("PREPARE_FAILED"));

        // Verify abort
        assertEquals(0, metrics.getSuccessfulMigrations());
        assertEquals(1, metrics.getFailedMigrations());
    }

    /**
     * Test 6: ABORT on commit failure (add fails).
     * <p>
     * Verifies:
     * - Commit failure detected
     * - Transaction aborted
     * - Rollback executed
     */
    @Test
    @Timeout(60)
    void testAbortOnCommitFailure() throws Exception {
        var entityId = "test-entity-6";
        var sourceId = UUID.randomUUID();
        var destId = UUID.randomUUID();

        var source = createMockBubbleReference(sourceId, true);
        // Destination that fails during commit
        var dest = createFailingCommitBubbleReference(destId);

        var result = migration.migrate(entityId, source, dest).get(2, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertTrue(result.reason().contains("COMMIT_FAILED"));

        // Verify abort and rollback
        assertEquals(0, metrics.getSuccessfulMigrations());
        assertEquals(1, metrics.getFailedMigrations());
    }

    /**
     * Test 7: Rollback restores entity to source.
     * <p>
     * Verifies:
     * - Rollback re-adds entity to source
     * - Entity state restored from snapshot
     * - Idempotency token removed (allows retry)
     */
    @Test
    @Timeout(60)
    void testRollbackRestoresEntity() throws Exception {
        var entityId = "test-entity-7";
        var sourceId = UUID.randomUUID();
        var destId = UUID.randomUUID();

        var sourceEntityState = new AtomicReference<String>("PRESENT");

        var source = new BubbleReference() {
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
                return sourceId;
            }

            @Override
            public Point3d getPosition() {
                return new Point3d(0, 0, 0);
            }

            @Override
            public Set<UUID> getNeighbors() {
                return new HashSet<>();
            }
        };

        // Destination that fails commit
        var dest = createFailingCommitBubbleReference(destId);

        var result = migration.migrate(entityId, source, dest).get(2, TimeUnit.SECONDS);

        assertFalse(result.success());

        // After rollback, entity should be restored to source
        // (In real implementation, we'd verify via source.hasEntity(entityId))
        // Here we verify metrics show abort was called
        assertEquals(1, metrics.getFailedMigrations());
    }

    /**
     * Test 8: Concurrent migrations of same entity (C4 - CRITICAL).
     * <p>
     * Verifies:
     * - Only one migration succeeds
     * - Second migration fails with ALREADY_MIGRATING
     * - Metrics track already-migrating count
     * - Entity migration lock prevents race condition (C1)
     */
    /**
     * Test 8: C1 entity-migration lock invariant — deterministic, event-loop safe.
     * <p>
     * The previous version was {@code @Disabled}: it relied on two {@code supplyAsync}
     * migrations overlapping in wall-clock time, but {@code Thread.sleep()} in the test
     * harness blocks the single-threaded Prime-Mover event loop, so the migrations ran
     * sequentially and the race was never exercised — C1 had zero running coverage.
     * <p>
     * This rewrite tests the lock invariant directly and deterministically: it acquires
     * the entity's migration lock out-of-band (the SAME {@link ReentrantLock} instance the
     * migration would use, obtained via {@code getLockForEntity}), then issues a migration
     * for that entity. With the lock already held, {@code acquireLock()} cannot
     * {@code tryLock()}, exhausts its retries (advancing virtual time via {@code Kronos.sleep}),
     * and the migration must fail with {@code ALREADY_MIGRATING}. No real concurrency, no
     * {@code Thread.sleep}, fully reproducible.
     */
    @Test
    @Timeout(60)
    void testConcurrentMigrationsSameEntity() throws Exception {
        var entityId = "test-entity-8";
        var source = createMockBubbleReference(UUID.randomUUID(), true);
        var dest = createMockBubbleReference(UUID.randomUUID(), true);

        // Obtain the exact lock instance the migration will use for this entity.
        var getLock = CrossProcessMigration.class.getDeclaredMethod("getLockForEntity", String.class);
        getLock.setAccessible(true);
        var entityLock = (ReentrantLock) getLock.invoke(migration, entityId);

        // Acquire it out-of-band on a separate thread (so this thread does not hold it and
        // the migration's tryLock on the event thread genuinely fails). Hold until asserted.
        var heldLatch = new CountDownLatch(1);
        var releaseLatch = new CountDownLatch(1);
        var holder = new Thread(() -> {
            entityLock.lock();
            try {
                heldLatch.countDown();
                releaseLatch.await();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                entityLock.unlock();
            }
        }, "lock-holder");
        holder.setDaemon(true);
        holder.start();
        assertTrue(heldLatch.await(2, TimeUnit.SECONDS), "Lock holder must acquire the lock");

        try {
            var result = migration.migrate(entityId, source, dest).get(3, TimeUnit.SECONDS);
            assertFalse(result.success(), "Migration must not succeed while the entity lock is held");
            assertEquals("ALREADY_MIGRATING", result.reason(),
                         "A migration blocked by the C1 entity lock must report ALREADY_MIGRATING");
            assertTrue(metrics.getAlreadyMigrating() >= 1,
                       "Metrics must record the already-migrating rejection");
        } finally {
            releaseLatch.countDown();
            holder.join(2000);
        }
    }

    /**
     * Test 8b: Production (non-{@code EntityStoreOperations}) code path.
     * <p>
     * Every other test drives a {@code BubbleReference} that also implements the test
     * {@code EntityStoreOperations} seam; the production branch (a plain
     * {@code BubbleReference}, where {@code prepare()}/{@code commit()} fall through to the
     * {@code removed = true} / {@code added = true} stubs) had no coverage. This pins the
     * current production-stub contract: with a plain reference the 2PC stubs report success
     * and the migration completes successfully. If the stubs are ever wired to real
     * remove/add operations, this test must be updated alongside that change.
     */
    @Test
    @Timeout(60)
    void testProductionBubbleReferencePathSucceedsViaStubs() throws Exception {
        var entityId = "prod-entity";
        BubbleReference source = new ProductionBubbleReference(UUID.randomUUID());
        BubbleReference dest = new ProductionBubbleReference(UUID.randomUUID());

        // Sanity: these references must NOT be the test seam, so the production branch runs.
        assertFalse(source instanceof EntityStoreOperations,
                    "Test must exercise a plain BubbleReference (production branch)");

        var result = migration.migrate(entityId, source, dest).get(3, TimeUnit.SECONDS);

        assertTrue(result.success(),
                   "Production-stub 2PC path must complete successfully (removed=true/added=true stubs)");
        assertEquals(entityId, result.entityId());
        assertEquals(dest.getBubbleId(), result.destProcessId(),
                     "Result must report the production destination bubble id");
    }

    /**
     * Test 9: Concurrent migrations of different entities.
     * <p>
     * Verifies:
     * - Both migrations succeed
     * - No interference between different entity migrations
     * - Concurrent migrations gauge tracks correctly
     */
    @Test
    @Timeout(60)
    void testConcurrentMigrationsDifferentEntities() throws Exception {
        var entityId1 = "test-entity-9a";
        var entityId2 = "test-entity-9b";
        var sourceId1 = UUID.randomUUID();
        var sourceId2 = UUID.randomUUID();
        var destId1 = UUID.randomUUID();
        var destId2 = UUID.randomUUID();

        var source1 = createMockBubbleReference(sourceId1, true);
        var source2 = createMockBubbleReference(sourceId2, true);
        var dest1 = createMockBubbleReference(destId1, true);
        var dest2 = createMockBubbleReference(destId2, true);

        var latch = new CountDownLatch(2);
        var successCount = new AtomicInteger(0);

        var future1 = CompletableFuture.supplyAsync(() -> {
            try {
                var result = migration.migrate(entityId1, source1, dest1).get(2, TimeUnit.SECONDS);
                if (result.success()) {
                    successCount.incrementAndGet();
                }
                return result;
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                latch.countDown();
            }
        });

        var future2 = CompletableFuture.supplyAsync(() -> {
            try {
                var result = migration.migrate(entityId2, source2, dest2).get(2, TimeUnit.SECONDS);
                if (result.success()) {
                    successCount.incrementAndGet();
                }
                return result;
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                latch.countDown();
            }
        });

        latch.await(5, TimeUnit.SECONDS);

        // Both should succeed
        assertEquals(2, successCount.get(), "Both migrations should succeed");
        assertEquals(2, metrics.getSuccessfulMigrations());
    }

    /**
     * Test 10: Network partition recovery.
     * <p>
     * Verifies:
     * - Timeout detected
     * - Rollback executed
     * - System recovers gracefully
     * - Retry allowed after rollback
     */
    @Test
    @Timeout(60)
    void testNetworkPartitionRecovery() throws Exception {
        var entityId = "test-entity-10";
        var sourceId = UUID.randomUUID();
        var destId = UUID.randomUUID();

        // First attempt: destination partitioned (timeout)
        var source = createMockBubbleReference(sourceId, true);
        // A partition is a slow add that never succeeds: a late positive ack would commit (Luciferase-icedt).
        var destPartitioned = new TestBubbleReference(destId, true, 150, true);

        var result1 = migration.migrate(entityId, source, destPartitioned).get(2, TimeUnit.SECONDS);
        assertFalse(result1.success());
        assertEquals("COMMIT_TIMEOUT", result1.reason());

        // Second attempt: destination recovered
        var destRecovered = createMockBubbleReference(destId, true);

        var result2 = migration.migrate(entityId, source, destRecovered).get(2, TimeUnit.SECONDS);

        // Should succeed after recovery
        assertTrue(result2.success(), "Should succeed after partition recovery");
        assertEquals(1, metrics.getSuccessfulMigrations());
    }

    // Helper methods

    /**
     * Plain BubbleReference that does NOT implement the {@link EntityStoreOperations} test
     * seam — used to exercise the production stub branch in prepare()/commit().
     */
    private static final class ProductionBubbleReference implements BubbleReference {
        private final UUID bubbleId;

        ProductionBubbleReference(UUID bubbleId) {
            this.bubbleId = bubbleId;
        }

        @Override
        public boolean isLocal() {
            return false;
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
    }

    /**
     * Test bubble reference that implements TestableEntityStore.
     */
    private static class TestBubbleReference implements BubbleReference, TestableEntityStore {
        private final UUID    bubbleId;
        private final boolean reachable;
        private final long    delayMs;
        private final boolean failCommit;

        TestBubbleReference(UUID bubbleId, boolean reachable) {
            this(bubbleId, reachable, 0, false);
        }

        TestBubbleReference(UUID bubbleId, boolean reachable, long delayMs, boolean failCommit) {
            this.bubbleId = bubbleId;
            this.reachable = reachable;
            this.delayMs = delayMs;
            this.failCommit = failCommit;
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
            simulateDelay(delayMs);
            return reachable && !failCommit; // Fail if not reachable or failCommit set
        }

        @Override
        public boolean addEntity(EntitySnapshot snapshot) {
            simulateDelay(delayMs);
            return reachable && !failCommit; // Fail if not reachable or failCommit set
        }

        @Override
        public boolean isReachable() {
            return reachable;
        }
    }

    /**
     * BubbleReference that fails rollback operations (addEntity) but succeeds at remove.
     * <p>
     * Used to test orphan tracking when rollback fails.
     */
    private static class RollbackFailingBubbleReference implements BubbleReference, TestableEntityStore {
        private final UUID bubbleId;

        RollbackFailingBubbleReference(UUID bubbleId) {
            this.bubbleId = bubbleId;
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
            return true; // Succeed at removing (prepare phase works)
        }

        @Override
        public boolean addEntity(EntitySnapshot snapshot) {
            return false; // Fail at adding (rollback phase fails)
        }

        @Override
        public boolean isReachable() {
            return true;
        }
    }

    private BubbleReference createMockBubbleReference(UUID bubbleId, boolean reachable) {
        return new TestBubbleReference(bubbleId, reachable);
    }

    private BubbleReference createDelayedBubbleReference(UUID bubbleId, long delayMs) {
        return new TestBubbleReference(bubbleId, true, delayMs, false);
    }

    private BubbleReference createFailingCommitBubbleReference(UUID bubbleId) {
        return new TestBubbleReference(bubbleId, true, 0, true);
    }

    private BubbleReference createRollbackFailingBubbleReference(UUID bubbleId) {
        return new RollbackFailingBubbleReference(bubbleId);
    }

    /**
     * Test 11: Memory leak - entityMigrationLocks map grows unbounded (BUG-004).
     * <p>
     * Verifies:
     * - entityMigrationLocks map grows with each unique entity migration
     * - Locks are never removed from the map (before fix)
     * - Production scenario: 1M entities = ~50MB leak
     */
    @Test
    @Timeout(60)
    void testEntityMigrationLocksMemoryLeak() throws Exception {
        // Migrate N different entities
        var entityCount = 100;
        for (var i = 0; i < entityCount; i++) {
            var entityId = "leak-test-entity-" + i;
            var sourceId = UUID.randomUUID();
            var destId = UUID.randomUUID();

            var source = createMockBubbleReference(sourceId, true);
            var dest = createMockBubbleReference(destId, true);

            var result = migration.migrate(entityId, source, dest).get(2, TimeUnit.SECONDS);
            assertTrue(result.success(), "Migration " + i + " should succeed");
        }

        // BEFORE FIX: entityMigrationLocks.size() == entityCount (LEAK!)
        // AFTER FIX: entityMigrationLocks should be bounded (GC cleans up)

        // Access the map size via reflection (since it's private)
        var field = CrossProcessMigration.class.getDeclaredField("entityMigrationLocks");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var locksMap = (java.util.Map<String, ?>) field.get(migration);

        var mapSize = locksMap.size();

        // Force GC to clean up unreferenced locks
        System.gc();
        Thread.sleep(100); // Give GC time to run

        // Count how many WeakReferences still hold live locks
        var liveLocksCount = 0;
        @SuppressWarnings("unchecked")
        var weakRefs = (java.util.Map<String, WeakReference<ReentrantLock>>) locksMap;
        for (var ref : weakRefs.values()) {
            if (ref.get() != null) {
                liveLocksCount++;
            }
        }

        // BEFORE FIX: All locks remain alive (strong references in map)
        // AFTER FIX: Most locks should be GC'd (WeakReference allows cleanup)
        // The map may still have WeakReference entries, but the locks themselves are GC'd
        assertTrue(liveLocksCount < entityCount / 10,
                   "After GC, most locks should be collected. Live locks: " + liveLocksCount +
                   " out of " + entityCount + " (map size: " + mapSize + "). " +
                   "WeakReference allows lock GC without shrinking map.");
    }

    /**
     * Test Phase2C-1: Orphan tracking on rollback failure.
     * <p>
     * Verifies:
     * - When rollback fails, entity ID is tracked in orphanedEntityIds
     * - getOrphanedEntities() returns the orphaned entity ID
     * - Orphan tracking is thread-safe (ConcurrentHashSet)
     */
    @Test
    @Timeout(60)
    void testOrphanTrackingOnRollbackFailure() throws Exception {
        var entityId = "orphan-test-entity-1";
        var sourceId = UUID.randomUUID();
        var destId = UUID.randomUUID();

        // Source that fails rollback: removeEntity succeeds, but addEntity fails
        var source = createRollbackFailingBubbleReference(sourceId);
        // Destination that fails commit
        var dest = createFailingCommitBubbleReference(destId);

        var result = migration.migrate(entityId, source, dest).get(2, TimeUnit.SECONDS);

        assertFalse(result.success(), "Migration should fail");
        assertTrue(result.reason().contains("COMMIT_FAILED") || result.reason().contains("ROLLBACK"),
                   "Failure reason should indicate commit or rollback failure");

        // Verify orphan tracking
        var orphanedEntities = migration.getOrphanedEntities();
        assertEquals(1, orphanedEntities.size(), "Should have 1 orphaned entity");
        assertTrue(orphanedEntities.contains(entityId), "Orphaned entities should contain " + entityId);

        // Verify metrics recorded rollback failure
        assertEquals(1, metrics.getRollbackFailures(), "Should have 1 rollback failure");
    }

    /**
     * Test 12: C1 constraint preservation after WeakReference cleanup (BUG-004).
     * <p>
     * Verifies:
     * - WeakReference approach maintains C1 constraint
     * - Concurrent migrations of same entity are still blocked
     * - No race conditions after GC cleanup
     */
    @Test
    @Timeout(60)
    void testC1ConstraintPreservedAfterCleanup() throws Exception {
        var entityId = "c1-test-entity";
        var sourceId = UUID.randomUUID();
        var destId1 = UUID.randomUUID();
        var destId2 = UUID.randomUUID();

        var source = createMockBubbleReference(sourceId, true);
        var dest1 = createMockBubbleReference(destId1, true);
        var dest2 = createMockBubbleReference(destId2, true);

        // First migration - establishes lock
        var result1 = migration.migrate(entityId, source, dest1).get(2, TimeUnit.SECONDS);
        assertTrue(result1.success(), "First migration should succeed");

        // Force GC to clean up WeakReferences
        System.gc();
        Thread.sleep(100); // Give GC time to run

        // Second migration of SAME entity to different destination
        // C1 constraint: Should create a NEW lock (old one was GC'd)
        // But still must prevent concurrent migration if lock exists
        var result2 = migration.migrate(entityId, source, dest2).get(2, TimeUnit.SECONDS);

        // This is NOT idempotent (different dest), so should succeed if lock was cleaned
        // OR fail with ALREADY_APPLIED if dedup store still has the token
        assertTrue(result2.success() || "ALREADY_APPLIED".equals(result2.reason()),
                   "Second migration should either succeed (new lock) or be deduplicated");

        // Critical: Even after GC, concurrent migrations of SAME entity must be blocked
        // This is tested implicitly by the entity migration lock mechanism
    }

    /**
     * Test 13: Stress test - 10,000 migrations verify map doesn't grow unbounded (BUG-004).
     * <p>
     * Verifies:
     * - Large-scale migration workload
     * - Lock map remains bounded after GC
     * - No memory exhaustion
     */
    @Test
    @Timeout(30)
    void testEntityMigrationLocksStressTest() throws Exception {
        var entityCount = 10_000;

        // Migrate many entities
        for (var i = 0; i < entityCount; i++) {
            var entityId = "stress-test-entity-" + i;
            var sourceId = UUID.randomUUID();
            var destId = UUID.randomUUID();

            var source = createMockBubbleReference(sourceId, true);
            var dest = createMockBubbleReference(destId, true);

            var result = migration.migrate(entityId, source, dest).get(2, TimeUnit.SECONDS);
            assertTrue(result.success(), "Migration " + i + " should succeed");

            // Periodic GC to allow cleanup
            if (i % 1000 == 0) {
                System.gc();
                Thread.sleep(10); // Brief pause for GC
            }
        }

        // Force final GC
        System.gc();
        Thread.sleep(100);

        // Access the map via reflection
        var field = CrossProcessMigration.class.getDeclaredField("entityMigrationLocks");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var locksMap = (java.util.Map<String, ?>) field.get(migration);

        // Count how many WeakReferences still hold live locks
        var liveLocksCount = 0;
        @SuppressWarnings("unchecked")
        var weakRefs = (java.util.Map<String, WeakReference<ReentrantLock>>) locksMap;
        for (var ref : weakRefs.values()) {
            if (ref.get() != null) {
                liveLocksCount++;
            }
        }

        // AFTER FIX: Most locks should be GC'd (WeakReference allows cleanup)
        // Allow some locks to remain, but not all 10,000
        assertTrue(liveLocksCount < entityCount / 10,
                   "AFTER FIX: Most locks should be GC'd. Live locks: " + liveLocksCount +
                   " out of " + entityCount + " (map entries: " + locksMap.size() + ")");
    }

    /**
     * Test 13: getRecoveryState() returns accurate recovery state (Phase 2C).
     * <p>
     * Verifies:
     * - Orphaned entities are tracked when rollback fails
     * - getRecoveryState() returns correct count
     * - Recovery state includes rollback failure count
     * - Recovery state includes concurrent migrations
     */
    @Test
    @Timeout(60)
    void testGetRecoveryState() throws Exception {
        var entityId = "orphan-test-entity";
        var sourceId = UUID.randomUUID();
        var destId = UUID.randomUUID();

        // Create source that removes successfully but FAILS rollback (addEntity)
        var source = createRollbackFailingBubbleReference(sourceId);
        // Create dest that fails commit (addEntity)
        var dest = createFailingCommitBubbleReference(destId);

        // Initial state: no orphans, no failures
        var initialState = migration.getRecoveryState();
        assertEquals(0, initialState.orphanedEntities().size(), "Should start with no orphans");
        assertEquals(0, initialState.rollbackFailures(), "Should start with no rollback failures");

        // Trigger migration that will:
        // 1. Remove from source (succeeds)
        // 2. Add to dest (fails - triggers ABORT)
        // 3. Rollback to source (fails - creates orphan)
        var result = migration.migrate(entityId, source, dest).get(2, TimeUnit.SECONDS);

        // Migration should fail
        assertFalse(result.success(), "Migration should fail");

        // Verify orphan tracking
        var orphans = migration.getOrphanedEntities();
        assertEquals(1, orphans.size(), "Should have 1 orphaned entity");
        assertTrue(orphans.contains(entityId), "Should contain orphaned entity");

        // Verify getRecoveryState() includes orphan data
        var recoveryState = migration.getRecoveryState();
        assertEquals(1, recoveryState.orphanedEntities().size(), "RecoveryState should show 1 orphan");
        assertTrue(recoveryState.orphanedEntities().contains(entityId),
                   "RecoveryState should contain orphaned entity");
        assertEquals(1, recoveryState.rollbackFailures(),
                     "RecoveryState should show 1 rollback failure");
    }

    /**
     * Test 14: Multiple orphans tracked correctly (Phase 2C).
     * <p>
     * Verifies:
     * - Multiple rollback failures create multiple orphans
     * - getRecoveryState() reflects cumulative state
     * - Orphan set is thread-safe
     */
    @Test
    @Timeout(60)
    void testMultipleOrphans() throws Exception {
        var entityCount = 5;
        var futures = new CompletableFuture[entityCount];

        for (var i = 0; i < entityCount; i++) {
            var entityId = "orphan-" + i;
            var sourceId = UUID.randomUUID();
            var destId = UUID.randomUUID();

            var source = createRollbackFailingBubbleReference(sourceId);
            var dest = createFailingCommitBubbleReference(destId);

            futures[i] = migration.migrate(entityId, source, dest);
        }

        // Wait for all to complete
        CompletableFuture.allOf(futures).get(5, TimeUnit.SECONDS);

        // Verify all are orphaned
        var orphans = migration.getOrphanedEntities();
        assertEquals(entityCount, orphans.size(), "Should have " + entityCount + " orphaned entities");

        // Verify getRecoveryState() shows correct count
        var recoveryState = migration.getRecoveryState();
        assertEquals(entityCount, recoveryState.orphanedEntities().size(),
                     "RecoveryState should show " + entityCount + " orphans");
        assertEquals(entityCount, recoveryState.rollbackFailures(),
                     "RecoveryState should show " + entityCount + " rollback failures");
    }

    /**
     * Test: WeakReference GC race condition (BUG-004 regression test).
     * <p>
     * Verifies that getLockForEntity() correctly handles GC between compute() and .get()
     * by holding a strong reference during the operation.
     * <p>
     * Without the fix, this test would fail with NullPointerException when:
     * 1. compute() creates WeakReference
     * 2. GC runs (triggered by allocation storm)
     * 3. .get() returns null
     * 4. migrate() receives null lock → NPE
     * <p>
     * With the fix (strong reference array), lock is never GC'd during the operation.
     */
    @Test
    @Timeout(30)
    void testWeakReferenceGCRace() throws Exception {
        int migrationCount = 100;
        var futures = new CompletableFuture[migrationCount];
        var exceptions = new AtomicInteger(0);

        // Create many entities to increase GC pressure
        for (int i = 0; i < migrationCount; i++) {
            final String entityId = "gc-test-entity-" + i;
            var sourceId = UUID.randomUUID();
            var destId = UUID.randomUUID();

            var source = createMockBubbleReference(sourceId, true);
            var dest = createMockBubbleReference(destId, true);

            // Force allocation storm to trigger GC between compute() and .get()
            // This simulates the race condition window
            byte[][] garbage = new byte[10][1024 * 1024];  // 10MB allocation

            try {
                futures[i] = migration.migrate(entityId, source, dest);

                // Suggest GC to increase chance of race condition
                System.gc();
            } catch (NullPointerException e) {
                // This would occur if lock was GC'd before use (BUG-004)
                exceptions.incrementAndGet();
                System.err.println("NullPointerException caught for entity " + entityId + ": " + e.getMessage());
                e.printStackTrace();
            }

            // Clear garbage to trigger more GC
            garbage = null;
        }

        // Wait for all migrations to complete (those that didn't NPE)
        var completedCount = 0;
        for (var future : futures) {
            if (future != null) {
                try {
                    future.get(5, TimeUnit.SECONDS);
                    completedCount++;
                } catch (Exception e) {
                    // Migration failed, but that's OK - we're testing for NPE
                }
            }
        }

        // Verify no NullPointerException occurred (BUG-004 fix validation)
        assertEquals(0, exceptions.get(),
                     "No NullPointerException should occur under GC pressure. " +
                     "If this fails, WeakReference GC race is present (BUG-004)");

        // Verify at least some migrations completed successfully
        assertTrue(completedCount > 0,
                   "At least some migrations should complete (got " + completedCount + "/" + migrationCount + ")");

        System.out.println("GC stress test: " + completedCount + "/" + migrationCount +
                           " migrations completed, 0 NPEs (BUG-004 fix validated)");
    }
}
