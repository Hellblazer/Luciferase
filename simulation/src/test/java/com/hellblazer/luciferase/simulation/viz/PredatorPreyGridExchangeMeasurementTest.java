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
 * exchange costs little next to sensing): the tick with ghosts on or off, split into all six phases, ADVERTISE and SEND
 * included ({@link PredatorPreyGridTickMeasurementTest} stops at four), with the ghosts each bubble holds and the copies sent
 * per tick, before the split (ticks 1 to 19, six cells), on the tick after it (21) and after it (ticks 21 to 60, 48 leaves).
 * <p>
 * The condition is the one {@link PredatorPreyGridTickMeasurementTest} uses: the configuration of its {@code uniform(entities)}
 * (seed 42, all prey scattered, a split threshold of 150, so all six cells split at the check on tick 20), in a world of
 * {@code ppgrid.world} (256, the default, or 512; the RDR's copies per entity of 0.8 before a split and 2.6 after are for 512).
 * The figures are printed, not asserted; the test asserts the run reached the condition.
 * <p>
 * <b>One size and one mode per JVM.</b> With no property the test runs 1,120 entities with ghosts on. Select with
 * {@code -Dppgrid.sizes=5000 -Dppgrid.ghosts=on|off|both -Dppgrid.world=256|512}; several sizes or {@code both} run in one
 * JVM, and the later run is warmed by the earlier one. {@code ppgrid.out} names a file to write the report to as well as
 * standard output.
 * <p>
 * <b>The two modes do not do the same work.</b> With ghosts off an entity senses its own leaf only, so its sense phase is a
 * different workload from the ghosts-on one: a reviewer counted 18.2 neighbours per decision with ghosts off against 43.0 with
 * them at 1,120 entities, and 55.8 against 139.2 at 5,000, in the 256 world. The sense column is not a like-for-like cost of
 * the exchange; advertise and send are.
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
    private static final int LAST_BEFORE = 19;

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

        static double meanMs(long[] series, int from, int to) {
            long sum = 0;
            for (int t = from; t <= to; t++) {
                sum += series[t];
            }
            return sum / 1e6 / (to - from + 1);
        }

        double meanMs(Phase p, int from, int to) {
            return meanMs(phase.get(p), from, to);
        }
    }

    @Test
    void measureTheExchange() throws IOException {
        var report = new StringBuilder();
        var os = ManagementFactory.getOperatingSystemMXBean();
        float world = Float.parseFloat(System.getProperty("ppgrid.world", "256"));
        report.append(String.format("%nExchange cost, world %.0f, uniform prey, seed 42 (RDR-024 step 3c, Luciferase-rfxk9.8)%n"
                                    + "host: %d processors, load average %.2f before the run%n", world, os.getAvailableProcessors(),
                                    os.getSystemLoadAverage()));
        for (var mode : modes()) {
            for (int entities : sizes()) {
                measure(world, entities, mode, report);
            }
        }
        report.append(String.format("load average %.2f after the run%n", os.getSystemLoadAverage()));
        System.out.println(report);
        var out = System.getProperty("ppgrid.out");
        if (out != null) {
            Files.writeString(Path.of(out), report.toString());
        }
    }

    private static int[] sizes() {
        return java.util.Arrays.stream(System.getProperty("ppgrid.sizes", "1120").split(",")).map(String::trim)
                               .mapToInt(Integer::parseInt).toArray();
    }

    private static boolean[] modes() {
        return switch (System.getProperty("ppgrid.ghosts", "on")) {
            case "off" -> new boolean[] {false};
            case "both" -> new boolean[] {false, true};
            default -> new boolean[] {true};
        };
    }

    private static void measure(float world, int entities, boolean ghosts, StringBuilder report) {
        int predators = Math.round(entities / 28f);
        var config = new PredatorPreyGridSimulation.Config(42L, world, 1, 0, entities - predators, predators, 150, 60, 20, 300, 1, 400);
        try (var sim = new PredatorPreyGridSimulation(config)) {
            sim.setGhostsEnabled(ghosts);
            var timer = new Timer();
            sim.setPhaseListener(timer);
            long[] sent = new long[TICKS + 1], held = new long[TICKS + 1];
            int maxHeld = 0;
            long getEntitiesNanos = 0;
            for (int t = 1; t <= TICKS; t++) {
                sim.tick();
                for (var bubble : sim.grid().getAllBubbles()) {
                    held[t] += sim.ghostsHeld(bubble.id());
                    sent[t] += sim.ghostsSent(bubble.id());
                    if (t >= FIRST) {
                        maxHeld = Math.max(maxHeld, sim.ghostsHeld(bubble.id()));
                    }
                }
                if (t >= FIRST) {
                    long start = System.nanoTime();
                    for (var bubble : sim.grid().getAllBubbles()) {
                        bubble.getEntities();
                    }
                    getEntitiesNanos += System.nanoTime() - start;
                }
            }
            assertEquals(6, sim.splitsSucceeded(), "entities " + entities + ": all six cells split");
            assertEquals(48, sim.grid().getBubbleCount(), "entities " + entities + ": 48 leaves after the split");
            int after = TICKS - FIRST + 1;
            double all = Timer.meanMs(timer.whole, FIRST, TICKS);
            report.append(String.format("N=%5d ghosts %-3s, ticks %d-%d (48 leaves): tick %8.2f ms = snapshot %6.2f + advertise %6.2f + send %7.2f"
                                        + " + sense %8.2f + apply %7.2f + topology %5.2f%n", entities, ghosts ? "on" : "off", FIRST, TICKS,
                                        all, timer.meanMs(Phase.SNAPSHOT, FIRST, TICKS), timer.meanMs(Phase.ADVERTISE, FIRST, TICKS),
                                        timer.meanMs(Phase.SEND, FIRST, TICKS), timer.meanMs(Phase.SENSE, FIRST, TICKS),
                                        timer.meanMs(Phase.APPLY, FIRST, TICKS), timer.meanMs(Phase.TOPOLOGY, FIRST, TICKS)));
            report.append(String.format("                   before the split, ticks 1-%d (6 cells): tick %8.2f ms = snapshot %6.2f + advertise %6.2f + send %7.2f"
                                        + " + sense %8.2f + apply %7.2f%n", LAST_BEFORE, Timer.meanMs(timer.whole, 1, LAST_BEFORE),
                                        timer.meanMs(Phase.SNAPSHOT, 1, LAST_BEFORE), timer.meanMs(Phase.ADVERTISE, 1, LAST_BEFORE),
                                        timer.meanMs(Phase.SEND, 1, LAST_BEFORE), timer.meanMs(Phase.SENSE, 1, LAST_BEFORE),
                                        timer.meanMs(Phase.APPLY, 1, LAST_BEFORE)));
            report.append(String.format("                   tick %d, the tick after the split: %8.2f ms%n", FIRST, timer.whole[FIRST] / 1e6));
            report.append(String.format("                   copies sent per entity: before the split %.2f, tick %d %.2f, after %.2f; "
                                        + "ghosts held per bubble after the split: mean %.1f, max %d%n",
                                        (double) sum(sent, 1, LAST_BEFORE) / LAST_BEFORE / entities, FIRST, (double) sent[FIRST] / entities,
                                        (double) sum(sent, FIRST, TICKS) / after / entities,
                                        (double) sum(held, FIRST, TICKS) / after / 48, maxHeld));
            report.append(String.format("                   bubble.getEntities() over all bubbles: %.3f ms per tick (%.1f%% of the tick)%n",
                                        getEntitiesNanos / 1e6 / after, 100.0 * getEntitiesNanos / 1e6 / after / all));
        }
    }

    private static long sum(long[] series, int from, int to) {
        long total = 0;
        for (int t = from; t <= to; t++) {
            total += series[t];
        }
        return total;
    }
}
