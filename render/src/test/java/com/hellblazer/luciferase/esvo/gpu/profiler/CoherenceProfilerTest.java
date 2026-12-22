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
package com.hellblazer.luciferase.esvo.gpu.profiler;

import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4.1 P1: Coherence Profiler Test Suite
 *
 * Tests detailed coherence analysis for GPU performance profiling.
 *
 * @author hal.hildebrand
 */
@DisplayName("CoherenceProfiler Tests")
class CoherenceProfilerTest {

    private CoherenceProfiler profiler;
    private DAGOctreeData testDAG;

    @BeforeEach
    void setUp() {
        profiler = new CoherenceProfiler();

        // Create test DAG (simple 2-level octree)
        var svo = TestOctreeFactory.createSimpleTestOctree();
        testDAG = DAGBuilder.from(svo).build();
    }

    @Test
    @DisplayName("Create coherence profiler")
    void testCreateProfiler() {
        // A new profiler has recorded nothing to report
        profiler.logCoherenceMetrics("new");
        assertNull(profiler.getStats("new"));
    }

    @Test
    @DisplayName("Analyze coherent ray batch")
    void testAnalyzeCoherentBatch() {
        // Create coherent rays (all pointing in same direction)
        var rays = createCoherentRays(100);

        var metrics = profiler.analyzeDetailed(rays, testDAG);

        assertTrue(metrics.coherenceScore() > 0.5, "Coherent rays should have high score");
        assertTrue(metrics.uniqueNodesVisited() > 0);
        assertTrue(metrics.totalNodeVisits() >= metrics.uniqueNodesVisited());
    }

    @Test
    @DisplayName("Analyze incoherent ray batch")
    void testAnalyzeIncoherentBatch() {
        var dag = eightDistinctLeaves();
        var oneRay = createRay(0.25f, 0.25f, -1.0f, 0.0f, 0.0f, 1.0f);
        var identical = new ESVORay[100];
        java.util.Arrays.fill(identical, oneRay);

        var coherent = profiler.analyzeDetailed(identical, dag);
        var spread = profiler.analyzeDetailed(createColumnRays(100), dag);

        // Each ray visits the root and the first leaf on its way: 200 visits for 100 rays
        assertEquals(200, coherent.totalNodeVisits());
        assertEquals(2, coherent.uniqueNodesVisited());
        assertEquals(198.0 / 200, coherent.coherenceScore(), 1e-12);
        // The four columns enter four different leaves
        assertEquals(200, spread.totalNodeVisits());
        assertEquals(5, spread.uniqueNodesVisited());
        assertEquals(195.0 / 200, spread.coherenceScore(), 1e-12);
    }

    @Test
    @DisplayName("Analyze empty ray batch")
    void testAnalyzeEmptyBatch() {
        var rays = new ESVORay[0];

        var metrics = profiler.analyzeDetailed(rays, testDAG);

        assertEquals(0.0, metrics.coherenceScore(), 0.001);
        assertEquals(0, metrics.uniqueNodesVisited());
        assertEquals(0, metrics.totalNodeVisits());
    }

    @Test
    @DisplayName("Analyze single ray")
    void testAnalyzeSingleRay() {
        var rays = new ESVORay[]{createRay(0.0f, 0.5f, 0.5f, 1.0f, 0.0f, 0.0f)};

        var metrics = profiler.analyzeDetailed(rays, testDAG);

        assertEquals(1.0, metrics.coherenceScore(), 0.001);
    }

    @Test
    @DisplayName("Upper level sharing detected for coherent rays")
    void testUpperLevelSharing() {
        var rays = createCoherentRays(100);

        var metrics = profiler.analyzeDetailed(rays, testDAG);

        assertTrue(metrics.upperLevelSharingPercent() > 0.0,
                   "Coherent rays should share upper-level nodes");
    }

