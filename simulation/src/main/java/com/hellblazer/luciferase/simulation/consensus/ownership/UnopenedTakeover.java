/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Objects;
import java.util.UUID;

/**
 * One region of a node that never opened a run goes to another node, on an operator's command (RDR-027, "Takeover before
 * a node opens its first run"). A node of a direct world only. A {@link Takeover} names a closed run, and such a node has
 * none, so the item names the region's epoch. The log decides each item by itself: the region has to be placed on the
 * absent node at that epoch, with no run, so that nothing can have run there and nothing is stopped there. The new host
 * gets the region at the next epoch and waits for its first backup ({@link Hosting.Wait#noBackupYet}). That the world
 * is the same needs no check of its own, since a log belongs to one world.
 *
 * @param region the region
 * @param absent the node that the region is placed on and that never opened a run
 * @param epoch  the region's epoch
 * @param target the new host. If it may not host by then, the sender of the batch gets the region, if that one may
 */
public record UnopenedTakeover(UUID region, Digest absent, long epoch, Digest target) {

    public UnopenedTakeover {
        Objects.requireNonNull(region, "region");
        Objects.requireNonNull(absent, "absent");
        Objects.requireNonNull(target, "target");
    }
}
