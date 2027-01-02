/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Objects;
import java.util.UUID;

/**
 * The operator has a stopped region started again (RDR-027, "Operator-controlled restart"): at the node
 * {@code target}, from the backup that it was stopped on. It names the stop by the region's epoch and that backup, so
 * that one asked for an earlier stop does not count.
 *
 * @param region the stopped region
 * @param epoch  its epoch
 * @param base   the backup that it was stopped on
 * @param target the node that gets the region
 */
public record RegionRestart(UUID region, long epoch, BaseName base, Digest target) {

    public RegionRestart {
        Objects.requireNonNull(region, "region");
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(target, "target");
    }
}
