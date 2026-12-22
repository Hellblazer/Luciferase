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
     * clock moves ten seconds, and what the valve is given is the time it spent working, which is none. Only the
     * controller's time source is set: the wait and the elapsed time must be read from the same source, or a test that
     * sets one of them hides a cost in the other.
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
        controller.setNanoTimeSource(clock::nanoTime); // the culler's own clock stays the system one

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

    private static int footprint(HierarchicalOcclusionCuller<?, ?, ?> culler) {
        return (int) culler.getZBuffer().getMemoryUsage();
    }

    /**
     * Whatever a cull does between opening its frame and closing it, including a failure while it gets its working
     * collections, the frame goes back: a frame that is not closed is a slot lost for good, and as many lost as there
     * are slots hangs every occlusion cull.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aFailureWhileACullSetsUpLeavesTheFrameFree(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = scene(kind);
        var controller = controllerOf(scene.index);
        int slots = controller.availableFrames();
        for (int failAt = 1; failAt <= 2; failAt++) {
            final int at = failAt;
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            controller.setBorrowHookForTest(() -> {
                if (calls.incrementAndGet() == at) {
                    throw new IllegalStateException("borrow " + at);
                }
            });
            for (int round = 0; round < slots + 1; round++) { // more failures than there are frames
                calls.set(0);
                assertThrows(IllegalStateException.class, () -> scene.index.frustumCullVisible(scene.frustum, scene.eye),
                             kind + ": the borrow fails");
                assertEquals(slots, controller.availableFrames(), kind + ": borrow " + at + " failed in round " + round
                                                                   + " and a frame was lost");
            }
        }
        controller.setBorrowHookForTest(null);
        assertFalse(scene.index.frustumCullVisible(scene.frustum, scene.eye).isEmpty(), kind + ": and culls still run");
        assertEquals(slots, controller.availableFrames(), kind + ": no frame is held after a cull");
    }

    /** The memory reported is every buffer the culler holds: its own and the ones its frames use, idle or not. */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void theMemoryReportedIsEveryBufferHeld(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = scene(kind);
        var culler = cullerOf(controllerOf(scene.index));
        long one = footprint(culler);
        assertEquals(one, culler.getMemoryUsage(), kind + ": before any frame, the buffer the culler was activated with");
        var open = new java.util.ArrayList<AutoCloseable>();
        for (int i = 0; i < 3; i++) {
            open.add((AutoCloseable) culler.openFrame(scene.viewMatrix, scene.projectionMatrix, scene.frustum));
        }
        assertEquals(4 * one, culler.getMemoryUsage(), kind + ": its own buffer and the three of the open frames");
        for (var frame : open) {
            frame.close();
        }
        assertEquals(4 * one, culler.getMemoryUsage(), kind + ": idle buffers are still held");
    }

    /**
     * A frame's buffer is the size the culler's Z-buffer is now: after the culler's buffer is resized, the buffers of
     * the frames that were made at the old size are dropped when they are next taken, and the memory reported follows.
     */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void framesFollowTheCurrentSizeOfTheBuffer(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = scene(kind);
        var culler = cullerOf(controllerOf(scene.index));
        var before = new java.util.ArrayList<AutoCloseable>();
        for (int i = 0; i < 2; i++) {
            before.add((AutoCloseable) culler.openFrame(scene.viewMatrix, scene.projectionMatrix, scene.frustum));
        }
        for (var frame : before) {
            frame.close();
        }
        var smaller = AdaptiveZBufferConfig.SMALL;
        culler.getZBuffer().resizeBuffers(smaller);
        var after = new java.util.ArrayList<HierarchicalOcclusionCuller.Frame>();
        for (int i = 0; i < 2; i++) {
            var frame = culler.openFrame(scene.viewMatrix, scene.projectionMatrix, scene.frustum);
            after.add(frame);
            var config = frame.bufferConfig();
            assertEquals(smaller.width, config.width, kind + ": frame " + i + " has the current width");
            assertEquals(smaller.height, config.height, kind + ": and height");
            assertEquals(smaller.levels, config.levels, kind + ": and levels");
        }
        assertEquals(3 * smaller.memoryFootprint, culler.getMemoryUsage(),
                     kind + ": the buffers at the old size are not held once their frames are retaken");
        for (var frame : after) {
            frame.close();
        }
        assertEquals(3 * smaller.memoryFootprint, culler.getMemoryUsage(), kind + ": and stay at the new size");
    }

    /**
     * The older methods of the culler act on its own buffer, which no frame uses: a begin-to-end span on one thread
     * does not clear, move or write into the buffer of a cull that is running (a frame here stands for the cull).
     */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    @ParameterizedTest(name = "{0}")
    @MethodSource("com.hellblazer.luciferase.lucien.occlusion.DsocOcclusionCorrectnessTest#kinds")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aBeginToEndSpanOfTheOlderMethodsDoesNotDisturbAFrame(DsocOcclusionScene.Kind kind) throws Exception {
        var scene = scene(kind);
        var culler = cullerOf(controllerOf(scene.index));
        var truth = scene.truth();
        var hiddenButInView = new java.util.ArrayList<>(truth.inFrustum());
        hiddenButInView.removeAll(truth.visible());
        assertFalse(hiddenButInView.isEmpty(), kind + ": the scene hides something that is in view");

        var frame = culler.openFrame(scene.viewMatrix, scene.projectionMatrix, scene.frustum);
        try {
            for (var id : scene.occluderIds) {
                frame.renderOccluder(scene.truthBounds.get(id));
            }
            int hiddenBefore = hiddenIn(frame, scene, hiddenButInView);
            assertTrue(hiddenBefore > 0, kind + ": the frame's occluders hide some of them");

            culler.beginFrame(scene.viewMatrix, scene.projectionMatrix, scene.frustum); // clears the culler's own buffer
            culler.renderOccluder(scene.truthBounds.get(scene.occluderIds.get(0)));
            culler.isNodeOccluded(scene.truthBounds.get(scene.occluderIds.get(0)));
            culler.endFrame();

            assertEquals(hiddenBefore, hiddenIn(frame, scene, hiddenButInView),
                         kind + ": the frame still hides what it hid");
        } finally {
            ((AutoCloseable) frame).close();
        }
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static int hiddenIn(HierarchicalOcclusionCuller.Frame frame, DsocOcclusionScene scene,
                                java.util.List<com.hellblazer.luciferase.lucien.entity.LongEntityID> ids) {
        int hidden = 0;
        for (var id : ids) {
            var bounds = scene.truthBounds.get(id);
            if (bounds == null) {
                bounds = com.hellblazer.luciferase.lucien.entity.EntityBounds.point(scene.truthPosition.get(id));
            }
            if (frame.isEntityOccluded(bounds)) {
                hidden++;
            }
        }
        return hidden;
    }
}
