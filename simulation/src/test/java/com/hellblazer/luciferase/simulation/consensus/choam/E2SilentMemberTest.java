/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, E2: decision times with one member of four silent and still in the view, for several Ethereal unit
 * timeouts, and the time to return to normal after Fireflies removes a member of five or seven. A measurement: it
 * asserts only that there was something to measure. The lines go to {@code target/choam-measurements/e2.txt}.
 * <p>
 * {@code -De2.runs} changes the number of runs and {@code -De2.unitTimeouts} the unit timeouts, in seconds, of the
 * silent member runs. Each line ends with the Ethereal epochs that one instance created twice and the units its timeout
 * check dropped.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@Tag("performance-long")
class E2SilentMemberTest {

    private static final Logger   log      = LoggerFactory.getLogger(E2SilentMemberTest.class);
    private static final Duration INTERVAL = Duration.ofMillis(100);
    private static final int      PAYLOAD  = 512;

    private final int runs = Integer.getInteger("e2.runs", 3);

    private final List<String> lines = new ArrayList<>();

    @Test
    void oneSilentMemberOfFour(@TempDir Path dir) throws Exception {
        for (var timeout : Arrays.stream(System.getProperty("e2.unitTimeouts", "1,2,5,10").split(","))
                                 .map(Integer::valueOf)
                                 .toList()) {
            var settings = ChoamSettings.standard().withUnitTimeout(Duration.ofSeconds(timeout));
            for (int run = 1; run <= runs; run++) {
                try (var ethereal = EtherealWatch.start();
                     var cluster = ChoamCluster.builder(dir.resolve(timeout + "-" + run)).settings(settings).start();
                     var load = new LoadDriver(cluster, () -> cluster.running().subList(0, 3), INTERVAL, PAYLOAD, 0)) {
                    var observers = cluster.nodes().subList(0, 3);
                    Thread.sleep(2_000);
                    var from = System.nanoTime();
                    Thread.sleep(5_000);
                    var silent = System.nanoTime();
                    cluster.node(3).choam().stop();
                    Thread.sleep(30_000);
                    var to = System.nanoTime();
                    load.stop();
                    cluster.awaitApplied(observers, load.submissions().keySet(), Duration.ofSeconds(30));
                    record("E2 silent unitTimeout=%ds run %d: before {%s} silent {%s} view sizes %s; %s".formatted(
                    timeout, run, load.figures(observers, from, silent), load.figures(observers, silent, to),
                    observers.stream().map(n -> ChoamCluster.members(n.view().getContext()).size()).toList(),
                    ethereal.counts()));
                }
            }
        }
        write("e2-silent.txt");
    }

    @Test
    void recoveryAfterAMemberIsRemoved(@TempDir Path dir) throws Exception {
        for (var members : new int[] { 5, 7 }) {
            for (var timeout : List.of(1, 5)) {
                var settings = ChoamSettings.standard().withUnitTimeout(Duration.ofSeconds(timeout));
                for (int run = 1; run <= runs; run++) {
                    removal(dir.resolve(members + "-" + timeout + "-" + run), members, settings, run);
                }
            }
        }
        write("e2-removal.txt");
    }

    /**
     * A3: a committee member of five or seven stops, under load, and the run goes on long enough for CHOAM to end an
     * epoch and reconfigure. What is decided in each 10 seconds after the stop, how long it took, how many
     * reconfigurations happened, and whether the last one still seats the member that stopped.
     */
    @Test
    void whatReturnsAfterTheNextReconfiguration(@TempDir Path dir) throws Exception {
        // -De2.members and -De2.shortEpochs narrow the run to one size or one epoch length
        var sizes = System.getProperty("e2.members") == null ? new int[] { 5, 7 }
                                                             : new int[] { Integer.getInteger("e2.members") };
        var epochs = System.getProperty("e2.shortEpochs") == null ? new boolean[] { false, true }
                                                                  : new boolean[] { Boolean.getBoolean(
                                                                  "e2.shortEpochs") };
        for (var members : sizes) {
            for (var shortEpochs : epochs) {
                var settings = shortEpochs ? ChoamSettings.standard().withEpochs(20, 2) : ChoamSettings.standard();
                for (int run = 1; run <= runs; run++) {
                    window(dir.resolve(members + "-" + shortEpochs + "-" + run), members, settings, shortEpochs, run);
                }
            }
        }
        write("e2-reconfiguration.txt");
    }

