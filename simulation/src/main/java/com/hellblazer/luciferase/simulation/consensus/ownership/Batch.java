/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One batch: one CHOAM transaction (RDR-025, "The transaction").
 * <p>
 * Batch 0 of a run holds placement entries only and <em>opens</em> the run; its placement entries are the seed, and
 * it alone says whether the node is a padding member, and whether the world is loaded from a save. {@code viewId} and
 * {@code tick} are for logs and reports: no rule reads them.
 *
 * @param format    the version of the batch format and of the rules that apply it
 * @param id        node, run and sequence
 * @param padding   in batch 0 only: the node hosts no bubbles
 * @param placement the seed, in batch 0 only
 * @param loads     in a batch 0 with a seed only: the save that the regions of the seed are to be filled from
 *                  ({@link SavedWorld#id}); null if the world begins empty
 * @param viewId    the Fireflies view the batch was filled in, or null
 * @param tick      the source's tick
 * @param moves     moves of entities to another region, or back to one of the source's own (a withdrawal)
 * @param removals  entities that left the world
 * @param arrivals  entities whose state the node has received, or has kept itself
 * @param releases  entities whose state nobody will send any more
 * @param silent    nodes of which the source has applied no batch for longer than their lease lasts
 * @param regions   what it says about regions and backups
 * @param mark      what it says about the whole world. {@link Mark#NONE} in batch 0
 * @param seen      height of the last applied block in the copy of the maps the batch was filled from
 * @param world     in batch 0 with a seed of a direct world, the name of the world: a random UUID that no other load has
 *                  (RDR-027, "Saves and recovery"). Else null
 */
public record Batch(int format, BatchId id, boolean padding, List<PlacementEntry> placement, Digest loads, Digest viewId,
                    long tick, List<Move> moves, List<Removal> removals, List<Arrival> arrivals, List<Release> releases,
                    List<Silent> silent, RegionItems regions, Mark mark, long seen, UUID world) {

    /**
     * What a batch says about the whole world (RDR-025, "Saving a world"). As long as a world is being loaded a mark has
     * no effect.
     */
    public enum Mark {
        NONE,
        /** Every node writes down its part of the world as it is once this batch is applied ({@link WorldCut}). */
        SAVE,
        /** The same, and from then on no node runs an entity: the last save before the world is stopped. */
        STOP,
        /** The nodes run their entities again after a {@link #STOP}. */
        GO_ON;

        public boolean saves() {
            return this == SAVE || this == STOP;
        }
    }

    /** The format of a world whose entities go through the log ({@link WorldKind#LOGGED}). */
    public static final int FORMAT = 6;

    /**
     * The format of a direct world ({@link WorldKind#DIRECT}): no entity and no region move is in its log, and it has no
     * saves. Its marks make it stand and go on.
     */
    public static final int DIRECT_FORMAT = 7;

    public Batch {
        Objects.requireNonNull(id, "id");
        placement = List.copyOf(placement);
        moves = List.copyOf(moves);
        removals = List.copyOf(removals);
        arrivals = List.copyOf(arrivals);
        releases = List.copyOf(releases);
        silent = List.copyOf(silent);
        Objects.requireNonNull(regions, "regions");
        Objects.requireNonNull(mark, "mark");
        boolean opening = id.sequence() == 0;
        if (opening && !(moves.isEmpty() && removals.isEmpty() && arrivals.isEmpty() && releases.isEmpty()
                         && silent.isEmpty() && regions.equals(RegionItems.NONE) && mark == Mark.NONE)) {
            throw new IllegalArgumentException("batch 0 holds placement entries only: " + id);
        }
        if (!opening && padding) {
            throw new IllegalArgumentException("only batch 0 marks a padding member: " + id);
        }
        if (!opening && !placement.isEmpty()) {
            throw new IllegalArgumentException("only batch 0 holds a seed: " + id);
        }
        if (loads != null && placement.isEmpty()) {
            throw new IllegalArgumentException("a save to load and no regions for it: " + id);
        }
        if (world != null && placement.isEmpty()) {
            throw new IllegalArgumentException("the name of a world and no regions for it: " + id);
        }
    }

    /** A batch that names no world. */
    public Batch(int format, BatchId id, boolean padding, List<PlacementEntry> placement, Digest loads, Digest viewId,
                 long tick, List<Move> moves, List<Removal> removals, List<Arrival> arrivals, List<Release> releases,
                 List<Silent> silent, RegionItems regions, Mark mark, long seen) {
        this(format, id, padding, placement, loads, viewId, tick, moves, removals, arrivals, releases, silent, regions,
             mark, seen, null);
    }

    /** A batch with no arrivals and no releases. */
    public Batch(int format, BatchId id, boolean padding, List<PlacementEntry> placement, Digest viewId, long tick,
                 List<Move> moves, List<Removal> removals, long seen) {
        this(format, id, padding, placement, viewId, tick, moves, removals, List.of(), List.of(), seen);
    }

    /** A batch that calls no node silent. */
    public Batch(int format, BatchId id, boolean padding, List<PlacementEntry> placement, Digest viewId, long tick,
                 List<Move> moves, List<Removal> removals, List<Arrival> arrivals, List<Release> releases, long seen) {
        this(format, id, padding, placement, viewId, tick, moves, removals, arrivals, releases, List.of(), seen);
    }

    /** A batch that says nothing about regions. */
    public Batch(int format, BatchId id, boolean padding, List<PlacementEntry> placement, Digest viewId, long tick,
                 List<Move> moves, List<Removal> removals, List<Arrival> arrivals, List<Release> releases,
                 List<Silent> silent, long seen) {
        this(format, id, padding, placement, viewId, tick, moves, removals, arrivals, releases, silent,
             RegionItems.NONE, seen);
    }

    /** A batch that begins no loaded world and is no mark. */
    public Batch(int format, BatchId id, boolean padding, List<PlacementEntry> placement, Digest viewId, long tick,
                 List<Move> moves, List<Removal> removals, List<Arrival> arrivals, List<Release> releases,
                 List<Silent> silent, RegionItems regions, long seen) {
        this(format, id, padding, placement, null, viewId, tick, moves, removals, arrivals, releases, silent, regions,
             Mark.NONE, seen);
    }

    /**
     * Refuses what a world of this batch's format does not hold. The constructor cannot: a batch of a format that a
     * reader does not know has to stay one that can be written, so that it is refused for its format.
     *
     * @throws IllegalArgumentException the batch holds what its world's log does not
     */
    void requireOfItsFormat() {
        if (format == DIRECT_FORMAT) {
            // A save is not refused here but by the maps, which take the rest of the batch.
            if (!(moves.isEmpty() && removals.isEmpty() && arrivals.isEmpty() && releases.isEmpty()
                  && regions.move() == null)) {
                throw new IllegalArgumentException("not in the log of a direct world: " + id);
            }
            // A takeover of a direct world names regions, their new hosts and the backup that the maps confirm. Its new
            // hosts have nothing of the regions yet, and there are no entities in the maps to correct or to settle.
            if (regions.takeovers()
                       .stream()
                       .anyMatch(t -> !t.corrections().isEmpty() || !t.states().isEmpty()
                                      || t.regions().stream().anyMatch(Takeover.Taken::arrived))) {
                throw new IllegalArgumentException("a takeover of a direct world with what its log does not hold: " + id);
            }
            if (regions.arrivals().stream().anyMatch(a -> a.tick() < 1)) {
                throw new IllegalArgumentException("an arrival of a direct world that names no backup: " + id);
            }
            if (!placement.isEmpty() && world == null) {
                throw new IllegalArgumentException("a seed of a direct world without the world's name: " + id);
            }
        } else if (!regions.keepers().isEmpty() || regions.arrivals().stream().anyMatch(a -> a.tick() != 0)
                   || world != null || !regions.stops().isEmpty() || !regions.restarts().isEmpty()
                   || !regions.unopened().isEmpty()) {
            throw new IllegalArgumentException(
            "only the log of a direct world names keepers, backups, worlds, stops, restarts and nodes that never opened: "
            + id);
        }
    }

    /** Whether this batch opens its run. */
    public boolean opens() {
        return id.sequence() == 0;
    }
}
