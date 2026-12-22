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
 * The scenes are {@link DsocOcclusionScene}: occluders between the camera and many small entities, at 1k, 10k and 50k
 * entities and with 4, 16 and 48 occluders, in three variants: thin slabs with a fixed camera, thin slabs with a
 * camera that moves on every call (the matrices are sent to the index on every call), and walls (a few large
 * occluders over a dense entity field). For each scene three indexes of one type are built from the same seed and
 * timed in alternating windows (warm-up window, then {@link #TRIALS} timed windows that rotate which side goes first):
 * <ul>
 *   <li><b>standard</b>: no DSOC, {@code frustumCullVisible} is the standard cull;</li>
 *   <li><b>shipped</b>: {@code enableDSOC} only, the Z-buffer activates itself, {@code frustumCullVisible} with the
 *   controller's skip rule and auto-disable in front of the occlusion path;</li>
 *   <li><b>raw</b>: {@code enableDSOC} and a forced Z-buffer, {@code frustumCullVisibleWithDSOC} called directly, so
 *   the occlusion path runs on every call whatever the safety valve would decide.</li>
 * </ul>
 * A ratio is standard time over the side's time, taken within one trial (the two windows of that trial), so a slow
 * stretch of the machine moves both. The figure for a row is the median of those paired ratios over all the trials
 * of all the pairs; min and max over the same trials are printed beside it. Above 1.0 the side is faster.
 * The milliseconds shown are medians of the windows. Break-even is the extra time the raw path spends per entity it
 * removes from the result ((raw - standard) / (standard output - raw output)); negative means the raw path is faster
 * and the figure is the time saved per entity removed.
 * <p>
 * This test measures and prints. It asserts only what makes the measurement mean something: the occlusion path
 * ran, and it culled. It does not assert that DSOC is fast enough; whether it is, and where it loses, is in the table.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
class DsocOcclusionTimingTest {

    private static final int   TRIALS = 5;
    private static final long  SEED   = 20_261_220L;
    private static final int[] ENTITY_COUNTS = { 1_000, 10_000, 50_000 };
    private static final int[] OCCLUDER_COUNTS = { 4, 16, 48 };
    /** The class's own overhead target: DSOC must not cost more than 1.2x the standard cull. */
    private static final double TARGET = 1.2;

    private enum Variant {
        SLABS("slabs, fixed camera", DsocOcclusionScene.Profile.SLABS, false),
        MOVING("slabs, moving camera", DsocOcclusionScene.Profile.SLABS, true),
        WALLS("walls, fixed camera", DsocOcclusionScene.Profile.WALLS, false);

        final String label;
        final DsocOcclusionScene.Profile profile;
        final boolean movingCamera;

        Variant(String label, DsocOcclusionScene.Profile profile, boolean movingCamera) {
            this.label = label;
            this.profile = profile;
            this.movingCamera = movingCamera;
        }
    }

    private static long median(long[] values) {
        var sorted = values.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    private static double median(List<Double> values) {
        var sorted = new ArrayList<>(values);
        sorted.sort(null);
        return sorted.get(sorted.size() / 2);
    }

    /** Wall time of {@code iterations} calls, in nanoseconds. */
    private static long window(Runnable call, int iterations) {
        long start = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            call.run();
        }
        return System.nanoTime() - start;
    }

    /** A paired ratio: the median over the trials of {@code standard / side}, with the smallest and largest. */
    private record Ratio(double median, double min, double max) {
        static Ratio of(List<Double> ratios) {
            return new Ratio(DsocOcclusionTimingTest.median(ratios), ratios.stream().min(Double::compare).orElseThrow(),
                             ratios.stream().max(Double::compare).orElseThrow());
        }
    }

    private record Row(Variant variant, String kind, int entities, int occluders, double standardMs, double shippedMs,
                       double rawMs, Ratio shipped, Ratio raw, int standardCount, int rawCount, long dsocFrames,
                       long standardFrames, boolean autoDisabled) {
        double breakEvenMicros() {
            int removed = standardCount - rawCount;
            return removed <= 0 ? Double.NaN : (rawMs - standardMs) * 1000.0 / removed;
        }
    }

    /** One side of a pair: how to make one call, advancing the camera when the variant moves it. */
    private static Runnable callOf(DsocOcclusionScene scene, boolean moving, boolean nextFrame,
                                   java.util.function.Consumer<DsocOcclusionScene> cull) {
        int[] n = { 0 };
        return () -> {
            if (moving) {
                scene.setCamera(n[0]++ * 0.05f);
                scene.applyCameraToIndex();
            }
            if (nextFrame) {
                scene.index.nextFrame();
            }
            cull.accept(scene);
        };
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private Row measureOne(Variant variant, DsocOcclusionScene.Kind kind, int entities, int occluders, int pairs,
                           int iterations) throws Exception {
        var standardTimes = new long[pairs];
        var shippedTimes = new long[pairs];
        var rawTimes = new long[pairs];
        var shippedRatios = new ArrayList<Double>();
        var rawRatios = new ArrayList<Double>();
        int standardCount = 0, rawCount = 0;
        long dsocFrames = 0, standardFrames = 0;
        boolean autoDisabled = false;
        for (int p = 0; p < pairs; p++) {
            var standard = new DsocOcclusionScene(kind, entities, occluders, SEED, variant.profile);
            var shipped = new DsocOcclusionScene(kind, entities, occluders, SEED, variant.profile);
            var raw = new DsocOcclusionScene(kind, entities, occluders, SEED, variant.profile);
            shipped.index.enableDSOC(shipped.config(), 512, 512);
            shipped.applyCameraToIndex();
            raw.index.enableDSOC(raw.config(), 512, 512);
            raw.applyCameraToIndex();
            raw.index.forceZBufferActivation();
            var rawController = DsocOcclusionCorrectnessTest.controllerOf(raw.index);

            Runnable standardCall = callOf(standard, variant.movingCamera, false,
                                           sc -> sc.index.frustumCullVisible(sc.frustum, sc.eye));
            Runnable shippedCall = callOf(shipped, variant.movingCamera, true,
                                          sc -> sc.index.frustumCullVisible(sc.frustum, sc.eye));
            Runnable rawCall = callOf(raw, variant.movingCamera, true,
                                      sc -> rawController.frustumCullVisibleWithDSOC(sc.frustum, sc.eye));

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
                shippedRatios.add((double) s[t] / h[t]);
                rawRatios.add((double) s[t] / r[t]);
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
        return new Row(variant, kind.name(), entities, occluders, median(standardTimes) / perCall,
                       median(shippedTimes) / perCall, median(rawTimes) / perCall, Ratio.of(shippedRatios),
                       Ratio.of(rawRatios), standardCount, rawCount, dsocFrames, standardFrames, autoDisabled);
    }

    @Test
    void dsocAgainstTheStandardCullOnASceneWithOccluders() throws Exception {
        var rows = new ArrayList<Row>();
        for (var variant : Variant.values()) {
            for (var kind : DsocOcclusionScene.KINDS) {
                for (int entities : ENTITY_COUNTS) {
                    for (int occluders : OCCLUDER_COUNTS) {
                        int iterations = Math.max(10, 20_000 / entities * 10);
                        int pairs = entities <= 10_000 ? 3 : 2;
                        rows.add(measureOne(variant, kind, entities, occluders, pairs, iterations));
                    }
                }
            }
        }
        System.out.println();
        System.out.println("DSOC timing (ms per cull, medians of the windows; ratio = standard / side from paired trials,"
                           + " median [min..max]; above 1.0 the side is faster)");
        for (var variant : Variant.values()) {
            System.out.println();
            System.out.println(variant.label);
            System.out.printf("%-7s %7s %4s | %8s %8s %6s [%5s..%5s] | %8s %6s [%5s..%5s] | %7s %7s | %9s | %s%n",
                              "index", "entities", "occl", "standard", "shipped", "ratio", "min", "max", "raw", "ratio",
                              "min", "max", "std out", "raw out", "break-even", "shipped path");
            for (var r : rows) {
                if (r.variant != variant) {
                    continue;
                }
                System.out.printf("%-7s %7d %4d | %8.3f %8.3f %6.2f [%5.2f..%5.2f] | %8.3f %6.2f [%5.2f..%5.2f]"
                                  + " | %7d %7d | %8.2fus | dsoc %d std %d%s%n", r.kind, r.entities, r.occluders,
                                  r.standardMs, r.shippedMs, r.shipped.median, r.shipped.min, r.shipped.max, r.rawMs,
                                  r.raw.median, r.raw.min, r.raw.max, r.standardCount, r.rawCount,
                                  r.breakEvenMicros(), r.dsocFrames, r.standardFrames,
                                  r.autoDisabled ? " (auto-disabled)" : "");
            }
        }
        System.out.println();
        System.out.printf("Rows where the raw path misses the class's own target (DSOC time over %.1fx the standard,"
                          + " ratio below %.3f):%n", TARGET, 1 / TARGET);
        int missed = 0;
        for (var r : rows) {
            if (r.raw.median < 1 / TARGET) {
                missed++;
                System.out.printf("  %s / %s %d entities %d occluders: raw ratio %.2f [%.2f..%.2f]%n", r.variant.label,
                                  r.kind, r.entities, r.occluders, r.raw.median, r.raw.min, r.raw.max);
            }
        }
        long wins = rows.stream().filter(r -> r.raw.median > 1.0).count();
        System.out.printf("%d of %d rows miss the target; the raw path is faster than the standard cull on %d rows"
                          + " and at least 1.2x faster on %d%n", missed, rows.size(), wins,
                          rows.stream().filter(r -> r.raw.median >= TARGET).count());
        System.out.println();
        for (var r : rows) {
            assertTrue(r.rawCount < r.standardCount || r.occluders <= 4,
                       r + ": the occlusion path returned as many entities as the standard cull, so it culled none");
        }
    }

    /**
     * What the activation scan costs while the Z-buffer is inactive: a scene with no occluder at all, so DSOC stays
     * off for good and the shipped path is the standard cull plus the scan of its result on every call.
     */
    @Test
    void theActivationScanCostsLittleOnASceneWithoutOccluders() throws Exception {
        System.out.println();
        System.out.println("Activation scan on a scene with no occluder (Z-buffer never activates);"
                           + " ratio = standard / shipped from paired trials, median [min..max]");
        for (var kind : DsocOcclusionScene.KINDS) {
            for (int entities : ENTITY_COUNTS) {
                int iterations = Math.max(10, 20_000 / entities * 10);
                var ratios = new ArrayList<Double>();
                var standardMs = new ArrayList<Double>();
                var shippedMs = new ArrayList<Double>();
                for (int p = 0; p < (entities <= 10_000 ? 3 : 2); p++) {
                    var standard = new DsocOcclusionScene(kind, entities, 0, SEED);
                    var shipped = new DsocOcclusionScene(kind, entities, 0, SEED);
                    shipped.index.enableDSOC(shipped.config(), 512, 512);
                    shipped.applyCameraToIndex();
                    Runnable standardCall = () -> standard.index.frustumCullVisible(standard.frustum, standard.eye);
                    Runnable shippedCall = () -> {
                        shipped.index.nextFrame();
                        shipped.index.frustumCullVisible(shipped.frustum, shipped.eye);
                    };
                    window(standardCall, iterations);
                    window(shippedCall, iterations);
                    for (int t = 0; t < TRIALS; t++) {
                        long a, b;
                        if (t % 2 == 0) {
                            a = window(standardCall, iterations);
                            b = window(shippedCall, iterations);
                        } else {
                            b = window(shippedCall, iterations);
                            a = window(standardCall, iterations);
                        }
                        ratios.add((double) a / b);
                        standardMs.add(a / (1e6 * iterations));
                        shippedMs.add(b / (1e6 * iterations));
                    }
                    var stats = shipped.index.getDSOCStatistics();
                    assertTrue(((Number) stats.getOrDefault("dsocFrameCount", 0L)).longValue() == 0,
                               "no occluder: the occlusion path never ran");
                }
                var ratio = Ratio.of(ratios);
                System.out.printf("%-7s %7d entities: standard %.3f ms, shipped %.3f ms, ratio %.3f [%.3f..%.3f]%n",
                                  kind.name(), entities, median(standardMs), median(shippedMs), ratio.median,
                                  ratio.min, ratio.max);
            }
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
                var b = scene.index.getEntityBounds(id);
                boxes.add(b != null ? b : EntityBounds.point(scene.index.getEntityPosition(id)));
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
