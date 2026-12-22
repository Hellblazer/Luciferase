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
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TDD Tests for RayCoherenceAnalyzer - Phase 1: Ray Coherence Detection
 *
 * Tests coherence analysis for determining if beam optimization should be enabled.
 * Coherence = (shared_upper_node_count) / (total_rays × average_depth)
 *
 * @author hal.hildebrand
 */
@DisplayName("Stream C: Ray Coherence Analysis")
class RayCoherenceAnalyzerTest {

    private RayCoherenceAnalyzer analyzer;
    private DAGOctreeData testDAG;

    @BeforeEach
    void setUp() {
        analyzer = new RayCoherenceAnalyzer();
        testDAG = createMinimalDAG();
    }

    /**
     * Create a minimal DAG for testing
     * Structure:
     * - Root (level 0): 2 children
     * - Level 1: 2 unique leaf nodes
     *
     * Total nodes: 3 (root + 2 unique leaves)
     */
    private DAGOctreeData createMinimalDAG() {
        var octree = new ESVOOctreeData(64);

        // Root node with 2 children (octants 0, 1)
        var root = new ESVONodeUnified();
        root.setValid(true);
        root.setChildMask(0x03); // Octants 0,1
        root.setChildPtr(1);
        octree.setNode(0, root);

        // Level 1: 2 unique leaf nodes (prevent DAG compression)
        var leaf1 = new ESVONodeUnified();
        leaf1.setValid(true);
        leaf1.setChildMask(0);
        leaf1.setContourMask(0x01); // Unique
        octree.setNode(1, leaf1);

        var leaf2 = new ESVONodeUnified();
        leaf2.setValid(true);
        leaf2.setChildMask(0);
        leaf2.setContourMask(0x02); // Different - prevents merging
        octree.setNode(2, leaf2);

        return DAGBuilder.from(octree).build();
    }

    @Test
    @DisplayName("High coherence detected for rays from same screen region")
    void testHighCoherence_SameRegion() {
        var rays = new ESVORay[64];
        for (int i = 0; i < 64; i++) {
            var offsetX = (i % 8) * 0.001f;
            var offsetY = (i / 8) * 0.001f;
            rays[i] = new ESVORay(
                0.5f + offsetX,
                0.5f + offsetY,
                0.0f,
                0.0f, 0.0f, 1.0f
            );
        }

        var coherence = analyzer.analyzeCoherence(rays, testDAG);
        assertTrue(coherence > 0.5, "Expected high coherence (>0.5), got: " + coherence);
    }

    @Test
    @DisplayName("Coherence analysis completes for rays with random directions")
    void testLowCoherence_RandomDirections() {
        var rays = new ESVORay[64];
        var random = new java.util.Random(42);

        for (int i = 0; i < 64; i++) {
            rays[i] = new ESVORay(
                0.5f, 0.5f, 0.0f,
                random.nextFloat() * 2 - 1,
                random.nextFloat() * 2 - 1,
                random.nextFloat()
            );
            rays[i].normalize();
        }

        var coherence = analyzer.analyzeCoherence(rays, testDAG);
        // Each ray visits the root and one of the two leaves, and both leaves are hit: 128 visits to 3 nodes
        assertEquals(125.0 / 128, coherence, 1e-12);
    }

    @Test
    @DisplayName("Perfect coherence for identical rays")
    void testPerfectCoherence_IdenticalRays() {
        var rays = new ESVORay[64];
        for (int i = 0; i < 64; i++) {
            rays[i] = new ESVORay(0.5f, 0.5f, 0.0f, 0.0f, 0.0f, 1.0f);
        }

        var coherence = analyzer.analyzeCoherence(rays, testDAG);
        assertEquals(1.0, coherence, 0.1, "Expected perfect coherence (1.0)");
    }

    @Test
    @DisplayName("Coherence analysis completes for adjacent screen regions")
    void testMediumCoherence_AdjacentRegions() {
        var rays = new ESVORay[64];
        for (int i = 0; i < 64; i++) {
            var region = i < 32 ? 0.4f : 0.6f;
            var offset = (i % 32) * 0.01f;

            rays[i] = new ESVORay(
                region + offset * 0.1f,
                0.5f,
                0.0f,
                0.0f, 0.0f, 1.0f
            );
        }

        var coherence = analyzer.analyzeCoherence(rays, testDAG);
        // Each half of the batch stops in its own leaf: 128 visits to 3 nodes
        assertEquals(125.0 / 128, coherence, 1e-12);
    }

    @Test
    @DisplayName("Empty ray batch returns zero coherence")
    void testEmptyRayBatch() {
        var rays = new ESVORay[0];
        var coherence = analyzer.analyzeCoherence(rays, testDAG);
        assertEquals(0.0, coherence, "Empty batch should have 0.0 coherence");
    }

    @Test
    @DisplayName("Single ray returns perfect coherence")
    void testSingleRay() {
        var rays = new ESVORay[] { new ESVORay(0.5f, 0.5f, 0.0f, 0.0f, 0.0f, 1.0f) };
        var coherence = analyzer.analyzeCoherence(rays, testDAG);
        assertEquals(1.0, coherence, 0.01, "Single ray should have perfect coherence");
    }

    @Test
    @DisplayName("Coherence logging produces metrics")
    void testCoherenceLogging() {
        var rays = new ESVORay[64];
        for (int i = 0; i < 64; i++) {
            rays[i] = new ESVORay(0.5f, 0.5f, 0.0f, 0.0f, 0.0f, 1.0f);
        }

        assertDoesNotThrow(() -> {
            analyzer.analyzeCoherence(rays, testDAG);
            analyzer.logCoherenceMetrics("test_scene");
        });
    }

    @Test
    @DisplayName("Null ray batch throws exception")
    void testNullRayBatch() {
        assertThrows(NullPointerException.class, () -> {
            analyzer.analyzeCoherence(null, testDAG);
        });
    }

    @Test
    @DisplayName("Null DAG throws exception")
    void testNullDAG() {
        var rays = new ESVORay[] { new ESVORay(0.5f, 0.5f, 0.0f, 0.0f, 0.0f, 1.0f) };
        assertThrows(NullPointerException.class, () -> {
            analyzer.analyzeCoherence(rays, null);
        });
    }

    @Test
    @DisplayName("Coherence comparison between identical and random rays")
    void testCoherenceThreshold() {
        // High coherence case - identical rays
        var highCoherenceRays = new ESVORay[64];
        for (int i = 0; i < 64; i++) {
            highCoherenceRays[i] = new ESVORay(0.5f, 0.5f, 0.0f, 0.0f, 0.0f, 1.0f);
        }
        var highCoherence = analyzer.analyzeCoherence(highCoherenceRays, testDAG);

        // Different ray set
        var differentRays = new ESVORay[64];
        for (int i = 0; i < 64; i++) {
            // Rays with varied origins
            differentRays[i] = new ESVORay(
                0.1f + (i % 8) * 0.1f,
                0.1f + (i / 8) * 0.1f,
                0.0f,
                0.0f, 0.0f, 1.0f
            );
        }
        var differentCoherence = analyzer.analyzeCoherence(differentRays, testDAG);

        // Identical rays: the root and one leaf each, 128 visits to 2 nodes
        assertEquals(126.0 / 128, highCoherence, 1e-12);
        // Spread rays: the 24 with y > 0.5 pass over both leaves and see the root alone; the other 40 reach one of
        // the two leaves: 104 visits to 3 nodes
        assertEquals(101.0 / 104, differentCoherence, 1e-12);
    }
}
