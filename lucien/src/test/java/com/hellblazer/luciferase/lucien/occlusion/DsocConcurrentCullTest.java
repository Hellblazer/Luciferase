/*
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

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.controllerOf;
import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.ids;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two threads culling one index at once, each with its own camera (Luciferase-8znoq.71).
 * <p>
 * An occlusion cull writes a Z-buffer, its camera matrices and its occluder count. Each cull works in a frame of its
 * own (a buffer from a small pool) and carries its camera ({@code frustumCullVisible(frustum, eye, view, projection)}),
 * so culls run side by side and each thread gets the result it would get alone.
 * The oracle is the same scene's {@code truth()} for each camera: no entity it sees is missing from either result.
 *
 * @author hal.hildebrand
 */
class DsocConcurrentCullTest {

    private static final int ITERATIONS = 150;

    private record Cam(Frustum3D frustum, Point3f eye, float[] view, float[] projection,
                       DsocOcclusionScene.Truth truth) {
    }

    private static Cam camera(DsocOcclusionScene scene, float phase) {
        scene.setCamera(phase);
        return new Cam(scene.frustum, scene.eye, scene.viewMatrix.clone(), scene.projectionMatrix.clone(),
                       scene.truth());
    }

    /** Two threads, two cameras, {@link #ITERATIONS} culls each: the DSOC cull itself, whose result must be exact. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void twoThreadsWithDifferentCamerasEachGetTheSingleThreadedResult(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = new DsocOcclusionScene(kind, 400, 14, 20_261_222L, DsocOcclusionScene.Profile.SLABS,
                                           DsocOcclusionScene.Rig.ORBIT);
        scene.index.enableDSOC(scene.config(), 512, 512);
        scene.index.forceZBufferActivation();
        var controller = controllerOf(scene.index);
        // Two cameras of the orbit that each have hidden entities to cull, and see different entities.
        var cams = new Cam[2];
        var alone = new Set[2];
        int found = 0;
        for (float phase = 0f; phase < 30f && found < 2; phase += 1.5f) {
            var cam = camera(scene, phase);
            var result = ids(controller.frustumCullVisibleWithDSOC(cam.frustum, cam.eye, cam.view, cam.projection));
            var missing = new HashSet<>(cam.truth.visible());
            missing.removeAll(result);
            assertTrue(missing.isEmpty(), kind + " phase " + phase + ": the single-threaded cull drops "
                                          + missing.size() + " visible");
            if (cam.truth.inFrustum().size() - result.size() >= 3 && (found == 0 || !result.equals(alone[0]))) {
                cams[found] = cam;
                alone[found] = result;
                found++;
            }
        }
        assertEquals(2, found, kind + ": two orbit cameras that cull something and differ");

        runTwoThreads(k -> ids(controller.frustumCullVisibleWithDSOC(cams[k].frustum, cams[k].eye, cams[k].view,
                                                                     cams[k].projection)), alone, kind.name());
    }

    /**
     * The same through the index's own entry point. Its result is the occlusion cull's or, when the controller skips
     * occlusion for the frame, the standard cull's: either way it holds every entity the oracle sees, and nothing the
     * standard cull of that camera does not return.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void theIndexEntryPointWithACameraPerCallHoldsEveryVisibleEntity(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = new DsocOcclusionScene(kind, 400, 14, 20_261_222L, DsocOcclusionScene.Profile.SLABS,
                                           DsocOcclusionScene.Rig.ORBIT);
        var plain = new DsocOcclusionScene(kind, 400, 14, 20_261_222L, DsocOcclusionScene.Profile.SLABS,
                                           DsocOcclusionScene.Rig.ORBIT);
        scene.index.enableDSOC(scene.config(), 512, 512);
        scene.index.forceZBufferActivation();
        // The overhead valve reads the clock; with a clock that does not move it cannot switch DSOC off mid-run, so
        // every call below takes the occlusion path (checked at the end).
        controllerOf(scene.index).setNanoTimeSource(() -> 0L);
        var cams = new Cam[] { camera(scene, 0f), camera(scene, 12f) };
        var standard = new Set[2];
        for (int k = 0; k < 2; k++) {
            standard[k] = ids(plain.index.frustumCullVisible(cams[k].frustum, cams[k].eye));
        }

        var failure = new AtomicReference<String>();
        runThreads(k -> {
            var got = ids(scene.index.frustumCullVisible(cams[k].frustum, cams[k].eye, cams[k].view,
                                                         cams[k].projection));
            var missing = new HashSet<>(cams[k].truth.visible());
            missing.removeAll(got);
            if (!missing.isEmpty()) {
                failure.compareAndSet(null, kind + " camera " + k + ": missing visible " + missing.size());
            }
            if (!standard[k].containsAll(got)) {
                failure.compareAndSet(null, kind + " camera " + k + ": returned entities the standard cull does not");
            }
            return got;
        });
        assertEquals(null, failure.get());
        // It was the occlusion path that answered: every call opened a Z-buffer frame and tested nodes in it, and none
        // was answered by the standard cull (which takes no frame and would hold every entity trivially).
        var stats = scene.index.getDSOCStatistics();
        assertEquals(2L * ITERATIONS, ((Number) stats.get("frameCount")).longValue(),
                     kind + ": every call took the occlusion path");
        assertEquals(2L * ITERATIONS, ((Number) stats.get("dsocFrameCount")).longValue(), kind + ": and was counted so");
        assertEquals(0L, ((Number) stats.get("standardFrameCount")).longValue(), kind + ": none took the standard path");
        assertTrue(((Number) stats.get("nodesTested")).longValue() > 0, kind + ": nodes were tested against the buffer");
        // (a node holding one entity is culled as a node, so count nodes and entities together)
        assertTrue(((Number) stats.get("nodesOccluded")).longValue() + ((Number) stats.get("entitiesOccluded")).longValue()
                   > 0, kind + ": and the buffer culled something");
    }

    @SuppressWarnings("rawtypes")
    private static void runTwoThreads(Function<Integer, Set<LongEntityID>> cull, Set[] alone, String name)
    throws Exception {
        var failure = new AtomicReference<String>();
        runThreads(k -> {
            var got = cull.apply(k);
            if (!got.equals(alone[k])) {
                var extra = new HashSet<>(got);
                extra.removeAll(alone[k]);
                var missing = new HashSet<LongEntityID>(alone[k]);
                missing.removeAll(got);
                failure.compareAndSet(null, name + " camera " + k + ": " + extra.size() + " extra, " + missing.size()
                                            + " missing against the single-threaded result");
            }
            return got;
        });
        assertEquals(null, failure.get());
    }

    /** Run {@code cull(k)} {@link #ITERATIONS} times on thread k, both released together. */
    private static void runThreads(Function<Integer, Set<LongEntityID>> cull) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        var errors = new AtomicReference<Throwable>();
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int k = 0; k < 2; k++) {
                final int camera = k;
                futures.add(pool.submit(() -> {
                    try {
                        assertTrue(start.await(10, TimeUnit.SECONDS));
                        for (int i = 0; i < ITERATIONS; i++) {
                            cull.apply(camera);
                        }
                    } catch (Throwable t) {
                        errors.compareAndSet(null, t);
                    }
                }));
            }
            start.countDown();
            for (var f : futures) {
                f.get(50, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        if (errors.get() != null) {
            throw new AssertionError("a cull thread failed", errors.get());
        }
    }
}
