/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The sender of the batch gives regions to another node (RDR-025, "Moving a region"). The log takes all of it or
 * nothing.
 *
 * @param target      the node that gets them
 * @param regions     the regions, each with the epoch at which the sender hosts it
 * @param corrections the entities in them, or placed in them by the map, that are in another region than the map says
 */
public record RegionMove(Digest target, List<Given> regions, List<Correction> corrections) {

    public record Given(UUID region, long epoch) {
        public Given {
            Objects.requireNonNull(region, "region");
        }
    }

    public RegionMove {
        Objects.requireNonNull(target, "target");
        regions = List.copyOf(regions);
        corrections = List.copyOf(corrections);
        if (regions.isEmpty() || regions.stream().map(Given::region).distinct().count() != regions.size()) {
            throw new IllegalArgumentException("a region move names each of its regions once: " + regions);
        }
    }
}
