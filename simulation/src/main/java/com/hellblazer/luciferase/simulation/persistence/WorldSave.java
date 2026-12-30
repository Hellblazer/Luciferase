/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.persistence;

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.lucien.world.proto.PredatorPreyRun;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * A whole world between two steps: every bubble with its cell and every entity with its state. {@link WorldSaveFiles}
 * writes and reads it.
 * <p>
 * A save has every identifier once and every entity in one of its bubbles; anything else is refused here, so neither a
 * faulty world nor a faulty file gets further.
 *
 * @param tick       the last step the world had finished
 * @param stepMillis the simulated time of one step
 * @param run        the settings and counters of the program that ran the world
 * @param bubbles    every bubble
 * @param entities   every entity
 */
public record WorldSave(long tick, int stepMillis, PredatorPreyRun run, List<Bubble> bubbles, List<Entity> entities) {

    /**
     * @param noSplitBefore    the tick before which the bubble is not split, 0 for none
     * @param noCollapseBefore the tick before which it is not collapsed into its parent, 0 for none
     */
    public record Bubble(UUID id, TetreeKey<?> cell, long noSplitBefore, long noCollapseBefore) {
        public Bubble {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(cell, "cell");
        }
    }

    /** @param bubble the bubble that holds the entity */
    public record Entity(String id, UUID bubble, EntityState state) {
        public Entity {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(bubble, "bubble");
            Objects.requireNonNull(state, "state");
        }
    }

    public WorldSave {
        Objects.requireNonNull(run, "run");
        if (tick < 0 || stepMillis <= 0) {
            throw new IllegalArgumentException("tick " + tick + " with a step of " + stepMillis + " ms");
        }
        bubbles = List.copyOf(bubbles);
        entities = List.copyOf(entities);
        var ids = new HashSet<UUID>();
        var cells = new HashSet<TetreeKey<?>>();
        for (var bubble : bubbles) {
            if (!ids.add(bubble.id()) || !cells.add(bubble.cell())) {
                throw new IllegalArgumentException("bubble " + bubble.id() + " or its cell " + bubble.cell()
                                                   + " is in the world twice");
            }
        }
        var names = new HashSet<String>();
        for (var entity : entities) {
            if (!names.add(entity.id())) {
                throw new IllegalArgumentException("entity " + entity.id() + " is in the world twice");
            }
            if (!ids.contains(entity.bubble())) {
                throw new IllegalArgumentException("entity " + entity.id() + " is in bubble " + entity.bubble()
                                                   + ", which the world does not have");
            }
        }
    }
}
