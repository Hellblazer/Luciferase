/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Objects;

/**
 * How a node came to host a region (RDR-025, "Moving a region").
 *
 * @param run     the node's run when it got the region; none if it had not opened one, and then the first that it opens
 * @param epoch   goes up by one each time the region changes hands
 * @param awaited the region state that the node waits for before it runs the region, or null
 */
public record Hosting(SourceRun run, long epoch, Wait awaited) {

    /**
     * @param from   the node that owes the state, or whose backup has it
     * @param run    that node's run
     * @param epoch  the epoch at which that run hosted the region: it names the state
     * @param height nothing in the state is older than this height
     * @param held   whether the run is closed and the state comes from its backup, not from the node
     * @param backup that backup, or null if none was found: the new host goes on from what the maps hold
     */
    public record Wait(Digest from, long run, long epoch, long height, boolean held, BackupName backup) {
        public Wait {
            Objects.requireNonNull(from, "from");
            if (backup != null && !held) {
                throw new IllegalArgumentException("a wait for a node names no backup");
            }
        }

        boolean isFor(Digest node, long ofRun) {
            return run == ofRun && from.equals(node);
        }
    }

    public Hosting {
        Objects.requireNonNull(run, "run");
    }

    /** Of a region that a seed places. */
    static Hosting seeded(SourceRun run) {
        return new Hosting(run, 1, null);
    }

    Hosting waitingFor(Wait wait) {
        return new Hosting(run, epoch, wait);
    }

    boolean isOf(long ofRun) {
        return run.run().isPresent() && run.run().getAsLong() == ofRun;
    }
}
