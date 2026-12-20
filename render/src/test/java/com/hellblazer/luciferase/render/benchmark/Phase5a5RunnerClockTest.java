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
package com.hellblazer.luciferase.render.benchmark;

import com.hellblazer.luciferase.render.SteppingClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The Phase 5a.5 runner reports execution time as the interval its injected Clock measured (Luciferase-c79fg).
 */
@Timeout(60)
class Phase5a5RunnerClockTest {

    @Test
    void executionTimeIsTheClockInterval() {
        var config = new BenchmarkConfig(32, 32, 16, 0.8, 2, 1, 0.3);
        // One read before the measured iterations and one after: a single 12.5 ms step apart.
        var runner = new Phase5a5BenchmarkRunner(config, SteppingClock.nanos(12_500_000L));

        var result = runner.benchmarkSkyScene();

        assertEquals(12.5, result.executionTimeMs(), 1e-9);
    }
}
