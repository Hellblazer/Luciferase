/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.causality.*;
import com.hellblazer.luciferase.simulation.distributed.migration.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Performance validation and regression test for Phase 7E Day 8
 * Validates architecture meets performance targets across all phases.
 *
 * <p>Wall-clock bounds are tagged {@code performance} and run under {@code -Pperformance} (Luciferase-8znoq.56).
 * The correctness checks (queue limit, flush, view stability, retention) run in the default cycle and in CI. The
 * class-level CI gate that covered the timing thresholds is gone.
 */
@DisplayName("Performance & Regression Validation")
class PerformanceRegressionTest {

    private static final Logger log = LoggerFactory.getLogger(PerformanceRegressionTest.class);

    /** Untimed passes before the timed ones, so the timed ones run compiled code. */
    private static final int QUEUE_WARMUP_PASSES = 5;
    /** Odd, so the median is one of the samples. */
    private static final int QUEUE_TIMED_PASSES  = 11;
    /**
     * Bound on the median pass of {@link #testPerformance1000QueueOps()} (Luciferase-8znoq.71). Rule: twice the median
     * of the samples on the host of the weekly run, rounded up to one significant figure, and above the worst sample.
     * A sample is one JVM's median pass. hellmini, lab-mac-m, 2026-12-23, 12 samples: median 26.2 ms, worst 26.9 ms
     * (7 more under the weekly run's -Pperformance and 4 forks: worst 28.8 ms).
     * Most of the time is the console appender: an overflowing queue logs two warnings for each update.
     */
    private static final double QUEUE_MEDIAN_BOUND_MS = 60;

    private OptimisticMigrator migrator;
    private FirefliesViewMonitor viewMonitor;
    private MigrationOracle migrationOracle;
    private EnhancedBubble[] bubbles;
    private EnhancedBubbleMigrationIntegration[] integrations;

