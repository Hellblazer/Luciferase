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
package com.hellblazer.luciferase.esvt.optimization;

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.render.SteppingClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The ESVT optimization pipeline and profiler time their work with the injected Clock (Luciferase-c79fg).
 */
@Timeout(60)
class ESVTOptimizationClockTest {

    @Test
    void pipelineReportsTheClockIntervals() {
        var pipeline = new ESVTOptimizationPipeline();
        pipeline.addOptimizer(new ESVTMemoryOptimizer());
        // Reads, in order: pipeline start, step start, step end, pipeline end.
        pipeline.setClock(SteppingClock.nanos(3_000_000L));

        var report = pipeline.optimize(data(16)).report();

        assertEquals(1, report.steps().size());
        assertEquals(3.0f, report.steps().get(0).executionTimeMs(), 1e-6f, "one clock step between step start and end");
        assertEquals(9.0f, report.totalTimeMs(), 1e-6f, "three clock steps between pipeline start and end");
    }

    @Test
    void profilerTimesRunsAndStampsHistoryWithTheClock() {
        var pipeline = new ESVTOptimizationPipeline();
        pipeline.addOptimizer(new ESVTMemoryOptimizer());
        // Nanosecond reads step 4 ms; millisecond reads step 7.
        var profiler = new ESVTOptimizationProfiler(new SteppingClock(4_000_000L, 7L));

        var result = profiler.profileOptimization(data(16), pipeline);

        assertEquals(4L, result.getTotalDurationMs(), "start and end reads are one nanosecond step apart");
        var history = profiler.getOptimizationHistory();
        assertEquals(1, history.size());
        assertEquals(1_000_007L, history.get(0).getTimestamp(), "the timestamp is the first millisecond read");
        assertEquals(4L, history.get(0).getTotalDurationMs());
    }

    @Test
    void profileOptimizerTimesTheFunctionWithTheClock() {
        var profiler = new ESVTOptimizationProfiler(SteppingClock.nanos(2_500_000L));

        var results = profiler.profileOptimizer("identity", data(8), d -> d);

        assertEquals(2_500_000L, results.get("durationNanos"));
        assertEquals(2.5f, (Float) results.get("durationMs"), 1e-6f);
    }

    private static ESVTData data(int nodeCount) {
        var nodes = new ESVTNodeUnified[nodeCount];
        for (int i = 0; i < nodeCount; i++) {
            var node = new ESVTNodeUnified((byte) (i % 6));
            node.setLeafMask(0xFF);
            nodes[i] = node;
        }
        return new ESVTData(nodes, new int[0], new int[0], 0, 8, nodeCount, 0, 256, null);
    }
}
