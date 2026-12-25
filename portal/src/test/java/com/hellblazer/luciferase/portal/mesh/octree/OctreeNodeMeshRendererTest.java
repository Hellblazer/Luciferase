/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.portal.mesh.octree;

import com.hellblazer.luciferase.esvo.util.ESVOTopology;
import javafx.scene.Group;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The three rendering strategies of {@link OctreeNodeMeshRenderer} (INSTANCING, BATCHED, HYBRID): the scene graph
 * each one builds, and, under {@code -Pperformance}, their render times over 100 to 2000 nodes.
 *
 * <p>{@code render} only builds scene graph nodes, which needs neither a started JavaFX toolkit nor its application
 * thread.</p>
 *
 * @author hal.hildebrand
 */
public class OctreeNodeMeshRendererTest {

    private static final int MAX_DEPTH = 10; // Octree depth for calculations
    private static final int[] NODE_COUNTS = {100, 500, 1000, 2000};

    @Test
    @Tag("performance")
    public void testRenderingStrategiesBenchmark() {
        System.out.println("\n=== OCTREE NODE RENDERING BENCHMARK ===");
        System.out.println("Comparing three strategies: INSTANCING, BATCHED, HYBRID\n");

        // Run benchmarks for each node count
        for (int nodeCount : NODE_COUNTS) {
            System.out.println("Node Count: " + nodeCount);
            System.out.println("─".repeat(60));

            var nodeIndices = generateNodeIndices(nodeCount, MAX_DEPTH);

            // Benchmark each strategy
            for (var strategy : OctreeNodeMeshRenderer.Strategy.values()) {
                benchmarkStrategy(strategy, nodeIndices);
            }

            System.out.println();
        }

        System.out.println("=== BENCHMARK COMPLETE ===\n");
    }

    @Test
    public void testInstancingStrategy() {
        var group = render(OctreeNodeMeshRenderer.Strategy.INSTANCING);

        assertEquals(100, group.getChildren().size(), "Should have 100 Box shapes");
    }

    @Test
    public void testBatchedStrategy() {
        var group = render(OctreeNodeMeshRenderer.Strategy.BATCHED);

        assertEquals(1, group.getChildren().size(), "Should have single merged mesh");
    }

    @Test
    public void testHybridStrategy() {
        var group = render(OctreeNodeMeshRenderer.Strategy.HYBRID);

        assertEquals(100, group.getChildren().size(), "Should have 100 MeshView instances");
    }

    private Group render(OctreeNodeMeshRenderer.Strategy strategy) {
        var renderer = new OctreeNodeMeshRenderer(MAX_DEPTH, strategy);
        var group = renderer.render(generateNodeIndices(100, MAX_DEPTH));
        assertNotNull(group);
        return group;
    }

    /**
     * Benchmark a specific rendering strategy.
     */
    private void benchmarkStrategy(OctreeNodeMeshRenderer.Strategy strategy, List<Integer> nodeIndices) {

        var renderer = new OctreeNodeMeshRenderer(MAX_DEPTH, strategy);

        // Warmup
        for (int i = 0; i < 3; i++) {
            renderer.render(nodeIndices);
        }

        // Measure
        int iterations = 10;
        long totalTime = 0;
        int sceneGraphNodes = 0;

        for (int i = 0; i < iterations; i++) {
            long start = System.nanoTime();
            var group = renderer.render(nodeIndices);
            totalTime += System.nanoTime() - start;
            sceneGraphNodes = countSceneGraphNodes(group);
        }

        double avgTimeMs = (totalTime / iterations) / 1_000_000.0;

        System.out.printf("  %s: %.2f ms (avg), %d scene graph nodes%n",
            strategy.name().toLowerCase(), avgTimeMs, sceneGraphNodes);
    }

    /**
     * Count total scene graph nodes recursively.
     */
    private int countSceneGraphNodes(Group group) {
        int count = 1; // Count this group
        for (var child : group.getChildren()) {
            if (child instanceof Group) {
                count += countSceneGraphNodes((Group) child);
            } else {
                count++;
            }
        }
        return count;
    }

    /**
     * Generate a list of octree node indices at various levels.
     * Creates a balanced distribution across octree levels.
     */
    private List<Integer> generateNodeIndices(int count, int maxDepth) {
        var indices = new ArrayList<Integer>(count);

        // Calculate nodes per level for balanced distribution
        int levelsToUse = Math.min(5, maxDepth); // Use first 5 levels
        int nodesPerLevel = count / levelsToUse;
        int remainder = count % levelsToUse;

        for (int level = 0; level < levelsToUse; level++) {
            int levelNodeCount = nodesPerLevel + (level < remainder ? 1 : 0);
            int firstNodeAtLevel = ESVOTopology.getFirstNodeAtLevel(level);
            int nodeCountAtLevel = ESVOTopology.getNodeCountAtLevel(level);

            // Add evenly spaced nodes from this level
            for (int i = 0; i < levelNodeCount; i++) {
                int stride = nodeCountAtLevel / levelNodeCount;
                int nodeIndex = firstNodeAtLevel + (i * stride);

                // Ensure we don't exceed actual node count at this level
                if (nodeIndex < firstNodeAtLevel + nodeCountAtLevel) {
                    indices.add(nodeIndex);
                }
            }
        }

        return indices;
    }
}
