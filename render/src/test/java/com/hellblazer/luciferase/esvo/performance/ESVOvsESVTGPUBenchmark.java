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
package com.hellblazer.luciferase.esvo.performance;

import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The ESVO (octree) and ESVT (tetrahedral) kernels on one scene, over ray counts and tree depths. A time is reported
 * only after both dispatches' results have been compared with their CPU readers on a sample of the rays.
 *
 * <p>The two trees hold the same voxels, each in its own subdivision, so their nodes and hits differ.
 *
 * <p>Run with: {@code RUN_GPU_TESTS=true mvn test -pl render -Dtest=ESVOvsESVTGPUBenchmark}
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@EnabledIfEnvironmentVariable(named = "RUN_GPU_TESTS", matches = "true")
public class ESVOvsESVTGPUBenchmark {

    private static final Logger log = LoggerFactory.getLogger(ESVOvsESVTGPUBenchmark.class);

    private static final int[] RAY_COUNTS  = {1_000, 10_000, 100_000, 1_000_000};
    private static final int[] TREE_DEPTHS = {4, 6, 8};
    private static final int   WARMUP      = 3;
    private static final int   ITERATIONS  = 10;
    private static final int   SAMPLE      = 1_000;

    @Test
    @DisplayName("ESVO vs ESVT GPU Performance Comparison")
    void benchmarkESVOvsESVT() {
        var disabled = ESVOKernelHarness.disabledReason();
        Assumptions.assumeTrue(disabled == null, disabled);
        Assumptions.assumeTrue(ESVOKernelHarness.deviceAvailable(), "no OpenCL GPU device");
        try (var harness = new ESVOKernelHarness()) {
            for (int depth : TREE_DEPTHS) {
                var octree = ESVOKernelHarness.tree(depth);
                var reader = ESVOTraversal.Tree.of(octree);
                var tetree = ESVOKernelHarness.tetrahedralTree(depth);
                for (int rayCount : RAY_COUNTS) {
                    var rays = ESVOKernelHarness.rays(rayCount);

                    harness.load(octree, rays);
                    double esvo = millis(harness);
                    var octreeParity = harness.verify(reader, rays, SAMPLE); // throws before any time is reported

                    harness.load(tetree, rays);
                    double esvt = millis(harness);
                    var tetreeParity = harness.verify(tetree, rays, SAMPLE);

                    log.info("depth {}, {} rays: ESVO {} ms ({} nodes, {} of {} checked rays hit), "
                             + "ESVT {} ms ({} nodes, {} of {} checked rays hit), ESVT/ESVO {}", depth, rayCount,
                             String.format("%.3f", esvo), octree.getNodeCount(), octreeParity.hits(),
                             octreeParity.sampled(), String.format("%.3f", esvt), tetree.nodeCount(),
                             tetreeParity.cpuHits(), tetreeParity.rays(), String.format("%.2f", esvt / esvo));
                }
            }
        }
    }

    /** Mean milliseconds of a dispatch of the kernel loaded last. */
    private static double millis(ESVOKernelHarness harness) {
        for (int i = 0; i < WARMUP; i++) {
            harness.dispatch();
        }
        long total = 0;
        for (int i = 0; i < ITERATIONS; i++) {
            total += harness.dispatch();
        }
        return total / (double) ITERATIONS / 1e6;
    }
}
