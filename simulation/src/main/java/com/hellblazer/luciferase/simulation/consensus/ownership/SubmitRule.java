/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.*;

/**
 * What does the node submit now? (RDR-025, "Submitting until it is decided", "Per tick: batching and back-pressure",
 * "Restart" and "Phase 2".)
 * <p>
 * The answer is some of: the batch that opens the node's run; an undecided batch again, because its submission ended;
 * a withdrawal; and at most one new batch. That new batch holds removals, the contents of a closed run's batches,
 * entities frozen for placement, a reassignment and this tick's crossings, in that order, up to the size limit; or it
 * is empty, for a tombstone that waits for the node. A function of its inputs: it keeps nothing, and returns the next
 * {@link Outbox}.
 */
public final class SubmitRule {

    /** D9: no transfer with fewer members, in CHOAM's membership or in the Fireflies view. */
    public static final int MINIMUM_MEMBERS = 4;

    /** An entity that left its cell for {@code targetBubble} this tick. */
    public record Crossing(String entityId, UUID targetBubble, EntityState state) {
    }

    /** An entity this node holds in a bubble that is placed on another node: a candidate to propose there. */
    public record Frozen(String entityId, EntityState state) {
    }

    /**
     * @param node                 the node, its maps, its outbox and the identifiers it has rejected
     * @param created              entities this node created since it started
     * @param cells                for each entity the node holds, the cell of the bubble that holds it
     * @param height               the height of the last applied block: the new batch's {@code seen}
     * @param padding              whether this node is a padding member
     * @param seed                 the seed entries, on a node that forms the genesis; else empty
     * @param freshRun             a random value, used if the node has to open a new run now
     * @param viewId               the current view, for logs; may be null
     * @param tick                 the current tick, for logs
     * @param crossings            this tick's crossings
     * @param removals             this tick's removals
     * @param frozenForPlacement   entities held that are placed elsewhere
     * @param reassignmentEntries  the placement changes of a reassignment this node was told to make
     * @param reassignmentMoves    and its moves
     * @param ended                batches whose submission has ended since the last call
     * @param view                 the members of the current Fireflies view
     * @param choamMembers         the members of CHOAM
     * @param maxUndecided         at this many undecided batches no new batch is made
     * @param maxBatchBytes        a new batch is cut here; it always takes at least one item
     */
    public record Inputs(RunRule.NodeView node, Set<String> created, Map<String, TetreeKey<?>> cells, long height,
                         boolean padding, List<PlacementEntry> seed, long freshRun, Digest viewId, long tick,
                         List<Crossing> crossings, List<String> removals, List<Frozen> frozenForPlacement,
                         List<PlacementEntry> reassignmentEntries, List<Move> reassignmentMoves, Set<BatchId> ended,
                         Set<Digest> view, Set<Digest> choamMembers, int maxUndecided, int maxBatchBytes) {
    }

    /** Moves and removals that were not proposed, counted by why. */
    public record Refusals(int fewerThanFour, int targetAbsent, int targetPadding, int atLimit) {
        public static final Refusals NONE = new Refusals(0, 0, 0, 0);
    }

    /**
     * @param submit   what to submit now, in this order
     * @param outbox   what to remember
     * @param newBatch the new batch, if one was filled; it is also in {@code submit}
     * @param refusals what was not proposed
     */
    public record Decision(List<Batch> submit, Outbox outbox, Batch newBatch, Refusals refusals) {
    }

    private SubmitRule() {
    }

    public static Decision decide(Inputs in) {
        var node = in.node();
        if (!node.hasLog()) {
            return new Decision(List.of(), node.outbox(), null, Refusals.NONE);
        }
        return new Turn(in).decide();
    }

    /** One decision. */
    private static final class Turn {
        private final Inputs        in;
        private final Digest        self;
        private final OwnershipMaps maps;
        private final OwnershipMap  ownership;

        private final List<Batch>   submit       = new ArrayList<>();
        private final List<Batch>   undecided    = new ArrayList<>();
        private final List<Move>    heldMoves    = new ArrayList<>();
        private final List<Removal> heldRemovals = new ArrayList<>();

        private long    run;
        private long    sequence;
        private boolean started;

