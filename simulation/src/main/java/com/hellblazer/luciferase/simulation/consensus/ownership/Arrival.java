/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/**
 * The sender of the batch owns the entity and has its state (RDR-025, "The transaction"): the wait for it ends.
 *
 * @param entityId the entity
 * @param version  the handover version: the one that the move produced whose state was awaited
 */
public record Arrival(String entityId, long version) {

    public Arrival {
        EntityIds.require(entityId);
        if (version < 1) {
            throw new IllegalArgumentException("a handover version is that of an applied move: " + version);
        }
    }
}
