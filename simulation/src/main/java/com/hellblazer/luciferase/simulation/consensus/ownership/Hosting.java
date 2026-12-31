/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * How a node came to host a region (RDR-025, "Moving a region").
 *
 * @param run     the node's run when it got the region; none if it had not opened one, and then the first that it opens
 * @param epoch   goes up by one each time the region changes hands
 * @param awaited the region state that the node waits for before it runs the region, or null
 * @param stopped in a direct world, null, or the backup that the region was stopped on, as the wait for it was. Then no
 *                node hosts the region: it has no run and waits for nothing, and the map's entry names its last host
 */
public record Hosting(SourceRun run, long epoch, Wait awaited, Wait stopped) {

    /**
     * @param from    the node that owes the state, or whose backup has it; null only for {@link #noBackupYet}
     * @param run     that node's run
     * @param epoch   the epoch at which that run hosted the region: it names the state
     * @param height  nothing in the state is older than this height
     * @param held    whether the run is closed and the state comes from its backup, not from the node
     * @param backup  that backup, or null if none was found: the new host goes on from what the maps hold
     * @param keepers in a direct world, who keeps {@code backup}; else {@link Keepers#NONE}
     * @param without in a direct world, the regions that had no backup to be started from at the entry which gave this
     *                one to its host, a takeover or a restart: they had accepted nothing and owe it no report. In the log
     *                a region that waits for its first backup has no base until its arrival is applied, not until its
     *                host's confirmation, so one that is confirmed and has not arrived is named here. That is safe only
     *                because a node may run, bear or accept in a region only once its wait has ended
     *                ({@link #noBackupYet})
     */
    public record Wait(Digest from, long run, long epoch, long height, boolean held, BackupName backup,
                       Keepers keepers, Set<UUID> without) {
        public Wait {
            Objects.requireNonNull(keepers, "keepers");
            without = Collections.unmodifiableSet(new TreeSet<>(Objects.requireNonNull(without, "without")));
            if (!without.isEmpty() && (!held || keepers.isEmpty())) {
                throw new IllegalArgumentException("only a wait for a kept backup names who owes no report");
            }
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

        /** One that names no region that owes no report. */
        public Wait(Digest from, long run, long epoch, long height, boolean held, BackupName backup, Keepers keepers) {
            this(from, run, epoch, height, held, backup, keepers, Set.of());
        }

        /** Of a world whose log names no keepers. */
        public Wait(Digest from, long run, long epoch, long height, boolean held, BackupName backup) {
            this(Objects.requireNonNull(from, "from"), run, epoch, height, held, backup, Keepers.NONE);
        }

        /**
         * The wait of a region of a direct world that was seeded and that no confirmed backup has yet. It waits for no
         * node, and there is nothing to start it from. A takeover leaves it to the new host, which so begins the region
         * empty.
         * <p>
         * In the log a region with this wait has no base ({@link OwnershipMaps#base}) until its arrival is applied, not
         * until its host's confirmation. A node of a direct world may run, bear or accept in a region only once the
         * region's wait has ended. {@link RegionStates#has} is not that gate: it says that the node holds the state, is
         * true of a held wait as soon as the state is taken up, and picks the regions that go into a backup and those to
         * report as arrived. The node of a direct world, a later increment, adds the gate as a predicate of its own.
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

        /** The same wait with these regions as the ones that owe no report. */
        Wait owedNoReportBy(Set<UUID> regions) {
            return new Wait(from, run, epoch, height, held, backup, keepers, regions);
        }
    }

    public Hosting {
        Objects.requireNonNull(run, "run");
        if (stopped != null && (awaited != null || run.run().isPresent() || stopped.backup() == null
                                || !stopped.without().isEmpty())) {
            throw new IllegalArgumentException("a stopped region has a backup and no run and no wait");
        }
    }

    /** Of a region that is not stopped. */
    public Hosting(SourceRun run, long epoch, Wait awaited) {
        this(run, epoch, awaited, null);
    }

    public boolean isStopped() {
        return stopped != null;
    }

    /** Of a region that a seed places. */
    static Hosting seeded(SourceRun run) {
        return new Hosting(run, 1, null);
    }

    Hosting waitingFor(Wait wait) {
        return new Hosting(run, epoch, wait);
    }

    /** What is left of a region that is stopped on the backup that it waits for. */
    Hosting stop() {
        return new Hosting(SourceRun.none(), epoch, null, awaited.owedNoReportBy(Set.of()));
    }

    boolean isOf(long ofRun) {
        return run.run().isPresent() && run.run().getAsLong() == ofRun;
    }
}
