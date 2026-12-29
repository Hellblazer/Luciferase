/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.ArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static com.hellblazer.luciferase.simulation.viz.render.TestUtils.awaitBuilds;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for Phase 2 wiring: RegionBuilder and RegionCache integration
 * with AdaptiveRegionManager and RenderingServer.
 *
 * @author hal.hildebrand
 */
class BuildIntegrationTest {

    private RenderingServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void testEntityUpdateTriggersScheduleBuild() throws Exception {
        // Create and start server (wires builder/cache automatically)
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        var regionManager = server.getRegionManager();
        var builder = server.getRegionBuilder();
        var cache = server.getRegionCache();

        assertNotNull(builder, "Builder should be created on start");

        regionManager.updateEntity("entity1", 100.0f, 100.0f, 100.0f, "PREY");
        var region = regionManager.regionForPosition(100.0f, 100.0f, 100.0f);
        regionManager.scheduleBuild(region, true);

        TestUtils.awaitCondition(() -> cache.get(new RegionCache.CacheKey(region, 0)).isPresent(),
                                 "the scheduled build of the entity's region cached", Duration.ofSeconds(10));
        assertEquals(1, builder.getTotalBuilds());
    }

    @Test
    void testCacheHitSkipsBuild() throws Exception {
        // Create and start server
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        var regionManager = server.getRegionManager();
        var builder = server.getRegionBuilder();
        var cache = server.getRegionCache();

        assertNotNull(builder, "Builder should be created");
        assertNotNull(cache, "Cache should be created");

        // Add entity and trigger initial build
        regionManager.updateEntity("entity1", 100.0f, 100.0f, 100.0f, "PREY");
        var region = regionManager.regionForPosition(100.0f, 100.0f, 100.0f);

        // Capture build count BEFORE scheduling to avoid race with fast async completion
        int initialBuilds = builder.getTotalBuilds();
        regionManager.scheduleBuild(region, true);

        // Wait for build to complete
        awaitBuilds(builder, initialBuilds + 1, Duration.ofSeconds(10));

        int buildsAfterFirst = builder.getTotalBuilds();
        assertTrue(buildsAfterFirst > initialBuilds, "Should have completed at least one build");

        // Wait for cache to be populated by the async whenComplete callback
        var cacheKey = new RegionCache.CacheKey(region, 0);
        TestUtils.awaitCondition(
            () -> cache.get(cacheKey).isPresent(),
            "region cached after first build",
            Duration.ofSeconds(10));
        assertTrue(cache.get(cacheKey).isPresent(), "Region should be cached");

        // Schedule another build for the same region - should skip due to cache hit
        regionManager.scheduleBuild(region, true);

        // The builder has one worker and runs in submission order, so a rebuild of the cached region
        // would have run before this second region's build
        regionManager.updateEntity("other", 600.0f, 600.0f, 600.0f, "PREY");
        var other = regionManager.regionForPosition(600.0f, 600.0f, 600.0f);
        regionManager.scheduleBuild(other, true);
        TestUtils.awaitCondition(() -> cache.get(new RegionCache.CacheKey(other, 0)).isPresent(),
                                 "the second region cached", Duration.ofSeconds(10));

        assertEquals(buildsAfterFirst + 1, builder.getTotalBuilds(),
                    "Should not trigger new build for cached region");
    }

