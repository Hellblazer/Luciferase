/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 * <p>
 * This file is part of the Luciferase Simulation Framework.
 * <p>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package com.hellblazer.luciferase.simulation.delos.fireflies;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import com.hellblazer.luciferase.simulation.integration.TestClusterBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Assumption A1 of RDR-025 on real Fireflies views: a listener registered before its node joins receives every view
 * change from the node's first view on, each with its own identifier.
 * <p>
 * Six nodes start in three waves and one then crashes, so there are several views. The first node bootstraps the cluster
 * and so sees every view there is. What every other node received must be exactly what the first node received from that
 * node's first view on: a view missing from either side shows.
 *
 * @author hal.hildebrand
 */
class FirefliesRealViewIdentifierTest {

    private static final int      NODES  = 6;
    private static final Duration GOSSIP = Duration.ofMillis(5);

    private TestClusterBuilder.TestCluster cluster;

    private final List<FirefliesMembershipView>                            adapters = new ArrayList<>();
    private final List<CopyOnWriteArrayList<MembershipView.ViewChange<Member>>> changes  = new ArrayList<>();

    @AfterEach
    void tearDown() {
        adapters.forEach(FirefliesMembershipView::close);
        if (cluster != null) {
            cluster.close();
        }
    }

    @Test
    @Timeout(60)
    void everyViewChangeReachesAListenerRegisteredBeforeItsNodeJoins() throws Exception {
        cluster = new TestClusterBuilder().cardinality(NODES).build();
        var views = cluster.getViews();
        for (var view : views) {
            var adapter = new FirefliesMembershipView(view);
            var received = new CopyOnWriteArrayList<MembershipView.ViewChange<Member>>();
            adapter.addListener(received::add);
            adapters.add(adapter);
            changes.add(received);
            assertNull(adapter.getCurrentViewId(), "no identifier before the node has a view");
        }
        var seeds = List.of(new Seed(cluster.getMembers().values().iterator().next().getIdentifier().getIdentifier(),
                                     "0"));

        start(views.subList(0, 1), Collections.emptyList());
        awaitSameView(1);
        start(views.subList(1, 4), seeds);
        awaitSameView(4);
        start(views.subList(4, NODES), seeds);
        var full = awaitSameView(NODES);

        // An adapter made after the node joined has no identifier until the next view change
        var late = new FirefliesMembershipView(views.getFirst());
        adapters.add(late);
        assertNull(late.getCurrentViewId(), "registered after the view was installed");

        cluster.crash(NODES - 1);
        var after = awaitSameView(NODES - 1);
        assertNotEquals(full, after, "the identifier changes when a member leaves");
        awaitTrue(() -> after.equals(late.getCurrentViewId()), "the late adapter gets the next view");

        var kernel = identifiers(0);
        var contextId = views.getFirst().getContext().getId();
        for (var node = 0; node < NODES; node++) {
            var seen = identifiers(node);
            var description = "node " + node + " saw " + seen + ", the first node " + kernel;

            var self = views.get(node).getNodeId();
            assertTrue(changes.get(node).getFirst().joined().stream().anyMatch(m -> m.getId().equals(self)),
                       "node " + node + " receives its first view, the one it is in");
            seen.forEach(id -> assertNotNull(id, description));
            assertEquals(seen.size(), new HashSet<>(seen).size(), "each view its own identifier: " + description);
            assertFalse(seen.contains(contextId), "not the context identifier: " + description);

            var first = kernel.indexOf(seen.getFirst());
            assertTrue(first >= 0, description);
            // The node that crashed stops receiving; it is compared up to the last view it got
            var end = node == NODES - 1 ? kernel.indexOf(seen.getLast()) + 1 : kernel.size();
            assertTrue(seen.contains(full), "every node saw the view of all " + NODES + ": " + description);
            assertEquals(new HashSet<>(kernel.subList(first, end)), new HashSet<>(seen),
                         "no view missed: " + description);
        }
        assertTrue(kernel.size() >= 4, "bootstrap, two waves of joins and a departure: " + kernel);

        // The members that joined and left, added up, are the membership: no change to it went missing
        var survivors = IntStream.range(0, NODES - 1).mapToObj(i -> views.get(i).getNodeId())
                                 .collect(Collectors.toSet());
        for (var node = 0; node < NODES - 1; node++) {
            var members = new HashSet<Digest>();
            for (var change : changes.get(node)) {
                change.joined().forEach(m -> members.add(m.getId()));
                change.left().forEach(m -> members.remove(m.getId()));
            }
            assertEquals(survivors, members, "membership of node " + node + " from its view changes");
        }
    }

    private List<Digest> identifiers(int node) {
        return changes.get(node).stream().map(MembershipView.ViewChange::viewId).toList();
    }

    private void start(List<View> views, List<Seed> seeds) throws InterruptedException {
        var joined = new CountDownLatch(views.size());
        views.forEach(v -> v.start(joined::countDown, GOSSIP, seeds));
        assertTrue(joined.await(30, TimeUnit.SECONDS), "views did not join");
    }

    /**
     * Wait until the first {@code count} nodes have {@code count} active members and all hold the same identifier, the
     * last one each received.
     */
    private Digest awaitSameView(int count) throws InterruptedException {
        BooleanSupplier agreed = () -> {
            var ids = new HashSet<Digest>();
            for (var node = 0; node < count; node++) {
                var view = cluster.getView(node);
                var id = adapters.get(node).getCurrentViewId();
                if (view.getContext().activeCount() != count || view.getContext().allMembers().count() != count
                || id == null) {
                    return false;
                }
                ids.add(id);
            }
            return ids.size() == 1;
        };
        awaitTrue(agreed, count + " nodes in one view");
        return adapters.getFirst().getCurrentViewId();
    }

    private void awaitTrue(BooleanSupplier condition, String what) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("timed out waiting for " + what + "; identifiers received per node: "
                     + IntStream.range(0, changes.size()).mapToObj(this::identifiers).toList());
            }
            Thread.sleep(20);
        }
    }
}
