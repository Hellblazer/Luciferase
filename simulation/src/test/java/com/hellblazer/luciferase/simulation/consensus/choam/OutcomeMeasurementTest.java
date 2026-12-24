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
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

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
        for (var behind : new int[] { 0, 1, 2 }) {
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
        try (var scenario = RejoinScenario.running(dir, settings)) {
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
                return "the group stopped after the member was stopped";
            }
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
            return state + (caughtUp ? own ? ", its own submission decided" : ", its own submission not decided in 10 s"
                                     : "");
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

    /** E3: one of four leaves the view, then comes back. */
    @Test
    void fourFallingToThree(@TempDir Path dir) throws Exception {
        var counts = new TreeMap<String, Integer>();
        for (int trial = 1; trial <= trials; trial++) {
            var files = dir.resolve(trial + "-identity");
            var disk = DiskIdentity.create(files, new SecureRandom());
            DiskIdentity reloaded = null;
            try (var cluster = ChoamCluster.builder(dir.resolve("trial-" + trial)).diskMember(disk).start()) {
                var gone = cluster.nodeOf(disk.member().getId()).index();
                var survivor = cluster.node((gone + 1) % 4);
                var ids = new ArrayList<Long>();
                for (long id = 0; id < 10; id++) {
                    survivor.submit(id, 64, WAIT);
                    ids.add(id);
                }
                assertTrue(cluster.awaitApplied(cluster.nodes(), ids, WAIT), cluster.states());

                cluster.stop(gone);
                disk.close();
                disk = null;
                var removed = cluster.awaitViews(WAIT);
                var three = cluster.firstDecided(survivor, Duration.ofSeconds(10)) >= 0;
                var at = height(survivor);
                var moving = Utils.waitForCondition(20_000, 100, () -> height(survivor) >= at + 30);
                var later = cluster.firstDecided(survivor, Duration.ofSeconds(10)) >= 0;

                reloaded = DiskIdentity.load(files, new SecureRandom());
                String back;
                try {
                    var node = cluster.restart(gone, reloaded.member(), false);
                    var decided = cluster.firstDecided(survivor, WAIT) >= 0;
                    var follows = decided && cluster.awaitSameState(cluster.running(), Duration.ofSeconds(10));
                    back = "fourth back: group decides=%s, returned member has the same log=%s".formatted(decided,
                                                                                                         follows);
                    log.info("E3 returned member: {}", node.choam().logState());
                } catch (AssertionError e) {
                    back = "fourth back: it was given no view";
                }
                var outcome = "removed=%s, three decide at once=%s, 30 more blocks=%s, decide after that=%s; %s".formatted(
                removed, three, moving, later, back);
                counts.merge(outcome, 1, Integer::sum);
                record("E3 4->3 trial %d: %s".formatted(trial, outcome));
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

    /** E5: what follows the unit that does not verify. */
    @Test
    void afterTheSignatureMessage(@TempDir Path dir) throws Exception {
        for (int trial = 1; trial <= trials; trial++) {
            try (var creator = new LogWatch("com.hellblazer.delos.ethereal.Creator");
                 var adder = new LogWatch("com.hellblazer.delos.ethereal.Adder");
                 var cluster = ChoamCluster.builder(dir.resolve("trial-" + trial)).members(5).start()) {
                var victim = cluster.nodes()
                                    .stream()
                                    .filter(n -> n.choam().logState().contains("committee: Associate"))
                                    .findFirst()
                                    .orElseThrow();
                var survivor = cluster.nodes().stream().filter(n -> n != victim).findFirst().orElseThrow();
                cluster.stop(victim.index());
                cluster.awaitViews(WAIT);
                var node = cluster.restart(victim.index(), victim.member(), false);
                var seen = Utils.waitForCondition((int) WAIT.toMillis(), 20,
                                                  () -> !creator.containing("failed signature verification").isEmpty());
                var throughOther = submitted(cluster, survivor, 1_000, 20);
                var throughReturned = submitted(cluster, node, 2_000, 20);
                var rejected = adder.containing("Invalid prevote signature").size();
                var at = height(survivor);
                Utils.waitForCondition(20_000, 100, () -> height(survivor) >= at + 30);
                var rejectedLater = adder.containing("Invalid prevote signature").size();
                var finalThrough = submitted(cluster, node, 3_000, 20);
                record(("E5 trial %d: message=%s; applied within 30 s: through another member %d of 20, through the "
                + "returned member %d of 20, and 30 blocks later %d of 20; rejected prevotes %d, then %d more; "
                + "height %d to %d; messages in all %d").formatted(trial, seen, throughOther, throughReturned,
                                                                   finalThrough, rejected, rejectedLater - rejected, at,
                                                                   height(survivor), creator.containing(
                "failed signature verification").size()));
            }
        }
        write("outcomes-e5.txt");
    }

    private int submitted(ChoamCluster cluster, ChoamCluster.Node via, long first, int count) {
        var ids = new ArrayList<Long>();
        for (long id = first; id < first + count; id++) {
            via.submit(id, 64, Duration.ofSeconds(30));
            ids.add(id);
        }
        cluster.awaitApplied(List.of(via), ids, Duration.ofSeconds(30));
        return (int) ids.stream().filter(via.ledger()::contains).count();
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
