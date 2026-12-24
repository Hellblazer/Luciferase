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
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, E2: decision times with one member of four silent and still in the view, for several Ethereal unit
 * timeouts, and the time to return to normal after Fireflies removes a member of five or seven. A measurement: it
 * asserts only that there was something to measure. The lines go to {@code target/choam-measurements/e2.txt}.
 * <p>
 * {@code -De2.runs} changes the number of runs.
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
        for (var timeout : List.of(1, 2, 5, 10)) {
            var settings = ChoamSettings.standard().withUnitTimeout(Duration.ofSeconds(timeout));
            for (int run = 1; run <= runs; run++) {
                try (var cluster = ChoamCluster.builder(dir.resolve(timeout + "-" + run)).settings(settings).start();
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
                    record("E2 silent unitTimeout=%ds run %d: before {%s} silent {%s} view sizes %s".formatted(
                    timeout, run, load.figures(observers, from, silent), load.figures(observers, silent, to),
                    observers.stream().map(n -> ChoamCluster.members(n.view().getContext()).size()).toList()));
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