    @Test
    @DisplayName("Depth distribution calculated")
    void testDepthDistribution() {
        var rays = createCoherentRays(50);

        var metrics = profiler.analyzeDetailed(createColumnRays(48), eightDistinctLeaves());

        // Visits per ray at each depth: the root, then the one leaf where the ray stops
        var distribution = metrics.depthDistribution();
        assertEquals(1.0, distribution[0], 0.0);
        assertEquals(1.0, distribution[1], 0.0);
        assertEquals(0.0, distribution[2], 0.0);
        // A ray going -z enters the upper leaf first, so it shares only the root with the ray going +z
        var up = createRay(0.25f, 0.25f, -1.0f, 0.0f, 0.0f, 1.0f);
        var down = createRay(0.25f, 0.25f, 2.0f, 0.0f, 0.0f, -1.0f);
        assertEquals(3, profiler.analyzeDetailed(new ESVORay[] { up, down }, eightDistinctLeaves()).uniqueNodesVisited());
    }

    @Test
    @DisplayName("Cache reuse factor calculated correctly")
    void testCacheReuseFactor() {
        var rays = createCoherentRays(100);

        var metrics = profiler.analyzeDetailed(rays, testDAG);

        var reuseFactor = metrics.cacheReuseFactor();
        assertTrue(reuseFactor >= 1.0, "Reuse factor should be >= 1.0");

        // For coherent rays, reuse should be > 1 (nodes visited multiple times)
        assertTrue(reuseFactor > 1.0, "Coherent rays should have cache reuse > 1.0");
    }

    @Test
    @DisplayName("Coherence metrics meet threshold")
    void testCoherenceThreshold() {
        var rays = createCoherentRays(100);
        var metrics = profiler.analyzeDetailed(rays, testDAG);

        assertTrue(metrics.meetsThreshold(0.5),
                   "Coherent rays should meet 0.5 threshold");

        var past = new ESVORay[] { createRay(2.0f, 2.0f, -1.0f, 0.0f, 0.0f, 1.0f),
                                   createRay(3.0f, 3.0f, -1.0f, 0.0f, 0.0f, 1.0f) };
        assertFalse(profiler.analyzeDetailed(past, testDAG).meetsThreshold(0.5), "rays that miss share nothing");
    }

    @Test
    @DisplayName("Total node visits >= unique nodes")
    void testNodeVisitCounts() {
        var rays = createCoherentRays(50);

        var metrics = profiler.analyzeDetailed(rays, testDAG);

        assertTrue(metrics.totalNodeVisits() >= metrics.uniqueNodesVisited(),
                   "Total visits must be >= unique nodes");
    }

    @Test
    @DisplayName("Coherence score normalized to [0, 1]")
    void testCoherenceScoreNormalized() {
        // Rays that all miss the cube visit nothing: the score is 0, not 0/0
        var past = new ESVORay[] { createRay(2.0f, 2.0f, -1.0f, 0.0f, 0.0f, 1.0f),
                                   createRay(3.0f, 3.0f, -1.0f, 0.0f, 0.0f, 1.0f) };
        var missed = profiler.analyzeDetailed(past, testDAG);
        assertEquals(0, missed.totalNodeVisits());
        assertEquals(0.0, missed.coherenceScore(), 0.0);
        assertEquals(0.0, profiler.analyzeCoherence(past, testDAG), 0.0);
        // Rays that share only the root: one visit of the four is a repeat
        var rootOnly = createRay(0.25f, 0.25f, -1.0f, 0.0f, 0.0f, 1.0f);
        var other = createRay(0.75f, 0.75f, -1.0f, 0.0f, 0.0f, 1.0f);
        assertEquals(1.0 / 4, profiler.analyzeCoherence(new ESVORay[] { rootOnly, other }, eightDistinctLeaves()), 1e-12);
    }

