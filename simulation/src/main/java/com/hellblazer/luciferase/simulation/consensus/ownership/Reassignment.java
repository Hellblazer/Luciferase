/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.List;
import java.util.Objects;

/**
 * An operator's reassignment in progress, on the member that took the command (RDR-025, "Reassigning a lost node's
 * entities"). The operator says that the node has stopped. So this member's silent entry ({@link #silent}) closes the
 * node's run without a second member, and what follows is the takeover of an evicted node ({@link Takeovers}), with the
 * one receiver that the command names. The command's checks of the Fireflies view are not here: the node makes them when
 * it starts the command and again before its first batch.
 *
 * @param lost     the lost node
 * @param receiver the node that gets its regions
 * @param run      the lost node's run when the command started
 */
public record Reassignment(Digest lost, Digest receiver, long run) {

    public enum Progress {
        /** The lost node's run is open, or is still named in the maps. */
        CONTINUE,
        /** Nothing in the maps names the lost node's run any more, but for the backup that new hosts start from. */
        DONE,
        /** The lost node opened another run before the command closed the one it was about. */
        LOST_NODE_RETURNED
    }

    public Reassignment {
        Objects.requireNonNull(lost, "lost");
        Objects.requireNonNull(receiver, "receiver");
        if (lost.equals(receiver)) {
            throw new IllegalArgumentException("a node cannot take over from itself by command: " + lost);
        }
    }

    /**
     * The command, with the lost node's run as the submitter's map shows it now.
     *
     * @throws IllegalArgumentException the map has no run of the lost node: it never opened one, and can hold nothing
     */
    public static Reassignment start(Digest lost, Digest receiver, OwnershipMaps maps) {
        var node = maps.ownership()
                       .node(lost)
                       .orElseThrow(() -> new IllegalArgumentException("the node never opened a run: " + lost));
        return new Reassignment(lost, receiver, node.run());
    }

    public Progress progress(OwnershipMaps maps) {
        if (maps.ownership().isCurrent(lost, run)) {
            return Progress.CONTINUE;
        }
        if (!maps.ownership().isEvicted(lost)) {
            return Progress.LOST_NODE_RETURNED;
        }
        return Takeovers.isDue(maps, lost, run) ? Progress.CONTINUE : Progress.DONE;
    }

    /** What the member's next batch says, for as long as the lost node's run is open. */
    public List<Silent> silent(OwnershipMaps maps) {
        if (!maps.ownership().isCurrent(lost, run)) {
            return List.of();
        }
        return List.of(new Silent(lost, run, maps.ownership().node(lost).orElseThrow().beats(), true));
    }
}
