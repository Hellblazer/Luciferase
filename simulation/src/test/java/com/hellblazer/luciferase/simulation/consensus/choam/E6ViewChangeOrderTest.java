/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.choam.support.ImmutablePendingViews;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, E6: the order of view changes.
 *
 * @author hal.hildebrand
 */
class E6ViewChangeOrderTest {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final Duration HELD = Duration.ofSeconds(5);

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void choamDoesNothingUntilItIsGivenAView(@TempDir Path dir) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).withoutViewFeed().build()) {
            cluster.startViews();
            cluster.startChoam();

            assertFalse(cluster.awaitActive(cluster.nodes(), HELD), "active without a view: " + cluster.states());

            cluster.nodes().forEach(n -> n.choam().rotateViewKeys(n.received().getLast()));
            assertTrue(cluster.awaitActive(cluster.nodes(), WAIT),
                       "a view given after start() did not start it: " + cluster.states());
        }
    }

    /**
     * Until there is a committee, each view change replaces the one before, so an old change delivered last wins.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void anOlderViewChangeGivenLastReplacesTheNewerOne(@TempDir Path dir) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).withoutViewFeed().build()) {
            cluster.startViews();
            var older = cluster.nodes()
                               .stream()
                               .flatMap(n -> n.received().stream())
                               .min(Comparator.comparingInt((ViewChange c) -> ChoamCluster.members(c.context()).size()))
                               .orElseThrow();
            assertTrue(ChoamCluster.members(older.context()).size() < cluster.nodes().size(),
                       "no view change with fewer members was delivered");

            cluster.nodes().forEach(n -> {
                n.choam().rotateViewKeys(n.received().getLast());
                n.choam().rotateViewKeys(older);
            });
            cluster.startChoam();

            assertFalse(cluster.awaitActive(cluster.nodes(), HELD), "the newer view was kept: " + cluster.states());
            for (var node : cluster.nodes()) {
                assertTrue(node.choamMembers().size() < cluster.nodes().size(), node.choam().logState());
            }
        }
    }

    /**
     * Pins a defect of Delos 0.5.1. CHOAM holds the view changes that wait for the next reconfiguration in
     * {@code ImmutablePendingViews}, whose constructor copies them into an unordered {@code Map.copyOf}. Its
     * {@code last()}, which CHOAM takes for the newest, is therefore any one of them.
     */
    @Test
    void onDelos051TheLastPendingViewIsNotTheNewestOne() {
        var context = DynamicContext.<Member>newBuilder().setCardinality(4).build();
        var pending = ImmutablePendingViews.EMPTY;
        var notNewest = 0;
        for (int i = 0; i < 64; i++) {
            var diadem = DigestAlgorithm.DEFAULT.getOrigin().prefix(i);
            pending = pending.add(diadem, context);
            if (!pending.last().diadem().equals(diadem)) {
                notNewest++;
            }
        }
        assertTrue(notNewest > 0, "last() was the newest view every time: the order is now kept");
        assertTrue(pending.advance().size() == 1, "advance keeps one");
    }

}