    @Test
    void testDirtyRegionInvalidatesCacheAndRebuilds() throws Exception {
        // Create and start server
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        var regionManager = server.getRegionManager();
        var builder = server.getRegionBuilder();
        var cache = server.getRegionCache();

        // Add entity and build
        regionManager.updateEntity("entity1", 100.0f, 100.0f, 100.0f, "PREY");
        var region = regionManager.regionForPosition(100.0f, 100.0f, 100.0f);
        var regionState = regionManager.getRegionState(region);

        // Capture build count BEFORE scheduling to avoid race with fast async completion
        int initialBuilds = builder.getTotalBuilds();
        long initialBuildVersion = regionState.buildVersion().get();
        regionManager.scheduleBuild(region, true);

        // Wait for first build to fully complete, including the entire whenComplete callback.
        // buildVersion increments LAST in the callback (after cache.put and dirty.set),
        // so waiting for it ensures the full callback has finished.
        awaitBuilds(builder, initialBuilds + 1, Duration.ofSeconds(10));
        TestUtils.awaitCondition(
            () -> regionState.buildVersion().get() > initialBuildVersion,
            "build version incremented after first build",
            Duration.ofSeconds(10));

        var cacheKey = new RegionCache.CacheKey(region, 0);
        assertTrue(cache.get(cacheKey).isPresent(), "Region should be cached after first build");

        int buildsAfterFirst = builder.getTotalBuilds();

        // Update entity (marks region dirty and increments modificationCount)
        regionManager.updateEntity("entity1", 105.0f, 105.0f, 105.0f, "PREY");

        // Verify region is dirty
        assertTrue(regionManager.dirtyRegions().contains(region),
                  "Region should be marked dirty after entity update");

        // Invalidate cache for dirty region
        cache.invalidate(cacheKey);

        // Schedule rebuild - should see cache miss and submit build
        regionManager.scheduleBuild(region, true);

        // Wait for second build to complete
        awaitBuilds(builder, buildsAfterFirst + 1, Duration.ofSeconds(10));

        // Should have triggered a new build
        int buildsAfterRebuild = builder.getTotalBuilds();
        assertTrue(buildsAfterRebuild > buildsAfterFirst,
                  "Should trigger rebuild for invalidated cache. Before: " + buildsAfterFirst +
                  ", After: " + buildsAfterRebuild);
    }

    @Test
    void testSetBuilder_backfillsDirtyRegions() throws Exception {
        // Create server WITHOUT starting (no builder/cache wired yet)
        var config = RenderingServerConfig.testing();
        var regionManager = new AdaptiveRegionManager(config);

        // Add entities to multiple regions BEFORE builder is wired
        // Testing config uses regionLevel=2 → 4 regions per axis, regionSize=256
        // Use coordinates that guarantee different regions:
        regionManager.updateEntity("entity1", 64.0f, 64.0f, 64.0f, "PREY");      // Region (0,0,0)
        regionManager.updateEntity("entity2", 300.0f, 300.0f, 300.0f, "PREDATOR"); // Region (1,1,1)
        regionManager.updateEntity("entity3", 600.0f, 600.0f, 600.0f, "PREY");    // Region (2,2,2)

        // All regions should be dirty
        var dirtyRegions = regionManager.dirtyRegions();
        assertTrue(dirtyRegions.size() >= 3,
                  "Should have at least 3 dirty regions, got: " + dirtyRegions.size());

        // Now create and wire builder/cache (S3: should trigger backfill)
        var builder = new RegionBuilder(config.build());

        var cache = new RegionCache(
            config.cache().maxCacheMemoryBytes(),
            Duration.ofMillis(30_000L)  // 30 second TTL
        );

        regionManager.setBuilder(builder);
        regionManager.setCache(cache);

        // Explicitly trigger backfill
        regionManager.backfillDirtyRegions();

        awaitBuilds(builder, 3, Duration.ofSeconds(10));

        // Should have queued or completed builds for dirty regions
        int totalBuilds = builder.getTotalBuilds();
        int queueDepth = builder.getQueueDepth();

        assertTrue(totalBuilds >= 3,
                  "Backfill should have completed 3 builds for 3 dirty regions. Total: " + totalBuilds +
                  ", Queue: " + queueDepth);

        // Cleanup
        builder.close();
        cache.close();
    }

