/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/** A batch or checkpoint whose {@code format} this build does not know. A node that meets one stops and exits. */
public final class UnknownBatchFormatException extends RuntimeException {

    private final int format;

    public UnknownBatchFormatException(int format) {
        super("unknown batch format " + format + "; this build applies format " + Batch.FORMAT);
        this.format = format;
    }

    public int format() {
        return format;
    }
}
