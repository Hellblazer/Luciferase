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

import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.traversal.ESVTAccessTrace;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cache lines a traversal touches per ray, on the builder's layout and on the layouts the optimizers write
 * (Luciferase-r8jrw). Prints the table the README and the optimizer javadocs quote.
 */
@Timeout(300)
class ESVTLineMeasureTest {

    private static final Map<String, ESVTData> SCENES = new LinkedHashMap<>();

    @BeforeAll
    static void buildScenes() {
        // Built without contours: the readers clip the ray to the contour slab (2026-12-22), which adds visits to the
        // leaves behind a clipped one, so the lines per ray of a contoured tree are another figure (sphere, builder
        // layout: 4.095 against 4.033; ESVTLineMeasureTest.theClipAddsVisitsToTheLeavesBehindAClippedOne). The table
        // below is the traversal of the tree itself, which a layout changes and a contour does not
        SCENES.put("sphere", new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(
            ContourFixtures.sphere(32, 32, 32, 14f), 5, 64));
        SCENES.put("block", new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(
            ContourFixtures.block(16, 48, 16, 48, 12, 30), 5, 64));
        // a solid sphere of radius 20 voxels (33,000 voxels): a tree of this size needs far pointers
        SCENES.put("large", new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(
            ContourFixtures.sphere(32, 32, 32, 20f), 6, 64));
    }

    private static Map<String, UnaryOperator<ESVTData>> layouts() {
        var memory = new ESVTMemoryOptimizer();
        var coalescing = new ESVTCoalescingOptimizer();
        var map = new LinkedHashMap<String, UnaryOperator<ESVTData>>();
        map.put("builder", d -> d);
        map.put("depth-first, line", memory::optimizeMemoryLayout);
        map.put("breadth-first, line", coalescing::optimizeForCoalescing);
        map.put("depth-first, no line", d -> ESVTLayout.relayout(d, ESVTLayout.Order.DEPTH_FIRST, 1));
        map.put("breadth-first, no line", memory::optimizeBreadthFirst);
        return map;
    }

    /**
     * The figures the README, the optimizer javadocs and the PR quote: {nodeLinesPerRay, nodeLinesPerHit,
     * farLinesPerRay} for every scene and layout, in the order of {@link #layouts()}. A change to a layout or to the
     * traversal moves them, and the docs must then be edited with this table.
     */
    private static final Map<String, double[][]> EXPECTED = Map.of(
        "sphere", new double[][] { { 4.033, 6.726, 0 }, { 3.812, 6.956, 0 }, { 3.395, 7.002, 0 }, { 4.033, 6.726, 0 },
                                   { 3.371, 6.942, 0 } },
        "block", new double[][] { { 3.707, 6.806, 0 }, { 3.624, 6.881, 0 }, { 3.575, 7.053, 0 }, { 3.707, 6.806, 0 },
                                  { 3.669, 7.145, 0 } },
        "large", new double[][] { { 7.210, 10.474, 0.672 }, { 6.915, 10.140, 0.675 }, { 6.704, 10.456, 0.190 },
                                  { 7.210, 10.474, 0.672 }, { 6.552, 10.270, 0.210 } });

