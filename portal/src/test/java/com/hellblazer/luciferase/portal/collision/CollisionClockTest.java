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
package com.hellblazer.luciferase.portal.collision;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The collision profiler and event recorder read the injected Clock (Luciferase-c79fg).
 */
@Timeout(60)
class CollisionClockTest {

    @Test
    void profilerRecordsTheClockInterval() {
        var clock = new TestClock(7_000L);
        var profiler = new CollisionProfiler(clock);

        var timing = profiler.startTiming("broadphase");
        clock.advance(3);
        timing.stop();
        timing = profiler.startTiming("broadphase");
        clock.advance(9);
        timing.stop();

        var stats = profiler.getTimingStats("broadphase");
        assertEquals(2, stats.getSampleCount());
        assertEquals(3_000_000L, stats.getMinNanos());
        assertEquals(9_000_000L, stats.getMaxNanos());
        assertEquals(12_000_000L, stats.getTotalNanos());
    }

    @Test
    void recorderStampsFrameSnapshotsWithTheClock() {
        var clock = new TestClock(7_000L);
        var recorder = new CollisionEventRecorder(clock);
        recorder.isRecordingProperty().set(true);

        clock.advance(16);
        recorder.nextFrame();
        clock.advance(16);
        recorder.nextFrame();

        var snapshots = recorder.getFrameSnapshots();
        assertEquals(2, snapshots.size());
        assertEquals(clock.nanoTime() - 16_000_000L, snapshots.get(0).timestamp);
        assertEquals(clock.nanoTime(), snapshots.get(1).timestamp);
    }

    @Test
    void recordingSessionIsNamedFromTheClockTime() {
        var epochMs = 1_700_000_000_000L;
        var recorder = new CollisionEventRecorder(new TestClock(epochMs));

        recorder.startRecording();

        var expected = java.time.LocalDateTime
        .ofInstant(java.time.Instant.ofEpochMilli(epochMs), java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        assertEquals("Session_" + expected, recorder.sessionNameProperty().get());
    }
}