    @Test
    void testFullPipeline_multipleEntitiesMultipleRegions() throws Exception {
        // Test full pipeline with 50 entities across 5 regions
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        var regionManager = server.getRegionManager();
        var builder = server.getRegionBuilder();
        var cache = server.getRegionCache();

        // Add 50 entities distributed across 5 regions
        // Testing config: regionLevel=2 -> 4 regions per axis, regionSize=256
        // Place entities in regions (0,0,0), (1,0,0), (0,1,0), (0,0,1), (1,1,0)
        for (int i = 0; i < 50; i++) {
            float x, y, z;
            int regionIndex = i % 5;
            switch (regionIndex) {
                case 0 -> { x = 64.0f; y = 64.0f; z = 64.0f; }      // Region (0,0,0)
                case 1 -> { x = 300.0f; y = 64.0f; z = 64.0f; }     // Region (1,0,0)
                case 2 -> { x = 64.0f; y = 300.0f; z = 64.0f; }     // Region (0,1,0)
                case 3 -> { x = 64.0f; y = 64.0f; z = 300.0f; }     // Region (0,0,1)
                default -> { x = 300.0f; y = 300.0f; z = 64.0f; }   // Region (1,1,0)
            }
            // Add slight offset to avoid exact duplicates
            x += (i / 5) * 10.0f;
            y += (i / 5) * 10.0f;

            String type = (i % 2 == 0) ? "PREY" : "PREDATOR";
            regionManager.updateEntity("entity" + i, x, y, z, type);
        }

        // Trigger builds for all 5 regions
        var allRegions = regionManager.getAllRegions();
        assertEquals(5, allRegions.size(), "Should have 5 distinct regions");

        int initialBuilds = builder.getTotalBuilds();
        for (var region : allRegions) {
            regionManager.scheduleBuild(region, true);
        }

        TestUtils.awaitCondition(
            () -> allRegions.stream().allMatch(r -> cache.get(new RegionCache.CacheKey(r, 0)).isPresent()),
            "all 5 regions cached", Duration.ofSeconds(10));

        // Verify all 5 regions are cached
        int cachedRegions = 0;
        for (var region : allRegions) {
            var cacheKey = new RegionCache.CacheKey(region, 0);
            if (cache.get(cacheKey).isPresent()) {
                cachedRegions++;
            }
        }
        assertEquals(5, cachedRegions, "All 5 regions should be cached");

        // Verify builder metrics
        int totalBuilds = builder.getTotalBuilds();
        int buildsCompleted = totalBuilds - initialBuilds;
        assertTrue(buildsCompleted > 0, "Should have completed at least 1 build, got: " + buildsCompleted);
        assertEquals(0, builder.getFailedBuilds(), "Should have no failed builds");

        // Verify cache stats. They read the weight as Caffeine last recorded it, which it does some time after a put, so
        // bring it up to date first.
        cache.getUnpinnedMemoryBytes(true);
        var stats = cache.getStats();
        assertTrue(stats.totalCount() >= 5, "Cache should have at least 5 regions");
        assertTrue(stats.memoryPressure() > 0.0, "Memory pressure should be non-zero");
    }

    @Test
    @Tag("performance")
    void testPerformanceGate_buildLatencyP50Under50ms() throws Exception {
        // Performance gate: P50 build latency < 50ms
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        var regionManager = server.getRegionManager();
        var builder = server.getRegionBuilder();
        var cache = server.getRegionCache();

        // Run 20 builds to get P50 measurement
        // Use different regions to avoid cache hits
        long[] buildTimes = new long[20];

        for (int i = 0; i < 20; i++) {
            // Spread entities across different regions (regionSize=256)
            float x = 100.0f + ((i % 4) * 300.0f);
            float y = 100.0f + ((i / 4) * 300.0f);
            float z = 64.0f;

            regionManager.updateEntity("entity" + i, x, y, z, "PREY");
            var region = regionManager.regionForPosition(x, y, z);

            // Invalidate cache to force rebuild
            var cacheKey = new RegionCache.CacheKey(region, 0);
            cache.invalidate(cacheKey);

            int buildsBefore = builder.getTotalBuilds();
            long startNs = System.nanoTime();

            regionManager.scheduleBuild(region, true);
            awaitBuilds(builder, buildsBefore + 1, Duration.ofSeconds(1), 1); // 1ms polling

            buildTimes[i] = (System.nanoTime() - startNs) / 1_000_000; // Convert to ms
        }

        // Calculate P50 (median)
        java.util.Arrays.sort(buildTimes);
        long p50 = buildTimes[10]; // 50th percentile

        assertTrue(p50 < 50,
            "P50 build latency should be < 50ms, got: " + p50 + "ms");
    }

