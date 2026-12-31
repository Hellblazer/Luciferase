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
 * @param tick   in a direct world, the tick of the sender's backup that holds the region ({@link BackupName#tick}): the
 *               arrival counts only once the log has confirmed that backup or a later one. 0 in any other world
 */
public record RegionArrival(UUID region, long epoch, long tick) {

    public RegionArrival {
        Objects.requireNonNull(region, "region");
        if (tick < 0) {
            throw new IllegalArgumentException("no backup has tick " + tick);
        }
    }

    /** Of a world in which an arrival names no backup. */
    public RegionArrival(UUID region, long epoch) {
        this(region, epoch, 0);
    }
}
