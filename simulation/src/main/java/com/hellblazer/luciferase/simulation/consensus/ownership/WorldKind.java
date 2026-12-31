/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/**
 * How the entities of a world go from node to node (RDR-027, "Direct handover"). One world uses one way from its first
 * batch to its last: its batches, its checkpoints and its maps are of one format, and each refuses the other's.
 */
public enum WorldKind {
    /** Every move of an entity is an entry in the log. */
    LOGGED(Batch.FORMAT),
    /** The nodes hand entities to one another; the log holds who has a region and which backup is confirmed. */
    DIRECT(Batch.DIRECT_FORMAT);

    private final int format;

    WorldKind(int format) {
        this.format = format;
    }

    /** The format of the world's batches and checkpoints. */
    public int format() {
        return format;
    }
}
