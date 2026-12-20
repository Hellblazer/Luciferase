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
package com.hellblazer.luciferase.esvo.gpu.beam.metrics;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The beam metrics classes read the injected Clock: frame times come from it and snapshots are stamped with it
 * (Luciferase-c79fg).
 */
@Timeout(60)
class MetricsClockInjectionTest {

    private static final long START_MS = 1_000L;

    @Test
    void frameTimeIsTheClockInterval() {
        var clock = new TestClock(START_MS);
        var collector = new GPUMetricsCollector(10, clock);

        collector.beginFrame();
        clock.advance(16);
        collector.endFrame();
        collector.beginFrame();
        clock.advance(8);
        collector.endFrame();

        var snapshot = collector.getSnapshot();
        assertEquals(12.0, snapshot.avgFrameTimeMs(), 1e-9);
        assertEquals(8.0, snapshot.minFrameTimeMs(), 1e-9);
        assertEquals(16.0, snapshot.maxFrameTimeMs(), 1e-9);
        assertEquals(125.0, snapshot.currentFps(), 1e-9, "the fps is that of the most recent frame (8 ms)");
        assertEquals(clock.nanoTime(), snapshot.timestampNanos());
    }

    @Test
    void snapshotsAreStampedWithTheClock() {
        var clock = new TestClock(START_MS);
        var aggregator = new MetricsAggregator(5, clock);

        assertEquals(clock.nanoTime(), aggregator.aggregate().timestampNanos(), "empty window");
        clock.advance(40);
        assertEquals(clock.nanoTime(), aggregator.aggregate().timestampNanos(), "empty window, later");

        aggregator.addFrame(5_000_000L, CoherenceSnapshot.empty(), DispatchMetrics.empty());
        clock.advanceNanos(7);
        assertEquals(clock.nanoTime(), aggregator.aggregate().timestampNanos(), "one frame in the window");
        assertEquals(clock.nanoTime(), MetricsSnapshot.empty(clock).timestampNanos());
    }

    @Test
    void defaultMetricsCollectorTimesFramesWithTheClock() {
        var clock = new TestClock(START_MS);
        var collector = new DefaultMetricsCollector(10, clock);

        collector.startFrame();
        clock.advance(20);
        collector.endFrame();

        assertEquals(20.0, collector.getSnapshot().avgFrameTimeMs(), 1e-9);
    }

    @Test
    void systemClockDefaultStillTimesFrames() {
        var collector = new GPUMetricsCollector();
        collector.beginFrame();
        var before = Clock.system().nanoTime();
        collector.endFrame();
        var stamp = collector.getSnapshot().timestampNanos();
        var after = Clock.system().nanoTime();
        // nanoTime has an arbitrary origin, so compare differences
        assertTrue(stamp - before >= 0 && after - stamp >= 0, "stamp lies between two system clock reads");
    }
}
