/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.List;
import java.util.UUID;

/**
 * What applying one batch did to the maps: the effects a node carries out on its stores, and the things it reports to
 * the operator.
 *
 * @param status           whether the batch counted
 * @param moved            moves that changed an owner or a bubble
 * @param removed          entities that became tombstones
 * @param settled          waits that ended by an arrival or a release; one that ended with a removal is not here
 * @param skipped          moves, removals, arrivals and releases that had no effect, and why
 * @param duplicates       first moves of an identifier that the map holds under another creator
 * @param placed           placement entries that took effect
 * @param paddingConflicts bubbles placed on a node with the padding mark, after a seed or a batch 0
 * @param dropped          identifiers whose tombstone was dropped
 * @param regions          regions that changed hands, and those whose wait changed
 * @param regionsSkipped   region moves, region arrivals, takeovers and corrections that had no effect, and why
 * @param evicted          nodes whose run the batch closed because a second member called them silent
 * @param save             whether the batch is a mark at which the world is saved: the node takes its part of the save once it has carried out
 *                         the effects of this batch and before those of the next ({@link WorldCut})
 */
public record ApplyResult(Status status, List<Moved> moved, List<Removed> removed, List<Settled> settled,
                          List<Skipped> skipped,
                          List<Duplicate> duplicates, List<PlacementEntry> placed,
                          List<PaddingConflict> paddingConflicts,
                          List<String> dropped, List<RegionChange> regions,
                          List<RegionSkipped> regionsSkipped, List<Evicted> evicted, boolean save) {

    public enum Status {
        APPLIED,
        /** Rule 1: the batch was applied before. */
        ALREADY_APPLIED,
        /** Rule 1: its run is closed. */
        CLOSED_RUN,
        /** Rule 1: it does not open a run, and its run is not the current one. It is not recorded. */
        NOT_CURRENT_RUN,
        /**
         * Nothing of the batch is taken, the opening of its run included, and it is not recorded: in a direct world, a
         * seed that names a save to load. {@link #regionsSkipped} says what and why.
         */
        REFUSED
    }

    public enum SkipReason {
        /** The entity has a tombstone: it has no owner. */
        REMOVED,
        VERSION,
        NOT_OWNER,
        /**
         * The sender's run does not host the region that the item names at that epoch, or the map has the entity in
         * another region.
         */
        NOT_HOST,
        /** The region that the entity should go to is not in the placement map. */
        NO_SUCH_REGION,
        TARGET_PADDING,
        /** A removal of an entity that is not in the map. */
        NOT_IN_MAP,
        /** An owner's own move, a withdrawal included, of an entity whose state it still waits for. */
        AWAITED,
        /** An arrival or a release that names no wait in the map: it has ended, or was another. */
        NOT_AWAITED,
        /** A release by a node that does not owe the state. */
        NOT_OWING
    }

    /** @param from the node that gave the entity away: the sender of the batch */
    public record Moved(Move move, Digest from, OwnershipMap.Owned now) {
    }

    public record Removed(String entityId, Digest owner) {
    }

    /**
     * @param owner    the node that waited
     * @param awaited  what it waited for
     * @param released whether nobody will send the state: the owner starts the entity from the state in the map, unless it
     *                 runs it already. A takeover may have put a newer one there than the move that the owner knows it by
     */
    public record Settled(String entityId, Digest owner, OwnershipMap.Wait awaited, boolean released) {
    }

    public record Skipped(String entityId, SkipReason reason) {
    }

    public record Duplicate(String entityId, Digest creator, Digest claimant) {
    }

    public record PaddingConflict(UUID bubble, Digest node) {
    }

    /**
     * @param region the region
     * @param from   its host before
     * @param was    its run, epoch and wait before
     * @param host   its host now: the same as {@code from} if only the wait changed
     * @param now    its run, epoch and wait now
     */
    public record RegionChange(UUID region, Digest from, Hosting was, Digest host, Hosting now) {

        /** Whether the region changed hands, be it to another run of the same node. */
        public boolean moved() {
            return was.epoch() != now.epoch();
        }
    }

    public enum RegionSkipReason {
        /**
         * The region is not hosted by the sender's run at that epoch. Of an {@link UnopenedTakeover}: it is not placed on
         * the node that the item names, at that epoch.
         */
        NOT_HOST,
        /** The sender still waits for the region's state. */
        AWAITED,
        /** No wait of that epoch: it has ended. Of a stop, also a wait for a first backup, which is not one to stop on. */
        NOT_AWAITED,
        /** The receiving node's run is not open, or it has the padding mark. */
        TARGET_NOT_OPEN,
        /** The entity is at another version, or not in a region of the node. */
        CORRECTION,
        /** The run is not closed. */
        RUN_OPEN,
        /** The run has other regions than the takeover names, or there is nothing left of it to take over. */
        OTHER_REGIONS,
        /** The run called a newer backup confirmed. A takeover of a direct world that names none counts as older. */
        OLD_BACKUP,
        /**
         * A confirmation of a direct world that does not name the keepers that the maps ask for: two other nodes with an
         * open run that are no padding members, or all there are if that is fewer, and none at all confirms nothing.
         */
        KEEPERS,
        /** A confirmation of a direct world that names a keeper in a run that is not the keeper's open one. */
        KEEPER_RUN,
        /**
         * An arrival of a direct world whose backup, or a later one of the run, the log has not confirmed; or a takeover
         * of a direct world that names a backup that the log has not confirmed for the run.
         */
        NOT_CONFIRMED,
        /**
         * A save in a world that has none, a direct world. Of a {@link Batch.Mark#SAVE} or {@link Batch.Mark#STOP} mark
         * that part is refused and the rest of the batch is applied, so a stop makes the world stand. A seed that names a
         * save to load is refused whole ({@link Status#REFUSED}).
         */
        NO_SAVE,
        /** The world is being loaded: until it is, a region changes hands by a takeover only. */
        LOADING,
        /** A stop or a restart names another backup than the one that the region waits for or was stopped on. */
        OTHER_BASE,
        /** A stop while the run in which a keeper of the backup confirmed it is open: that keeper has it. */
        KEEPER_OPEN,
        /** A stop that does not say of every other node with an open run that it has no copy. */
        UNANSWERED,
        /** A restart of a region that is not stopped at the epoch that it names. */
        NOT_STOPPED,
        /**
         * An {@link UnopenedTakeover} of a region that has a run, so its host has opened one since, or that is stopped.
         */
        NOT_UNOPENED
    }

    /**
     * @param what the item, a {@link RegionMove}, a {@link RegionArrival}, a {@link Takeover}, a {@link Correction}; in
     *             a direct world also the {@link Confirmation}, the {@link RegionStop}, the {@link RegionRestart}, the
     *             {@link UnopenedTakeover}, the {@link Batch.Mark} whose save is refused, or the {@code Digest} of the
     *             save to load
     */
    public record RegionSkipped(Object what, RegionSkipReason reason) {
    }

    /** @param leader the member whose entry evicted the node: it leads the takeover */
    public record Evicted(Digest node, long run, Digest leader) {
    }

    /** A batch of which nothing is taken, with what of it was the reason. */
    static ApplyResult refused(Object what, RegionSkipReason reason) {
        return new ApplyResult(Status.REFUSED, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                               List.of(), List.of(), List.of(), List.of(new RegionSkipped(what, reason)), List.of(),
                               false);
    }

    static ApplyResult ignored(Status status) {
        return new ApplyResult(status, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                               List.of(), List.of(), List.of(), List.of(), false);
    }
}
