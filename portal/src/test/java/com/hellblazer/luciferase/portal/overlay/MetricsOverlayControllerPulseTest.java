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

import com.hellblazer.luciferase.esvo.gpu.beam.metrics.MetricsSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * MetricsOverlayController spaces its updates 500 ms apart, counted from the first animation pulse. Every figure
 * is on the pulse timebase, so no clock is involved. The tests call the pulse handler directly, so no JavaFX
 * toolkit or display is needed (Luciferase-c79fg).
 */
@Timeout(60)
class MetricsOverlayControllerPulseTest {

    private static final long INTERVAL_NS = 500_000_000L;
    private static final long FIRST_PULSE = 7_000_000_000L;

    @Test
    void firstPulseSetsTheBaselineAndTheFirstUpdateFollowsOneIntervalLater() {
        var updates = new AtomicInteger();
        var controller = new MetricsOverlayController(MetricsSnapshot::empty);
        controller.setUpdateCallback(snapshot -> updates.incrementAndGet());

        controller.onPulse(FIRST_PULSE);
        assertEquals(0, updates.get(), "the first pulse only sets the baseline");

        controller.onPulse(FIRST_PULSE + INTERVAL_NS - 1);
        assertEquals(0, updates.get(), "one nanosecond short of the interval");

        controller.onPulse(FIRST_PULSE + INTERVAL_NS);
        assertEquals(1, updates.get(), "exactly the interval");
    }

    @Test
    void theIntervalRestartsAtTheLastUpdate() {
        var updates = new AtomicInteger();
        var controller = new MetricsOverlayController(MetricsSnapshot::empty);
        controller.setUpdateCallback(snapshot -> updates.incrementAndGet());

        controller.onPulse(FIRST_PULSE);
        controller.onPulse(FIRST_PULSE + INTERVAL_NS);
        controller.onPulse(FIRST_PULSE + INTERVAL_NS + 1);
        assertEquals(1, updates.get());

        controller.onPulse(FIRST_PULSE + 2 * INTERVAL_NS);
        assertEquals(2, updates.get());
    }

    @Test
    void rejectsANullMetricsSource() {
        assertThrows(IllegalArgumentException.class, () -> new MetricsOverlayController(null));
    }
}
