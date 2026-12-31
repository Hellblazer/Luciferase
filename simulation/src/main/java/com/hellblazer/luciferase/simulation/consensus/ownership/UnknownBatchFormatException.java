/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/**
 * A batch or checkpoint whose {@code format} is not that of the world it is read for: one that this build does not know,
 * or that of the other {@link WorldKind}. A node that meets one is to stop and exit; the exit belongs to the node of
 * phase 3, and nothing here does it.
 */
public final class UnknownBatchFormatException extends RuntimeException {

    private final int format;

    /** In a world whose entities go through the log. */
    public UnknownBatchFormatException(int format) {
        this(format, Batch.FORMAT);
    }

    /** @param applied the format of the world that the batch or checkpoint was read for */
    public UnknownBatchFormatException(int format, int applied) {
        super("unknown batch format " + format + "; this world applies format " + applied);
        this.format = format;
    }

    public int format() {
        return format;
    }
}
