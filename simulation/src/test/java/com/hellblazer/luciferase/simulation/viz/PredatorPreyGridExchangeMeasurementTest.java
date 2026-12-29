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
        final long[] whole;
        private final long[] startedAt = new long[Phase.values().length];
        private long tickStart;
        int tick;

        Timer() {
            this(TICKS);
        }

        Timer(int ticks) {
            whole = new long[ticks + 1];
            for (var p : Phase.values()) {
                phase.put(p, new long[ticks + 1]);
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
        return sizes("1120");
    }

    private static int[] sizes(String fallback) {
        return java.util.Arrays.stream(System.getProperty("ppgrid.sizes", fallback).split(",")).map(String::trim)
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
        var config = new PredatorPreyGridSimulation.Config(42L, world, 0, 0, 0.05f, entities - predators, predators, 150, 60, 20, 300, 1);
        try (var sim = new PredatorPreyGridSimulation(config)) {
            sim.setSensing(ghosts ? PredatorPreyGridSimulation.Sensing.EXCHANGED
                                  : PredatorPreyGridSimulation.Sensing.OWN_BUBBLE);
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

    /**
     * RDR-024 step 6b (Luciferase-rfxk9.12): the demo's own spawn configuration, which the uniform runs above are not. The
     * configuration is {@link PredatorPreyGridDemo#configFrom} of the {@code ppgrid.*} properties given to this JVM (the demo's
     * defaults for any not given), with {@code ppgrid.prey} and {@code ppgrid.predators} taken from each of
     * {@code ppgrid.sizes} (a total of entities, one predator in 28 as above) when {@code ppgrid.prey} is not given. So
     * {@code -Dppgrid.world=1024 -Dppgrid.sizes=3000 -Dppgrid.ghosts=on} measures the demo at a world of 1024 with 3,000 entities, its
     * groups and its thresholds; {@code -Dppgrid.groups}, {@code -Dppgrid.spread}, {@code -Dppgrid.groupShare}, {@code -Dppgrid.split}
     * and {@code -Dppgrid.collapse} change them. {@code ppgrid.sizes} defaults to 2000, the demo's own total. {@code ppgrid.ticks} (default 60) is the length of the run.
     * <p>
     * Per run it prints: the mean tick over ticks 21 to 60 (the window of the uniform runs) and over the whole run, the worst tick
     * of the run and which tick it was, the first split and first collapse, the splits and collapses and leaves at the end, and the
     * worst tick right after a split (the split's own tick, the next, and the worst of the five after it). Where no split fell in the run the
     * post-split figures say so. The figures are printed, not asserted; the one assertion is that a run at the demo's own size
     * (the default {@code ppgrid.sizes}) with no {@code ppgrid.*} override measures exactly {@code Config.defaults()}. The time is that of
     * {@code sim.tick()} alone: the demo's frame and status build, on the tick thread after it, add 0.4 to 1 ms.
     * <p>
     * Run it one at a time and on a machine doing nothing else: the load average before and after is in the report.
     */
    @Test
    void measureTheDemoConfiguration() throws IOException {
        var report = new StringBuilder();
        var os = ManagementFactory.getOperatingSystemMXBean();
        report.append(String.format("%nDemo configuration, seed per ppgrid.seed (RDR-024 step 6b, Luciferase-rfxk9.12)%n"
                                    + "host: %d processors, load average %.2f before the run%n", os.getAvailableProcessors(),
                                    os.getSystemLoadAverage()));
        for (var mode : modes()) {
            for (int entities : sizes("2000")) {
                measureDemo(entities, mode, report);
            }
        }
        report.append(String.format("load average %.2f after the run%n", os.getSystemLoadAverage()));
        System.out.println(report);
        var out = System.getProperty("ppgrid.out");
        if (out != null) {
            Files.writeString(Path.of(out), report.toString());
        }
    }

    private static void measureDemo(int entities, boolean ghosts, StringBuilder report) {
        var properties = new java.util.HashMap<String, String>();
        for (var name : System.getProperties().stringPropertyNames()) {
            if (name.startsWith("ppgrid.") && PredatorPreyGridDemo.PROPERTIES.contains(name)) {
                properties.put(name, System.getProperty(name));
            }
        }
        boolean noOverrides = properties.isEmpty();
        var defaults = PredatorPreyGridSimulation.Config.defaults();
        int demoEntities = defaults.groupCount() * defaults.preyPerGroup() + defaults.scatteredPrey() + defaults.predators();
        // As many hunters in the whole as the demo has, at any size.
        int predators = properties.containsKey("ppgrid.predators") ? Integer.parseInt(properties.get("ppgrid.predators"))
                                                                   : Math.round(entities * (float) defaults.predators()
                                                                                / demoEntities);
        properties.putIfAbsent("ppgrid.predators", Integer.toString(predators));
        properties.putIfAbsent("ppgrid.prey", Integer.toString(entities - predators));
        int ticks = Integer.getInteger("ppgrid.ticks", TICKS);
        var config = PredatorPreyGridDemo.configFrom(properties);
        if (noOverrides && entities == demoEntities) {
            // A run at the demo's own size, with nothing overridden, is the demo's configuration and no other.
            assertEquals(defaults, config, "the measured configuration drifted from Config.defaults()");
        }
        try (var sim = new PredatorPreyGridSimulation(config)) {
            sim.setSensing(ghosts ? PredatorPreyGridSimulation.Sensing.EXCHANGED
                                  : PredatorPreyGridSimulation.Sensing.OWN_BUBBLE);
            var timer = new Timer(ticks);
            sim.setPhaseListener(timer);
            var splitTicks = new java.util.ArrayList<Integer>();
            var collapseTicks = new java.util.ArrayList<Integer>();
            sim.addTopologyListener(e -> {
                if (e instanceof com.hellblazer.luciferase.simulation.topology.events.SplitEvent s && s.success()) {
                    splitTicks.add((int) sim.currentTick());
                } else if (e instanceof com.hellblazer.luciferase.simulation.topology.events.CollapseEvent c && c.success()) {
                    collapseTicks.add((int) sim.currentTick());
                }
            });
            long[] sent = new long[ticks + 1];
            var leavesEvery100 = new StringBuilder();
            int minLeaves = sim.grid().getBubbleCount(), maxLeaves = minLeaves;
            int total = sim.probe().accountantTotal();
            for (int t = 1; t <= ticks; t++) {
                sim.tick();
                minLeaves = Math.min(minLeaves, sim.grid().getBubbleCount());
                maxLeaves = Math.max(maxLeaves, sim.grid().getBubbleCount());
                if (t % 100 == 0) {
                    leavesEvery100.append(' ').append(sim.grid().getBubbleCount());
                }
                for (var bubble : sim.grid().getAllBubbles()) {
                    sent[t] += sim.ghostsSent(bubble.id());
                }
            }
            int to = Math.min(ticks, TICKS);
            int worstTick = FIRST;
            for (int t = FIRST; t <= ticks; t++) {
                if (timer.whole[t] > timer.whole[worstTick]) {
                    worstTick = t;
                }
            }
            report.append(String.format("%nN=%5d (prey %d in %d groups of %d + %d scattered, %d predators) world %.0f ghosts %-3s, split %d collapse %d, %d ticks%n",
                                        total, config.groupCount() * config.preyPerGroup() + config.scatteredPrey(), config.groupCount(),
                                        config.preyPerGroup(), config.scatteredPrey(), config.predators(), config.worldSize(),
                                        ghosts ? "on" : "off", config.splitThreshold(), config.collapseThreshold(), ticks));
            report.append(String.format("   ticks %d-%d mean %.2f ms; ticks %d-%d mean %.2f ms; ticks 1-%d mean %.2f ms%n", FIRST, to,
                                        Timer.meanMs(timer.whole, FIRST, to), FIRST, ticks, Timer.meanMs(timer.whole, FIRST, ticks), ticks,
                                        Timer.meanMs(timer.whole, 1, ticks)));
            report.append(String.format("   worst tick from %d on: %.2f ms at tick %d%n", FIRST, timer.whole[worstTick] / 1e6, worstTick));
            report.append(String.format("   first split %s, first collapse %s; %d splits, %d collapses, %d leaves at the end%n",
                                        splitTicks.isEmpty() ? "none" : "tick " + splitTicks.get(0),
                                        collapseTicks.isEmpty() ? "none" : "tick " + collapseTicks.get(0), splitTicks.size(),
                                        collapseTicks.size(), sim.grid().getBubbleCount()));
            double worstSplit = -1, worstNext = -1, worstFive = -1;
            int at = -1;
            for (int k : splitTicks) {
                if (k + 1 > ticks) {
                    continue;
                }
                worstSplit = Math.max(worstSplit, timer.whole[k] / 1e6);
                if (timer.whole[k + 1] / 1e6 > worstNext) {
                    worstNext = timer.whole[k + 1] / 1e6;
                    at = k;
                }
                for (int t = k + 1; t <= Math.min(ticks, k + 5); t++) {
                    worstFive = Math.max(worstFive, timer.whole[t] / 1e6);
                }
            }
            if (at < 0) {
                report.append("   no split with a tick after it in this run: no post-split figure%n".formatted());
            } else {
                report.append(String.format("   post-split: the split's own tick worst %.2f ms; the tick right after worst %.2f ms (split at tick %d);"
                                            + " worst of the five after a split %.2f ms%n", worstSplit, worstNext, at, worstFive));
            }
            report.append(String.format("   leaves: min %d, max %d; at every 100th tick:%s%n", minLeaves, maxLeaves, leavesEvery100));
            var meansEvery100 = new StringBuilder();
            for (int from = 1; from + 99 <= ticks; from += 100) {
                meansEvery100.append(String.format(" %.1f", Timer.meanMs(timer.whole, from, from + 99)));
            }
            report.append(String.format("   mean tick ms for each 100 ticks:%s%n", meansEvery100));
            var perSplit = new StringBuilder();
            for (int k : splitTicks) {
                perSplit.append(String.format(" [tick %d: %.1f, next %s]", k, timer.whole[k] / 1e6,
                                              k + 1 <= ticks ? String.format("%.1f", timer.whole[k + 1] / 1e6) : "-"));
            }
            report.append(String.format("   each split: the split's own tick ms, and the next:%s%n", perSplit));
            report.append(String.format("   copies sent per entity per tick over ticks %d-%d: %.2f%n", FIRST, ticks,
                                        (double) sum(sent, FIRST, ticks) / (ticks - FIRST + 1) / total));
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
