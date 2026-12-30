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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, E1: the time from submission until the last node has applied, for several settings, four and seven
 * members, over the in-process routers and over loopback gRPC. A measurement: it asserts only that there was something
 * to measure. The rows go to {@code target/choam-measurements/e1.csv}.
 * <p>
 * {@code -De1.runs}, {@code -De1.seconds} and {@code -De1.intervalMillis} change the number of runs, the measured
 * window and the time between two submissions of one node; {@code -De1.settings} names the settings the loss
 * classification runs, separated by commas.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@Tag("performance-long")
class E1DecisionTimeTest {

    private static final Logger log     = LoggerFactory.getLogger(E1DecisionTimeTest.class);
    private static final int    PAYLOAD = 4096;

    private final int      runs     = Integer.getInteger("e1.runs", 3);
    private final Duration window   = Duration.ofSeconds(Integer.getInteger("e1.seconds", 10));
    private final Duration interval = Duration.ofMillis(Integer.getInteger("e1.intervalMillis", 100));

    private static LinkedHashMap<String, ChoamSettings> settings() {
        var base = ChoamSettings.standard();
        var settings = new LinkedHashMap<String, ChoamSettings>();
        settings.put("testchoam g10 b50", base.withGossip(Duration.ofMillis(10)).withBatch(Duration.ofMillis(50)));
        settings.put("g5 b15", base);
        settings.put("g5 b5", base.withBatch(Duration.ofMillis(5)));
        settings.put("g2 b2", base.withGossip(Duration.ofMillis(2)).withBatch(Duration.ofMillis(2)));
        settings.put("g20 b5", base.withGossip(Duration.ofMillis(20)).withBatch(Duration.ofMillis(5)));
        settings.put("g5 b5 epoch11", base.withBatch(Duration.ofMillis(5)).withEpochs(11, 12));
        settings.put("g5 b5 epoch100", base.withBatch(Duration.ofMillis(5)).withEpochs(100, 4));
        settings.put("g5 b5 unit1s", base.withBatch(Duration.ofMillis(5)).withUnitTimeout(Duration.ofSeconds(1)));
        return settings;
    }

    @Test
    void decisionTimes(@WorkDirectory Path dir) throws Exception {
        var out = Path.of("target", "choam-measurements");
        Files.createDirectories(out);
        try (var csv = new PrintWriter(Files.newBufferedWriter(out.resolve("e1.csv")), true)) {
            csv.println("members,transport,settings,run,submitted,decided,median_ms,p95_ms,longest_ms");
            var summary = new ArrayList<String>();
            for (var members : new int[] { 4, 7 }) {
                for (var transport : List.of("in-process", "grpc")) {
                    for (var setting : settings().entrySet()) {
                        var medians = new ArrayList<Double>();
                        var p95s = new ArrayList<Double>();
                        var longest = new ArrayList<Double>();
                        var submitted = 0;
                        var decided = 0;
                        for (int run = 1; run <= runs; run++) {
                            var figures = measure(dir.resolve("%d-%s-%s-%d".formatted(members, transport,
                                                                                      setting.getKey().replace(' ', '_'),
                                                                                      run)), members,
                                                  transport.equals("grpc"), setting.getValue(), csv);
                            if (figures == null) {
                                continue;
                            }
                            csv.printf("%d,%s,%s,%d,%d,%d,%.0f,%.0f,%.0f%n", members, transport, setting.getKey(), run,
                                       figures.submitted(), figures.decided(), figures.median(), figures.p95(),
                                       figures.longest());
                            log.info("E1 {} members {} {} run {}: {}", members, transport, setting.getKey(), run,
                                     figures);
                            submitted += figures.submitted();
                            decided += figures.decided();
                            if (figures.decided() > 0) {
                                medians.add(figures.median());
                                p95s.add(figures.p95());
                                longest.add(figures.longest());
                            }
                        }
                        summary.add(
                        "E1-SUMMARY %d members | %s | %s | runs=%d median of run medians=%s worst run median=%s median p95=%s longest=%s | decided %d of %d".formatted(
                        members, transport, setting.getKey(), medians.size(), ms(middle(medians)), ms(worst(medians)),
                        ms(middle(p95s)), ms(worst(longest)), decided, submitted));
                    }
                }
            }
            assertTrue(summary.stream().anyMatch(line -> !line.contains("decided 0 of")), "nothing was decided");
            summary.forEach(log::info);
            Files.write(out.resolve("e1-summary.txt"), summary);
        }
    }

