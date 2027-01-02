/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.*;

/**
 * The placement map (RDR-025, "The placement map"): for each bubble its identifier, its cell and the node that hosts
 * it. It is computed from the log, not from the Fireflies view. A stopped region of a direct world has no host: its
 * entry still names the last one, and {@link #placedOn}, {@link #hostedBy} and {@link #awaitedFrom} leave it out.
 * Read-only outside this package. Not thread-safe.
 */
public final class PlacementMap {

    private final TreeMap<UUID, PlacementEntry>     bubbles = new TreeMap<>();
    /** The bubbles on each cell, in identifier order: {@link #covering} is asked for every entity, every tick. */
    private final HashMap<TetreeKey<?>, TreeSet<UUID>> byCell = new HashMap<>();

    private final TreeMap<UUID, Hosting>            hosting = new TreeMap<>();

    PlacementMap() {
    }

    PlacementMap copy() {
        var copy = new PlacementMap();
        bubbles.values().forEach(e -> copy.place(e, hosting.get(e.bubble())));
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

    /**
     * The entries placed on {@code node}, in bubble identifier order. A stopped region is placed on no node, though its
     * entry names its last host.
     */
    public List<PlacementEntry> placedOn(Digest node) {
        return bubbles.values()
                      .stream()
                      .filter(e -> e.node().equals(node) && !hosting.get(e.bubble()).isStopped())
                      .toList();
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

    /** The run, the epoch and the wait of a region; empty for one that is not in the map. */
    public Optional<Hosting> hosting(UUID bubble) {
        return Optional.ofNullable(hosting.get(bubble));
    }

    /** The regions that {@code run} of {@code node} hosts, in identifier order. */
    public List<UUID> hostedBy(Digest node, long run) {
        return bubbles.values()
                      .stream()
                      .filter(e -> e.node().equals(node) && hosting.get(e.bubble()).isOf(run))
                      .map(PlacementEntry::bubble)
                      .toList();
    }

    /** The regions that wait for the state that {@code run} of {@code node} owes or left a backup of. */
    public List<UUID> awaitedFrom(Digest node, long run) {
        return hosting.entrySet()
                      .stream()
                      .filter(e -> e.getValue().awaited() != null && e.getValue().awaited().isFor(node, run))
                      .map(Map.Entry::getKey)
                      .toList();
    }

    /** The regions that are stopped, in identifier order. */
    public List<UUID> stopped() {
        return hosting.entrySet().stream().filter(e -> e.getValue().isStopped()).map(Map.Entry::getKey).toList();
    }

    /** The regions that are stopped on a backup of {@code run} of {@code node}, in identifier order. */
    public List<UUID> stoppedFrom(Digest node, long run) {
        return hosting.entrySet()
                      .stream()
                      .filter(e -> e.getValue().isStopped() && e.getValue().stopped().isFor(node, run))
                      .map(Map.Entry::getKey)
                      .toList();
    }

    /**
     * The regions whose host the seed placed and that never opened a run, in identifier order. A {@link Takeover} names a
     * closed run and such a node has none, so these regions stand until it opens one or, in a direct world, until an
     * operator has them given to others ({@link UnopenedTakeover}).
     */
    public List<UUID> unopened() {
        return hosting.entrySet()
                      .stream()
                      .filter(e -> e.getValue().run().run().isEmpty() && !e.getValue().isStopped())
                      .map(Map.Entry::getKey)
                      .toList();
    }

    void host(UUID bubble, Hosting now) {
        hosting.put(bubble, now);
    }

    void place(PlacementEntry entry, Hosting how) {
        hosting.put(entry.bubble(), Objects.requireNonNull(how, "how"));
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
