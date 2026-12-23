/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.List;

/**
 * What a node has submitted or still has to submit. It is the node's own and is lost when the node stops; the two maps
 * are the log's. Immutable: {@link SubmitRule} returns the next one.
 *
 * @param run          the node's run, a random value chosen when it started (and again when a run is closed)
 * @param nextSequence the sequence of the next batch of that run; 0 before its batch 0 is made
 * @param started      the node's first batch has been applied since it started
 * @param undecided    batches that the map did not yet record as applied or closed when the node last looked, in the
 *                     order they were made. A closed run's stay until the new run opens
 * @param heldMoves    moves of a closed run's batches that have not gone into a batch of the new run
 * @param heldRemovals removals that are not in a batch: of a closed run, or held back at the limit
 */
public record Outbox(long run, long nextSequence, boolean started, List<Batch> undecided, List<Move> heldMoves,
                     List<Removal> heldRemovals) {

    public Outbox {
        undecided = List.copyOf(undecided);
        heldMoves = List.copyOf(heldMoves);
        heldRemovals = List.copyOf(heldRemovals);
    }

    /** The outbox of a node that has just started with the random run {@code run}. */
    public static Outbox start(long run) {
        return new Outbox(run, 0, false, List.of(), List.of(), List.of());
    }

    /**
     * Whether the node's first batch is applied: its run is current, or has been (a closed run was current). Once true
     * it stays true, so a node whose run another opening closed goes on running what it still owns.
     */
    public boolean firstBatchApplied(Digest self, OwnershipMaps maps) {
        return started || maps.ownership().isCurrent(self, run) || maps.ownership().isClosed(self, run);
    }

    /**
     * Whether a move or a removal of the entity at {@code version} is waiting for the log: in an undecided batch that
     * the map does not record as applied, or held for the next batch.
     * <p>
     * A held removal or move is not yet in a batch. It freezes the entity all the same: the behaviour already asked
     * for the removal, and a closed run's entities stay frozen until they are proposed again.
     */
    public boolean freezes(String entityId, long version, OwnershipMaps maps) {
        for (var batch : undecided) {
            if (maps.ownership().isApplied(batch.id())) {
                continue;
            }
            if (batch.moves().stream().anyMatch(m -> m.entityId().equals(entityId) && m.version() == version)
                || batch.removals().stream().anyMatch(r -> r.entityId().equals(entityId) && r.version() == version)) {
                return true;
            }
        }
        return heldMoves.stream().anyMatch(m -> m.entityId().equals(entityId) && m.version() == version)
               || heldRemovals.stream().anyMatch(r -> r.entityId().equals(entityId) && r.version() == version);
    }
}
