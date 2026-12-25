/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Objects;

/**
 * A batch identifier (RDR-025): {@code node} is the member digest, which survives a restart; {@code run} is a random
 * value chosen when the node starts; {@code sequence} counts the batches of that run.
 */
public record BatchId(Digest node, long run, long sequence) {

    public BatchId {
        Objects.requireNonNull(node, "node");
        if (sequence < 0) {
            throw new IllegalArgumentException("sequence must not be negative: " + sequence);
        }
    }
}
