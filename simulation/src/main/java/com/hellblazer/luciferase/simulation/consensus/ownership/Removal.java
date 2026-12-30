/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;
import java.util.UUID;

/**
 * A removal (RDR-025): the owner submits it when an entity that is in the map leaves the world. It counts only while the
 * sender's run hosts the entity's region at that epoch.
 *
 * @param region the region the ownership map names
 * @param epoch  that region's epoch
 */
public record Removal(String entityId, long version, UUID region, long epoch) {

    public Removal {
        EntityIds.require(entityId);
        Objects.requireNonNull(region, "region");
        if (version < 0) {
            throw new IllegalArgumentException("version must not be negative: " + version);
        }
        if (epoch < 0) {
            throw new IllegalArgumentException("epoch must not be negative: " + epoch);
        }
    }
}
