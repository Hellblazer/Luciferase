/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.fault;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** What a partition's membership does to the fault handler through the adapter. */
class HeartbeatMembershipAdapterTest {

    private final DefaultFaultHandler        handler = new DefaultFaultHandler(FaultConfiguration.defaultConfig(),
                                                                              new InMemoryPartitionTopology());
    private final HeartbeatMembershipAdapter adapter = new HeartbeatMembershipAdapter(handler);
    private final UUID                       partition = UUID.randomUUID();
    private final UUID                       a = UUID.randomUUID();
    private final UUID                       b = UUID.randomUUID();
    private final UUID                       c = UUID.randomUUID();

    @Test
    void thePresentNodesAreKnownAndHealthy() {
        adapter.membershipChanged(partition, Set.of(a, b, c));

        assertNodes(3, 3, PartitionStatus.HEALTHY);
    }

    @Test
    void aPartitionIsSuspectedWhenMostOfItsNodesAreAbsent() {
        adapter.membershipChanged(partition, Set.of(a, b, c));

        adapter.membershipChanged(partition, Set.of(a, b));
        assertNodes(3, 2, PartitionStatus.HEALTHY);

        adapter.membershipChanged(partition, Set.of(a));
        assertNodes(3, 1, PartitionStatus.SUSPECTED);
    }

    // The present nodes are recorded before the absent ones are reported: the newcomers count toward the majority
    @Test
    void nodesThatReplaceOthersCountTowardTheMajorityBeforeTheDepartedAreReported() {
        var d = UUID.randomUUID();
        var e = UUID.randomUUID();
        adapter.membershipChanged(partition, Set.of(a, b, c));

        adapter.membershipChanged(partition, Set.of(a, d, e));

        assertNodes(5, 3, PartitionStatus.HEALTHY);
    }

    // The return of its nodes does not restore a suspected partition, so its confirmation time still runs out
    @Test
    void aSuspectedPartitionWhoseNodesAllReturnStillFailsUnlessMarkedHealthy() {
        var clock = new TestClock(1000L);
        handler.setClock(clock);
        handler.start();
        adapter.membershipChanged(partition, Set.of(a, b, c));
        adapter.membershipChanged(partition, Set.of(a));
        adapter.membershipChanged(partition, Set.of(a, b, c));

        clock.advance(FaultConfiguration.defaultConfig().failureConfirmationMs());
        handler.checkTimeouts();

        assertNodes(3, 3, PartitionStatus.FAILED);
    }

    @Test
    void anEmptyMembershipSuspectsAPartitionWhoseNodesWereSeen() {
        adapter.membershipChanged(partition, Set.of(a, b, c));

        adapter.membershipChanged(partition, Set.of());

        assertNodes(3, 0, PartitionStatus.SUSPECTED);
    }

    @Test
    void aNodeThatReturnsCountsAsHealthyAndRestoresNoStatus() {
        adapter.membershipChanged(partition, Set.of(a, b, c));
        adapter.membershipChanged(partition, Set.of(a));

        adapter.membershipChanged(partition, Set.of(a, b, c));

        assertNodes(3, 3, PartitionStatus.SUSPECTED);
    }

    @Test
    void aNodeStillAbsentIsReportedAgainAfterThePartitionIsMarkedHealthy() {
        adapter.membershipChanged(partition, Set.of(a, b, c));
        adapter.membershipChanged(partition, Set.of(a));
        handler.markHealthy(partition);
        assertNodes(3, 3, PartitionStatus.HEALTHY);

        adapter.membershipChanged(partition, Set.of(a));

        assertNodes(3, 1, PartitionStatus.SUSPECTED);
    }

    @Test
    void aPartitionNeverSeenWithNobodyPresentIsNotReported() {
        adapter.membershipChanged(partition, Set.of());

        assertNull(handler.checkHealth(partition));
    }

    private void assertNodes(int known, int healthy, PartitionStatus status) {
        var view = handler.getPartitionView(partition);
        assertEquals(known, view.nodeCount());
        assertEquals(healthy, view.healthyNodes());
        assertEquals(status, view.status());
    }
}