        private int fewerThanFour;
        private int targetAbsent;
        private int targetPadding;
        private int atLimit;

        Turn(Inputs in) {
            this.in = in;
            this.self = in.node().self();
            this.maps = in.node().maps();
            this.ownership = maps.ownership();
            var outbox = in.node().outbox();
            run = outbox.run();
            sequence = outbox.nextSequence();
            started = outbox.firstBatchApplied(self, maps);
            outbox.undecided().stream().filter(b -> !ownership.isApplied(b.id())).forEach(undecided::add);
            heldMoves.addAll(outbox.heldMoves());
            heldRemovals.addAll(outbox.heldRemovals());
        }

        Decision decide() {
            resubmit();
            open();
            boolean open = ownership.isCurrent(self, run);
            if (open) {
                retireClosedRuns();
            }
            dropStale();
            Batch newBatch = null;
            if (open) {
                withdraw();
                newBatch = fill();
            } else {
                // Nothing new before the run is open: the log ignores it. A removal is asked for once, so it waits.
                in.removals().forEach(id -> removal(id).ifPresent(heldRemovals::add));
            }
            return new Decision(List.copyOf(submit),
                                new Outbox(run, sequence, started, undecided, heldMoves, heldRemovals), newBatch,
                                new Refusals(fewerThanFour, targetAbsent, targetPadding, atLimit));
        }

        /** The same batch, with the same identifier, until the map records it as applied or its run as closed. */
        private void resubmit() {
            undecided.stream()
                     .filter(b -> in.ended().contains(b.id()) && !ownership.isClosed(self, b.id().run()))
                     .forEach(submit::add);
        }

        /** The first act of a run: batch 0. A closed run is replaced by a new one. */
        private void open() {
            if (ownership.isClosed(self, run)) {
                run = in.freshRun();
                sequence = 0;
            }
            if (sequence == 0 && !ownership.isCurrent(self, run)) {
                var batch = new Batch(Batch.FORMAT, new BatchId(self, run, 0), in.padding(),
                                      in.padding() ? List.of() : in.seed(), in.viewId(), in.tick(), List.of(),
                                      List.of(), in.height());
                undecided.add(batch);
                submit.add(batch);
                sequence = 1;
            }
        }

        /**
         * The run is open, so the batches of earlier runs have no effect any more. They leave the undecided batches,
         * and what they held waits for a batch of this run. A withdrawal is dropped: with its batch dead the entity is
         * the node's already. A reassignment's contents are computed again by {@link Reassignment}.
         */
        private void retireClosedRuns() {
            for (var iterator = undecided.iterator(); iterator.hasNext(); ) {
                var batch = iterator.next();
                if (batch.id().run() == run) {
                    continue;
                }
                batch.moves()
                     .stream()
                     .filter(m -> m.source().equals(self) && !m.target().equals(self))
                     .forEach(heldMoves::add);
                heldRemovals.addAll(batch.removals());
                iterator.remove();
            }
        }

        /** Held items that the log has overtaken: another version, or no longer this node's. */
        private void dropStale() {
            heldMoves.removeIf(m -> m.version() != ownership.version(m.entityId()) || !mine(m.entityId()));
            heldRemovals.removeIf(r -> r.version() != ownership.version(r.entityId())
                                       || !ownership.owned(r.entityId())
                                                    .map(e -> e.owner().equals(self))
                                                    .orElse(false));
        }

        private boolean mine(String entityId) {
            var entry = ownership.owned(entityId);
            if (entry.isPresent()) {
                return entry.get().owner().equals(self);
            }
            return ownership.tombstone(entityId).isEmpty() && in.created().contains(entityId)
                   && !in.node().rejected().contains(entityId);
        }

        /** The removal of an entity that is in the map and this node's; one that never moved needs no batch. */
        private Optional<Removal> removal(String entityId) {
            return ownership.owned(entityId)
                            .filter(e -> e.owner().equals(self))
                            .map(e -> new Removal(entityId, e.version()))
                            .filter(r -> !in.node().outbox().freezes(r.entityId(), r.version(), maps));
        }

