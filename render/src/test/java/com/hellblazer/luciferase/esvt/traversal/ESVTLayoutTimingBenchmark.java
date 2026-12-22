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
package com.hellblazer.luciferase.esvt.traversal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.optimization.ESVTLineMeasure;
import com.hellblazer.luciferase.esvt.optimization.ESVTOptimizationPipeline;

/**
 * Wall-clock time of the CPU traversal on the builder's layout, the depth-first pipeline result and the breadth-first
 * pipeline result, on the three scenes and the four cameras of {@code ESVTLineMeasureTest} (Luciferase-r8jrw).
 *
 * <p>{@code ESVTLineMeasureTest} counts the distinct 64 byte lines a ray touches: fewer for breadth first over all
 * rays, fewer for depth first over the rays that hit. This measures what the CPU traversal costs in time, which the
 * line count only suggests. Layouts are timed interleaved, in a different order each round, after a warm-up of full
 * passes over every layout; a round is {@value #PASSES} passes over every ray (or over the rays that hit). The table
 * gives the median and the minimum and maximum over {@value #ROUNDS} rounds, in nanoseconds per ray, separately for
 * all rays and for the rays that hit. The test asserts correctness only (every layout gives the same hit at the same
 * rays) and no time bound: the figures depend on the machine and are printed for reading. The largest scene (134,059
 * nodes, about 1 MB) fits in the cache of the machines this runs on, so the run cannot separate layouts on a tree
 * larger than the cache, where a layout's lines would cost memory reads; it shows only that the layouts cost the
 * same when the tree is resident.
 */
@Tag("performance")
@Timeout(60) // a hang guard, not a bound: the run takes 12 s on the laptop (build, optimize, warm-up and 9 rounds)
class ESVTLayoutTimingBenchmark {

    static final int WARMUP_PASSES = 6;
    static final int ROUNDS = 9; // at least 7
    static final int PASSES = 4;
    /** The cameras of {@code ESVTLineMeasure}; the hit count is checked against its own so a change there shows. */
    private static final float[][] CAMERAS = { { 1.25f, 1.15f, 1.05f }, { -0.8f, 0.45f, 0.9f }, { 0.55f, -0.8f, 0.35f },
                                               { 0.3f, 0.7f, -0.9f } };

    private static Map<String, ESVTData> scenes() {
        var scenes = new LinkedHashMap<String, ESVTData>();
        scenes.put("sphere", new ESVTBuilder().buildFromVoxels(ContourFixtures.sphere(32, 32, 32, 14f), 5, 64));
        scenes.put("block", new ESVTBuilder().buildFromVoxels(ContourFixtures.block(16, 48, 16, 48, 12, 30), 5, 64));
        scenes.put("large", new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(
        ContourFixtures.sphere(32, 32, 32, 20f), 6, 64));
        return scenes;
    }

    private static List<ESVTRay> allRays() {
        var rays = new ArrayList<ESVTRay>();
        for (var camera : CAMERAS) {
            rays.addAll(ESVTLineMeasure.rays(camera));
        }
        return rays;
    }

    private static boolean[] hitFlags(ESVTData data, List<ESVTRay> rays) {
        var traversal = new ESVTTraversal();
        var contours = data.hasContours() ? data.contours() : null;
        var flags = new boolean[rays.size()];
        for (int i = 0; i < flags.length; i++) {
            flags[i] = traversal.castRay(rays.get(i), data.nodes(), contours, data.farPointers(), 0).hit;
        }
        return flags;
    }

    /** One timed batch: the nanoseconds per ray over {@code PASSES} passes of {@code rays}. */
    private static double timeBatch(ESVTData data, ESVTTraversal traversal, List<ESVTRay> rays, long[] sink) {
        var contours = data.hasContours() ? data.contours() : null;
        var nodes = data.nodes();
        var far = data.farPointers();
        long hits = 0;
        long start = System.nanoTime();
        for (int p = 0; p < PASSES; p++) {
            for (var ray : rays) {
                if (traversal.castRay(ray, nodes, contours, far, 0).hit) {
                    hits++;
                }
            }
        }
        long ns = System.nanoTime() - start;
        sink[0] += hits;
        return (double) ns / ((double) PASSES * rays.size());
    }

