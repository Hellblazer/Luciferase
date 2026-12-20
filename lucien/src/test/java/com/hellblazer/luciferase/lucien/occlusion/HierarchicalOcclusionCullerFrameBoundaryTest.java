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

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The frame boundary of {@link HierarchicalOcclusionCuller} (Luciferase-kcoc0). {@code beginFrame} resets the
 * occluder count and clears the Z-buffer; {@code renderOccluder} increments the count, may activate the buffer and
 * renders into it. DsocController calls both under a read lock, so they can run on different threads. They have to
 * exclude each other, or an increment is lost to the reset and an occluder lands in a buffer that was just cleared.
 *
 * <p>Both take the culler's own monitor (the one the exactly-once activation already uses). Each test holds that
 * monitor on the test thread, starts the operation on another thread and waits, with a long deadline, until the
 * thread is parked on the monitor. An operation that does not take the monitor finishes instead, and the test fails.
 */
public class HierarchicalOcclusionCullerFrameBoundaryTest {

    private static final long DEADLINE_NANOS = 10_000_000_000L;

    private static HierarchicalOcclusionCuller<MortonKey, LongEntityID, String> newCuller() {
        return new HierarchicalOcclusionCuller<>(64, 64, new DSOCConfiguration().withEnabled(true));
    }

    private static Frustum3D frustum() {
        return Frustum3D.createOrthographic(new Point3f(100, 100, 0), new Point3f(100, 100, 100),
                                            new Vector3f(0, 1, 0), 0, 200, 0, 200, 0.1f, 500);
    }

    private static float[] identity() {
        var m = new float[16];
        for (int i = 0; i < 16; i += 5) {
            m[i] = 1f;
        }
        return m;
    }

    private static EntityBounds bigOccluder() {
        return new EntityBounds(new Point3f(10, 10, 10), new Point3f(60, 60, 60));
    }

    /** Run {@code op} on another thread while this thread holds {@code monitor}; it must park on the monitor. */
    private static void assertBlocksWhileMonitorHeld(Object monitor, Runnable op, String what) throws Exception {
        var failure = new AtomicReference<Throwable>();
        var thread = new Thread(() -> {
            try {
                op.run();
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "frame-boundary-" + what);
        Thread.State seen;
        synchronized (monitor) {
            thread.start();
            long deadline = System.nanoTime() + DEADLINE_NANOS;
            while ((seen = thread.getState()) != Thread.State.BLOCKED && seen != Thread.State.TERMINATED
            && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(Thread.State.BLOCKED, seen,
                         what + " must wait for the culler's monitor, but the thread was " + seen);
        }
        thread.join(DEADLINE_NANOS / 1_000_000);
        assertFalse(thread.isAlive(), what + " must finish once the monitor is released");
        assertNull(failure.get(), what + " threw");
    }

    @Test
    @Timeout(60)
    public void beginFrameExcludesRenderOccluder() throws Exception {
        var culler = newCuller();
        culler.forceActivate();
        assertBlocksWhileMonitorHeld(culler, () -> culler.beginFrame(identity(), identity(), frustum()), "beginFrame");
    }

    @Test
    @Timeout(60)
    public void renderOccluderExcludesBeginFrame() throws Exception {
        var culler = newCuller();
        culler.forceActivate();
        assertBlocksWhileMonitorHeld(culler, () -> culler.renderOccluder(bigOccluder()), "renderOccluder");
    }

    /** Occluders counted after beginFrame start the new frame's count from zero. */
    @Test
    @Timeout(60)
    public void occluderCountRestartsAtEachFrame() {
        var culler = newCuller();
        culler.renderOccluder(bigOccluder());
        culler.renderOccluder(bigOccluder());
        assertFalse(culler.isActivated(), "two occluders are below the activation threshold");
        culler.beginFrame(identity(), identity(), frustum());
        culler.renderOccluder(bigOccluder());
        culler.renderOccluder(bigOccluder());
        assertFalse(culler.isActivated(), "the count restarted at the frame boundary, so two more are still below it");
        culler.renderOccluder(bigOccluder());
        assertTrue(culler.isActivated(), "three occluders in one frame activate the Z-buffer");
    }
}