    private void window(Path dir, int members, ChoamSettings settings, boolean shortEpochs, int run) throws Exception {
        try (var ethereal = EtherealWatch.start();
             var choam = new LogWatch("com.hellblazer.delos.choam.CHOAM");
             var coordinator = new LogWatch("com.hellblazer.delos.choam.support.ReconfigurationCoordinator");
             var cluster = ChoamCluster.builder(dir).members(members).settings(settings).start()) {
            var victim = cluster.nodes()
                                .stream()
                                .filter(n -> n.choam().logState().contains("committee: Associate"))
                                .findFirst()
                                .orElseThrow();
            var observers = cluster.nodes().stream().filter(n -> n != victim).toList();
            try (var load = new LoadDriver(cluster, () -> observers, INTERVAL, PAYLOAD, 0)) {
                Thread.sleep(2_000);
                var from = System.nanoTime();
                Thread.sleep(10_000);
                var stopped = System.nanoTime();
                var before = coordinator.containing("Reconfigured to view").size();
                cluster.stop(victim.index());
                Thread.sleep(120_000);
                load.stop();
                cluster.awaitApplied(observers, load.submissions().keySet(), Duration.ofSeconds(30));
                var windows = new ArrayList<String>();
                for (int i = 0; i < 12; i++) {
                    var figures = load.figures(observers, stopped + Duration.ofSeconds(10L * i).toNanos(),
                                               stopped + Duration.ofSeconds(10L * i + 10).toNanos());
                    windows.add("%d/%d@%.0fms".formatted(figures.decided(), figures.submitted(), figures.median()));
                }
                var reconfigurations = coordinator.containing("Reconfigured to view");
                var after = reconfigurations.subList(before, reconfigurations.size());
                var seated = after.isEmpty() ? "no reconfiguration"
                                             : String.valueOf(after.getLast()
                                                                   .contains(victim.member().getId().toString()));
                record(("E2 reconfiguration assertions=" + getClass().desiredAssertionStatus()
                + " members=%d shortEpochs=%s run %d: before {%s} decided/submitted@median per "
                + "10 s after the stop %s; reconfiguration lines after the stop %d; the last still seats the stopped "
                + "member: %s; CHOAM lines on a view that is not BFT: %d; %s").formatted(members, shortEpochs, run,
                                                                                   load.figures(observers, from,
                                                                                                stopped), windows,
                                                                                   after.size(), seated,
                                                                                   choam.containing("not BFT").size(),
                                                                                   ethereal.counts()));
            }
        }
    }

    private void removal(Path dir, int members, ChoamSettings settings, int run) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).members(members).settings(settings).start()) {
            var victim = cluster.nodes()
                                .stream()
                                .filter(n -> n.choam().logState().contains("committee: Associate"))
                                .findFirst()
                                .orElseThrow();
            var observers = cluster.nodes().stream().filter(n -> n != victim).toList();
            try (var load = new LoadDriver(cluster, () -> observers, INTERVAL, PAYLOAD, 0)) {
                Thread.sleep(2_000);
                var from = System.nanoTime();
                Thread.sleep(5_000);
                var stopped = System.nanoTime();
                cluster.stop(victim.index());
                var removed = cluster.awaitViews(Duration.ofSeconds(60));
                var told = System.nanoTime();
                var usual = load.figures(observers, from, stopped);
                // normal again: five transactions in a row, each decided within three times the usual 95th percentile
                var limit = Duration.ofMillis((long) Math.max(1_000, 3 * usual.p95()));
                var normal = awaitNormal(cluster, observers.getFirst(), limit, Duration.ofSeconds(60));
                var back = System.nanoTime();
                load.stop();
                cluster.awaitApplied(observers, load.submissions().keySet(), Duration.ofSeconds(30));
                record(("E2 removal members=%d unitTimeout=%ds run %d: removed=%s after %d ms, normal=%s after %d ms "
                + "from the stop, before {%s} from the stop on {%s}").formatted(members,
                                                                                settings.unitTimeout().toSeconds(), run,
                                                                                removed,
                                                                                (told - stopped) / 1_000_000, normal,
                                                                                (back - stopped) / 1_000_000, usual,
                                                                                load.figures(observers, stopped, back)));
            }
            assertTrue(!lines.isEmpty());
        }
    }

    private boolean awaitNormal(ChoamCluster cluster, ChoamCluster.Node via, Duration limit, Duration within) {
        var deadline = System.nanoTime() + within.toNanos();
        var inARow = 0;
        var txn = 1L << 50;
        while (inARow < 5 && System.nanoTime() < deadline) {
            var id = txn++;
            via.submit(id, PAYLOAD, Duration.ofSeconds(60));
            inARow = Utils.waitForCondition((int) limit.toMillis(), 5, () -> via.ledger().contains(id)) ? inARow + 1 : 0;
        }
        return inARow >= 5;
    }

    /** What Ethereal logs about its two ways of losing a unit, while a cluster runs. */
    private record EtherealWatch(LogWatch epochs, LogWatch dropped) implements AutoCloseable {

        static EtherealWatch start() {
            return new EtherealWatch(LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", "new epoch created"),
                                     new LogWatch("com.hellblazer.delos.ethereal.Adder"));
        }

        /** A line names its epoch and its instance, so a line seen twice is one epoch created twice. */
        String counts() {
            var created = epochs.containing("new epoch created");
            return "epochs created %d, created twice by one instance %d, units dropped by the timeout check %d".formatted(
            created.size(), created.size() - created.stream().distinct().count(),
            dropped.containing("LIVENESS TIMEOUT").size());
        }

        @Override
        public void close() {
            epochs.close();
            dropped.close();
        }
    }

    private void record(String line) {
        lines.add(line);
        log.info(line);
    }

    private void write(String file) throws IOException {
        var out = Path.of("target", "choam-measurements");
        Files.createDirectories(out);
        Files.write(out.resolve(file), lines);
        assertTrue(!lines.isEmpty(), "nothing was measured");
    }
}
