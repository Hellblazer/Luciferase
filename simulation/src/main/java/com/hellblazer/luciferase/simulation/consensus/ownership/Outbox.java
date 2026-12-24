/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a node has submitted or still has to submit. It is the node's own and is lost when the node stops; the two maps
 * are the log's. Immutable: {@link SubmitRule} returns the next one. Two are equal when their parts are.
 * <p>
 * A class rather than a record, for the index of {@link #freezes}: a node asks it of every entity, every tick.
 */
public final class Outbox {

    /** A move or removal of an entity at a version that waits: in {@code batch}, or held for the next one. */
    private record Waiting(long version, BatchId batch) {
    }

    private final long                       run;
    private final long                       nextSequence;
    private final long                       heard;
    private final List<Batch>                undecided;
    private final List<Move>                 heldMoves;
    private final List<Removal>              heldRemovals;
    private final Map<String, List<Waiting>> waiting = new HashMap<>();

    /**
     * @param run          the node's run, a random value chosen when it started (and again when a run is closed)
     * @param nextSequence the sequence of the next batch of that run; 0 before its batch 0 is made
     * @param heard        the height of the last block the node has told this outbox of, or decided at
     * @param undecided    batches that the node did not yet know as applied or closed when it last decided, in the
     *                     order they were made. A closed run's stay until the new run opens
     * @param heldMoves    moves of a closed run's batches that have not gone into a batch of the new run
     * @param heldRemovals removals that are not in a batch yet: asked in the tick the node stopped, held back at the
     *                     limit, cut for size, or taken out of a closed run's batch
     */
    public Outbox(long run, long nextSequence, long heard, List<Batch> undecided, List<Move> heldMoves,
                  List<Removal> heldRemovals) {
        this.run = run;
        this.nextSequence = nextSequence;
        this.heard = heard;
        this.undecided = List.copyOf(undecided);
        this.heldMoves = List.copyOf(heldMoves);
        this.heldRemovals = List.copyOf(heldRemovals);
        for (var batch : this.undecided) {
            batch.moves().forEach(m -> waits(m.entityId(), m.version(), batch.id()));
            batch.removals().forEach(r -> waits(r.entityId(), r.version(), batch.id()));
        }
        this.heldMoves.forEach(m -> waits(m.entityId(), m.version(), null));
        this.heldRemovals.forEach(r -> waits(r.entityId(), r.version(), null));
    }

    private void waits(String entityId, long version, BatchId batch) {
        waiting.computeIfAbsent(entityId, id -> new ArrayList<>(1)).add(new Waiting(version, batch));
    }

    /** The outbox of a node that has just started with the random run {@code run}. */
    public static Outbox start(long run) {
        return new Outbox(run, 0, 0, List.of(), List.of(), List.of());
    }

    /**
     * Whether the node's run is open: the map records it as current. It is not before the batch that opens it is
     * applied, and not after a late opening of an older run has closed it, until the batch that opens the new run is
     * applied. A node whose run is not open runs nothing.
     */
    public boolean isOpen(Digest self, OwnershipMaps maps) {
        return maps.ownership().isCurrent(self, run);
    }

    /**
     * This outbox after the node applied a block. The node says so for every block, as it applies it and before it
     * asks {@link SubmitRule} again, one at a time: {@code id} and {@code status} are the batch and what
     * {@link OwnershipMaps#apply} answered for it.
     * <p>
     * A batch of the node's that took effect leaves the undecided batches. The map answers for its current run only,
     * so a run that a later block closes would otherwise leave the batch among the undecided, to be proposed again:
     * and an entity that has since been removed, and forgotten, would come back.
     *
     * @throws IllegalStateException if batches are undecided and a block before this one was not reported
     */
    public Outbox blockApplied(BatchId id, ApplyResult.Status status, long height) {
        if (!undecided.isEmpty() && height > heard + 1) {
            throw new IllegalStateException(
            "the block at height " + height + " follows one at " + heard + ": every applied block is reported");
        }
        var rest = status == ApplyResult.Status.APPLIED ? undecided.stream().filter(b -> !b.id().equals(id)).toList()
                                                        : undecided;
        return new Outbox(run, nextSequence, Math.max(heard, height), rest, heldMoves, heldRemovals);
    }

    /**
     * This outbox after the node's maps were replaced by a checkpoint's, taken at {@code height}. The blocks up to it
     * are not reported. A checkpoint does not say which batches of a closed run took effect; what they did is in the
     * node's stores, which {@link SubmitRule} asks before it proposes anything again.
     */
    public Outbox restored(long height) {
        return new Outbox(run, nextSequence, Math.max(heard, height), undecided, heldMoves, heldRemovals);
    }

    public long run() {
        return run;
    }

    public long nextSequence() {
        return nextSequence;
    }

    public long heard() {
        return heard;
    }

    public List<Batch> undecided() {
        return undecided;
    }

    public List<Move> heldMoves() {
        return heldMoves;
    }

    public List<Removal> heldRemovals() {
        return heldRemovals;
    }

    /**
     * Whether a move or a removal of the entity at {@code version} is waiting for the log: in an undecided batch that
     * the map does not record as applied, or held for the next batch.
     * <p>
     * A held removal or move is not yet in a batch. It freezes the entity all the same: the behaviour already asked
     * for the removal, and a closed run's entities stay frozen until they are proposed again.
     */
    public boolean freezes(String entityId, long version, OwnershipMaps maps) {
        for (var item : waiting.getOrDefault(entityId, List.of())) {
            if (item.version() == version && (item.batch() == null || !maps.ownership().isApplied(item.batch()))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof Outbox o && run == o.run && nextSequence == o.nextSequence
               && heard == o.heard && undecided.equals(o.undecided) && heldMoves.equals(o.heldMoves)
               && heldRemovals.equals(o.heldRemovals);
    }

    @Override
    public int hashCode() {
        return Objects.hash(run, nextSequence, heard, undecided, heldMoves, heldRemovals);
    }

    @Override
    public String toString() {
        return "Outbox[run=" + run + ", nextSequence=" + nextSequence + ", heard=" + heard + ", undecided="
               + undecided + ", heldMoves=" + heldMoves + ", heldRemovals=" + heldRemovals + "]";
    }
}