    @BeforeEach
    void setUp() {
        migrator = new OptimisticMigratorImpl();
        var mockView = mock(com.hellblazer.luciferase.simulation.delos.MembershipView.class);
        viewMonitor = new FirefliesViewMonitor(mockView, 3);
        migrationOracle = new MigrationOracleImpl(2, 2, 2);

        bubbles = new EnhancedBubble[4];
        integrations = new EnhancedBubbleMigrationIntegration[4];
        for (int i = 0; i < 4; i++) {
            bubbles[i] = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 100L);
            integrations[i] = new EnhancedBubbleMigrationIntegration(
                bubbles[i], new EntityMigrationStateMachine(viewMonitor),
                migrationOracle, migrator, viewMonitor, 3);
        }
    }

    @Test
    @Tag("performance")
    @DisplayName("Performance target: <1ms for 100 migrations")
    void testPerformance100Migrations() {
        long startNs = System.nanoTime();
        for (int i = 0; i < 100; i++) {
            migrator.initiateOptimisticMigration(UUID.randomUUID(), 
                bubbles[i % 4].id());
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        
        assertTrue(elapsedMs < 10, "100 migrations should be <10ms, got " + elapsedMs);
        log.info("✓ 100 migrations: {}ms", elapsedMs);
    }

    @Test
    @Tag("performance")
    @DisplayName("Performance target: median time of 1000 queue operations after warm-up")
    void testPerformance1000QueueOps() {
        var warmupMs = new double[QUEUE_WARMUP_PASSES];
        for (int pass = 0; pass < warmupMs.length; pass++) {
            warmupMs[pass] = time1000QueueOps(pass);
        }
        var passMs = new double[QUEUE_TIMED_PASSES];
        for (int pass = 0; pass < passMs.length; pass++) {
            passMs[pass] = time1000QueueOps(warmupMs.length + pass);
        }

        var medianMs = median(passMs);
        log.info("1000 queue ops: median {} ms; timed passes {}; warm-up passes {}", medianMs,
                 Arrays.toString(passMs), Arrays.toString(warmupMs));

        assertTrue(medianMs < QUEUE_MEDIAN_BOUND_MS,
                   "1000 queues should be <" + QUEUE_MEDIAN_BOUND_MS + "ms, median was " + medianMs);
    }

    /** Times 1000 deferred updates to one freshly migrating entity; the setup and the checks are outside the clock. */
    private double time1000QueueOps(int pass) {
        var entity = new UUID(0L, pass);
        migrator.initiateOptimisticMigration(entity, bubbles[0].id());

        long startNs = System.nanoTime();
        for (int i = 0; i < 1000; i++) {
            migrator.queueDeferredUpdate(entity,
                new float[]{1.0f, 2.0f, 3.0f},
                new float[]{0.0f, 0.0f, 0.0f});
        }
        long elapsedNs = System.nanoTime() - startNs;

        assertEquals(100, migrator.getDeferredQueueSize(entity), "the updates were queued, to the limit of 100");
        migrator.discardDeferredUpdates(entity);
        return elapsedNs / 1_000_000.0;
    }

    private static double median(double[] values) {
        var sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    @Test
    @DisplayName("Queue is limited to 100 after 1000 deferred updates")
    void test1000QueueOpsKeepQueueLimit() {
        var entity = UUID.randomUUID();
        migrator.initiateOptimisticMigration(entity, bubbles[0].id());

        for (int i = 0; i < 1000; i++) {
            migrator.queueDeferredUpdate(entity, 
                new float[]{1.0f, 2.0f, 3.0f},
                new float[]{0.0f, 0.0f, 0.0f});
        }

        assertEquals(100, migrator.getDeferredQueueSize(entity), 
                "Queue limited to 100");
    }

    @Test
    @Tag("performance")
    @DisplayName("Performance target: <100ms for 100 complete migrations")
    void testPerformance100CompleteMigrations() {
        long startNs = System.nanoTime();
        
        for (int i = 0; i < 100; i++) {
            var entity = UUID.randomUUID();
            migrator.initiateOptimisticMigration(entity, bubbles[i % 4].id());
            migrator.queueDeferredUpdate(entity, 
                new float[]{1, 2, 3}, new float[]{0, 0, 0});
            migrator.flushDeferredUpdates(entity);
        }
        
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        assertTrue(elapsedMs < 100, "100 complete migrations <100ms, got " + elapsedMs);
        log.info("✓ 100 complete migrations: {}ms", elapsedMs);
    }

    @Test
    @DisplayName("Regression: View stability blocking works")
    void testRegressionViewStabilityBlocking() {
        var entity = UUID.randomUUID();
        migrator.initiateOptimisticMigration(entity, bubbles[1].id());

        for (int i = 0; i < 5; i++) {
            migrator.queueDeferredUpdate(entity, 
                new float[]{1, 2, 3}, new float[]{0, 0, 0});
        }

        // View not stable - queue should hold
        assertEquals(5, migrator.getDeferredQueueSize(entity));
        
        log.info("✓ View stability blocking validated");
    }

    @Test
    @DisplayName("Regression: Deferred queue max size enforced")
    void testRegressionQueueMaxSize() {
        var entity = UUID.randomUUID();
        migrator.initiateOptimisticMigration(entity, bubbles[0].id());

        // Try to queue 150 updates
        for (int i = 0; i < 150; i++) {
            migrator.queueDeferredUpdate(entity, 
                new float[]{1, 2, 3}, new float[]{0, 0, 0});
        }

        // Should be limited to 100
        assertEquals(100, migrator.getDeferredQueueSize(entity),
                "Queue must not exceed 100");

        log.info("✓ Queue max size enforced at 100");
    }

    @Test
    @DisplayName("Regression: FSM listener coordination")
    void testRegressionFsmListenerCoordination() {
        var integration = integrations[0];
        var entity = UUID.randomUUID();

        migrator.initiateOptimisticMigration(entity, bubbles[1].id());

        for (int i = 0; i < 3; i++) {
            migrator.queueDeferredUpdate(entity,
                new float[]{1, 2, 3}, new float[]{0, 0, 0});
        }

        // Listener coordination test - queue operations
        integration.processMigrations();

        // Deferred queue should still be operational
        assertEquals(3, migrator.getDeferredQueueSize(entity));

        log.info("✓ FSM listener coordination validated");
    }

    @Test
    @DisplayName("Regression: Multiple concurrent migrations")
    void testRegressionConcurrentMigrations() {
        runConcurrentMigrations();
    }

    @Test
    @Tag("performance")
    @DisplayName("Performance target: <100ms for 50 concurrent migrations")
    void testPerformanceConcurrentMigrations() {
        long startNs = System.nanoTime();
        runConcurrentMigrations();
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        assertTrue(elapsedMs < 100, "50 concurrent migrations <100ms, got " + elapsedMs);
        log.info("✓ 50 concurrent migrations in {}ms", elapsedMs);
    }

    /** Starts 50 migrations with 5 deferred updates each, processes all integrations, flushes, checks nothing is pending. */
    private void runConcurrentMigrations() {
        // Start 50 concurrent migrations
        var entities = new UUID[50];
        for (int i = 0; i < 50; i++) {
            entities[i] = UUID.randomUUID();
            migrator.initiateOptimisticMigration(entities[i], 
                bubbles[i % 4].id());

            for (int j = 0; j < 5; j++) {
                migrator.queueDeferredUpdate(entities[i], 
                    new float[]{1, 2, 3}, new float[]{0, 0, 0});
            }
        }

        // All integrations process
        for (var integration : integrations) {
            integration.processMigrations();
        }

        // Flush all
        for (var entity : entities) {
            migrator.flushDeferredUpdates(entity);
        }

        assertEquals(0, migrator.getPendingDeferredCount());
    }

    @Test
    @DisplayName("Regression: Entity retention across operations")
    void testRegressionEntityRetention() {
        var entity1 = UUID.randomUUID();
        var entity2 = UUID.randomUUID();

        // Start migration
        migrator.initiateOptimisticMigration(entity1, bubbles[0].id());
        migrator.initiateOptimisticMigration(entity2, bubbles[1].id());

        // A deferred update queued for each entity: two entities with non-empty queues
        migrator.queueDeferredUpdate(entity1, new float[]{1f, 2f, 3f}, new float[]{0f, 0f, 0f});
        migrator.queueDeferredUpdate(entity2, new float[]{4f, 5f, 6f}, new float[]{0f, 0f, 0f});
        assertEquals(2, migrator.getPendingDeferredCount(), "both entities have a queued update before the rollback");

        // View change
        integrations[0].onViewChangeRollback(1, 0);

        // The rollback is counted, and the entities and their queued updates are retained for recovery
        assertTrue(integrations[0].getMetrics().contains("rolledBack=1"), integrations[0].getMetrics());
        assertEquals(2, migrator.getPendingDeferredCount(), "queued updates must survive the view-change rollback");
        assertEquals(1, migrator.getDeferredQueueSize(entity1));
        assertEquals(1, migrator.getDeferredQueueSize(entity2));
        
        log.info("✓ Entity retention validated");
    }

    /**
     * The four timed scenarios run one after another on one migrator and leave exactly the counts they should. Their
     * wall-clock targets are the tagged tests above.
     */
    @Test
    @DisplayName("Summary: the timed scenarios leave the expected migrator totals")
    void testPerformanceSummary() {
        var impl = (OptimisticMigratorImpl) migrator;

        for (int i = 0; i < 100; i++) {
            migrator.initiateOptimisticMigration(UUID.randomUUID(), bubbles[i % 4].id());
        }
        var busy = UUID.randomUUID();
        migrator.initiateOptimisticMigration(busy, bubbles[0].id());
        for (int i = 0; i < 1000; i++) {
            migrator.queueDeferredUpdate(busy, new float[]{1, 2, 3}, new float[]{0, 0, 0});
        }
        for (int i = 0; i < 100; i++) {
            var entity = UUID.randomUUID();
            migrator.initiateOptimisticMigration(entity, bubbles[i % 4].id());
            migrator.queueDeferredUpdate(entity, new float[]{1, 2, 3}, new float[]{0, 0, 0});
            migrator.flushDeferredUpdates(entity);
            assertEquals(0, migrator.getDeferredQueueSize(entity), "a flushed entity has no queue left");
        }

        assertEquals(201, impl.getTotalMigrationsInitiated());
        assertEquals(1100, impl.getTotalDeferredEventsQueued());
        assertEquals(100, impl.getTotalMigrationsCompleted());
        assertEquals(100, impl.getTotalDeferredEventsFlushed());
        assertEquals(100, migrator.getDeferredQueueSize(busy), "Queue limited to 100");
        assertEquals(1, migrator.getPendingDeferredCount(), "only the unflushed entity still has updates");
    }
}
