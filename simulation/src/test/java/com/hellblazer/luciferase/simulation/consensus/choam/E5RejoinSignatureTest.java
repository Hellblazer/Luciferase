/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * RDR-025 phase 1, E5: a member that restarts in the view that seated it, from the stores it kept and with empty ones.
 * <p>
 * A committee member signs its units with the consensus key it generated for the view. On Delos 0.5.1 the key was held
 * in memory only, so a restarted member had a new one, the view listed the old public key, and the member's first unit
 * did not verify. From Delos 0.5.2 the member keeps the key, and the log of what it signed with it, beside its block
 * store (Delos ADR-0019), and a member restarted from those has its seat again by name.
 * <p>
 * RDR-025 expected that to be enough for the member to count: that its later units are accepted and batches submitted to
 * it are decided. On 0.5.2 a member restarted from its stores counts only if the others are in the Ethereal epoch it was
 * stopped in or in the next one. They keep two epochs and serve no closed one (Delos-3x6h), so with the others two or
 * more on it halts and does not count for the rest of that view. {@code CHOAM.halted()} then gives the epoch it was
 * stopped in, both at two and at three or more, so it does not tell those two cases apart.
 * <p>
 * At exactly two on, the halted member still joins the epochs that follow, and they can move on with its units although
 * nothing is decided with its seat. On 0.5.2 they do not always: Ethereal's {@code Creator} drops units of a later epoch
 * that arrive before it has entered that epoch, which it logs as a unit that did not verify the epoch proof, and the
 * epochs can then stop for the rest of the view (fixed in Delos-3x6h, not released). Where they move on, a second member
 * that stops falls behind in the same way while it is away. It halts when it returns from its stores, and the log stays
 * where it was.
 * <p>
 * A member that restarts with empty stores, which is how RDR-025's "Restart" has a node join a running cluster, follows
 * the chain at once but takes no submission in the view it joined in.
 * <p>
 * What these tests see is not the Delos bug Delos-7mht, in which a member that resumes a view the others are replacing
 * takes that for a failure and shuts its consensus down for good (0.5.2; fixed in Delos PR 142, not released). Each test
 * here reads the restarted member's failure future and {@code active()} at its end: no failure has been reported.
 * {@code active()} is false for a member that is still synchronizing, which is not a shutdown, and true for one that is
 * too far behind to count. The tests that restart from stores do so while the others are still in the view the member
 * left, so they do not set up that bug's case and say nothing about whether 0.5.2 has it.
 *
 * @author hal.hildebrand
 */
class E5RejoinSignatureTest {

    private static final Logger   log        = LoggerFactory.getLogger(E5RejoinSignatureTest.class);
    private static final Duration WAIT       = Duration.ofSeconds(20);
    /** How long a group or a node is given to decide something it is expected not to decide. */
    private static final Duration NONE       = Duration.ofSeconds(8);
    private static final String   UNVERIFIED = "failed signature verification";
    private static final String   OPENED     = "new epoch created";
    private static final String   LEFT_OUT   = "is as far as this member gets";
    /** What Ethereal's {@code Creator} logs when it drops a unit of an epoch it has not entered. */
    private static final String   DROPPED    = "Unit did not verify epoch proof";
    private static final Pattern  EPOCH      = Pattern.compile("new epoch created: (\\d+) .*");

    /** Enough epochs that the view which seated the member is still current when it is back. */
    private static final ChoamSettings LONG_VIEWS  = ChoamSettings.standard().withEpochs(33, 120);
    /** Epochs so long that the cluster does not leave the first one while a member is away. */
    private static final ChoamSettings LONG_EPOCHS = ChoamSettings.standard().withEpochs(2_000, 3);
    /** Epochs of a few seconds, so that the others can be held a chosen number of them on. */
    private static final ChoamSettings STEPPED     = ChoamSettings.standard().withEpochs(80, 60);
    /** Shorter ones, for the test that waits for four of them in one method. */
    private static final ChoamSettings QUICK_STEPPED = ChoamSettings.standard().withEpochs(50, 60);
    /** Views that end while the test runs. */
    private static final ChoamSettings SHORT_VIEWS = ChoamSettings.standard().withEpochs(33, 6);

    /** Five members: a committee of four, which decides with three of them, and one member outside it. */
    private record Seats(ChoamCluster.Node first, ChoamCluster.Node second, ChoamCluster.Node outside) {

