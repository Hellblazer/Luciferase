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
 * <p>Reorders the sibling blocks of a tree and rewrites every child pointer, far pointer and per-leaf voxel
 * coordinate to match, so the result casts the same rays as the input ({@link ESVTLayout} states what the format lets
 * a reorder do). What the optimizer does under that constraint:
 * <ul>
 *   <li><b>Depth-first block order.</b> A block of children is followed by the block of its first child that has
 *       children, then that subtree. With no line rule this is the builder's own layout: the same nodes in the same order
 *       on the sphere and the block below, and the same lines per ray on the large tree (its far-pointer indices
 *       differ).</li>
 *   <li><b>No block across a 64 byte line where a later block can take its place.</b> The 8 nodes of a 64 byte line
 *       are the unit; gaps are closed by placing a later block that fits, never by padding nodes: a padding node is
 *       unreachable and {@code ESVTStructureValidator} would count it as a leaf. A block that no ready block can be
 *       exchanged for is placed across the boundary; {@link #blocksSplitAcrossCacheLines} counts them (of 1,003 blocks
 *       of a voxel sphere, 793 lay across a line in the builder's layout and 164 after; of 2,129 blocks of a block
 *       scene, 1,330 and 0; of 18,679 blocks of a larger sphere, 15,147 and 7,783: the blocks of a solid tree are
 *       nearly all 8 nodes, and a full block can only be exchanged for another full one).</li>
 * </ul>
 *
 * <p><b>What it buys, measured.</b> The traversal reads one child per step, so a block inside one line does not save
 * a fetch by itself. The figure that matters is the number of distinct node-array lines {@code ESVTTraversal} touches
 * per ray ({@link ESVTLineMeasure}: 4 cameras, 48 x 48 rays each, 64 byte lines, the CPU reader):
 * <pre>
 * scene   nodes    builder (all rays / hit rays)   this layout (all rays / hit rays)
 * sphere    6,871  4.033 / 6.726                   3.812 / 6.956
 * block    12,503  3.707 / 6.806                   3.624 / 6.881
 * large   134,059  7.210 / 10.474                  6.915 / 10.140
 * </pre>
 * It is fewer lines over all rays in each scene and, on the rays that hit, more lines in the two small scenes (3.4%
 * and 1.1%) and fewer in the large one (3.2%). On the large tree the far-pointer table is read in 0.675 lines per
 * ray against 0.672 for the builder's layout.
 *
 * <p>What it does not do: group nodes by tetrahedron type. A node's type follows from its parent's type and its slot,
 * and the format requires siblings to be consecutive in slot order, so nodes of one type cannot be made adjacent;
 * {@link MemoryLayoutProfile#getTetTypeLocality()} therefore does not improve.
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
     * Memory layout analysis result: counts taken from the nodes. None of them is a measure of how a traversal reads
     * the layout; {@link ESVTLineMeasure} is.
     */
    public static class MemoryLayoutProfile {
        private final float fragmentation;
        private final long memoryFootprint;
        private final float tetTypeLocality;

        public MemoryLayoutProfile(float fragmentation, long memoryFootprint, float tetTypeLocality) {
            this.fragmentation = Math.max(0.0f, Math.min(1.0f, fragmentation));
            this.memoryFootprint = memoryFootprint;
            this.tetTypeLocality = Math.max(0.0f, Math.min(1.0f, tetTypeLocality));
        }

        /** The fraction of nodes that are not valid. */
        public float getFragmentation() { return fragmentation; }
        /** Bytes of the node array. */
        public long getMemoryFootprint() { return memoryFootprint; }
        /** The fraction of neighbouring valid nodes in the array that have the same tetrahedron type. */
        public float getTetTypeLocality() { return tetTypeLocality; }

        @Override
        public String toString() {
            return String.format("MemoryLayoutProfile{frag=%.2f, tetType=%.2f, memory=%d bytes}",
                               fragmentation, tetTypeLocality, memoryFootprint);
        }
    }

    /**
     * Count the invalid nodes, the bytes and the neighbouring nodes of one type.
     */
    public MemoryLayoutProfile analyzeMemoryLayout(ESVTData data) {
        var nodes = data.nodes();
        if (nodes.length == 0) {
            return new MemoryLayoutProfile(0.0f, 0, 1.0f);
        }

        var fragmentation = calculateFragmentation(data);
        var memoryFootprint = (long) nodes.length * NODE_SIZE;
        var tetTypeLocality = calculateTetTypeLocality(nodes);

        return new MemoryLayoutProfile(fragmentation, memoryFootprint, tetTypeLocality);
    }

    /**
     * Optimize memory layout for better cache performance: depth-first sibling blocks, moved off a 64 byte line
     * where a later block can take its place (a tree of full 8-node blocks keeps many on a line: 7,783 of 18,679 on a
     * solid sphere of radius 20 voxels, against 793 of 1,003 on the builder's layout of a solid sphere of radius 14 voxels). Every child pointer, far pointer and voxel coordinate follows its
     * node, node 0 stays first and the node count is unchanged.
     *
     * @return the reordered tree; {@code originalData} when it is empty or its pointers do not form a tree
     */
    public ESVTData optimizeMemoryLayout(ESVTData originalData) {
        if (originalData.nodes().length == 0) {
            return originalData;
        }
        var optimized = ESVTLayout.relayout(originalData, ESVTLayout.Order.DEPTH_FIRST, NODES_PER_CACHE_LINE);
        if (log.isDebugEnabled()) {
            log.debug("Optimized memory layout: {} nodes, {} blocks across a cache line (was {})",
                      optimized.nodeCount(), blocksSplitAcrossCacheLines(optimized),
                      blocksSplitAcrossCacheLines(originalData));
        }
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
