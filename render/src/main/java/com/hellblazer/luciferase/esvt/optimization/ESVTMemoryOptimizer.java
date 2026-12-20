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
package com.hellblazer.luciferase.esvt.optimization;

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.sparse.optimization.Optimizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * Memory layout optimization for ESVT tetrahedral data.
 *
 * <p>Reorders the sibling blocks of a tree for cache locality and rewrites every child pointer, far pointer and
 * per-leaf voxel coordinate to match, so the result casts the same rays as the input ({@link ESVTLayout} states what
 * the format lets a reorder do). What the optimizer does under that constraint:
 * <ul>
 *   <li><b>Depth-first block order.</b> A block of children is followed by the block of its first child that has
 *       children, then that subtree, so a descent along the first slots reads forward through memory, and offsets
 *       from a node to its children stay small, as in the builder's layout.</li>
 *   <li><b>No block across a cache line.</b> The 8 nodes of a 64 byte line are the unit. A node's children are all
 *       read when the traversal tests them, so a block inside one line costs one line fetch where a block across a
 *       boundary costs two. Gaps are closed by placing a later block that fits, never by padding nodes: a padding node
 *       is unreachable and {@code ESVTStructureValidator} would count it as a leaf. A block that no ready block can
 *       be exchanged for is placed across the boundary; {@link #blocksSplitAcrossCacheLines} counts them. Measured:
 *       of 958 blocks of a voxel sphere, 576 lay across a line in the builder's layout and 27 after; of 1,457 blocks
 *       of a block scene, 875 and 121.</li>
 * </ul>
 *
 * <p>What it does not do: group nodes by tetrahedron type. A node's type follows from its parent's type and its slot,
 * and the format requires siblings to be consecutive in slot order, so nodes of one type cannot be made adjacent.
 * {@link MemoryLayoutProfile#getTetTypeLocality()} therefore does not improve. The profile's cache efficiency
 * depends only on the node count, and its spatial locality compares the pointer values of neighbouring nodes, which
 * is not a cache measure. The figure that measures this layout is {@link #blocksSplitAcrossCacheLines}.
 *
 * <p>A tree whose pointers do not form a tree (a node reached twice, a block outside the array) is returned as it is.
 *
 * @author hal.hildebrand
 */
public class ESVTMemoryOptimizer implements Optimizer<ESVTData> {
    private static final Logger log = LoggerFactory.getLogger(ESVTMemoryOptimizer.class);

    private static final int CACHE_LINE_SIZE = 64; // bytes
    private static final int NODE_SIZE = ESVTNodeUnified.SIZE_BYTES; // 8 bytes
    private static final int NODES_PER_CACHE_LINE = CACHE_LINE_SIZE / NODE_SIZE; // 8 nodes

    /** Implements {@link Optimizer#optimize} by delegating to {@link #optimizeMemoryLayout}. */
    @Override
    public ESVTData optimize(ESVTData input) {
        return optimizeMemoryLayout(input);
    }

    /**
     * Memory layout analysis result.
     */
    public static class MemoryLayoutProfile {
        private final float cacheEfficiency;
        private final float spatialLocality;
        private final float fragmentation;
        private final long memoryFootprint;
        private final float tetTypeLocality;

        public MemoryLayoutProfile(float cacheEfficiency, float spatialLocality,
                                   float fragmentation, long memoryFootprint,
                                   float tetTypeLocality) {
            this.cacheEfficiency = Math.max(0.0f, Math.min(1.0f, cacheEfficiency));
            this.spatialLocality = Math.max(0.0f, Math.min(1.0f, spatialLocality));
            this.fragmentation = Math.max(0.0f, Math.min(1.0f, fragmentation));
            this.memoryFootprint = memoryFootprint;
            this.tetTypeLocality = Math.max(0.0f, Math.min(1.0f, tetTypeLocality));
        }

        public float getCacheEfficiency() { return cacheEfficiency; }
        public float getSpatialLocality() { return spatialLocality; }
        public float getFragmentation() { return fragmentation; }
        public long getMemoryFootprint() { return memoryFootprint; }
        public float getTetTypeLocality() { return tetTypeLocality; }

        @Override
        public String toString() {
            return String.format("MemoryLayoutProfile{cacheEff=%.2f, spatial=%.2f, " +
                               "frag=%.2f, tetType=%.2f, memory=%d bytes}",
                               cacheEfficiency, spatialLocality, fragmentation,
                               tetTypeLocality, memoryFootprint);
        }
    }

    /**
     * Analyze memory layout for cache efficiency.
     */
    public MemoryLayoutProfile analyzeMemoryLayout(ESVTData data) {
        var nodes = data.nodes();
        if (nodes.length == 0) {
            return new MemoryLayoutProfile(1.0f, 1.0f, 0.0f, 0, 1.0f);
        }

        var cacheEfficiency = calculateCacheEfficiency(nodes);
        var spatialLocality = calculateSpatialLocality(nodes);
        var fragmentation = calculateFragmentation(data);
        var memoryFootprint = (long) nodes.length * NODE_SIZE;
        var tetTypeLocality = calculateTetTypeLocality(nodes);

        return new MemoryLayoutProfile(cacheEfficiency, spatialLocality,
                                       fragmentation, memoryFootprint, tetTypeLocality);
    }

    /**
     * Optimize memory layout for better cache performance: depth-first sibling blocks, none across a 64 byte line
     * where a later block can take its place. Every child pointer, far pointer and voxel coordinate follows its
     * node, node 0 stays first and the node count is unchanged.
     *
     * @return the reordered tree; {@code originalData} when it is empty or its pointers do not form a tree
     */
    public ESVTData optimizeMemoryLayout(ESVTData originalData) {
        if (originalData.nodes().length == 0) {
            return originalData;
        }
        var optimized = ESVTLayout.relayout(originalData, ESVTLayout.Order.DEPTH_FIRST, NODES_PER_CACHE_LINE);
        log.debug("Optimized memory layout: {} nodes, {} blocks across a cache line (was {})", optimized.nodeCount(),
                  blocksSplitAcrossCacheLines(optimized), blocksSplitAcrossCacheLines(originalData));
        return optimized;
    }

    /**
     * The number of sibling blocks (the children of one node, read together) that lie across a 64 byte cache line
     * boundary, with the node array taken to start on a line. 0 for data that is not a tree.
     */
    public int blocksSplitAcrossCacheLines(ESVTData data) {
        return ESVTLayout.blocksStraddling(data, NODES_PER_CACHE_LINE);
    }

    /**
     * Optimize for breadth-first traversal pattern: sibling blocks in level order, with every pointer rewritten.
     * No cache line alignment. When the level order puts a child block more than 32767 nodes from its parent for
     * more than 32768 distinct offsets, the far table cannot hold them and the input is returned.
     */
    public ESVTData optimizeBreadthFirst(ESVTData originalData) {
        if (originalData.nodes().length <= 1) {
            return originalData;
        }
        return ESVTLayout.relayout(originalData, ESVTLayout.Order.BREADTH_FIRST, 1);
    }

    private float calculateCacheEfficiency(ESVTNodeUnified[] nodes) {
        if (nodes.length <= NODES_PER_CACHE_LINE) {
            return 1.0f;
        }

        int cacheHits = 0;
        int currentCacheLine = -1;

        for (int i = 0; i < nodes.length; i++) {
            int cacheLine = i / NODES_PER_CACHE_LINE;
            if (cacheLine == currentCacheLine) {
                cacheHits++;
            } else {
                currentCacheLine = cacheLine;
            }
        }

        return (float) cacheHits / nodes.length;
    }

    private float calculateSpatialLocality(ESVTNodeUnified[] nodes) {
        if (nodes.length <= 1) {
            return 1.0f;
        }

        long totalDistance = 0;
        int comparisons = 0;

        for (int i = 0; i < nodes.length - 1; i++) {
            var curr = nodes[i];
            var next = nodes[i + 1];

            if (curr.isValid() && next.isValid()) {
                // Distance based on child pointer difference
                int distance = Math.abs(curr.getChildPtr() - next.getChildPtr());
                totalDistance += distance;
                comparisons++;
            }
        }

        if (comparisons == 0) return 1.0f;

        double avgDistance = (double) totalDistance / comparisons;
        double maxPossibleDistance = nodes.length;

        return (float) Math.max(0.0, 1.0 - (avgDistance / maxPossibleDistance));
    }

    private float calculateFragmentation(ESVTData data) {
        int validNodes = 0;
        int invalidNodes = 0;

        for (var node : data.nodes()) {
            if (node.isValid()) {
                validNodes++;
            } else {
                invalidNodes++;
            }
        }

        int total = validNodes + invalidNodes;
        if (total == 0) return 0.0f;

        return (float) invalidNodes / total;
    }

    private float calculateTetTypeLocality(ESVTNodeUnified[] nodes) {
        if (nodes.length <= 1) {
            return 1.0f;
        }

        int sameTypeTransitions = 0;
        int totalTransitions = 0;

        for (int i = 0; i < nodes.length - 1; i++) {
            var curr = nodes[i];
            var next = nodes[i + 1];

            if (curr.isValid() && next.isValid()) {
                totalTransitions++;
                if (curr.getTetType() == next.getTetType()) {
                    sameTypeTransitions++;
                }
            }
        }

        if (totalTransitions == 0) return 1.0f;

        return (float) sameTypeTransitions / totalTransitions;
    }
}
