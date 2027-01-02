/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The sender of the batch hosts the region, waits for a backup of it that nobody has, and asks for the region to be
 * stopped (RDR-027, "Missing confirmed copy"). A node of a direct world only. The log decides it once, as it decides the
 * batch: a refused one does not count later.
 *
 * @param region   the region
 * @param epoch    its epoch
 * @param base     the backup that the sender waits for
 * @param answered the other nodes that said they have no copy of it, each with the run in which it said so, in
 *                 {@link OwnershipMap#NODE_ORDER}. The sender says the same of itself by asking
 */
public record RegionStop(UUID region, long epoch, BaseName base, Map<Digest, Long> answered) {

    public RegionStop {
        Objects.requireNonNull(region, "region");
        Objects.requireNonNull(base, "base");
        var sorted = new TreeMap<Digest, Long>(OwnershipMap.NODE_ORDER);
        sorted.putAll(Objects.requireNonNull(answered, "answered"));
        answered = Collections.unmodifiableMap(sorted);
    }
}