    /**
     * What becomes of the submissions E1 does not count as decided: what the client was told, whether the transaction was
     * applied after all, whether any was applied twice, and whether submitting it again gets it applied. The harness
     * submits with {@code Session.submit(Message, Duration)}, which has one transaction under way at a time, signed anew
     * for the next view if its own ends without it, and executed once at most.
     */
    @Test
    void whatBecomesOfTheUndecided(@WorkDirectory Path dir) throws Exception {
        var out = Path.of("target", "choam-measurements");
        Files.createDirectories(out);
        var lines = new ArrayList<String>();
        for (var members : new int[] { 4, 7 }) {
            for (var transport : List.of("in-process", "grpc")) {
                for (var name : System.getProperty("e1.settings", "g2 b2,g5 b5").split(",")) {
                    for (int run = 1; run <= runs; run++) {
                        var line = undecided(dir.resolve("%d-%s-%s-%d".formatted(members, transport,
                                                                                 name.replace(' ', '_'), run)),
                                             members, transport.equals("grpc"), settings().get(name));
                        lines.add("E1-LOSS %d members | %s | %s | run %d | %s".formatted(members, transport, name, run,
                                                                                      line));
                        log.info(lines.getLast());
                        Files.write(out.resolve("e1-undecided.txt"), lines);
                    }
                }
            }
        }
        assertTrue(!lines.isEmpty(), "nothing was measured");
    }

    private String undecided(Path dir, int members, boolean grpc, ChoamSettings settings)
    throws IOException, InterruptedException {
        Files.createDirectories(dir);
        var builder = ChoamCluster.builder(dir).members(members).settings(settings).inMemoryBlockStores();
        if (grpc) {
            builder.routers(new LoopbackGrpcRouters());
        }
        try (var cluster = builder.build()) {
            cluster.startViews();
            cluster.startChoam();
            cluster.requireActive(Duration.ofSeconds(60));
            try (var load = new LoadDriver(cluster, cluster::running, interval, PAYLOAD, 0)) {
                Thread.sleep(2_000);
                var from = System.nanoTime();
                Thread.sleep(window.toMillis());
                var to = System.nanoTime();
                load.stop();
                var deadline = to + Duration.ofSeconds(20).toNanos();
                // every client timeout is 60 s: wait for an answer to each submission, then a little longer
                Utils.waitForCondition(70_000, 100, load::answered);
                var ids = load.submissions()
                              .entrySet()
                              .stream()
                              .filter(e -> e.getValue() >= from && e.getValue() < to)
                              .map(Map.Entry::getKey)
                              .toList();
                cluster.awaitApplied(cluster.nodes(), ids, Duration.ofSeconds(10));
                var applications = cluster.nodes().getFirst().ledger().applications();
                var late = new TreeMap<String, Integer>();
                var never = new TreeMap<String, Integer>();
                var lost = new ArrayList<Long>();
                var twice = 0;
                var twiceAnswers = new TreeMap<String, Integer>();
                var inTime = 0;
                var failedButApplied = new TreeMap<String, Integer>();
                for (var id : ids) {
                    var places = applications.get(id);
                    if (places == null) {
                        lost.add(id);
                        never.merge(load.answer(id), 1, Integer::sum);
                        continue;
                    }
                    if (places.size() > 1) {
                        twice++;
                        twiceAnswers.merge(load.answer(id), 1, Integer::sum);
                    }
                    var byAll = cluster.nodes()
                                       .stream()
                                       .map(n -> n.ledger().appliedNanos(id))
                                       .allMatch(at -> at != null && at <= deadline);
                    if (byAll) {
                        inTime++;
                    } else {
                        late.merge(load.answer(id), 1, Integer::sum);
                    }
                    if (!load.answer(id).equals("success")) {
                        failedButApplied.merge(load.answer(id), 1, Integer::sum);
                    }
                }
                // the retry: the same identifier again, through the same node, which is a new transaction
                var retries = lost.stream()
                                  .map(id -> cluster.nodes()
                                                    .get(load.submittedThrough(id))
                                                    .submit(id, PAYLOAD, Duration.ofSeconds(60)))
                                  .toList();
                cluster.awaitApplied(cluster.nodes(), lost, Duration.ofSeconds(20));
                var after = cluster.nodes().getFirst().ledger().applications();
                var retried = lost.stream().filter(after::containsKey).count();
                var retryAnswers = new TreeMap<String, Integer>();
                retries.forEach(f -> retryAnswers.merge(f.state() + (f.isCompletedExceptionally() && !f.isCancelled()
                                                                     ? " " + f.exceptionNow() : ""), 1, Integer::sum));
                return ("submitted=%d applied by all within 20 s=%d applied later=%d %s never applied=%d %s applied "
                + "twice=%d %s told of a failure yet applied=%s; retried %d, applied %d %s").formatted(ids.size(), inTime,
                                                                                                 late.values()
                                                                                                     .stream()
                                                                                                     .mapToInt(
                                                                                                     i -> i)
                                                                                                     .sum(), late,
                                                                                                 lost.size(), never,
                                                                                                 twice, twiceAnswers,
                                                                                                 failedButApplied,
                                                                                                 lost.size(), retried,
                                                                                                 retryAnswers);
            }
        }
    }

