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
 * @param placementSkipped reassignment changes that did not
 * @param paddingConflicts bubbles placed on a node with the padding mark, after a seed or a batch 0
 * @param dropped          identifiers whose tombstone was dropped
 * @param evicted          nodes whose run the batch closed because a second member called them silent
 */
public record ApplyResult(Status status, List<Moved> moved, List<Removed> removed, List<Settled> settled,
                          List<Skipped> skipped,
                          List<Duplicate> duplicates, List<PlacementEntry> placed,
                          List<PlacementEntry> placementSkipped, List<PaddingConflict> paddingConflicts,
                          List<String> dropped, List<Evicted> evicted) {

    public enum Status {
        APPLIED,
        /** Rule 1: the batch was applied before. */
        ALREADY_APPLIED,
        /** Rule 1: its run is closed. */
        CLOSED_RUN,
        /** Rule 1: it does not open a run, and its run is not the current one. It is not recorded. */
        NOT_CURRENT_RUN
    }

    public enum SkipReason {
        /** The entity has a tombstone: it has no owner. */
        REMOVED,
        VERSION,
        NOT_OWNER,
        TARGET_NOT_HOSTING,
        TARGET_PADDING,
        SOURCE_RUN_CHANGED,
        /** A removal of an entity that is not in the map. */
        NOT_IN_MAP,
        /** An owner's own move, a withdrawal included, of an entity whose state it still waits for. */
        AWAITED,
        /** An arrival or a release that names no wait in the map: it has ended, or was another. */
        NOT_AWAITED,
        /** A release by a node that does not owe the state. */
        NOT_OWING
    }

    public record Moved(Move move, OwnershipMap.Owned now) {
    }

    public record Removed(String entityId, Digest owner) {
    }

    /**
     * @param owner    the node that waited
     * @param awaited  what it waited for
     * @param released whether nobody will send the state: the owner starts the entity from the snapshot in the map,
     *                 unless it runs it already
     */
    public record Settled(String entityId, Digest owner, OwnershipMap.Wait awaited, boolean released) {
    }

    public record Skipped(String entityId, SkipReason reason) {
    }

    public record Duplicate(String entityId, Digest creator, Digest claimant) {
    }

    public record PaddingConflict(UUID bubble, Digest node) {
    }

    /** @param leader the member whose entry evicted the node: it leads the takeover */
    public record Evicted(Digest node, long run, Digest leader) {
    }

    static ApplyResult ignored(Status status) {
        return new ApplyResult(status, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                               List.of(), List.of(), List.of());
    }
}
