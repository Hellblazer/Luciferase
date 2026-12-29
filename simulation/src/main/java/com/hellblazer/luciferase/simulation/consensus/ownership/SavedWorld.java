/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * A whole world as its nodes saved it at one mark: what a new cluster with an empty log can begin from (RDR-025, "Saving
 * a world"). The nodes of the new cluster may be others, and fewer or more. All of them are given the same save.
 *
 * @param id       tells this save from any other: the log of the new cluster names it, and a node that was given another
 *                 one does not go on
 * @param tick     the highest that a node's world had reached ({@link SavePart#tick})
 * @param settings what the program that runs the world saved beside the entities
 * @param regions  the regions at the mark, with their cells
 * @param entities the entities, by identifier
 */
public record SavedWorld(Digest id, long tick, ByteString settings, Map<UUID, TetreeKey<?>> regions,
                         Map<String, Entity> entities) {

    /** An entity: the region that held it, and its state. */
    public record Entity(UUID region, EntityState state) {
        public Entity {
            Objects.requireNonNull(region, "region");
            Objects.requireNonNull(state, "state");
        }
    }

    public SavedWorld {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(settings, "settings");
        regions = Collections.unmodifiableMap(new TreeMap<>(regions));
        entities = Collections.unmodifiableMap(new TreeMap<>(entities));
        for (var entity : entities.entrySet()) {
            EntityIds.require(entity.getKey());
            if (!regions.containsKey(entity.getValue().region())) {
                throw new IllegalArgumentException("in no region of the save: " + entity.getKey());
            }
        }
    }
}