    @Test
    void linesPerRayOfEveryLayout() {
        var out = new StringBuilder("\nDistinct 64 byte lines the CPU traversal touches per ray (4 cameras x 48 x 48 rays)\n");
        out.append(String.format("%-7s %-24s %8s %8s %9s %9s %9s %8s%n", "scene", "layout", "nodes", "hits",
                                 "lines/ray", "on hits", "far/ray", "reads"));
        for (var scene : SCENES.entrySet()) {
            int hits = -1;
            int row = 0;
            for (var layout : layouts().entrySet()) {
                var data = layout.getValue().apply(scene.getValue());
                var f = ESVTLineMeasure.measure(data);
                if (hits < 0) {
                    hits = f.hits();
                }
                var label = scene.getKey() + " / " + layout.getKey();
                assertEquals(hits, f.hits(), label + ": a layout changes no ray");
                assertEquals(9216, f.rays(), label);
                // Reads can only exceed lines (a node read twice, nodes sharing a line); a ray reads the root
                assertTrue(f.nodeReadsPerRay() >= f.nodeLinesPerRay() && f.nodeLinesPerRay() >= 1.0, label);
                var expected = EXPECTED.get(scene.getKey())[row++];
                assertEquals(expected[0], f.nodeLinesPerRay(), 0.0006, label + ": lines per ray");
                assertEquals(expected[1], f.nodeLinesPerHit(), 0.0006, label + ": lines per ray on hits");
                assertEquals(expected[2], f.farLinesPerRay(), 0.0006, label + ": far-table lines per ray");
                out.append(String.format("%-7s %-24s %8d %8d %9.3f %9.3f %9.3f %8.2f%n", scene.getKey(),
                                         layout.getKey(), data.nodeCount(), f.hits(), f.nodeLinesPerRay(),
                                         f.nodeLinesPerHit(), f.farLinesPerRay(), f.nodeReadsPerRay()));
            }
        }
        System.out.println(out);
    }

    /**
     * The depth-first order without the line rule is the builder's own layout: the same nodes in the same order on the
     * sphere and the block. On the large tree the far-pointer indices differ, and the traversal touches the same lines
     * per ray ({@link #EXPECTED}: 7.210 for both).
     */
    @Test
    void depthFirstWithoutTheLineRuleIsTheBuildersLayout() {
        for (var name : new String[] { "sphere", "block" }) {
            var data = SCENES.get(name);
            var same = ESVTLayout.relayout(data, ESVTLayout.Order.DEPTH_FIRST, 1);
            assertTrue(ESVTLayout.sameLayout(data, same), name + ": same nodes in the same order");
        }
    }

    /**
     * The default pipeline's result is the depth-first layout, and the lines per ray are the table's depth-first row
     * (the owner's decision of 2026-12-20); the breadth-first pipeline's result is the breadth-first row.
     */
    @Test
    void theDefaultPipelineEndsDepthFirstAndTheBreadthFirstPipelineEndsBreadthFirst() {
        var memory = new ESVTMemoryOptimizer();
        var coalescing = new ESVTCoalescingOptimizer();
        for (var scene : SCENES.entrySet()) {
            var data = scene.getValue();
            var deflt = ESVTOptimizationPipeline.createDefaultPipeline().optimize(data).optimizedData();
            var breadth = ESVTOptimizationPipeline.createBreadthFirstPipeline().optimize(data).optimizedData();
            // The far-pointer table of a tree that needs one is numbered in the order its input was laid out, so on the
            // large tree the two routes to the same node order differ in the far indices; the node order is checked
            // by the lines per ray below, and exactly on the two trees without a far table
            if (data.farPointerCount() == 0) {
                assertTrue(ESVTLayout.sameLayout(deflt, memory.optimizeMemoryLayout(data)),
                           scene.getKey() + ": default is depth first");
                assertTrue(ESVTLayout.sameLayout(breadth, coalescing.optimizeForCoalescing(data)),
                           scene.getKey() + ": breadth-first pipeline is breadth first");
            }
            assertTrue(!ESVTLayout.sameLayout(deflt, breadth), scene.getKey() + ": the two differ");
            var row = EXPECTED.get(scene.getKey());
            var figures = ESVTLineMeasure.measure(deflt);
            System.out.printf("DEFAULT PIPELINE %s: %.3f node lines/ray, %.3f far lines/ray (depth first row %.3f / %.3f)%n",
                              scene.getKey(), figures.nodeLinesPerRay(), figures.farLinesPerRay(), row[1][0], row[1][2]);
            assertEquals(row[1][0], figures.nodeLinesPerRay(), 0.0006, scene.getKey() + " default");
            assertEquals(row[2][0], ESVTLineMeasure.measure(breadth).nodeLinesPerRay(), 0.0006,
                         scene.getKey() + " breadth first");
        }
    }