    @Test
    @Tag("performance")
    void testPerformanceGate_buildLatencyP99Under200ms() throws Exception {
        // Performance gate: P99 build latency < 200ms
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        var regionManager = server.getRegionManager();
        var builder = server.getRegionBuilder();
        var cache = server.getRegionCache();

        // Run 100 builds to get accurate P99 measurement
        // Use fewer unique regions and accept some cache hits
        long[] buildTimes = new long[100];

        for (int i = 0; i < 100; i++) {
            // Spread across 10 different regions (regionSize=256)
            int regionIndex = i % 10;
            float x = 100.0f + ((regionIndex % 4) * 300.0f);
            float y = 100.0f + ((regionIndex / 4) * 300.0f);
            float z = 64.0f;

            regionManager.updateEntity("entity" + i, x, y, z, "PREY");
            var region = regionManager.regionForPosition(x, y, z);

            // Invalidate cache to force rebuild
            var cacheKey = new RegionCache.CacheKey(region, 0);
            cache.invalidate(cacheKey);

            int buildsBefore = builder.getTotalBuilds();
            long startNs = System.nanoTime();

            regionManager.scheduleBuild(region, true);
            awaitBuilds(builder, buildsBefore + 1, Duration.ofSeconds(1), 1); // 1ms polling

            buildTimes[i] = (System.nanoTime() - startNs) / 1_000_000; // Convert to ms
        }

        // Calculate P99 (99th percentile)
        java.util.Arrays.sort(buildTimes);
        long p99 = buildTimes[98]; // 99th percentile (0-indexed)

        assertTrue(p99 < 200,
            "P99 build latency should be < 200ms, got: " + p99 + "ms");
    }

