/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Phase;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.PhaseListener;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * RDR-024 step 1d (Luciferase-rfxk9.4), the step 1 measurement (A5): the cost of a tick at 1,120, 5,000 and 10,000
 * uniform entities in a world of edge 256, split into the snapshot (which builds the grid index), sensing, apply and
 * topology, with the scale spike's figures beside it.
 * <p>
 * The condition is the spike's after-split condition (RDR-024 Performance Expectations): seed 42, no groups
 * and all prey scattered, predators one for every 28 entities, a split threshold of 150 that splits all six cells at
 * the first check (tick 20) into 48 leaves of edge 128. The report gives the mean of ticks 21 to 60, and separately
 * the mean of ticks 1 to 19, which are before the split (6 cells). Those are cold JIT only for the first size run in a
 * JVM: a later size follows a warmed JIT. Run one size per JVM ({@code -Dppgrid.sizes=5000}) for a cold figure each.
 * <p>
 * <b>How the buckets map to the spike's.</b> The spike's "prey sense" timed {@code computeVelocity} of prey only. This
 * SENSE phase also holds the predators and the construction of each perception; results are ordered by an int rank, and the id sort that gives the ranks is in SNAPSHOT (Luciferase-ewa3t). The spike's "other" held {@code getAllEntityRecords}, the bounds tracker's rebuild, owner resolution and
 * the store updates; here those are SNAPSHOT (reading the records and building the index), APPLY (integration, owner
 * resolution, store updates) and TOPOLOGY. So SENSE here is larger than the spike's prey-sense bucket for the same
 * work, and the two shares are not like for like. The totals are.
 * <p>
 * <b>What the gain is not.</b> The tick is faster than step 1c's, but this test does not show that the grid index is why.
 * The substantive critic's ablation, one cube for the whole leaf (cell side 1e6), gave the same sense time as the grid
 * (27.0 against 27.2 ms at N=5,000; 123.2 against 123.5 at 10,000), because a prey query covers about half of its leaf's
 * entities (mean neighbours about 19, 55 and 111 at N=1,120, 5,000 and 10,000, as first measured, over every entity after tick 60; the report now counts prey queries at
 * ticks 21, 40 and 60, as the spike did, so its column is like for like with the spike's). The report prints the records the index tests per query beside
 * the neighbours found, so the reader can see it. The whole-tick procedure on earlier commits is
 * {@link PredatorPreyGridWholeTickMeasurementTest}.
 * <p>
 * The wall-clock figures are printed, not asserted; the test asserts only that the run reached the condition it is
 * meant to measure. It is tagged {@code performance}, so the default build and CI do not run it
 * ({@code mvn test -Pperformance}, or {@code -Dtest=PredatorPreyGridTickMeasurementTest -Dtest.excluded.groups=performance-long}).
 */
@Tag("performance")
@Timeout(value = 20, unit = TimeUnit.MINUTES)
class PredatorPreyGridTickMeasurementTest {

    private static final int TICKS = 60;
    private static final int FIRST_AFTER_SPLIT = 21;

    /** The scale spike (T3 rdr-024-scale-spike-2026-12-19, M2), main 953f8372: tick ms at ticks 21-60 and the mean neighbours per prey query. */
    private static final Map<Integer, double[]> SPIKE = Map.of(1120, new double[] { 7.6, 17.9 },
                                                              5000, new double[] { 77.3, 56.4 },
                                                              10000, new double[] { 306, 109.1 });

    static int[] sizes() {
        var configured = System.getProperty("ppgrid.sizes", "1120,5000,10000");
        return java.util.Arrays.stream(configured.split(",")).map(String::trim).mapToInt(Integer::parseInt).toArray();
    }

    static PredatorPreyGridSimulation.Config uniform(int entities) {
        int predators = Math.round(entities / 28f);
        return new PredatorPreyGridSimulation.Config(42L, 256f, 0, 0, 0.05f, entities - predators, predators, 150, 60, 20, 300, 1);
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
        for (int entities : sizes()) {
            try (var sim = new PredatorPreyGridSimulation(uniform(entities))) {
                var timer = new Timer();
                sim.setPhaseListener(timer);
                // Neighbours found and records tested per query, as the spike counted them: prey queries only, at the
                // radius the prey record declares, over the state after ticks 21, 40 and 60 (the spike's ticks 21 to 60),
                // through the index the tick uses. A query counts the entity itself and the predators in range, as
                // the spike's did.
                long queries = 0, found = 0, tested = 0;
                for (int t = 1; t <= TICKS; t++) {
                    sim.tick();
                    if (t == FIRST_AFTER_SPLIT || t == 40 || t == TICKS) {
                        for (var bubble : sim.grid().getAllBubbles()) {
                            var snap = BubbleSnapshot.of(bubble.getAllEntityRecords(), sim.snapshotCellSide());
                            for (var r : snap.records()) {
                                if (r.type() != EntityType.PREY) {
                                    continue;
                                }
                                List<EnhancedBubble.EntityRecord> into = new ArrayList<>();
                                tested += snap.within(r.position(), r.sensingRadius(), into);
                                found += into.size();
                                queries++;
                            }
                        }
                    }
                }
                // The condition measured: every cell split at tick 20, 48 leaves.
                assertEquals(6, sim.splitsSucceeded(), "entities " + entities + ": all six cells split");
                assertEquals(48, sim.grid().getBubbleCount(), "entities " + entities + ": 48 leaves after the split");

                double all = timer.meanMs(timer.whole, FIRST_AFTER_SPLIT, TICKS);
                double sense = timer.meanMs(timer.phase.get(Phase.SENSE), FIRST_AFTER_SPLIT, TICKS);
                double snapshot = timer.meanMs(timer.phase.get(Phase.SNAPSHOT), FIRST_AFTER_SPLIT, TICKS);
                double apply = timer.meanMs(timer.phase.get(Phase.APPLY), FIRST_AFTER_SPLIT, TICKS);
                double topology = timer.meanMs(timer.phase.get(Phase.TOPOLOGY), FIRST_AFTER_SPLIT, TICKS);
                double before = timer.meanMs(timer.whole, 1, 19);
                double beforeSense = timer.meanMs(timer.phase.get(Phase.SENSE), 1, 19);

                var spike = SPIKE.get(entities);
                report.append(String.format("N=%5d  ticks 21-60: tick %8.2f ms (spike on 953f8372: %s ms) = snapshot %6.2f (%4.1f%%) + sense %8.2f (%4.1f%%) "
                                            + "+ apply %7.2f (%4.1f%%) + topology %5.2f%n"
                                            + "         before the split, ticks 1-19 (6 cells): tick %8.2f ms, sense %8.2f ms%n"
                                            + "         per prey query, mean over the state after ticks 21, 40 and 60 (own leaf, declared radius, self and predators included): %.1f neighbours found (spike, prey queries, ticks 21-60: %s), %.1f records tested, %d queries%n",
                                            entities, all, spike == null ? "n/a" : String.valueOf(spike[0]), snapshot, 100 * snapshot / all,
                                            sense, 100 * sense / all, apply, 100 * apply / all, topology, before, beforeSense,
                                            (double) found / queries, spike == null ? "n/a" : String.valueOf(spike[1]),
                                            (double) tested / queries, queries));
            }
        }
        System.out.println(report);
    }
}
