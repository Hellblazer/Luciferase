/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/**
 * The state message (RDR-025, "The state message"): what the entity was when its source stopped it, after the log had
 * decided the move. It is not in the log and decides nothing.
 *
 * @param entityId the entity
 * @param version  the handover version: the one that the move produced
 * @param state    what the owner starts from, or null if the entity was removed at its source while the move was
 *                 undecided: the owner then submits the removal
 */
public record HandoverState(String entityId, long version, EntityState state) implements NodeMessage {

    public HandoverState {
        EntityIds.require(entityId);
        if (version < 1) {
            throw new IllegalArgumentException("a handover version is that of an applied move: " + version);
        }
    }

    /** Whether the entity left the world at its source. */
    public boolean removed() {
        return state == null;
    }
}
