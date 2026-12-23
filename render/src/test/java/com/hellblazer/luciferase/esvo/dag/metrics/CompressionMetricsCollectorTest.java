/*
 * Copyright (c) 2024 Hal Hildebrand. All rights reserved.
 */

package com.hellblazer.luciferase.esvo.dag.metrics;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.dag.CompressionStrategy;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.dag.HashAlgorithm;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test-first implementation of CompressionMetricsCollector - compression performance tracking.
 *
 * @author hal.hildebrand
 */
class CompressionMetricsCollectorTest {

    @Test
    void testInitialState() {
        var collector = new CompressionMetricsCollector();
        var summary = collector.getSummary();

        assertEquals(0, summary.totalCompressions());
        assertEquals(0L, summary.totalTimeMs());
        assertEquals(0.0, summary.averageTimeMs(), 0.01);
        assertEquals(0L, summary.minTimeMs());
        assertEquals(0L, summary.maxTimeMs());
    }

    @Test
    void testRecordSingleCompression() throws Exception {
        var collector = new CompressionMetricsCollector();
        var octree = createSimpleOctree();
        var result = DAGBuilder.from(octree)
            .withHashAlgorithm(HashAlgorithm.SHA256)
            .withCompressionStrategy(CompressionStrategy.BALANCED)
            .withValidation(false)
            .build();

        collector.recordCompression(octree, result);

        var summary = collector.getSummary();
        assertEquals(1, summary.totalCompressions());
        var buildMs = result.getMetadata().buildTime().toMillis();
        assertEquals(buildMs, summary.totalTimeMs());
        assertEquals(buildMs, summary.averageTimeMs(), 0.0);
        assertEquals(buildMs, summary.minTimeMs());
        assertEquals(buildMs, summary.maxTimeMs());
    }

    @Test
    void testRecordMultipleCompressions() throws Exception {
        var collector = new CompressionMetricsCollector();
        var buildMs = new java.util.ArrayList<Long>();

        for (int i = 0; i < 5; i++) {
            var octree = createSimpleOctree();
            var result = DAGBuilder.from(octree)
                .withHashAlgorithm(HashAlgorithm.SHA256)
                .withCompressionStrategy(CompressionStrategy.BALANCED)
                .withValidation(false)
                .build();
            collector.recordCompression(octree, result);
            buildMs.add(result.getMetadata().buildTime().toMillis());
        }

        var summary = collector.getSummary();
        assertEquals(5, summary.totalCompressions());
        var total = buildMs.stream().mapToLong(Long::longValue).sum();
        assertEquals(total, summary.totalTimeMs());
        assertEquals(total / 5.0, summary.averageTimeMs(), 1e-9);
        assertEquals(java.util.Collections.min(buildMs), summary.minTimeMs());
        assertEquals(java.util.Collections.max(buildMs), summary.maxTimeMs());
    }

    @Test
    void testTimingMeasurement() throws Exception {
        var collector = new CompressionMetricsCollector();
        var octree = createSimpleOctree();

        var startTime = System.nanoTime();
        var result = DAGBuilder.from(octree)
            .withHashAlgorithm(HashAlgorithm.SHA256)
            .withCompressionStrategy(CompressionStrategy.BALANCED)
            .withValidation(false)
            .build();
        var endTime = System.nanoTime();

        collector.recordCompression(octree, result);

        var summary = collector.getSummary();
        var recordedTimeMs = summary.totalTimeMs();
        var actualTimeMs = (endTime - startTime) / 1_000_000;

        // Recorded time should be approximately equal to actual time
        assertTrue(Math.abs(recordedTimeMs - actualTimeMs) < 100); // Within 100ms tolerance
    }

    @Test
    void testMinMaxTracking() throws Exception {
        var collector = new CompressionMetricsCollector();

        // First compression (small)
        var octree1 = createSimpleOctree();
        var result1 = DAGBuilder.from(octree1)
            .withHashAlgorithm(HashAlgorithm.SHA256)
            .withCompressionStrategy(CompressionStrategy.BALANCED)
            .withValidation(false)
            .build();
        collector.recordCompression(octree1, result1);

        var firstMin = collector.getSummary().minTimeMs();
        var firstMax = collector.getSummary().maxTimeMs();

        // Second compression (force different timing by adding work)
        Thread.sleep(5); // Small delay to ensure different timing
        var octree2 = createLargerOctree();
        var result2 = DAGBuilder.from(octree2)
            .withHashAlgorithm(HashAlgorithm.SHA256)
            .withCompressionStrategy(CompressionStrategy.BALANCED)
            .withValidation(false)
            .build();
        collector.recordCompression(octree2, result2);

        var summary = collector.getSummary();
        assertTrue(summary.minTimeMs() <= firstMin); // Min stays same or decreases
        assertTrue(summary.maxTimeMs() >= firstMax); // Max stays same or increases
    }

