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
    private final boolean                    started;
    private final List<Batch>                undecided;
    private final List<Move>                 heldMoves;
    private final List<Removal>              heldRemovals;
    private final Map<String, List<Waiting>> waiting = new HashMap<>();

    /**
     * @param run          the node's run, a random value chosen when it started (and again when a run is closed)
     * @param nextSequence the sequence of the next batch of that run; 0 before its batch 0 is made
     * @param started      the node's first batch has been applied since it started
     * @param undecided    batches that the node did not yet know as applied or closed when it last decided, in the
     *                     order they were made. A closed run's stay until the new run opens
     * @param heldMoves    moves of a closed run's batches that have not gone into a batch of the new run
     * @param heldRemovals removals that are not in a batch yet: asked while the node's run was not current, held back
     *                     at the limit, cut for size, or taken out of a closed run's batch
     */
    public Outbox(long run, long nextSequence, boolean started, List<Batch> undecided, List<Move> heldMoves,
                  List<Removal> heldRemovals) {
        this.run = run;
        this.nextSequence = nextSequence;
        this.started = started;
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
     * This outbox after a block applied one of the node's batches: the one whose {@link ApplyResult.Status} was
     * {@link ApplyResult.Status#APPLIED}. The node says so as it applies the block. The map answers for its current run
     * only, so a run that a later block closes would otherwise leave the batch among the undecided, to be proposed
     * again: and an entity that has since been removed, and forgotten, would come back.
     */
    public Outbox applied(BatchId id) {
        var rest = undecided.stream().filter(b -> !b.id().equals(id)).toList();
        return rest.size() == undecided.size() ? this : new Outbox(run, nextSequence, started, rest, heldMoves,
                                                                   heldRemovals);
    }

    public long run() {
        return run;
    }

    public long nextSequence() {
        return nextSequence;
    }

    public boolean started() {
        return started;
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
               && started == o.started && undecided.equals(o.undecided) && heldMoves.equals(o.heldMoves)
               && heldRemovals.equals(o.heldRemovals);
    }

    @Override
    public int hashCode() {
        return Objects.hash(run, nextSequence, started, undecided, heldMoves, heldRemovals);
    }

    @Override
    public String toString() {
        return "Outbox[run=" + run + ", nextSequence=" + nextSequence + ", started=" + started + ", undecided="
               + undecided + ", heldMoves=" + heldMoves + ", heldRemovals=" + heldRemovals + "]";
    }
}
