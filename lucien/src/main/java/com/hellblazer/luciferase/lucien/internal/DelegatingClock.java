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
import java.util.function.Supplier;

/**
 * The clock a timed object hands to the objects it builds: every read goes to whatever clock the owner holds at that
 * moment, so replacing the owner's clock reaches the parts built before the replacement as well as those built after it.
 *
 * @author hal.hildebrand
 */
public final class DelegatingClock implements Clock {

    private final Supplier<Clock> owner;

    /**
     * @param owner supplies the owner's current clock; read on every call
     */
    public DelegatingClock(Supplier<Clock> owner) {
        this.owner = Objects.requireNonNull(owner, "owner");
    }

    /**
     * For a setter whose object hands out {@code own}: refuses a clock that reads {@code own}, directly or through
     * other delegating clocks, which would make every later read call itself.
     *
     * @param clock the clock being offered
     * @param own   the delegating clock of the object taking it
     * @throws IllegalArgumentException if {@code clock} leads back to {@code own}
     */
    public static void refuseSelf(Clock clock, Clock own) {
        for (var link = clock; link instanceof DelegatingClock delegating; link = delegating.owner.get()) {
            if (delegating == own) {
                throw new IllegalArgumentException(
                "the clock reads this object's own clock, so every read would call itself");
            }
        }
    }

    @Override
    public long currentTimeMillis() {
        return owner.get().currentTimeMillis();
    }

    @Override
    public long nanoTime() {
        return owner.get().nanoTime();
    }

    @Override
    public Clock underlying() {
        return owner.get().underlying();
    }
}