    private static double[] stats(List<Double> samples) {
        var sorted = samples.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        double median = sorted.length % 2 == 1 ? sorted[sorted.length / 2]
                                               : (sorted[sorted.length / 2 - 1] + sorted[sorted.length / 2]) / 2;
        return new double[] { median, sorted[0], sorted[sorted.length - 1] };
    }

    @Test
    void wallClockOfTheBuilderDepthFirstAndBreadthFirstLayouts() {
        var rays = allRays();
        var out = new StringBuilder();
        out.append(String.format("%nCPU traversal time per ray by layout, ns (median [min, max] of %d interleaved rounds of %d "
                                 + "passes; %d rays, 4 cameras x %d x %d)%n", ROUNDS, PASSES, rays.size(),
                                 ESVTLineMeasure.RAYS_ACROSS, ESVTLineMeasure.RAYS_ACROSS));
        out.append(String.format("%-7s %-13s %8s %8s | %-26s | %-26s%n", "scene", "layout", "nodes", "hits",
                                 "all rays", "rays that hit"));
        long[] sink = new long[1];
        for (var scene : scenes().entrySet()) {
            var base = scene.getValue();
            var layouts = new LinkedHashMap<String, ESVTData>();
            layouts.put("builder", base);
            layouts.put("depth-first", ESVTOptimizationPipeline.createDefaultPipeline().optimize(base).optimizedData());
            layouts.put("breadth-first",
                        ESVTOptimizationPipeline.createBreadthFirstPipeline().optimize(base).optimizedData());
            // correctness: every layout hits at the same rays, and as many as ESVTLineMeasure counts
            boolean[] reference = hitFlags(base, rays);
            int hitCount = 0;
            for (boolean b : reference) {
                if (b) {
                    hitCount++;
                }
            }
            assertEquals(ESVTLineMeasure.measure(base).hits(), hitCount, scene.getKey() + ": the same cameras");
            assertTrue(hitCount > 100 && hitCount < rays.size(), scene.getKey() + ": hits and misses: " + hitCount);
            var hitRays = new ArrayList<ESVTRay>();
            for (int i = 0; i < reference.length; i++) {
                if (reference[i]) {
                    hitRays.add(rays.get(i));
                }
            }
            var traversals = new LinkedHashMap<String, ESVTTraversal>();
            for (var layout : layouts.entrySet()) {
                assertArrayEquals(reference, hitFlags(layout.getValue(), rays),
                                  scene.getKey() + " / " + layout.getKey() + ": the same rays hit");
                traversals.put(layout.getKey(), new ESVTTraversal());
            }
            // warm-up: full passes over every layout, both batches
            for (int w = 0; w < WARMUP_PASSES; w++) {
                for (var layout : layouts.entrySet()) {
                    timeBatch(layout.getValue(), traversals.get(layout.getKey()), rays, sink);
                    timeBatch(layout.getValue(), traversals.get(layout.getKey()), hitRays, sink);
                }
            }
            var all = new LinkedHashMap<String, List<Double>>();
            var onHits = new LinkedHashMap<String, List<Double>>();
            var names = new ArrayList<>(layouts.keySet());
            for (var n : names) {
                all.put(n, new ArrayList<>());
                onHits.put(n, new ArrayList<>());
            }
            for (int round = 0; round < ROUNDS; round++) {
                // rotate the order so no layout is always first or always last
                for (int k = 0; k < names.size(); k++) {
                    var n = names.get((k + round) % names.size());
                    all.get(n).add(timeBatch(layouts.get(n), traversals.get(n), rays, sink));
                    onHits.get(n).add(timeBatch(layouts.get(n), traversals.get(n), hitRays, sink));
                }
            }
            for (var n : names) {
                var a = stats(all.get(n));
                var h = stats(onHits.get(n));
                out.append(String.format("%-7s %-13s %8d %8d | %8.0f [%7.0f, %7.0f] | %8.0f [%7.0f, %7.0f]%n",
                                         scene.getKey(), n, layouts.get(n).nodeCount(), hitCount, a[0], a[1], a[2], h[0],
                                         h[1], h[2]));
            }
        }
        out.append(String.format("(sink %d: keeps the traversals from being optimized away; java %s, %s %s, %d cores)%n",
                                 sink[0], System.getProperty("java.version"), System.getProperty("os.name"),
                                 System.getProperty("os.arch"), Runtime.getRuntime().availableProcessors()));
        System.out.println(out);
        assertTrue(sink[0] > 0);
    }
}
