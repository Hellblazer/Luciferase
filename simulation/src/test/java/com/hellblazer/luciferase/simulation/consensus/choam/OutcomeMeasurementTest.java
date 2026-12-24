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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.LongStream;

import static com.hellblazer.luciferase.simulation.consensus.choam.RejoinScenario.height;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1: the scenarios of E3, E5 and A4 whose outcome depends on timing, run {@code -Dchoam.trials} times
 * each (default 5) and counted. It asserts only that every trial was counted. The lines go to
 * {@code target/choam-measurements/outcomes-*.txt}.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@Tag("performance-long")
@Timeout(value = 60, unit = TimeUnit.MINUTES)
class OutcomeMeasurementTest {

    private static final Logger        log           = LoggerFactory.getLogger(OutcomeMeasurementTest.class);
    private static final Duration      WAIT          = Duration.ofSeconds(20);
    private static final ChoamSettings CHECKPOINTING = ChoamSettings.standard()
                                                                    .withEpochs(20, 2)
                                                                    .withCheckpointDelta(1);

    private final int          trials = Integer.getInteger("choam.trials", 5);
    private final List<String> lines  = new ArrayList<>();

    /** A4: a running member is stopped, the others go on past checkpoints, and it starts again from its files. */
    @Test
    void rejoinOfAStoppedMember(@TempDir Path dir) throws Exception {
        // -Da4.behind narrows the run to some numbers of checkpoints passed
        for (var behind : Arrays.stream(System.getProperty("a4.behind", "0,1,2").split(","))
                                .map(Integer::valueOf)
                                .toList()) {
            var counts = new TreeMap<String, Integer>();
            for (int trial = 1; trial <= trials; trial++) {
                var outcome = rejoin(dir.resolve(behind + "-" + trial), behind);
                counts.merge(outcome, 1, Integer::sum);
                record("A4 behind=%d trial %d: %s".formatted(behind, trial, outcome));
            }
            summary("A4 behind=" + behind, counts);
        }
        write("outcomes-a4.txt");
    }

    private String rejoin(Path dir, int behind) throws Exception {
        var settings = behind == 0 ? ChoamSettings.standard() : CHECKPOINTING;
        try (var bootstrap = new LogWatch("com.hellblazer.delos.choam");
             var scenario = RejoinScenario.running(dir, settings)) {
            var cluster = scenario.cluster();
            scenario.load(10);
            try {
                scenario.stopMember();
                scenario.load(8);
                var checkpoint = scenario.checkpointHeight();
                for (int i = 0; i < behind; i++) {
                    checkpoint = scenario.awaitCheckpointAbove(checkpoint);
                }
            } catch (AssertionError e) {
                return "the group stopped after the member was stopped: " + e.getMessage().split(":", 2)[0];
            }
            var passed = scenario.checkpoints();
            var node = scenario.restart(RejoinScenario.Anchor.NATURAL);
            var survivor = scenario.survivor();
            var others = height(survivor);
            var txn = cluster.firstDecided(survivor, WAIT);
            var caughtUp = txn >= 0 && cluster.awaitApplied(List.of(node), List.of(txn), WAIT)
            && cluster.awaitSameState(cluster.running(), Duration.ofSeconds(5));
            String state;
            if (caughtUp) {
                state = "caught up";
            } else if (node.failure().isDone()) {
                state = "the member's CHOAM failed";
            } else if (height(node) == 0) {
                state = "the member stayed at genesis";
            } else if (txn < 0 || height(survivor) == others) {
                state = "the others stopped accepting blocks";
            } else {
                state = "the member did not catch up";
            }
            var own = caughtUp && cluster.firstDecided(node, Duration.ofSeconds(10)) >= 0;
            if (node.failure().isDone()) {
                state += bootstrap.containing("does not validate").isEmpty() ? " (no view chain message)"
                                                                             : " (view chain did not validate)";
                bootstrap.containing(" | ")
                         .stream()
                         .distinct()
                         .limit(3)
                         .forEach(line -> log.info("A4 the member failed, CHOAM said: {}", line));
            }
            return state + (caughtUp ? own ? ", its own submission decided" : ", its own submission not decided in 10 s"
                                     : "") + " [" + passed + "]";
        }
    }

