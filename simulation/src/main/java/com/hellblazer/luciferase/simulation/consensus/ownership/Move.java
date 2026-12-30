/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;
import java.util.UUID;

/**
 * A move of an entity from a region of the sender to another region (RDR-025, "The transaction" and "Moving a region").
 * It names regions and no node: whoever hosts the target region when the move is decided gets the entity. It counts only
 * while the sender's run hosts the region that the entity leaves, at that epoch.
 *
 * @param entityId     the entity
 * @param version      the ownership version the source believes is current
 * @param region       the region it leaves: the one the ownership map names or, for an entity that never moved, the one
 *                     that holds it
 * @param epoch        that region's epoch
 * @param targetBubble the region it goes to; one of the sender's own in a withdrawal
 * @param state        the entity when the move was proposed: what the new owner starts from if the source's last state
 *                     never comes
 */
public record Move(String entityId, long version, UUID region, long epoch, UUID targetBubble, EntityState state) {

    public Move {
        EntityIds.require(entityId);
        Objects.requireNonNull(region, "region");
        Objects.requireNonNull(targetBubble, "targetBubble");
        Objects.requireNonNull(state, "state");
        if (version < 0) {
            throw new IllegalArgumentException("version must not be negative: " + version);
        }
        if (epoch < 1) {
            throw new IllegalArgumentException("epochs start at 1: " + epoch);
        }
    }
}