    @Test
    void testAverageCalculation() throws Exception {
        var collector = new CompressionMetricsCollector();

        long totalExpected = 0;
        int count = 10;

        for (int i = 0; i < count; i++) {
            var octree = createSimpleOctree();
            var startTime = System.nanoTime();
            var result = DAGBuilder.from(octree)
                .withHashAlgorithm(HashAlgorithm.SHA256)
                .withCompressionStrategy(CompressionStrategy.BALANCED)
                .withValidation(false)
                .build();
            var endTime = System.nanoTime();
            totalExpected += (endTime - startTime) / 1_000_000;

            collector.recordCompression(octree, result);
        }

        var summary = collector.getSummary();
        var actualAvg = summary.averageTimeMs();

        // Average should be calculated correctly (total / count)
        assertEquals((double) summary.totalTimeMs() / count, actualAvg, 0.01);
    }

    @Test
    void testGetAllMetrics() throws Exception {
        var collector = new CompressionMetricsCollector();

        var buildTimes = new java.util.ArrayList<java.time.Duration>();

        for (int i = 0; i < 3; i++) {
            var octree = createSimpleOctree();
            var result = DAGBuilder.from(octree)
                .withHashAlgorithm(HashAlgorithm.SHA256)
                .withCompressionStrategy(CompressionStrategy.BALANCED)
                .withValidation(false)
                .build();
            collector.recordCompression(octree, result);
            buildTimes.add(result.getMetadata().buildTime());
        }

        var allMetrics = collector.getAllMetrics();
        assertEquals(3, allMetrics.size());
        assertEquals(buildTimes, allMetrics.stream().map(m -> m.buildTime()).toList(), "in the order recorded");

        // Each metric should have valid data
        for (var metric : allMetrics) {
            assertTrue(metric.sourceNodeCount() > 0);
            assertNotNull(metric.strategy());
        }
    }

    @Test
    void testResetFunctionality() throws Exception {
        var collector = new CompressionMetricsCollector();

        for (int i = 0; i < 3; i++) {
            var octree = createSimpleOctree();
            var result = DAGBuilder.from(octree)
                .withHashAlgorithm(HashAlgorithm.SHA256)
                .withCompressionStrategy(CompressionStrategy.BALANCED)
                .withValidation(false)
                .build();
            collector.recordCompression(octree, result);
        }

        collector.reset();

        var summary = collector.getSummary();
        assertEquals(0, summary.totalCompressions());
        assertEquals(0L, summary.totalTimeMs());
        assertEquals(0, collector.getAllMetrics().size());
    }

