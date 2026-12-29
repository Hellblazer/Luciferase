/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Session;
import com.hellblazer.delos.choam.proto.SubmitResult;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, E5: a member that restarts in the view that seated it, from the stores it kept and with empty ones.
 * These tests describe Delos 0.5.5 with the settings of {@link ChoamSettings#standard}, but that all of them except two
 * hold five epochs, and each sets the epochs of its views. The owner decided on 2026-12-26 that they run at the default
 * settings, which then held five; the default is now 50, and whether the others should hold five is his to decide.
 * <p>
 * A committee member signs its units with the consensus key it generated for the view. On Delos 0.5.1 the key was held
 * in memory only, so a restarted member had a new one, the view listed the old public key, and the member's first unit
 * did not verify. From Delos 0.5.2 the member keeps the key, and the log of what it signed with it, beside its block
 * store (Delos ADR-0019), and a member restarted from those has its seat again by name.
 * <p>
 * How far the others have gone decides how it gets to count again. They hold the units of {@code Config.epochsHeld}
 * epochs (Delos ADR-0014), which CHOAM sets to 50 from Delos 0.5.5 and these tests set to five, so that a member can be
 * left far enough behind within a test. A member two to four epochs behind gets what it lacks by gossip. One five or
 * more behind has lost epochs the others no longer hold: its ordering stops, it asks them for what was ordered in those,
 * takes what more than f of them say alike, and goes on ("Handing over lost epochs" in that record). Up to Delos 0.5.3
 * it halted instead, and its seat decided nothing for the rest of the view.
 * <p>
 * A member that restarts with empty stores, which is how RDR-025's "Restart" has a node join a running cluster, follows
 * the chain at once and is a client of the view it joins: it has no seat, and its submissions go to the committee and
 * are decided in that view. It can take a seat in a later view.
 * <p>
 * Delos-7mht, in which a member that resumes a view the others are replacing took that for a failure and shut its
 * consensus down for good, is fixed in 0.5.3 (Delos PR 142). These tests do not set that case up: those that restart
 * from stores do so while the others are still in the view the member left. Each test reads the restarted member's
 * failure future and {@code active()} at its end: no failure has been reported. {@code active()} is false for a member
 * that is still synchronizing, which is not a shutdown, and true for one that is too far behind to count.
 * <p>
 * The methods run in a fixed order. The last seven are the scenes with the short, stepped epochs: two and four epochs
 * behind, the two in which a member is five behind, two at the default, and one in which the lost epochs cannot be had.
 * The others come before them, and the third of those waits five epochs
 * too. The order dates from when this class ran in CI beside other test JVMs, whose load made the same five epochs take
 * 16 s in one method and 4 s under two minutes later (run 51973422512).
 *
 * @author hal.hildebrand
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class E5RejoinSignatureTest {

    private static final Logger   log        = LoggerFactory.getLogger(E5RejoinSignatureTest.class);
    private static final Duration WAIT       = Duration.ofSeconds(20);
    /** How long a group or a node is given to decide something it is expected not to decide. */
    private static final Duration NONE       = Duration.ofSeconds(8);
    private static final String   UNVERIFIED = "failed signature verification";
    private static final String   OPENED     = "new epoch created";
    /** What Ethereal logs when a member has lost an epoch before it had all of it. */
    private static final String   LOST       = "is lost before all of it was ordered here";
    /** What Ethereal logs when a member has taken a lost epoch from the others. */
    private static final String   TAKEN      = "taken from others";
    private static final Pattern  EPOCH      = Pattern.compile("new epoch created: (\\d+) .*");
    private static final String   CLOSED     = "Closing at last level";
    private static final Pattern  WHOLE      = Pattern.compile("Closing at last level: \\d+ at epoch: (\\d+) .*");

    /** Five epochs held, see the class comment. */
    private static final ChoamSettings HELD        = ChoamSettings.standard().withEpochsHeld(5);
    /** Enough epochs that the view which seated the member is still current when it is back. */
    private static final ChoamSettings LONG_VIEWS  = HELD.withEpochs(11, 264);
    /** Epochs so long that the cluster does not leave the first one while a member is away. */
    private static final ChoamSettings LONG_EPOCHS = HELD.withEpochs(2_000, 3);
    /**
     * Short epochs, so that the others can be held a chosen number of them on, and enough of them that the view lasts as
     * long as the test once a member that was held back counts again. 11 units is the shortest epoch Ethereal
     * allows. A wait for five of them has all that is left of {@link #BUDGET}, not {@link #WAIT}: it is there to catch a
     * hang, and how fast epochs go depends on the runner's CPU. A slow CI run did not get through five epochs of 15 units
     * in 20 s.
     */
    private static final ChoamSettings STEPPED     = HELD.withEpochs(11, 2_000);
    /** The default, which holds 50 epochs, with the short epochs a test can count. */
    private static final ChoamSettings DEFAULT     = ChoamSettings.standard().withEpochs(11, 2_000);
    /** Views that end while the test runs. */
    private static final ChoamSettings SHORT_VIEWS = HELD.withEpochs(11, 6);

    /**
     * Every wait a method here makes ends by this deadline, counted from the method's start, so that it fails with its
     * own message and not at its hang guard. With the one window in which something is expected not to happen, of
     * {@link #NONE} or less, that is at most 53 s of the guard's 60. The waits inside {@link ChoamCluster}, for the
     * cluster's start, a restart and the close, have their own bounds.
     */
    private static final Duration BUDGET     = Duration.ofSeconds(45);

    private final long deadline = System.nanoTime() + BUDGET.toNanos();

    @BeforeAll
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    static void warmUp() throws IOException, InterruptedException {
        ChoamCluster.warmUp();
    }

    /** Where the time goes, for the runs where only the log can be read: milliseconds since the method began. */
    private void phase(String done) {
        log.info("E5: {} after {} ms, CPU {} ms", done, (System.nanoTime() - deadline + BUDGET.toNanos()) / 1_000_000,
                 ProcessHandle.current().info().totalCpuDuration().map(Duration::toMillis).orElse(-1L));
    }

    private ChoamCluster started(ChoamCluster.Builder builder) throws InterruptedException {
        var cluster = builder.start();
        phase("cluster active");
        return cluster;
    }

    /** Wait until each of these members has opened the epoch, and say how long that took and where they are. */
    private void awaitEpoch(LogWatch ethereal, List<ChoamCluster.Node> of, int epoch, Duration within) {
        var from = of.stream().map(n -> epoch(ethereal, n)).toList();
        var asked = System.nanoTime();
        var reached = Utils.waitForCondition((int) within.toMillis(), 5,
                                             () -> of.stream().allMatch(n -> epoch(ethereal, n) >= epoch));
        var at = of.stream().map(n -> epoch(ethereal, n)).toList();
        phase("epoch %s %s, %s ms of %s ms from %s to %s".formatted(epoch, reached ? "reached" : "NOT reached",
                                                                    (System.nanoTime() - asked) / 1_000_000,
                                                                    within.toMillis(), from, at));
        assertTrue(reached, "not every one opened epoch " + epoch + " in " + within + ": from " + from + " to " + at);
    }

    /** How long the next wait may take: {@link #WAIT}, or what is left of {@link #BUDGET} if that is less. */
    private Duration left() {
        var left = remaining();
        return left.compareTo(WAIT) < 0 ? left : WAIT;
    }

    /** All that is left of {@link #BUDGET}: the bound of a wait for five epochs or more, see {@link #STEPPED}. */
    private Duration remaining() {
        return Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
    }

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
    @Order(3)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedFiveEpochsBehindHasItsSeatByNameAndFollowsTheChain(@WorkDirectory Path dir)
    throws Exception {
        try (var ethereal = LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", OPENED, CLOSED, "Epoch: {} taken from");
             var creator = new LogWatch("com.hellblazer.delos.ethereal.Creator");
             var producer = new LogWatch("com.hellblazer.delos.choam.Producer");
             var cluster = started(seats(dir, LONG_VIEWS))) {
            var seats = Seats.of(cluster);
            var victim = seats.first();
            var survivor = seats.outside();
            load(cluster, survivor);
            var keys = cluster.consensusDirectory(victim.member().getId());
            assertTrue(Files.isDirectory(keys), "no consensus records beside the block store: " + keys);
            var stoppedIn = stopInAnEpoch(cluster, ethereal, victim);
            assertTrue(cluster.awaitViews(left()), "not removed: " + cluster.states());
            assertTrue(cluster.firstDecided(survivor, left()) >= 0,
                       "control: three of the four seats do not decide: " + cluster.states());
            var others = cluster.running().stream().filter(n -> n != survivor).toList();
            awaitEpoch(ethereal, others, stoppedIn + 5, remaining());

            var node = cluster.restartFromStores(victim.index(), victim.member());
            assertTrue(cluster.awaitViews(left()), "not admitted again: " + cluster.states());

            var on = "on: " + node.member().getId();
            assertTakesLostEpochs(cluster, ethereal, node);
            // the producer says so after it has started consensus, which can be after the lost epochs were taken
            assertTrue(Utils.waitForCondition((int) left().toMillis(), 20, () -> producer.containing("Resumed view:")
                                                                                     .stream()
                                                                                     .anyMatch(m -> m.contains(on))),
                       "it did not resume the view: " + node.choam().logState());
            assertTrue(node.choam().logState().contains("committee: Associate"), node.choam().logState());
            assertTakes(node);
            assertEquals(List.of(), creator.containing(UNVERIFIED), "a unit did not verify");
            var txn = cluster.firstDecided(survivor, left());
            assertTrue(txn >= 0, "the others decided nothing: " + cluster.states());
            assertTrue(cluster.awaitApplied(List.of(node), List.of(txn), left()),
                       "the member does not follow the chain: " + cluster.states());
            assertEquals(List.of(), producer.containing("Cannot start consensus of"), "Delos-7mht");
            assertNotShutDown(node, true);
        }
    }

    /** The same stops and restart, with the member still in the others' epoch when it is back: it counts. */
    @Test
    @Order(1)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedInTheEpochTheOthersAreInCountsTowardsTheQuorum(@WorkDirectory Path dir) throws Exception {
        try (var order = LogWatch.only("com.hellblazer.delos.ethereal.EpochOrder", "Epoch: {} is lost");
             var cluster = started(seats(dir, LONG_EPOCHS))) {
            var seats = Seats.of(cluster);
            var victim = seats.first();
            var survivor = seats.outside();
            load(cluster, survivor);
            cluster.stop(victim.index());
            assertTrue(cluster.awaitViews(left()), "not removed: " + cluster.states());

            var node = cluster.restartFromStores(victim.index(), victim.member());
            assertTrue(cluster.awaitViews(left()), "not admitted again: " + cluster.states());
            cluster.stop(seats.second().index());

            // Workaround, owner's decision of 2026-12-28: this wait has what is left of BUDGET (about 30 s), not WAIT
            // (20 s). In one failed run on Delos 0.5.5 nothing had been decided 22.5 s after the restart, when the
            // scene gave up; the cause is not established, and the longer wait is not shown to be enough. One
            // candidate: with no rest between units, a member that comes back makes a unit for each level it missed
            // before the group decides again. Put left() back when a Delos release ends that pause.
            assertTrue(cluster.firstDecided(survivor, remaining()) >= 0,
                       "two seats and the restarted member decide nothing: " + cluster.states());
            assertEquals(List.of(), order.containing(LOST), "a member lost an epoch");
            assertNotShutDown(node, true);
        }
    }

    /** The last distance at which the others still hold the epoch it was in. */
    @Test
    @Order(8)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedFourEpochsBehindCountsTowardsTheQuorum(@WorkDirectory Path dir) throws Exception {
        countsAgainAfter(dir, 4);
    }

    /** On Delos 0.5.2, which held two epochs, such a member halted. */
    @Test
    @Order(7)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedTwoEpochsBehindCountsTowardsTheQuorum(@WorkDirectory Path dir) throws Exception {
        countsAgainAfter(dir, 2);
    }

    private void countsAgainAfter(Path dir, int behind) throws Exception {
        countsAgainAfter(dir, STEPPED, behind);
    }

    private void countsAgainAfter(Path dir, ChoamSettings settings, int behind) throws Exception {
        var lost = behind >= settings.epochsHeld();
        try (var ethereal = LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", OPENED, CLOSED, "Epoch: {} taken from");
             var order = LogWatch.only("com.hellblazer.delos.ethereal.EpochOrder", "Epoch: {} is lost");
             var cluster = started(seats(dir, settings))) {
            var seats = Seats.of(cluster);
            var survivor = seats.outside();
            var stoppedIn = heldBehind(cluster, ethereal, seats, behind);
            assertEquals(-1, cluster.firstDecided(survivor, Duration.ofSeconds(3)),
                         "control: two seats decided: " + cluster.states());

            var node = restarted(cluster, seats);

            if (lost) {
                assertTakesLostEpochs(cluster, ethereal, node);
                var took = "Epoch: " + stoppedIn + " taken from others";
                var on = "on: " + node.member().getId();
                assertTrue(ethereal.containing(TAKEN).stream().anyMatch(m -> m.startsWith(took) && m.contains(on)),
                           () -> "it did not take the epoch it was stopped in, " + stoppedIn + ": "
                           + ethereal.containing(TAKEN));
            }
            var txn = cluster.firstDecided(survivor, left());
            assertTrue(txn >= 0, "two seats and the restarted member decide nothing: " + cluster.states());
            assertTrue(cluster.awaitApplied(List.of(node), List.of(txn), left()),
                       "the member does not follow the chain: " + cluster.states());
            if (!lost) {
                assertEquals(OptionalInt.empty(), node.choam().halted(), "stopped in epoch " + stoppedIn);
                assertEquals(List.of(), order.containing(LOST), "a member lost an epoch, stopped in " + stoppedIn);
                assertEquals(List.of(), ethereal.containing(TAKEN), "a member took an epoch from the others");
            }
            assertTakes(node);
            assertNotShutDown(node, true);
        }
    }

    /**
     * The others have dropped the epoch it was in: it takes what was ordered there from them, and counts again. Before
     * it is back, two seats of four decide nothing.
     */
    @Test
    @Order(9)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedFiveEpochsBehindTakesTheLostEpochsAndCountsTowardsTheQuorum(@WorkDirectory Path dir)
    throws Exception {
        countsAgainAfter(dir, 5);
    }

    /**
     * The same, and then a second member is stopped, left five behind, and started again. Both restarted members count:
     * with one of the two that never stopped gone, the two of them and the other decide.
     */
    @Test
    @Order(10)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void besideAMemberThatTookLostEpochsASecondFiveEpochsBehindDoesTooAndBothCount(@WorkDirectory Path dir)
    throws Exception {
        try (var ethereal = LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", OPENED, CLOSED, "Epoch: {} taken from");
             var cluster = started(seats(dir, STEPPED))) {
            var seats = Seats.of(cluster);
            var survivor = seats.outside();
            heldBehind(cluster, ethereal, seats, 5);
            var first = restarted(cluster, seats);
            assertTakesLostEpochs(cluster, ethereal, first);
            var others = others(cluster, seats).stream().filter(n -> n.index() != first.index()).toList();
            var view = survivor.choam().getViewId();

            // heldBehind stopped its CHOAM; now its view goes too
            var secondStoppedIn = epoch(ethereal, seats.second());
            cluster.stop(seats.second().index());
            assertTrue(cluster.awaitViews(left()), "not removed: " + cluster.states());
            assertTrue(cluster.firstDecided(survivor, left()) >= 0,
                       "the first restarted member and two others decide nothing: " + cluster.states());
            awaitEpoch(ethereal, others, secondStoppedIn + 6, remaining());
            var second = cluster.restartFromStores(seats.second().index(), seats.second().member());
            assertTrue(cluster.awaitViews(left()), "not admitted again: " + cluster.states());
            assertTakesLostEpochs(cluster, ethereal, second);
            assertTakes(second);

            cluster.stop(others.getFirst().index());
            assertTrue(cluster.firstDecided(survivor, left()) >= 0,
                       "the two restarted members and one other decide nothing: " + cluster.states());
            assertEquals(view, survivor.choam().getViewId(), "the view changed: " + cluster.states());
            assertNotShutDown(first, true);
            assertNotShutDown(second, true);
        }
    }

    /**
     * At the default, which holds 50 epochs, a member 20 behind has lost none: it gets them by gossip, follows the
     * chain and counts again. Held at five it would have lost them.
     */
    @Test
    @Order(11)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void atTheDefaultEpochsHeldAMemberRestartedTwentyEpochsBehindFollowsAndCounts(@WorkDirectory Path dir)
    throws Exception {
        assertHoldsDelosDefault();
        countsAgainAfter(dir, DEFAULT, 20);
    }

    /**
     * At the default, 50 epochs on, the others have dropped the epoch it was in: it takes what was ordered there from
     * them, and counts again. A member holds an epoch until it opens the one {@code epochsHeld} later, so 50 is the
     * first distance that loses one; no scene runs 49 at the default, the four and five behind scenes show that step
     * with five held.
     */
    @Test
    @Order(12)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void atTheDefaultEpochsHeldAMemberRestartedFiftyEpochsBehindTakesTheLostEpochsAndCounts(@WorkDirectory Path dir)
    throws Exception {
        assertHoldsDelosDefault();
        countsAgainAfter(dir, DEFAULT, 50);
    }

    /** The scenes at the default hold what Delos's CHOAM holds when nothing is set, which is 50 in 0.5.5. */
    private static void assertHoldsDelosDefault() {
        assertEquals(Parameters.ProducerParameters.newBuilder().getEthereal().getEpochsHeld(), DEFAULT.epochsHeld(),
                     "not Delos's default");
        assertEquals(50, DEFAULT.epochsHeld(), "the default");
    }

    /**
     * A member takes a lost epoch from what more than f of the others say alike. With one other member of the committee
     * ordering, f being one, it cannot: it stays halted, says so to a transaction offered to it, and its seat counts for
     * nothing.
     */
    @Test
    @Order(13)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberThatCannotTakeTheLostEpochsStaysHaltedAndRefusesTransactions(@WorkDirectory Path dir)
    throws Exception {
        try (var ethereal = LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", OPENED, CLOSED, "Epoch: {} taken from");
             var cluster = started(seats(dir, STEPPED))) {
            var seats = Seats.of(cluster);
            var survivor = seats.outside();
            heldBehind(cluster, ethereal, seats, 5);
            others(cluster, seats).getFirst().choam().stop();

            var node = restarted(cluster, seats);

            assertTrue(Utils.waitForCondition((int) left().toMillis(), 20, () -> node.choam().halted().isPresent()),
                       "it did not halt: " + cluster.states());
            var answer = offer(node);
            assertEquals(SubmitResult.Result.UNAVAILABLE, answer.getResult(), () -> answer.toString());
            assertTrue(answer.getErrorMsg().startsWith("consensus halted in epoch: "), answer.getErrorMsg());
            assertEquals(-1, cluster.firstDecided(survivor, Duration.ofSeconds(5)),
                         "two seats and a halted member decided: " + cluster.states());
            assertTrue(node.choam().halted().isPresent(), "it took them after all: " + cluster.states());
            assertEquals(List.of(), ethereal.containing(TAKEN), "a member took an epoch from the others");
            assertNotShutDown(node, true);
        }
    }

    /**
     * Stop the first committee member, let the others go exactly this many epochs on from the one it was in, and stop
     * the second's CHOAM. Two seats of four are then left and they open no further epoch, so the distance holds for as
     * long as the member takes to come back, and after that they can go on only with its units: it does not race them
     * to catch up. The second's view stays, or the view would be too small to admit it.
     *
     * @return the epoch the member was stopped in
     */
    private int heldBehind(ChoamCluster cluster, LogWatch ethereal, Seats seats, int behind) {
        load(cluster, seats.outside());
        var stoppedIn = stopInAnEpoch(cluster, ethereal, seats.first());
        var others = others(cluster, seats);
        phase("first stopped in epoch " + stoppedIn);
        awaitEpoch(ethereal, others, stoppedIn + behind, behind >= 5 ? remaining() : left());
        assertTrue(Utils.waitForCondition((int) left().toMillis(), 5, () -> inAnEpoch(ethereal, seats.second())),
                   "the second was never inside an epoch: " + cluster.states());
        seats.second().choam().stop();
        assertEquals(List.of(stoppedIn + behind, stoppedIn + behind),
                     others.stream().map(n -> epoch(ethereal, n)).toList(), "the distance held");
        return stoppedIn;
    }

    /**
     * Stop the member just after it has opened an epoch. A member stopped between closing an epoch and opening the next
     * has all of the one it was in, so Delos counts it one epoch less behind than the epoch it opened says: held five,
     * it would have lost none five on, and the scenes would not set up what they say. One that has opened an epoch before
     * it has all of the one before is counted one more behind than that epoch says.
     *
     * @return the epoch it was stopped in
     */
    private int stopInAnEpoch(ChoamCluster cluster, LogWatch ethereal, ChoamCluster.Node node) {
        var from = epoch(ethereal, node);
        assertTrue(Utils.waitForCondition((int) left().toMillis(), 5,
                                          () -> epoch(ethereal, node) > from && inAnEpoch(ethereal, node)),
                   "no epoch after " + from + ": " + cluster.states());
        cluster.stop(node.index());
        return assertStoppedInAnEpoch(ethereal, node);
    }

    /** The member has all of the epoch before the latest it opened, and not all of that one. */
    private static boolean inAnEpoch(LogWatch ethereal, ChoamCluster.Node node) {
        return latest(ethereal, node, CLOSED, WHOLE) == epoch(ethereal, node) - 1;
    }

    /** @return the epoch the stopped member was in */
    private static int assertStoppedInAnEpoch(LogWatch ethereal, ChoamCluster.Node node) {
        var in = epoch(ethereal, node);
        assertEquals(in - 1, latest(ethereal, node, CLOSED, WHOLE),
                     "control: the last epoch it had all of, stopped in epoch " + in);
        return in;
    }

    /** Start the first committee member again from its stores, once the view without it has been installed. */
    private ChoamCluster.Node restarted(ChoamCluster cluster, Seats seats) throws InterruptedException {
        assertTrue(cluster.awaitViews(left()), "not removed: " + cluster.states());
        phase("first removed");
        var node = cluster.restartFromStores(seats.first().index(), seats.first().member());
        assertTrue(cluster.awaitViews(left()), "not admitted again: " + cluster.states());
        phase("first back");
        return node;
    }

    /** This member has taken an epoch it had lost from the others, and is not halted. */
    private void assertTakesLostEpochs(ChoamCluster cluster, LogWatch ethereal, ChoamCluster.Node node) {
        var on = "on: " + node.member().getId();
        var taken = Utils.waitForCondition((int) left().toMillis(), 20,
                                           () -> ethereal.containing(TAKEN).stream().anyMatch(m -> m.contains(on))
                                           && node.choam().halted().isEmpty());
        assertTrue(taken, () -> "it did not take the lost epochs: halted " + node.choam().halted()
        + ", the latest epoch each member opened: " + cluster.nodes()
                                                             .stream()
                                                             .map(n -> n.member().getId() + "=" + epoch(ethereal, n))
                                                             .toList() + cluster.states());
    }

    /**
     * Give a member a transaction of its own to order. A connection from a member to itself is Delos's local loopback,
     * so this asks its committee directly and crosses no router.
     */
    private static SubmitResult offer(ChoamCluster.Node node) throws IOException {
        var transaction = Session.transactionOf(node.member().getId(), 1, viewOf(node),
                                                LedgerExecutor.message(-1, 64), node.member());
        try (var link = node.choam().submissionComm().connect(node.member())) {
            return link.submit(transaction);
        }
    }

    /** The hash of the block that began the view this member is in, which a transaction names (Delos 0.5.4). */
    private static Digest viewOf(ChoamCluster.Node node) {
        var head = node.choam().getBlockStore().getLastBlock();
        return head.block.hasReconfigure() || head.block.hasGenesis() ? head.hash : Digest.from(
        head.block.getHeader().getLastReconfigHash());
    }

    /**
     * The member takes transactions: it does not answer that it is unavailable, as a halted member or one behind in
     * consensus does. It may still answer that its buffer is full.
     */
    private void assertTakes(ChoamCluster.Node node) {
        var last = new AtomicReference<SubmitResult>();
        assertTrue(Utils.waitForCondition((int) left().toMillis(), 20, () -> {
            try {
                last.set(offer(node));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return last.get().getResult() != SubmitResult.Result.UNAVAILABLE
            && last.get().getResult() != SubmitResult.Result.NO_COMMITTEE;
        }), "it does not take transactions: " + last.get());
    }

    /** The two committee members that stay. */
    private static List<ChoamCluster.Node> others(ChoamCluster cluster, Seats seats) {
        return cluster.running()
                      .stream()
                      .filter(n -> n != seats.outside() && n != seats.second() && n.index() != seats.first().index())
                      .toList();
    }

    /**
     * RDR-025's way to join a running cluster. The member has the whole ledger and no seat, and its submissions are
     * decided in the view it joined.
     */
    @Test
    @Order(4)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedWithEmptyStoresHasNoSeatButItsSubmissionsAreDecidedInTheViewItJoined(@WorkDirectory Path dir)
    throws Exception {
        try (var cluster = started(seats(dir, LONG_VIEWS))) {
            var seats = Seats.of(cluster);
            var victim = seats.first();
            var survivor = seats.outside();
            var before = load(cluster, survivor);
            cluster.stop(victim.index());
            assertTrue(cluster.awaitViews(left()), "not removed: " + cluster.states());

            var node = cluster.restart(victim.index(), victim.member());
            var viewJoined = survivor.choam().getViewId();

            var txn = cluster.firstDecided(survivor, left());
            assertTrue(txn >= 0, "the others decided nothing: " + cluster.states());
            var expected = new ArrayList<>(before);
            expected.add(txn);
            assertTrue(cluster.awaitApplied(List.of(node), expected, left()),
                       "the member does not have the ledger: " + cluster.states());
            var mine = cluster.firstDecided(node, left());
            assertTrue(mine >= 0, "no submission through the member was decided: " + cluster.states());
            assertTrue(cluster.awaitApplied(cluster.running(), List.of(mine), left()), cluster.states());
            assertEquals(viewJoined, survivor.choam().getViewId(), "a later view had begun: " + cluster.states());
            assertTrue(node.choam().logState().contains("committee: Client"), node.choam().logState());
            assertNotShutDown(node, true);
        }
    }

    /**
     * With four members every one of them is on every committee, so the member takes its seat whatever the draw: a
     * context of four has four rings at a bias of 3, and a committee has one further member from each ring (Delos,
     * {@code Committee.viewFor}, {@code DynamicContextImpl.uniqueSuccessors}). Among five, one is left out of each.
     */
    @Test
    @Order(6)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedWithEmptyStoresTakesASeatOnceALaterViewHasBegun(@WorkDirectory Path dir) throws Exception {
        try (var cluster = started(fourMembers(dir, SHORT_VIEWS))) {
            var survivor = cluster.node(1);
            assertAllSeated(cluster);
            load(cluster, survivor);

            var node = startedAgain(cluster, cluster.node(0), false);
            // read once the member is back, so that a view which began before it joined does not count as a later one
            var viewJoined = survivor.choam().getViewId();

            var txn = cluster.firstDecided(node, left());
            assertTrue(txn >= 0, "no submission through the member was decided: " + cluster.states());
            assertTrue(cluster.awaitApplied(cluster.running(), List.of(txn), left()), cluster.states());
            assertTrue(Utils.waitForCondition((int) left().toMillis(), 20,
                                              () -> !viewJoined.equals(node.choam().getViewId())
                                              && node.choam().logState().contains("committee: Associate")),
                       "it took no seat in a later view: " + cluster.states());
            assertNotShutDown(node, true);
        }
    }

    /**
     * Two of the four committee members, restarted one after the other with empty stores while one view lasts. A member
     * that comes back with an empty store has no seat in that view, so the first restart leaves three seats, which go on,
     * and the second leaves two, which do not. Nothing more is decided and no further epoch opens, so the view cannot
     * end, and only a later view would seat them.
     */
    @Test
    @Order(2)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void twoMembersRestartedInOneViewWithEmptyStoresStopTheLog(@WorkDirectory Path dir) throws Exception {
        try (var ethereal = LogWatch.only("com.hellblazer.delos.ethereal.Ethereal", OPENED);
             var cluster = started(fourMembers(dir, LONG_VIEWS))) {
            var survivor = cluster.node(2);
            assertAllSeated(cluster);
            load(cluster, survivor);
            var view = survivor.choam().getViewId();

            var first = startedAgain(cluster, cluster.node(0), false);
            var before = epoch(ethereal, survivor);
            assertTrue(cluster.firstDecided(survivor, left()) >= 0,
                       "control: three seats do not decide: " + cluster.states());
            assertTrue(Utils.waitForCondition((int) left().toMillis(), 20, () -> epoch(ethereal, survivor) > before),
                       "control: three seats open no epoch after " + before);
            var second = startedAgain(cluster, cluster.node(1), false);

            var opened = epoch(ethereal, survivor);
            var height = survivor.choam().currentHeight();
            assertEquals(-1, cluster.firstDecided(survivor, NONE), "two seats decided: " + cluster.states());
            assertEquals(opened, epoch(ethereal, survivor), "a further epoch opened");
            assertEquals(height, survivor.choam().currentHeight(), "a block was made: " + cluster.states());
            assertEquals(view, survivor.choam().getViewId(), "the view changed: " + cluster.states());
            for (var node : List.of(first, second)) {
                assertTrue(node.choam().logState().contains("committee: Client"), node.choam().logState());
            }
        }
    }

    /**
     * The control: the same two restarts keeping the stores, in the epoch the others are in. Both have their seats: with
     * a third member stopped after them, the two of them and the fourth decide.
     */
    @Test
    @Order(5)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void twoMembersRestartedInOneViewKeepingTheirStoresHaveTheirSeats(@WorkDirectory Path dir) throws Exception {
        try (var cluster = started(fourMembers(dir, LONG_EPOCHS))) {
            var survivor = cluster.node(2);
            assertAllSeated(cluster);
            load(cluster, survivor);
            var view = survivor.choam().getViewId();

            var first = startedAgain(cluster, cluster.node(0), true);
            assertTrue(cluster.firstDecided(survivor, left()) >= 0, "nothing was decided: " + cluster.states());
            var second = startedAgain(cluster, cluster.node(1), true);
            cluster.stop(cluster.node(3).index());

            assertTrue(cluster.firstDecided(survivor, left()) >= 0,
                       "the two restarted members and the fourth decide nothing: " + cluster.states());
            assertEquals(view, survivor.choam().getViewId(), "the view changed: " + cluster.states());
            for (var node : List.of(first, second)) {
                assertTrue(node.choam().logState().contains("committee: Associate"), node.choam().logState());
                assertEquals(OptionalInt.empty(), node.choam().halted());
                assertNotShutDown(node, true);
            }
        }
    }

    /** A committee of all four members, with views that gossip quickly. */
    private static ChoamCluster.Builder fourMembers(Path dir, ChoamSettings settings) {
        return ChoamCluster.builder(dir).members(4).settings(settings).viewGossip(ChoamCluster.QUICK_VIEWS);
    }

    private static void assertAllSeated(ChoamCluster cluster) {
        assertTrue(cluster.nodes().stream().allMatch(n -> n.choam().logState().contains("committee: Associate")),
                   "not all on the committee: " + cluster.states());
    }

    /** Stop the member and start it again, from its stores or with empty ones, and wait until it is in the view. */
    private ChoamCluster.Node startedAgain(ChoamCluster cluster, ChoamCluster.Node member, boolean fromStores)
    throws InterruptedException {
        cluster.stop(member.index());
        assertTrue(cluster.awaitViews(left()), "not removed: " + cluster.states());
        var node = fromStores ? cluster.restartFromStores(member.index(), member.member())
                              : cluster.restart(member.index(), member.member());
        assertTrue(cluster.awaitViews(left()), "not admitted again: " + cluster.states());
        return node;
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

    /** The latest epoch this member has opened. */
    private static int epoch(LogWatch ethereal, ChoamCluster.Node node) {
        return latest(ethereal, node, OPENED, EPOCH);
    }

    private static int latest(LogWatch ethereal, ChoamCluster.Node node, String text, Pattern line) {
        var on = "on: " + node.member().getId();
        return ethereal.containing(text)
                       .stream()
                       .filter(m -> m.contains(on))
                       .mapToInt(m -> {
                           var match = line.matcher(m);
                           assertTrue(match.matches(), "not an epoch line: " + m);
                           return Integer.parseInt(match.group(1));
                       })
                       .max()
                       .orElse(-1);
    }

    private List<Long> load(ChoamCluster cluster, ChoamCluster.Node via) {
        var ids = LongStream.range(0, 10).boxed().toList();
        assertTrue(cluster.submitUntilApplied(List.of(via), cluster.running(), ids, left()), cluster.states());
        return ids;
    }
}
