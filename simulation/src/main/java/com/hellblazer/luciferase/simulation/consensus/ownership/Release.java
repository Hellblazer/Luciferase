/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/**
 * The sender owes the state of the entity and does not have it any more (RDR-025, "The transaction"): the owner starts it
 * from the snapshot in the map. What a run that is closed owed comes with its {@link Takeover}.
 *
 * @param entityId the entity
 * @param version  the handover version: the one that the move produced whose state is awaited
 */
public record Release(String entityId, long version) {

    public Release {
        EntityIds.require(entityId);
        if (version < 1) {
            throw new IllegalArgumentException("a handover version is that of an applied move: " + version);
        }
    }
}
