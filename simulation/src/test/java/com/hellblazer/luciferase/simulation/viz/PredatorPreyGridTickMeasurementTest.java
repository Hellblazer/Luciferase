/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Phase;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.PhaseListener;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.EnumMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * RDR-024 step 1d (Luciferase-rfxk9.4), the step 1 measurement (A5): the cost of a tick at 1,120, 5,000 and 10,000
 * uniform entities in a world of edge 256, split into the snapshot (which builds the grid index), sensing, apply and
 * topology.
 * <p>
 * The condition is the scale spike's after-split condition (RDR-024 Performance Expectations): seed 42, one herd of
 * no prey and all prey scattered, predators one for every 28 entities, a split threshold of 150 that splits all six
 * cells at the first check (tick 20) into 48 leaves of edge 128. The report gives the mean of ticks 21 to 60, and
 * separately the mean of ticks 1 to 19, which are before the split and include JIT warm-up (cold JIT).
 * <p>
 * The wall-clock figures are printed, not asserted; the test asserts only that the run reached the condition it is
 * meant to measure. It is tagged {@code performance}, so the default build and CI do not run it
 * ({@code mvn test -Pperformance}, or {@code -Dtest=PredatorPreyGridTickMeasurementTest}).
 */
@Tag("performance")
@Timeout(value = 20, unit = TimeUnit.MINUTES)
class PredatorPreyGridTickMeasurementTest {

    private static final int TICKS = 60;
    private static final int FIRST_AFTER_SPLIT = 21;

    private static PredatorPreyGridSimulation.Config uniform(int entities) {
        int predators = Math.round(entities / 28f);
        return new PredatorPreyGridSimulation.Config(42L, 256f, 1, 0, entities - predators, predators, 150, 60, 20, 300, 1, 400);
    }

    /** Per-tick time of each phase, in nanoseconds, and of the whole tick. */
    private static final class Timer implements PhaseListener {
        final EnumMap<Phase, long[]> phase = new EnumMap<>(Phase.class);
        final long[] whole = new long[TICKS + 1];
        private final long[] startedAt = new long[Phase.values().length];
        private long tickStart;
        int tick;

        Timer() {
            for (var p : Phase.values()) {
                phase.put(p, new long[TICKS + 1]);
            }
        }

        @Override
        public void started(Phase p) {
            if (p == Phase.SNAPSHOT) {
                tick++;
                tickStart = System.nanoTime();
            }
            startedAt[p.ordinal()] = System.nanoTime();
        }

        @Override
        public void finished(Phase p) {
            long now = System.nanoTime();
            phase.get(p)[tick] = now - startedAt[p.ordinal()];
            if (p == Phase.TOPOLOGY) {
                whole[tick] = now - tickStart;
            }
        }

        double meanMs(long[] series, int from, int to) {
            long sum = 0;
            for (int t = from; t <= to; t++) {
                sum += series[t];
            }
            return sum / 1e6 / (to - from + 1);
        }
    }

    @Test
    void measureTheTickAt1120And5000And10000Entities() {
        var report = new StringBuilder();
        report.append(String.format("%nPredator/prey tick, world 256, uniform prey, seed 42 (RDR-024 step 1d, Luciferase-rfxk9.4)%n"));
        for (int entities : new int[] { 1120, 5000, 10000 }) {
            try (var sim = new PredatorPreyGridSimulation(uniform(entities))) {
                var timer = new Timer();
                sim.setPhaseListener(timer);
                for (int t = 1; t <= TICKS; t++) {
                    sim.tick();
                }
                // The condition measured: every cell split at tick 20, 48 leaves.
                assertEquals(6, sim.splitsSucceeded(), "entities " + entities + ": all six cells split");
                assertEquals(48, sim.grid().getBubbleCount(), "entities " + entities + ": 48 leaves after the split");

                double all = timer.meanMs(timer.whole, FIRST_AFTER_SPLIT, TICKS);
                double sense = timer.meanMs(timer.phase.get(Phase.SENSE), FIRST_AFTER_SPLIT, TICKS);
                double snapshot = timer.meanMs(timer.phase.get(Phase.SNAPSHOT), FIRST_AFTER_SPLIT, TICKS);
                double apply = timer.meanMs(timer.phase.get(Phase.APPLY), FIRST_AFTER_SPLIT, TICKS);
                double topology = timer.meanMs(timer.phase.get(Phase.TOPOLOGY), FIRST_AFTER_SPLIT, TICKS);
                double cold = timer.meanMs(timer.whole, 1, 19);
                double coldSense = timer.meanMs(timer.phase.get(Phase.SENSE), 1, 19);
                report.append(String.format("N=%5d  ticks 21-60: tick %8.2f ms = snapshot %6.2f (%4.1f%%) + sense %8.2f (%4.1f%%) "
                                            + "+ apply %7.2f (%4.1f%%) + topology %5.2f ms | ticks 1-19 (cold JIT, 6 cells): "
                                            + "tick %8.2f ms, sense %8.2f ms%n",
                                            entities, all, snapshot, 100 * snapshot / all, sense, 100 * sense / all, apply,
                                            100 * apply / all, topology, cold, coldSense));
            }
        }
        System.out.println(report);
    }
}
