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
package com.hellblazer.luciferase.esvo.gpu.beam;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import com.hellblazer.luciferase.esvo.gpu.profiler.GPUPerformanceProfiler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.hellblazer.luciferase.esvo.gpu.profiler.PerformanceMetrics;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TDD Tests for StreamCPerformanceEvaluation - Phase 4.2 P2
 *
 * Tests the performance evaluation workflow that collects baseline, optimized, and coherence metrics.
 *
 * @author hal.hildebrand
 */
@DisplayName("Stream C: Performance Evaluation Workflow")
class StreamCPerformanceEvaluationTest {

    private StreamCPerformanceEvaluation evaluation;
    private DAGOctreeData testDag;

    @BeforeEach
    void setUp() {
        evaluation = new StreamCPerformanceEvaluation();
        testDag = createTestDAG();
    }

    /**
     * Test 1: Evaluate with mock mode - collect all metrics
     */
    @Test
    @DisplayName("Collect baseline, optimized, and coherence metrics in mock mode")
    void testEvaluate_MockMode() {
        var rayCount = 100_000;

        var result = evaluation.evaluate(testDag, rayCount, true);

        assertNotNull(result, "Evaluation result should not be null");
        assertNotNull(result.baseline(), "Baseline metrics should be collected");
        assertNotNull(result.optimized(), "Optimized metrics should be collected");
        assertNotNull(result.coherence(), "Coherence metrics should be collected");

        // Verify ray count
        assertEquals(rayCount, result.baseline().rayCount(), "Baseline ray count should match");
        assertEquals(rayCount, result.optimized().rayCount(), "Optimized ray count should match");
    }

    /**
     * Test 2: Verify baseline metrics are reasonable
     */
    @Test
    @DisplayName("Baseline metrics should be reasonable (higher latency than optimized)")
    void testEvaluate_BaselineMetricsReasonable() {
        var result = evaluation.evaluate(testDag, 100_000, true);

        var baseline = result.baseline();

        assertTrue(baseline.latencyMicroseconds() > 0, "Baseline latency should be positive");
        assertTrue(baseline.throughputRaysPerMicrosecond() > 0, "Baseline throughput should be positive");
        assertTrue(baseline.gpuOccupancyPercent() > 0, "Baseline occupancy should be positive");
        assertTrue(baseline.gpuOccupancyPercent() <= 100, "Baseline occupancy should be <= 100%");
    }

    /**
     * Test 3: Verify optimized metrics show improvement
     */
    @Test
    @DisplayName("Optimized metrics should show improvement over baseline")
    void testEvaluate_OptimizedShowsImprovement() {
        var result = evaluation.evaluate(testDag, 100_000, true);

        var baseline = result.baseline();
        var optimized = result.optimized();

        // Optimized should be faster (lower latency)
        assertTrue(optimized.latencyMicroseconds() < baseline.latencyMicroseconds(),
                   "Optimized latency should be lower than baseline");

        // Optimized should have higher throughput
        assertTrue(optimized.throughputRaysPerMicrosecond() > baseline.throughputRaysPerMicrosecond(),
                   "Optimized throughput should be higher than baseline");

        // Optimized should have cache hits
        assertTrue(optimized.cacheHitRate() > 0, "Optimized should have cache hits");
        assertEquals(0, baseline.cacheHitRate(), "Baseline should have no cache");
    }

    /**
     * Test 4: the score is 1 - distinct nodes / visits. Every ray meets the tree and records the root and one leaf.
     */
    @Test
    @DisplayName("Coherence of the generated rays against a tree of eight different leaves")
    void testEvaluate_CoherenceMetricsValid() {
        var dag = createDistinctLeafDAG();

        // 2 x 2 rays go through the four front octants: root and four leaves over 8 visits
        assertCoherence(dag, 4, 5, 8, 0.375);
        assertCoherence(dag, 100, 5, 200, 0.975);
        // Counts that are not squares take seeded rays for the remainder; all of them meet the tree
        assertCoherence(dag, 5, 5, 10, 0.5);
        assertCoherence(dag, 7, 5, 14, 1.0 - 5.0 / 14);
        assertCoherence(dag, 100_000, 5, 200_000, 1.0 - 5.0 / 200_000);

        // The share of visits made to nodes another ray also visits: the root only, then every node
        assertEquals(0.5, sharing(dag, 4), 1e-9);
        assertEquals(0.7, sharing(dag, 5), 1e-9, "the fifth ray doubles up one leaf");
        assertEquals(1.0, sharing(dag, 100), 1e-9);
        assertEquals(sharing(dag, 7), sharing(dag, 7), "the remainder rays are seeded");
    }

    private double sharing(DAGOctreeData dag, int rayCount) {
        return evaluation.evaluate(dag, rayCount, true).coherence().upperLevelSharingPercent();
    }

    private void assertCoherence(DAGOctreeData dag, int rayCount, int uniqueNodes, int totalVisits, double score) {
        var coherence = evaluation.evaluate(dag, rayCount, true).coherence();

        assertEquals(totalVisits, coherence.totalNodeVisits(), rayCount + " rays");
        assertEquals(uniqueNodes, coherence.uniqueNodesVisited(), rayCount + " rays");
        assertEquals(score, coherence.coherenceScore(), 1e-9, rayCount + " rays");
    }