    /**
     * A4: a member that is in the view and never runs CHOAM, so a view can seat it without a consensus key. Whether the
     * others go on deciding, under load from the four that run, followed for 60 seconds from its joining. The control
     * arm runs the same load for as long with no member joining.
     */
    @Test
    void aMemberThatNeverAnswers(@TempDir Path dir) throws Exception {
        for (int run = 0; run < 2 * trials; run++) {
            var joins = run % 2 == 0;
            var trial = run / 2 + 1;
            try (var choam = new LogWatch("com.hellblazer.delos.choam");
                 var scenario = RejoinScenario.awayFromTheStart(dir.resolve("run-" + run),
                                                                ChoamSettings.standard().withEpochs(20, 2))) {
                var survivor = scenario.survivor();
                var cluster = scenario.cluster();
                var silent = cluster.nodeOf(scenario.id());
                var others = cluster.nodes().stream().filter(n -> n != silent).toList();
                var newcomer = cluster.newIdentity();
                var seatedLine = "No member for validator: " + newcomer.getId();

                try (var load = new LoadDriver(cluster, () -> others, Duration.ofMillis(200), 256, 10_000)) {
                    Thread.sleep(3_000);
                    var from = height(survivor);
                    var start = System.nanoTime();
                    if (joins) {
                        cluster.rejoin(silent.index(), newcomer, false);
                    }

                    var last = from;
                    var lastAt = start;
                    var longestGap = 0L;
                    var seatedAt = -1L;
                    var seatedAfter = -1L;
                    while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(60)) {
                        Thread.sleep(100);
                        var now = System.nanoTime();
                        var at = height(survivor);
                        if (seatedAt < 0 && !choam.containing(seatedLine).isEmpty()) {
                            seatedAt = at;
                            seatedAfter = TimeUnit.NANOSECONDS.toMillis(now - start);
                        }
                        if (at != last) {
                            longestGap = Math.max(longestGap, now - lastAt);
                            last = at;
                            lastAt = now;
                        }
                    }
                    var end = System.nanoTime();
                    load.stop();
                    cluster.awaitApplied(others, load.submissions().keySet(), Duration.ofSeconds(20));
                    var first = load.figures(others, start, start + TimeUnit.SECONDS.toNanos(30));
                    var second = load.figures(others, start + TimeUnit.SECONDS.toNanos(30), end);
                    record(("A4 %s trial %d: height %d to %d in 60 s, longest gap between blocks %d ms, quiet at the "
                    + "end %d ms; seated without a key: at height %d after %d ms (-1 = not seen); \"Insufficient BFT\" "
                    + "lines %d; first 30 s %s; second 30 s %s").formatted(joins ? "silent" : "control", trial, from,
                                                                           height(survivor),
                                                                           TimeUnit.NANOSECONDS.toMillis(longestGap),
                                                                           TimeUnit.NANOSECONDS.toMillis(end - lastAt),
                                                                           seatedAt, seatedAfter,
                                                                           choam.containing("Insufficient BFT").size(),
                                                                           first, second));
                }
            }
        }
        write("outcomes-a4-silent.txt");
    }

    /**
     * A4 and E3: one of five running members is stopped, as in a rejoin. Whether the other four go on deciding, and what
     * CHOAM logs when they do not. Surefire enables assertions; {@code -DenableAssertions=false} runs without them.
     */
    @Test
    void stoppingARunningMember(@TempDir Path dir) throws Exception {
        var counts = new TreeMap<String, Integer>();
        for (int trial = 1; trial <= trials; trial++) {
            try (var choam = new LogWatch("com.hellblazer.delos.choam");
                 var scenario = RejoinScenario.running(dir.resolve("trial-" + trial), ChoamSettings.standard())) {
                scenario.load(10);
                var outcome = "the four go on";
                try {
                    scenario.stopMember();
                    scenario.load(8);
                    var survivor = scenario.survivor();
                    var at = height(survivor);
                    if (scenario.cluster().firstDecided(survivor, WAIT) < 0) {
                        outcome = "the four stopped later";
                    }
                } catch (AssertionError e) {
                    // which of the two: Fireflies did not remove the member, or CHOAM did not apply the load
                    outcome = "the four stopped: " + e.getMessage().split(":", 2)[0];
                }
                var said = new TreeMap<String, Integer>();
                for (var line : choam.containing(" | ")) {
                    said.merge(line.substring(0, Math.min(200, line.length())).replaceAll("\\[[0-9a-f]{12}\\]", "[x]"), 1,
                               Integer::sum);
                }
                counts.merge(outcome, 1, Integer::sum);
                record("STOP trial %d, assertions=%s: %s; CHOAM's errors: %s".formatted(trial, getClass()
                .desiredAssertionStatus(), outcome, said));
            }
        }
        summary("STOP", counts);
        write("outcomes-stop.txt");
    }

    /**
     * E3: one of four leaves the view, under load, and comes back 60 seconds later: how many of the batches the other
     * three submit are decided in each 10 seconds, what CHOAM logs as an error, whether Fireflies admits the fourth
     * again, and whether the group then decides and holds one log. Run without assertions too
     * ({@code -DenableAssertions=false}): CHOAM checks the size of a view with one.
     */
    @Test
    void fourFallingToThree(@TempDir Path dir) throws Exception {
        var counts = new TreeMap<String, Integer>();
        for (int trial = 1; trial <= trials; trial++) {
            var files = dir.resolve(trial + "-identity");
            var disk = DiskIdentity.create(files, new SecureRandom());
            DiskIdentity reloaded = null;
            // trials 3 and 4 of every four end an epoch within the 60 seconds, so CHOAM has to reconfigure
            var shortEpochs = (trial - 1) / 2 % 2 == 1;
            var settings = shortEpochs ? ChoamSettings.standard().withEpochs(20, 2) : ChoamSettings.standard();
            try (var choam = new LogWatch("com.hellblazer.delos.choam");
                 var cluster = ChoamCluster.builder(dir.resolve("trial-" + trial))
                                           .settings(settings)
                                           .diskMember(disk)
                                           .start()) {
                var gone = cluster.nodeOf(disk.member().getId()).index();
                var three = cluster.nodes().stream().filter(n -> n.index() != gone).toList();
                var survivor = three.getFirst();
                var perWindow = new ArrayList<String>();
                var lastWindowDecided = 0;
                boolean removed;
                int reconfiguredBefore;
                try (var load = new LoadDriver(cluster, () -> three, Duration.ofMillis(200), 64, 10_000)) {
                    Thread.sleep(3_000);
                    reconfiguredBefore = choam.containing("Reconfigured to view").size();
                    cluster.stop(gone);
                    disk.close();
                    disk = null;
                    var start = System.nanoTime();
                    removed = cluster.awaitViews(WAIT);
                    Thread.sleep(Math.max(0, 60_000 - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)));
                    load.stop();
                    cluster.awaitApplied(three, load.submissions().keySet(), Duration.ofSeconds(20));
                    for (int window = 0; window < 6; window++) {
                        var figures = load.figures(three, start + TimeUnit.SECONDS.toNanos(10L * window),
                                                   start + TimeUnit.SECONDS.toNanos(10L * window + 10));
                        perWindow.add(figures.decided() + "/" + figures.submitted());
                        lastWindowDecided = figures.decided();
                    }
                }
                var reconfigured = choam.containing("Reconfigured to view").size() - reconfiguredBefore;
                var errors = new TreeMap<String, Integer>();
                for (var line : choam.containing(" | ")) {
                    errors.merge(line.substring(0, Math.min(160, line.length())).replaceAll("\\[[0-9a-f]{12}\\]", "[x]"), 1,
                                 Integer::sum);
                }

                // odd trials bring the same identity back from disk, even trials a new one
                var same = trial % 2 == 1;
                reloaded = DiskIdentity.load(files, new SecureRandom());
                var fourth = same ? reloaded.member() : cluster.newIdentity();
                var id = fourth.getId();
                var node = cluster.rejoin(gone, fourth, false);
                var admitted = Utils.waitForCondition(45_000, 100, () -> ChoamCluster.members(survivor.view()
                                                                                                      .getContext())
                                                                                     .contains(id));
                String back;
                if (admitted) {
                    node.choam().start();
                    var decided = cluster.firstDecided(survivor, WAIT) >= 0;
                    var follows = decided && cluster.awaitSameState(cluster.running(), Duration.ofSeconds(10));
                    back = "fourth back: admitted, group decides=%s, returned member has the same log=%s".formatted(
                    decided, follows);
                } else {
                    back = "fourth back: not admitted to the view in 45 s, view sizes %s".formatted(three.stream()
                                                                                                        .map(n -> ChoamCluster.members(
                                                                                                        n.view()
                                                                                                         .getContext())
                                                                                                                             .size())
                                                                                                        .toList());
                }
                var outcome = "removed=%s, three still deciding 50-60 s after=%s; %s, identity=%s".formatted(
                removed, lastWindowDecided > 0, back, same ? "the same" : "new");
                counts.merge(outcome, 1, Integer::sum);
                record(("E3 4->3 trial %d, assertions=%s, short epochs=%s: %s; decided/submitted per 10 s after the stop %s; "
                + "reconfigurations logged after the stop %d; CHOAM errors %s").formatted(trial,
                                                                                        getClass().desiredAssertionStatus(),
                                                                                        shortEpochs, outcome, perWindow,
                                                                                        reconfigured, errors));
            } finally {
                if (disk != null) {
                    disk.close();
                }
                if (reloaded != null) {
                    reloaded.close();
                }
            }
        }
        summary("E3 4->3", counts);
        write("outcomes-e3.txt");
    }

    /**
     * E5: what follows the unit that does not verify: whether the others decide the batches submitted to the member that
     * came back, whether it applies them itself, and whether they reject its prevotes.
     */
    @Test
    void afterTheSignatureMessage(@TempDir Path dir) throws Exception {
        for (int trial = 1; trial <= trials; trial++) {
            // every other trial stops the member before the group has decided anything
            var loaded = trial % 2 == 1;
            try (var creator = new LogWatch("com.hellblazer.delos.ethereal.Creator");
                 var adder = new LogWatch("com.hellblazer.delos.ethereal.Adder");
                 var cluster = ChoamCluster.builder(dir.resolve("trial-" + trial)).members(5).start()) {
                var victim = cluster.nodes()
                                    .stream()
                                    .filter(n -> n.choam().logState().contains("committee: Associate"))
                                    .findFirst()
                                    .orElseThrow();
                var survivor = cluster.nodes().stream().filter(n -> n != victim).findFirst().orElseThrow();
                var warm = LongStream.range(0, loaded ? 10 : 0).boxed().toList();
                assertTrue(cluster.submitUntilApplied(List.of(survivor), cluster.nodes(), warm, WAIT), cluster.states());
                cluster.stop(victim.index());
                cluster.awaitViews(WAIT);
                var node = cluster.restart(victim.index(), victim.member(), false);
                var seen = Utils.waitForCondition((int) WAIT.toMillis(), 20,
                                                  () -> !creator.containing("failed signature verification").isEmpty());
                var pid = "";
                if (seen) {
                    var message = creator.containing("failed signature verification").getFirst();
                    var matcher = Pattern.compile("\\((\\d+)\\)\\. This indicates").matcher(message);
                    pid = matcher.find() ? matcher.group(1) : "";
                }
                var throughOther = submit(survivor, 1_000, 20);
                var throughReturned = submit(node, 2_000, 20);
                var both = new ArrayList<>(throughOther);
                both.addAll(throughReturned);
                cluster.awaitApplied(cluster.running(), both, Duration.ofSeconds(20));
                var rejected = rejections(adder, pid);
                record(("E5 trial %d, loaded before the stop=%s: message=%s by member %s of the committee; decided within 20 s (applied by a member "
                + "that stayed): %d of 20 submitted through a member that stayed, %d of 20 submitted through the returned "
                + "member; the returned member applied %d of those 40; heights: stayed %d, returned %d; its prevotes "
                + "rejected %d times; messages in all %d").formatted(trial, loaded, seen, pid.isEmpty() ? "?" : pid,
                                                                     applied(survivor, throughOther),
                                                                     applied(survivor, throughReturned),
                                                                     applied(node, both), height(survivor), height(node),
                                                                     rejected, creator.containing(
                "failed signature verification").size()));
                // and again after 30 seconds with nothing submitted
                Thread.sleep(30_000);
                var rejectedSoFar = rejections(adder, pid);
                var later = submit(node, 3_000, 20);
                cluster.awaitApplied(cluster.running(), later, Duration.ofSeconds(20));
                record(("E5 trial %d, 30 s later: %d of 20 submitted through the returned member decided, it applied %d; "
                + "its prevotes rejected %d more times while they were decided; returned member: %s").formatted(trial,
                                                                                                              applied(
                                                                                                              survivor,
                                                                                                              later),
                                                                                                              applied(
                                                                                                              node,
                                                                                                              later),
                                                                                                              rejections(
                                                                                                              adder, pid)
                                                                                                              - rejectedSoFar,
                                                                                                              node.choam()
                                                                                                                  .logState()));
            }
        }
        write("outcomes-e5.txt");
    }

    private static int rejections(LogWatch adder, String source) {
        return source.isEmpty() ? -1 : adder.containing("Invalid prevote signature from source: " + source + " ").size();
    }

    private List<Long> submit(ChoamCluster.Node via, long first, int count) {
        var ids = LongStream.range(first, first + count).boxed().toList();
        ids.forEach(id -> via.submit(id, 64, Duration.ofSeconds(30)));
        return ids;
    }

    private static long applied(ChoamCluster.Node node, List<Long> ids) {
        return ids.stream().filter(node.ledger()::contains).count();
    }

    private void summary(String what, Map<String, Integer> counts) {
        counts.forEach((outcome, n) -> record("SUMMARY %s: %d of %d: %s".formatted(what, n, trials, outcome)));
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
