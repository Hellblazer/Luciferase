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
     * @param from    the node that owes the state, or whose backup has it; null only for {@link #noBackupYet}
     * @param run     that node's run
     * @param epoch   the epoch at which that run hosted the region: it names the state
     * @param height  nothing in the state is older than this height
     * @param held    whether the run is closed and the state comes from its backup, not from the node
     * @param backup  that backup, or null if none was found: the new host goes on from what the maps hold
     * @param keepers in a direct world, who keeps {@code backup}; else {@link Keepers#NONE}
     */
    public record Wait(Digest from, long run, long epoch, long height, boolean held, BackupName backup,
                       Keepers keepers) {
        public Wait {
            Objects.requireNonNull(keepers, "keepers");
            if (backup != null && !held) {
                throw new IllegalArgumentException("a wait for a node names no backup");
            }
            if (backup == null && !keepers.isEmpty()) {
                throw new IllegalArgumentException("keepers of no backup: " + keepers);
            }
            if (from == null && (run != 0 || epoch != 0 || height != 0 || held)) {
                throw new IllegalArgumentException("a wait for no node names nothing");
            }
        }

        /** Of a world whose log names no keepers. */
        public Wait(Digest from, long run, long epoch, long height, boolean held, BackupName backup) {
            this(Objects.requireNonNull(from, "from"), run, epoch, height, held, backup, Keepers.NONE);
        }

        /**
         * The wait of a region of a direct world that was seeded and that no confirmed backup has yet. It waits for no
         * node, and there is nothing to start it from. Until its host's arrival ends it nothing is to run, be born or be
         * accepted there. Only running is gated so far ({@link RegionStates#has}). Acceptance comes with the crossing
         * logic and births with the node of a direct world (increments 4 and 6 of the node code), which have to apply the
         * same condition.
         */
        public static Wait noBackupYet() {
            return new Wait(null, 0, 0, 0, false, null, Keepers.NONE);
        }

        public boolean isNoBackupYet() {
            return from == null;
        }

        boolean isFor(Digest node, long ofRun) {
            return from != null && run == ofRun && from.equals(node);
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