    /**
     * Test 5: Different ray counts scale correctly
     */
    @Test
    @DisplayName("Latency should scale with ray count")
    void testEvaluate_RayCountScaling() {
        var result100K = evaluation.evaluate(testDag, 100_000, true);
        var result1M = evaluation.evaluate(testDag, 1_000_000, true);

        var latency100K = result100K.optimized().latencyMicroseconds();
        var latency1M = result1M.optimized().latencyMicroseconds();

        // 1M rays should take approximately 10x longer than 100K rays
        var scaleFactor = latency1M / latency100K;
        assertTrue(scaleFactor > 8.0 && scaleFactor < 12.0,
                   "Latency should scale roughly linearly (scale factor: " + scaleFactor + ")");
    }

    /**
     * Test 6: Null DAG should throw exception
     */
    @Test
    @DisplayName("Null DAG should throw IllegalArgumentException")
    void testEvaluate_NullDAG() {
        assertThrows(IllegalArgumentException.class,
                     () -> evaluation.evaluate(null, 100_000, true),
                     "Null DAG should throw exception");
    }

    /**
     * Test 7: Invalid ray count should throw exception
     */
    @Test
    @DisplayName("Invalid ray count should throw IllegalArgumentException")
    void testEvaluate_InvalidRayCount() {
        assertThrows(IllegalArgumentException.class,
                     () -> evaluation.evaluate(testDag, 0, true),
                     "Zero ray count should throw exception");

        assertThrows(IllegalArgumentException.class,
                     () -> evaluation.evaluate(testDag, -1000, true),
                     "Negative ray count should throw exception");
    }

    /**
     * Test 8: Evaluation result provides all necessary data
     */
    @Test
    @DisplayName("EvaluationResult should provide complete data")
    void testEvaluationResult_CompleteData() {
        var result = evaluation.evaluate(testDag, 100_000, true);

        // All three components should be present
        assertNotNull(result.baseline(), "Baseline should be present");
        assertNotNull(result.optimized(), "Optimized should be present");
        assertNotNull(result.coherence(), "Coherence should be present");

        // Verify data consistency
        assertEquals(result.baseline().rayCount(), result.optimized().rayCount(),
                     "Baseline and optimized should use same ray count");
    }

    /**
     * Test 9: Evaluation with custom profiler
     */
    @Test
    @DisplayName("Evaluation should work with custom profiler")
    void testEvaluate_CustomProfiler() {
        var calls = new java.util.ArrayList<String>();
        var customProfiler = new GPUPerformanceProfiler() {
            @Override
            public PerformanceMetrics profileBaseline(DAGOctreeData dag, int rayCount, boolean mockMode) {
                calls.add("baseline " + rayCount);
                return super.profileBaseline(dag, rayCount, mockMode);
            }

            @Override
            public PerformanceMetrics profileOptimized(DAGOctreeData dag, int rayCount, boolean mockMode) {
                calls.add("optimized " + rayCount);
                return super.profileOptimized(dag, rayCount, mockMode);
            }
        };
        var customEvaluation = new StreamCPerformanceEvaluation(customProfiler);

        var result = customEvaluation.evaluate(testDag, 100_000, true);

        assertEquals(java.util.List.of("baseline 100000", "optimized 100000"), calls);
        assertEquals(100_000, result.optimized().rayCount());
    }

    /**
     * Test 10: Repeated evaluations should be consistent
     */
    @Test
    @DisplayName("Repeated evaluations should produce consistent results")
    void testEvaluate_ConsistentResults() {
        var result1 = evaluation.evaluate(testDag, 100_000, true);
        var result2 = evaluation.evaluate(testDag, 100_000, true);

        // Results should be similar (within 10% variance due to random noise)
        var latencyDiff = Math.abs(result1.optimized().latencyMicroseconds()
                                   - result2.optimized().latencyMicroseconds());
        var avgLatency = (result1.optimized().latencyMicroseconds()
                         + result2.optimized().latencyMicroseconds()) / 2.0;

        assertTrue(latencyDiff / avgLatency < 0.15,
                   "Repeated evaluations should be consistent (within 15% variance)");
    }

    // Helper methods

    private DAGOctreeData createDistinctLeafDAG() {
        var octree = new ESVOOctreeData(16);
        var root = new ESVONodeUnified();
        root.setValid(true);
        root.setChildMask(0xFF);
        root.setChildPtr(1);
        octree.setNode(0, root);
        for (int i = 0; i < 8; i++) {
            var leaf = new ESVONodeUnified();
            leaf.setValid(true);
            leaf.setChildMask(0);
            leaf.setContourMask(i + 1);     // makes each leaf different, so none are shared
            octree.setNode(i + 1, leaf);
        }
        return DAGBuilder.from(octree).build();
    }

    private DAGOctreeData createTestDAG() {
        // Create minimal test DAG for evaluation
        // Create simple 2-level SVO (root + 8 leaf children), then convert to DAG
        var octree = new ESVOOctreeData(16);

        // Root node at index 0
        var root = new ESVONodeUnified();
        root.setValid(true);
        root.setChildMask(0xFF); // All 8 children present
        root.setChildPtr(1); // Children start at index 1
        octree.setNode(0, root);

        // Create 8 leaf children (indices 1-8)
        for (int i = 0; i < 8; i++) {
            var leaf = new ESVONodeUnified();
            leaf.setValid(true);
            leaf.setChildMask(0); // No children (leaf)
            octree.setNode(i + 1, leaf);
        }

        // Convert SVO to DAG
        return DAGBuilder.from(octree).build();
    }
}
