/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Objects;
import java.util.UUID;

/**
 * A move (RDR-025, "The transaction").
 *
 * @param entityId     the entity
 * @param version      the ownership version the source believes is current
 * @param source       the node the entity leaves
 * @param target       the node that gets it; equal to {@code source} in a withdrawal
 * @param targetBubble the bubble, as the placement map names it
 * @param state        what the target starts from
 * @param sourceRun    null, except in a move made by an operator's reassignment: the lost node's run
 */
public record Move(String entityId, long version, Digest source, Digest target, UUID targetBubble, EntityState state,
                   SourceRun sourceRun) {

    public Move {
        Objects.requireNonNull(entityId, "entityId");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(targetBubble, "targetBubble");
        Objects.requireNonNull(state, "state");
        if (version < 0) {
            throw new IllegalArgumentException("version must not be negative: " + version);
        }
    }
}
