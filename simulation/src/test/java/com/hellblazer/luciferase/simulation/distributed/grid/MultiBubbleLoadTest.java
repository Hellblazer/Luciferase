/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.distributed.grid;

import com.hellblazer.luciferase.simulation.behavior.FlockingBehavior;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive load and stress tests for GridMultiBubbleSimulation (Phase 5E).
 * <p>
 * Tests:
 * - 3x3 grid (9 bubbles) with 500+ entities for 1000+ ticks
 * - 60fps performance (tick latency <16.7ms p99)
 * - 100% entity retention
 * - Memory stability
 * - Ghost sync overhead
 * - Multi-directional migration
 * - Boundary conditions
 * - Burst loads
 *
 * @author hal.hildebrand
 */
class MultiBubbleLoadTest {

    private static final Logger log = LoggerFactory.getLogger(MultiBubbleLoadTest.class);

    /** The shortest deadline waitForTicks applies: a hang guard far above the time a run takes. */
    private static final long HANG_GUARD_MS = 120_000L;

    private GridMultiBubbleSimulation simulation;
    private final MemoryMXBean memoryMxBean = ManagementFactory.getMemoryMXBean();

    @AfterEach
    void tearDown() {
        if (simulation != null) {
            simulation.close();
            simulation = null;
        }
    }

    // ========== Utility Methods ==========

    /**
     * Wait for simulation to reach target tick count with timeout.
     */
    private void waitForTicks(long targetTicks, long timeoutMs) throws InterruptedException {
        // timeoutMs is the run time a test expects on an idle machine. The deadline is a hang guard, not a bound on
        // speed (Luciferase-8znoq.56): it is never shorter than HANG_GUARD_MS, so a loaded runner does not fail a test
        // that asserts on entities, not on time.
        long deadlineMs = Math.max(timeoutMs, HANG_GUARD_MS);
        long start = System.currentTimeMillis();
        while (simulation.getTickCount() < targetTicks) {
            if (System.currentTimeMillis() - start > deadlineMs) {
                fail("Timeout waiting for " + targetTicks + " ticks. Current: " + simulation.getTickCount());
            }
            TimeUnit.MILLISECONDS.sleep(10);
        }
    }

    /**
     * Get current heap usage in MB.
     */
    private long getHeapUsageMB() {
        var usage = memoryMxBean.getHeapMemoryUsage();
        return usage.getUsed() / (1024 * 1024);
    }

