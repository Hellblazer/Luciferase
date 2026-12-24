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
 * @param skipped          moves and removals that had no effect, and why
 * @param duplicates       first moves of an identifier that the map holds under another creator
 * @param placed           placement entries that took effect
 * @param placementSkipped reassignment changes that did not
 * @param paddingConflicts bubbles placed on a node with the padding mark, after a seed or a batch 0
 * @param dropped          identifiers whose tombstone was dropped
 */
public record ApplyResult(Status status, List<Moved> moved, List<Removed> removed, List<Skipped> skipped,
                          List<Duplicate> duplicates, List<PlacementEntry> placed,
                          List<PlacementEntry> placementSkipped, List<PaddingConflict> paddingConflicts,
                          List<String> dropped) {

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
        NOT_IN_MAP
    }

    public record Moved(Move move, OwnershipMap.Owned now) {
    }

    public record Removed(String entityId, Digest owner) {
    }

    public record Skipped(String entityId, SkipReason reason) {
    }

    public record Duplicate(String entityId, Digest creator, Digest claimant) {
    }

    public record PaddingConflict(UUID bubble, Digest node) {
    }

    static ApplyResult ignored(Status status) {
        return new ApplyResult(status, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                               List.of());
    }
}
