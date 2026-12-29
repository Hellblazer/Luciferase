/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;
import java.util.UUID;

/**
 * The sender of the batch hosts the region, has its state, and has a confirmed backup that holds it: the wait ends.
 *
 * @param region the region
 * @param epoch  its epoch
 */
public record RegionArrival(UUID region, long epoch) {

    public RegionArrival {
        Objects.requireNonNull(region, "region");
    }
}
