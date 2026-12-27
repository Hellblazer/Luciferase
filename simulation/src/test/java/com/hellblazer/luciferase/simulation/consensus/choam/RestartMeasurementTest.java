/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.hellblazer.luciferase.simulation.consensus.choam.RestartScene.GUARD;
import static com.hellblazer.luciferase.simulation.consensus.choam.RestartScene.height;
import static com.hellblazer.luciferase.simulation.consensus.choam.RestartScene.millisSince;
import static com.hellblazer.luciferase.simulation.consensus.choam.RestartScene.numbers;

/**
 * RDR-025, "Restart": what a committee member that is stopped and started again with its stores kept gets back, and
 * after how long away it no longer does. Two measurements, on the harness's defaults: 33 levels an epoch, 12 epochs a
 * view, and no checkpoint in the life of a scene. The seat window is measured with a light load, the restarts from disk
 * with none. Their lines go to {@code target/choam-measurements/}. They assert only that every scene ran and has its
 * line; what the cluster did in a scene, a restart that fails included, is in the line. Times are this harness's, with
 * every member in one JVM; what Delos counts is epochs.
 * <p>
 * {@link #theSeatWindow} stops a committee member and starts it again after a downtime, longer and longer until no run
 * at a downtime keeps the seat, and then halves the interval between the last downtime at which every run kept it and
 * the first at which one did not, at each Fireflies gossip interval. A member <em>keeps its seat</em> when the view
 * that seated it is still the current one, a transaction is decided after f other committee members have been stopped,
 * so that the committee cannot decide without it, and it has not halted some seconds after its CHOAM started. The
 * downtime counts from the stop to the restart call, and the shortest one is the time Fireflies takes to remove the
 * stopped member; each line also says how long after the stop the member's CHOAM started and how many epochs behind it
 * was then. A member that lost its seat, where no member was stopped to put the seat to the test, is left running, and
 * its line says whether it is seated again in a later view and whether that seat counts.
 * <p>
 * {@link #restartFromDisk} starts a group of four with identities in files ({@link DiskIdentity}) and block stores in
 * files, and reads the identity back from disk at every restart, as a new process would: one member restarted, two of
 * four one after the other and both at once, and one member away until it halts, then stopped, started with empty
 * stores and waited for until it has a seat again. A stopped member's process is not stopped, and its files are closed
 * and opened again in this JVM.
 *
 * <pre>
 * lab-remote --host hellmini -c lab-mac-m --fetch simulation/target/choam-measurements -- ./mvnw -B test \
 *     -pl simulation -am -Dtest=RestartMeasurementTest -Dsurefire.failIfNoSpecifiedTests=false \
 *     -Dsurefire.rerunFailingTestsCount=0
 * </pre>
 * <p>
 * {@code -Drestart.runs} (3), {@code -Drestart.members} (5,7; the window only), {@code -Drestart.unitTimeouts} in
 * seconds (1,5), {@code -Drestart.viewGossips} in milliseconds (10,30; the window only), {@code -Drestart.epochs} as
 * levels,epochs (33,12), {@code -Drestart.downtimes} in seconds (0, then 4 doubling to 512),
 * {@code -Drestart.resolution} in seconds (1; the search also stops at an eighth of the downtime) and
 * {@code -Drestart.recheck} in seconds (10) narrow a run.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@Tag("performance-long")
class RestartMeasurementTest {

    private static final Duration INTERVAL = Duration.ofMillis(100);
    private static final int      PAYLOAD  = 512;

    private final int      runs    = RestartScene.runs();
    private final Duration recheck = Duration.ofSeconds(Integer.getInteger("restart.recheck", 10));

    /** What one trial of the window gave: its outcome and the epochs it was behind when its CHOAM started. */
    private record Trial(String outcome, int epochs) {
        boolean kept() {
            return outcome.equals("KEPT");
        }
    }

    /** One configuration of the window. */
    private record Window(int members, ChoamSettings settings, Duration viewGossip) {
        String name() {
            return "members=%d unitTimeout=%ds viewGossip=%dms".formatted(members, settings.unitTimeout().toSeconds(),
                                                                         viewGossip.toMillis());
        }
    }

    @Test
    @Timeout(value = 6, unit = TimeUnit.HOURS)
    void theSeatWindow(@WorkDirectory Path dir) throws Exception {
        var results = new MeasurementFile("restart-window.txt");
        var ladder = numbers("restart.downtimes", "0,4,8,16,32,64,128,256,512");
        var resolution = 1_000L * Integer.getInteger("restart.resolution", 1);
        for (var members : numbers("restart.members", "5,7")) {
            for (var timeout : numbers("restart.unitTimeouts", "1,5")) {
                for (var gossip : numbers("restart.viewGossips", "10,30")) {
                    var window = new Window(members, RestartScene.settings(timeout, "restart.epochs", "33,12"),
                                            Duration.ofMillis(gossip));
                    results.note("window config %s recheck=%ds %s".formatted(window.name(), recheck.toSeconds(),
                                                                            window.settings()));
                    search(dir, results, window, ladder, resolution);
                }
            }
        }
        results.assertComplete();
    }

    /** Run the ladder of downtimes, halve towards the edge, and note what was found. */
    private void search(Path dir, MeasurementFile results, Window window, List<Integer> ladder, long resolution)
    throws InterruptedException {
        var points = new TreeMap<Long, List<Trial>>();
        for (var seconds : ladder) {
            var trials = point(dir, results, window, 1_000L * seconds, points);
            if (trials.stream().noneMatch(Trial::kept)) {
                break;
            }
        }
        // halve between the longest downtime at which every run kept the seat and the next, at which one did not
        var lost = points.entrySet()
                         .stream()
                         .filter(e -> !e.getValue().stream().allMatch(Trial::kept))
                         .map(e -> e.getKey())
                         .findFirst();
        var kept = points.entrySet()
                         .stream()
                         .filter(e -> lost.isEmpty() || e.getKey() < lost.get())
                         .filter(e -> e.getValue().stream().allMatch(Trial::kept))
                         .map(e -> e.getKey())
                         .reduce((a, b) -> b);
        if (lost.isPresent() && kept.isPresent()) {
            var low = (long) kept.get();
            var high = (long) lost.get();
            while (high - low > Math.max(resolution, high / 8)) {
                var middle = (low + high) / 2;
                if (point(dir, results, window, middle, points).stream().allMatch(Trial::kept)) {
                    low = middle;
                } else {
                    high = middle;
                }
            }
        }
        results.note("window summary %s: %s | epochs behind when CHOAM started, as epochs=trials: %s".formatted(
        window.name(), summary(points), behind(points)));
    }

    private static String summary(TreeMap<Long, List<Trial>> points) {
        return points.entrySet()
                     .stream()
                     .map(e -> {
                         var trials = e.getValue();
                         return "%.1fs kept %d/%d (%s)".formatted(e.getKey() / 1_000.0,
                                                                 trials.stream().filter(Trial::kept).count(),
                                                                 trials.size(),
                                                                 trials.stream()
                                                                       .map(Trial::outcome)
                                                                       .collect(Collectors.joining("/")));
                     })
                     .collect(Collectors.joining("; "));
    }

    private static String behind(TreeMap<Long, List<Trial>> points) {
        var byOutcome = new TreeMap<String, TreeMap<Integer, Integer>>();
        points.values()
              .forEach(trials -> trials.forEach(t -> byOutcome.computeIfAbsent(t.outcome(), o -> new TreeMap<>())
                                                              .merge(t.epochs(), 1, Integer::sum)));
        return byOutcome.toString();
    }

    private List<Trial> point(Path dir, MeasurementFile results, Window window, long downtime,
                              TreeMap<Long, List<Trial>> points) throws InterruptedException {
        var trials = new ArrayList<Trial>();
        for (int run = 1; run <= runs; run++) {
            var at = dir.resolve("window-%d-%d-%d-%d-%d".formatted(window.members(), window.settings()
                                                                                            .unitTimeout()
                                                                                            .toSeconds(),
                                                                   window.viewGossip().toMillis(), downtime, run));
            var name = "window %s downtime=%.1fs run=%d".formatted(window.name(), downtime / 1_000.0, run);
            var trial = new ArrayList<Trial>();
            var ran = results.scene(name, () -> trial(at, window, downtime, trial));
            trials.add(ran ? trial.getFirst() : new Trial("BROKEN", -1));
        }
        points.put(downtime, trials);
        return trials;
    }

    private String trial(Path dir, Window window, long downtime, List<Trial> result) throws Exception {
        try (var ethereal = RestartScene.watchEpochs();
             var cluster = ChoamCluster.builder(dir)
                                       .members(window.members())
                                       .settings(window.settings())
                                       .viewGossip(window.viewGossip())
                                       .start();
             var scene = RestartScene.of(cluster, ethereal)) {
            var victim = scene.committee().get(1);
            var stopped = scene.stopInAnEpoch(victim);
            var submitter = scene.observer(victim);
            try (var load = new LoadDriver(cluster, () -> List.of(submitter), INTERVAL, PAYLOAD, 0)) {
                var removed = cluster.awaitViews(GUARD);
                var removedAfter = millisSince(stopped.at());
                Thread.sleep(Math.max(0, downtime - millisSince(stopped.at())));
                var away = millisSince(stopped.at());
                var elapsed = stopped.epochs();
                var viewChanged = !scene.view().equals(stopped.view());
                var restarted = scene.restart(victim, victim.member(), true);
                var startedAfter = millisSince(stopped.at());
                var elapsedThen = stopped.epochs(restarted.node());
                var viewChangedThen = !scene.view().equals(stopped.view());
                var after = scene.settle(restarted, stopped.view(), List.of(restarted.node()), recheck);
                result.add(new Trial(after.outcome(), elapsedThen));
                return ("committee=%d removed=%s in %dms away=%dms epochs=%d stoppedInEpoch=%d viewChangedWhileAway=%s "
                + "choamStartedAfter=%dms epochsAtStart=%d viewChangedByStart=%s; %s").formatted(
                scene.committee().size(), removed, removedAfter, away, elapsed, stopped.epoch(), viewChanged,
                startedAfter, elapsedThen, viewChangedThen, after);
            }
        }
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.HOURS)
    void restartFromDisk(@WorkDirectory Path dir) throws Exception {
        var results = new MeasurementFile("restart-disk.txt");
        for (var timeout : numbers("restart.unitTimeouts", "1,5")) {
            var settings = RestartScene.settings(timeout, "restart.epochs", "33,12");
            results.note("disk config members=4 viewGossip=%dms %s".formatted(ChoamCluster.DEFAULT_VIEWS.toMillis(),
                                                                            settings));
            for (int run = 1; run <= runs; run++) {
                var at = dir.resolve(timeout + "-" + run);
                var name = "disk unitTimeout=%ds run=%d".formatted(timeout, run);
                results.scene(name + " one", () -> disk(at.resolve("one"), settings, this::oneRestarted));
                results.scene(name + " two-in-turn", () -> disk(at.resolve("in-turn"), settings, this::twoInTurn));
                results.scene(name + " two-at-once", () -> disk(at.resolve("at-once"), settings, this::twoAtOnce));
                results.scene(name + " halted-then-wiped",
                              () -> disk(at.resolve("halted"), settings, this::haltedThenWiped));
            }
        }
        results.assertComplete();
    }

    @FunctionalInterface
    private interface DiskScene {
        String run(Disks disks) throws Exception;
    }

    private String disk(Path dir, ChoamSettings settings, DiskScene scene) throws Exception {
        try (var ethereal = RestartScene.watchEpochs(); var disks = Disks.start(dir, settings, ethereal)) {
            return scene.run(disks);
        }
    }

    private String oneRestarted(Disks disks) throws Exception {
        var scene = disks.scene;
        var victim = disks.node(0);
        var stopped = scene.stopInAnEpoch(victim);
        var removed = scene.cluster().awaitViews(GUARD);
        var removedAfter = millisSince(stopped.at());
        var away = millisSince(stopped.at());
        var elapsed = stopped.epochs();
        var restarted = scene.restart(victim, disks.reload(0), true);
        var startedAfter = millisSince(stopped.at());
        var elapsedThen = stopped.epochs(restarted.node());
        var after = scene.settle(restarted, stopped.view(), List.of(restarted.node()), recheck);
        return "removed=%s in %dms away=%dms epochs=%d choamStartedAfter=%dms epochsAtStart=%d; %s".formatted(
        removed, removedAfter, away, elapsed, startedAfter, elapsedThen, after);
    }

    private String twoInTurn(Disks disks) throws Exception {
        var scene = disks.scene;
        var first = disks.node(0);
        var stopped = scene.stopInAnEpoch(first);
        var removedFirst = scene.cluster().awaitViews(GUARD);
        var one = scene.restart(first, disks.reload(0), true);
        var followedFirst = scene.follow(one.node(), one.lines(), List.of(one.node()));
        var second = disks.node(1);
        var again = scene.stopInAnEpoch(second);
        var removedSecond = scene.cluster().awaitViews(GUARD);
        var secondAway = millisSince(again.at());
        var secondEpochs = again.epochs();
        var two = scene.restart(second, disks.reload(1), true);
        var startedAfter = millisSince(again.at());
        var epochsThen = again.epochs(two.node());
        // one of the two untouched members is stopped: the two restarted and the other one are a quorum of three
        var after = scene.settle(two, stopped.view(), List.of(one.node(), two.node()), recheck);
        return firstFailure(one) + ("removed=%s,%s first halted or in the others' epoch=%s; second away=%dms epochs=%d "
        + "choamStartedAfter=%dms epochsAtStart=%d; %s").formatted(removedFirst, removedSecond, followedFirst,
                                                                   secondAway, secondEpochs, startedAfter, epochsThen,
                                                                   after);
    }

    private String twoAtOnce(Disks disks) throws Exception {
        var scene = disks.scene;
        var cluster = scene.cluster();
        var first = disks.node(0);
        var second = disks.node(1);
        var witness = scene.observer(first, second);
        var stopped = scene.stopInAnEpoch(first);
        cluster.stop(second.index());
        var heightAtStop = height(witness);
        // a view of four does not fall to two: on a laptop it had removed neither after 60 s
        var removed = cluster.awaitViews(Duration.ofSeconds(10));
        var waited = millisSince(stopped.at());
        var halfDecided = cluster.firstDecided(witness, Duration.ofSeconds(5)) >= 0;
        var heightBefore = height(witness);
        var away = millisSince(stopped.at());
        var elapsed = stopped.epochs();
        var one = scene.restart(first, disks.reload(0), true);
        var two = scene.restart(second, disks.reload(1), true);
        var startedAfter = millisSince(stopped.at());
        var elapsedThen = stopped.epochs(one.node(), two.node());
        var after = scene.settle(two.since(one.at()), stopped.view(), List.of(one.node(), two.node()), recheck);
        return firstFailure(one) + ("removed=%s after %dms two of four decided=%s away=%dms epochs=%d both "
        + "choamStartedAfter=%dms epochsAtStart=%d height at the stop %d, before the restarts %d, at the end %d; "
        + "%s").formatted(
        removed, waited, halfDecided, away, elapsed, startedAfter, elapsedThen, heightAtStop, heightBefore,
        height(witness), after);
    }

    private static String firstFailure(RestartScene.Restarted first) {
        return first.failure() == null ? "" : "the first restart failed: " + first.failure() + "; ";
    }

    private String haltedThenWiped(Disks disks) throws Exception {
        var scene = disks.scene;
        var cluster = scene.cluster();
        var victim = disks.node(0);
        var witness = scene.observer(victim);
        var stopped = scene.stopInAnEpoch(victim);
        var removed = cluster.awaitViews(GUARD);
        // a member five epochs behind halts; seven on is past that wherever in its epoch it was stopped
        scene.whileEpochsOpen(() -> stopped.epochs() >= 7 || !scene.view().equals(stopped.view()));
        var away = millisSince(stopped.at());
        var elapsed = stopped.epochs();
        var viewEnded = !scene.view().equals(stopped.view());
        var back = scene.restart(victim, disks.reload(0), true);
        var startedAfter = millisSince(stopped.at());
        var elapsedThen = stopped.epochs(back.node());
        var halted = Utils.waitForCondition((int) GUARD.toMillis(), 20,
                                            () -> back.node().choam().halted().isPresent());
        var haltedAfter = millisSince(back.at());
        var report = ("removed=%s seven epochs reached=%s view ended=%s away=%dms epochs=%d choamStartedAfter=%dms "
        + "epochsAtStart=%d restarted from stores: ").formatted(removed, elapsed >= 7, viewEnded, away, elapsed,
                                                                startedAfter, elapsedThen);
        report += halted ? "halted=%s after %dms".formatted(back.node().choam().halted(), haltedAfter)
                         : "did not halt, committee %s, failure %s".formatted(RestartScene.role(back.node()),
                                                                             back.failure());

        var node = back.node();
        cluster.stop(node.index());
        var removedAgain = cluster.awaitViews(GUARD);
        var viewBefore = scene.view();
        var wiped = scene.restart(node, disks.reload(0), false);
        // it is a client of this view and opens no epoch: it follows when it applies what the others decide
        var next = cluster.firstDecided(witness, GUARD);
        var followed = next >= 0 && cluster.awaitApplied(List.of(wiped.node()), List.of(next), GUARD);
        var followedAfter = millisSince(wiped.at());
        // the log is read here, before the test of the new seat stops a member
        var seat = scene.seatAgain(List.of(wiped.node()), viewBefore, wiped.at());
        return report + "; wiped: removed=%s the log went on=%s it followed=%s after %dms %s".formatted(removedAgain,
                                                                                                      next >= 0,
                                                                                                      followed,
                                                                                                      followedAfter,
                                                                                                      seat);
    }

    /** A group of four, two of whose identities live in files. */
    private record Disks(ChoamCluster cluster, RestartScene scene, Path[] files, DiskIdentity[] open, List<Digest> ids,
                         List<DiskIdentity> loaded) implements AutoCloseable {

        static Disks start(Path dir, ChoamSettings settings, LogWatch ethereal) throws InterruptedException {
            var files = new Path[] { dir.resolve("first"), dir.resolve("second") };
            var open = new DiskIdentity[2];
            var builder = ChoamCluster.builder(dir).members(4).settings(settings);
            var loaded = new ArrayList<DiskIdentity>();
            try {
                for (int i = 0; i < 2; i++) {
                    open[i] = DiskIdentity.create(files[i], ChoamCluster.entropy(121 + i));
                    loaded.add(open[i]);
                    builder.diskMember(open[i]);
                }
                var cluster = builder.start();
                var ids = List.of(open[0].member().getId(), open[1].member().getId());
                return new Disks(cluster, RestartScene.of(cluster, ethereal), files, open, ids, loaded);
            } catch (Throwable failure) {
                loaded.forEach(d -> ChoamCluster.closeAfter(d, failure));
                throw failure;
            }
        }

        ChoamCluster.Node node(int which) {
            return cluster.nodeOf(ids.get(which));
        }

        /** Close the identity of a stopped member and read it again from its files. */
        ControlledIdentifierMember reload(int which) {
            open[which].close();
            loaded.remove(open[which]);
            open[which] = DiskIdentity.load(files[which], ChoamCluster.entropy(131 + which));
            loaded.add(open[which]);
            return open[which].member();
        }

        @Override
        public void close() {
            try {
                scene.close();
                cluster.close();
            } finally {
                loaded.forEach(DiskIdentity::close);
                loaded.clear();
            }
        }
    }
}
