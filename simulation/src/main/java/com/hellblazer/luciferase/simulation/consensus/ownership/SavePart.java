/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.google.protobuf.ByteString;

import java.util.Objects;

/**
 * What one node has of the world at a save mark, for {@link WorldCut} (RDR-025, "Saving a world"). It is not changed any
 * more, and can be written down on any thread while the node goes on.
 *
 * @param mark the batch that is the mark
 * @param last whether no node runs an entity from the mark on: it is a {@link Batch.Mark#STOP}, or the world stood still
 *             already
 * @param tick how far the node's world was. Nodes do not keep step, so parts of one save differ in it
 * @param maps the node's maps at the mark: their checkpoint, the same on all nodes
 * @param held what the node has
 */
public record SavePart(BatchId mark, boolean last, long tick, ByteString maps, Backup held) {

    public SavePart {
        Objects.requireNonNull(mark, "mark");
        Objects.requireNonNull(maps, "maps");
        Objects.requireNonNull(held, "held");
    }

    /** The height of the mark's block. */
    public long height() {
        return held.name().height();
    }
}
