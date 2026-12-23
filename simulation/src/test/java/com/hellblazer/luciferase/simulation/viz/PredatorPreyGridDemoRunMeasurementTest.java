/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Phase;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The demo's figures (Luciferase-rfxk9): the demo as it runs, for a fixed wall time, and the count of its splits and
 * collapses. The first is the pacing of its ticker thread
 * ({@link TickPacer}), its frames and status built on that thread, and one websocket client on the entity stream. The
 * figures are printed, not asserted; the assertions are only that the run happened.
 * <p>
 * Properties: {@code ppgrid.seconds} (60), {@code predatorprey.speed} (the demo's default), {@code ppgrid.client}
 * (true), {@code ppgrid.jfr} (false: with it, the run is sampled by Flight Recorder and the methods on the tick
 * thread's stacks are listed by the share of samples they appear in), {@code ppgrid.out} (a file for the report), and
 * the demo's own {@code ppgrid.*} configuration properties. The two runs are:
 *
 * <pre>
 * ./mvnw test -pl simulation -am -Dtest='PredatorPreyGridDemoRunMeasurementTest#measureTheRunningDemo' \
 *     -Dtest.excluded.groups=performance-long -Dsurefire.failIfNoSpecifiedTests=false \
 *     -Dppgrid.seconds=600 -Dpredatorprey.speed=2
 * ./mvnw test -pl simulation -am -Dtest='PredatorPreyGridDemoRunMeasurementTest#measureSplitsAndCollapses' \
 *     -Dtest.excluded.groups=performance-long -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 */
@Tag("performance")
@Timeout(value = 60, unit = TimeUnit.MINUTES)
class PredatorPreyGridDemoRunMeasurementTest {

    /** The nine phases, then what is left of the tick: the tick hook, which builds the frame and the status. */
    private static final int HOOK = Phase.values().length, WHOLE = HOOK + 1;

    /** One row of nanoseconds per tick: each phase, the hook and the whole. */
    private static final class Timer implements PredatorPreyGridSimulation.PhaseListener {
        final  List<long[]> ticks     = new ArrayList<>();
        private final long[] startedAt = new long[Phase.values().length];
        private long[] row = new long[WHOLE + 1];

        @Override
        public void started(Phase p) {
            startedAt[p.ordinal()] = System.nanoTime();
        }

        @Override
        public void finished(Phase p) {
            row[p.ordinal()] = System.nanoTime() - startedAt[p.ordinal()];
        }

        void tickTook(long nanos) {
            long phases = 0;
            for (int i = 0; i < HOOK; i++) {
                phases += row[i];
            }
            row[HOOK] = nanos - phases;
            row[WHOLE] = nanos;
            ticks.add(row);
            row = new long[WHOLE + 1];
        }
    }

    /** The entity stream's client: counts frames and their size and keeps none. */
    private static final class Counting implements WebSocket.Listener {
        final AtomicLong frames = new AtomicLong(), chars = new AtomicLong();

        @Override
        public void onOpen(WebSocket ws) {
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            chars.addAndGet(data.length());
            if (last) {
                frames.incrementAndGet();
            }
            ws.request(1);
            return null;
        }
    }

    @Test
    void measureTheRunningDemo() throws Exception {
        var properties = new HashMap<String, String>();
        for (var name : System.getProperties().stringPropertyNames()) {
            if (name.startsWith("predatorprey.") || PredatorPreyGridDemo.PROPERTIES.contains(name)) {
                properties.put(name, System.getProperty(name));
            }
        }
        double speed = PredatorPreyGridDemo.speedFrom(properties);
        var config = PredatorPreyGridDemo.configFrom(properties);
        long seconds = Long.getLong("ppgrid.seconds", 60L);
        boolean client = Boolean.parseBoolean(System.getProperty("ppgrid.client", "true"));
        var os = ManagementFactory.getOperatingSystemMXBean();
        var out = new StringBuilder();
        out.append(String.format(Locale.ROOT, "%ndemo run: speed %s, %d s wall, websocket client %s, %d processors, load %.2f before%n%s%n",
                                 speed, seconds, client, os.getAvailableProcessors(), os.getSystemLoadAverage(), config));

        var timer = new Timer();
        var counting = new Counting();
        var clock = Clock.system();
        var leaves = new ArrayList<int[]>();   // {second of the run, leaves, prey, hunters}
        Recording recording = null;
        double elapsed;
        boolean behind;
        double reached;
        long givenUp;
        try (var simulation = new PredatorPreyGridSimulation(config)) {
            var server = new MultiBubbleVisualizationServer(0);
            var pacer = new TickPacer(PredatorPreyGridDemo.tickPeriodNanos(speed),
                                      PredatorPreyGridSimulation.TICK_MS * 1_000_000L);
            PredatorPreyGridDemo.wire(simulation, server, PredatorPreyGridDemo.frameStride(speed),
                                      () -> PredatorPreyGridDemo.playback(pacer));
            server.start();
            WebSocket socket = null;
            try {
                if (client) {
                    socket = HttpClient.newHttpClient()
                                       .newWebSocketBuilder()
                                       .buildAsync(URI.create("ws://localhost:" + server.port() + "/ws/entities"), counting)
                                       .get(10, TimeUnit.SECONDS);
                }
                simulation.setPhaseListener(timer);
                if (Boolean.getBoolean("ppgrid.jfr")) {
                    recording = new Recording(Configuration.getConfiguration("profile"));
                    recording.start();
                }
                leaves.add(new int[] { 0, simulation.grid().getBubbleCount(), simulation.preyCount(), simulation.hunterCount() });
                long start = clock.nanoTime();
                long end = start + TimeUnit.SECONDS.toNanos(seconds);
                long now;
                while ((now = clock.nanoTime()) < end) {
                    long wait = pacer.waitNanos(now);
                    if (wait > 0) {
                        LockSupport.parkNanos(wait);
                        continue;
                    }
                    long t0 = System.nanoTime();
                    simulation.tick();
                    timer.tickTook(System.nanoTime() - t0);
                    pacer.ticked(clock.nanoTime());
                    leaves.add(new int[] { (int) ((now - start) / 1_000_000_000L), simulation.grid().getBubbleCount(),
                                           simulation.preyCount(), simulation.hunterCount() });
                }
                elapsed = (clock.nanoTime() - start) / 1e9;
                behind = pacer.behind();
                reached = pacer.reachedSpeed();
                givenUp = pacer.periodsGivenUp();
            } finally {
                if (socket != null) {
                    socket.abort();
                }
                server.stop();
            }
        }
        report(out, timer.ticks, speed, elapsed);
        out.append(String.format(Locale.ROOT, "pacer: reached speed %.2f, behind %s, tick periods given up %d%n", reached, behind, givenUp));
        int peak = leaves.stream().mapToInt(l -> l[1]).max().orElse(0);
        var last = leaves.getLast();
        out.append(String.format(Locale.ROOT, "leaves: %d at start, %d peak, %d at end; prey %d -> %d, hunters %d -> %d%n",
                                 leaves.getFirst()[1], peak, last[1], leaves.getFirst()[2], last[2], leaves.getFirst()[3], last[3]));
        if (client) {
            out.append(String.format(Locale.ROOT, "entity frames received: %d, %.1f a second, mean %.0f KB, %.2f MB/s%n",
                                     counting.frames.get(), counting.frames.get() / elapsed,
                                     counting.chars.get() / 1024.0 / Math.max(1, counting.frames.get()),
                                     counting.chars.get() / 1e6 / elapsed));
        }
        out.append(String.format(Locale.ROOT, "load %.2f after%n", os.getSystemLoadAverage()));
        if (recording != null) {
            profile(out, recording);
        }
        System.out.println(out);
        var file = System.getProperty("ppgrid.out");
        if (file != null) {
            Files.writeString(Path.of(file), out.toString());
        }
        assertTrue(!timer.ticks.isEmpty(), "no tick ran");
    }

    /**
     * The splits and collapses the demo makes, per seed and summed, at ticks 2,400 and 4,800 and at its last tick
     * ({@code ppgrid.ticks}, 12,000), for seeds 42, 1, 2 and 3 side by side. They are counts of ticks, not of time, so
     * they are the same on any machine.
     */
    @Test
    void measureSplitsAndCollapses() throws Exception {
        int ticks = Integer.getInteger("ppgrid.ticks", 12_000);
        int[] marks = { 2_400, 4_800, ticks };
        long[] seeds = { 42L, 1L, 2L, 3L };
        var d = PredatorPreyGridSimulation.Config.defaults();
        var counts = new int[seeds.length][marks.length][2];
        try (var pool = Executors.newFixedThreadPool(seeds.length)) {
            var futures = new ArrayList<Future<?>>();
            for (int s = 0; s < seeds.length; s++) {
                var mine = counts[s];
                var config = new PredatorPreyGridSimulation.Config(seeds[s], d.worldSize(), d.groupCount(), d.preyPerGroup(),
                                                                   d.groupSpread(), d.scatteredPrey(), d.predators(),
                                                                   d.splitThreshold(), d.collapseThreshold(),
                                                                   d.topologyCheckInterval(), d.minAgeTicks(),
                                                                   d.maxRefinementLevels(), d.ecology());
                futures.add(pool.submit(() -> {
                    try (var sim = new PredatorPreyGridSimulation(config)) {
                        for (int t = 1; t <= ticks; t++) {
                            sim.tick();
                            for (int m = 0; m < marks.length; m++) {
                                if (t == marks[m]) {
                                    mine[m][0] = sim.splitsSucceeded();
                                    mine[m][1] = sim.collapsesSucceeded();
                                }
                            }
                        }
                        assertEquals(0, sim.splitsFailed() + sim.collapsesFailed(), "failed topology");
                    }
                    return null;
                }));
            }
            for (var future : futures) {
                future.get();
            }
        }
        var out = new StringBuilder("\nsplits/collapses, cumulative, at ticks " + Arrays.toString(marks) + "\n");
        var sums = new int[marks.length][2];
        for (int s = 0; s < seeds.length; s++) {
            out.append("  seed ").append(seeds[s]).append(':');
            for (int m = 0; m < marks.length; m++) {
                out.append(' ').append(counts[s][m][0]).append('/').append(counts[s][m][1]);
                sums[m][0] += counts[s][m][0];
                sums[m][1] += counts[s][m][1];
            }
            out.append('\n');
        }
        out.append("  sum:");
        for (var sum : sums) {
            out.append(' ').append(sum[0]).append('/').append(sum[1]);
        }
        out.append(String.format(Locale.ROOT, "%n  after tick 4800: %d/%d%n", sums[2][0] - sums[1][0], sums[2][1] - sums[1][1]));
        System.out.println(out);
        var file = System.getProperty("ppgrid.out");
        if (file != null) {
            Files.writeString(Path.of(file), out.toString());
        }
        assertTrue(sums[marks.length - 1][0] > 0, "no split ran");
    }

    private static void report(StringBuilder out, List<long[]> ticks, double speed, double elapsed) {
        int n = ticks.size();
        var whole = ticks.stream().mapToLong(row -> row[WHOLE]).sorted().toArray();
        double budget = PredatorPreyGridSimulation.TICK_MS / speed;
        long over = Arrays.stream(whole).filter(t -> t > budget * 1e6).count();
        long over50 = Arrays.stream(whole).filter(t -> t > 50e6).count();
        out.append(String.format(Locale.ROOT, "ticks: %d in %.1f s = %.2f a second (%.1f asked for)%n", n, elapsed, n / elapsed,
                                 speed * 1000 / PredatorPreyGridSimulation.TICK_MS));
        out.append(String.format(Locale.ROOT, "tick ms: mean %.2f, p50 %.2f, p99 %.2f, max %.2f; over its %.1f ms period %d, over 50 ms %d%n",
                                 Arrays.stream(whole).average().orElse(0) / 1e6, whole[n / 2] / 1e6,
                                 whole[(int) (n * 0.99)] / 1e6, whole[n - 1] / 1e6, budget, over, over50));
        var total = new long[WHOLE + 1];
        var max = new long[WHOLE + 1];
        for (var row : ticks) {
            for (int i = 0; i <= WHOLE; i++) {
                total[i] += row[i];
                max[i] = Math.max(max[i], row[i]);
            }
        }
        long phases = total[WHOLE] - total[HOOK];
        out.append("by phase: mean ms, max ms, share of the phases, share of the tick\n");
        for (int i = 0; i <= HOOK; i++) {
            var name = i == HOOK ? "frame+status" : Phase.values()[i].name().toLowerCase(Locale.ROOT);
            out.append(String.format(Locale.ROOT, "  %-12s %6.2f %7.2f %6s %5.1f%%%n", name, total[i] / 1e6 / n, max[i] / 1e6,
                                     i == HOOK ? "-" : String.format(Locale.ROOT, "%.1f%%", 100.0 * total[i] / phases),
                                     100.0 * total[i] / total[WHOLE]));
        }
        out.append("sense share of the phases, and mean tick ms, by minute of ticks:\n");
        int perMinute = (int) Math.round(speed * 60_000 / PredatorPreyGridSimulation.TICK_MS);
        for (int from = 0, minute = 1; from < n; from += perMinute, minute++) {
            long sense = 0, all = 0, tick = 0;
            int to = Math.min(n, from + perMinute);
            for (var row : ticks.subList(from, to)) {
                sense += row[Phase.SENSE.ordinal()];
                all += row[WHOLE] - row[HOOK];
                tick += row[WHOLE];
            }
            out.append(String.format(Locale.ROOT, "  %2d: %5.1f%%  %.2f%n", minute, 100.0 * sense / all, tick / 1e6 / (to - from)));
        }
    }

    /** The methods on this thread's sampled stacks inside a tick: the share of samples each appears in, and tops. */
    private static void profile(StringBuilder out, Recording recording) throws Exception {
        recording.stop();
        var dump = Files.createTempFile("demo-run", ".jfr");
        recording.dump(dump);
        recording.close();
        long thread = Thread.currentThread().threadId();
        var inclusive = new HashMap<String, Integer>();
        var self = new HashMap<String, Integer>();
        int samples = 0;
        try (var file = new RecordingFile(dump)) {
            while (file.hasMoreEvents()) {
                RecordedEvent event = file.readEvent();
                if (!event.getEventType().getName().equals("jdk.ExecutionSample") || event.getStackTrace() == null
                || event.getThread("sampledThread") == null || event.getThread("sampledThread").getJavaThreadId() != thread) {
                    continue;
                }
                var seen = new HashSet<String>();
                var frames = event.getStackTrace().getFrames();
                for (var frame : frames) {
                    var type = frame.getMethod().getType().getName();
                    seen.add(type.substring(type.lastIndexOf('.') + 1) + "." + frame.getMethod().getName());
                }
                if (!seen.contains("PredatorPreyGridSimulation.tick")) {
                    continue;
                }
                samples++;
                seen.forEach(m -> inclusive.merge(m, 1, Integer::sum));
                var top = frames.getFirst();
                var type = top.getMethod().getType().getName();
                self.merge(type.substring(type.lastIndexOf('.') + 1) + "." + top.getMethod().getName() + ":" + top.getLineNumber(),
                           1, Integer::sum);
            }
        }
        Files.delete(dump);
        out.append("Flight Recorder: ").append(samples).append(" samples of the tick\nin the stack, % of samples\n");
        top(out, inclusive, samples, 45);
        out.append("top frame, % of samples\n");
        top(out, self, samples, 45);
    }

    private static void top(StringBuilder out, Map<String, Integer> counts, int samples, int limit) {
        counts.entrySet()
              .stream()
              .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
              .limit(limit)
              .forEach(e -> out.append(String.format(Locale.ROOT, "  %5.1f  %s%n", 100.0 * e.getValue() / samples, e.getKey())));
    }
}
