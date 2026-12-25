/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.*;

/**
 * The placement map (RDR-025, "The placement map"): for each bubble its identifier, its cell and the node that hosts
 * it. It is computed from the log, not from the Fireflies view. Read-only outside this package. Not thread-safe.
 */
public final class PlacementMap {

    private final TreeMap<UUID, PlacementEntry>     bubbles = new TreeMap<>();
    /** The bubbles on each cell, in identifier order: {@link #covering} is asked for every entity, every tick. */
    private final HashMap<TetreeKey<?>, TreeSet<UUID>> byCell = new HashMap<>();

    PlacementMap() {
    }

    PlacementMap copy() {
        var copy = new PlacementMap();
        bubbles.values().forEach(copy::place);
        return copy;
    }

    /** Whether a seed has been taken. The map takes the first and no other. */
    public boolean isSeeded() {
        return !bubbles.isEmpty();
    }

    public Optional<PlacementEntry> get(UUID bubble) {
        return Optional.ofNullable(bubbles.get(bubble));
    }

    /** The entries, in bubble identifier order. */
    public Collection<PlacementEntry> entries() {
        return Collections.unmodifiableCollection(bubbles.values());
    }

    /** The entries placed on {@code node}, in bubble identifier order. */
    public List<PlacementEntry> placedOn(Digest node) {
        return bubbles.values().stream().filter(e -> e.node().equals(node)).toList();
    }

    /**
     * The entry whose cell covers {@code cell}: the cell itself or an ancestor of it, the finest if several do. A split
     * refines a cell, so the bubbles it makes resolve to the entry they came from.
     */
    public Optional<PlacementEntry> covering(TetreeKey<?> cell) {
        TetreeKey<?> key = cell;
        while (key != null) {
            var there = byCell.get(key);
            if (there != null) {
                return get(there.first());
            }
            key = key.getLevel() == 0 ? null : (TetreeKey<?>) key.parent();
        }
        return Optional.empty();
    }

    void place(PlacementEntry entry) {
        var before = bubbles.put(entry.bubble(), new PlacementEntry(entry.bubble(), entry.cell(), entry.node()));
        if (before != null && !before.cell().equals(entry.cell())) {
            var there = byCell.get(before.cell());
            there.remove(entry.bubble());
            if (there.isEmpty()) {
                byCell.remove(before.cell());
            }
        }
        byCell.computeIfAbsent(entry.cell(), cell -> new TreeSet<>()).add(entry.bubble());
    }
}
