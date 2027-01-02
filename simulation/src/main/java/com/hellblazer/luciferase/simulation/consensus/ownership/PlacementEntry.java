/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.Objects;
import java.util.UUID;

/**
 * A region: a bubble, its cell and the node that hosts it (RDR-025, "The placement map").
 *
 * @param bubble the bubble's identifier
 * @param cell   the partition cell of the bubble
 * @param node   the hosting node; of a region that is stopped ({@link Hosting#isStopped}), which has no host, the last one
 */
public record PlacementEntry(UUID bubble, TetreeKey<?> cell, Digest node) {

    public PlacementEntry {
        Objects.requireNonNull(bubble, "bubble");
        Objects.requireNonNull(cell, "cell");
        Objects.requireNonNull(node, "node");
    }
}