    private LoadDriver.Figures measure(Path dir, int members, boolean grpc, ChoamSettings settings, PrintWriter csv)
    throws IOException, InterruptedException {
        Files.createDirectories(dir);
        var routers = grpc ? new LoopbackGrpcRouters() : null;
        var builder = ChoamCluster.builder(dir).members(members).settings(settings).inMemoryBlockStores();
        if (routers != null) {
            builder.routers(routers);
        }
        try (var cluster = builder.build()) {
            cluster.startViews();
            cluster.startChoam();
            if (!cluster.awaitActive(cluster.nodes(), Duration.ofSeconds(60))) {
                csv.printf("# not active after 60 s: %d members grpc=%s %s%n", members, grpc, settings);
                return null;
            }
            try (var load = new LoadDriver(cluster, cluster::running, interval, PAYLOAD, 0)) {
                Thread.sleep(2_000);
                var from = System.nanoTime();
                Thread.sleep(window.toMillis());
                var to = System.nanoTime();
                load.stop();
                // a transaction not applied by everyone within 20 s of the window counts as not decided
                var ids = load.submissions().keySet();
                cluster.awaitApplied(cluster.nodes(), ids, Duration.ofSeconds(20));
                var figures = load.figures(cluster.nodes(), from, to);
                if (routers != null) {
                    assertTrue(routers.callsStarted() > 0, "nothing went over gRPC");
                }
                if (figures.decided() == 0) {
                    csv.printf("# nothing decided: %d members grpc=%s %s%n", members, grpc, settings);
                }
                return figures;
            }
        }
    }

    private static String ms(double value) {
        return Double.isNaN(value) ? "-" : "%.0f ms".formatted(value);
    }

    private static double middle(List<Double> values) {
        if (values.isEmpty()) {
            return Double.NaN;
        }
        var sorted = values.stream().mapToDouble(Double::doubleValue).toArray();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }

    private static double worst(List<Double> values) {
        return values.stream().mapToDouble(Double::doubleValue).max().orElse(Double.NaN);
    }
}
