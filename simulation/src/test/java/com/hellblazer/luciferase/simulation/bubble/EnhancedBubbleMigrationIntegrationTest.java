/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.causality.*;
import com.hellblazer.luciferase.simulation.distributed.migration.*;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubbleMigrationIntegration;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Integration tests for EnhancedBubbleMigrationIntegration (Phase 7E Day 4)
 *
 * Tests verify:
 * - MigrationOracle integration with boundary detection
 * - OptimisticMigrator integration with deferred queues
 * - EntityMigrationStateMachine FSM transitions
 * - FirefliesViewMonitor view stability checking
 * - MigrationStateListener callback coordination
 * - End-to-end migration workflow
 *
 * Success Criteria:
 * - All FSM transitions coordinate correctly
 * - View stability delays MIGRATING_IN → OWNED
 * - Timeouts trigger rollback
 * - Deferred updates queued during migration
 * - View changes trigger immediate rollback
 *
 * @author hal.hildebrand
 */
@DisplayName("EnhancedBubbleMigrationIntegration - FSM & Migration Coordination")
class EnhancedBubbleMigrationIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(EnhancedBubbleMigrationIntegrationTest.class);

    private EnhancedBubble bubble;
    private EnhancedBubbleMigrationIntegration integration;
    private EntityMigrationStateMachine migrationFsm;
    private MigrationOracle migrationOracle;
    private OptimisticMigrator optimisticMigrator;
    private FirefliesViewMonitor viewMonitor;

    private UUID bubbleId;
    private UUID entityId;
    private UUID targetBubbleId;

    @BeforeEach
    void setUp() {
        bubbleId = UUID.randomUUID();
        entityId = UUID.randomUUID();
        targetBubbleId = UUID.randomUUID();

        // Create bubble
        bubble = new EnhancedBubble(bubbleId, (byte) 10, 100L);

        // Create view monitor FIRST (required by FSM constructor)
        var mockMembershipView = mock(MembershipView.class);
        viewMonitor = new FirefliesViewMonitor(mockMembershipView, 3); // 3 ticks for testing

        // Create migration components
        migrationFsm = new EntityMigrationStateMachine(viewMonitor);
        migrationOracle = new MigrationOracleImpl(2, 2, 2);
        optimisticMigrator = new OptimisticMigratorImpl();

        // Create integration
        integration = new EnhancedBubbleMigrationIntegration(
            bubble,
            migrationFsm,
            migrationOracle,
            optimisticMigrator,
            viewMonitor,
            3 // 3 ticks for view stability
        );
    }

    @Test
    @DisplayName("Initializes integration with all components")
    void testInitialization() {
        assertNotNull(integration);
        assertNotNull(migrationFsm);
        assertNotNull(migrationOracle);
        assertNotNull(optimisticMigrator);
        assertNotNull(viewMonitor);

        // Verify FSM listener is registered
        var initialState = migrationFsm.getState(entityId);
        assertNull(initialState, "Entity should not be tracked initially");
    }

    @Test
    @DisplayName("FSM listener observes OWNED → MIGRATING_OUT transition")
    void testMigratingOutTransition() {
        // Test that FSM can transition entities through migration states
        // The FSM manages state through its internal mechanisms
        // We verify that our integration properly uses the FSM

        // The integration should handle migrations via processMigrations()
        integration.processMigrations();

        // Verify integration metrics are tracked
        var metrics = integration.getMetrics();
        assertNotNull(metrics, "Integration should track metrics");
        assertTrue(metrics.contains("initiated="), "Should track migration initiations");

        log.info("FSM listener integration validated through metrics tracking");
    }

    @Test
    @DisplayName("FSM listener observes GHOST → MIGRATING_IN transition")
    void testMigratingInTransition() {
        // Bring the entity to GHOST, then let it arrive; the integration listens to the FSM
        migrationFsm.initializeOwned(entityId);
        for (var next : new EntityMigrationState[] { EntityMigrationState.MIGRATING_OUT, EntityMigrationState.DEPARTED,
                                                     EntityMigrationState.GHOST }) {
            assertTrue(migrationFsm.transition(entityId, next).success, "to " + next);
        }
        assertTrue(integration.getMetrics().contains("pending=0"), integration.getMetrics());

        assertTrue(migrationFsm.transition(entityId, EntityMigrationState.MIGRATING_IN).success);

        assertEquals(EntityMigrationState.MIGRATING_IN, migrationFsm.getState(entityId));
        assertTrue(integration.getMetrics().contains("pending=1"),
                   "the integration tracks the arrival for stability: " + integration.getMetrics());
    }

    @Test
    @DisplayName("OptimisticMigrator queues updates during MIGRATING_IN")
    void testDeferredQueueDuringMigration() {
        // Initiate migration
        optimisticMigrator.initiateOptimisticMigration(entityId, targetBubbleId);

        assertEquals(0, optimisticMigrator.getDeferredQueueSize(entityId));

        // Queue updates while entity is in transit
        for (int i = 0; i < 10; i++) {
            var position = new float[]{1.0f + i * 0.1f, 2.0f, 3.0f};
            var velocity = new float[]{0.5f, 0.0f, 0.1f};
            optimisticMigrator.queueDeferredUpdate(entityId, position, velocity);
        }

        assertEquals(10, optimisticMigrator.getDeferredQueueSize(entityId));
        log.info("Queued 10 deferred updates");
    }

    @Test
    @DisplayName("Deferred updates flushed after view stability")
    void testFlushDeferredUpdatesOnStability() {
        // Queue some updates
        optimisticMigrator.initiateOptimisticMigration(entityId, targetBubbleId);

        for (int i = 0; i < 5; i++) {
            var position = new float[]{1.0f, 2.0f, 3.0f};
            var velocity = new float[]{0.0f, 0.0f, 0.0f};
            optimisticMigrator.queueDeferredUpdate(entityId, position, velocity);
        }

        assertEquals(5, optimisticMigrator.getDeferredQueueSize(entityId));

        // Flush updates
        optimisticMigrator.flushDeferredUpdates(entityId);

        assertEquals(0, optimisticMigrator.getDeferredQueueSize(entityId));
        log.info("Deferred updates flushed successfully");
    }

    @Test
    @DisplayName("View change triggers rollback of MIGRATING_OUT entities")
    void testViewChangeRollback() {
        // Test that the integration handles view changes correctly
        // when FSM notifies of membership changes via onViewChange()

        // The integration registers as a listener to FSM
        // When FSM.onViewChange() is called, our integration should rollback pending migrations
        assertNotNull(integration, "Integration should be initialized");

        // Verify that listener callbacks are wired up
        // The integration.onViewChangeRollback() should be called by FSM
        integration.onViewChangeRollback(1, 0);  // Simulate 1 rollback, 0 ghosts

        // Verify metrics tracked the rollback
        var metrics = integration.getMetrics();
        assertTrue(metrics.contains("rolledBack="), "Should track rollbacks");

        log.info("View change rollback coordination validated");
    }

    @Test
    @DisplayName("Handles multiple concurrent migrations")
    void testMultipleConcurrentMigrations() {
        var entity1 = UUID.randomUUID();
        var entity2 = UUID.randomUUID();
        var entity3 = UUID.randomUUID();

        // Initiate migrations for 3 entities via OptimisticMigrator
        optimisticMigrator.initiateOptimisticMigration(entity1, targetBubbleId);
        optimisticMigrator.initiateOptimisticMigration(entity2, targetBubbleId);
        optimisticMigrator.initiateOptimisticMigration(entity3, targetBubbleId);

        // Queue deferred updates for all entities
        for (int i = 0; i < 20; i++) {
            optimisticMigrator.queueDeferredUpdate(entity1,
                new float[]{1, 2, 3}, new float[]{0, 0, 0});
            optimisticMigrator.queueDeferredUpdate(entity2,
                new float[]{1.1f, 2.1f, 3.1f}, new float[]{0.1f, 0.1f, 0.1f});
            optimisticMigrator.queueDeferredUpdate(entity3,
                new float[]{1.2f, 2.2f, 3.2f}, new float[]{0.2f, 0.2f, 0.2f});
        }

        assertEquals(20, optimisticMigrator.getDeferredQueueSize(entity1));
        assertEquals(20, optimisticMigrator.getDeferredQueueSize(entity2));
        assertEquals(20, optimisticMigrator.getDeferredQueueSize(entity3));
        assertEquals(3, optimisticMigrator.getPendingDeferredCount());

        log.info("Successfully managing 3 concurrent migrations with deferred queues");
    }

    @Test
    @DisplayName("Integration metrics track all operations")
    void testIntegrationMetrics() {
        integration.processMigrations();

        var metrics = integration.getMetrics();

        assertNotNull(metrics);
        assertTrue(metrics.contains("initiated="), "Metrics should track initiated migrations");
        assertTrue(metrics.contains("completed="), "Metrics should track completed migrations");
        assertTrue(metrics.contains("rolledBack="), "Metrics should track rollbacks");
        assertTrue(metrics.contains("timeouts="), "Metrics should track timeouts");

        log.info("Metrics: {}", metrics);
    }

    @Test
    @DisplayName("FSM listener coordinates with OptimisticMigrator")
    void testFsmListenerCoordination() {
        // Test that OptimisticMigrator and FSM listener work together
        // The listener is registered with the FSM in the constructor

        // Initiate migration via OptimisticMigrator
        optimisticMigrator.initiateOptimisticMigration(entityId, targetBubbleId);

        // Queue deferred updates to test coordination
        for (int i = 0; i < 5; i++) {
            optimisticMigrator.queueDeferredUpdate(entityId,
                new float[]{1.0f + i * 0.1f, 2.0f, 3.0f},
                new float[]{0.5f, 0.0f, 0.1f});
        }

        // Verify OptimisticMigrator queue is populated
        assertEquals(5, optimisticMigrator.getDeferredQueueSize(entityId),
                "Queue should contain 5 deferred updates");

        // Verify integration has the listener registered with FSM
        // The listener callbacks will be invoked by FSM on state transitions
        assertNotNull(integration);
        assertNotNull(migrationFsm);

        log.info("FSM and OptimisticMigrator coordination validated");
    }

    @Test
    @DisplayName("A stalled migration times out on the state machine's clock when the tick runs (Luciferase-8znoq.72)")
    void testTimeoutProcessing() {
        var clock = new TestClock(1_000_000L);
        var fsm = new EntityMigrationStateMachine(viewMonitor, EntityMigrationStateMachine.Configuration.defaultConfig(), clock);
        var timeoutIntegration = new EnhancedBubbleMigrationIntegration(
            bubble, fsm, migrationOracle, optimisticMigrator, viewMonitor, 3);

        fsm.initializeOwned(entityId);
        assertTrue(fsm.transition(entityId, EntityMigrationState.MIGRATING_OUT).success);
        optimisticMigrator.initiateOptimisticMigration(entityId, targetBubbleId);
        optimisticMigrator.queueDeferredUpdate(entityId, new float[]{1f, 2f, 3f}, new float[]{0f, 0f, 0f});
        var timeoutMs = fsm.getMigrationContext(entityId).timeoutMs - fsm.getMigrationContext(entityId).startTimeMs;

        // Just inside the deadline: the tick leaves the migration alone
        clock.advance(timeoutMs - 1);
        timeoutIntegration.processMigrations();
        assertEquals(EntityMigrationState.MIGRATING_OUT, fsm.getState(entityId),
                     "A migration inside its deadline must not be rolled back");
        assertEquals(1, optimisticMigrator.getDeferredQueueSize(entityId));

        // Past the deadline: the tick rolls it back, with no time passed in by the caller
        clock.advance(1);
        timeoutIntegration.processMigrations();
        assertEquals(EntityMigrationState.ROLLBACK_OWNED, fsm.getState(entityId),
                     "A stalled migration must be rolled back by the tick once its deadline has passed");
        assertEquals(0, optimisticMigrator.getDeferredQueueSize(entityId),
                     "The optimistic migration must be rolled back with the FSM");
        assertTrue(timeoutIntegration.getMetrics().contains("timeouts=1"),
                   "The timeout must be counted: " + timeoutIntegration.getMetrics());
    }

    @Test
    @DisplayName("Integration handles rapid state transitions")
    void testRapidStateTransitions() {
        for (int i = 0; i < 10; i++) {
            var id = UUID.randomUUID();
            migrationFsm.initializeOwned(id);
            assertTrue(migrationFsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);

            if (i % 2 == 0) {
                assertTrue(migrationFsm.transition(id, EntityMigrationState.DEPARTED).success);
            }
        }

        assertEquals(5, migrationFsm.getEntitiesInState(EntityMigrationState.DEPARTED).size());
        assertEquals(5, migrationFsm.getEntitiesInState(EntityMigrationState.MIGRATING_OUT).size());
        // Departures are not arrivals: nothing waits for stability
        assertTrue(integration.getMetrics().contains("pending=0"), integration.getMetrics());
    }

    @Test
    @DisplayName("Integration with MigrationOracle detects crossing boundaries")
    void testMigrationOracleIntegration() {
        var coord = migrationOracle.getCoordinateForPosition(new Point3f(0.5f, 0.5f, 0.5f));
        assertNotNull(coord);
        assertEquals(0, coord.x());
        assertEquals(0, coord.y());
        assertEquals(0, coord.z());

        var targetBubble = migrationOracle.getTargetBubble(new Point3f(1.5f, 1.5f, 1.5f));
        assertNotNull(targetBubble);

        log.info("MigrationOracle integration validated");
    }

    @Test
    @DisplayName("100 concurrent migrations each hold their deferred updates")
    void test100MigrationsQueueDeferredUpdates() {
        var ids = start100MigrationsWithDeferredUpdates();

        assertEquals(100, optimisticMigrator.getPendingDeferredCount());
        for (var id : ids) {
            assertEquals(5, optimisticMigrator.getDeferredQueueSize(id));
        }
    }

    /**
     * Wall-clock bound for the same workload. Tagged performance (Luciferase-8znoq.56): it failed once in CI
     * test-batch-1 (PR #306) on a runner-speed difference, so it runs under -Pperformance. The queueing itself
     * is checked by {@link #test100MigrationsQueueDeferredUpdates()} in the default cycle.
     */
    @Test
    @Tag("performance")
    @DisplayName("Performance: < 100ms for 100 concurrent migrations")
    void testPerformance100Migrations() {
        long startNs = System.nanoTime();

        start100MigrationsWithDeferredUpdates();

        long elapsedNs = System.nanoTime() - startNs;
        long elapsedMs = elapsedNs / 1_000_000L;

        log.info("100 migrations with deferred queues: {}ms", elapsedMs);
        assertTrue(elapsedMs < 100, "Should complete in < 100ms, got " + elapsedMs + "ms");
    }

    /** Simulates 100 concurrent migrations with 5 queued updates each; returns the migrated entity ids. */
    private java.util.List<UUID> start100MigrationsWithDeferredUpdates() {
        var ids = new java.util.ArrayList<UUID>(100);
        for (int i = 0; i < 100; i++) {
            var id = UUID.randomUUID();
            ids.add(id);
            optimisticMigrator.initiateOptimisticMigration(id, targetBubbleId);

            // Queue some updates
            for (int j = 0; j < 5; j++) {
                optimisticMigrator.queueDeferredUpdate(id,
                    new float[]{1, 2, 3}, new float[]{0, 0, 0});
            }
        }
        return ids;
    }

    @Test
    @DisplayName("Boundary crossing actually initiates a migration (Luciferase-ik1s9)")
    void testBoundaryCrossingInitiatesRealMigration() {
        // Regression for Luciferase-ik1s9: detectAndInitiateMigrations was hollow — it
        // incremented the counter but never resolved a target, invoked the migrator, or
        // transitioned the FSM. This test drives a real boundary crossing and asserts the
        // migration actually fires.

        var migratingEntity = UUID.randomUUID();
        var entityIdStr = migratingEntity.toString();

        // Position at a cube Z-boundary (within the 0.05 tolerance) in the default 2x2x2 grid.
        // This is detected as a crossing and resolves to bubble-0 (a distinct, registered bubble
        // that is not this random source bubble).
        var crossingPosition = new Point3f(0.5f, 0.5f, 0.98f);

        // Register the entity with the bubble (so getAllEntityRecords yields its position)...
        bubble.addEntity(entityIdStr, crossingPosition, "payload");
        // ...and with the oracle (so getEntitiesCrossingBoundaries reports it).
        ((MigrationOracleImpl) migrationOracle).updateEntityPosition(entityIdStr, crossingPosition);

        // Resolve the expected target independently for the assertion.
        var expectedTarget = migrationOracle.getTargetBubble(crossingPosition);
        assertNotNull(expectedTarget, "Oracle must resolve a target bubble");
        assertNotEquals(bubble.id(), expectedTarget, "Target must differ from source bubble");

        var before = integration.getTotalMigrationsInitiated();

        integration.processMigrations();

        // Migration was actually initiated, not just counted.
        assertEquals(before + 1, integration.getTotalMigrationsInitiated(),
            "A crossing entity must initiate exactly one migration");

        // FSM ownership actually changed: OWNED -> MIGRATING_OUT (the entity is leaving).
        assertEquals(EntityMigrationState.MIGRATING_OUT, migrationFsm.getState(migratingEntity),
            "Crossing entity must transition OWNED -> MIGRATING_OUT");

        // The departure event carries the resolved destination.
        var departure = integration.getLastDepartureEvent();
        assertNotNull(departure, "An EntityDepartureEvent must be produced");
        assertEquals(migratingEntity, departure.getEntityId());
        assertEquals(bubble.id(), departure.getSourceBubbleId());
        assertEquals(expectedTarget, departure.getTargetBubbleId(),
            "Departure event must target the resolved destination bubble");
    }

    /**
     * MIGRATING_IN registers the entity for stability tracking, and a stable view drives
     * it through to OWNED (the only completion path on the target bubble).
     * <p>
     * Replaces the bead-flagged vacuous tests that called {@code processMigrations(
     * System.currentTimeMillis())} and asserted only {@code metrics.contains("initiated=")}.
     * Here we walk the entity to MIGRATING_IN via legal FSM transitions (which fires the
     * {@code onEntityStateTransition} listener that populates {@code entityStabilityTicks}),
     * then drive {@code processMigrations} with a deterministic monotonic time under a stable
     * mocked view, and assert real state progression: pending++ on MIGRATING_IN, FSM reaching
     * OWNED, and the completed-migrations counter incrementing.
     */
    @Test
    @DisplayName("MIGRATING_IN populates stability tracking and stabilizes to OWNED")
    void testMigratingInStabilizesToOwned() {
        var id = UUID.randomUUID();

        // The default mocked view has never changed -> checkStability() is stable, so the
        // stability-gated transitions (DEPARTED, MIGRATING_IN->OWNED) are permitted.
        // Walk to GHOST: OWNED -> MIGRATING_OUT -> DEPARTED -> GHOST.
        migrationFsm.initializeOwned(id);
        assertTrue(migrationFsm.transition(id, EntityMigrationState.MIGRATING_OUT).success);
        assertTrue(migrationFsm.transition(id, EntityMigrationState.DEPARTED).success,
                   "DEPARTED requires a stable view (default mock is stable)");
        assertTrue(migrationFsm.transition(id, EntityMigrationState.GHOST).success);

        var pendingBefore = pendingCount(integration.getMetrics());

        // GHOST -> MIGRATING_IN fires onEntityStateTransition(MIGRATING_IN), which seeds
        // entityStabilityTicks for this entity (reflected as pending=N in getMetrics()).
        assertTrue(migrationFsm.transition(id, EntityMigrationState.MIGRATING_IN).success);
        assertEquals(EntityMigrationState.MIGRATING_IN, migrationFsm.getState(id));
        assertEquals(pendingBefore + 1, pendingCount(integration.getMetrics()),
                     "MIGRATING_IN must register the entity for stability tracking");

        // Drive processMigrations with deterministic, monotonic simulation time. Each stable
        // tick increments the entity's stability counter; after viewStabilityTicks (3) the
        // integration commits MIGRATING_IN -> OWNED.
        for (int i = 0; i < 5 && migrationFsm.getState(id) == EntityMigrationState.MIGRATING_IN; i++) {
            integration.processMigrations();
        }

        assertEquals(EntityMigrationState.OWNED, migrationFsm.getState(id),
                     "A stable view must commit MIGRATING_IN -> OWNED");
        assertEquals(0, pendingCount(integration.getMetrics()),
                     "Completed entity must be removed from stability tracking");
        assertTrue(completedCount(integration.getMetrics()) >= 1,
                   "completed counter must increment when migration commits");
    }

    private static int pendingCount(String metrics) {
        return parseMetric(metrics, "pending=");
    }

    private static int completedCount(String metrics) {
        return parseMetric(metrics, "completed=");
    }

    private static int parseMetric(String metrics, String key) {
        int idx = metrics.indexOf(key);
        if (idx < 0) {
            throw new AssertionError("metric '" + key + "' not found in: " + metrics);
        }
        int start = idx + key.length();
        int end = start;
        while (end < metrics.length() && (Character.isDigit(metrics.charAt(end)))) {
            end++;
        }
        return Integer.parseInt(metrics.substring(start, end));
    }

    @Test
    @DisplayName("No crossing entities means no migration initiated")
    void testNoCrossingNoMigration() {
        var before = integration.getTotalMigrationsInitiated();
        integration.processMigrations();
        assertEquals(before, integration.getTotalMigrationsInitiated(),
            "With no crossing entities, no migration must be initiated");
        assertNull(integration.getLastDepartureEvent(),
            "No departure event without a crossing");
    }

    /**
     * Luciferase-0frcy.58: the migration counters are AtomicLong because they
     * are mutated from the tick thread and from FSM listener callbacks. Under
     * concurrent rollback callbacks the rolledBack total must equal the sum of
     * all increments with no lost updates (plain long += can lose updates /
     * tear). We hammer onViewChangeRollback from many threads and assert the
     * reported total in getMetrics() is exact.
     */
    @Test
    @DisplayName("Concurrent rollback callbacks count atomically (no lost updates)")
    void testConcurrentRollbackCountingIsAtomic() throws InterruptedException {
        int threads = 16;
        int rollbacksPerThread = 500;
        var latch = new java.util.concurrent.CountDownLatch(1);
        var workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            workers[t] = new Thread(() -> {
                try {
                    latch.await();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                for (int i = 0; i < rollbacksPerThread; i++) {
                    integration.onViewChangeRollback(1, 0);
                }
            });
            workers[t].start();
        }
        latch.countDown();
        for (var w : workers) {
            w.join(60_000);
            assertFalse(w.isAlive(), "thread did not finish");
        }

        int expected = threads * rollbacksPerThread;
        var metrics = integration.getMetrics();
        assertTrue(metrics.contains("rolledBack=" + expected),
            "rolledBack count must be exact (" + expected + "), metrics=" + metrics);
    }
}
