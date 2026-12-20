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
package com.hellblazer.luciferase.portal.esvt;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.portal.esvt.bridge.ESVTBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ESVTBridge reports the build times its injected Clock measured (Luciferase-c79fg).
 */
@Timeout(60)
class ESVTBridgeClockTest {

    /** Each read of the millisecond counter moves it on by 30 and each read of the nanosecond counter by 4 ms. */
    private static final class StepClock implements Clock {
        private final AtomicLong millis = new AtomicLong(1_000_000L);
        private final AtomicLong nanos = new AtomicLong(1_000_000_000L);

        @Override
        public long currentTimeMillis() {
            return millis.addAndGet(30);
        }

        @Override
        public long nanoTime() {
            return nanos.addAndGet(4_000_000L);
        }
    }

    private static ArrayList<Point3i> voxels() {
        var voxels = new ArrayList<Point3i>();
        for (int x = 0; x < 4; x++) {
            for (int y = 0; y < 4; y++) {
                for (int z = 0; z < 4; z++) {
                    voxels.add(new Point3i(x, y, z));
                }
            }
        }
        return voxels;
    }

    @Test
    void buildAndChainRecordsTheNanosecondInterval() {
        var bridge = new ESVTBridge(new StepClock());

        bridge.buildAndChain(voxels(), 3);

        assertEquals(4.0, bridge.getLastBuildTimeMs(), 1e-9);
    }

    @Test
    void buildFromVoxelsReportsBothIntervals() {
        var bridge = new ESVTBridge(new StepClock());

        var result = bridge.buildFromVoxels(voxels(), 3, 4);

        assertTrue(result.ok());
        assertEquals(30L, result.buildTimeMs());
        assertEquals(4.0, bridge.getLastBuildTimeMs(), 1e-9);
    }

    @Test
    void failedBuildReportsTheMillisecondInterval() {
        var bridge = new ESVTBridge(new StepClock());

        var result = bridge.buildFromVoxels(null, 3, 4);

        assertFalse(result.ok());
        assertEquals(30L, result.buildTimeMs());
    }
}
