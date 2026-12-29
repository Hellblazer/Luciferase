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
import java.util.Set;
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
 * The view identifier and the installed view on real Fireflies views (RDR-025 phase 0, assumption A1): a listener
 * registered before its node joins receives every view change from the node's first view on, in order, each with its own
 * identifier, and the members that hold one identifier hold one set of members.
 * <p>
 * Six nodes start in three waves and one is then stopped, so there are several views. The first node bootstraps the
 * cluster and so sees every view there is. What every other node received must be what the first node received from that
 * node's first view on, in the same order.
 *
 * @author hal.hildebrand
 */
class FirefliesRealViewIdentifierTest {

    private static final int      NODES  = 6;
    private static final Duration GOSSIP = Duration.ofMillis(5);
    // Delos gives an accused member 5 s to answer and waits 2 s more before it votes, so removing the stopped node takes
    // at least that long: 10 s would leave nothing for a slow runner
    private static final Duration WAIT   = Duration.ofSeconds(30);
    // From a view being published to the listeners having it
    private static final Duration RECEIPT = Duration.ofSeconds(10);

    private TestClusterBuilder.TestCluster cluster;

    private final List<FirefliesMembershipView>                                  adapters = new ArrayList<>();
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
    void everyViewChangeReachesAListenerAndTheSurvivorsOfAStoppedMemberPublishOneView() throws Exception {
        cluster = new TestClusterBuilder().cardinality(NODES).build();
        var views = cluster.getViews();
        for (var view : views) {
            var adapter = new FirefliesMembershipView(view);
            var received = new CopyOnWriteArrayList<MembershipView.ViewChange<Member>>();
            adapter.addListener(received::add);
            adapters.add(adapter);
            changes.add(received);
            assertNull(adapter.getCurrentViewId(), "no identifier before the node has a view");
            assertNull(adapter.installedView(), "no view before the node has one");
        }
        var nodeIds = views.stream().map(View::getNodeId).toList();
        var seeds = List.of(new Seed(cluster.getMember(0).getIdentifier().getIdentifier(), "0"));

        start(views.subList(0, 1), Collections.emptyList());
        awaitSameView(1);
        start(views.subList(1, 4), seeds);
        awaitSameView(4);
        start(views.subList(4, NODES), seeds);
        var full = awaitSameView(NODES);
        awaitReceived(full, NODES);
        assertEquals(Set.copyOf(nodeIds), full.members(), "the view of all " + NODES);

        // An adapter made after the node joined has no view until the next view change
        var late = new FirefliesMembershipView(views.getFirst());
        adapters.add(late);
        var lateChanges = new CopyOnWriteArrayList<MembershipView.ViewChange<Member>>();
        late.addListener(lateChanges::add);
        assertNull(late.getCurrentViewId(), "registered after the view was installed");
        assertNull(late.installedView());

        cluster.stopMember(NODES - 1);
        var after = awaitSameView(NODES - 1);
        awaitReceived(after, NODES - 1);
        assertNotEquals(full.id(), after.id(), "the identifier changes when a member leaves");
        assertEquals(Set.copyOf(nodeIds.subList(0, NODES - 1)), after.members(), "the survivors' view");
        awaitTrue(() -> lateChanges.stream().anyMatch(c -> after.id().equals(c.viewId())),
                  "the late adapter gets the next view");
        assertEquals(after, published(late));
        // it never saw the stopped member join, and still reports that it left
        assertTrue(lateChanges.stream().flatMap(c -> c.left().stream())
                              .anyMatch(m -> m.getId().equals(nodeIds.get(NODES - 1))),
                   "the departure of a member that was there before the adapter");

        var kernel = identifiers(0);
        var contextId = views.getFirst().getContext().getId();
        for (var node = 0; node < NODES; node++) {
            var seen = identifiers(node);
            var description = "node " + node + " saw " + seen + ", the first node " + kernel;

            var self = nodeIds.get(node);
            assertTrue(changes.get(node).getFirst().joined().stream().anyMatch(m -> m.getId().equals(self)),
                       "node " + node + " receives its first view, the one it is in");
            seen.forEach(id -> assertNotNull(id, description));
            assertEquals(seen.size(), new HashSet<>(seen).size(), "each view its own identifier: " + description);
            assertFalse(seen.contains(contextId), "not the context identifier: " + description);
            assertTrue(seen.contains(full.id()), "every node saw the view of all " + NODES + ": " + description);

            var first = kernel.indexOf(seen.getFirst());
            assertTrue(first >= 0, description);
            // The stopped node receives nothing more; it is compared up to the last view it got
            var end = node == NODES - 1 ? first + seen.size() : kernel.size();
            assertTrue(end <= kernel.size(), description);
            assertEquals(kernel.subList(first, end), seen, "no view missed, and in order: " + description);
        }
        assertTrue(kernel.size() >= 4, "bootstrap, two waves of joins and a departure: " + kernel);

        // The members that joined and left, added up, are the membership: no change to it went missing
        for (var node = 0; node < NODES - 1; node++) {
            var members = new HashSet<Digest>();
            for (var change : changes.get(node)) {
                change.joined().forEach(m -> members.add(m.getId()));
                change.left().forEach(m -> members.remove(m.getId()));
            }
            assertEquals(after.members(), members, "membership of node " + node + " from its view changes");
        }
    }

    /** An installed view by value: the identifier and the identifiers of its members. */
    private record Published(Digest id, Set<Digest> members) {
    }

    private static Published published(FirefliesMembershipView adapter) {
        var installed = adapter.installedView();
        return installed == null ? null
                                 : new Published(installed.viewId(), installed.members()
                                                                              .stream()
                                                                              .map(Member::getId)
                                                                              .collect(Collectors.toSet()));
    }

    private List<Digest> identifiers(int node) {
        return changes.get(node).stream().map(MembershipView.ViewChange::viewId).toList();
    }

    private void start(List<View> views, List<Seed> seeds) throws InterruptedException {
        var joined = new CountDownLatch(views.size());
        views.forEach(v -> v.start(joined::countDown, GOSSIP, seeds));
        assertTrue(joined.await(WAIT.toSeconds(), TimeUnit.SECONDS), "views did not join");
    }

    /** Wait until the first {@code count} nodes publish one and the same view of {@code count} members. */
    private Published awaitSameView(int count) throws InterruptedException {
        BooleanSupplier agreed = () -> {
            var first = published(adapters.getFirst());
            return first != null && first.members().size() == count && IntStream.range(1, count)
                                                                              .allMatch(i -> first.equals(
                                                                              published(adapters.get(i))));
        };
        awaitTrue(agreed, count + " nodes in one view of " + count);
        return published(adapters.getFirst());
    }

    /**
     * A view is published before the listeners are told of it, so what they collected is read only once the first
     * {@code count} nodes' listeners have this one.
     */
    private void awaitReceived(Published view, int count) throws InterruptedException {
        awaitTrue(() -> IntStream.range(0, count).allMatch(i -> identifiers(i).contains(view.id())),
                  "the listeners of " + count + " nodes to receive " + view.id(), RECEIPT);
    }

    private void awaitTrue(BooleanSupplier condition, String what) throws InterruptedException {
        awaitTrue(condition, what, WAIT);
    }

    private void awaitTrue(BooleanSupplier condition, String what, Duration within) throws InterruptedException {
        var deadline = System.nanoTime() + within.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("timed out waiting for " + what + "; identifiers received per node: "
                     + IntStream.range(0, changes.size()).mapToObj(this::identifiers).toList());
            }
            Thread.sleep(20);
        }
    }
}
