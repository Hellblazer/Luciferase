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
package com.hellblazer.luciferase.esvt.app;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * ESVTApplication.PerformanceMonitor measures its ray rate against the injected Clock (Luciferase-c79fg).
 */
@Timeout(60)
class ESVTApplicationClockTest {

    @Test
    void raysPerSecondIsRaysOverTheClockInterval() {
        var clock = new TestClock(10_000L);
        var monitor = new ESVTApplication.PerformanceMonitor(clock);

        monitor.recordRayBatch(500, 1_000L, 250);
        clock.advance(2_000);

        assertEquals(250.0, monitor.getRaysPerSecond(), 1e-9, "500 rays over 2 s");
    }

    @Test
    void resetStartsTheIntervalAgain() {
        var clock = new TestClock(10_000L);
        var monitor = new ESVTApplication.PerformanceMonitor(clock);

        clock.advance(5_000);
        monitor.reset();
        monitor.recordRayBatch(100, 1_000L, 100);
        clock.advance(500);

        assertEquals(200.0, monitor.getRaysPerSecond(), 1e-9, "100 rays over the 0.5 s since reset");
    }

    @Test
    void noTimeElapsedGivesZero() {
        var monitor = new ESVTApplication.PerformanceMonitor(new TestClock(10_000L));
        monitor.recordRayBatch(100, 1_000L, 100);
        assertEquals(0.0, monitor.getRaysPerSecond(), 0.0);
    }
}
