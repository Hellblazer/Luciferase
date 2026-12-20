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
package com.hellblazer.luciferase.portal.esvo.bridge;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ESVOBridge reports the build time its injected Clock measured (Luciferase-c79fg).
 */
@Timeout(60)
class ESVOBridgeClockTest {

    /** Each read of the millisecond counter moves it on by 25; the nanosecond counter has its own step. */
    private static final class StepClock implements Clock {
        private final AtomicLong millis = new AtomicLong(1_000_000L);
        private final AtomicLong nanos = new AtomicLong(1_000_000_000L);

        @Override
        public long currentTimeMillis() {
            return millis.addAndGet(25);
        }

        @Override
        public long nanoTime() {
            return nanos.addAndGet(3_000_000L);
        }
    }

    @Test
    void successfulBuildReportsTheClockInterval() {
        var bridge = new ESVOBridge(new StepClock());
        var voxels = new ArrayList<Point3i>();
        for (int x = 2; x < 6; x++) {
            for (int y = 2; y < 6; y++) {
                for (int z = 2; z < 6; z++) {
                    voxels.add(new Point3i(x, y, z));
                }
            }
        }

        var result = bridge.buildFromVoxels(voxels, 3, 64);

        assertTrue(result.ok());
        assertEquals(25L, result.buildTimeMs(), "one millisecond step between the start and end reads");
    }

    @Test
    void failedBuildReportsTheClockInterval() {
        var bridge = new ESVOBridge(new StepClock());

        var result = bridge.buildFromVoxels(null, 5, 64);

        assertFalse(result.ok());
        assertEquals(25L, result.buildTimeMs());
    }
}
