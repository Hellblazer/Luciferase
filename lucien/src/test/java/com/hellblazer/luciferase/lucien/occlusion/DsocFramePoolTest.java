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

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest.controllerOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The Z-buffer frames of occlusion culls (Luciferase-8znoq.71): how many cull at once, what a wait for a frame costs
 * the auto-disable valve, and what the camera arguments of the cull do when DSOC is off.
 *
 * @author hal.hildebrand
 */
class DsocFramePoolTest {

    private static final long DEADLINE_SECONDS = 10;

    @SuppressWarnings("rawtypes")
    private static HierarchicalOcclusionCuller cullerOf(DsocController controller) throws Exception {
        Field f = DsocController.class.getDeclaredField("occlusionCuller");
        f.setAccessible(true);
        return (HierarchicalOcclusionCuller) f.get(controller);
    }

    private static DsocOcclusionScene scene(DsocOcclusionScene.Kind kind) {
        var scene = new DsocOcclusionScene(kind, 400, 14, 20_261_222L, DsocOcclusionScene.Profile.SLABS,
                                           DsocOcclusionScene.Rig.ORBIT);
        scene.setCamera(0f);
        scene.index.enableDSOC(scene.config(), 512, 512);
        scene.index.forceZBufferActivation();
        scene.applyCameraToIndex();
        return scene;
    }

    private static void await(String what, BooleanSupplier condition) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                fail("timed out waiting for " + what);
            }
            LockSupport.parkNanos(200_000L);
        }
    }

    /**
     * A cull that waits for a free frame is queueing, not the cost of the occlusion path. The valve compares the
     * occlusion path with the standard cull of the same query; a wait that counted against the occlusion path would
     * switch DSOC off for nothing but load. The clock here moves only when the test moves it: the cull waits while the
     * clock moves ten seconds, and what the valve is given is the time it spent working, which is none.
     */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aWaitForAFrameIsNotChargedToTheOcclusionPath(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = scene(kind);
        var controller = controllerOf(scene.index);
        var culler = cullerOf(controller);
        controller.setMaxFrames(1);
        var clock = new TestClock(0L); // moves only when the test moves it
        controller.setClock(clock);
        controller.setNanoTimeSource(clock::nanoTime);

        var held = culler.openFrame(scene.viewMatrix, scene.projectionMatrix, scene.frustum); // the only frame
        var pool = Executors.newSingleThreadExecutor(r -> {
            var t = new Thread(r, "dsoc-frame-wait");
            t.setDaemon(true);
            return t;
        });
        Thread[] waiter = new Thread[1];
        try {
            Future<?> cull = pool.submit(() -> {
                waiter[0] = Thread.currentThread();
                scene.index.frustumCullVisible(scene.frustum, scene.eye); // takes the occlusion path, which waits
            });
            await("the cull to wait for the frame", () -> waiter[0] != null
                                                          && waiter[0].getState() == Thread.State.WAITING);
            clock.advanceNanos(TimeUnit.SECONDS.toNanos(10)); // ten seconds pass while it waits
            ((AutoCloseable) held).close();
            cull.get(DEADLINE_SECONDS, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        var stats = scene.index.getDSOCStatistics();
        assertEquals(1L, ((Number) stats.get("dsocFrameCount")).longValue(), kind + ": the occlusion path ran once");
        assertEquals(0L, ((Number) stats.get("shadowDsocTotalTime")).longValue(),
                     kind + ": the ten seconds spent waiting for a frame are not the occlusion path's time");
        assertEquals(1L, ((Number) stats.get("shadowSampleCount")).longValue(), kind + ": and the sample was taken");
    }

    /** Frames are what bounds the culls: as many culls as frames hold one at once, one more waits for a close. */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void cullsHoldAsManyFramesAtOnceAsThereAre(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = scene(kind);
        var culler = cullerOf(controllerOf(scene.index));
        culler.setMaxFrames(2);
        var first = (AutoCloseable) culler.openFrame(scene.viewMatrix, scene.projectionMatrix, scene.frustum);
        var second = (AutoCloseable) culler.openFrame(scene.viewMatrix, scene.projectionMatrix, scene.frustum);
        var pool = Executors.newSingleThreadExecutor(r -> {
            var t = new Thread(r, "dsoc-frame-third");
            t.setDaemon(true);
            return t;
        });
        try {
            var opened = new CountDownLatch(1);
            Thread[] third = new Thread[1];
            Future<?> f = pool.submit(() -> {
                third[0] = Thread.currentThread();
                try (var frame = culler.openFrame(scene.viewMatrix, scene.projectionMatrix, scene.frustum)) {
                    opened.countDown();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            await("the third cull to wait", () -> third[0] != null && third[0].getState() == Thread.State.WAITING);
            assertEquals(1L, opened.getCount(), kind + ": two frames are out, so the third has none");
            first.close();
            assertTrue(opened.await(DEADLINE_SECONDS, TimeUnit.SECONDS), kind + ": a closed frame lets it in");
            f.get(DEADLINE_SECONDS, TimeUnit.SECONDS);
            second.close();
        } finally {
            pool.shutdownNow();
        }
    }

    /** With DSOC off in the configuration the camera arguments are not read, as {@code updateCamera} does not. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    void theCameraArgumentsAreNotCheckedWhenDsocIsOff(DsocOcclusionScene.Kind kind) {
        var scene = new DsocOcclusionScene(kind, 100, 5, 20_261_222L, DsocOcclusionScene.Profile.SLABS,
                                           DsocOcclusionScene.Rig.ARC);
        // No DSOC at all, then DSOC enabled by a configuration that says it is off.
        var plain = scene.index.frustumCullVisible(scene.frustum, scene.eye);
        assertEquals(plain.size(), scene.index.frustumCullVisible(scene.frustum, scene.eye, null, null).size(),
                     kind + ": no DSOC");
        scene.index.enableDSOC(DSOCConfiguration.defaultConfig().withEnabled(false), 256, 256);
        assertEquals(plain.size(), scene.index.frustumCullVisible(scene.frustum, scene.eye, null, new float[3]).size(),
                     kind + ": DSOC off in its configuration");
        scene.index.updateCamera(null, null, scene.eye); // the same: no check when off
        // With DSOC on the camera must be there and well formed, as in updateCamera.
        scene.index.enableDSOC(scene.config(), 256, 256);
        assertThrows(NullPointerException.class,
                     () -> scene.index.frustumCullVisible(scene.frustum, scene.eye, null, scene.projectionMatrix));
        assertThrows(IllegalArgumentException.class,
                     () -> scene.index.frustumCullVisible(scene.frustum, scene.eye, new float[3], scene.projectionMatrix));
        assertFalse(plain.isEmpty(), kind + ": the scene has something in view");
    }
}
