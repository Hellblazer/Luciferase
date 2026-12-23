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

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.FrameManager;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The DSOC cull timing and the frame manager read the injected clock (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
class DsocClockInjectionTest {

    private static final float[] IDENTITY = { 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1 };

    /** Moves on by {@link #STEP} milliseconds after every read, so a duration counts the reads inside it. */
    private static final class SteppingClock extends TestClock {
        static final long STEP = 3;

        SteppingClock() {
            super(1_000);
        }

        @Override
        public long currentTimeMillis() {
            var now = super.currentTimeMillis();
            advance(STEP);
            return now;
        }

        @Override
        public long nanoTime() {
            var now = super.nanoTime();
            advance(STEP);
            return now;
        }
    }

    private static DsocController<?, ?, ?> controllerOf(AbstractSpatialIndex<?, ?, ?> index) throws Exception {
        Field f = AbstractSpatialIndex.class.getDeclaredField("dsoc");
        f.setAccessible(true);
        return (DsocController<?, ?, ?>) f.get(index);
    }

    @Test
    void cullTimingFollowsAClockSetAfterDsocWasEnabled() throws Exception {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.enableDSOC(DSOCConfiguration.defaultConfig().withEnabled(true).withEnableHierarchicalOcclusion(true),
                          256, 256);
        for (int i = 0; i < 60; i++) {
            octree.insert(new LongEntityID(i), new Point3f(0.1f + (i % 8) * 0.1f, 0.1f, 0.1f), (byte) 10, "e" + i);
        }
        octree.setClock(new SteppingClock());
        controllerOf(octree).forceZBufferActivation();
        var eye = new Point3f(0.5f, 0.5f, -1);
        octree.updateCamera(IDENTITY, IDENTITY, eye);

        octree.frustumCullVisible(Frustum3D.createPerspective(eye, new Point3f(0.5f, 0.5f, 0.5f),
                                                              new Vector3f(0, 1, 0), (float) Math.toRadians(60.0),
                                                              1.0f, 0.1f, 10.0f), eye);

        // the shadow standard cull reads no time itself: one read either side of it is one step, in nanoseconds
        var stats = octree.getDSOCStatistics();
        assertEquals(1L, stats.get("shadowSampleCount"));
        assertEquals(SteppingClock.STEP * 1_000_000, stats.get("shadowStandardTotalTime"));
    }

    @Test
    void frameManagerElapsedTimeComesFromItsClock() {
        var clock = new TestClock(1_000);
        var frames = new FrameManager(clock);
        frames.incrementFrame();
        frames.incrementFrame();

        clock.advance(500);

        assertEquals(0.5, frames.getElapsedTimeSeconds(), 0.0);
        assertEquals(0.25, frames.getFrameTimeSeconds(), 0.0);
        assertEquals(4.0, frames.getAverageFPS(), 0.0);
    }

    @Test
    void frameManagerKeepsItsElapsedTimeWhenTheClockIsReplaced() {
        var first = new TestClock(1_000);
        var frames = new FrameManager(first);
        first.advance(2_000);

        var second = new TestClock(900_000);
        frames.setClock(second);
        second.advance(250);
        first.advance(60_000);

        assertEquals(2.25, frames.getElapsedTimeSeconds(), 0.0);
    }
}
