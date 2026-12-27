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

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * What the restart measurements of RDR-025 do to a running cluster: stop a member, start it again, and see what it
 * gets. A scene keeps the committee the cluster started with, and reads each member's epochs from what Ethereal logs.
 * It follows each member it has started again until it is closed, which is before the cluster is. A member holds a seat
 * when its committee state is Associate and its {@code halted()} is empty.
 *
 * @author hal.hildebrand
 */
final class RestartScene implements AutoCloseable {

    /** How long any one wait may take: a hang guard. */
    static final         Duration GUARD  = Duration.ofSeconds(60);
    /** How long a restarted member is watched to reach the others' epoch before its seat is put to the test anyway. */
    private static final Duration FOLLOW = Duration.ofSeconds(20);
    static final         String   OPENED = "new epoch created";
    private static final Pattern  EPOCH  = Pattern.compile("new epoch created: (\\d+) .*");

    /** A member as it was stopped. */
    record Stopped(RestartScene scene, long at, Digest view, int epoch, long height, Map<Integer, Integer> opened) {

        /**
         * How many epochs the running member that opened the most of them has opened since, not counting these, which
         * have been started again and may open the ones they missed once more.
         */
        int epochs(ChoamCluster.Node... not) {
            var excluded = Arrays.stream(not).map(ChoamCluster.Node::index).toList();
            return scene.cluster.running()
                                .stream()
                                .filter(n -> !excluded.contains(n.index()))
                                .mapToInt(n -> scene.opened(n).size() - opened.getOrDefault(n.index(), 0))
                                .max()
                                .orElse(0);
        }
    }

    /**
     * A member as it was started again.
     *
     * @param node    the new node
     * @param at      when the restart was asked for
     * @param started when it returned, which is when the member's CHOAM started
     * @param lines   the epoch lines the member had logged before
     * @param failure why it could not be started, or null
     */
    record Restarted(ChoamCluster.Node node, long at, long started, int lines, String failure) {
        Restarted since(long earlier) {
            return new Restarted(node, earlier, started, lines, failure);
        }
    }

    /** What became of a restarted member. */
    record After(String outcome, String text) {
        @Override
        public String toString() {
            return "outcome=" + outcome + " " + text;
        }
    }

    /** The halts seen in a set of members, each with the time it was first seen. A halt is gone in the next view. */
    private static final class Halts {
        private final List<ChoamCluster.Node> members;
        private final long                    since;
        private final Map<Integer, String>    seen = new LinkedHashMap<>();

        private Halts(List<ChoamCluster.Node> members, long since) {
            this.members = members;
            this.since = since;
        }

        private boolean any() {
            for (var member : members) {
                member.choam()
                      .halted()
                      .ifPresent(epoch -> seen.putIfAbsent(member.index(),
                                                           "epoch %d seen after %dms".formatted(epoch,
                                                                                                millisSince(since))));
            }
            return !seen.isEmpty();
        }

        @Override
        public String toString() {
            return seen.values().toString();
        }
    }

    /**
     * Looks at a restarted member every 20 ms until it is stopped or the scene is closed: the views it holds a seat in,
     * those in which its committee state alone says Associate, and a halt, each with when it was first seen. What a
     * scene reads later, it may read long after.
     */
    private static final class Watch implements Runnable {
        private final    ChoamCluster.Node node;
        private final    Map<Digest, Long> seats     = new ConcurrentHashMap<>();
        private final    Map<Digest, Long> associate = new ConcurrentHashMap<>();
        private volatile long              haltedAt;
        private volatile int               haltedEpoch = -1;
        private          Thread            thread;

        private Watch(ChoamCluster.Node node) {
            this.node = node;
        }

