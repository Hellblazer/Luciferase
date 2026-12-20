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
     * Create a default pipeline with recommended optimizers.
     *
     * <p><b>What each stage does to the tree.</b> Every stage returns a tree that casts the same rays as its input,
     * with every child pointer, far pointer and per-leaf voxel coordinate following its node:
     * <ol>
     *   <li><b>MemoryOptimizer</b> - depth-first sibling blocks, none across a 64 byte cache line.</li>
     *   <li><b>BandwidthOptimizer</b> - leaves the nodes as they are.</li>
     *   <li><b>CoalescingOptimizer</b> - breadth-first sibling blocks, none across a 64 byte cache line. It lays out
     *       the tree from its structure, not from the order it is given, so it replaces the order the memory stage
     *       chose: in the default pipeline the layout the caller gets is the coalescing layout.</li>
     *   <li><b>TraversalOptimizer</b> - works on ray coherence and returns the data unchanged.</li>
     * </ol>
     *
     * @return configured pipeline with all default optimizers
     */
    public static ESVTOptimizationPipeline createDefaultPipeline() {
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

    @Override
    protected StepResult<ESVTData> executeOptimizerStep(Optimizer<ESVTData> optimizer, ESVTData inputData) {
        var timer = this.clock;  // read the volatile once: start and end of the step use one clock
        var stepStartTime = timer.nanoTime();
        var optimizerName = optimizer.getName();

        try {
            ESVTData optimizedData = null;
            var improvementFactor = 1.0f;
            var stepMetrics = new HashMap<String, Float>();

            // Execute optimizer based on type
            if (optimizer instanceof ESVTMemoryOptimizer memoryOptimizer) {
                var profile = memoryOptimizer.analyzeMemoryLayout(inputData);
                optimizedData = memoryOptimizer.optimizeMemoryLayout(inputData);
                improvementFactor = 1.0f + profile.getCacheEfficiency() * 0.15f;
                stepMetrics.put("cacheEfficiency", profile.getCacheEfficiency());
                stepMetrics.put("spatialLocality", profile.getSpatialLocality());

            } else if (optimizer instanceof ESVTBandwidthOptimizer bandwidthOptimizer) {
                var profile = bandwidthOptimizer.analyzeBandwidthUsage(inputData, new int[0]);
                optimizedData = bandwidthOptimizer.optimizeForStreaming(inputData, 1024);
                improvementFactor = 1.0f + profile.getBandwidthReduction() * 0.25f;
                stepMetrics.put("bandwidthReduction", profile.getBandwidthReduction());

            } else if (optimizer instanceof ESVTTraversalOptimizer) {
                // Traversal optimizer returns optimized traversal order, not new data
                optimizedData = inputData;
                improvementFactor = 1.05f; // Conservative estimate
                stepMetrics.put("traversalOptimization", 1.0f);

            } else if (optimizer instanceof ESVTCoalescingOptimizer coalescingOptimizer) {
                var profile = coalescingOptimizer.analyzeCoalescingOpportunities(inputData);
                optimizedData = coalescingOptimizer.optimizeForCoalescing(inputData);
                improvementFactor = 1.0f + profile.getCoalescingEfficiency() * 0.2f;
                stepMetrics.put("coalescingEfficiency", profile.getCoalescingEfficiency());

            } else {
                // Generic optimizer - assume no change but record execution
                optimizedData = inputData;
                improvementFactor = 1.0f;
                stepMetrics.put("genericOptimization", 1.0f);
            }

            var executionTimeMs = (timer.nanoTime() - stepStartTime) / 1_000_000.0f;

            var stepDetails = new HashMap<String, Object>();
            stepDetails.put("inputNodeCount", inputData.nodeCount());
            stepDetails.put("outputNodeCount", optimizedData != null ? optimizedData.nodeCount() : 0);
            stepDetails.put("optimizerType", optimizerName);
            stepDetails.put("tetrahedral", true);
            stepDetails.put("nodeSize", 8); // 8-byte nodes
            stepDetails.put("tetrahedronTypes", 6); // S0-S5
            stepMetrics.forEach((k, v) -> stepDetails.put(k, v));

            var step = new OptimizationStep(optimizerName, executionTimeMs, improvementFactor, stepDetails);

            return new StepResult<>(optimizedData, step, improvementFactor, stepMetrics);

        } catch (Exception e) {
            var executionTimeMs = (timer.nanoTime() - stepStartTime) / 1_000_000.0f;
            return createErrorResult(optimizer, inputData, e.getMessage(), executionTimeMs);
        }
    }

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