    /**
     * The clip against the contour slab sends a ray on to the leaves behind one it misses, so the contoured sphere
     * touches more lines per ray than the same tree without contours (4.092 against 4.033 in the builder's layout, on
     * the same 9216 rays).
     */
    @Test
    void theClipAddsVisitsToTheLeavesBehindAClippedOne() {
        var voxels = ContourFixtures.sphere(32, 32, 32, 14f);
        var plain = ESVTLineMeasure.measure(new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(voxels, 5, 64));
        var contoured = ESVTLineMeasure.measure(new ESVTBuilder().buildFromVoxels(voxels, 5, 64));
        System.out.printf("CLIP LINES: sphere builder layout %.3f lines/ray plain, %.3f contoured; hits %d and %d%n",
                          plain.nodeLinesPerRay(), contoured.nodeLinesPerRay(), plain.hits(), contoured.hits());
        assertEquals(4.033, plain.nodeLinesPerRay(), 0.0006);
        assertEquals(4.092, contoured.nodeLinesPerRay(), 0.0006);
        assertTrue(contoured.hits() < plain.hits(), "the clip drops some hits");
    }

    /** The figures agree with a count made by a separate trace over the same rays. */
    @Test
    void figuresMatchAnIndependentCount() {
        var data = SCENES.get("large");
        var nodeLines = new java.util.HashSet<Integer>();
        var farLines = new java.util.HashSet<Integer>();
        var traversal = new ESVTTraversal();
        traversal.setAccessTrace(new ESVTAccessTrace() {
            @Override
            public void nodeRead(int index) {
                nodeLines.add(index >> 3);
            }

            @Override
            public void farPointerRead(int index) {
                farLines.add(index >> 4);
            }
        });
        long nodeTotal = 0, farTotal = 0;
        int rays = 0;
        for (var camera : new float[][] { { 1.25f, 1.15f, 1.05f }, { -0.8f, 0.45f, 0.9f }, { 0.55f, -0.8f, 0.35f },
                                          { 0.3f, 0.7f, -0.9f } }) {
            for (var ray : ESVTLineMeasure.rays(camera)) {
                nodeLines.clear();
                farLines.clear();
                traversal.castRay(ray, data.nodes(), null, data.farPointers(), 0);
                nodeTotal += nodeLines.size();
                farTotal += farLines.size();
                rays++;
            }
        }
        var figures = ESVTLineMeasure.measure(data);
        assertEquals(rays, figures.rays());
        assertEquals((double) nodeTotal / rays, figures.nodeLinesPerRay(), 1e-12);
        assertEquals((double) farTotal / rays, figures.farLinesPerRay(), 1e-12);
        assertTrue(figures.farLinesPerRay() > 0, "the large tree has far pointers and the traversal reads them");
        assertEquals(0.0, ESVTLineMeasure.measure(SCENES.get("sphere")).farLinesPerRay(), "no far pointer, no far read");
    }

    /** With no trace set the traversal returns what it returns with one: the trace only observes. */
    @Test
    void aTraceDoesNotChangeTheResult() {
        var data = SCENES.get("block");
        var plain = new ESVTTraversal();
        var traced = new ESVTTraversal();
        traced.setAccessTrace(new ESVTAccessTrace() {
            @Override
            public void nodeRead(int index) {
            }

            @Override
            public void farPointerRead(int index) {
            }
        });
        for (var ray : ESVTLineMeasure.rays(new float[] { 1.25f, 1.15f, 1.05f })) {
            var a = plain.castRay(ray, data.nodes(), data.contours(), data.farPointers(), 0);
            var b = traced.castRay(ray, data.nodes(), data.contours(), data.farPointers(), 0);
            assertEquals(a.hit, b.hit);
            assertEquals(a.t, b.t);
            assertEquals(a.iterations, b.iterations);
        }
    }
}
