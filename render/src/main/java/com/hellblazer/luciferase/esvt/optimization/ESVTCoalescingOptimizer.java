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
 * Level-order layout for ESVT tetrahedral data (named for the GPU coalescing it was meant to help; no GPU figure backs
 * it, see below).
 *
 * <p>Reorders the sibling blocks of a tree level by level and rewrites every child pointer, far pointer and per-leaf
 * voxel coordinate to match, so the result casts the same rays as the input ({@link ESVTLayout} states what the
 * format lets a reorder do). What the optimizer does under that constraint:
 * <ul>
 *   <li><b>Breadth-first block order.</b> The blocks of one level follow one another in parent order.
 *       {@link #meanWarpLines} counts the lines that 32 neighbouring nodes of one level lie in; it is a property of
 *       the array, not what a ray reads.</li>
 *   <li><b>No block across a 64 byte line where a later block can take its place.</b> As in
 *       {@link ESVTMemoryOptimizer}. No padding node is added.</li>
 *   <li><b>Far pointers.</b> A breadth-first layout puts a block a whole level width from its parent, so a large tree
 *       needs far pointers (the 134,059-node sphere went from 4 far pointers to 12,617). The 15 bit far index holds
 *       at most 32768 distinct offsets. When a tree is too wide for that, the optimizer uses the depth-first order
 *       instead; when that does not fit either, or the pointers do not form a tree, it returns its input.</li>
 * </ul>
 *
 * <p><b>What it buys, measured.</b> Distinct node-array lines {@code ESVTTraversal} touches per ray
 * ({@link ESVTLineMeasure}: 4 cameras, 48 x 48 rays each, 64 byte lines, the CPU reader), over all rays / over the rays
 * that hit, and the far-pointer-table lines per ray:
 * <pre>
 * scene   nodes    builder                      this layout                   far lines/ray (builder, this)
 * sphere    6,871  4.033 / 6.726                3.395 / 7.002                 0 , 0
 * block    12,503  3.707 / 6.806                3.575 / 7.053                 0 , 0
 * large   134,059  7.210 / 10.474               6.704 / 10.456                0.672 , 0.190
 * </pre>
 * On the rays that hit it touches more lines than the builder's layout in the two small scenes (4.1% and 3.6%) and
 * fewer in the large one (0.2%), where the far table is read in 0.28 times as many lines. The depth-first layout of
 * {@link ESVTMemoryOptimizer} touches fewer node lines on hit rays on the large tree (10.140, 0.675 far lines per ray). No
 * GPU measurement of this layout exists; the OpenCL kernel and the GLSL shader read the same nodes as the CPU reader
 * but are not instrumented.
 *
 * <p>What it does not do: group nodes by tetrahedron type, which the format forbids (siblings are consecutive in slot
 * order and a node's type follows from its parent and its slot). {@link CoalescingProfile#getTetTypeCoherence()}
 * is therefore not improved by it.
 *
 * @author hal.hildebrand
 */
public class ESVTCoalescingOptimizer implements Optimizer<ESVTData> {
    private static final Logger log = LoggerFactory.getLogger(ESVTCoalescingOptimizer.class);

    private static final int WARP_SIZE = 32; // GPU warp size
    private static final int CACHE_LINE_SIZE = 64; // bytes
    private static final int NODE_SIZE = ESVTNodeUnified.SIZE_BYTES; // 8 bytes
    /** Blocks are kept inside a line of 8 nodes (64 bytes). */
    private static final int LINE_NODES = 8;

    /** Implements {@link Optimizer#optimize} by delegating to {@link #optimizeForCoalescing}. */
    @Override
    public ESVTData optimize(ESVTData input) {
        return optimizeForCoalescing(input);
    }

    /**
     * Coalescing efficiency analysis result.
     */
    public static class CoalescingProfile {
        private final float coalescingEfficiency;
        private final int totalTransactions;
        private final int optimalTransactions;
        private final float tetTypeCoherence;
        private final Map<String, Float> metrics;

        public CoalescingProfile(float coalescingEfficiency, int totalTransactions,
                                 int optimalTransactions, float tetTypeCoherence,
                                 Map<String, Float> metrics) {
            this.coalescingEfficiency = Math.max(0.0f, Math.min(1.0f, coalescingEfficiency));
            this.totalTransactions = totalTransactions;
            this.optimalTransactions = optimalTransactions;
            this.tetTypeCoherence = tetTypeCoherence;
            this.metrics = new HashMap<>(metrics);
        }

        public float getCoalescingEfficiency() { return coalescingEfficiency; }
        public int getTotalTransactions() { return totalTransactions; }
        public int getOptimalTransactions() { return optimalTransactions; }
        public float getTetTypeCoherence() { return tetTypeCoherence; }
        public Map<String, Float> getMetrics() { return Collections.unmodifiableMap(metrics); }

        public float getWastedBandwidth() {
            return totalTransactions > optimalTransactions ?
                1.0f - ((float) optimalTransactions / totalTransactions) : 0.0f;
        }
    }

    /**
     * Memory access pattern analysis.
     */
    public static class AccessPattern {
        private final int[] accessIndices;
        private final String patternType;
        private final float predictability;
        private final int[] tetTypeDistribution;

        public AccessPattern(int[] accessIndices, String patternType,
                             float predictability, int[] tetTypeDistribution) {
            this.accessIndices = Arrays.copyOf(accessIndices, accessIndices.length);
            this.patternType = patternType;
            this.predictability = predictability;
            this.tetTypeDistribution = Arrays.copyOf(tetTypeDistribution, tetTypeDistribution.length);
        }

        public int[] getAccessIndices() { return Arrays.copyOf(accessIndices, accessIndices.length); }
        public String getPatternType() { return patternType; }
        public float getPredictability() { return predictability; }
        public int[] getTetTypeDistribution() { return Arrays.copyOf(tetTypeDistribution, tetTypeDistribution.length); }
    }

    /**
     * Analyze coalescing opportunities in ESVT data. A model, not a measurement: it takes the nodes in breadth-first
     * order as an access pattern, cuts the pattern into warps of 32 and counts the 64 byte lines each warp spans. No
     * ray is cast; {@link ESVTLineMeasure} is the measurement. The optimization pipeline does not report these
     * figures.
     */
    public CoalescingProfile analyzeCoalescingOpportunities(ESVTData data) {
        var nodes = data.nodes();
        if (nodes.length == 0) {
            return new CoalescingProfile(1.0f, 0, 0, 1.0f, Map.of());
        }

        // Generate access pattern (simulated traversal)
        var accessPattern = generateTypicalAccessPattern(data);

        // Analyze warp-level coalescing
        var warpGroups = groupByWarps(accessPattern);
        var totalTransactions = 0;
        var optimalTransactions = 0;
        var coalescedWarps = 0;

        for (var warpAccesses : warpGroups) {
            var warpAnalysis = analyzeWarpCoalescing(warpAccesses);
            totalTransactions += warpAnalysis.actualTransactions;
            optimalTransactions += warpAnalysis.optimalTransactions;

            if (warpAnalysis.isCoalesced) {
                coalescedWarps++;
            }
        }

        // Calculate tetrahedron type coherence
        var tetTypeCoherence = calculateTetTypeCoherence(nodes, accessPattern);

        // Calculate metrics
        var metrics = new HashMap<String, Float>();
        metrics.put("accessCount", (float) accessPattern.length);
        metrics.put("nodeCount", (float) nodes.length);
        metrics.put("totalWarps", (float) warpGroups.size());
        metrics.put("coalescedWarps", (float) coalescedWarps);
        metrics.put("warpCoalescingRatio", warpGroups.size() > 0 ?
            (float) coalescedWarps / warpGroups.size() : 1.0f);
        metrics.put("averageStride", calculateAverageStride(accessPattern));
        metrics.put("nodesPerCacheLine", (float) (CACHE_LINE_SIZE / NODE_SIZE));

        var efficiency = totalTransactions > 0 ?
            (float) optimalTransactions / totalTransactions : 1.0f;

        log.debug("Coalescing analysis: efficiency={}, tetTypeCoherence={}, warps={}",
                String.format("%.2f", efficiency), String.format("%.2f", tetTypeCoherence),
                warpGroups.size());

        return new CoalescingProfile(efficiency, totalTransactions,
                                     optimalTransactions, tetTypeCoherence, metrics);
    }

    /**
     * Optimize ESVT data layout for better GPU coalescing: breadth-first sibling blocks, moved off a 64 byte line
     * where a later block can take its place (84 of 18,679 stay across a line on a solid sphere of radius 20 voxels,
     * 124 of 1,003 on a solid sphere of radius 14 voxels). Every child pointer, far pointer and voxel coordinate follows its node,
     * node 0 stays first and the node count is unchanged.
     *
     * @return the reordered tree; {@code originalData} when it has fewer than two nodes, is not a tree, or no layout fits the pointers
     */
    public ESVTData optimizeForCoalescing(ESVTData originalData) {
        return optimizeForCoalescing(originalData, ESVTLayout.MAX_FAR_ENTRIES);
    }

    /** As {@link #optimizeForCoalescing(ESVTData)} with a far-pointer table of at most {@code maxFarEntries}. */
    ESVTData optimizeForCoalescing(ESVTData originalData, int maxFarEntries) {
        if (originalData.nodes().length < 2) {
            return originalData;
        }
        var layout = ESVTLayout.relayoutOrNull(originalData, ESVTLayout.Order.BREADTH_FIRST, LINE_NODES,
                                               maxFarEntries);
        if (layout == null) {
            log.info("Breadth-first layout of {} nodes needs more far pointers than the format holds; "
                     + "using depth-first order", originalData.nodeCount());
            layout = ESVTLayout.relayoutOrNull(originalData, ESVTLayout.Order.DEPTH_FIRST, LINE_NODES, maxFarEntries);
        }
        if (layout == null) {
            return originalData;
        }
        if (log.isDebugEnabled()) {
            log.debug("Optimized for coalescing: {} nodes, mean lines per warp {} (was {})", layout.nodeCount(),
                      meanWarpLines(layout), meanWarpLines(originalData));
        }
        return layout;
    }

    /**
     * The mean number of distinct 64 byte lines that 32 neighbouring nodes of one level lie in (the nodes of one depth
     * in space-filling-curve order). It describes the array; it is not what a ray reads (see {@link ESVTLineMeasure}).
     * The least possible is 32 / 8 = 4. 0 for data that is not a tree.
     */
    public double meanWarpLines(ESVTData data) {
        return ESVTLayout.meanWarpLines(data, CACHE_LINE_SIZE / NODE_SIZE, WARP_SIZE);
    }

    /**
     * Analyze access pattern for coalescing characteristics.
     */
    public AccessPattern analyzeAccessPattern(int[] accessIndices, ESVTData data) {
        if (accessIndices.length == 0) {
            return new AccessPattern(accessIndices, "empty", 1.0f, new int[6]);
        }

        var nodes = data.nodes();
        var tetTypeDistribution = new int[6];

        // Count accesses by tetrahedron type
        for (int index : accessIndices) {
            if (index >= 0 && index < nodes.length) {
                var node = nodes[index];
                if (node.isValid()) {
                    var type = node.getTetType();
                    if (type >= 0 && type < 6) {
                        tetTypeDistribution[type]++;
                    }
                }
            }
        }

        // Classify pattern
        var patternType = classifyAccessPattern(accessIndices);
        var predictability = calculatePredictability(accessIndices);

        return new AccessPattern(accessIndices, patternType, predictability, tetTypeDistribution);
    }

    /**
     * Estimate bandwidth improvement from coalescing optimization.
     */
    public Map<String, Float> estimateBandwidthImprovement(ESVTData originalData) {
        var improvement = new HashMap<String, Float>();

        var originalProfile = analyzeCoalescingOpportunities(originalData);
        var optimizedData = optimizeForCoalescing(originalData);
        var optimizedProfile = analyzeCoalescingOpportunities(optimizedData);

        var efficiencyGain = optimizedProfile.getCoalescingEfficiency() -
                             originalProfile.getCoalescingEfficiency();
        var bandwidthReduction = originalProfile.getWastedBandwidth() -
                                 optimizedProfile.getWastedBandwidth();

        improvement.put("originalEfficiency", originalProfile.getCoalescingEfficiency());
        improvement.put("optimizedEfficiency", optimizedProfile.getCoalescingEfficiency());
        improvement.put("efficiencyGain", efficiencyGain);
        improvement.put("bandwidthReduction", bandwidthReduction);
        improvement.put("tetTypeCoherenceGain",
            optimizedProfile.getTetTypeCoherence() - originalProfile.getTetTypeCoherence());

        return improvement;
    }

    // Private helper classes and methods

    private static class WarpCoalescingAnalysis {
        final boolean isCoalesced;
        final int actualTransactions;
        final int optimalTransactions;

        WarpCoalescingAnalysis(boolean isCoalesced, int actualTransactions, int optimalTransactions) {
            this.isCoalesced = isCoalesced;
            this.actualTransactions = actualTransactions;
            this.optimalTransactions = optimalTransactions;
        }
    }

    private int[] generateTypicalAccessPattern(ESVTData data) {
        // Simulate typical traversal pattern: breadth first over the child pointers, resolved as the readers do
        var nodes = data.nodes();
        var pattern = new ArrayList<Integer>();
        var visited = new boolean[nodes.length];
        var queue = new ArrayDeque<Integer>();

        if (nodes.length > 0) {
            queue.add(0);
            visited[0] = true;
        }

        while (!queue.isEmpty() && pattern.size() < nodes.length) {
            var nodeIndex = queue.poll();
            pattern.add(nodeIndex);

            var node = nodes[nodeIndex];
            if (node.isValid() && node.getChildMask() != 0) {
                var childMask = node.getChildMask();

                for (int i = 0; i < 8; i++) {
                    if ((childMask & (1 << i)) != 0) {
                        int childIndex;
                        try {
                            childIndex = node.getChildIndex(i, nodeIndex, data.farPointers());
                        } catch (IllegalStateException e) {
                            continue; // a far node with no table: nothing to follow
                        }
                        if (childIndex >= 0 && childIndex < nodes.length && !visited[childIndex]) {
                            visited[childIndex] = true;
                            queue.add(childIndex);
                        }
                    }
                }
            }
        }

        return pattern.stream().mapToInt(Integer::intValue).toArray();
    }

    private List<int[]> groupByWarps(int[] accessPattern) {
        var warpGroups = new ArrayList<int[]>();

        for (int i = 0; i < accessPattern.length; i += WARP_SIZE) {
            var endIndex = Math.min(i + WARP_SIZE, accessPattern.length);
            var warpAccesses = Arrays.copyOfRange(accessPattern, i, endIndex);
            warpGroups.add(warpAccesses);
        }

        return warpGroups;
    }

    private WarpCoalescingAnalysis analyzeWarpCoalescing(int[] warpAccesses) {
        if (warpAccesses.length == 0) {
            return new WarpCoalescingAnalysis(true, 0, 0);
        }

        // Calculate memory addresses (8 bytes per node)
        var addresses = new long[warpAccesses.length];
        for (int i = 0; i < warpAccesses.length; i++) {
            addresses[i] = (long) warpAccesses[i] * NODE_SIZE;
        }

        // Find address range
        var minAddr = Arrays.stream(addresses).min().orElse(0L);
        var maxAddr = Arrays.stream(addresses).max().orElse(0L);
        var addressRange = maxAddr - minAddr + NODE_SIZE;

        // Calculate cache lines spanned
        var firstCacheLine = minAddr / CACHE_LINE_SIZE;
        var lastCacheLine = maxAddr / CACHE_LINE_SIZE;
        var cacheLineSpan = (int) (lastCacheLine - firstCacheLine + 1);

        // Optimal transactions: sequential access within minimal cache lines
        var optimalTransactions = Math.max(1, (int) ((addressRange + CACHE_LINE_SIZE - 1) / CACHE_LINE_SIZE));

        // Actual transactions based on cache line distribution
        var cacheLineAccesses = new HashSet<Long>();
        for (var addr : addresses) {
            cacheLineAccesses.add(addr / CACHE_LINE_SIZE);
        }
        var actualTransactions = cacheLineAccesses.size();

        // Consider coalesced if mostly sequential
        var isCoalesced = isSequentialAccess(warpAccesses) || (cacheLineSpan <= 2);

        return new WarpCoalescingAnalysis(isCoalesced, actualTransactions, optimalTransactions);
    }

    private float calculateTetTypeCoherence(ESVTNodeUnified[] nodes, int[] accessPattern) {
        if (accessPattern.length < 2) {
            return 1.0f;
        }

        var sameTypeTransitions = 0;
        var totalTransitions = 0;

        for (int i = 0; i < accessPattern.length - 1; i++) {
            var currIndex = accessPattern[i];
            var nextIndex = accessPattern[i + 1];

            if (currIndex >= 0 && currIndex < nodes.length &&
                nextIndex >= 0 && nextIndex < nodes.length) {
                var curr = nodes[currIndex];
                var next = nodes[nextIndex];

                if (curr.isValid() && next.isValid()) {
                    totalTransitions++;
                    if (curr.getTetType() == next.getTetType()) {
                        sameTypeTransitions++;
                    }
                }
            }
        }

        return totalTransitions > 0 ? (float) sameTypeTransitions / totalTransitions : 1.0f;
    }

    private boolean isSequentialAccess(int[] accesses) {
        if (accesses.length <= 1) return true;

        var sortedAccesses = Arrays.stream(accesses).sorted().toArray();
        var sequentialCount = 0;

        for (int i = 1; i < sortedAccesses.length; i++) {
            if (sortedAccesses[i] - sortedAccesses[i-1] <= 2) {
                sequentialCount++;
            }
        }

        return (float) sequentialCount / (sortedAccesses.length - 1) > 0.8f;
    }

    private String classifyAccessPattern(int[] accessIndices) {
        if (accessIndices.length <= 1) return "single";

        if (isSequentialAccess(accessIndices)) {
            return "sequential";
        }

        // Check for strided pattern
        var sortedAccesses = Arrays.stream(accessIndices).sorted().toArray();
        if (isStridedAccess(sortedAccesses)) {
            return "strided";
        }

        // Check for random pattern
        var uniqueAccesses = Arrays.stream(accessIndices).distinct().count();
        var spreadFactor = (sortedAccesses[sortedAccesses.length - 1] - sortedAccesses[0]) /
                          (double) uniqueAccesses;

        return spreadFactor > 10.0 ? "random" : "clustered";
    }

    private boolean isStridedAccess(int[] sortedAccesses) {
        if (sortedAccesses.length < 3) return false;

        var strides = new int[sortedAccesses.length - 1];
        for (int i = 1; i < sortedAccesses.length; i++) {
            strides[i-1] = sortedAccesses[i] - sortedAccesses[i-1];
        }

        var firstStride = strides[0];
        var consistentStrides = 0;

        for (var stride : strides) {
            if (Math.abs(stride - firstStride) <= 1) {
                consistentStrides++;
            }
        }

        return (float) consistentStrides / strides.length > 0.7f;
    }

    private float calculatePredictability(int[] accessIndices) {
        if (accessIndices.length <= 1) return 1.0f;

        var accessCounts = new HashMap<Integer, Integer>();
        for (int access : accessIndices) {
            accessCounts.merge(access, 1, Integer::sum);
        }

        var entropy = 0.0;
        var totalAccesses = accessIndices.length;

        for (var count : accessCounts.values()) {
            var probability = (double) count / totalAccesses;
            if (probability > 0) {
                entropy -= probability * Math.log(probability) / Math.log(2);
            }
        }

        var maxEntropy = Math.log(accessCounts.size()) / Math.log(2);
        return maxEntropy > 0 ? (float) (1.0 - entropy / maxEntropy) : 1.0f;
    }

    private float calculateAverageStride(int[] accessPattern) {
        if (accessPattern.length <= 1) return 0.0f;

        var totalStride = 0L;
        for (int i = 1; i < accessPattern.length; i++) {
            totalStride += Math.abs(accessPattern[i] - accessPattern[i-1]);
        }

        return (float) totalStride / (accessPattern.length - 1);
    }
}
