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
package com.hellblazer.luciferase.portal.overlay;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.esvo.gpu.beam.metrics.MetricsSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * MetricsOverlayController spaces its updates 500 ms apart from the start time the injected Clock gave it. The
 * tests call the pulse handler directly, so no JavaFX toolkit or display is needed (Luciferase-c79fg).
 */
@Timeout(60)
class MetricsOverlayControllerClockTest {

    private static final long INTERVAL_NS = 500_000_000L;

    @Test
    void updatesOnlyOnceTheIntervalHasPassedSinceStart() {
        var clock = new TestClock(3_000L);
        var updates = new AtomicInteger();
        var controller = new MetricsOverlayController(MetricsSnapshot::empty, clock);
        controller.setUpdateCallback(snapshot -> updates.incrementAndGet());

        controller.startInterval();
        var start = clock.nanoTime();

        controller.onPulse(start + INTERVAL_NS - 1);
        assertEquals(0, updates.get(), "one nanosecond short of the interval");

        controller.onPulse(start + INTERVAL_NS);
        assertEquals(1, updates.get(), "exactly the interval");

        controller.onPulse(start + INTERVAL_NS + 1);
        assertEquals(1, updates.get(), "the interval restarts at the last update");

        controller.onPulse(start + 2 * INTERVAL_NS);
        assertEquals(2, updates.get());
    }

    @Test
    void theStartTimeFollowsTheClock() {
        var clock = new TestClock(3_000L);
        var updates = new AtomicInteger();
        var controller = new MetricsOverlayController(MetricsSnapshot::empty, clock);
        controller.setUpdateCallback(snapshot -> updates.incrementAndGet());

        clock.advance(10_000);
        controller.startInterval();
        var start = clock.nanoTime();

        controller.onPulse(start + INTERVAL_NS - 1);
        assertEquals(0, updates.get());
        controller.onPulse(start + INTERVAL_NS);
        assertEquals(1, updates.get());
    }

    @Test
    void rejectsANullClock() {
        assertThrows(IllegalArgumentException.class, () -> new MetricsOverlayController(MetricsSnapshot::empty, null));
    }
}
