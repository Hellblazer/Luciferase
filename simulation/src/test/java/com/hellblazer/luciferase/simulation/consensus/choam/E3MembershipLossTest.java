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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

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

    private static final Logger   log  = LoggerFactory.getLogger(E3MembershipLossTest.class);
    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final Duration NONE = Duration.ofSeconds(5);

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
     * Two of four lose their stores, and the group cannot go on: the consensus keys of two of the four seats are lost,
     * and a new view needs three. Losing one is covered, losing two means a new founding. That is the criterion's point.
     * <p>
     * From Delos 0.5.4 the observers of a Fireflies view confirm its votes, and one that comes back without what it had
     * voted is another run, whose votes don't count until a later view (Delos ADR-0023). Two of four are too few for a
     * later view. The two that return may be given the present one, which still names them, or none: that depends on how
     * soon they are back and on whether they come together, so it is not asserted.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void twoOfFourBackWithEmptyStoresAndTheirIdentitiesDecideNothingMore(@WorkDirectory Path dir) throws Exception {
        var files = List.of(dir.resolve("first"), dir.resolve("second"));
        var disks = new ArrayList<DiskIdentity>();
        var reloaded = new ArrayList<DiskIdentity>();
        files.forEach(f -> disks.add(DiskIdentity.create(f, ChoamCluster.entropy(111 + disks.size()))));
        var builder = ChoamCluster.builder(dir).viewGossip(ChoamCluster.QUICK_VIEWS);
        disks.forEach(builder::diskMember);
        try (var cluster = builder.start()) {
            var gone = disks.stream().map(d -> cluster.nodeOf(d.member().getId()).index()).toList();
            var ids = disks.stream().map(d -> d.member().getId()).toList();
            var survivor = cluster.nodes().stream().filter(n -> !gone.contains(n.index())).findFirst().orElseThrow();
            load(cluster, 0, 10);

            var view = ChoamCluster.members(survivor.view().getContext());

            gone.forEach(cluster::stop);
            disks.forEach(DiskIdentity::close);
            disks.clear();
            assertEquals(-1, cluster.firstDecided(survivor, NONE), "two of four decided: " + cluster.states());
            var at = height(survivor);

            var returned = new ArrayList<ChoamCluster.Node>();
            for (int i = 0; i < 2; i++) {
                reloaded.add(DiskIdentity.load(files.get(i), ChoamCluster.entropy(113 + i)));
                assertEquals(ids.get(i), reloaded.getLast().member().getId(), "the identity on disk");
                returned.add(cluster.rejoin(gone.get(i), reloaded.getLast().member()));
            }

            Utils.waitForCondition(10_000, 20, () -> returned.stream().noneMatch(n -> n.received().isEmpty()));
            var inTheView = returned.stream().filter(n -> !n.received().isEmpty()).toList();
            log.info("Returned members given a view: {}", inTheView.size());
            inTheView.forEach(n -> n.choam().start());

            assertEquals(-1, cluster.firstDecided(survivor, Duration.ofSeconds(10)), cluster.states());
            assertEquals(at, height(survivor), "the survivor's log went on: " + cluster.states());
            assertEquals(view, ChoamCluster.members(survivor.view().getContext()), "the survivors' view changed");
            for (var node : inTheView) {
                assertFalse(node.choam().logState().contains("committee: Associate"),
                            "a returned member has a seat: " + node.choam().logState());
            }
        } finally {
            disks.forEach(DiskIdentity::close);
            reloaded.forEach(DiskIdentity::close);
        }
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
        return ChoamCluster.members(by.view().getContext()).contains(member.getId());
    }

    private void load(ChoamCluster cluster, long from, int count) {
        var ids = LongStream.range(from, from + count).boxed().toList();
        assertTrue(cluster.submitUntilApplied(cluster.running(), cluster.running(), ids, WAIT),
                   "not applied: " + cluster.states());
    }
}
