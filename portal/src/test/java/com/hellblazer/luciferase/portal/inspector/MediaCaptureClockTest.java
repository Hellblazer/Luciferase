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
package com.hellblazer.luciferase.portal.inspector;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Screenshot file names carry the injected clock's time (Luciferase-c79fg). The stamp is read through the package
 * accessor, so no JavaFX toolkit or node is needed.
 */
@Timeout(60)
class MediaCaptureClockTest {

    private static String stamp(long epochMs) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault())
                            .format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
    }

    @Test
    void timestampFollowsTheClock() {
        var clock = new TestClock(1_700_000_000_000L);
        var manager = new MediaCaptureManager("octree", clock);

        var first = manager.timestamp();
        clock.advance(3_600_000L);
        var second = manager.timestamp();

        assertEquals(stamp(1_700_000_000_000L), first);
        assertEquals(stamp(1_700_000_000_000L + 3_600_000L), second);
        assertNotEquals(first, second);
    }
}
