/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.animals;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AnimalNodeMainTest {

    private static long pauseAfter(long millis) {
        return Duration.ofNanos(AnimalNodeMain.pause(Duration.ofMillis(millis).toNanos())).toMillis();
    }

    @Test
    void aShortStepLeavesTheLogTimeByItself() {
        assertEquals(0, pauseAfter(0));
        assertEquals(0, pauseAfter(37));
    }

    @Test
    void aLongStepIsFollowedByAPauseForTheLog() {
        assertEquals(6, pauseAfter(42)); // 8 ms are left of the tick
        assertEquals(20, pauseAfter(60));
        assertEquals(100, pauseAfter(300));
    }
}
