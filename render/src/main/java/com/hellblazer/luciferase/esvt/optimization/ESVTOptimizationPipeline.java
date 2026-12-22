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
import com.hellblazer.luciferase.sparse.optimization.AbstractOptimizationPipeline;
import com.hellblazer.luciferase.sparse.optimization.OptimizationStep;
import com.hellblazer.luciferase.sparse.optimization.Optimizer;

import java.util.HashMap;
import java.util.Map;

/**
 * Integrated optimization pipeline for ESVT tetrahedral implementations.
 *
 * <p>Coordinates multiple optimization strategies for comprehensive performance
 * improvement of tetrahedral sparse voxel data structures.
 *
 * <p>Extends {@link AbstractOptimizationPipeline} to share common pipeline logic
 * with ESVO implementation.
 *
 * <p>Key differences from ESVO optimization:
 * <ul>
 *   <li>8-byte node size (vs 12-16 bytes for ESVO)</li>
 *   <li>6 tetrahedron types (S0-S5) with different traversal patterns</li>
 *   <li>Moller-Trumbore intersection requires different cache patterns</li>
 *   <li>Tetrahedral subdivision creates different memory access patterns</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
public class ESVTOptimizationPipeline extends AbstractOptimizationPipeline<ESVTData> {

    /**
     * Create a default pipeline with recommended optimizers. The tree it returns is laid out depth first.
     *
     * <p><b>What each stage does to the tree.</b> Every stage returns a tree that casts the same rays as its input,
     * with every child pointer, far pointer and per-leaf voxel coordinate following its node:
     * <ol>
     *   <li><b>CoalescingOptimizer</b> - breadth-first sibling blocks, moved off a 64 byte cache line where a later block can take the place.</li>
     *   <li><b>BandwidthOptimizer</b> - leaves the nodes as they are.</li>
     *   <li><b>MemoryOptimizer</b> - depth-first sibling blocks, moved off a 64 byte cache line where a later block can take the place.</li>
     *   <li><b>TraversalOptimizer</b> - works on ray coherence and returns the data unchanged.</li>
     * </ol>
     * Both layout stages lay the tree out from its structure, not from the order they are given, so the last of them
     * to run decides the layout. Memory runs last here: the owner chose depth first as the default on 2026-12-20. The
     * distinct 64 byte lines a ray touches per ray ({@code ESVTLineMeasureTest} prints the table, over 4 cameras of 48 x 48
     * rays): sphere 4.033 on the builder's layout, 3.812 depth first, 3.395 breadth first; block 3.707, 3.624, 3.575;
     * large sphere (134,059 nodes, far pointers) 7.210, 6.915, 6.704. Breadth first touches fewer lines than depth
     * first on all three scenes, by 11 percent on the sphere. On the large sphere it also reads the far table less,
     * 0.190 lines per ray against 0.675 for depth first (the builder's layout reads 0.672). Depth first stays the
     * default: that is the owner's decision of 2026-12-20, and the figures above are not a reason to reverse it
     * without one. Neither optimizer takes every block off a line: on the large sphere 7,783 of 18,679 blocks still
     * straddle after the memory optimizer and 84 after the coalescing one, because 14,982 of the blocks are full
     * 8-node blocks that can only be exchanged for one another.
     * {@link #createBreadthFirstPipeline()} is the same four stages with coalescing last.
     *
     * @return configured pipeline with all default optimizers
     */
    public static ESVTOptimizationPipeline createDefaultPipeline() {
        var pipeline = new ESVTOptimizationPipeline();
        pipeline.addOptimizer(new ESVTCoalescingOptimizer());
        pipeline.addOptimizer(new ESVTBandwidthOptimizer());
        pipeline.addOptimizer(new ESVTMemoryOptimizer());
        pipeline.addOptimizer(new ESVTTraversalOptimizer());
        return pipeline;
    }

    /**
     * The four default stages with the breadth-first stage (coalescing) last, so the tree comes back laid out breadth
     * first. This was the default order before 2026-12-20; {@code esvt optimize --layout breadth-first} selects it.
     */
    public static ESVTOptimizationPipeline createBreadthFirstPipeline() {
        var pipeline = new ESVTOptimizationPipeline();
        pipeline.addOptimizer(new ESVTMemoryOptimizer());
        pipeline.addOptimizer(new ESVTBandwidthOptimizer());
        pipeline.addOptimizer(new ESVTCoalescingOptimizer());
        pipeline.addOptimizer(new ESVTTraversalOptimizer());
        return pipeline;
    }

    @Override
    protected String getDataTypeName() {
        return "ESVT";
    }

    /**
     * Run one stage and report what it did to the layout, from the nodes it returned.
     *
     * <p>No improvement factor is computed: the step's factor is 1.0 and the report's overall factor is 1.0, because
     * nothing here measures a stage's effect on a traversal (what does is {@link ESVTLineMeasure}). The step details
     * hold the node counts, whether the layout changed, for a stage that was meant to reorder and did not the reason,
     * and for a stage that threw the error (the input goes on unchanged and the failure is logged at warn).
     */
    @Override
    protected StepResult<ESVTData> executeOptimizerStep(Optimizer<ESVTData> optimizer, ESVTData inputData) {
        var timer = this.clock;  // read the volatile once: start and end of the step use one clock
        var stepStartTime = timer.nanoTime();
        var optimizerName = optimizer.getName();

        try {
            var optimizedData = optimizer.optimize(inputData);
            if (optimizedData == null) {
                throw new IllegalStateException(optimizerName + " returned no data");
            }
            var executionTimeMs = (timer.nanoTime() - stepStartTime) / 1_000_000.0f;

            var stepDetails = new HashMap<String, Object>();
            stepDetails.put("inputNodeCount", inputData.nodeCount());
            stepDetails.put("outputNodeCount", optimizedData.nodeCount());
            stepDetails.put("optimizerType", optimizerName);
            stepDetails.put("nodeSize", 8); // 8-byte nodes

            boolean reorders = optimizer instanceof ESVTMemoryOptimizer || optimizer instanceof ESVTCoalescingOptimizer;
            boolean same = ESVTLayout.sameLayout(inputData, optimizedData);
            stepDetails.put("layoutChanged", !same);
            if (same) {
                stepDetails.put("layoutLeftAsIs", !reorders ? "this stage does not reorder nodes"
                                                  : optimizedData == inputData ? ESVTLayout.whyUnchanged(inputData)
                                                                               : "the nodes were already in the order "
                                                                                 + "this stage writes");
            }
            if (reorders) {
                stepDetails.put("blocksAcrossCacheLinesBefore", ESVTLayout.blocksStraddling(inputData, LINE_NODES));
                stepDetails.put("blocksAcrossCacheLinesAfter", ESVTLayout.blocksStraddling(optimizedData, LINE_NODES));
            }

            var step = new OptimizationStep(optimizerName, executionTimeMs, 1.0f, stepDetails);
            return new StepResult<>(optimizedData, step, 1.0f, Map.of());

        } catch (Exception e) {
            var executionTimeMs = (timer.nanoTime() - stepStartTime) / 1_000_000.0f;
            return createErrorResult(optimizer, inputData, e, executionTimeMs);
        }
    }

    /** The summary of a run: counts only, no improvement figure and no ranking of stages by one. */
    @Override
    protected Map<String, Object> createOptimizationSummary(java.util.List<OptimizationStep> steps,
                                                            float cumulativeImprovement) {
        var summary = new HashMap<String, Object>();
        summary.put("totalSteps", steps.size());
        summary.put("totalExecutionTimeMs", steps.stream().map(OptimizationStep::executionTimeMs)
                                                 .reduce(0.0f, Float::sum));
        summary.put("stepsThatChangedLayout",
                    steps.stream().filter(st -> Boolean.TRUE.equals(st.details().get("layoutChanged"))).count());
        summary.put("stepsThatFailed", steps.stream().filter(OptimizationStep::hasError).count());
        return summary;
    }

    /** Nodes in a line of 64 bytes. */
    private static final int LINE_NODES = 8;

    // === Legacy inner classes for backward compatibility ===
    // These delegate to the shared classes in sparse.optimization

    /**
     * @deprecated Use {@link com.hellblazer.luciferase.sparse.optimization.OptimizationResult} instead
     */
    @Deprecated
    public static class OptimizationResult {
        private final ESVTData optimizedData;
        private final OptimizationReport optimizationReport;
        private final Map<String, Float> performanceMetrics;

        public OptimizationResult(ESVTData optimizedData,
                                  OptimizationReport report,
                                  Map<String, Float> performanceMetrics) {
            this.optimizedData = optimizedData;
            this.optimizationReport = report;
            this.performanceMetrics = new HashMap<>(performanceMetrics);
        }

        public ESVTData getOptimizedData() { return optimizedData; }
        public OptimizationReport getOptimizationReport() { return optimizationReport; }
        public Map<String, Float> getPerformanceMetrics() {
            return java.util.Collections.unmodifiableMap(performanceMetrics);
        }
    }

    /**
     * @deprecated Use {@link com.hellblazer.luciferase.sparse.optimization.OptimizationReport} instead
     */
    @Deprecated
    public static class OptimizationReport {
        private final java.util.List<OptimizationStep> optimizationSteps;
        private final float totalOptimizationTime;
        private final float overallImprovement;
        private final Map<String, Object> summary;

        public OptimizationReport(java.util.List<OptimizationStep> steps, float totalTime,
                                  float overallImprovement, Map<String, Object> summary) {
            this.optimizationSteps = new java.util.ArrayList<>(steps);
            this.totalOptimizationTime = totalTime;
            this.overallImprovement = overallImprovement;
            this.summary = new HashMap<>(summary);
        }

        public java.util.List<OptimizationStep> getOptimizationSteps() {
            return java.util.Collections.unmodifiableList(optimizationSteps);
        }
        public float getTotalOptimizationTime() { return totalOptimizationTime; }
        public float getOverallImprovement() { return overallImprovement; }
        public Map<String, Object> getSummary() { return java.util.Collections.unmodifiableMap(summary); }
    }

    /**
     * @deprecated Use {@link com.hellblazer.luciferase.sparse.optimization.OptimizationStep} instead
     */
    @Deprecated
    public static class LegacyOptimizationStep {
        private final String optimizerName;
        private final float executionTime;
        private final float improvementFactor;
        private final Map<String, Object> stepDetails;

        public LegacyOptimizationStep(String optimizerName, float executionTime,
                                      float improvementFactor, Map<String, Object> details) {
            this.optimizerName = optimizerName;
            this.executionTime = executionTime;
            this.improvementFactor = improvementFactor;
            this.stepDetails = new HashMap<>(details);
        }

        public String getOptimizerName() { return optimizerName; }
        public float getExecutionTime() { return executionTime; }
        public float getImprovementFactor() { return improvementFactor; }
        public Map<String, Object> getStepDetails() { return java.util.Collections.unmodifiableMap(stepDetails); }
    }

    /**
     * @deprecated Use {@link com.hellblazer.luciferase.sparse.optimization.OptimizerStats} instead
     */
    @Deprecated
    public static class OptimizerStats extends com.hellblazer.luciferase.sparse.optimization.OptimizerStats {
    }
}
