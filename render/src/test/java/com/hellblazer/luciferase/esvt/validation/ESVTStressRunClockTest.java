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
package com.hellblazer.luciferase.esvt.validation;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.render.SteppingClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ESVT benchmark's stress test runs for a duration measured by the injected Clock and rates each iteration with
 * it (Luciferase-c79fg). The assertions are on the clock-derived numbers, so they do not depend on the machine.
 */
@Timeout(60)
class ESVTStressRunClockTest {

    private static final int RAYS_PER_ITERATION = 50;

    @Test
    void stressTestRunsForTheClockDurationAndRatesIterationsByTheClock() {
        var config = new ESVTPerformanceBenchmark.BenchmarkConfig(1, 1, RAYS_PER_ITERATION, 1, 42L, false, false);
        // Millisecond reads step 10: with a 100 ms duration the loop test passes at 20..100 ms past the first read
        // (9 iterations) and fails at the tenth check. Each iteration is one 1 ms nanosecond step.
        var benchmark = new ESVTPerformanceBenchmark(config, new SteppingClock(1_000_000L, 10L));

        var result = benchmark.runStressTest(data(), 100L);

        assertEquals(9L * RAYS_PER_ITERATION, result.totalRays());
        assertEquals(110L, result.durationMs(), "the first read starts the run, the last read ends it");
        var expectedRps = RAYS_PER_ITERATION * 1_000_000_000.0 / 1_000_000.0;
        assertEquals(expectedRps, result.avgRps(), 1e-6);
        assertEquals(expectedRps, result.minRps(), 1e-6);
        assertEquals(expectedRps, result.maxRps(), 1e-6);
        assertEquals(0, result.errors());
    }

    @Test
    void zeroDurationRunsNoIterations() {
        var config = new ESVTPerformanceBenchmark.BenchmarkConfig(1, 1, RAYS_PER_ITERATION, 1, 42L, false, false);
        var benchmark = new ESVTPerformanceBenchmark(config, new SteppingClock(1_000_000L, 10L));

        var result = benchmark.runStressTest(data(), 0L);

        assertEquals(0L, result.totalRays());
        assertTrue(result.durationMs() > 0, "the end read is one clock step after the start read");
    }

    private static ESVTData data() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        var random = new Random(42);
        for (int i = 0; i < 20; i++) {
            tetree.insert(new Point3f(random.nextFloat() * 500 + 100, random.nextFloat() * 500 + 100,
                                      random.nextFloat() * 500 + 100), (byte) 8, "Entity" + i);
        }
        return new ESVTBuilder().build(tetree);
    }
}
