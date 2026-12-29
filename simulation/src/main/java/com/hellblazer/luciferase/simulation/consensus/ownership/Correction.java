/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;
import java.util.UUID;

/**
 * An entity is in another region than the ownership map says: it crossed inside its node, which needs no log entry
 * (RDR-025, "Moving a region"). In a takeover it also says that the entity was there: its state had arrived.
 *
 * @param entityId the entity
 * @param version  its ownership version
 * @param region   the region that holds it
 */
public record Correction(String entityId, long version, UUID region) {

    public Correction {
        EntityIds.require(entityId);
        Objects.requireNonNull(region, "region");
        if (version < 1) {
            throw new IllegalArgumentException("an entity that never moved is not in the map: " + version);
        }
    }
}
