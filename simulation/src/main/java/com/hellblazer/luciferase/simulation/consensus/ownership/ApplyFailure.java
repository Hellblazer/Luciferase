/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;

/**
 * A node cannot apply a batch (RDR-025, "Failures"). The node is to log the reason, stop running every entity and exit:
 * that is the node of phase 3, and nothing here does it. A subscriber is only told.
 *
 * @param cause  which of the two
 * @param height the height of the block with the batch
 * @param error  what was thrown
 */
public record ApplyFailure(Cause cause, long height, Throwable error) {

    public enum Cause {
        /** The batch's, or a checkpoint's, {@code format} is unknown to this build. */
        UNKNOWN_FORMAT,
        /** Decoding or applying it threw. */
        APPLY_THREW
    }

    public ApplyFailure {
        Objects.requireNonNull(cause, "cause");
        Objects.requireNonNull(error, "error");
    }

    /** The failure that {@code error} is, so that every log implementation reports the same cause. */
    public static ApplyFailure of(long height, Throwable error) {
        var cause = error instanceof UnknownBatchFormatException ? Cause.UNKNOWN_FORMAT : Cause.APPLY_THREW;
        return new ApplyFailure(cause, height, error);
    }
}