    @Test
    void testConcurrentRecording() throws Exception {
        var collector = new CompressionMetricsCollector();
        var executor = Executors.newFixedThreadPool(10);
        var latch = new CountDownLatch(20);

        for (int i = 0; i < 20; i++) {
            executor.submit(() -> {
                try {
                    var octree = createSimpleOctree();
                    var result = DAGBuilder.from(octree)
                        .withHashAlgorithm(HashAlgorithm.SHA256)
                        .withCompressionStrategy(CompressionStrategy.BALANCED)
                        .withValidation(false)
                        .build();
                    collector.recordCompression(octree, result);
                } catch (Exception e) {
                    fail("Compression failed: " + e.getMessage());
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(30, TimeUnit.SECONDS));
        executor.shutdown();
        assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));

        var summary = collector.getSummary();
        assertEquals(20, summary.totalCompressions());
        assertEquals(20, collector.getAllMetrics().size());
    }

    @Test
    void testCompressionRatioTracking() throws Exception {
        var collector = new CompressionMetricsCollector();
        var octree = createSimpleOctree();
        var result = DAGBuilder.from(octree)
            .withHashAlgorithm(HashAlgorithm.SHA256)
            .withCompressionStrategy(CompressionStrategy.BALANCED)
            .withValidation(false)
            .build();

        collector.recordCompression(octree, result);

        var metrics = collector.getAllMetrics().get(0);
        assertTrue(metrics.compressionRatio() > 0);
    }

    @Test
    void testStrategyRecording() throws Exception {
        var collector = new CompressionMetricsCollector();
        var octree = createSimpleOctree();
        var result = DAGBuilder.from(octree)
            .withHashAlgorithm(HashAlgorithm.SHA256)
            .withCompressionStrategy(CompressionStrategy.BALANCED)
            .withValidation(false)
            .build();

        collector.recordCompression(octree, result);

        var metrics = collector.getAllMetrics().get(0);
        assertTrue(metrics.strategy().contains("HASH"));
    }

    @Test
    void testNullSourceOctreeHandling() throws Exception {
        var collector = new CompressionMetricsCollector();
        var result = createSimpleDAGResult();
        assertThrows(NullPointerException.class, () -> {
            collector.recordCompression(null, result);
        });
    }

    @Test
    void testNullResultHandling() throws Exception {
        var collector = new CompressionMetricsCollector();
        var octree = createSimpleOctree();
        assertThrows(NullPointerException.class, () -> {
            collector.recordCompression(octree, null);
        });
    }

    @Test
    void testInjectedClockPinsTimestamp() throws Exception {
        // TDD acceptance criterion: with an injected Clock.fixed, every emitted CompressionMetrics
        // record must carry exactly the fixed time — deterministic, not wall-clock-dependent.
        long fixedTime = 42_000L;
        var collector = new CompressionMetricsCollector(Clock.fixed(fixedTime));
        var octree = createSimpleOctree();
        var result = DAGBuilder.from(octree)
            .withHashAlgorithm(HashAlgorithm.SHA256)
            .withCompressionStrategy(CompressionStrategy.BALANCED)
            .withValidation(false)
            .build();

        collector.recordCompression(octree, result);

        var metrics = collector.getAllMetrics().get(0);
        assertEquals(fixedTime, metrics.timestamp(),
                     "timestamp must equal injected clock time, not wall-clock time");
    }

    @Test
    void testSetClockChangesSubsequentTimestamps() throws Exception {
        // Verifies that setClock() (runtime setter) also routes through the injected clock.
        long firstTime  = 100L;
        long secondTime = 200L;
        var collector = new CompressionMetricsCollector(Clock.fixed(firstTime));

        var octree = createSimpleOctree();
        var result = DAGBuilder.from(octree)
            .withHashAlgorithm(HashAlgorithm.SHA256)
            .withCompressionStrategy(CompressionStrategy.BALANCED)
            .withValidation(false)
            .build();
        collector.recordCompression(octree, result);

        collector.setClock(Clock.fixed(secondTime));
        var octree2 = createSimpleOctree();
        var result2 = DAGBuilder.from(octree2)
            .withHashAlgorithm(HashAlgorithm.SHA256)
            .withCompressionStrategy(CompressionStrategy.BALANCED)
            .withValidation(false)
            .build();
        collector.recordCompression(octree2, result2);

        var all = collector.getAllMetrics();
        assertEquals(firstTime,  all.get(0).timestamp(), "first record should carry first fixed time");
        assertEquals(secondTime, all.get(1).timestamp(), "second record should carry second fixed time");
    }

    // Helper methods
    private ESVOOctreeData createSimpleOctree() {
        var nodes = new ESVONodeUnified[3];

        nodes[0] = new ESVONodeUnified();
        nodes[0].setChildMask(0b10000001);
        nodes[0].setChildPtr(1);

        nodes[1] = new ESVONodeUnified();
        nodes[1].setChildMask(0);
        nodes[1].setLeafMask(0xFF);

        nodes[2] = new ESVONodeUnified();
        nodes[2].setChildMask(0);
        nodes[2].setLeafMask(0xFF);

        return ESVOOctreeData.fromNodes(nodes);
    }

    private ESVOOctreeData createLargerOctree() {
        var nodes = new ESVONodeUnified[10];

        for (int i = 0; i < 10; i++) {
            nodes[i] = new ESVONodeUnified();
            nodes[i].setChildMask(0);
            nodes[i].setLeafMask(0xFF);
        }

        return ESVOOctreeData.fromNodes(nodes);
    }

    private com.hellblazer.luciferase.esvo.dag.DAGOctreeData createSimpleDAGResult() throws Exception {
        var octree = createSimpleOctree();
        return DAGBuilder.from(octree)
            .withHashAlgorithm(HashAlgorithm.SHA256)
            .withCompressionStrategy(CompressionStrategy.BALANCED)
            .withValidation(false)
            .build();
    }
}
