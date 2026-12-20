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
package com.hellblazer.luciferase.esvo.app;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * ESVOPerformanceMonitor frame timing and its once-a-second FPS refresh follow the injected Clock
 * (Luciferase-c79fg).
 */
@Timeout(60)
class ESVOPerformanceMonitorClockTest {

    @Test
    void frameDurationsComeFromTheClock() {
        var clock = new TestClock(5_000L);
        var monitor = new ESVOPerformanceMonitor(clock);

        clock.advance(10);
        monitor.startFrame();
        clock.advance(30);
        monitor.startFrame();

        assertEquals(2, monitor.getTotalFrameCount());
        assertEquals(20.0, monitor.getAverageFrameTime(), 1e-9);
        var stats = monitor.getRecentFrameStats();
        assertEquals(10.0, stats.minMs(), 1e-9);
        assertEquals(30.0, stats.maxMs(), 1e-9);
    }

    @Test
    void fpsRefreshesOnlyAfterTheUpdateInterval() {
        var clock = new TestClock(5_000L);
        var monitor = new ESVOPerformanceMonitor(clock);

        // Five frames of 200 ms: exactly 1 s since construction, which is not past the interval.
        for (int i = 0; i < 5; i++) {
            clock.advance(200);
            monitor.startFrame();
        }
        assertEquals(0.0, monitor.getCurrentFPS(), 0.0, "no refresh until more than one second has passed");

        // The sixth frame is at 1200 ms.
        clock.advance(200);
        monitor.startFrame();
        assertEquals(5.0, monitor.getCurrentFPS(), 1e-9, "200 ms frames give 5 fps");
    }

    @Test
    void resetRestartsTheIntervalAtTheClockTime() {
        var clock = new TestClock(5_000L);
        var monitor = new ESVOPerformanceMonitor(clock);

        clock.advance(5_000);
        monitor.reset();
        clock.advance(100);
        monitor.startFrame();

        assertEquals(100.0, monitor.getAverageFrameTime(), 1e-9, "the first frame is measured from the reset");
    }
}
