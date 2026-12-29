/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.List;
import java.util.Objects;

/**
 * One batch: one CHOAM transaction (RDR-025, "The transaction").
 * <p>
 * Batch 0 of a run holds placement entries only and <em>opens</em> the run; its placement entries are the seed, and
 * it alone says whether the node is a padding member. {@code viewId} and {@code tick} are for logs and reports: no rule
 * reads them.
 *
 * @param format    the version of the batch format and of the rules that apply it
 * @param id        node, run and sequence
 * @param padding   in batch 0 only: the node hosts no bubbles
 * @param placement the seed, in batch 0 only
 * @param viewId    the Fireflies view the batch was filled in, or null
 * @param tick      the source's tick
 * @param moves     moves of entities to another region, or back to one of the source's own (a withdrawal)
 * @param removals  entities that left the world
 * @param arrivals  entities whose state the node has received, or has kept itself
 * @param releases  entities whose state nobody will send any more
 * @param silent    nodes of which the source has applied no batch for longer than their lease lasts
 * @param regions   what it says about regions and backups
 * @param save      whether it is a save mark: every node writes down its part of the world as it is once this batch is
 *                  applied ({@link WorldCut}). It changes no map. Not in batch 0
 * @param seen      height of the last applied block in the copy of the maps the batch was filled from
 */
public record Batch(int format, BatchId id, boolean padding, List<PlacementEntry> placement, Digest viewId, long tick,
                    List<Move> moves, List<Removal> removals, List<Arrival> arrivals, List<Release> releases,
                    List<Silent> silent, RegionItems regions, boolean save, long seen) {

    /** The format this build writes and the only one it applies. */
    public static final int FORMAT = 5;

    public Batch {
        Objects.requireNonNull(id, "id");
        placement = List.copyOf(placement);
        moves = List.copyOf(moves);
        removals = List.copyOf(removals);
        arrivals = List.copyOf(arrivals);
        releases = List.copyOf(releases);
        silent = List.copyOf(silent);
        Objects.requireNonNull(regions, "regions");
        boolean opening = id.sequence() == 0;
        if (opening && !(moves.isEmpty() && removals.isEmpty() && arrivals.isEmpty() && releases.isEmpty()
                         && silent.isEmpty() && regions.equals(RegionItems.NONE) && !save)) {
            throw new IllegalArgumentException("batch 0 holds placement entries only: " + id);
        }
        if (!opening && padding) {
            throw new IllegalArgumentException("only batch 0 marks a padding member: " + id);
        }
        if (!opening && !placement.isEmpty()) {
            throw new IllegalArgumentException("only batch 0 holds a seed: " + id);
        }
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

    /** A batch that is no save mark. */
    public Batch(int format, BatchId id, boolean padding, List<PlacementEntry> placement, Digest viewId, long tick,
                 List<Move> moves, List<Removal> removals, List<Arrival> arrivals, List<Release> releases,
                 List<Silent> silent, RegionItems regions, long seen) {
        this(format, id, padding, placement, viewId, tick, moves, removals, arrivals, releases, silent, regions, false,
             seen);
    }

    /** Whether this batch opens its run. */
    public boolean opens() {
        return id.sequence() == 0;
    }
}
