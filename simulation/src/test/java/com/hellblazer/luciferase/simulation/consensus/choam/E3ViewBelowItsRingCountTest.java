/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.utils.Utils;
import com.hellblazer.luciferase.simulation.integration.TestClusterBuilder;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * E3 of RDR-025, Fireflies alone (no CHOAM): a view that has fallen to fewer members than its context has rings.
 * <p>
 * With a bias of 3 and a fault probability of 0.1 a context of up to seven members has four rings, and a view change
 * takes three votes ({@code View.finalizeViewChange}: rings * 3 / 4). On Delos 0.5.1 only the member that bootstrapped
 * the group could vote in a view smaller than its ring count, so such a view admitted nobody. From Delos 0.5.2 the floor
 * in {@code ViewManagement.maybeViewChange} is the number of votes, so a view of three still admits a member.
 *
 * @author hal.hildebrand
 */
class E3ViewBelowItsRingCountTest {

    private static final Duration GOSSIP = Duration.ofMillis(10);
    private static final int      BIAS   = ChoamCluster.BIAS;
    private static final Duration WAIT   = Duration.ofSeconds(30);

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aViewFallenBelowItsRingCountAdmitsTheMemberAgain() throws Exception {
        try (var cluster = new TestClusterBuilder().cardinality(4).bias(BIAS).pByz(ChoamCluster.P_BYZ).build()) {
            var last = oneMemberStops(cluster, 4);
            var survivors = cluster.getViews().subList(0, last);
            assertEquals(4, survivors.getFirst().getContext().getRingCount(), "rings of a context of three");

            cluster.replaceMember(last, cluster.member(last));
            cluster.join(last, GOSSIP);

            assertAdmitted(cluster, 4);
        }
    }

    /** The control: the same steps where the fallen view still has as many members as rings, and more. */
    @ParameterizedTest
    @ValueSource(ints = { 5, 7 })
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aViewThatKeepsItsRingCountAdmitsTheMemberAgain(int members) throws Exception {
        try (var cluster = new TestClusterBuilder().cardinality(members).bias(BIAS).pByz(ChoamCluster.P_BYZ).build()) {
            var last = oneMemberStops(cluster, members);

            cluster.replaceMember(last, cluster.member(last));
            cluster.join(last, GOSSIP);

            assertAdmitted(cluster, members);
        }
    }

    private static void assertAdmitted(TestClusterBuilder.TestCluster cluster, int members) {
        assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> cluster.getViews()
                                                                                  .stream()
                                                                                  .allMatch(v -> v.getContext()
                                                                                                  .activeCount()
                                                                                  == members)),
                   "the member was not admitted again");
    }

    /**
     * Start the views, stop the last member and wait until the others have installed the view without it: a join that
     * arrives before that is refused for another reason.
     */
    private static int oneMemberStops(TestClusterBuilder.TestCluster cluster, int members) throws InterruptedException {
        assertTrue(cluster.bootstrapAndStart(GOSSIP, 30), "the views did not start");
        assertTrue(cluster.awaitActive(members, WAIT), "not every member joined");
        var last = members - 1;
        cluster.stopMember(last);
        assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> cluster.getViews()
                                                                                  .subList(0, last)
                                                                                  .stream()
                                                                                  .allMatch(v -> v.getContext().size()
                                                                                  == last)),
                   "the member was not removed");
        return last;
    }
}