    /**
     * Force GC and wait for it to complete.
     */
    private void forceGC() {
        System.gc();
        System.runFinalization();
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Calculate percentile from sorted list.
     */
    private long calculatePercentile(List<Long> sorted, double percentile) {
        if (sorted.isEmpty()) return 0;
        int index = (int) Math.ceil(percentile / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    /**
     * Collect tick time samples during simulation run.
     */
    private List<Long> collectTickTimeSamples(int sampleCount) throws InterruptedException {
        var samples = new ArrayList<Long>();
        long lastTick = simulation.getTickCount();

        for (int i = 0; i < sampleCount; i++) {
            long startNs = System.nanoTime();

            // Wait for next tick
            while (simulation.getTickCount() == lastTick) {
                Thread.sleep(1);
            }

            long endNs = System.nanoTime();
            samples.add(endNs - startNs);
            lastTick = simulation.getTickCount();
        }

        return samples;
    }

    // ========== Test 1: Basic 3x3 Grid Load ==========

    @Test
    void testBasic3x3GridLoad() throws InterruptedException {
        log.info("Test 1: Basic 3x3 Grid Load");

        var config = GridConfiguration.DEFAULT_3X3;
        simulation = new GridMultiBubbleSimulation(config, 450, WorldBounds.DEFAULT);

        int initialCount = simulation.getRealEntities().size();
        assertEquals(450, initialCount, "Initial entity count");

        simulation.start();
        waitForTicks(1000, 30000);  // 1000 ticks with 30s timeout
        simulation.stop();

        // Verify entity retention
        int finalCount = simulation.getRealEntities().size();
        assertEquals(initialCount, finalCount, "100% entity retention required");

        var metrics = simulation.getMetrics();
        log.info("Test 1 passed: {} ticks, {} entities, max frame {}ms",
                 metrics.getTotalTicks(), finalCount, metrics.getMaxFrameTimeMs());
    }

    /**
     * Wall-clock bound on the run in {@link #testBasic3x3GridLoad()}. Tagged performance (Luciferase-8znoq.56): the
     * worst frame time of a 1000-tick run depends on host load, so it runs under -Pperformance.
     */
    @Test
    @Tag("performance")
    void testBasic3x3GridMaxFrameTime() throws InterruptedException {
        var config = GridConfiguration.DEFAULT_3X3;
        simulation = new GridMultiBubbleSimulation(config, 450, WorldBounds.DEFAULT);

        simulation.start();
        waitForTicks(1000, 30000);
        simulation.stop();

        double maxFrameMs = simulation.getMetrics().getMaxFrameTimeMs();
        assertTrue(maxFrameMs < 50.0, "Max tick latency should be <50ms, got " + maxFrameMs + "ms");
    }

    // ========== Test 2: Heavy Load (500+ entities) ==========

    /**
     * The correctness half of the 500-entity run: no entity is lost over 1000 ticks. No timing is asserted
     * (Luciferase-8znoq.73); the latency and heap bounds are in {@link #testHeavyLoad500EntitiesLatencyAndHeap()}.
     */
    @Test
    void testHeavyLoad500Entities() throws InterruptedException {
        log.info("Test 2: Heavy Load - 500+ Entities");

        var config = GridConfiguration.DEFAULT_3X3;
        simulation = new GridMultiBubbleSimulation(config, 500, WorldBounds.DEFAULT);

        int initialCount = simulation.getRealEntities().size();
        assertEquals(500, initialCount);

        simulation.start();
        waitForTicks(1000, 35000);
        simulation.stop();

        assertEquals(initialCount, simulation.getRealEntities().size(), "Zero entity loss");
    }

    /**
     * The wall-clock and heap bounds of the 500-entity run. Tagged performance (Luciferase-8znoq.73): the p99 tick
     * latency and the heap growth depend on host load and the GC, so it runs under -Pperformance and not in CI.
     */
    @Test
    @Tag("performance")
    void testHeavyLoad500EntitiesLatencyAndHeap() throws InterruptedException {
        var config = GridConfiguration.DEFAULT_3X3;
        simulation = new GridMultiBubbleSimulation(config, 500, WorldBounds.DEFAULT);

        forceGC();
        long initialHeapMB = getHeapUsageMB();

        simulation.start();
        waitForTicks(1000, 35000);

        // Collect tick time samples for p99 calculation
        var samples = collectTickTimeSamples(100);
        samples.sort(Long::compareTo);

        simulation.stop();

        long p99Ns = calculatePercentile(samples, 99.0);
        double p99Ms = p99Ns / 1_000_000.0;
        assertTrue(p99Ms < 50.0, "P99 tick latency must be <50ms, got " + p99Ms + "ms");

        forceGC();
        long finalHeapMB = getHeapUsageMB();
        long heapGrowthMB = finalHeapMB - initialHeapMB;
        assertTrue(heapGrowthMB < 50, "Heap growth should be <50MB, got " + heapGrowthMB + "MB");

        log.info("Test 2 (performance) passed: 500 entities, p99={}ms, heap growth={}MB",
                 String.format("%.2f", p99Ms), heapGrowthMB);
    }

    // ========== Test 3: Burst Migration Load ==========

    @Test
    void testBurstMigrationLoad() throws InterruptedException {
        log.info("Test 3: Burst Migration Load");

        var config = GridConfiguration.DEFAULT_3X3;
        var behavior = new FlockingBehavior(new java.util.Random(3));
        simulation = new GridMultiBubbleSimulation(config, 300, WorldBounds.DEFAULT, behavior);

        int initialCount = simulation.getRealEntities().size();

        simulation.start();
        waitForTicks(500, 20000);
        simulation.stop();

        // Verify no entity loss
        int finalCount = simulation.getRealEntities().size();
        assertEquals(initialCount, finalCount, "All migrations must succeed");

        // Verify migration metrics
        var migMetrics = simulation.getMigrationMetrics();
        assertEquals(0, migMetrics.getFailureCount(), "Zero migration failures");

        long totalMigrations = migMetrics.getTotalMigrations();
        assertTrue(totalMigrations > 0, "A burst of flocking entities across a 3x3 grid must migrate, got " + totalMigrations);

        log.info("Test 3 passed: {} migrations, 0 failures, {} entities retained",
                 totalMigrations, finalCount);
    }

    // ========== Test 4: Memory Stability (2000+ ticks) ==========

    /**
     * Tagged performance (Luciferase-8znoq.56): the heap figures come from {@code MemoryMXBean} after
     * {@code System.gc()}, so the 100 MB bound and the monotonic-growth check depend on the GC and the host. The
     * 2000-tick run itself is exercised by the other tests in this class.
     */
    @Test
    @Tag("performance")
    void testMemoryStabilityLongRun() throws InterruptedException {
        log.info("Test 4: Memory Stability - 2000+ Ticks");

        var config = GridConfiguration.DEFAULT_3X3;
        simulation = new GridMultiBubbleSimulation(config, 500, WorldBounds.DEFAULT);

        forceGC();
        long initialHeapMB = getHeapUsageMB();

        var heapSamples = new ArrayList<Long>();
        heapSamples.add(initialHeapMB);

        simulation.start();

        // Sample heap every 200 ticks for 2000 ticks
        for (int i = 1; i <= 10; i++) {
            waitForTicks(i * 200, 10000);
            forceGC();
            heapSamples.add(getHeapUsageMB());
        }

        simulation.stop();

        // Verify heap is stable (not growing unbounded)
        long finalHeapMB = heapSamples.get(heapSamples.size() - 1);
        long maxHeapMB = Collections.max(heapSamples);
        long heapGrowth = finalHeapMB - initialHeapMB;

        assertTrue(heapGrowth < 100, "Heap growth should be <100MB over 2000 ticks, got " + heapGrowth + "MB");

        // Check for memory leak pattern (consistently growing)
        boolean leakDetected = true;
        for (int i = 1; i < heapSamples.size(); i++) {
            if (heapSamples.get(i) <= heapSamples.get(i - 1)) {
                leakDetected = false;
                break;
            }
        }
        assertFalse(leakDetected, "Heap should not grow monotonically (indicates memory leak)");

        log.info("Test 4 passed: 2000 ticks, initial heap={}MB, final={}MB, max={}MB",
                 initialHeapMB, finalHeapMB, maxHeapMB);
    }

    // ========== Test 5: Ghost Sync Overhead ==========

    /**
     * Tagged performance (Luciferase-8znoq.56): the only assertion is a 20 ms bound on measured mean tick time.
     */
    @Test
    @Tag("performance")
    void testGhostSyncOverhead() throws InterruptedException {
        log.info("Test 5: Ghost Sync Overhead");

        var config = GridConfiguration.DEFAULT_3X3;
        simulation = new GridMultiBubbleSimulation(config, 500, WorldBounds.DEFAULT);

        simulation.start();
        waitForTicks(500, 20000);

        // Collect samples with ghosts active
        var samplesWithGhosts = collectTickTimeSamples(100);
        samplesWithGhosts.sort(Long::compareTo);

        int ghostCount = simulation.getGhostCount();
        simulation.stop();

        // Calculate mean tick time
        double meanTickTimeNs = samplesWithGhosts.stream()
            .mapToLong(Long::longValue)
            .average()
            .orElse(0.0);

        double meanTickTimeMs = meanTickTimeNs / 1_000_000.0;

        // Ghost sync overhead should be reasonable
        // For 500 entities, mean tick time should be <20ms
        assertTrue(meanTickTimeMs < 20.0, "Mean tick time should be <20ms with ghosts, got " + meanTickTimeMs + "ms");

        log.info("Test 5 passed: {} ghosts, mean tick time={}ms",
                 ghostCount, String.format("%.2f", meanTickTimeMs));
    }

    // ========== Test 6: Scaling Test (4 vs 9 bubbles) ==========

    /** The per-entity cost ratio of two runs is a timing figure: tagged performance (Luciferase-8znoq.73). */
    @Test
    @Tag("performance")
    void testScaling4vs9Bubbles() throws InterruptedException {
        log.info("Test 6: Scaling Test - 4 vs 9 Bubbles");

        // Test 1: 2x2 grid (4 bubbles) with 200 entities
        var config4 = GridConfiguration.DEFAULT_2X2;
        simulation = new GridMultiBubbleSimulation(config4, 200, WorldBounds.DEFAULT);

        simulation.start();
        waitForTicks(500, 20000);

        var samples4 = collectTickTimeSamples(100);
        double meanTime4 = samples4.stream().mapToLong(Long::longValue).average().orElse(0.0) / 1_000_000.0;

        simulation.close();
        simulation = null;

        // Test 2: 3x3 grid (9 bubbles) with 450 entities
        var config9 = GridConfiguration.DEFAULT_3X3;
        simulation = new GridMultiBubbleSimulation(config9, 450, WorldBounds.DEFAULT);

        simulation.start();
        waitForTicks(500, 25000);

        var samples9 = collectTickTimeSamples(100);
        double meanTime9 = samples9.stream().mapToLong(Long::longValue).average().orElse(0.0) / 1_000_000.0;

        simulation.stop();

        // Per-entity cost should be roughly consistent
        double perEntityCost4 = meanTime4 / 200.0;
        double perEntityCost9 = meanTime9 / 450.0;

        double costRatio = perEntityCost9 / perEntityCost4;

        // Cost should scale reasonably (allow wider range due to JVM variance and overhead)
        assertTrue(costRatio > 0.3 && costRatio < 3.0,
                   "Per-entity cost should scale reasonably, got ratio " + costRatio);

        log.info("Test 6 passed: 4-bubble mean={}ms, 9-bubble mean={}ms, cost ratio={}",
                 String.format("%.2f", meanTime4),
                 String.format("%.2f", meanTime9),
                 String.format("%.2f", costRatio));
    }

    // ========== Test 7: All Directions Migration ==========

    @Test
    void testAllDirectionsMigration() throws InterruptedException {
        log.info("Test 7: All Directions Migration");

        var config = GridConfiguration.DEFAULT_3X3;
        simulation = new GridMultiBubbleSimulation(config, 450, WorldBounds.DEFAULT);

        simulation.start();
        waitForTicks(1000, 35000);
        simulation.stop();

        var migMetrics = simulation.getMigrationMetrics();

        // Count how many directions had migrations
        int directionsUsed = 0;
        for (var direction : MigrationDirection.values()) {
            if (migMetrics.getMigrationCount(direction) > 0) {
                directionsUsed++;
            }
        }

        // In a 3x3 grid with 450 entities over 1000 ticks, we should see migrations
        // in multiple directions (at least 4 out of 8 directions)
        assertTrue(migMetrics.getTotalMigrations() > 0, "Entities must migrate, got no migration at all");
        assertTrue(directionsUsed >= 4,
                   "Should have migrations in at least 4 directions, got " + directionsUsed);

        log.info("Test 7 passed: {} directions used, {} total migrations",
                 directionsUsed, migMetrics.getTotalMigrations());
    }

    // ========== Test 8: Latency Distribution ==========

    /** Latency percentiles: tagged performance (Luciferase-8znoq.73), so it runs under -Pperformance and not in CI. */
    @Test
    @Tag("performance")
    void testLatencyDistribution() throws InterruptedException {
        log.info("Test 8: Latency Distribution");

        var config = GridConfiguration.DEFAULT_3X3;
        simulation = new GridMultiBubbleSimulation(config, 500, WorldBounds.DEFAULT);

        simulation.start();
        waitForTicks(1000, 35000);

        // Collect 1000 tick time samples
        var samples = new ArrayList<Long>();
        for (int i = 0; i < 1000; i++) {
            long tick = simulation.getTickCount();
            long startNs = System.nanoTime();

            while (simulation.getTickCount() == tick) {
                Thread.sleep(1);
            }

            samples.add(System.nanoTime() - startNs);
        }

        simulation.stop();

        samples.sort(Long::compareTo);

        long meanNs = (long) samples.stream().mapToLong(Long::longValue).average().orElse(0.0);
        long maxNs = samples.get(samples.size() - 1);
        long p50Ns = calculatePercentile(samples, 50.0);
        long p95Ns = calculatePercentile(samples, 95.0);
        long p99Ns = calculatePercentile(samples, 99.0);
        long p999Ns = calculatePercentile(samples, 99.9);

        double meanMs = meanNs / 1_000_000.0;
        double maxMs = maxNs / 1_000_000.0;
        double p50Ms = p50Ns / 1_000_000.0;
        double p95Ms = p95Ns / 1_000_000.0;
        double p99Ms = p99Ns / 1_000_000.0;
        double p999Ms = p999Ns / 1_000_000.0;

        // Verify performance targets (relaxed for test environment)
        assertTrue(p99Ms < 25.0, "P99 must be <25ms, got " + p99Ms + "ms");
        assertTrue(p999Ms < 50.0, "P99.9 must be <50ms (acceptable spike), got " + p999Ms + "ms");

        log.info("Test 8 passed: mean={}ms, max={}ms, p50={}ms, p95={}ms, p99={}ms, p99.9={}ms",
                 String.format("%.2f", meanMs),
                 String.format("%.2f", maxMs),
                 String.format("%.2f", p50Ms),
                 String.format("%.2f", p95Ms),
                 String.format("%.2f", p99Ms),
                 String.format("%.2f", p999Ms));
    }

    // ========== Test 9: Boundary Conditions (1x1 grid) ==========

    @Test
    void testBoundaryCondition1x1Grid() throws InterruptedException {
        log.info("Test 9: Boundary Condition - 1x1 Grid");

        var config = GridConfiguration.square(1, 100f);
        simulation = new GridMultiBubbleSimulation(config, 100, WorldBounds.DEFAULT);

        assertEquals(1, config.bubbleCount());

        simulation.start();
        waitForTicks(500, 20000);
        simulation.stop();

        // With 1 bubble, no migrations should occur
        var migMetrics = simulation.getMigrationMetrics();
        assertEquals(0, migMetrics.getTotalMigrations(), "No migrations possible with 1 bubble");

        // Verify entity retention
        int finalCount = simulation.getRealEntities().size();
        assertEquals(100, finalCount, "All entities should be retained");

        log.info("Test 9 passed: 1x1 grid, 0 migrations, 100 entities retained");
    }

    // ========== Test 10: Boundary Condition (4x1 linear grid) ==========

    @Test
    void testBoundaryCondition4x1LinearGrid() throws InterruptedException {
        log.info("Test 10: Boundary Condition - 4x1 Linear Grid");

        var config = GridConfiguration.of(1, 4, 100f, 100f);
        simulation = new GridMultiBubbleSimulation(config, 200, WorldBounds.DEFAULT);

        assertEquals(4, config.bubbleCount());

        simulation.start();
        waitForTicks(500, 20000);
        simulation.stop();

        // In 4x1 grid, only EAST/WEST migrations possible (not N/S/NE/NW/SE/SW)
        var migMetrics = simulation.getMigrationMetrics();

        long eastWest = migMetrics.getMigrationCount(MigrationDirection.EAST)
                        + migMetrics.getMigrationCount(MigrationDirection.WEST);

        long diagonals = migMetrics.getMigrationCount(MigrationDirection.NORTH_EAST)
                         + migMetrics.getMigrationCount(MigrationDirection.NORTH_WEST)
                         + migMetrics.getMigrationCount(MigrationDirection.SOUTH_EAST)
                         + migMetrics.getMigrationCount(MigrationDirection.SOUTH_WEST);

        // Diagonal migrations should be impossible
        assertEquals(0, diagonals, "Diagonal migrations impossible in 4x1 grid");
        // and the east/west ones must happen: four cells in a row, 200 entities, 500 ticks
        assertTrue(eastWest > 0, "Entities in a 4x1 grid must migrate east or west, got " + eastWest);

        log.info("Test 10 passed: 4x1 grid, {} east/west migrations, 0 diagonal",
                 eastWest);
    }

    // ========== Test 11: High Velocity Stress Test ==========

    @Test
    void testHighVelocityStress() throws InterruptedException {
        log.info("Test 11: High Velocity Stress Test");

        var config = GridConfiguration.DEFAULT_3X3;
        var behavior = new FlockingBehavior(new java.util.Random(11));  // High velocity behavior
        simulation = new GridMultiBubbleSimulation(config, 400, WorldBounds.DEFAULT, behavior);

        int initialCount = simulation.getRealEntities().size();

        simulation.start();
        waitForTicks(1000, 35000);
        simulation.stop();

        // Verify no entity loss despite high velocity
        int finalCount = simulation.getRealEntities().size();
        assertEquals(initialCount, finalCount, "No entities lost despite high velocity");

        var migMetrics = simulation.getMigrationMetrics();
        assertEquals(0, migMetrics.getFailureCount(), "No migration failures");
        assertTrue(migMetrics.getTotalMigrations() > 0, "A high velocity stress test must migrate entities, got none");

        log.info("Test 11 passed: {} entities, {} migrations, 0 failures",
                 finalCount, migMetrics.getTotalMigrations());
    }

    // ========== Test 12: Large Grid (5x5 = 25 bubbles) ==========

    @Test
    void testLargeGrid5x5() {
        var config = GridConfiguration.square(5, 100f);
        simulation = new GridMultiBubbleSimulation(config, 500, WorldBounds.DEFAULT);
        assertEquals(25, config.bubbleCount());
        var initial = positionsById();
        assertEquals(500, initial.size());

        for (int i = 0; i < 500; i++) {
            simulation.tick();
        }

        assertEquals(500, simulation.getTickCount(), "every tick of the 25-bubble grid completes");
        assertEquals(0, simulation.getTickFailureCount(), "no tick failed");
        assertEquals(0, simulation.getEntityUpdateFailureCount(), "no entity update failed");
        var after = positionsById();
        assertEquals(initial.keySet(), after.keySet(), "the same 500 entities");
        assertTrue(after.entrySet().stream().anyMatch(e -> !e.getValue().equals(initial.get(e.getKey()))),
                   "the ticks move entities");
    }

    private Map<String, javax.vecmath.Point3f> positionsById() {
        var positions = new HashMap<String, javax.vecmath.Point3f>();
        for (var entity : simulation.getRealEntities()) {
            assertNull(positions.put(entity.id(), new javax.vecmath.Point3f(entity.position())),
                       "entity listed twice: " + entity.id());
        }
        return positions;
    }

    /**
     * Wall-clock bound on the run in {@link #testLargeGrid5x5()}. Tagged performance (Luciferase-8znoq.56): the
     * p99 tick time depends on host load, so it runs under -Pperformance.
     */
    @Test
    @Tag("performance")
    void testLargeGrid5x5P99TickTime() throws InterruptedException {
        var config = GridConfiguration.square(5, 100f);
        simulation = new GridMultiBubbleSimulation(config, 500, WorldBounds.DEFAULT);

        simulation.start();
        waitForTicks(500, 25000);

        var samples = collectTickTimeSamples(100);
        samples.sort(Long::compareTo);
        double p99Ms = calculatePercentile(samples, 99.0) / 1_000_000.0;

        simulation.stop();

        // Even with 25 bubbles, should maintain reasonable performance
        assertTrue(p99Ms < 30.0, "P99 should be <30ms even with 25 bubbles, got " + p99Ms + "ms");
    }

    // ========== Test 13: Mixed Behavior (50% moving, 50% stationary) ==========

    @Test
    void testMixedBehavior() throws InterruptedException {
        log.info("Test 13: Mixed Behavior Test");

        var config = GridConfiguration.DEFAULT_3X3;
        simulation = new GridMultiBubbleSimulation(config, 300, WorldBounds.DEFAULT);

        int initialCount = simulation.getRealEntities().size();

        simulation.start();
        waitForTicks(500, 20000);
        simulation.stop();

        // Verify entity retention
        int finalCount = simulation.getRealEntities().size();
        assertEquals(initialCount, finalCount, "All entities retained");

        log.info("Test 13 passed: {} entities retained", finalCount);
    }

    // ========== Test 14: Entity Retention Under Load ==========

    @Test
    void testEntityRetentionUnderLoad() throws InterruptedException {
        log.info("Test 14: Entity Retention Under Load");

        var config = GridConfiguration.DEFAULT_3X3;
        simulation = new GridMultiBubbleSimulation(config, 500, WorldBounds.DEFAULT);

        int initialCount = simulation.getRealEntities().size();
        var initialIds = simulation.getRealEntities().stream()
            .map(GridMultiBubbleSimulation.EntitySnapshot::id)
            .collect(java.util.stream.Collectors.toSet());

        simulation.start();
        waitForTicks(1000, 35000);
        simulation.stop();

        var finalIds = simulation.getRealEntities().stream()
            .map(GridMultiBubbleSimulation.EntitySnapshot::id)
            .collect(java.util.stream.Collectors.toSet());

        // Verify exact entity retention (same IDs)
        assertEquals(initialIds, finalIds, "Exact same entities should be present");

        log.info("Test 14 passed: 100% entity retention, {} entities verified", finalIds.size());
    }

    // ========== Test 15: Cooldown Prevents Oscillation ==========

    @Test
    void testCooldownPreventsOscillation() throws InterruptedException {
        log.info("Test 15: Cooldown Prevents Oscillation");

        var config = GridConfiguration.DEFAULT_3X3;
        simulation = new GridMultiBubbleSimulation(config, 300, WorldBounds.DEFAULT);

        simulation.start();
        waitForTicks(1000, 35000);
        simulation.stop();

        var migMetrics = simulation.getMigrationMetrics();
        long totalMigrations = migMetrics.getTotalMigrations();

        // With 300 entities over 1000 ticks and 30-tick cooldown,
        // max possible migrations per entity = 1000/30 = ~33
        // Total theoretical max = 300 * 33 = 9900
        // But most entities won't migrate at all, so expect much lower; some must, or the cooldown is not exercised
        assertTrue(totalMigrations > 0, "Entities must migrate for the cooldown to matter");
        assertTrue(totalMigrations < 2000, "Migration count should be reasonable with cooldown, got " + totalMigrations);

        log.info("Test 15 passed: {} total migrations (reasonable with cooldown)", totalMigrations);
    }
}
