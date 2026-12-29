/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The state of a region: its entities as its host left them (RDR-025, "Moving a region").
 *
 * @param region   the region
 * @param epoch    the epoch at which the host had it
 * @param entities the entities in it, those included that never moved and are in no map
 */
public record RegionState(UUID region, long epoch, List<Resident> entities) {

    /**
     * @param version  the ownership version, 0 for an entity that never moved
     * @param removing whether its removal was undecided
     */
    public record Resident(String entityId, long version, EntityState state, boolean removing) {
        public Resident {
            EntityIds.require(entityId);
            Objects.requireNonNull(state, "state");
            if (version < 0) {
                throw new IllegalArgumentException("version must not be negative: " + version);
            }
        }
    }

    public RegionState {
        Objects.requireNonNull(region, "region");
        entities = List.copyOf(entities);
    }
}
