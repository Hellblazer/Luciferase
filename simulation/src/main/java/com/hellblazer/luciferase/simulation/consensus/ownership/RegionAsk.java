/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.List;
import java.util.Objects;

/**
 * An operator wants the receiver to give these regions of its own to another node: he asked the sender, and only the
 * node that has a region can give it.
 *
 * @param target  the node that is to get them
 * @param regions the regions, each with the epoch at which the receiver hosts it: an old request is no request
 */
public record RegionAsk(Digest target, List<RegionMove.Given> regions) implements NodeMessage {

    public RegionAsk {
        Objects.requireNonNull(target, "target");
        regions = List.copyOf(regions);
    }
}