        private boolean four() {
            return in.view().size() >= MINIMUM_MEMBERS && in.choamMembers().size() >= MINIMUM_MEMBERS;
        }

        /** Whether a move to {@code target} may be proposed; counts the refusal. */
        private boolean proposable(Digest target) {
            if (!four()) {
                fewerThanFour++;
            } else if (!in.view().contains(target)) {
                targetAbsent++;
            } else if (ownership.isPadding(target)) {
                // The log would skip it, and the node would propose it again and again.
                targetPadding++;
            } else {
                return true;
            }
            return false;
        }

        /**
         * A target that left the view: the source takes its entities back through the log, or sends them to where the
         * entry that covers them has gone. Not counted as the tick's new batch.
         */
        private void withdraw() {
            var moves = new LinkedHashMap<String, Move>();
            for (var batch : undecided) {
                for (var move : batch.moves()) {
                    if (!move.source().equals(self) || move.target().equals(self) || in.view().contains(move.target())
                        || move.version() != ownership.version(move.entityId()) || !mine(move.entityId())
                        || pendingToPresent(move.entityId(), move.version())) {
                        continue;
                    }
                    var cell = in.cells().get(move.entityId());
                    var entry = cell == null ? Optional.<PlacementEntry>empty() : maps.placement().covering(cell);
                    if (entry.isEmpty()) {
                        continue;
                    }
                    var target = entry.get().node();
                    if (!target.equals(self) && !(four() && in.view().contains(target)
                                                  && !ownership.isPadding(target))) {
                        continue;
                    }
                    moves.put(move.entityId(),
                              new Move(move.entityId(), move.version(), self, target, entry.get().bubble(),
                                       move.state(), null));
                }
            }
            if (!moves.isEmpty()) {
                var bytes = 0;
                var cut = new ArrayList<Move>();
                for (var move : moves.values()) {
                    bytes += OwnershipCodec.sizeOf(move);
                    if (!cut.isEmpty() && bytes > in.maxBatchBytes()) {
                        break;
                    }
                    cut.add(move);
                }
                add(List.of(), cut, List.of());
            }
        }

        /** Whether an undecided move of the entity at this version already goes to a node that is there. */
        private boolean pendingToPresent(String entityId, long version) {
            return undecided.stream()
                            .flatMap(b -> b.moves().stream())
                            .anyMatch(m -> m.entityId().equals(entityId) && m.version() == version
                                           && m.source().equals(self)
                                           && (m.target().equals(self) || in.view().contains(m.target())));
        }

