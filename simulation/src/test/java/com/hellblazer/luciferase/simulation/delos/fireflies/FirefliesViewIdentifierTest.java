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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The view identifier of {@link FirefliesMembershipView} is the one the last Delos view change carried (RDR-025 phase 0,
 * D13).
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
    void thereIsNoIdentifierBeforeTheFirstViewChange() {
        assertNull(adapter.getCurrentViewId());
    }

    @Test
    void theIdentifierIsTheOneOfTheLastViewChangeAndNotTheContexts() {
        adapter.addListener(change -> { });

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

        assertEquals(java.util.List.of(digest("first"), digest("second")), carried);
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
