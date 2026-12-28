/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * How the ghosts of a refinement response go into a ghost layer: what they supersede is retired, and each takes the
 * place of one already held of the same entity, rank and tree in the same cell.
 */
final class ResponseGhosts {

    private ResponseGhosts() {
    }

    /**
     * Remove what a response's ghosts supersede: a ghost held in a cell that strictly contains one where the response
     * places the same entity, of the same rank and tree, unless the response places the entity there too.
     */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content> void retireSuperseded(
    GhostLayer<Key, ID, Content> layer, List<GhostElement<Key, ID, Content>> ghosts) {
        var placed = new HashMap<Holding, Set<Key>>();
        for (var ghost : ghosts) {
            placed.computeIfAbsent(Holding.of(ghost), holding -> new HashSet<>()).add(ghost.getSpatialKey());
        }
        placed.forEach((holding, cells) -> {
            for (var cell : cells) {
                for (var above = cell.parent(); above != null; above = above.parent()) {
                    if (cells.contains(above)) {
                        continue;
                    }
                    for (var held : layer.getGhostElements(above)) {
                        if (holding.equals(Holding.of(held))) {
                            layer.removeGhostElement(above, held);
                        }
                    }
                }
            }
        });
    }

    /**
     * Add a ghost that a response brought. Where the layer already has one of that entity, rank and tree in that cell,
     * it is left out if ghosts are fetched, since the fetch has given it, and otherwise takes the place of the one held.
     *
     * @return whether it was added
     */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content> boolean add(
    GhostLayer<Key, ID, Content> layer, GhostElement<Key, ID, Content> ghost, boolean fetched) {
        var holding = Holding.of(ghost);
        var held = layer.getGhostElements(ghost.getSpatialKey())
                        .stream()
                        .filter(g -> holding.equals(Holding.of(g)))
                        .toList();
        if (fetched && !held.isEmpty()) {
            return false;
        }
        held.forEach(g -> layer.removeGhostElement(ghost.getSpatialKey(), g));
        layer.addGhostElement(ghost);
        return true;
    }

    /** An entity as one tree of one rank holds it. */
    private record Holding(int rank, long tree, Object entity) {
        static Holding of(GhostElement<?, ?, ?> ghost) {
            return new Holding(ghost.getOwnerRank(), ghost.getGlobalTreeId(), ghost.getEntityId());
        }
    }
}
