/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A frame buffer made while the culler's clock is being replaced ends up on the new clock (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class DsocClockRaceTest {

    private static final float[] IDENTITY = { 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1 };

    private final CountDownLatch           setting = new CountDownLatch(1);
    private final CountDownLatch           release = new CountDownLatch(1);
    private final AtomicReference<Clock>   onBuffer = new AtomicReference<>();

    /** Holds the thread that gives the first frame buffer its clock. */
    private final HierarchicalOcclusionCuller<MortonKey, LongEntityID, String> culler =
    new HierarchicalOcclusionCuller<>(256, 256, DSOCConfiguration.defaultConfig().withEnabled(true)) {
        @Override
        HierarchicalZBuffer newFrameBuffer(AdaptiveZBufferConfig.DimensionConfig size) {
            return new HierarchicalZBuffer(size) {
                @Override
                public void setClock(Clock clock) {
                    super.setClock(clock);
                    onBuffer.set(clock);
                    if (setting.getCount() > 0) {
                        setting.countDown();
                        await(release);
                    }
                }
            };
        }
    };

    @Test
    void aFrameBufferBeingMadeGetsAClockSetMeanwhile() throws Exception {
        var before = new TestClock(1_000);
        var after = new TestClock(2_000);
        culler.setClock(before);
        culler.forceActivate();
        var frustum = Frustum3D.createPerspective(new Point3f(100, 100, 400), new Point3f(100, 100, 100),
                                                  new Vector3f(0, 1, 0), (float) Math.toRadians(60.0), 1.0f, 1.0f,
                                                  1000.0f);

        var opening = new Thread(() -> culler.openFrame(IDENTITY, IDENTITY, frustum).close());
        opening.start();
        await(setting);
        var replace = new Thread(() -> culler.setClock(after));
        replace.start();
        awaitBlockedOrDone(replace);
        release.countDown();
        opening.join(10_000);
        replace.join(10_000);
        assertFalse(opening.isAlive(), "openFrame did not finish");
        assertFalse(replace.isAlive(), "setClock did not finish");

        assertSame(after, onBuffer.get());
    }

    @Test
    void theCullerRefusesAFixedClock() throws Exception {
        var clock = new TestClock(1_000);
        culler.setClock(clock);
        culler.forceActivate();

        assertThrows(IllegalArgumentException.class, () -> culler.setClock(Clock.fixed(5)));

        var onZBuffer = HierarchicalZBuffer.class.getDeclaredField("clock");
        onZBuffer.setAccessible(true);
        assertSame(clock, onZBuffer.get(culler.getZBuffer()));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the other thread never got there");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** The other thread has either finished or is waiting for a monitor: it can go no further until we do. */
    private static void awaitBlockedOrDone(Thread thread) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.BLOCKED && thread.getState() != Thread.State.TERMINATED) {
            assertTrue(System.nanoTime() < deadline, "the thread neither finished nor blocked");
            Thread.onSpinWait();
        }
    }
}
