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

package com.hellblazer.luciferase.simulation.integration.multiprocess;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * One deadline for all the waits of a test. Each wait gets what is left of it, so a slow run fails in the wait it has
 * reached, and that wait says what it was waiting for. The test's {@code @Timeout} is longer than the budget and the
 * test's fixed pauses together, and ends only a run stuck outside the waits.
 */
final class RunBudget {
    private static final long ONE_LOOK = TimeUnit.SECONDS.toNanos(1);

    private final long end;

    RunBudget(Duration budget) {
        end = System.nanoTime() + budget.toNanos();
    }

    /** What is left, and never less than a second, so that a wait begun after the deadline still looks. */
    Duration left() {
        return Duration.ofNanos(Math.max(ONE_LOOK, end - System.nanoTime()));
    }
}
