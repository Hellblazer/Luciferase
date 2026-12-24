/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.Objects;
import java.util.UUID;

/**
 * A bubble, its cell and the node that hosts it (RDR-025, "The placement map"). A seed entry and an entry of the map
 * have no {@code change}; an entry that an operator's reassignment puts into a batch names the lost node and its run.
 *
 * @param bubble the bubble's identifier
 * @param cell   the partition cell of the bubble
 * @param node   the hosting node; in a change, the receiving node
 * @param change null, except in a reassignment's entry
 */
public record PlacementEntry(UUID bubble, TetreeKey<?> cell, Digest node, Change change) {

    public PlacementEntry {
        Objects.requireNonNull(bubble, "bubble");
        Objects.requireNonNull(cell, "cell");
        Objects.requireNonNull(node, "node");
    }

    public PlacementEntry(UUID bubble, TetreeKey<?> cell, Digest node) {
        this(bubble, cell, node, null);
    }

    /** What makes a placement entry a reassignment's: the lost node and the run the command started with. */
    public record Change(Digest lost, SourceRun sourceRun) {
        public Change {
            Objects.requireNonNull(lost, "lost");
            Objects.requireNonNull(sourceRun, "sourceRun");
        }
    }
}