    @Test
    void testGracefulDegradation_queueSaturation() throws Exception {
        // Test graceful degradation under queue saturation (M4)
        var config = RenderingServerConfig.testing();
        server = new RenderingServer(config);
        server.start();

        var regionManager = server.getRegionManager();
        var builder = server.getRegionBuilder();
        var cache = server.getRegionCache();
        int maxDepth = config.build().maxQueueDepth();

        // hold the only worker, so that the queue fills
        var release = new CountDownLatch(1);
        builder.afterClaimHook = () -> {
            try {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        // one entity in each of the 64 regions, more than the queue holds
        var regions = new ArrayList<RegionId>();
        for (int i = 0; i < 64; i++) {
            float x = 128.0f + 256.0f * (i % 4);
            float y = 128.0f + 256.0f * ((i / 4) % 4);
            float z = 128.0f + 256.0f * (i / 16);
            regionManager.updateEntity("entity" + i, x, y, z, "PREY");
            regions.add(regionManager.regionForPosition(x, y, z));
        }
        assertTrue(regions.size() > maxDepth);

        // a rejected build never reaches the caller as an exception
        regions.forEach(region -> regionManager.scheduleBuild(region, true));
        assertEquals(maxDepth, builder.getQueueDepth(), "the queue holds its maximum and no more");

        release.countDown();
        TestUtils.awaitCondition(() -> builder.getQueueDepth() == 0, "the queue drained", Duration.ofSeconds(10));
        assertEquals(0, builder.getFailedBuilds());

        // a rejected region builds when asked for again
        var rejected = regions.get(regions.size() - 1);
        regionManager.scheduleBuild(rejected, true);
        TestUtils.awaitCondition(() -> cache.get(new RegionCache.CacheKey(rejected, 0)).isPresent(),
                                 "the rejected region built after saturation", Duration.ofSeconds(10));
    }

    @Test
    void testCircuitBreakerBehavior_directStateTesting() throws Exception {
        // Integration test for circuit breaker behavior using CircuitBreakerState directly
        // This verifies the core circuit breaker logic that RegionBuilder uses
        var breaker = new RegionBuilder.CircuitBreakerState();
        var testClock = new com.hellblazer.luciferase.common.time.TestClock(1_000_000L);
        testClock.setTime(1000L);

        // Circuit breaker config from testing: 10s timeout, 3 failure threshold
        long timeoutMs = 10_000L;
        int failureThreshold = 3;

        // Initially circuit breaker should be closed
        assertFalse(breaker.isOpen(testClock.currentTimeMillis(), timeoutMs, failureThreshold),
                   "Circuit breaker should be closed initially");

        // Record 3 consecutive failures
        breaker.recordFailure(testClock.currentTimeMillis());
        testClock.setTime(2000L);
        breaker.recordFailure(testClock.currentTimeMillis());
        testClock.setTime(3000L);
        breaker.recordFailure(testClock.currentTimeMillis());

        // Verify 3 failures recorded
        assertEquals(3, breaker.getConsecutiveFailures(), "Should have 3 consecutive failures");

        // Circuit breaker should now be open (within timeout window)
        testClock.setTime(4000L);
        assertTrue(breaker.isOpen(testClock.currentTimeMillis(), timeoutMs, failureThreshold),
                  "Circuit breaker should be open after 3 failures");

        // Still open at 9 seconds (within 10s timeout)
        testClock.setTime(12_000L); // 9 seconds after last failure (at 3000L)
        assertTrue(breaker.isOpen(testClock.currentTimeMillis(), timeoutMs, failureThreshold),
                  "Circuit breaker should still be open within timeout period");

        // Circuit breaker should close after timeout
        testClock.setTime(14_000L); // 11 seconds after last failure (exceeds 10s timeout)
        assertFalse(breaker.isOpen(testClock.currentTimeMillis(), timeoutMs, failureThreshold),
                   "Circuit breaker should close after timeout period");
    }

    @Test
    void testCircuitBreakerIntegration_verifyWiring() throws Exception {
        // Integration test to verify circuit breaker is properly wired in RegionBuilder
        var config = RenderingServerConfig.testing(); // 10s timeout, 3 failure threshold
        server = new RenderingServer(config);
        server.start();

        var builder = server.getRegionBuilder();
        assertNotNull(builder, "Builder should be created");

        // Verify builder has circuit breaker infrastructure
        // (Actual circuit breaker behavior is tested in testCircuitBreakerBehavior_directStateTesting)

        // Submit a normal build and verify it works
        var regionManager = server.getRegionManager();
        regionManager.updateEntity("test-entity", 100.0f, 100.0f, 100.0f, "PREY");
        var region = regionManager.regionForPosition(100.0f, 100.0f, 100.0f);

        int initialBuilds = builder.getTotalBuilds();
        regionManager.scheduleBuild(region, true);

        awaitBuilds(builder, initialBuilds + 1, Duration.ofSeconds(2));

        assertTrue(builder.getTotalBuilds() > initialBuilds,
                  "Build should succeed (circuit breaker infrastructure operational)");
        assertEquals(0, builder.getFailedBuilds(),
                    "Should have no failed builds in normal operation");
    }

    @Test
    void testCircuitBreakerThreadSafety() throws Exception {
        // Thread safety test for CircuitBreakerState
        // Verifies concurrent recordFailure() calls don't lose updates
        var breaker = new RegionBuilder.CircuitBreakerState();
        var testClock = new com.hellblazer.luciferase.common.time.TestClock(1_000_000L);
        testClock.setTime(1000L);

        int numThreads = 10;
        int failuresPerThread = 100;
        int expectedTotalFailures = numThreads * failuresPerThread;

        var threads = new java.util.ArrayList<Thread>();
        var latch = new java.util.concurrent.CountDownLatch(1);

        // Spawn threads that will all record failures concurrently
        for (int i = 0; i < numThreads; i++) {
            var thread = new Thread(() -> {
                try {
                    latch.await();  // Wait for all threads to be ready
                    for (int j = 0; j < failuresPerThread; j++) {
                        breaker.recordFailure(testClock.currentTimeMillis());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            threads.add(thread);
            thread.start();
        }

        // Release all threads at once to maximize contention
        latch.countDown();

        // Wait for all threads to complete
        for (var thread : threads) {
            thread.join();
        }

        // Verify all failures were recorded (no lost updates)
        assertEquals(expectedTotalFailures, breaker.getConsecutiveFailures(),
                    "All concurrent recordFailure() calls should be counted (thread-safe)");
    }
}
