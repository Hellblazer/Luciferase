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
package com.hellblazer.luciferase.lucien.internal;

import com.hellblazer.luciferase.common.time.Clock;

import java.util.Objects;

/**
 * The check an object that times work with {@link Clock#nanoTime()} makes before it takes a clock. A clock without one
 * ({@link Clock#fixed}) would otherwise be accepted and throw from the middle of a later operation, with that operation
 * half done.
 *
 * @author hal.hildebrand
 */
public final class TimingClocks {

    private TimingClocks() {
    }

    /**
     * Call this before assigning anything, so that a refused clock changes nothing.
     *
     * @param clock the clock being offered
     * @return the clock
     * @throws NullPointerException     if the clock is null
     * @throws IllegalArgumentException if the clock's {@code nanoTime()} throws
     */
    public static Clock requireTiming(Clock clock) {
        Objects.requireNonNull(clock, "clock cannot be null");
        try {
            clock.nanoTime();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
            "the clock cannot time work: its nanoTime() threw (Clock.fixed has none). Use a clock that has one, "
            + "such as TestClock.", e);
        }
        return clock;
    }
}