    @Test
    @DisplayName("Profiler extends RayCoherenceAnalyzer")
    void testExtendsRayCoherenceAnalyzer() {
        // CoherenceProfiler should extend RayCoherenceAnalyzer
        assertTrue(profiler instanceof com.hellblazer.luciferase.esvo.gpu.beam.RayCoherenceAnalyzer,
                   "CoherenceProfiler should extend RayCoherenceAnalyzer");
    }

    @Test
    @DisplayName("Analyze coherence matches base implementation")
    void testAnalyzeCoherenceConsistency() {
        var rays = createCoherentRays(50);

        // Call base analyzeCoherence method
        var baseCoherence = profiler.analyzeCoherence(rays, testDAG);

        // Call detailed analysis
        var detailedMetrics = profiler.analyzeDetailed(rays, testDAG);

        // Coherence scores should match
        assertEquals(baseCoherence, detailedMetrics.coherenceScore(), 0.01,
                     "Detailed analysis should match base coherence calculation");
    }

    @Test
    @DisplayName("A single ray reports what it visits, and nothing when it misses")
    void testSingleRayMetrics() {
        var dag = eightDistinctLeaves();
        var through = new ESVORay[] { createRay(0.25f, 0.25f, -1.0f, 0.0f, 0.0f, 1.0f) };
        var past = new ESVORay[] { createRay(2.0f, 2.0f, -1.0f, 0.0f, 0.0f, 1.0f) };

        var hit = profiler.analyzeDetailed(through, dag);
        assertEquals(1.0, hit.coherenceScore(), 0.0);
        assertEquals(1.0, hit.upperLevelSharingPercent(), 0.0);
        assertEquals(2, hit.uniqueNodesVisited());
        assertEquals(2, hit.totalNodeVisits());
        var rootThenLeaf = new double[32];
        rootThenLeaf[0] = 1.0;
        rootThenLeaf[1] = 1.0;
        assertArrayEquals(rootThenLeaf, hit.depthDistribution(), 0.0);

        var miss = profiler.analyzeDetailed(past, dag);
        assertEquals(0.0, miss.coherenceScore(), 0.0);
        assertEquals(0.0, miss.upperLevelSharingPercent(), 0.0);
        assertEquals(0, miss.uniqueNodesVisited());
        assertEquals(0, miss.totalNodeVisits());
        assertArrayEquals(new double[32], miss.depthDistribution(), 0.0);
        assertEquals(0.0, profiler.analyzeCoherence(past, dag), 0.0);
    }

    @Test
    @DisplayName("A ray parallel to a face of the cube meets the closed cube")
    void testParallelRaysOnTheFaces() {
        var dag = eightDistinctLeaves();
        // each runs along one axis with another coordinate, or two, on a face of the cube
        var onAFace = new ESVORay[] { createRay(1.0f, 0.25f, -1.0f, 0.0f, 0.0f, 1.0f),
                                      createRay(0.0f, 0.25f, -1.0f, 0.0f, 0.0f, 1.0f),
                                      createRay(0.25f, 1.0f, -1.0f, 0.0f, 0.0f, 1.0f),
                                      createRay(0.25f, 0.0f, -1.0f, 0.0f, 0.0f, 1.0f),
                                      createRay(-1.0f, 1.0f, 0.25f, 1.0f, 0.0f, 0.0f),
                                      createRay(0.25f, -1.0f, 1.0f, 0.0f, 1.0f, 0.0f),
                                      createRay(1.0f, 1.0f, -1.0f, 0.0f, 0.0f, 1.0f) };
        for (int i = 0; i < onAFace.length; i++) {
            var metrics = profiler.analyzeDetailed(new ESVORay[] { onAFace[i] }, dag);
            assertEquals(2, metrics.totalNodeVisits(), "ray " + i + ": the root and a leaf");
        }
        for (var outside : new float[] { 1.001f, -0.001f }) {
            var ray = createRay(outside, 0.25f, -1.0f, 0.0f, 0.0f, 1.0f);
            assertEquals(0, profiler.analyzeDetailed(new ESVORay[] { ray }, dag).totalNodeVisits(), "x = " + outside);
        }
    }

