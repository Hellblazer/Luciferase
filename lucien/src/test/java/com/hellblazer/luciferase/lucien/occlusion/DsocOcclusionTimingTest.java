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
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Does DSOC save time on a scene that has real occluders? (Luciferase-8znoq.71.)
 * <p>
 * The scene is {@link DsocOcclusionScene}: thin slab occluders between the camera and many small entities, at 1k, 10k
 * and 50k entities and with 4, 16 and 48 occluders. For each scene three indexes of one type are built from the same
 * seed and timed in alternating windows, the way {@code DSOCPerformanceRegressionTest.medianPairSpeedup} does it
 * (warm-up window, then {@link #TRIALS} timed windows that swap which side goes first, median of the windows, median of
 * {@code pairs} fresh pairs):
 * <ul>
 *   <li><b>standard</b>: no DSOC, {@code frustumCullVisible} is the standard cull;</li>
 *   <li><b>shipped</b>: {@code enableDSOC} only, the Z-buffer activates itself, {@code frustumCullVisible} with the
 *   controller's skip rule and auto-disable in front of the occlusion path;</li>
 *   <li><b>raw</b>: {@code enableDSOC} and a forced Z-buffer, {@code frustumCullVisibleWithDSOC} called directly, so
 *   the occlusion path runs on every call whatever the safety valve would decide.</li>
 * </ul>
 * The printed ratios are standard time over the side's time; above 1.0 the side is faster. This test measures and
 * prints. It asserts only what makes the measurement mean something: the occlusion path ran, and it culled.
 * It does not assert that DSOC is fast enough; whether it is, and where it loses, is in the table.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
class DsocOcclusionTimingTest {

    private static final int   TRIALS = 5;
    private static final long  SEED   = 20_261_220L;
    private static final int[] ENTITY_COUNTS = { 1_000, 10_000, 50_000 };
    private static final int[] OCCLUDER_COUNTS = { 4, 16, 48 };

    private static long median(long[] values) {
        var sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    /** Wall time of {@code iterations} calls, in nanoseconds. */
    private static long window(Runnable call, int iterations) {
        long start = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            call.run();
        }
        return System.nanoTime() - start;
    }

    private record Row(String kind, int entities, int occluders, double standardMs, double shippedMs, double rawMs,
                       int standardCount, int rawCount, long dsocFrames, long standardFrames, boolean autoDisabled) {
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private Row measureOne(DsocOcclusionScene.Kind kind, int entities, int occluders, int pairs, int iterations)
    throws Exception {
        var standardTimes = new long[pairs];
        var shippedTimes = new long[pairs];
        var rawTimes = new long[pairs];
        int standardCount = 0, rawCount = 0;
        long dsocFrames = 0, standardFrames = 0;
        boolean autoDisabled = false;
        for (int p = 0; p < pairs; p++) {
            var standard = new DsocOcclusionScene(kind, entities, occluders, SEED);
            var shipped = new DsocOcclusionScene(kind, entities, occluders, SEED);
            var raw = new DsocOcclusionScene(kind, entities, occluders, SEED);
            shipped.index.enableDSOC(shipped.config(), 512, 512);
            shipped.applyCameraToIndex();
            raw.index.enableDSOC(raw.config(), 512, 512);
            raw.applyCameraToIndex();
            raw.index.forceZBufferActivation();
            var rawController = DsocOcclusionCorrectnessTest.controllerOf(raw.index);

            Runnable standardCall = () -> standard.index.frustumCullVisible(standard.frustum, standard.eye);
            Runnable shippedCall = () -> {
                shipped.index.nextFrame();
                shipped.index.frustumCullVisible(shipped.frustum, shipped.eye);
            };
            Runnable rawCall = () -> {
                raw.index.nextFrame();
                rawController.frustumCullVisibleWithDSOC(raw.frustum, raw.eye);
            };

            // Warm-up: the shipped side activates its Z-buffer on its first call.
            window(standardCall, iterations);
            window(shippedCall, iterations);
            window(rawCall, iterations);

            var s = new long[TRIALS];
            var h = new long[TRIALS];
            var r = new long[TRIALS];
            for (int t = 0; t < TRIALS; t++) {
                switch (t % 3) {
                case 0 -> {
                    s[t] = window(standardCall, iterations);
                    h[t] = window(shippedCall, iterations);
                    r[t] = window(rawCall, iterations);
                }
                case 1 -> {
                    r[t] = window(rawCall, iterations);
                    s[t] = window(standardCall, iterations);
                    h[t] = window(shippedCall, iterations);
                }
                default -> {
                    h[t] = window(shippedCall, iterations);
                    r[t] = window(rawCall, iterations);
                    s[t] = window(standardCall, iterations);
                }
                }
            }
            standardTimes[p] = median(s);
            shippedTimes[p] = median(h);
            rawTimes[p] = median(r);
            if (p == 0) {
                standardCount = standard.index.frustumCullVisible(standard.frustum, standard.eye).size();
                rawCount = rawController.frustumCullVisibleWithDSOC(raw.frustum, raw.eye).size();
                var stats = shipped.index.getDSOCStatistics();
                dsocFrames = ((Number) stats.getOrDefault("dsocFrameCount", 0L)).longValue();
                standardFrames = ((Number) stats.getOrDefault("standardFrameCount", 0L)).longValue();
                autoDisabled = !shipped.index.isDSOCEnabled();
            }
        }
        double perCall = 1e6 * iterations;
        return new Row(kind.name(), entities, occluders, median(standardTimes) / perCall,
                       median(shippedTimes) / perCall, median(rawTimes) / perCall, standardCount, rawCount,
                       dsocFrames, standardFrames, autoDisabled);
    }

    @Test
    void dsocAgainstTheStandardCullOnASceneWithOccluders() throws Exception {
        var rows = new ArrayList<Row>();
        for (var kind : DsocOcclusionScene.KINDS) {
            for (int entities : ENTITY_COUNTS) {
                for (int occluders : OCCLUDER_COUNTS) {
                    int iterations = Math.max(10, 20_000 / entities * 10);
                    int pairs = entities <= 10_000 ? 3 : 1;
                    rows.add(measureOne(kind, entities, occluders, pairs, iterations));
                }
            }
        }
        System.out.println();
        System.out.println("DSOC timing (ms per cull; ratio = standard / side, above 1.0 means the side is faster)");
        System.out.printf("%-7s %7s %4s | %9s %9s %7s | %9s %7s | %8s %8s | %s%n", "index", "entities", "occl",
                          "standard", "shipped", "ratio", "raw DSOC", "ratio", "std out", "raw out", "shipped path");
        for (var r : rows) {
            System.out.printf("%-7s %7d %4d | %9.3f %9.3f %7.2f | %9.3f %7.2f | %8d %8d | dsoc %d std %d%s%n", r.kind,
                              r.entities, r.occluders, r.standardMs, r.shippedMs, r.standardMs / r.shippedMs,
                              r.rawMs, r.standardMs / r.rawMs, r.standardCount, r.rawCount, r.dsocFrames,
                              r.standardFrames, r.autoDisabled ? " (auto-disabled)" : "");
        }
        System.out.println();
        for (var r : rows) {
            assertTrue(r.rawCount < r.standardCount || r.occluders <= 4,
                       r + ": the occlusion path returned as many entities as the standard cull, so it culled none");
        }
    }

    /**
     * Where the raw occlusion path's time goes on one scene (10k entities, 16 occluders), by timing the pieces
     * separately: the frustum test per entity, the Z-buffer clear, the occluder renders, and the occlusion test per
     * entity. The pieces are measured on the real classes with the real scene's boxes.
     */
    @Test
    void whereTheOcclusionPathSpendsItsTime() throws Exception {
        for (var kind : DsocOcclusionScene.KINDS) {
            var scene = new DsocOcclusionScene(kind, 10_000, 16, SEED);
            var boxes = new ArrayList<EntityBounds>();
            var occluderBoxes = new ArrayList<EntityBounds>();
            for (var id : scene.smallIds) {
                boxes.add(scene.index.getEntityBounds(id));
            }
            for (var id : scene.occluderIds) {
                occluderBoxes.add(scene.index.getEntityBounds(id));
            }
            var all = new ArrayList<EntityBounds>(boxes);
            all.addAll(occluderBoxes);

            var zBuffer = new HierarchicalZBuffer(AdaptiveZBufferConfig.SMALL);
            zBuffer.updateCamera(scene.viewMatrix, scene.projectionMatrix, 1f, 2f);

            final int reps = 20;
            // Warm the JIT on every piece first.
            for (int i = 0; i < 5; i++) {
                pieces(scene, zBuffer, all, occluderBoxes);
            }
            var frustumNs = new long[reps];
            var clearNs = new long[reps];
            var renderNs = new long[reps];
            var testNs = new long[reps];
            for (int i = 0; i < reps; i++) {
                var t = pieces(scene, zBuffer, all, occluderBoxes);
                frustumNs[i] = t[0];
                clearNs[i] = t[1];
                renderNs[i] = t[2];
                testNs[i] = t[3];
            }
            System.out.printf("%s 10k entities, 16 occluders (one cull, ms): frustum test of %d boxes %.3f,"
                              + " Z-buffer clear %.3f, render %d occluders %.3f, occlusion test of %d boxes %.3f%n",
                              kind.name(), all.size(), median(frustumNs) / 1e6, median(clearNs) / 1e6,
                              occluderBoxes.size(), median(renderNs) / 1e6, all.size(), median(testNs) / 1e6);
        }
    }

    /** One timed pass over each piece: [frustum tests, clear, occluder renders, occlusion tests] in nanoseconds. */
    private long[] pieces(DsocOcclusionScene scene, HierarchicalZBuffer zBuffer, List<EntityBounds> all,
                          List<EntityBounds> occluders) {
        int sink = 0;
        long t0 = System.nanoTime();
        for (var b : all) {
            if (scene.frustum.intersects(b)) {
                sink++;
            }
        }
        long t1 = System.nanoTime();
        zBuffer.clear();
        long t2 = System.nanoTime();
        for (var b : occluders) {
            zBuffer.renderOccluder(b);
        }
        long t3 = System.nanoTime();
        for (var b : all) {
            if (zBuffer.isOccluded(b)) {
                sink++;
            }
        }
        long t4 = System.nanoTime();
        if (sink < 0) {
            throw new IllegalStateException();
        }
        return new long[] { t1 - t0, t2 - t1, t3 - t2, t4 - t3 };
    }
}
