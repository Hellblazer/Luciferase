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
package com.hellblazer.luciferase.render;

import com.hellblazer.luciferase.common.time.Clock;

import java.util.concurrent.atomic.AtomicLong;

/**
 * A {@link Clock} that moves on by a fixed step at every read, for code that reads the clock before and after a piece
 * of work and offers no point in between where a test could advance a {@code TestClock}. With a nanosecond step of
 * {@code n}, any two successive {@code nanoTime()} reads differ by exactly {@code n}; the millisecond counter is
 * separate and steps by its own amount.
 */
public final class SteppingClock implements Clock {
    private final AtomicLong nanos;
    private final AtomicLong millis;
    private final long nanoStep;
    private final long milliStep;

    public SteppingClock(long nanoStep, long milliStep) {
        this.nanoStep = nanoStep;
        this.milliStep = milliStep;
        this.nanos = new AtomicLong(1_000_000_000L);
        this.millis = new AtomicLong(1_000_000L);
    }

    public static SteppingClock nanos(long nanoStep) {
        return new SteppingClock(nanoStep, 0);
    }

    @Override
    public long nanoTime() {
        return nanos.addAndGet(nanoStep);
    }

    @Override
    public long currentTimeMillis() {
        return millis.addAndGet(milliStep);
    }
}