    @Test
    @DisplayName("Identical subtrees in different places are not shared")
    void testScoreCountsPlacesNotDagNodes() {
        // one DAG leaf stands for all eight
        var dag = DAGBuilder.from(TestOctreeFactory.createSimpleTestOctree()).build();
        var corners = new ESVORay[] { createRay(0.25f, 0.25f, -1.0f, 0.0f, 0.0f, 1.0f),
                                      createRay(0.75f, 0.25f, -1.0f, 0.0f, 0.0f, 1.0f),
                                      createRay(0.25f, 0.75f, -1.0f, 0.0f, 0.0f, 1.0f),
                                      createRay(0.75f, 0.75f, -1.0f, 0.0f, 0.0f, 1.0f) };
        var identical = new ESVORay[4];
        java.util.Arrays.fill(identical, createRay(0.25f, 0.25f, -1.0f, 0.0f, 0.0f, 1.0f));

        var apart = profiler.analyzeDetailed(corners, dag);
        var together = profiler.analyzeDetailed(identical, dag);

        assertEquals(2, apart.uniqueNodesVisited(), "two DAG nodes are read either way");
        assertEquals(2, together.uniqueNodesVisited());
        assertEquals(1.0 - 5.0 / 8, apart.coherenceScore(), 1e-12, "root and four leaf places");
        assertEquals(1.0 - 2.0 / 8, together.coherenceScore(), 1e-12, "root and one leaf place");
        assertEquals(0.5, apart.upperLevelSharingPercent(), 1e-12);
        assertEquals(1.0, together.upperLevelSharingPercent(), 1e-12);
    }

    // Helper methods

    /** A root with eight leaf children, each with its own contour mask so the DAG keeps all eight. */
    private static DAGOctreeData eightDistinctLeaves() {
        var svo = new ESVOOctreeData(16);
        var root = new ESVONodeUnified();
        root.setValid(true);
        root.setChildMask(0xFF);
        root.setChildPtr(1);
        svo.setNode(0, root);
        for (int i = 0; i < 8; i++) {
            var leaf = new ESVONodeUnified();
            leaf.setValid(true);
            leaf.setContourMask(1 << i);
            svo.setNode(1 + i, leaf);
        }
        return DAGBuilder.from(svo).build();
    }

    /** Rays along +z through the column of octants with x bit {@code i & 1} and y bit {@code i >> 1 & 1}. */
    private ESVORay[] createColumnRays(int count) {
        var rays = new ESVORay[count];
        for (var i = 0; i < count; i++) {
            rays[i] = createRay(0.25f + 0.5f * (i & 1), 0.25f + 0.5f * ((i >> 1) & 1), -1.0f, 0.0f, 0.0f, 1.0f);
        }
        return rays;
    }

    private ESVORay[] createCoherentRays(int count) {
        var rays = new ESVORay[count];
        for (var i = 0; i < count; i++) {
            // All rays point in same direction (coherent)
            rays[i] = createRay(-1.0f, 0.5f + i * 0.01f, 0.5f, 1.0f, 0.0f, 0.0f);
        }
        return rays;
    }

    private ESVORay[] createIncoherentRays(int count) {
        var rays = new ESVORay[count];
        for (var i = 0; i < count; i++) {
            // Random directions (incoherent)
            var angle = (i * 137.5f) % 360.0f; // Golden angle for distribution
            var radians = (float) Math.toRadians(angle);
            var dx = (float) Math.cos(radians);
            var dy = (float) Math.sin(radians);
            rays[i] = createRay(-1.0f, 0.5f, 0.5f, dx, dy, 0.0f);
        }
        return rays;
    }

    private ESVORay createRay(float ox, float oy, float oz, float dx, float dy, float dz) {
        return new ESVORay(ox, oy, oz, dx, dy, dz);
    }
}
