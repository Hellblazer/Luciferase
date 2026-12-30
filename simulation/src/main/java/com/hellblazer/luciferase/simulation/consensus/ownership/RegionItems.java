/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.List;

/**
 * What a batch says about regions and backups (RDR-025, "Many bubbles on one machine").
 *
 * @param confirmed the newest backup of the sender's run that both holders have confirmed, or null
 * @param arrivals  regions whose state the sender has
 * @param move      regions that the sender gives away, or null
 * @param takeovers closed runs whose regions go to others
 */
public record RegionItems(BackupName confirmed, List<RegionArrival> arrivals, RegionMove move,
                          List<Takeover> takeovers) {

    public static final RegionItems NONE = new RegionItems(null, List.of(), null, List.of());

    public RegionItems {
        arrivals = List.copyOf(arrivals);
        takeovers = List.copyOf(takeovers);
    }
}
