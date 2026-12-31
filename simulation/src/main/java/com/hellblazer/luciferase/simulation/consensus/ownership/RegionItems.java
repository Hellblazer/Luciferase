/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.List;
import java.util.Objects;

/**
 * What a batch says about regions and backups (RDR-025, "Many bubbles on one machine"). The maps apply it in the order
 * of the components below: a region that one item has changed is what the next one finds, so a batch can stop a region
 * and start it again, and not the other way round.
 *
 * @param confirmed the newest backup of the sender's run that both holders have confirmed, or null
 * @param keepers   in a direct world, who keeps {@code confirmed}; else {@link Keepers#NONE}
 * @param arrivals  regions whose state the sender has
 * @param move      regions that the sender gives away, or null
 * @param takeovers closed runs whose regions go to others
 * @param stops     in a direct world, regions that the sender asks to have stopped
 * @param restarts  in a direct world, stopped regions that the operator has started again
 * @param unopened  in a direct world, regions of nodes that never opened a run, which the operator gives to others
 */
public record RegionItems(BackupName confirmed, Keepers keepers, List<RegionArrival> arrivals, RegionMove move,
                          List<Takeover> takeovers, List<RegionStop> stops, List<RegionRestart> restarts,
                          List<UnopenedTakeover> unopened) {

    public static final RegionItems NONE = new RegionItems(null, List.of(), null, List.of());

    public RegionItems {
        Objects.requireNonNull(keepers, "keepers");
        if (confirmed == null && !keepers.isEmpty()) {
            throw new IllegalArgumentException("keepers of no backup: " + keepers);
        }
        arrivals = List.copyOf(arrivals);
        takeovers = List.copyOf(takeovers);
        stops = List.copyOf(stops);
        restarts = List.copyOf(restarts);
        unopened = List.copyOf(unopened);
    }

    /** With no region of a node that never opened a run. */
    public RegionItems(BackupName confirmed, Keepers keepers, List<RegionArrival> arrivals, RegionMove move,
                       List<Takeover> takeovers, List<RegionStop> stops, List<RegionRestart> restarts) {
        this(confirmed, keepers, arrivals, move, takeovers, stops, restarts, List.of());
    }

    /** With no stop and no restart. */
    public RegionItems(BackupName confirmed, Keepers keepers, List<RegionArrival> arrivals, RegionMove move,
                       List<Takeover> takeovers) {
        this(confirmed, keepers, arrivals, move, takeovers, List.of(), List.of());
    }

    /** Of a world whose log names no keepers. */
    public RegionItems(BackupName confirmed, List<RegionArrival> arrivals, RegionMove move, List<Takeover> takeovers) {
        this(confirmed, Keepers.NONE, arrivals, move, takeovers);
    }
}
