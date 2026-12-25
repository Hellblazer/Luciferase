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

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cluster that phase 1 of RDR-025 measures: CHOAM nodes on real Fireflies views.
 *
 * @author hal.hildebrand
 */
class ChoamClusterTest {

    private static final Duration WAIT = Duration.ofSeconds(30);

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void fourNodesDrivenByFirefliesViewsKeepOneLog(@WorkDirectory Path dir) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).start()) {
            var ids = new ArrayList<Long>();
            for (long id = 0; id < 20; id++) {
                ids.add(id);
            }

            assertTrue(cluster.submitUntilApplied(cluster.nodes(), cluster.nodes(), ids, WAIT),
                       "not applied: " + cluster.states());
            assertTrue(cluster.awaitSameState(cluster.nodes(), WAIT), "the ledgers differ: " + cluster.states());
            var view = cluster.node(0).applied().getLast().diadem();
            var members = cluster.nodes().stream().map(n -> n.member().getId()).collect(Collectors.toSet());
            for (var node : cluster.nodes()) {
                assertEquals(view, node.applied().getLast().diadem(), "every node's CHOAM was given the same view");
                assertEquals(members, ChoamCluster.members(node.applied().getLast().context()));
            }
        }
    }

    /**
     * Bias 2, the default of Delos's contexts and of {@code TestClusterBuilder}, gives four members a committee of three,
     * and the group never produces its genesis block. The cluster above, on bias 3, is active in a few seconds.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void onDelos051FourMembersOnBiasTwoFormNoGroup(@WorkDirectory Path dir) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).bias(2).build()) {
            cluster.startViews();
            var context = cluster.node(0).view().getContext();
            assertEquals(3, context.bftSubset(context.getId()).size(), "the committee");

            cluster.startChoam();

            assertFalse(Utils.waitForCondition(15_000, 100, () -> cluster.nodes().stream().anyMatch(n -> n.choam()
                                                                                                        .active())),
                        "a node became active: " + cluster.states());
            for (var node : cluster.nodes()) {
                assertEquals(-1, RejoinScenario.height(node), "a block was accepted: " + cluster.states());
            }
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRebuiltFromItsFilesKeepsItsIdentity(@WorkDirectory Path dir) throws Exception {
        var files = dir.resolve("identity");
        final var created = DiskIdentity.create(files, new SecureRandom());
        var id = created.member().getId();
        var signature = created.member().sign("before");
        created.close();

        try (var loaded = DiskIdentity.load(files, new SecureRandom())) {
            assertEquals(id, loaded.member().getId(), "the digest");
            assertTrue(loaded.member().verify(signature, "before"), "a signature made before the reload");
            var signedAfter = loaded.member().sign("after");
            assertTrue(loaded.member().verify(signedAfter, "after"), "a signature made after the reload");

            // and it is a member that CHOAM can run with
            try (var cluster = ChoamCluster.builder(dir).diskMember(loaded).start()) {
                var disk = cluster.nodes().stream().filter(n -> n.member().getId().equals(id)).findFirst().orElseThrow();
                assertTrue(cluster.submitUntilApplied(List.of(disk), cluster.nodes(), List.of(1L), WAIT),
                           cluster.states());
            }
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void closeReturnsOnlyWhenEveryDelosThreadHasEndedAndNothingReachesAClosedKerl(@WorkDirectory Path dir)
    throws Exception {
        var files = dir.resolve("identity");
        DiskIdentity.create(files, new SecureRandom()).close();
        var disk = DiskIdentity.load(files, new SecureRandom());
        var before = ClusterThreads.ids();
        List<ClusterThreads.Live> alive;
        try (disk; var cluster = ChoamCluster.builder(dir).diskMember(disk).start()) {
            assertTrue(cluster.submitUntilApplied(cluster.running(), cluster.nodes(), List.of(1L), WAIT),
                       cluster.states());
            assertFalse(ClusterThreads.delosStartedSince(before).isEmpty(),
                        "a running cluster has threads to be seen");
            cluster.close();
            alive = ClusterThreads.delosStartedSince(before);
        }
        assertAll(() -> assertEquals(List.of(), alive, "Delos threads alive after close()"),
                  () -> assertEquals(List.of(), disk.usesAfterClose(), "calls on the closed KERL"));
    }
}