        /** The one new batch of this tick, or null. */
        private Batch fill() {
            boolean limited = undecided.size() >= in.maxUndecided();
            var named = new HashSet<String>();

            // Removals: allowed below four members. One held back at the limit keeps waiting.
            var removals = new ArrayList<Removal>();
            for (var held : heldRemovals) {
                if (named.add(held.entityId())) {
                    removals.add(held);
                }
            }
            for (var entityId : in.removals()) {
                if (!named.contains(entityId)) {
                    removal(entityId).ifPresent(r -> {
                        named.add(r.entityId());
                        removals.add(r);
                    });
                }
            }
            heldRemovals.clear();

            var moves = new ArrayList<Move>();
            // What a closed run's batches held, proposed again.
            var again = new ArrayList<Move>();
            for (var held : heldMoves) {
                var entry = maps.placement().get(held.targetBubble()).orElse(null);
                if (entry == null || entry.node().equals(self) || named.contains(held.entityId())
                    || !proposable(entry.node())) {
                    continue;
                }
                named.add(held.entityId());
                again.add(new Move(held.entityId(), held.version(), self, entry.node(), entry.bubble(), held.state(),
                                   null));
            }
            heldMoves.clear();
            moves.addAll(again);

            for (var frozen : in.frozenForPlacement()) {
                frozenMove(frozen).filter(m -> named.add(m.entityId())).ifPresent(moves::add);
            }

            List<PlacementEntry> entries = List.of();
            if (!in.reassignmentEntries().isEmpty() || !in.reassignmentMoves().isEmpty()) {
                if (four()) {
                    entries = in.reassignmentEntries();
                    for (var move : in.reassignmentMoves()) {
                        if (move.version() == ownership.version(move.entityId())
                            && !in.node().outbox().freezes(move.entityId(), move.version(), maps)
                            && named.add(move.entityId())) {
                            moves.add(move);
                        }
                    }
                } else {
                    fewerThanFour += in.reassignmentMoves().size();
                }
            }

            for (var crossing : in.crossings()) {
                if (!named.contains(crossing.entityId())) {
                    crossingMove(crossing).ifPresent(m -> {
                        named.add(m.entityId());
                        moves.add(m);
                    });
                }
            }

            if (limited) {
                atLimit += removals.size() + moves.size();
                heldRemovals.addAll(removals);
                heldMoves.addAll(again);
                return null;
            }

            // Cut at the size limit. Entries all go into the first batch of a reassignment.
            var bytes = 0;
            var takenRemovals = new ArrayList<Removal>();
            var takenMoves = new ArrayList<Move>();
            boolean full = false;
            for (var removal : removals) {
                bytes += OwnershipCodec.sizeOf(removal);
                full |= !takenRemovals.isEmpty() && bytes > in.maxBatchBytes();
                (full ? heldRemovals : takenRemovals).add(removal);
            }
            for (var move : moves) {
                bytes += OwnershipCodec.sizeOf(move);
                full |= !(takenRemovals.isEmpty() && takenMoves.isEmpty()) && bytes > in.maxBatchBytes();
                if (!full) {
                    takenMoves.add(move);
                } else if (again.contains(move)) {
                    heldMoves.add(move);
                }
            }
            if (takenRemovals.isEmpty() && takenMoves.isEmpty() && entries.isEmpty() && !tombstoneWaits()) {
                return null;
            }
            return add(entries, takenMoves, takenRemovals);
        }

        /** An entity placed elsewhere: to the bubble the ownership map names, else the one covering where it is. */
        private Optional<Move> frozenMove(Frozen frozen) {
            var cell = in.cells().get(frozen.entityId());
            if (cell == null || RunRule.mayRun(frozen.entityId(), in.created().contains(frozen.entityId()), cell,
                                               in.node()) != RunRule.Verdict.PLACED_ELSEWHERE) {
                return Optional.empty();
            }
            var entry = ownership.owned(frozen.entityId())
                                 .map(e -> maps.placement().get(e.bubble()))
                                 .orElseGet(() -> maps.placement().covering(cell));
            if (entry.isEmpty() || entry.get().node().equals(self) || !proposable(entry.get().node())) {
                return Optional.empty();
            }
            return Optional.of(new Move(frozen.entityId(), ownership.version(frozen.entityId()), self,
                                        entry.get().node(), entry.get().bubble(), frozen.state(), null));
        }

        private Optional<Move> crossingMove(Crossing crossing) {
            var cell = in.cells().get(crossing.entityId());
            if (cell == null || RunRule.mayRun(crossing.entityId(), in.created().contains(crossing.entityId()), cell,
                                               in.node()) != RunRule.Verdict.RUN) {
                return Optional.empty();
            }
            var entry = maps.placement().get(crossing.targetBubble());
            if (entry.isEmpty() || entry.get().node().equals(self) || !proposable(entry.get().node())) {
                return Optional.empty();
            }
            return Optional.of(new Move(crossing.entityId(), ownership.version(crossing.entityId()), self,
                                        entry.get().node(), crossing.targetBubble(), crossing.state(), null));
        }

        /**
         * A tombstone of an entity this node created is dropped only after a batch whose {@code seen} is at or above
         * the removal (rule 5). Such a batch is wanted if no undecided one has it.
         */
        private boolean tombstoneWaits() {
            var height = ownership.highestTombstone(self);
            return height.isPresent() && undecided.stream()
                                                  .noneMatch(b -> b.id().run() == run && b.seen() >= height.getAsLong());
        }

        private Batch add(List<PlacementEntry> entries, List<Move> moves, List<Removal> removals) {
            var batch = new Batch(Batch.FORMAT, new BatchId(self, run, sequence++), false, entries, in.viewId(),
                                  in.tick(), moves, removals, in.height());
            undecided.add(batch);
            submit.add(batch);
            return batch;
        }
    }
}
