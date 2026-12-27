/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static com.hellblazer.luciferase.simulation.consensus.choam.RestartScene.GUARD;
import static com.hellblazer.luciferase.simulation.consensus.choam.RestartScene.height;
import static com.hellblazer.luciferase.simulation.consensus.choam.RestartScene.millisSince;
import static com.hellblazer.luciferase.simulation.consensus.choam.RestartScene.numbers;
import static com.hellblazer.luciferase.simulation.consensus.choam.RestartScene.role;

/**
 * RDR-025, "Restart": the cases in which keeping the stores may not be enough, among five members with a committee of
 * four. As {@link RestartMeasurementTest}, these are measurements: their lines go to {@code
 * target/choam-measurements/}, they assert only that every scene ran and has its line, and times are this harness's.
 * <p>
 * {@link #restartAfterTheViewEnded} stops a committee member and starts it again from its stores after the view that
 * seated it, or three views, have ended, with no checkpoint made.
 * <p>
 * {@link #aStaleStore} does the same with {@code checkpointBlockDelta} 1, with which CHOAM makes a checkpoint at the
 * start, at the first view change and at every second one after it, until zero to four checkpoint blocks have been
 * accepted since the stop. It reads the restarted member's height against another's over a minute, what the member
 * itself can see of its state, what it and the others log, and, when it has not caught up, starts it again with empty
 * stores. The seat of a member that has caught up is not put to the test there.
 * <p>
 * {@link #aSecondStopped} leaves one committee member halted, or started with empty stores and so with no seat, and
 * running, then stops a second and starts it again from its stores soon after. A member is halted either well behind
 * the others, or as {@code E5RejoinSignatureTest} does it, five epochs behind others held there, which is the case in
 * which its units go on moving their epochs. Only beside a member halted that second way is the second also started
 * again seven epochs later: neither a member halted well behind nor one with empty stores is run that way.
 *
 * <pre>
 * lab-remote --host hellmini -c lab-mac-m --fetch simulation/target/choam-measurements -- ./mvnw -B test \
 *     -pl simulation -am -Dtest=RestartHazardMeasurementTest -Dsurefire.failIfNoSpecifiedTests=false \
 *     -Dsurefire.rerunFailingTestsCount=0
 * </pre>
 * <p>
 * {@code -Drestart.runs} (3), {@code -Drestart.hazardTimeout} in seconds (5), {@code -Drestart.viewsAway} (1,3),
 * {@code -Drestart.checkpoints} (0,1,2,3,4), {@code -Drestart.epochs} (33,12), {@code -Drestart.staleEpochs} (11,12)
 * and {@code -Drestart.longViews} (33,60), each as levels,epochs, narrow a run.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@Tag("performance-long")
class RestartHazardMeasurementTest {

    private static final int      MEMBERS  = 5;
    private static final Duration INTERVAL = Duration.ofMillis(100);
    private static final Duration SAMPLE   = Duration.ofSeconds(2);
    private static final Duration SHORT    = Duration.ofSeconds(10);
    /** A look at whether anything is decided that does not keep a member away for long. */
    private static final Duration BRIEF    = Duration.ofSeconds(3);
    private static final int      PAYLOAD  = 512;
    /** Identifiers of the transactions a restarted member submits itself: no load's and no probe's. */
    private static final long     OWN      = 1L << 55;

    private final int runs        = RestartScene.runs();
    private final int unitTimeout = Integer.getInteger("restart.hazardTimeout", 5);

    @Test
    @Timeout(value = 2, unit = TimeUnit.HOURS)
    void restartAfterTheViewEnded(@WorkDirectory Path dir) throws Exception {
        var results = new MeasurementFile("restart-view.txt");
        var settings = RestartScene.settings(unitTimeout, "restart.epochs", "33,12");
        results.note(config("view", settings));
        for (var views : numbers("restart.viewsAway", "1,3")) {
            for (int run = 1; run <= runs; run++) {
                var at = dir.resolve(views + "-" + run);
                results.scene("view viewsAway=%d run=%d".formatted(views, run), () -> viewEnded(at, settings, views));
            }
        }
        results.assertComplete();
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.HOURS)
    void aStaleStore(@WorkDirectory Path dir) throws Exception {
        var results = new MeasurementFile("restart-stale.txt");
        var settings = RestartScene.settings(unitTimeout, "restart.staleEpochs", "11,12").withCheckpointDelta(1);
        results.note(config("stale", settings));
        for (var checkpoints : numbers("restart.checkpoints", "0,1,2,3,4")) {
            for (int run = 1; run <= runs; run++) {
                var at = dir.resolve(checkpoints + "-" + run);
                results.scene("stale checkpoints=%d run=%d".formatted(checkpoints, run),
                              () -> stale(at, settings, checkpoints));
            }
        }
        results.assertComplete();
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.HOURS)
    void aSecondStopped(@WorkDirectory Path dir) throws Exception {
        var results = new MeasurementFile("restart-second.txt");
        var settings = RestartScene.settings(unitTimeout, "restart.longViews", "33,60");
        results.note(config("second", settings));
        for (int run = 1; run <= runs; run++) {
            var at = dir.resolve(String.valueOf(run));
            results.scene("second first=halted-far second=soon run=" + run,
                          () -> second(at.resolve("a"), settings, Left.HALTED_FAR, false));
            results.scene("second first=halted-near second=soon run=" + run,
                          () -> second(at.resolve("b"), settings, Left.HALTED_NEAR, false));
            results.scene("second first=halted-near second=late run=" + run,
                          () -> second(at.resolve("c"), settings, Left.HALTED_NEAR, true));
            results.scene("second first=unseated second=soon run=" + run,
                          () -> second(at.resolve("d"), settings, Left.UNSEATED, false));
        }
        results.assertComplete();
    }

    private static String config(String name, ChoamSettings settings) {
        return "%s config members=%d viewGossip=%dms %s".formatted(name, MEMBERS,
                                                                  ChoamCluster.DEFAULT_VIEWS.toMillis(), settings);
    }

    private String viewEnded(Path dir, ChoamSettings settings, int views) throws Exception {
        try (var ethereal = RestartScene.watchEpochs();
             var cluster = ChoamCluster.builder(dir).members(MEMBERS).settings(settings).start();
             var scene = RestartScene.of(cluster, ethereal)) {
            var victim = scene.committee().get(1);
            var witness = scene.observer(victim);
            try (var load = new LoadDriver(cluster, () -> List.of(witness), INTERVAL, PAYLOAD, 0)) {
                var stopped = scene.stopInAnEpoch(victim);
                var removed = cluster.awaitViews(GUARD);
                var seen = new ArrayList<Digest>();
                var ended = scene.whileEpochsOpen(() -> {
                    var view = scene.view();
                    if (!view.equals(stopped.view()) && !seen.contains(view)) {
                        seen.add(view);
                    }
                    return seen.size() >= views;
                });
                var away = millisSince(stopped.at());
                var elapsed = stopped.epochs();
                var heightBefore = height(witness);
                try (var logs = new LogCount(victim.member().getId())) {
                    var restarted = scene.restart(victim, victim.member(), true);
                    var startedAfter = millisSince(stopped.at());
                    var elapsedThen = stopped.epochs(restarted.node());
                    var report = ("removed=%s views ended while away=%d reached=%s away=%dms epochs=%d "
                    + "choamStartedAfter=%dms epochsAtStart=%d height at the stop %d, before the restart %d").formatted(
                    removed, seen.size(), ended, away, elapsed, startedAfter, elapsedThen, stopped.height(),
                    heightBefore);
                    var caught = observe(scene, restarted, witness);
                    report += "; " + caught.text();
                    report += "; " + scene.seatAgain(List.of(restarted.node()), stopped.view(), restarted.at());
                    return report + "; " + logs.report();
                }
            }
        }
    }

    private String stale(Path dir, ChoamSettings settings, int checkpoints) throws Exception {
        try (var ethereal = RestartScene.watchEpochs();
             var blocks = new CheckpointBlocks();
             var cluster = ChoamCluster.builder(dir).members(MEMBERS).settings(settings).start();
             var scene = RestartScene.of(cluster, ethereal)) {
            var victim = scene.committee().get(1);
            var witness = scene.observer(victim);
            // every group makes one at its start: without it nothing is being read
            if (blocks.since(Set.of()).isEmpty()) {
                throw new AssertionError("No checkpoint block seen: " + cluster.states());
            }
            try (var load = new LoadDriver(cluster, () -> List.of(witness), INTERVAL, PAYLOAD, 0)) {
                var stopped = scene.stopInAnEpoch(victim);
                var before = Set.copyOf(blocks.since(Set.of()));
                var removed = cluster.awaitViews(GUARD);
                var made = scene.whileEpochsOpen(() -> blocks.since(before).size() >= checkpoints);
                var away = millisSince(stopped.at());
                var elapsed = stopped.epochs();
                var heightBefore = height(witness);
                var atRestart = blocks.since(before);
                try (var logs = new LogCount(victim.member().getId())) {
                    var restarted = scene.restart(victim, victim.member(), true);
                    var startedAfter = millisSince(stopped.at());
                    var elapsedThen = stopped.epochs(restarted.node());
                    var atStart = blocks.since(before);
                    var report = ("removed=%s reached=%s away=%dms epochs=%d choamStartedAfter=%dms epochsAtStart=%d "
                    + "checkpoint blocks accepted since the stop: %d at heights %s when it was started again, %d at "
                    + "heights %s when its CHOAM started, its height at the stop %d, the others' before the restart "
                    + "%d").formatted(removed, made, away, elapsed, startedAfter, elapsedThen, atRestart.size(),
                                      atRestart, atStart.size(), atStart, stopped.height(), heightBefore);
                    var caught = observe(scene, restarted, witness);
                    report += "; " + caught.text() + "; " + logs.report();
                    if (restarted.failure() != null) {
                        return report;
                    }
                    if (caught.caughtUp()) {
                        return report + "; it caught up, so it was not wiped and its seat was not put to the test";
                    }
                    return report + "; then wiped: " + wipe(scene, restarted.node(), witness);
                }
            }
        }
    }

    /** What a restarted member was seen to do in the guard's time. */
    private record Observed(boolean caughtUp, String text) {
    }

    /**
     * The heights of the checkpoint blocks any member has accepted, as CHOAM logs them. It has no accessor, and a
     * member's ledger records only the checkpoints it made itself.
     */
    private static final class CheckpointBlocks implements AutoCloseable {
        private static final Pattern ACCEPTED = Pattern.compile(
        "Accepted block: CHECKPOINT hash: .*? height: (\\d+) .*");

        private final Logger                      logger   = (Logger) LoggerFactory.getLogger(
        "com.hellblazer.delos.choam.CHOAM");
        private final Set<Long>                   heights  = new ConcurrentSkipListSet<>();
        private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getMessage().startsWith("Accepted block:")) {
                    var match = ACCEPTED.matcher(event.getFormattedMessage());
                    if (match.matches()) {
                        heights.add(Long.valueOf(match.group(1)));
                    }
                }
            }
        };

        private CheckpointBlocks() {
            appender.start();
            logger.addAppender(appender);
        }

        /** In height order, those that are none of these. */
        List<Long> since(Set<Long> before) {
            return heights.stream().filter(h -> !before.contains(h)).toList();
        }

        @Override
        public void close() {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    /**
     * Read the restarted member's height against the witness's every two seconds until it has caught up or the guard is
     * up: caught up is that it has applied a transaction decided after it was started again and is at most a block
     * behind.
     * Then it submits transactions of its own, and what becomes of them is in the text, with what else the member can
     * see of itself. A member that has caught up goes on submitting until one is applied, for at most the guard; one
     * that has not, for ten seconds.
     */
    private Observed observe(RestartScene scene, RestartScene.Restarted restarted, ChoamCluster.Node witness)
    throws InterruptedException {
        if (restarted.failure() != null) {
            return new Observed(false, "restart failed: " + restarted.failure());
        }
        var node = restarted.node();
        var cluster = scene.cluster();
        var marker = cluster.firstDecided(witness, SHORT);
        var samples = new ArrayList<String>();
        var deadline = System.nanoTime() + GUARD.toNanos();
        var caughtUp = false;
        var caughtAfter = -1L;
        while (!caughtUp && System.nanoTime() < deadline) {
            caughtUp = Utils.waitForCondition((int) SAMPLE.toMillis(), 20,
                                              () -> marker >= 0 && node.ledger().contains(marker)
                                              && height(node) >= height(witness) - 1);
            caughtAfter = millisSince(restarted.started());
            samples.add("%d/%d".formatted(height(node), height(witness)));
        }
        // submitted now, not at its start, when a member that is about to catch up has no view to submit to either
        var own = submitOwn(node, restarted.started(), caughtUp ? GUARD : SHORT);
        var ownView = node.choam().getViewId();
        var text = ("caught up=%s %dms after CHOAM started, its height/the others' about every 2 s %s, a transaction "
        + "was decided after it started=%s, halted: %s after CHOAM started; itself: %s, halted()=%s failure "
        + "reported=%s active()=%s committee=%s, view the others'=%s, checkpoints it restored %s").formatted(
        caughtUp, caughtAfter, samples, marker >= 0, scene.haltSeen(node, restarted.started()), own,
        node.choam().halted(), node.failure().isDone(), node.choam().active(), role(node),
        ownView != null && ownView.equals(witness.choam().getViewId()), node.ledger().restoredHeights());
        return new Observed(caughtUp, text);
    }

    /** One transaction a member submitted: when, and what it was answered and how long that took. */
    private record Submitted(long id, long at, AtomicReference<String> answer) {
    }

    /**
     * Submit through the member about every second until it has applied one of them, or the time is up.
     *
     * @param started when its CHOAM started, which the times in the text count from
     * @return how long it was refused, and each try with its answer
     */
    private static String submitOwn(ChoamCluster.Node node, long started, Duration within) throws InterruptedException {
        var tried = new ArrayList<Submitted>();
        var messages = new ConcurrentSkipListSet<String>();
        var applied = false;
        var from = System.nanoTime();
        while (!applied && System.nanoTime() - from < within.toNanos()) {
            var id = OWN + tried.size();
            var at = System.nanoTime();
            var answer = new AtomicReference<>("no answer yet");
            node.submit(id, 64, SHORT).whenComplete((value, failure) -> {
                answer.set("%s after %dms".formatted(kind(failure, messages), millisSince(at)));
            });
            tried.add(new Submitted(id, at, answer));
            applied = Utils.waitForCondition(1_000, 10,
                                             () -> tried.stream().anyMatch(t -> node.ledger().contains(t.id())));
        }
        var first = tried.stream().filter(t -> node.ledger().contains(t.id())).findFirst();
        var outcome = first.map(t -> "applied one=true, the first of them tried %dms after CHOAM started, refused or "
                              .formatted((t.at() - started) / 1_000_000)
                              + "unanswered for the %dms tried before it".formatted((t.at() - from) / 1_000_000))
                           .orElseGet(() -> "applied one=false, refused or unanswered for the %dms tried".formatted(
                           millisSince(from)));
        return "submitted %d of its own from %dms after CHOAM started, %s, each as ms after CHOAM started:answer %s, "
        .formatted(tried.size(), (from - started) / 1_000_000, outcome,
                   tried.stream()
                        .map(t -> "%d:%s".formatted((t.at() - started) / 1_000_000, t.answer().get()))
                        .toList()) + "failures said %s".formatted(messages);
    }

    /** What an answer was, with the text of a failure kept once. */
    private static String kind(Throwable failure, Set<String> messages) {
        if (failure == null) {
            return "told applied";
        }
        var cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
        var name = cause.getClass().getSimpleName();
        messages.add("%s: %s".formatted(name, String.valueOf(cause.getMessage()).replaceAll("\\s+", " ")));
        return name;
    }

    /** Stop the member, start it again with empty stores, and time it to the others' state and to a seat. */
    private String wipe(RestartScene scene, ChoamCluster.Node node, ChoamCluster.Node witness)
    throws InterruptedException {
        var cluster = scene.cluster();
        cluster.stop(node.index());
        var removed = cluster.awaitViews(GUARD);
        var viewBefore = scene.view();
        var wiped = scene.restart(node, node.member(), false);
        if (wiped.failure() != null) {
            return "removed=%s, restart failed: %s".formatted(removed, wiped.failure());
        }
        var next = cluster.firstDecided(witness, GUARD);
        var caughtUp = next >= 0 && Utils.waitForCondition((int) GUARD.toMillis(), 20,
                                                           () -> wiped.node().ledger().contains(next)
                                                           && height(wiped.node()) >= height(witness) - 1);
        var after = millisSince(wiped.at());
        return "removed=%s caught up=%s after %dms height %d/%d checkpoints restored %s, %s".formatted(
        removed, caughtUp, after, height(wiped.node()), height(witness), wiped.node().ledger().restoredHeights(),
        scene.seatAgain(List.of(wiped.node()), viewBefore, wiped.at()));
    }

    /** How the first member is left while the second is stopped. */
    private enum Left {
        /** Halted, seven epochs behind: the others are past the epochs it takes part in. */
        HALTED_FAR,
        /**
         * Halted as E5RejoinSignatureTest halts one: five epochs behind others that the second member's stopped CHOAM
         * holds there, so that its units go on moving their epochs. The second stops before the first comes back.
         */
        HALTED_NEAR,
        /** Started again with empty stores: a client of the view, with no seat in it. */
        UNSEATED
    }

    private String second(Path dir, ChoamSettings settings, Left left, boolean late) throws Exception {
        try (var ethereal = RestartScene.watchEpochs();
             var cluster = ChoamCluster.builder(dir).members(MEMBERS).settings(settings).start();
             var scene = RestartScene.of(cluster, ethereal)) {
            var first = scene.committee().get(0);
            var second = scene.committee().get(1);
            var witness = scene.observer(first, second);
            var firstStopped = scene.stopInAnEpoch(first);
            var removedFirst = cluster.awaitViews(GUARD);
            var held = true;
            RestartScene.Stopped stopped = null;
            if (left == Left.HALTED_NEAR) {
                // the second is stopped as soon as the others are five on: two seats of four open no further epoch, so
                // the first comes back to members five ahead of it, and six would be out of its reach
                // by the epochs' numbers: a count of those opened since the stop can be one short
                held = scene.whileEpochsOpen(
                () -> scene.othersEpoch(List.of(first, second)) >= firstStopped.epoch() + 5);
                stopped = scene.stopChoam(second);
            } else if (left == Left.HALTED_FAR) {
                held = scene.whileEpochsOpen(() -> firstStopped.epochs() >= 7);
            }
            var firstBehind = scene.othersEpoch(List.of(first, second)) - firstStopped.epoch();
            var one = scene.restart(first, first.member(), left != Left.UNSEATED);
            if (one.failure() != null) {
                return "the first restart failed: " + one.failure();
            }
            var node = one.node();
            // a member halted near the others is not waited for here: it may halt only after the second is back
            if (left == Left.HALTED_FAR) {
                Utils.waitForCondition((int) GUARD.toMillis(), 20, () -> node.choam().halted().isPresent());
            } else if (left == Left.UNSEATED) {
                Utils.waitForCondition((int) GUARD.toMillis(), 20, () -> role(node).equals("Client"));
            }
            var view = witness.choam().getViewId();
            var report = ("first: removed=%s held=%s epochs behind at its restart=%d, then committee=%s "
            + "halted=%s").formatted(removedFirst, held, firstBehind, role(node), node.choam().halted());
            if (stopped == null) {
                report += ", with three seats decided=%s".formatted(cluster.firstDecided(witness, SHORT) >= 0);
                stopped = scene.stopInAnEpoch(second);
            } else {
                cluster.stop(second.index());
            }
            var away = stopped;
            var removed = cluster.awaitViews(GUARD);
            var heightAtStop = height(witness);
            var decidedWhileAway = cluster.firstDecided(witness, late ? SHORT : BRIEF) >= 0;
            var reached = true;
            if (late) {
                Utils.waitForCondition((int) GUARD.toMillis(), 20, () -> node.choam().halted().isPresent());
                reached = scene.whileEpochsOpen(() -> away.epochs(node) >= 7);
            }
            var awayFor = millisSince(away.at());
            var elapsed = away.epochs(node);
            var heightBefore = height(witness);
            var two = scene.restart(second, second.member(), true);
            var startedAfter = millisSince(away.at());
            var elapsedThen = away.epochs(node, two.node());
            report += ("; second: removed=%s decided while it was away=%s seven epochs reached=%s away=%dms epochs=%d "
            + "choamStartedAfter=%dms epochsAtStart=%d").formatted(removed, decidedWhileAway,
                                                                   late ? reached : "not waited", awayFor, elapsed,
                                                                   startedAfter, elapsedThen);
            if (two.failure() != null) {
                return report + ", restart failed: " + two.failure();
            }
            var resumed = cluster.firstDecided(witness, GUARD) >= 0;
            var resumedAfter = millisSince(two.at());
            var openedSince = away.epochs(node, two.node()) - elapsedThen;
            return report + ("; with both back decided=%s after %dms, halted() second=%s first=%s, committee second=%s "
            + "first=%s, view changed=%s, epochs the others opened since it started=%d, height at the second stop %d, "
            + "before its restart %d, at the end %d").formatted(resumed, resumedAfter, two.node().choam().halted(),
                                                               node.choam().halted(), role(two.node()), role(node),
                                                               !view.equals(witness.choam().getViewId()), openedSince,
                                                               heightAtStop, heightBefore, height(witness));
        }
    }
}
