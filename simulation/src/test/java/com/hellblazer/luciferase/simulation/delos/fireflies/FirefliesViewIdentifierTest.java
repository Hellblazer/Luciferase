/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 * <p>
 * This file is part of the Luciferase Simulation Framework.
 * <p>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package com.hellblazer.luciferase.simulation.delos.fireflies;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.luciferase.simulation.causality.FirefliesViewMonitor;
import com.hellblazer.luciferase.simulation.delos.MembershipView;
import com.hellblazer.luciferase.simulation.delos.mock.DelosViewDouble;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.hellblazer.luciferase.simulation.delos.mock.DelosViewDouble.member;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The view identifier and the installed view of {@link FirefliesMembershipView} are those of the last Delos view change
 * (RDR-025 phase 0, D13).
 *
 * @author hal.hildebrand
 */
class FirefliesViewIdentifierTest {

    private final DelosViewDouble         delos   = new DelosViewDouble();
    private final FirefliesMembershipView adapter = new FirefliesMembershipView(delos.view());

    private static Digest digest(String name) {
        return DigestAlgorithm.DEFAULT.digest(name);
    }

    @Test
    void thereIsNoIdentifierAndNoViewBeforeTheFirstViewChange() {
        assertNull(adapter.getCurrentViewId());
        assertNull(adapter.installedView());
    }

    @Test
    void theIdentifierIsTheOneOfTheLastViewChangeAndNotTheContexts() {
        adapter.addListener(change -> {
        });

        delos.deliver(digest("first"));
        assertEquals(digest("first"), adapter.getCurrentViewId());
        assertFalse(delos.contextId().equals(adapter.getCurrentViewId()));

        delos.deliver(digest("second"));
        assertEquals(digest("second"), adapter.getCurrentViewId());
    }

    @Test
    void theIdentifierIsKeptWithNoListenerRegistered() {
        delos.deliver(digest("first"));

        assertEquals(digest("first"), adapter.getCurrentViewId());
    }

    @Test
    void theViewChangeCarriesTheIdentifierAndAListenerAlreadySeesIt() {
        var carried = new ArrayList<Digest>();
        var seenFromInside = new ArrayList<Digest>();
        adapter.addListener(change -> {
            carried.add(change.viewId());
            seenFromInside.add(adapter.getCurrentViewId());
        });

        delos.deliver(digest("first"));
        delos.deliver(digest("second"));

        assertEquals(List.of(digest("first"), digest("second")), carried);
        assertEquals(carried, seenFromInside);
    }

    @Test
    void aListenerThatThrowsDoesNotTakeTheChangeFromTheOthers() {
        var received = new ArrayList<MembershipView.ViewChange<Member>>();
        adapter.addListener(change -> {
            throw new IllegalStateException("a faulty listener");
        });
        adapter.addListener(received::add);

        delos.deliver(digest("first"));

        assertEquals(1, received.size());
    }

    @Test
    void theInstalledViewIsTheIdentifierAndTheMembersOfOneViewChange() {
        var a = member("a");
        var b = member("b");
        var c = member("c");
        delos.live(List.of(c), List.of(c));  // not what the view change carries

        delos.deliver(digest("first"), List.of(a, b));
        var first = adapter.installedView();

        assertNotNull(first);
        assertEquals(digest("first"), first.viewId());
        assertEquals(Set.of(a, b), first.members());
        assertSame(first, adapter.installedView(), "one object for one announcement");

        delos.deliver(digest("second"), List.of(a, b, c));
        var second = adapter.installedView();

        assertNotSame(first, second);
        assertEquals(digest("second"), second.viewId());
        assertEquals(Set.of(a, b, c), second.members());
        assertEquals(Set.of(a, b), first.members(), "the snapshot taken before does not change");
    }

    @Test
    void aMemberThatIsOfflineInTheLiveContextStaysInTheInstalledView() {
        var a = member("a");
        var accused = member("accused");
        delos.deliver(digest("first"), List.of(a, accused));

        // accused and given up on here; no view has left it out
        delos.live(List.of(a, accused), List.of(a));

        assertEquals(List.of(a), adapter.activeMembers().toList());
        assertEquals(Set.of(a, accused), adapter.installedView().members());
    }

    @Test
    void theInstalledViewIsPublishedBeforeTheListenersRun() {
        var seen = new ArrayList<MembershipView.InstalledView<Member>>();
        adapter.addListener(change -> seen.add(adapter.installedView()));
        var a = member("a");

        delos.deliver(digest("first"), List.of(a));

        assertEquals(1, seen.size());
        assertNotNull(seen.getFirst(), "no view from inside a listener");
        assertEquals(digest("first"), seen.getFirst().viewId());
        assertEquals(Set.of(a), seen.getFirst().members());
    }

    @Test
    void aViewTheMonitorHasNotRecordedIsNotStable() {
        // This listener runs before the monitor's, so it sees the new identifier while the monitor still holds the old
        var fromInside = new ArrayList<FirefliesViewMonitor.ViewStabilityCheck>();
        var monitors = new ArrayList<FirefliesViewMonitor>();
        adapter.addListener(change -> {
            if (!monitors.isEmpty()) {
                fromInside.add(monitors.getFirst().checkStability());
            }
        });
        delos.deliver(digest("first"));
        var monitor = new FirefliesViewMonitor(adapter, 3);
        monitors.add(monitor);
        assertTrue(monitor.checkStability().stable(), "the view received before the monitor was made");

        delos.deliver(digest("second"));

        assertEquals(1, fromInside.size());
        assertEquals(digest("second"), fromInside.getFirst().viewId());
        assertFalse(fromInside.getFirst().stable(), "a new identifier with the old view's stability");
    }
}
