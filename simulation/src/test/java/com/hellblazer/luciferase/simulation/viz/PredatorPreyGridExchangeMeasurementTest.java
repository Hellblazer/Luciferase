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

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * RDR-024 step 3c (Luciferase-rfxk9.8), the exchange cost (Performance Expectations; the assumption at RDR line 252 that the
 * exchange costs little next to sensing): the tick at 1,120, 5,000 and 10,000 entities with ghosts on and off, split into
 * all six phases, ADVERTISE and SEND included ({@link PredatorPreyGridTickMeasurementTest} stops at four), with the ghosts
 * each bubble holds and the copies sent per tick.
 * <p>
 * The condition is the one {@link PredatorPreyGridTickMeasurementTest} uses: world 256, the configuration of its
 * {@code uniform(entities)}, seed 42, all six cells split at tick 20 into 48 leaves, mean of ticks 21 to 60. The figures
 * are printed, not asserted; the test asserts the run reached the condition. Run one size and one mode per JVM for
 * a figure that is not warmed by the other: {@code -Dppgrid.sizes=5000 -Dppgrid.ghosts=on} (or {@code off}; both runs one
 * after the other when unset). {@code ppgrid.out} names a file to write the report to as well as standard output.
 * <p>
 * It also times what {@code receiveBatches} does per bubble per tick that is not the exchange: {@code bubble.getEntities()},
 * an O(n) copy of the bubble's ids, taken once for every bubble each tick with ghosts on. The same call is timed here, over
 * every bubble after ticks 21 to 60, as an upper bound of that share (the tick's own calls find a warmer cache).
 */
@Tag("performance")
@Timeout(value = 30, unit = TimeUnit.MINUTES)
class PredatorPreyGridExchangeMeasurementTest {

    private static final int TICKS = 60;
    private static final int FIRST = 21;

    /** Per-tick time of each phase, in nanoseconds. */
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

        double meanMs(long[] series) {
            long sum = 0;
            for (int t = FIRST; t <= TICKS; t++) {
                sum += series[t];
            }
            return sum / 1e6 / (TICKS - FIRST + 1);
        }

        double meanMs(Phase p) {
            return meanMs(phase.get(p));
        }
    }

    @Test
    void measureTheExchangeAt1120And5000And10000Entities() throws IOException {
        var report = new StringBuilder();
        var os = ManagementFactory.getOperatingSystemMXBean();
        report.append(String.format("%nExchange cost, world 256, uniform prey, seed 42, ticks 21-60 (RDR-024 step 3c, Luciferase-rfxk9.8)%n"
                                    + "host: %d processors, load average %.2f before the run%n", os.getAvailableProcessors(),
                                    os.getSystemLoadAverage()));
        for (var mode : modes()) {
            for (int entities : PredatorPreyGridTickMeasurementTest.sizes()) {
                measure(entities, mode, report);
            }
        }
        report.append(String.format("load average %.2f after the run%n", os.getSystemLoadAverage()));
        System.out.println(report);
        var out = System.getProperty("ppgrid.out");
        if (out != null) {
            Files.writeString(Path.of(out), report.toString());
        }
    }

    private static boolean[] modes() {
        return switch (System.getProperty("ppgrid.ghosts", "both")) {
            case "on" -> new boolean[] {true};
            case "off" -> new boolean[] {false};
            default -> new boolean[] {false, true};
        };
    }

    private static void measure(int entities, boolean ghosts, StringBuilder report) {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridTickMeasurementTest.uniform(entities))) {
            sim.setGhostsEnabled(ghosts);
            var timer = new Timer();
            sim.setPhaseListener(timer);
            long held = 0, sent = 0, bubbleTicks = 0, getEntitiesNanos = 0;
            int maxHeld = 0;
            for (int t = 1; t <= TICKS; t++) {
                sim.tick();
                if (t >= FIRST) {
                    for (var bubble : sim.grid().getAllBubbles()) {
                        held += sim.ghostsHeld(bubble.id());
                        sent += sim.ghostsSent(bubble.id());
                        maxHeld = Math.max(maxHeld, sim.ghostsHeld(bubble.id()));
                        bubbleTicks++;
                    }
                    long start = System.nanoTime();
                    for (var bubble : sim.grid().getAllBubbles()) {
                        bubble.getEntities();
                    }
                    getEntitiesNanos += System.nanoTime() - start;
                }
            }
            assertEquals(6, sim.splitsSucceeded(), "entities " + entities + ": all six cells split");
            assertEquals(48, sim.grid().getBubbleCount(), "entities " + entities + ": 48 leaves after the split");
            int ticks = TICKS - FIRST + 1;
            double all = timer.meanMs(timer.whole);
            report.append(String.format("N=%5d ghosts %-3s: tick %8.2f ms = snapshot %6.2f + advertise %6.2f + send %7.2f + sense %8.2f + apply %7.2f + topology %5.2f%n"
                                        + "                   ghosts held per bubble: mean %6.1f, max %d; copies sent per tick: %9.0f (%.2f per entity); "
                                        + "bubble.getEntities() over all bubbles: %.3f ms per tick (%.1f%% of the tick)%n",
                                        entities, ghosts ? "on" : "off", all, timer.meanMs(Phase.SNAPSHOT), timer.meanMs(Phase.ADVERTISE),
                                        timer.meanMs(Phase.SEND), timer.meanMs(Phase.SENSE), timer.meanMs(Phase.APPLY),
                                        timer.meanMs(Phase.TOPOLOGY), (double) held / bubbleTicks, maxHeld, (double) sent / ticks,
                                        (double) sent / ticks / entities, getEntitiesNanos / 1e6 / ticks,
                                        100.0 * getEntitiesNanos / 1e6 / ticks / all));
        }
    }
}
