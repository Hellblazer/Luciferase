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
 * The DSOC controller takes the index's clock and hands it to its frame manager and occlusion culler
 * (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
class DsocClockPassDownTest {

    private static final float[] IDENTITY = { 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1 };

    /** Moves on by {@link #STEP} milliseconds after every read, so a duration counts the reads inside it. */
    private static final class SteppingClock extends TestClock {
        static final long STEP = 1_000;

        SteppingClock() {
            super(1_000);
        }

        @Override
        public long nanoTime() {
            var now = super.nanoTime();
            advance(STEP);
            return now;
        }
    }

    private static DSOCConfiguration enabled() {
        return DSOCConfiguration.defaultConfig().withEnabled(true).withEnableHierarchicalOcclusion(true);
    }

    private static FrameManager framesOf(Octree<LongEntityID, String> index) throws Exception {
        Field dsoc = AbstractSpatialIndex.class.getDeclaredField("dsoc");
        dsoc.setAccessible(true);
        Field frames = DsocController.class.getDeclaredField("frameManager");
        frames.setAccessible(true);
        return (FrameManager) frames.get(dsoc.get(index));
    }

    @Test
    void dsocEnabledAfterAClockIsSetCountsFrameTimeOnIt() throws Exception {
        var clock = new TestClock(1_000);
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.setClock(clock);
        octree.enableDSOC(enabled(), 256, 256);

        clock.advance(1_500);

        assertEquals(1.5, framesOf(octree).getElapsedTimeSeconds(), 0.0);
    }

    @Test
    void aClockSetAfterDsocReachesTheFrameManager() throws Exception {
        var first = new TestClock(1_000);
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.setClock(first);
        octree.enableDSOC(enabled(), 256, 256);
        first.advance(1_000);

        var second = new TestClock(900_000);
        octree.setClock(second);
        second.advance(2_000);

        assertEquals(3.0, framesOf(octree).getElapsedTimeSeconds(), 0.0);
    }

    /** No setClock after enableDSOC: the culler has only what the controller gave it when it was built. */
    @Test
    void theCullerTimesItsFramesOnTheControllersClock() throws Exception {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.setClock(new SteppingClock());
        octree.enableDSOC(enabled(), 256, 256);
        for (int i = 0; i < 60; i++) {
            octree.insert(new LongEntityID(i), new Point3f(0.1f + (i % 8) * 0.1f, 0.1f, 0.1f), (byte) 10, "e" + i);
        }
        Field dsoc = AbstractSpatialIndex.class.getDeclaredField("dsoc");
        dsoc.setAccessible(true);
        ((DsocController<?, ?, ?>) dsoc.get(octree)).forceZBufferActivation();
        var eye = new Point3f(0.5f, 0.5f, -1);
        octree.updateCamera(IDENTITY, IDENTITY, eye);

        octree.frustumCullVisible(Frustum3D.createPerspective(eye, new Point3f(0.5f, 0.5f, 0.5f),
                                                              new Vector3f(0, 1, 0), (float) Math.toRadians(60.0),
                                                              1.0f, 0.1f, 10.0f), eye);

        // a whole number of steps, each a second of the injected clock: no real cull of 60 entities takes that
        assertEquals(1_000.0, (Double) octree.getDSOCStatistics().get("avgFrameTimeMs"), 0.0);
    }
}
