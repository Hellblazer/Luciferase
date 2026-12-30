/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing.fault;

import java.util.Set;
import java.util.UUID;

/**
 * Told when the membership of a partition changes. It is the seam for whatever knows the membership, in a deployment
 * the Fireflies view; this module neither observes a view nor decides which partition a member belongs to.
 *
 * @author hal.hildebrand
 */
@FunctionalInterface
public interface PartitionMembershipListener {

    /**
     * The membership of a partition changed.
     *
     * @param partitionId  the partition
     * @param presentNodes every node of the partition that is present now, not only those that came or went
     */
    void membershipChanged(UUID partitionId, Set<UUID> presentNodes);
}