        static Seats of(ChoamCluster cluster) {
            var committee = cluster.nodes()
                                   .stream()
                                   .filter(n -> n.choam().logState().contains("committee: Associate"))
                                   .toList();
            assertEquals(4, committee.size(), "the committee: " + cluster.states());
            var outside = cluster.nodes().stream().filter(n -> !committee.contains(n)).findFirst().orElseThrow();
            return new Seats(committee.get(0), committee.get(1), outside);
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedThreeEpochsBehindHasItsSeatByNameAndDoesNotCountTowardsTheQuorum(@WorkDirectory Path dir)
    throws Exception {
        try (var ethereal = LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", OPENED, "Epoch: {} is as far");
             var creator = new LogWatch("com.hellblazer.delos.ethereal.Creator");
             var producer = new LogWatch("com.hellblazer.delos.choam.Producer");
             var cluster = seats(dir, LONG_VIEWS).start()) {
            var seats = Seats.of(cluster);
            var victim = seats.first();
            var survivor = seats.outside();
            load(cluster, survivor);
            var keys = cluster.consensusDirectory(victim.member().getId());
            assertTrue(Files.isDirectory(keys), "no consensus records beside the block store: " + keys);
            cluster.stop(victim.index());
            assertTrue(cluster.awaitViews(WAIT), "not removed: " + cluster.states());
            var stoppedIn = epoch(ethereal, victim);
            assertTrue(cluster.firstDecided(survivor, WAIT) >= 0,
                       "control: three of the four seats do not decide: " + cluster.states());
            var others = cluster.running().stream().filter(n -> n != survivor).toList();
            assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> others.stream()
                                                                                   .allMatch(n -> epoch(ethereal, n)
                                                                                   >= stoppedIn + 3)),
                       "the others did not go three epochs on from " + stoppedIn);

            var node = cluster.restartFromStores(victim.index(), victim.member());
            assertTrue(cluster.awaitViews(WAIT), "not admitted again: " + cluster.states());

            var on = "on: " + node.member().getId();
            assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> ethereal.containing(LEFT_OUT)
                                                                                     .stream()
                                                                                     .anyMatch(m -> m.contains(on))),
                       "it was not left behind: " + node.choam().logState());
            log.info("The restarted member: {}", ethereal.containing(LEFT_OUT));
            assertHalts(cluster, node, stoppedIn);
            // the producer says so after it has started consensus, which can be after that consensus has halted
            assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> producer.containing("Resumed view:")
                                                                                     .stream()
                                                                                     .anyMatch(m -> m.contains(on))),
                       "it did not resume the view: " + node.choam().logState());
            assertTrue(node.choam().logState().contains("committee: Associate"), node.choam().logState());
            assertEquals(List.of(), creator.containing(UNVERIFIED), "a unit did not verify");
            var txn = cluster.firstDecided(survivor, WAIT);
            assertTrue(txn >= 0, "the others decided nothing: " + cluster.states());
            assertTrue(cluster.awaitApplied(List.of(node), List.of(txn), WAIT),
                       "the member does not follow the chain: " + cluster.states());

            cluster.stop(seats.second().index());

            assertEquals(-1, cluster.firstDecided(survivor, NONE),
                         "two seats and the restarted member decided: " + cluster.states());
            assertEquals(List.of(), producer.containing("Cannot start consensus of"), "Delos-7mht");
            assertNotShutDown(node, true);
        }
    }

    /** The same stops and restart, with the member still in the others' epoch when it is back: it counts. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedInTheEpochTheOthersAreInCountsTowardsTheQuorum(@WorkDirectory Path dir) throws Exception {
        try (var ethereal = LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", "Epoch: {} is as far");
             var cluster = seats(dir, LONG_EPOCHS).start()) {
            var seats = Seats.of(cluster);
            var victim = seats.first();
            var survivor = seats.outside();
            load(cluster, survivor);
            cluster.stop(victim.index());
            assertTrue(cluster.awaitViews(WAIT), "not removed: " + cluster.states());

            var node = cluster.restartFromStores(victim.index(), victim.member());
            assertTrue(cluster.awaitViews(WAIT), "not admitted again: " + cluster.states());
            cluster.stop(seats.second().index());

            assertTrue(cluster.firstDecided(survivor, WAIT) >= 0,
                       "two seats and the restarted member decide nothing: " + cluster.states());
            assertEquals(List.of(), ethereal.containing(LEFT_OUT), "a member was left behind");
            assertNotShutDown(node, true);
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedOneEpochBehindCountsTowardsTheQuorum(@WorkDirectory Path dir) throws Exception {
        try (var ethereal = LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", OPENED, "Epoch: {} is as far");
             var cluster = seats(dir, STEPPED).start()) {
            var seats = Seats.of(cluster);
            var survivor = seats.outside();
            var stoppedIn = heldBehind(cluster, ethereal, seats, 1);
            assertEquals(-1, cluster.firstDecided(survivor, Duration.ofSeconds(3)),
                         "control: two seats decided: " + cluster.states());

            var node = restarted(cluster, seats);

            assertTrue(cluster.firstDecided(survivor, WAIT) >= 0,
                       "two seats and the restarted member decide nothing: " + cluster.states());
            assertEquals(OptionalInt.empty(), node.choam().halted(), "stopped in epoch " + stoppedIn);
            assertEquals(List.of(), ethereal.containing(LEFT_OUT), "a member was left behind");
            assertNotShutDown(node, true);
        }
    }

    /** The others have closed the epoch it was in: it halts, and its seat no longer helps to decide anything. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedTwoEpochsBehindHaltsAndNothingIsDecidedWithItsSeat(@WorkDirectory Path dir) throws Exception {
        try (var ethereal = LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", OPENED, "Epoch: {} is as far");
             var creator = new LogWatch("com.hellblazer.delos.ethereal.Creator");
             var cluster = seats(dir, STEPPED).start()) {
            var seats = Seats.of(cluster);
            var survivor = seats.outside();
            var stoppedIn = heldBehind(cluster, ethereal, seats, 2);
            var droppedBefore = dropped(creator, seats.first()).size();

            var node = restarted(cluster, seats);

            assertHalts(cluster, node, stoppedIn);
            assertEquals(-1, cluster.firstDecided(survivor, NONE),
                         "two seats and the halted member decided: " + cluster.states());
            // two seats open no epoch by themselves: if they go on, Ethereal counts the halted member's units
            var others = others(cluster, seats);
            var wentOn = Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> others.stream()
                                                                                       .allMatch(n -> epoch(ethereal, n)
                                                                                       > stoppedIn + 2));
            var epochs = others.stream().map(n -> epoch(ethereal, n)).toList();
            // This condition comes out when Luciferase moves to the Delos release that carries Delos-3x6h (commit
            // 8669152b): the epochs must then go on whatever the Creator logged.
            var droppedUnits = dropped(creator, node).size() - droppedBefore;
            if (!wentOn && droppedUnits > 0) {
                log.warn("Delos 0.5.2 defect: the restarted member's Creator dropped {} units of a later epoch and the "
                         + "epochs stopped at {}", droppedUnits, epochs);
            } else {
                assertTrue(wentOn, "consensus did not go on: " + epochs);
            }
            assertEquals(List.of(), ethereal.containing(LEFT_OUT), "it was told of epochs out of its reach");
            assertNotShutDown(node, true);
        }
    }

    /**
     * The same, and then the second member is stopped altogether. Where the halted member's units move the epochs on
     * without it, which on Delos 0.5.2 they do not always (see the class comment), it comes back two or more behind from
     * its stores and halts too.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void besideAMemberHaltedTwoEpochsBehindASecondThatStopsHaltsTooAndTheLogStays(@WorkDirectory Path dir)
    throws Exception {
        try (var ethereal = LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", OPENED);
             var creator = new LogWatch("com.hellblazer.delos.ethereal.Creator");
             var cluster = seats(dir, QUICK_STEPPED).start()) {
            var seats = Seats.of(cluster);
            var survivor = seats.outside();
            var stoppedIn = heldBehind(cluster, ethereal, seats, 2);
            var droppedBefore = dropped(creator, seats.first()).size();
            var first = restarted(cluster, seats);
            assertHalts(cluster, first, stoppedIn);
            var others = others(cluster, seats).stream().filter(n -> n.index() != first.index()).toList();
            var view = survivor.choam().getViewId();
            var height = survivor.choam().currentHeight();

            // heldBehind stopped its CHOAM, which may not yet have opened the others' epoch; now its view goes too
            var secondStoppedIn = epoch(ethereal, seats.second());
            cluster.stop(seats.second().index());
            assertTrue(cluster.awaitViews(WAIT), "not removed: " + cluster.states());
            // two on from anywhere the second can have stopped
            var wentOn = Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> others.stream()
                                                                                       .allMatch(n -> epoch(ethereal, n)
                                                                                       >= stoppedIn + 4));
            var epochs = others.stream().map(n -> epoch(ethereal, n)).toList();
            var droppedUnits = dropped(creator, first).size() - droppedBefore;
            if (!wentOn && droppedUnits > 0) {
                fail("Delos 0.5.2 defect: the first restarted member's Creator dropped " + droppedUnits
                     + " units of a later epoch and the epochs stopped at " + epochs
                     + " (Creator drops a later epoch's units; fixed in Delos-3x6h, unreleased)");
            }
            assertTrue(wentOn, "consensus did not reach epoch " + (stoppedIn + 4) + ": " + epochs);
            var second = cluster.restartFromStores(seats.second().index(), seats.second().member());
            assertTrue(cluster.awaitViews(WAIT), "not admitted again: " + cluster.states());

            assertHalts(cluster, second, secondStoppedIn);
            assertEquals(-1, cluster.firstDecided(survivor, Duration.ofSeconds(5)),
                         "two seats and two halted members decided: " + cluster.states());
            assertEquals(view, survivor.choam().getViewId(), "the view changed: " + cluster.states());
            assertEquals(height, survivor.choam().currentHeight(), "a block was made: " + cluster.states());
            assertNotShutDown(first, true);
            assertNotShutDown(second, true);
        }
    }

    /**
     * Stop the first committee member, let the others go exactly this many epochs on from the one it was in, and stop
     * the second's CHOAM. Two seats of four are then left and they open no further epoch, so the distance holds for as
     * long as the member takes to come back. The second's view stays, or the view would be too small to admit it.
     *
     * @return the epoch the member was stopped in
     */
    private static int heldBehind(ChoamCluster cluster, LogWatch ethereal, Seats seats, int behind) {
        load(cluster, seats.outside());
        cluster.stop(seats.first().index());
        var stoppedIn = epoch(ethereal, seats.first());
        var others = others(cluster, seats);
        assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 5, () -> others.stream()
                                                                              .allMatch(n -> epoch(ethereal, n)
                                                                              >= stoppedIn + behind)),
                   "the others did not go " + behind + " epochs on from " + stoppedIn);
        seats.second().choam().stop();
        assertEquals(List.of(stoppedIn + behind, stoppedIn + behind),
                     others.stream().map(n -> epoch(ethereal, n)).toList(), "the distance held");
        return stoppedIn;
    }

    /** Start the first committee member again from its stores, once the view without it has been installed. */
    private static ChoamCluster.Node restarted(ChoamCluster cluster, Seats seats) throws InterruptedException {
        assertTrue(cluster.awaitViews(WAIT), "not removed: " + cluster.states());
        var node = cluster.restartFromStores(seats.first().index(), seats.first().member());
        assertTrue(cluster.awaitViews(WAIT), "not admitted again: " + cluster.states());
        return node;
    }

    /** CHOAM reports that this member's consensus halted in that epoch. */
    private static void assertHalts(ChoamCluster cluster, ChoamCluster.Node node, int epoch) {
        assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20,
                                          () -> node.choam().halted().equals(OptionalInt.of(epoch))),
                   "it did not halt in epoch " + epoch + ": " + node.choam().halted() + cluster.states());
    }

    /** The lines this member's {@code Creator} has logged for units it dropped, see {@link #DROPPED}. */
    private static List<String> dropped(LogWatch creator, ChoamCluster.Node node) {
        var on = "on: " + node.member().getId();
        return creator.containing(DROPPED).stream().filter(m -> m.contains(on)).toList();
    }

    /** The two committee members that stay. */
    private static List<ChoamCluster.Node> others(ChoamCluster cluster, Seats seats) {
        return cluster.running()
                      .stream()
                      .filter(n -> n != seats.outside() && n != seats.second() && n.index() != seats.first().index())
                      .toList();
    }

    /**
     * RDR-025's way to join a running cluster. The member has the whole ledger, and its own submissions are refused for
     * as long as the view it joined in lasts.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedWithEmptyStoresFollowsTheChainAndTakesNoSubmissionInTheViewItJoinedIn(@WorkDirectory Path dir)
    throws Exception {
        try (var cluster = seats(dir, LONG_VIEWS).start()) {
            var seats = Seats.of(cluster);
            var victim = seats.first();
            var survivor = seats.outside();
            var before = load(cluster, survivor);
            cluster.stop(victim.index());
            assertTrue(cluster.awaitViews(WAIT), "not removed: " + cluster.states());

            var node = cluster.restart(victim.index(), victim.member(), false);

            var txn = cluster.firstDecided(survivor, WAIT);
            assertTrue(txn >= 0, "the others decided nothing: " + cluster.states());
            var expected = new ArrayList<>(before);
            expected.add(txn);
            assertTrue(cluster.awaitApplied(List.of(node), expected, WAIT),
                       "the member does not have the ledger: " + cluster.states());
            var refused = assertThrows(ExecutionException.class,
                                       () -> node.submit(1_000, 64, WAIT).get(10, TimeUnit.SECONDS));
            assertTrue(refused.getCause().getMessage().contains("No view available"), refused.getCause().toString());
            assertEquals(-1, cluster.firstDecided(node, NONE),
                         "a submission through the member was decided: " + cluster.states());
            assertTrue(node.choam().logState().contains("committee: CommitteeSynchronizer"), node.choam().logState());
            assertNotShutDown(node, false);
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedWithEmptyStoresTakesSubmissionsOnceALaterViewHasBegun(@WorkDirectory Path dir)
    throws Exception {
        try (var cluster = seats(dir, SHORT_VIEWS).start()) {
            var seats = Seats.of(cluster);
            var victim = seats.first();
            load(cluster, seats.outside());
            cluster.stop(victim.index());
            assertTrue(cluster.awaitViews(WAIT), "not removed: " + cluster.states());

            var node = cluster.restart(victim.index(), victim.member(), false);
            // read once the member is back, so that a view which began before it joined does not count as a later one
            var viewJoined = seats.outside().choam().getViewId();

            var txn = cluster.firstDecided(node, WAIT);
            assertTrue(txn >= 0, "no submission through the member was decided: " + cluster.states());
            assertNotEquals(viewJoined, node.choam().getViewId(),
                            "it was decided with no later view begun: " + cluster.states());
            assertTrue(cluster.awaitApplied(cluster.running(), List.of(txn), WAIT), cluster.states());
            assertNotShutDown(node, true);
        }
    }

    /** A committee of four among five members, with views that gossip quickly, see {@link ChoamCluster#QUICK_VIEWS}. */
    private static ChoamCluster.Builder seats(Path dir, ChoamSettings settings) {
        return ChoamCluster.builder(dir).members(5).settings(settings).viewGossip(ChoamCluster.QUICK_VIEWS);
    }

    /**
     * The restarted member has reported no failure, so its CHOAM has not shut itself down, and {@code active()} is what
     * its committee gives: true once it is a client or an associate, false while it is still synchronizing.
     */
    private static void assertNotShutDown(ChoamCluster.Node node, boolean active) {
        var failed = node.failure().isDone();
        log.info("The restarted member {}: failure reported: {} active: {}", node.member().getId(), failed,
                 node.choam().active());
        assertFalse(failed, "it reported a failure: " + node.choam().logState());
        assertEquals(active, node.choam().active(), node.choam().logState());
    }

    /** The highest Ethereal epoch this node has opened. */
    private static int epoch(LogWatch ethereal, ChoamCluster.Node node) {
        var on = "on: " + node.member().getId();
        return ethereal.containing(OPENED)
                       .stream()
                       .filter(m -> m.contains(on))
                       .mapToInt(m -> {
                           var match = EPOCH.matcher(m);
                           assertTrue(match.matches(), "not an epoch line: " + m);
                           return Integer.parseInt(match.group(1));
                       })
                       .max()
                       .orElse(-1);
    }

    private static List<Long> load(ChoamCluster cluster, ChoamCluster.Node via) {
        var ids = LongStream.range(0, 10).boxed().toList();
        assertTrue(cluster.submitUntilApplied(List.of(via), cluster.running(), ids, WAIT), cluster.states());
        return ids;
    }
}
