/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static com.hellblazer.luciferase.simulation.consensus.choam.RejoinScenario.height;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, E3: four members falling to three or two. Whether three go on after one is stopped under load, with
 * short epochs, depends on timing and is counted by {@code OutcomeMeasurementTest}; here three go on after one is stopped
 * between loads, and a fourth comes back.
 *
 * @author hal.hildebrand
 */
class E3MembershipLossTest {

    private static final Logger log = LoggerFactory.getLogger(E3MembershipLossTest.class);

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final Duration NONE = Duration.ofSeconds(5);
    /**
     * How long the survivors may take to say that the view cannot change. By Fireflies' defaults in Delos 0.5.6 they
     * vote about 7 s after a member died ({@code rebuttalTime} 5 s and {@code quietTime} 2 s) and say it after waiting
     * four times that for the others, so about 35 s in all. In 0.5.5 it was four times {@code rebuttalTime} alone.
     */
    private static final Duration SAID = Duration.ofSeconds(50);

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aSplitOfTwoAndTwoDecidesNothingAndGoesOnWithTheSameLogOnceHealed(@WorkDirectory Path dir) throws Exception {
        var routers = new PartitionableRouters();
        try (var cluster = ChoamCluster.builder(dir).routers(routers).start()) {
            load(cluster, 0, 10);
            var first = cluster.node(0);
            var second = cluster.node(2);

            routers.split(List.of(cluster.node(0).member().getId(), cluster.node(1).member().getId()));
            assertEquals(-1, cluster.firstDecided(first, NONE), "the first side decided: " + cluster.states());
            assertEquals(-1, cluster.firstDecided(second, NONE), "the second side decided: " + cluster.states());

            routers.heal();
            var one = cluster.firstDecided(first, WAIT);
            var other = cluster.firstDecided(second, WAIT);
            assertTrue(one >= 0 && other >= 0, "nothing was decided after healing: " + cluster.states());
            assertTrue(cluster.awaitApplied(cluster.nodes(), List.of(one, other), WAIT), cluster.states());
            assertTrue(cluster.awaitSameState(cluster.nodes(), WAIT), "the logs differ: " + cluster.states());
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void threeOfFourGoOnAndTheFourthBackWithItsIdentityHasTheSameLog(@WorkDirectory Path dir) throws Exception {
        threeGoOnAndAFourthComesBack(dir, false);
    }

    /**
     * Also the control for {@link #twoNewIdentitiesAreNotAdmittedInPlaceOfTwoLost}: with one member lost and not two, the
     * same two observations, a join asked for and the newcomer in the view, both come out true.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void threeOfFourGoOnAndANewIdentityInTheFourthsPlaceHasTheSameLog(@WorkDirectory Path dir) throws Exception {
        threeGoOnAndAFourthComesBack(dir, true);
    }

    private void threeGoOnAndAFourthComesBack(Path dir, boolean newIdentity) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).viewGossip(ChoamCluster.QUICK_VIEWS).start()) {
            var victim = cluster.node(3);
            load(cluster, 0, 10);
            cluster.stop(victim.index());
            assertTrue(cluster.awaitViews(WAIT), "not removed: " + cluster.states());
            load(cluster, 10, 10);
            var member = newIdentity ? cluster.newIdentity() : victim.member();

            // watched from here, so that the join the member made when the cluster formed is not counted
            try (var fireflies = new LogWatch("com.hellblazer.delos.fireflies")) {
                var returned = cluster.restart(victim.index(), member);

                // the view is started on another thread, so the request can come after restart returns
                assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> asked(fireflies, member)),
                           "no join was asked for by " + member.getId());
                assertTrue(cluster.awaitViews(WAIT), "not admitted: " + cluster.states());
                assertTrue(admits(cluster.node(0), member), "not in the view: " + cluster.states());
                var txn = cluster.firstDecided(cluster.node(0), WAIT);
                assertTrue(txn >= 0, "nothing was decided with the fourth back: " + cluster.states());
                assertTrue(cluster.awaitApplied(cluster.nodes(), List.of(txn), WAIT), cluster.states());
                assertTrue(cluster.awaitSameState(cluster.nodes(), WAIT), "the logs differ: " + cluster.states());
                assertTrue(returned.ledger().contains(0L),
                           "the fourth lacks what was decided before: " + cluster.states());
            }
        }
    }

    /**
     * Two of four stop, and once the other two have voted on a view without them it is too late to come back: a view
     * changes on the votes of three of its four observers, so no further view is installed, and neither returned member
     * is given one (Delos ADR-0023, and "A Group That Has Lost Too Many Voters" in its recovery guide). Both start their
     * CHOAM again, each with the identity read back from its disk and with its votes, and nothing is decided through
     * them or through the two that ran on. Up to Delos 0.5.3 the two were admitted to a later view and got the log.
     * <p>
     * With their stores kept each has the log it had, from its own disk. The guide's way out is then to stop all four
     * and start them as one group, which no test here does. With empty stores they get no log, and there is no way out:
     * two stores are no quorum of the committee, and the guide says the chain cannot go on.
     */
    @ParameterizedTest(name = "stores kept: {0}")
    @ValueSource(booleans = { true, false })
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void twoOfFourStoppedAreNotTakenBackWhileTheOtherTwoRun(boolean kept, @WorkDirectory Path dir) throws Exception {
        var files = List.of(dir.resolve("first"), dir.resolve("second"));
        var disks = new ArrayList<WatchedIdentity>();
        var reloaded = new ArrayList<WatchedIdentity>();
        files.forEach(f -> disks.add(WatchedIdentity.create(f, ChoamCluster.entropy(111 + disks.size()))));
        var builder = ChoamCluster.builder(dir).viewGossip(ChoamCluster.QUICK_VIEWS);
        disks.forEach(builder::diskMember);
        try (var fireflies = new LogWatch("com.hellblazer.delos.fireflies.View");
             var cluster = builder.start()) {
            var gone = disks.stream().map(d -> cluster.nodeOf(d.member().getId()).index()).toList();
            var ids = disks.stream().map(d -> d.member().getId()).toList();
            var survivors = cluster.nodes().stream().filter(n -> !gone.contains(n.index())).toList();
            var before = LongStream.range(0, 10).boxed().toList();
            load(cluster, 0, 10);

            gone.forEach(cluster::stop);
            disks.forEach(WatchedIdentity::close);
            disks.clear();
            // the survivors have voted, and have waited for the third vote for long enough to say so
            assertTrue(Utils.waitForCondition((int) SAID.toMillis(), 100,
                                              () -> survivors.stream()
                                                             .allMatch(s -> saidItCannotChange(fireflies, s))),
                       "the survivors did not vote on a view without the two: " + cluster.states());
            var height = height(survivors.getFirst());

            var returned = new ArrayList<ChoamCluster.Node>();
            for (int i = 0; i < 2; i++) {
                reloaded.add(WatchedIdentity.load(files.get(i), ChoamCluster.entropy(113 + i)));
                var member = reloaded.getLast().member();
                assertEquals(ids.get(i), member.getId(), "the identity on disk");
                var node = kept ? cluster.rejoinFromStores(gone.get(i), member) : cluster.rejoin(gone.get(i), member);
                node.choam().start();
                returned.add(node);
            }

            // asked through both returned members and a survivor at once, to keep within the hang guard
            var asked = Stream.concat(returned.stream(), survivors.stream().limit(1))
                              .map(n -> CompletableFuture.supplyAsync(() -> cluster.firstDecided(n, NONE)))
                              .toList();
            assertEquals(List.of(-1L, -1L, -1L), asked.stream().map(CompletableFuture::join).toList(),
                         "decided through a returned member or a survivor: " + cluster.states());
            assertEquals(height, height(survivors.getFirst()), "the log went on: " + cluster.states());
            for (var node : returned) {
                log.info("E3 returned, stores kept: {}, height: {} of the survivor's: {}, ledger: {}, {}", kept,
                         height(node), height, node.ledger().applications().keySet(), node.choam().logState());
                assertTrue(node.applied().isEmpty(), "a returned member was given a view: " + cluster.states());
                if (kept) {
                    assertTrue(height(node) >= 0 && height(node) <= height, "its own log: " + cluster.states());
                    assertTrue(before.stream().allMatch(node.ledger()::contains),
                               "it does not have what its store held: " + cluster.states());
                } else {
                    assertEquals(-1, height(node), "it got a log: " + cluster.states());
                    assertEquals(Set.of(), node.ledger().applications().keySet(), cluster.states());
                }
            }
        } finally {
            disks.forEach(WatchedIdentity::close);
            reloaded.forEach(WatchedIdentity::close);
        }
    }

    private static boolean saidItCannotChange(LogWatch fireflies, ChoamCluster.Node node) {
        var on = "on: " + node.member().getId();
        return fireflies.containing("The view cannot change").stream().anyMatch(m -> m.contains(on));
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void twoNewIdentitiesAreNotAdmittedInPlaceOfTwoLost(@WorkDirectory Path dir) throws Exception {
        try (var fireflies = new LogWatch("com.hellblazer.delos.fireflies");
             var cluster = ChoamCluster.builder(dir).viewGossip(ChoamCluster.QUICK_VIEWS).start()) {
            load(cluster, 0, 10);
            var survivor = cluster.node(0);
            cluster.stop(2);
            cluster.stop(3);
            assertEquals(-1, cluster.firstDecided(survivor, NONE), "two of four decided: " + cluster.states());

            var newcomers = List.of(cluster.newIdentity(), cluster.newIdentity());
            cluster.rejoin(2, newcomers.get(0)).choam().start();
            cluster.rejoin(3, newcomers.get(1)).choam().start();

            for (var newcomer : newcomers) {
                assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> asked(fireflies, newcomer)),
                           "no join was asked for by " + newcomer.getId());
            }
            var admitted = Utils.waitForCondition(10_000, 100,
                                                  () -> newcomers.stream().anyMatch(n -> admits(survivor, n)));
            assertFalse(admitted, "a new identity was admitted to the view");
            assertEquals(-1, cluster.firstDecided(survivor, NONE), cluster.states());
        }
    }

    /** Whether a running member has had a request from this member to join the view. */
    private static boolean asked(LogWatch fireflies, Member member) {
        return !fireflies.containing("join() called from: " + member.getId()).isEmpty();
    }

    private static boolean admits(ChoamCluster.Node by, Member member) {
        return GroupMember.members(by.view().getContext()).contains(member.getId());
    }

    private void load(ChoamCluster cluster, long from, int count) {
        var ids = LongStream.range(from, from + count).boxed().toList();
        assertTrue(cluster.submitUntilApplied(cluster.running(), cluster.running(), ids, WAIT),
                   "not applied: " + cluster.states());
    }
}
