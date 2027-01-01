/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;

/**
 * What one region of a direct world has accepted, for the new host of a region that was taken over (RDR-027, "B.
 * Reconcile on takeover"). A region makes it once for a takeover and an epoch of its own, and repeats it as it is; a big
 * one goes in parts, which count only when all are there.
 *
 * @param from      the region that reports
 * @param run       the run of its host, which has to be the one that the receiver's maps have for the region
 * @param fromEpoch the epoch of the region that reports
 * @param to        the region that was taken over
 * @param epoch     the epoch under which it was
 * @param part      which part this is, from 0
 * @param parts     how many there are
 * @param arrivals  what came from {@code to}, in this part
 * @param accepted  what is remembered as accepted from anywhere, in this part
 */
public record Report(UUID from, long run, long fromEpoch, UUID to, long epoch, int part, int parts,
                     List<Arrived> arrivals, SortedSet<Crossing> accepted) {

    /**
     * What has become, at the reporter, of one that it got from the region that was taken over. Exactly one of these
     * holds: a confirmed backup of the reporter's has the arrival; it is there and not confirmed, and {@code state} is
     * its state when the report was made; it was removed before a confirmed backup had the arrival, and {@code dead};
     * or none of these, which the rules exclude, and which the receiver takes for the fault that it is.
     *
     * @param state null unless it is there and not confirmed
     */
    public record Arrived(Crossing crossing, boolean confirmed, EntityState state, boolean dead) {
        public Arrived {
            Objects.requireNonNull(crossing, "crossing");
            if (confirmed && (state != null || dead) || dead && state != null) {
                throw new IllegalArgumentException("more than one thing of one arrival: " + crossing);
            }
        }
    }

    /**
     * The most parts that a report may have: the sender makes no bigger one, and the receiver keeps none that claims
     * more. A real report stays well below it. With messages of 4 MiB and items of at most about 5 KB it has about 50
     * parts where 100 nodes send, about 500 where 1,000 do, and about 2,000 if all 1,000 had also taken over full
     * backups. Those figures are by reading and estimate, not measured.
     * <p>
     * It catches nonsense only. It does not protect memory against a sender that is out to fill it, since 4,096 full
     * parts are 16 GiB; a limit in bytes for each sending node is a question of its own.
     */
    static final int MAX_PARTS = 4096;

    public Report {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (part < 0 || part >= parts) {
            throw new IllegalArgumentException("part " + part + " of " + parts);
        }
        arrivals = List.copyOf(arrivals);
        accepted = Collections.unmodifiableSortedSet(new TreeSet<>(accepted));
    }
}
