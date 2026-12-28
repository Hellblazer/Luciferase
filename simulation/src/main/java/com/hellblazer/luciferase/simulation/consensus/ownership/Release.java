/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/**
 * Nobody will send the state of the entity any more (RDR-025, "The transaction"): its owner starts it from the snapshot
 * in the map. The node that owes the state submits it, having lost the entity in a restart; or an operator's command
 * does, for a node that is lost.
 *
 * @param entityId  the entity
 * @param version   the handover version: the one that the move produced whose state is awaited
 * @param sourceRun null, except in a release made by an operator's command: the run of the node that owes the state
 */
public record Release(String entityId, long version, SourceRun sourceRun) {

    public Release {
        EntityIds.require(entityId);
        if (version < 1) {
            throw new IllegalArgumentException("a handover version is that of an applied move: " + version);
        }
    }
}