        @Override
        public void run() {
            while (!node.stopped()) {
                var halted = node.choam().halted();
                if (halted.isPresent() && haltedEpoch < 0) {
                    haltedAt = System.nanoTime();
                    haltedEpoch = halted.getAsInt();
                }
                var view = node.choam().getViewId();
                if (view != null) {
                    if (seated(node)) {
                        seats.putIfAbsent(view, System.nanoTime());
                    }
                    if (saysAssociate(node)) {
                        associate.putIfAbsent(view, System.nanoTime());
                    }
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    private final Map<Integer, Watch>     watches = new ConcurrentHashMap<>();
    private final List<Thread>            threads = new ArrayList<>();
    private final ChoamCluster            cluster;
    private final LogWatch                ethereal;
    private final List<ChoamCluster.Node> committee;

    private RestartScene(ChoamCluster cluster, LogWatch ethereal, List<ChoamCluster.Node> committee) {
        this.cluster = cluster;
        this.ethereal = ethereal;
        this.committee = committee;
    }

    /** Watch the epochs from before the cluster is started, and close with the cluster. */
    static LogWatch watchEpochs() {
        return LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", OPENED);
    }

    /** Read the committee of a started cluster, and see that it decides. */
    static RestartScene of(ChoamCluster cluster, LogWatch ethereal) {
        var committee = cluster.nodes().stream().filter(RestartScene::seated).toList();
        if (committee.size() < 4) {
            throw new AssertionError("A committee of " + committee.size() + ": " + cluster.states());
        }
        // -1 is no identifier of a load's or of a probe's
        if (!cluster.submitUntilApplied(cluster.running(), cluster.running(), List.of(-1L), GUARD)) {
            throw new AssertionError("Nothing is decided at the start: " + cluster.states());
        }
        return new RestartScene(cluster, ethereal, committee);
    }

    ChoamCluster cluster() {
        return cluster;
    }

    @Override
    public void close() {
        threads.forEach(Thread::interrupt);
        for (var thread : threads) {
            try {
                thread.join(Duration.ofSeconds(5));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void watch(ChoamCluster.Node node) {
        var watch = new Watch(node);
        watches.put(node.index(), watch);
        watch.thread = Thread.ofVirtual().name("restart-watch-" + node.index()).start(watch);
        threads.add(watch.thread);
    }

    /** When the member was first seen halted, counting from {@code since}. */
    String haltSeen(ChoamCluster.Node node, long since) {
        var watch = watches.get(node.index());
        if (watch == null || watch.haltedEpoch < 0) {
            return "never";
        }
        return "at epoch %d, first seen %dms".formatted(watch.haltedEpoch, (watch.haltedAt - since) / 1_000_000);
    }

    /**
     * When the last of these members was first seen in a view other than the one given, if each has been: in the views
     * a watch recorded for the reading asked for.
     */
    private OptionalLong firstSeen(List<ChoamCluster.Node> back, Digest left,
                                   Function<Watch, Map<Digest, Long>> reading) {
        var last = OptionalLong.empty();
        for (var node : back) {
            var watch = watches.get(node.index());
            var first = watch == null ? OptionalLong.empty()
                                      : reading.apply(watch)
                                                   .entrySet()
                                                   .stream()
                                                   .filter(e -> !e.getKey().equals(left))
                                                   .mapToLong(Map.Entry::getValue)
                                                   .min();
            if (first.isEmpty()) {
                return first;
            }
            if (last.isEmpty() || first.getAsLong() - last.getAsLong() > 0) {
                last = first;
            }
        }
        return last;
    }

    List<ChoamCluster.Node> committee() {
        return committee;
    }

    /** How many committee members the committee can do without. */
    int tolerated() {
        return (committee.size() - 1) / 3;
    }

    /** A running node to watch and to submit through, none of these: one outside the committee if there is one. */
    ChoamCluster.Node observer(ChoamCluster.Node... not) {
        var excluded = Arrays.stream(not).map(ChoamCluster.Node::index).toList();
        var candidates = cluster.running().stream().filter(n -> !excluded.contains(n.index())).toList();
        return candidates.stream()
                         .filter(n -> committee.stream().noneMatch(c -> c.index() == n.index()))
                         .findFirst()
                         .orElseGet(candidates::getLast);
    }

    /** The view of the last committee member, in node order, that is running and has one. */
    Digest view() {
        return committee.stream()
                        .map(c -> cluster.node(c.index()))
                        .filter(n -> !n.stopped() && n.choam().getViewId() != null)
                        .reduce((a, b) -> b)
                        .orElseThrow()
                        .choam()
                        .getViewId();
    }

    private List<String> opened(ChoamCluster.Node node) {
        var on = "on: " + node.member().getId();
        return ethereal.containing(OPENED).stream().filter(m -> m.contains(on)).toList();
    }

    /** The epoch in the line the node logged last, counting only lines after the first {@code skip}; -1 if none. */
    private int epoch(ChoamCluster.Node node, int skip) {
        var lines = opened(node);
        if (lines.size() <= skip) {
            return -1;
        }
        var match = EPOCH.matcher(lines.getLast());
        return match.matches() ? Integer.parseInt(match.group(1)) : -1;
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
        return stop(node, () -> cluster.stop(node.index()));
    }

    /** Stop only the member's CHOAM, at once; it stays in the view. */
    Stopped stopChoam(ChoamCluster.Node node) {
        return stop(node, () -> node.choam().stop());
    }

    private Stopped stop(ChoamCluster.Node node, Runnable stopping) {
        var view = node.choam().getViewId();
        var at = System.nanoTime();
        var counts = cluster.nodes()
                            .stream()
                            .collect(Collectors.toMap(ChoamCluster.Node::index, n -> opened(n).size()));
        var epoch = epoch(node, 0);
        var height = height(node);
        stopping.run();
        return new Stopped(this, at, view, epoch, height, counts);
    }

    /** Start a stopped member again, from its stores or with empty ones. */
    Restarted restart(ChoamCluster.Node node, ControlledIdentifierMember member, boolean keepStores)
    throws InterruptedException {
        var before = opened(node).size();
        var at = System.nanoTime();
        try {
            var started = keepStores ? cluster.restartFromStores(node.index(), member)
                                     : cluster.restart(node.index(), member);
            watch(started);
            return new Restarted(started, at, System.nanoTime(), before, null);
        } catch (AssertionError e) {
            return new Restarted(cluster.node(node.index()), at, System.nanoTime(), before,
                                 e.getMessage().replaceAll("\\s+", " "));
        }
    }

    /**
     * Whether, within the time, the node halts or has opened an epoch, among those logged after the first {@code skip},
     * no more than one behind the others'.
     */
    boolean follow(ChoamCluster.Node node, int skip, List<ChoamCluster.Node> back) {
        return Utils.waitForCondition((int) FOLLOW.toMillis(), 20, () -> {
            if (node.choam().halted().isPresent()) {
                return true;
            }
            var mine = epoch(node, skip);
            return mine >= 0 && mine >= othersEpoch(back) - 1;
        });
    }

    /**
     * See what a restarted member gets: whether it halts, how soon it follows, and, when it is still seated in the view
     * it left, whether a transaction is decided with f other committee members stopped, so that it takes the restarted
     * ones to decide it. A member that kept its seat is one the transaction was decided with, in the view it left, and
     * that has not halted by {@code recheck} after its CHOAM started.
     *
     * @param back the members that have been started again, the one given in {@code restarted} among them
     */
    After settle(Restarted restarted, Digest viewLeft, List<ChoamCluster.Node> back, Duration recheck) {
        if (restarted.failure() != null) {
            return new After("RESTART_FAILED", "failure=" + restarted.failure());
        }
        var node = restarted.node();
        var halts = new Halts(back, restarted.started());
        var admitted = cluster.awaitViews(GUARD);
        var settled = follow(node, restarted.lines(), back);
        var settledAfter = millisSince(restarted.at());
        // one epoch more before the seat is put to the test: a member that is going to halt may not have yet
        if (viewLeft.equals(view()) && seated(node)) {
            var from = opened(node).size();
            Utils.waitForCondition((int) FOLLOW.toMillis(), 20, () -> halts.any() || opened(node).size() > from);
        }
        var sameView = viewLeft.equals(view()) && viewLeft.equals(node.choam().getViewId());
        var witness = observer(back.toArray(ChoamCluster.Node[]::new));
        var seatedBack = back.stream().allMatch(RestartScene::seated);
        String notAsked = null;
        if (!halts.any() && sameView && seatedBack) {
            notAsked = stopWhatCanBeDoneWithout(back, witness);
        }
        var asked = !halts.any() && sameView && seatedBack && notAsked == null;
        var decided = decides(witness, halts);
        var decidedAfter = millisSince(restarted.at());
        var sameViewThen = sameView && viewLeft.equals(view());
        if (asked && decided) {
            // a halt has been seen several seconds after the restart, later than the decision can come
            var left = recheck.minusNanos(System.nanoTime() - restarted.started());
            Utils.waitForCondition((int) Math.max(0, left.toMillis()), 20, halts::any);
        }
        var halted = halts.any();
        String outcome;
        if (halted) {
            outcome = "HALTED";
        } else if (!sameViewThen) {
            outcome = "VIEW_ENDED";
        } else if (!seatedBack) {
            outcome = "NO_SEAT";
        } else if (!asked) {
            outcome = "NOT_ASKED";
        } else {
            outcome = decided ? "KEPT" : "NOT_COUNTING";
        }
        var text = ("admitted=%s halted or in the others' epoch=%s after %dms committee=%s view same=%s halted=%s "
        + "decided%s=%s after %dms").formatted(admitted, settled, settledAfter,
                                               back.stream().map(RestartScene::role).toList(), sameViewThen, halts,
                                               asked ? " needing the seat" : "", decided, decidedAfter);
        if (notAsked != null) {
            text += "; the seat was not put to the test: " + notAsked;
        }
        if (!outcome.equals("KEPT")) {
            // does a member that lost its seat get one again? Where members were stopped to put the seat to the test,
            // no further view can be waited for
            text += asked ? "; left running: not asked, other members had been stopped to put the seat to the test"
                          : "; left running: " + seatAgain(back, viewLeft, restarted.at());
        }
        return new After(outcome, text);
    }

    /**
     * Stop, for good, the CHOAM of f committee members of the view the observer is in that are neither restarted nor
     * the witness, so that nothing is decided without the restarted ones.
     *
     * @return null if that was done, else why not
     */
    private String stopWhatCanBeDoneWithout(List<ChoamCluster.Node> back, ChoamCluster.Node witness) {
        var members = seats();
        if (members.size() != committee.size()) {
            return "%d of %d seats are held by a running member".formatted(members.size(), committee.size());
        }
        var excluded = back.stream().map(ChoamCluster.Node::index).toList();
        var others = members.stream()
                            .filter(n -> !excluded.contains(n.index()) && n.index() != witness.index())
                            .limit(tolerated())
                            .toList();
        if (others.size() != tolerated()) {
            return "only %d members could be stopped of %d".formatted(others.size(), tolerated());
        }
        others.forEach(n -> n.choam().stop());
        return null;
    }

    /** The running members seated in the current view. */
    private List<ChoamCluster.Node> seats() {
        var view = view();
        return cluster.running().stream().filter(n -> seated(n) && view.equals(n.choam().getViewId())).toList();
    }

    /** Whether the witness decides something before the guard is up; not waited for once a restarted member halts. */
    private boolean decides(ChoamCluster.Node witness, Halts halts) {
        var deadline = System.nanoTime() + GUARD.toNanos();
        while (System.nanoTime() < deadline) {
            if (cluster.firstDecided(witness, Duration.ofSeconds(2)) >= 0) {
                return true;
            }
            if (halts.any()) {
                return false;
            }
        }
        return false;
    }

    /**
     * Wait, through up to ten views, until each of these members holds a seat in a view other than the one
     * given, and then see whether something is decided with f other members of that committee stopped.
     *
     * @param since when the time to the seat counts from: the seat is timed from when the member was first seen to hold
     *              one, not from when this looked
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
        var counts = "not asked: no seat";
        if (seated) {
            var witness = observer(back.toArray(ChoamCluster.Node[]::new));
            // the others may still be on their way to the view
            Utils.waitForCondition((int) FOLLOW.toMillis(), 20, () -> seats().size() == committee.size());
            var notAsked = stopWhatCanBeDoneWithout(back, witness);
            counts = notAsked == null ? String.valueOf(cluster.firstDecided(witness, GUARD) >= 0)
                                      : "not asked: " + notAsked;
        }
        // read last: the watch may be a look behind the one that ended the wait
        var held = after(firstSeen(back, left, w -> w.seats), since);
        var associate = after(firstSeen(back, left, w -> w.associate), since);
        var halted = back.stream().map(n -> n.choam().halted()).toList();
        var text = "seat again=%s, first held %s, committee state alone first Associate %s, %d views other than the "
        + "one left, decided needing the seat=%s, halted() then %s";
        return text.formatted(seated, held, associate, views.size(), counts, halted);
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

    private static String after(OptionalLong at, long since) {
        return at.isPresent() ? "%dms after the restart call".formatted((at.getAsLong() - since) / 1_000_000) : "never";
    }

    /**
     * Whether the member holds a seat: its committee state is Associate and that committee has not reported that it
     * halted. A halted member's state says Associate too, until it has a later committee.
     */
    static boolean seated(ChoamCluster.Node node) {
        // the halt first: should the committee change between the two reads, an old halted one is not taken for a seat
        return node.choam().halted().isEmpty() && saysAssociate(node);
    }

    private static boolean saysAssociate(ChoamCluster.Node node) {
        return node.choam().logState().contains("committee: Associate");
    }

    static String role(ChoamCluster.Node node) {
        var state = node.choam().logState();
        return state.contains("committee: Associate") ? "Associate"
                                                      : state.contains("committee: Client") ? "Client" : "other";
    }

    static long height(ChoamCluster.Node node) {
        return RejoinScenario.height(node);
    }

    static long millisSince(long nanos) {
        return (System.nanoTime() - nanos) / 1_000_000;
    }

    /** How many times each scene is run, {@code -Drestart.runs}: at least once, or nothing would be measured. */
    static int runs() {
        var runs = Integer.getInteger("restart.runs", 3);
        if (runs < 1) {
            throw new IllegalArgumentException("restart.runs=" + runs + ": no scene would run");
        }
        return runs;
    }

    static List<Integer> numbers(String property, String otherwise) {
        return Arrays.stream(System.getProperty(property, otherwise).split(",")).map(Integer::valueOf).toList();
    }

    /** The harness's settings, with the unit timeout in seconds and epochs given as levels and number. */
    static ChoamSettings settings(int unitTimeout, String epochsProperty, String epochsOtherwise) {
        var epochs = numbers(epochsProperty, epochsOtherwise);
        return ChoamSettings.standard()
                            .withEpochs(epochs.get(0), epochs.get(1))
                            .withUnitTimeout(Duration.ofSeconds(unitTimeout));
    }
}
