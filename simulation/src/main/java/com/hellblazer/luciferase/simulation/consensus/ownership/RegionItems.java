/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.List;
import java.util.Objects;

/**
 * What a batch says about regions and backups (RDR-025, "Many bubbles on one machine").
 *
 * @param confirmed the newest backup of the sender's run that both holders have confirmed, or null
 * @param keepers   in a direct world, who keeps {@code confirmed}; else {@link Keepers#NONE}
 * @param arrivals  regions whose state the sender has
 * @param move      regions that the sender gives away, or null
 * @param takeovers closed runs whose regions go to others
 * @param stops     in a direct world, regions that the sender asks to have stopped
 * @param restarts  in a direct world, stopped regions that the operator has started again
 */
public record RegionItems(BackupName confirmed, Keepers keepers, List<RegionArrival> arrivals, RegionMove move,
                          List<Takeover> takeovers, List<RegionStop> stops, List<RegionRestart> restarts) {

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
