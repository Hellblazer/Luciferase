/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The regions of a closed run go to other nodes, and the states that it owes come from the one backup named (RDR-025,
 * "When a machine dies"). It names every region of the run, or the log skips it. A stopped region is none of the run's.
 * <p>
 * In a direct world it names the backup that the log has confirmed for the run, or none if there is none, and carries no
 * corrections, no states and no arrived region: each region is started from the base that the maps keep for it
 * ({@link OwnershipMaps#base}), and one that has none begins empty.
 *
 * @param node        the node whose run it was
 * @param run         the closed run: the evicted one, or an earlier one of a node that has come back
 * @param backup      the backup of that run that all new hosts start from; null if none was found
 * @param regions     the regions of the run
 * @param corrections the entities of the run that are in the backup and either are in another region there than the map
 *                    says or were still awaited by the map. One at another version than the map's has no effect
 * @param states      the states in the backup that the run owed for entities it had given away
 */
public record Takeover(Digest node, long run, BackupName backup, List<Taken> regions, List<Correction> corrections,
                       List<Owed> states) {

    /**
     * @param region  the region
     * @param target  the node that gets it. If that node's run is not open by then, the sender of the batch gets it
     * @param arrived whether the backup has the region's state at its present epoch. If not, a wait for another node's
     *                state goes on
     */
    public record Taken(UUID region, Digest target, boolean arrived) {
        public Taken {
            Objects.requireNonNull(region, "region");
            Objects.requireNonNull(target, "target");
        }
    }

    /**
     * @param version the handover version: the one that the move produced by which the run gave the entity away
     */
    public record Owed(String entityId, long version, EntityState state) {
        public Owed {
            EntityIds.require(entityId);
            Objects.requireNonNull(state, "state");
            if (version < 1) {
                throw new IllegalArgumentException("a handover version is that of an applied move: " + version);
            }
        }
    }

    public Takeover {
        Objects.requireNonNull(node, "node");
        regions = List.copyOf(regions);
        corrections = List.copyOf(corrections);
        states = List.copyOf(states);
        if (regions.stream().map(Taken::region).distinct().count() != regions.size()) {
            throw new IllegalArgumentException("a takeover names each region once: " + regions);
        }
        if (backup == null && !(corrections.isEmpty() && states.isEmpty()
                                && regions.stream().noneMatch(Taken::arrived))) {
            throw new IllegalArgumentException("without a backup nothing is known of what the run held");
        }
    }
}
