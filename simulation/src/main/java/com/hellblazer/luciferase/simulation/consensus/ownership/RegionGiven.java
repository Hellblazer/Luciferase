/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;

/**
 * What the sender had of a region when the log gave it to the receiver (RDR-025, "Moving a region"). It is sent again
 * until the log says that it has come.
 *
 * @param run the sender's run, which hosted the region
 */
public record RegionGiven(long run, RegionState state) implements NodeMessage {

    public RegionGiven {
        Objects.requireNonNull(state, "state");
    }
}
