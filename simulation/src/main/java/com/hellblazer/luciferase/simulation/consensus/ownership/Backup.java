/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * All that a run held at one tick (RDR-025, "Backups").
 *
 * @param node    the node
 * @param run     its run
 * @param name    the tick, and the height of the maps then
 * @param regions the regions whose state the node had, each at its epoch
 * @param given   the states of regions that it had given away and still held for sending
 * @param states  the states of entities that it had given away and still held for sending
 */
public record Backup(Digest node, long run, BackupName name, List<RegionState> regions, List<RegionState> given,
                     List<HandoverState> states) implements NodeMessage {

    public Backup {
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(name, "name");
        regions = List.copyOf(regions);
        given = List.copyOf(given);
        states = List.copyOf(states);
    }

    /** The region as the run had it, or gave it away, at that epoch. */
    public Optional<RegionState> region(UUID region, long epoch) {
        return java.util.stream.Stream.concat(regions.stream(), given.stream())
                                      .filter(s -> s.region().equals(region) && s.epoch() == epoch)
                                      .findFirst();
    }
}
