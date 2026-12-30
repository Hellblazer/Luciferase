/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Objects;

/**
 * An entry of a batch by which a member says that it has applied no batch of a node for longer than the node's lease
 * can last (RDR-025, "Taking over a dead node's entities"). It counts only if run and beats are those of the map at its
 * place in the log. The second that counts, from a second member, evicts the node. An operator who has made sure that the
 * node has stopped needs no second member: his entry evicts the node's run at once, whatever its beats are.
 *
 * @param node  the silent node
 * @param run   its current run
 * @param beats how many batches of that run were applied when the member found the node silent
 * @param byOperator whether an operator says so
 */
public record Silent(Digest node, long run, long beats, boolean byOperator) {

    public Silent(Digest node, long run, long beats) {
        this(node, run, beats, false);
    }

    public Silent {
        Objects.requireNonNull(node, "node");
        if (beats < 1) {
            throw new IllegalArgumentException("a run has a beat once it is open: " + beats);
        }
    }
}
