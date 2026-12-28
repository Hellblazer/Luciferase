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

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * How a refinement response goes into a ghost layer: what it supersedes in the cells asked about is retired, and, if it
 * is complete, what it does not list there; each of its ghosts takes the place of one already held of the same entity,
 * rank and tree in the same cell.
 */
final class ResponseGhosts {

    private ResponseGhosts() {
    }

    /**
     * The layer's ghosts by owner rank, taken in one pass for the requests of a round: {@link #heldIn} of each rank's
     * list is then that rank's alone.
     */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content>
    Map<Integer, List<GhostElement<Key, ID, Content>>> byRank(GhostLayer<Key, ID, Content> layer) {
        return layer.getAllGhostElements().stream().collect(Collectors.groupingBy(GhostElement::getOwnerRank));
    }

    /**
     * The ghosts of {@code ofRank}, one rank's from {@link #byRank}, that are in one of the {@code asked} cells or below
     * one: by identity, so that one which arrives after this, in place of one of these or beside them, is not among
     * them. Taken as a request is sent, for {@link #retire}.
     */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content> List<GhostElement<Key, ID, Content>> heldIn(
    List<GhostElement<Key, ID, Content>> ofRank, Collection<Key> asked) {
        var cells = new HashSet<>(asked);
        if (cells.isEmpty()) {
            return List.of();
        }
        return ofRank.stream().filter(ghost -> within(ghost.getSpatialKey(), cells)).toList();
    }

    /**
     * Remove the ghosts that an answer shows are gone. {@code asked} are those {@link #heldIn} found when the request
     * was sent, and {@code answered} what the response holds. One of them that the response lists in its own cell
     * stays. Any response retires one that it supersedes: it places the same entity, of the same tree, in a cell that
     * the ghost's cell strictly contains. A {@code complete} response carries everything its rank holds in the cells
     * asked about, so it retires every one it does not list in its own cell, an entity that is gone included. Nothing
     * outside the asked cells is touched: the response says nothing of it, not even of an entity it places below, which
     * its rank may hold at both.
     */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content> void retire(
    GhostLayer<Key, ID, Content> layer, List<GhostElement<Key, ID, Content>> asked,
    List<GhostElement<Key, ID, Content>> answered, boolean complete) {
        var listed = cellsOf(answered);
        for (var held : asked) {
            var key = held.getSpatialKey();
            var cells = listed.getOrDefault(Holding.of(held), Set.of());
            if (cells.contains(key) || !complete && cells.stream().noneMatch(cell -> below(cell, key))) {
                continue;
            }
            // By identity: GhostElement equality would also take one that arrived since
            if (layer.getGhostElements(key).stream().anyMatch(current -> current == held)) {
                layer.removeGhostElement(key, held);
            }
        }
    }

    /** Whether a held ghost is one that {@code answered} lists in its own cell: of that entity, rank and tree. */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content>
    Predicate<GhostElement<Key, ID, Content>> listedIn(List<GhostElement<Key, ID, Content>> answered) {
        var listed = cellsOf(answered);
        return held -> listed.getOrDefault(Holding.of(held), Set.of()).contains(held.getSpatialKey());
    }

    /** The cells where each entity of a rank and tree is listed. */
    private static <Key extends SpatialKey<Key>, ID extends EntityID, Content>
    Map<Holding, Set<Key>> cellsOf(List<GhostElement<Key, ID, Content>> ghosts) {
        var cells = new HashMap<Holding, Set<Key>>();
        for (var ghost : ghosts) {
            cells.computeIfAbsent(Holding.of(ghost), holding -> new HashSet<>()).add(ghost.getSpatialKey());
        }
        return cells;
    }

    /** Whether {@code cell} lies strictly inside {@code above}. */
    private static <Key extends SpatialKey<Key>> boolean below(Key cell, Key above) {
        for (var k = cell.parent(); k != null; k = k.parent()) {
            if (k.equals(above)) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code key} is one of {@code cells} or lies in one. */
    private static <Key extends SpatialKey<Key>> boolean within(Key key, Set<Key> cells) {
        for (var k = key; k != null; k = k.parent()) {
            if (cells.contains(k)) {
                return true;
            }
        }
        return false;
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
