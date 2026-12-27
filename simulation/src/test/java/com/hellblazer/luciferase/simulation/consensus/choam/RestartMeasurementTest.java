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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * RDR-025, "Restart": what a committee member that is stopped and started again with its stores kept gets back, and
 * after how long away it no longer does. Two measurements, on the harness's defaults (33 levels an epoch, 12 epochs a
 * view), with light load. Their lines go to {@code target/choam-measurements/}. They assert only that every scene ran;
 * what the cluster did in a scene, a restart that fails included, is in its line.
 * <p>
 * {@link #theSeatWindow} stops a committee member and starts it again after a downtime, longer and longer until no run
 * at a downtime keeps the seat, and then halves the interval between the last downtime at which every run kept it and
 * the first at which one did not. A member <em>keeps its seat</em> when the view that seated it is still the current
 * one, it has not halted, and a transaction is decided after f other committee members have been stopped, so that the
 * committee cannot decide without it. The downtime counts from the stop, and the shortest one is the time Fireflies
 * takes to remove the stopped member. A member that lost its seat, where no member was stopped to put the seat to the
 * test, is left running, and its line says whether it is seated again in a later view and whether that seat counts.
 * <p>
 * {@link #restartFromDisk} starts a group of four with identities in files ({@link DiskIdentity}) and block stores in
 * files, and reads the identity back from disk at every restart, as a new process would: one member restarted, two of
 * four one after the other and both at once, and one member away until it halts, then stopped, started with empty
 * stores and waited for until it has a seat again. A stopped member's process is not stopped, and its files are closed
 * and opened again in this JVM.
 *
 * <pre>
 * lab-remote --host hellmini -c lab-m --fetch simulation/target/choam-measurements -- ./mvnw -B test -pl simulation \
 *     -am -Dtest=RestartMeasurementTest -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.rerunFailingTestsCount=0
 * </pre>
 * <p>
 * {@code -Drestart.runs} (3), {@code -Drestart.members} (5,7; the window only), {@code -Drestart.unitTimeouts} in
 * seconds (1,5), {@code -Drestart.epochs} as levels,epochs (33,12), {@code -Drestart.downtimes} in seconds (0, then 4
 * doubling to 512) and {@code -Drestart.resolution} in seconds (1; the search also stops at an eighth of the downtime)
 * narrow a run.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@Tag("performance-long")
class RestartMeasurementTest {

    private static final Logger   log      = LoggerFactory.getLogger(RestartMeasurementTest.class);
    private static final Duration INTERVAL = Duration.ofMillis(100);
    private static final int      PAYLOAD  = 512;
    /** How long any one wait may take: a hang guard. */
    private static final Duration GUARD    = Duration.ofSeconds(60);
    /** How long a restarted member is watched to reach the others' epoch before its seat is put to the test anyway. */
    private static final Duration FOLLOW   = Duration.ofSeconds(20);
    private static final String   OPENED   = "new epoch created";
    private static final Pattern  EPOCH    = Pattern.compile("new epoch created: (\\d+) .*");

    private final int          runs  = Integer.getInteger("restart.runs", 3);
    private final List<String> lines = new ArrayList<>();
    private final List<String> broken = new ArrayList<>();

    @Test
    @Timeout(value = 6, unit = TimeUnit.HOURS)
    void theSeatWindow(@WorkDirectory Path dir) throws Exception {
        var results = output("restart-window.txt");
        var ladder = numbers("restart.downtimes", "0,4,8,16,32,64,128,256,512");
        var resolution = 1_000L * Integer.getInteger("restart.resolution", 1);
        for (var members : numbers("restart.members", "5,7")) {
            for (var timeout : numbers("restart.unitTimeouts", "1,5")) {
                var settings = settings(timeout);
                record(results, "window config members=%d %s".formatted(members, settings));
                var points = new TreeMap<Long, List<Trial>>();
                for (var seconds : ladder) {
                    var trials = point(dir, results, members, settings, 1_000L * seconds, points);
                    if (trials.stream().noneMatch(Trial::kept)) {
                        break;
                    }
                }
                // halve between the longest downtime at which every run kept the seat and the next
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
                        var trials = point(dir, results, members, settings, middle, points);
                        if (trials.stream().allMatch(Trial::kept)) {
                            low = middle;
                        } else {
                            high = middle;
                        }
                    }
                }
                record(results, "window summary members=%d unitTimeout=%ds: %s".formatted(members, timeout,
                                                                                          summary(points)));
            }
        }
        assertFalse(lines.isEmpty(), "nothing was measured");
        assertEquals(List.of(), broken, "scenes that did not run, see " + results);
    }

    private static String summary(TreeMap<Long, List<Trial>> points) {
        return points.entrySet()
                     .stream()
                     .map(e -> {
                         var trials = e.getValue();
                         return "%.1fs kept %d/%d (epochs %s, %s)".formatted(e.getKey() / 1_000.0,
                                                                            trials.stream().filter(Trial::kept).count(),
                                                                            trials.size(),
                                                                            trials.stream()
                                                                                  .map(t -> String.valueOf(t.epochs()))
                                                                                  .collect(Collectors.joining("/")),
                                                                            trials.stream()
                                                                                  .map(Trial::outcome)
                                                                                  .collect(Collectors.joining("/")));
                     })
                     .collect(Collectors.joining("; "));
    }

    /** What one trial of the window gave. */
    private record Trial(String outcome, int epochs) {
        boolean kept() {
            return outcome.equals("KEPT");
        }
    }

    private List<Trial> point(Path dir, Path results, int members, ChoamSettings settings, long downtime,
                              TreeMap<Long, List<Trial>> points) throws Exception {
        var trials = new ArrayList<Trial>();
        for (int run = 1; run <= runs; run++) {
            var at = dir.resolve("window-%d-%d-%d-%d".formatted(members, settings.unitTimeout().toSeconds(), downtime,
                                                                run));
            var name = "window members=%d unitTimeout=%ds downtime=%.1fs run=%d".formatted(members,
                                                                                         settings.unitTimeout()
                                                                                                 .toSeconds(),
                                                                                         downtime / 1_000.0, run);
            try {
                trials.add(window(at, members, settings, downtime, name, results));
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception | AssertionError e) {
                broken(results, name, e);
                trials.add(new Trial("BROKEN", -1));
            }
        }
        points.put(downtime, trials);
        return trials;
    }

    private Trial window(Path dir, int members, ChoamSettings settings, long downtime, String name, Path results)
    throws Exception {
        try (var ethereal = LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", OPENED);
             var cluster = ChoamCluster.builder(dir).members(members).settings(settings).start()) {
            var scene = Scene.of(cluster, ethereal);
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
                var after = scene.settle(restarted, stopped.view(), List.of(restarted.node()));
                record(results, ("%s: committee=%d removed=%s in %dms away=%dms epochs=%d stoppedInEpoch=%d "
                + "viewChangedWhileAway=%s; %s").formatted(name, scene.committee().size(), removed, removedAfter, away,
                                                          elapsed, stopped.epoch(), viewChanged, after));
                return new Trial(after.outcome(), elapsed);
            }
        }
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.HOURS)
    void restartFromDisk(@WorkDirectory Path dir) throws Exception {
        var results = output("restart-disk.txt");
        for (var timeout : numbers("restart.unitTimeouts", "1,5")) {
            var settings = settings(timeout);
            record(results, "disk config members=4 %s".formatted(settings));
            for (int run = 1; run <= runs; run++) {
                var at = dir.resolve(timeout + "-" + run);
                var name = "disk unitTimeout=%ds run=%d".formatted(timeout, run);
                disk(at.resolve("one"), settings, name + " one", results, this::oneRestarted);
                disk(at.resolve("in-turn"), settings, name + " two-in-turn", results, this::twoInTurn);
                disk(at.resolve("at-once"), settings, name + " two-at-once", results, this::twoAtOnce);
                disk(at.resolve("halted"), settings, name + " halted-then-wiped", results, this::haltedThenWiped);
            }
        }
        assertFalse(lines.isEmpty(), "nothing was measured");
        assertEquals(List.of(), broken, "scenes that did not run, see " + results);
    }

    @FunctionalInterface
    private interface DiskScene {
        String run(Disks disks) throws Exception;
    }

    private void disk(Path dir, ChoamSettings settings, String name, Path results, DiskScene scene) throws Exception {
        try (var ethereal = LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", OPENED);
             var disks = Disks.start(dir, settings, ethereal)) {
            record(results, name + ": " + scene.run(disks));
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception | AssertionError e) {
            broken(results, name, e);
        }
    }

    private String oneRestarted(Disks disks) throws Exception {
        var scene = disks.scene;
        var victim = disks.node(0);
        var stopped = scene.stopInAnEpoch(victim);
        var removed = scene.cluster.awaitViews(GUARD);
        var removedAfter = millisSince(stopped.at());
        var elapsed = stopped.epochs();
        var restarted = scene.restart(victim, disks.reload(0), true);
        var after = scene.settle(restarted, stopped.view(), List.of(restarted.node()));
        return "removed=%s in %dms epochs=%d; %s".formatted(removed, removedAfter, elapsed, after);
    }

    private String twoInTurn(Disks disks) throws Exception {
        var scene = disks.scene;
        var first = disks.node(0);
        var stopped = scene.stopInAnEpoch(first);
        var removedFirst = scene.cluster.awaitViews(GUARD);
        var one = scene.restart(first, disks.reload(0), true);
        var followedFirst = scene.follow(one.node(), one.lines(), List.of(one.node()), FOLLOW);
        var second = disks.node(1);
        var again = scene.stopInAnEpoch(second);
        var removedSecond = scene.cluster.awaitViews(GUARD);
        var secondAway = again.epochs();
        var two = scene.restart(second, disks.reload(1), true);
        // one of the two untouched members is stopped: the two restarted and the other one are a quorum of three
        var after = scene.settle(two, stopped.view(), List.of(one.node(), two.node()));
        return firstFailure(one) + ("removed=%s,%s first halted or in the others' epoch=%s second away epochs=%d; "
        + "%s").formatted(removedFirst, removedSecond, followedFirst, secondAway, after);
    }

    private String twoAtOnce(Disks disks) throws Exception {
        var scene = disks.scene;
        var first = disks.node(0);
        var second = disks.node(1);
        var stopped = scene.stopInAnEpoch(first);
        scene.cluster.stop(second.index());
        // a view of four does not fall to two: on a laptop it had removed neither after 60 s
        var removed = scene.cluster.awaitViews(Duration.ofSeconds(10));
        var waited = millisSince(stopped.at());
        var witness = scene.observer(first, second);
        var height = height(witness);
        var halfDecided = scene.cluster.firstDecided(witness, Duration.ofSeconds(5)) >= 0;
        var elapsed = stopped.epochs();
        var away = millisSince(stopped.at());
        var one = scene.restart(first, disks.reload(0), true);
        var two = scene.restart(second, disks.reload(1), true);
        var after = scene.settle(two.since(one.at()), stopped.view(), List.of(one.node(), two.node()));
        return firstFailure(one) + ("removed=%s after %dms two of four decided=%s away=%dms epochs=%d height at the "
        + "stop %d, at the end %d; %s").formatted(removed, waited, halfDecided, away, elapsed, height, height(witness),
                                                  after);
    }

    private static String firstFailure(Restarted first) {
        return first.failure() == null ? ""
        : "the first restart failed: " + first.failure().replaceAll("\\s+", " ") + "; ";
    }

    private String haltedThenWiped(Disks disks) throws Exception {
        var scene = disks.scene;
        var victim = disks.node(0);
        var witness = scene.observer(victim);
        var stopped = scene.stopInAnEpoch(victim);
        var removed = scene.cluster.awaitViews(GUARD);
        // a member five epochs behind halts; seven on is past that wherever in its epoch it was stopped
        var far = scene.whileEpochsOpen(() -> stopped.epochs() >= 7 || !scene.view().equals(stopped.view()));
        var away = millisSince(stopped.at());
        var elapsed = stopped.epochs();
        var back = scene.restart(victim, disks.reload(0), true);
        var halted = Utils.waitForCondition((int) GUARD.toMillis(), 20,
                                            () -> back.node().choam().halted().isPresent());
        var haltedAfter = millisSince(back.at());
        var report = "removed=%s held until seven epochs=%s away=%dms epochs=%d viewChanged=%s restarted from stores: "
        .formatted(removed, far, away, elapsed, !scene.view().equals(stopped.view()));
        report += halted ? "halted=%s after %dms".formatted(back.node().choam().halted(), haltedAfter)
                         : "did not halt, committee %s, failure %s".formatted(role(back.node()), back.failure());

        var node = back.node();
        scene.cluster.stop(node.index());
        var removedAgain = scene.cluster.awaitViews(GUARD);
        var viewBefore = scene.view();
        var wiped = scene.restart(node, disks.reload(0), false);
        // it is a client of this view and opens no epoch: it follows when it applies what the others decide
        var next = scene.cluster.firstDecided(witness, GUARD);
        var followed = next >= 0 && scene.cluster.awaitApplied(List.of(wiped.node()), List.of(next), GUARD);
        var followedAfter = millisSince(wiped.at());
        var seat = scene.seatAgain(List.of(wiped.node()), viewBefore, wiped.at());
        var decided = scene.cluster.firstDecided(witness, GUARD) >= 0;
        return report + "; wiped: removed=%s followed=%s after %dms %s, the log went on=%s".formatted(removedAgain,
                                                                                                    followed,
                                                                                                    followedAfter,
                                                                                                    seat, decided);
    }

    /** A group of four, two of whose identities live in files. */
    private record Disks(ChoamCluster cluster, Scene scene, Path[] files, DiskIdentity[] open, List<Digest> ids,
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
                return new Disks(cluster, Scene.of(cluster, ethereal), files, open, ids, loaded);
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
                cluster.close();
            } finally {
                loaded.forEach(DiskIdentity::close);
                loaded.clear();
            }
        }
    }

    /** A member as it was stopped. */
    private record Stopped(Scene scene, long at, Digest view, int epoch, Map<Integer, Integer> opened) {

        /** How many epochs the running member that opened the most of them has opened since. */
        int epochs() {
            return scene.cluster.running()
                                .stream()
                                .mapToInt(n -> scene.opened(n).size() - opened.getOrDefault(n.index(), 0))
                                .max()
                                .orElse(0);
        }
    }

    /** A member as it was started again, and the number of epoch lines it had logged before. */
    private record Restarted(ChoamCluster.Node node, long at, int lines, String failure) {
        Restarted since(long earlier) {
            return new Restarted(node, earlier, lines, failure);
        }
    }

    /** What became of a restarted member. */
    private record After(String outcome, String text) {
        @Override
        public String toString() {
            return "outcome=" + outcome + " " + text;
        }
    }

    /** A running cluster with the committee it started with. */
    private record Scene(ChoamCluster cluster, LogWatch ethereal, List<ChoamCluster.Node> committee) {

        static Scene of(ChoamCluster cluster, LogWatch ethereal) {
            var committee = cluster.nodes().stream().filter(RestartMeasurementTest::seated).toList();
            if (committee.size() < 4) {
                throw new AssertionError("A committee of " + committee.size() + ": " + cluster.states());
            }
            // -1 is no identifier of the load's or of a probe's
            if (!cluster.submitUntilApplied(cluster.running(), cluster.running(), List.of(-1L), GUARD)) {
                throw new AssertionError("Nothing is decided at the start: " + cluster.states());
            }
            return new Scene(cluster, ethereal, committee);
        }

        /** How many committee members the committee can do without. */
        int tolerated() {
            return (committee.size() - 1) / 3;
        }

        /** A running node to watch and to submit through, none of these: one outside the committee if there is one. */
        ChoamCluster.Node observer(ChoamCluster.Node... not) {
            var excluded = Arrays.stream(not).map(n -> n.member().getId()).toList();
            var candidates = cluster.nodes()
                                    .stream()
                                    .filter(n -> !excluded.contains(n.member().getId()) && !n.stopped())
                                    .toList();
            return candidates.stream()
                             .filter(n -> committee.stream().noneMatch(c -> c.index() == n.index()))
                             .findFirst()
                             .orElseGet(candidates::getLast);
        }

        List<String> opened(ChoamCluster.Node node) {
            var on = "on: " + node.member().getId();
            return ethereal.containing(OPENED).stream().filter(m -> m.contains(on)).toList();
        }

        /** The epoch in the line the node logged last, counting only lines after the first {@code skip}; -1 if none. */
        int epoch(ChoamCluster.Node node, int skip) {
            var lines = opened(node);
            if (lines.size() <= skip) {
                return -1;
            }
            var match = EPOCH.matcher(lines.getLast());
            return match.matches() ? Integer.parseInt(match.group(1)) : -1;
        }

        /** The view of the first committee member that is still running. */
        Digest view() {
            return committee.stream()
                            .map(c -> cluster.node(c.index()))
                            .filter(n -> !n.stopped() && n.choam().getViewId() != null)
                            .reduce((a, b) -> b)
                            .orElseThrow()
                            .choam()
                            .getViewId();
        }

        /** The epoch of a running committee member that is none of these; a client opens none. */
        int othersEpoch(List<ChoamCluster.Node> not) {
            var excluded = not.stream().map(ChoamCluster.Node::index).toList();
            return committee.stream()
                            .map(c -> cluster.node(c.index()))
                            .filter(n -> !n.stopped() && !excluded.contains(n.index()))
                            .mapToInt(n -> epoch(n, 0))
                            .max()
                            .orElse(-1);
        }

        /** Stop the member just after it has opened an epoch. */
        Stopped stopInAnEpoch(ChoamCluster.Node node) {
            var from = opened(node).size();
            if (!Utils.waitForCondition((int) GUARD.toMillis(), 5, () -> opened(node).size() > from)) {
                throw new AssertionError("No epoch opened: " + cluster.states());
            }
            var view = node.choam().getViewId();
            var at = System.nanoTime();
            var counts = cluster.nodes()
                                .stream()
                                .collect(Collectors.toMap(ChoamCluster.Node::index, n -> opened(n).size()));
            var epoch = epoch(node, 0);
            cluster.stop(node.index());
            return new Stopped(this, at, view, epoch, counts);
        }

        Restarted restart(ChoamCluster.Node node,
                          ControlledIdentifierMember member,
                          boolean keepStores) throws InterruptedException {
            var before = opened(node).size();
            var at = System.nanoTime();
            try {
                var started = keepStores ? cluster.restartFromStores(node.index(), member)
                                         : cluster.restart(node.index(), member);
                return new Restarted(started, at, before, null);
            } catch (AssertionError e) {
                return new Restarted(cluster.node(node.index()), at, before, e.getMessage());
            }
        }

        /**
         * Whether, within the time, the node halts or has opened an epoch, among those logged after the first
         * {@code skip}, no more than one behind the others'.
         */
        boolean follow(ChoamCluster.Node node, int skip, List<ChoamCluster.Node> back, Duration within) {
            return Utils.waitForCondition((int) within.toMillis(), 20, () -> {
                if (node.choam().halted().isPresent()) {
                    return true;
                }
                var mine = epoch(node, skip);
                return mine >= 0 && mine >= othersEpoch(back) - 1;
            });
        }

        /**
         * See what a restarted member gets: whether it halts, how soon it follows, and, when it is still seated in the
         * view it left, whether a transaction is decided with f other committee members stopped, so that it takes the
         * restarted ones to decide it.
         */
        After settle(Restarted restarted, Digest viewLeft, List<ChoamCluster.Node> back) {
            if (restarted.failure() != null) {
                return new After("RESTART_FAILED", "failure=" + restarted.failure().replaceAll("\\s+", " "));
            }
            var node = restarted.node();
            var admitted = cluster.awaitViews(GUARD);
            var settled = follow(node, restarted.lines(), back, FOLLOW);
            var settledAfter = millisSince(restarted.at());
            // one epoch more before the seat is put to the test: a member that is going to halt may not have yet
            if (viewLeft.equals(view()) && seated(node)) {
                var from = opened(node).size();
                Utils.waitForCondition((int) FOLLOW.toMillis(), 20,
                                       () -> anyHalted(back) || opened(node).size() > from);
            }
            var sameView = viewLeft.equals(view()) && viewLeft.equals(node.choam().getViewId());
            var witness = observer(back.toArray(ChoamCluster.Node[]::new));
            var seatedBack = back.stream().allMatch(RestartMeasurementTest::seated);
            var putToTheTest = sameView && seatedBack && !anyHalted(back);
            if (putToTheTest) {
                var excluded = back.stream().map(ChoamCluster.Node::index).toList();
                committee.stream()
                         .map(c -> cluster.node(c.index()))
                         .filter(n -> !n.stopped() && !excluded.contains(n.index()) && n.index() != witness.index())
                         .limit(tolerated())
                         .forEach(n -> n.choam().stop());
            }
            var decided = decides(witness, back);
            var decidedAfter = millisSince(restarted.at());
            var halted = back.stream().map(n -> n.choam().halted()).toList();
            String outcome;
            if (halted.stream().anyMatch(OptionalInt::isPresent)) {
                outcome = "HALTED";
            } else if (!sameView) {
                outcome = "VIEW_ENDED";
            } else if (!seatedBack) {
                outcome = "NO_SEAT";
            } else {
                outcome = decided ? "KEPT" : "NOT_COUNTING";
            }
            var text = ("admitted=%s halted or in the others' epoch=%s after %dms committee=%s view same=%s halted=%s "
            + "decided%s=%s after %dms").formatted(admitted, settled, settledAfter,
                                                   back.stream().map(RestartMeasurementTest::role).toList(), sameView,
                                                   halted, putToTheTest ? " needing the seat" : "", decided,
                                                   decidedAfter);
            // left to run, does a member that lost its seat get one again? Not asked where members were stopped to put
            // the seat to the test: no view would follow
            if (!outcome.equals("KEPT") && !putToTheTest) {
                text += "; left running: " + seatAgain(back, viewLeft, restarted.at());
            }
            return new After(outcome, text);
        }

        /**
         * Wait, through up to ten more views, until each of these members is on the committee of a view other than the
         * one given, and then see whether something is decided with f other members of that committee stopped.
         */
        String seatAgain(List<ChoamCluster.Node> back, Digest left, long since) {
            var views = new ArrayList<Digest>();
            var seatedInOne = new AtomicBoolean();
            whileEpochsOpen(() -> {
                var view = view();
                if (view.equals(left)) {
                    return false;
                }
                if (!views.contains(view)) {
                    views.add(view);
                }
                // in the view the others are in: a member on its way there has none, or an old one
                seatedInOne.set(back.stream().allMatch(n -> seated(n) && view.equals(n.choam().getViewId())));
                return seatedInOne.get() || views.size() > 10;
            });
            var seated = seatedInOne.get();
            var after = millisSince(since);
            var counts = false;
            if (seated) {
                // the same test as in the view it left, among the members of the view it is seated in now
                var excluded = back.stream().map(ChoamCluster.Node::index).toList();
                var witness = observer(back.toArray(ChoamCluster.Node[]::new));
                cluster.running()
                       .stream()
                       .filter(RestartMeasurementTest::seated)
                       .filter(n -> !excluded.contains(n.index()) && n.index() != witness.index())
                       .limit(tolerated())
                       .forEach(n -> n.choam().stop());
                counts = cluster.firstDecided(witness, GUARD) >= 0;
            }
            return "seat again=%s after %dms, %d new views, decided needing the seat=%s, halted() then %s".formatted(
            seated, after, views.size(), counts, back.stream().map(n -> n.choam().halted()).toList());
        }

        /** Whether the witness decides something before the guard is up; not waited for once one of them halts. */
        private boolean decides(ChoamCluster.Node witness, List<ChoamCluster.Node> back) {
            var deadline = System.nanoTime() + GUARD.toNanos();
            while (System.nanoTime() < deadline) {
                if (cluster.firstDecided(witness, Duration.ofSeconds(2)) >= 0) {
                    return true;
                }
                if (anyHalted(back)) {
                    return false;
                }
            }
            return false;
        }

        /**
         * Wait for the condition while epochs go on being opened: the guard is on the time without a new one, so that a
         * wait of several views is not cut short.
         *
         * @return false if no epoch was opened for the guard's time
         */
        boolean whileEpochsOpen(BooleanSupplier condition) {
            var count = -1;
            var since = System.nanoTime();
            while (!condition.getAsBoolean()) {
                var now = ethereal.containing(OPENED).size();
                if (now != count) {
                    count = now;
                    since = System.nanoTime();
                } else if (System.nanoTime() - since > GUARD.toNanos()) {
                    return false;
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted", e);
                }
            }
            return true;
        }
    }

    private static ChoamSettings settings(int unitTimeout) {
        var epochs = numbers("restart.epochs", "33,12");
        return ChoamSettings.standard()
                            .withEpochs(epochs.get(0), epochs.get(1))
                            .withUnitTimeout(Duration.ofSeconds(unitTimeout));
    }

    private static boolean anyHalted(List<ChoamCluster.Node> nodes) {
        return nodes.stream().anyMatch(n -> n.choam().halted().isPresent());
    }

    private static boolean seated(ChoamCluster.Node node) {
        return node.choam().logState().contains("committee: Associate");
    }

    private static String role(ChoamCluster.Node node) {
        var state = node.choam().logState();
        return state.contains("committee: Associate") ? "Associate"
                                                      : state.contains("committee: Client") ? "Client" : "other";
    }

    private static long height(ChoamCluster.Node node) {
        return RejoinScenario.height(node);
    }

    private static long millisSince(long nanos) {
        return (System.nanoTime() - nanos) / 1_000_000;
    }

    private static List<Integer> numbers(String property, String otherwise) {
        return Arrays.stream(System.getProperty(property, otherwise).split(",")).map(Integer::valueOf).toList();
    }

    /** Written after every line, so that a run that dies leaves the ones before it. */
    private void record(Path file, String line) throws IOException {
        lines.add(line);
        log.info(line);
        Files.write(file, lines);
    }

    private void broken(Path file, String name, Throwable failure) throws IOException {
        log.error("{} did not run", name, failure);
        broken.add(name);
        record(file, "%s: did not run: %s".formatted(name, String.valueOf(failure).replaceAll("\\s+", " ")));
    }

    private static Path output(String file) throws IOException {
        var out = Path.of("target", "choam-measurements");
        Files.createDirectories(out);
        var path = out.resolve(file);
        Files.deleteIfExists(path);
        return path;
    }
}
