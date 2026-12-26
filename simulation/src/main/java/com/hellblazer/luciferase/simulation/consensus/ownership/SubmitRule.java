/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.*;
import java.util.stream.Collectors;

/**
 * What does the node submit now? (RDR-025, "Submitting until it is decided", "Per tick: batching and back-pressure",
 * "Restart" and "Phase 2".)
 * <p>
 * The answer is some of: the batch that opens the node's run; an undecided batch again, because its submission ended;
 * a withdrawal; and at most one new batch. That new batch holds removals, the contents of a closed run's batches,
 * entities frozen for placement, a reassignment and this tick's crossings, in that order, up to the size limit; or it
 * is empty, for a tombstone that waits for the node. A function of its inputs: it keeps nothing, and returns the next
 * {@link Outbox}.
 * <p>
 * Two things are the caller's to do before it asks. It carries out what the blocks it has applied did to its stores, so
 * that {@link Inputs#cells} holds no entity that a block has taken away. And it has reported to its outbox every batch
 * applied to the maps it passes ({@link Outbox#report}), or the checkpoint that replaced them ({@link Outbox#restored}):
 * of a closed run the map no longer says which batches took effect. {@link #decide} compares the number reported with
 * the number the maps have applied, before it decides and again after, and throws {@link IllegalStateException} if they
 * differ. The second comparison is for a caller that lets a block be applied to the maps it passed while the node
 * decides; on a copy it cannot fail.
 * <p>
 * A checkpoint delivers no effects, so after one has replaced its maps the caller brings its stores to what the maps
 * hold, before it decides again. It keeps an entity that they give to this node, and one that this node created and that
 * they have no record of or record another creator for (a repeated identifier), and drops the rest. An entity that they
 * give it is built from their snapshot unless the node already holds it and their entry is the one the maps held before
 * the restore: the same creator, version, bubble and snapshot.
 * <p>
 * A move or removal is taken up for one entity as the map then has it, and the node gives it up once the map's entry
 * for the entity has changed since: by the effects it is told of, and at a restore by the same comparison of entries
 * ({@link Outbox}). That reaches only what the node has still to submit. A batch already submitted is applied by
 * identifier, version and owner, and is submitted again until decided.
 * <p>
 * Identifier, version and owner name one state of one entity because an identifier is used once. A node of a cluster is
 * to mint the identifier of every entity it creates ({@link CreatedEntities}): no caller, saved world or seed is to
 * supply one, and a minted one is not given again, after a restart or a restore of a checkpoint included (RDR-025,
 * "Entity identifiers"). {@link Inputs#created} takes only what {@link CreatedEntities} holds.
 * <p>
 * The log does not check who made an identifier, and a store takes any string. A node that breaks the rule, by storing
 * and submitting an entity under an identifier that it did not mint, can use one again once its tombstone is dropped,
 * and two things are then possible that the give-up above does not reach. A batch still undecided when the identifier's
 * next entity reaches this node at the version it names can remove that entity, or move it with the earlier one's
 * snapshot: it can be left behind by an operator's reassignment or, for a move and its withdrawal, by whichever of the
 * two loses, and where the move's target has left the view the node makes no withdrawal for the later entity, so the
 * batch takes it to the departed node. And two entities of one identifier that leave the same entry across a restore
 * cannot be told apart.
 * The same rule is what lets the removals passed to {@link #decide}, which are identifiers only, be asked of no other
 * entity than the one meant.
 * <p>
 * This has to be done before the next decision: a creator that had not applied a removal still finds the tombstone in
 * the checkpoint, because rule 5 waits for a batch of the creator filled after the removal. Once such a batch is applied
 * the maps no longer tell the removed entity from one that never moved, and a store that still held it would run it
 * again.
 * <p>
 * CHOAM's thread applies while the node's tick decides on a copy (RDR-025, "The node's tick" and "Applying"), so the
 * outbox belongs to the thread that decides, and phase 3 has to hand the reports over to it under one lock with the
 * maps. CHOAM's thread takes the lock at a block's first batch, holds it through them all, queuing each report, and
 * releases it at {@code endBlock} if it took it: {@code CHOAM.execute} does not say which batch of a block is the last.
 * If processing the block throws, the lock stays held, and the node has to exit, as RDR-025 ("Failures") has a node that
 * cannot apply a batch do. The tick holds the lock to copy the maps and take what is queued, then passes that to the
 * outbox, in order, and decides on the copy without the lock. The copy's count then matches, and its height, which a new
 * batch states as {@code seen}, is that of a block that is wholly in it.
 * <p>
 * Each queued report carries the batch's identifier and its effects. A restore of a checkpoint goes into the same
 * queue, in its place among the reports, with the maps as they were before it and a copy of the restored maps taken
 * before any later batch is applied to them: CHOAM's thread goes on applying into the restored ones. A report queued
 * before a restore and passed after {@link Outbox#restored} is counted against the new maps, which count only what they
 * apply themselves, whether or not the checkpoint covers its batch, and {@link #decide} throws until another restore.
 * <p>
 * {@link Outbox#restored} assumes that the checkpoint is newer than the node's maps. In Delos v0.5.3
 * {@code CheckpointManagerImpl.restoreFromCheckpoint} refuses a checkpoint that is not newer than the last checkpoint
 * the node processed, and {@code StateRestorer.restore}, which {@code CHOAM} calls after a checkpoint restore, records
 * the block just restored as that checkpoint. So by the source the same checkpoint is not accepted twice. No test here
 * shows it, and phase 3 checks it before it relies on this.
 * <p>
 * The removals passed to {@link #decide} are asked about entities the node holds after the blocks' effects were carried
 * out.
 * <p>
 * Phase 3 is to take the identifier of each new entity from {@link CreatedEntities} and from nowhere else. The node
 * calls {@link CreatedEntities#forget} on the thread that decides, with its copy of the maps and its outbox: when it
 * deletes an entity of its own that never moved; after it has passed a report to the outbox, for each removal effect of
 * an entity that it created, whichever node held the entity; and after a restore, for each identifier it holds that has
 * a tombstone in the restored maps. {@code forget} returns false for an identifier the node does not hold as created,
 * one that it created before a restart included, so the node need not ask first. Without the last two calls the
 * identifiers held grow without bound.
 * <p>
 * Phase 3 must not queue a report without its effects or a restore without both maps, or pass an old removal request to
 * a later tick.
 * <p>
 * Two things in Delos v0.5.3 bear on this. {@code BlockDispatcher} does not call {@code beginBlock} and
 * {@code endBlock} in pairs: the genesis block gets {@code endBlock} alone, and {@code processBlock} has no
 * {@code try}/{@code finally}, so a block whose processing throws gets no {@code endBlock}. A {@code beginBlock} or
 * {@code endBlock} that itself throws fails the member. And {@code CHOAM.execute} catches whatever a transaction's
 * execution throws and logs it without the cause, so a batch that cannot be applied has to be dealt with where it is
 * applied.
 * <p>
 * A node whose run is not open, before its first opening is applied or after a late opening of an older run has closed
 * it, runs nothing ({@link RunRule}) and takes up no removal: each one asked of it is refused and counted in
 * {@link Refusals#mayNotRun}, and none is held. A refused removal is not remembered. The caller keeps the entity and
 * asks again once {@link RunRule} lets it run. A removal that the node had taken up before its run closed, in a batch
 * the log has not applied or held for a later one, is not refused: it goes into a batch of the new run, unless it is
 * overtaken.
 */
public final class SubmitRule {

    /** D9: no transfer with fewer members, in CHOAM's membership or in the Fireflies view. */
    public static final int MINIMUM_MEMBERS = 4;

    /**
     * An entity that has left its cell for {@code targetBubble}. The caller reports it on every tick for as long as
     * that holds: a crossing that is refused, held back at the limit or cut for size is not remembered here, so it is
     * proposed only if it is reported again.
     */
    public record Crossing(String entityId, UUID targetBubble, EntityState state) {
    }

    /** An entity this node holds in a bubble that is placed on another node: a candidate to propose there. */
    public record Frozen(String entityId, EntityState state) {
    }

    /**
     * @param node                 the node, its maps, its outbox and the identifiers it has rejected. The new batch's
     *                             {@code seen} is the height the maps carry, so the two cannot come from different
     *                             moments
     * @param created              entities this node created and has not forgotten ({@link CreatedEntities#snapshot})
     * @param cells                for each entity the node holds, the cell of the bubble that holds it
     * @param padding              whether this node is a padding member
     * @param seed                 the seed entries, on a node that forms the genesis; else empty
     * @param freshRun             a random value, used if the node has to open a new run now
     * @param viewId               the current view, for logs; may be null
     * @param tick                 the current tick, for logs
     * @param crossings            the entities that are outside their cells now, on every tick while they are
     * @param removals             this tick's removals, asked about entities the node holds after the blocks' effects
     *                             were carried out; the rule takes identifiers only and cannot tell a request about an
     *                             earlier entity of one. One of an entity that may not run is refused and not
     *                             remembered
     * @param frozenForPlacement   entities held that are placed elsewhere
     * @param reassignmentEntries  the placement changes of a reassignment this node was told to make
     * @param reassignmentMoves    and its moves
     * @param ended                batches whose submission has ended since the last call
     * @param view                 the members of the current Fireflies view
     * @param choamMembers         the members of CHOAM
     * @param maxUndecided         at this many undecided batches no new batch is made
     * @param maxBatchBytes        a new batch is cut here; it always takes at least one item
     */
    public record Inputs(RunRule.NodeView node, CreatedEntities.Snapshot created, Map<String, TetreeKey<?>> cells,
                         boolean padding,
                         List<PlacementEntry> seed, long freshRun, Digest viewId, long tick, List<Crossing> crossings,
                         List<String> removals, List<Frozen> frozenForPlacement,
                         List<PlacementEntry> reassignmentEntries, List<Move> reassignmentMoves, Set<BatchId> ended,
                         Set<Digest> view, Set<Digest> choamMembers, int maxUndecided, int maxBatchBytes) {
        public Inputs {
            Objects.requireNonNull(node, "node");
            Objects.requireNonNull(created, "created");
            Objects.requireNonNull(cells, "cells");
            Objects.requireNonNull(seed, "seed");
            Objects.requireNonNull(crossings, "crossings");
            Objects.requireNonNull(removals, "removals");
            Objects.requireNonNull(frozenForPlacement, "frozenForPlacement");
            Objects.requireNonNull(reassignmentEntries, "reassignmentEntries");
            Objects.requireNonNull(reassignmentMoves, "reassignmentMoves");
            Objects.requireNonNull(ended, "ended");
            Objects.requireNonNull(view, "view");
            Objects.requireNonNull(choamMembers, "choamMembers");
        }
    }

    /**
     * Moves and removals counted by why they were not proposed, or are not proposed again; an overtaken one may already
     * have taken effect.
     *
     * @param mayNotRun removals asked of an entity that the node may not run: it is frozen, held by no bubble of the
     *                  node, not the node's, or the node's run is not open
     * @param overtaken moves and removals taken up earlier and given up since: the map's entry for the entity has
     *                  changed, by the node's own batch having taken effect unseen included, or the entity is no longer
     *                  the node's to move. A held one is counted at the next decision, one in a closed run's batch at
     *                  the decision that retires the batch, and one whose batch is decided is not counted. The count is
     *                  for the operator: it names no entity, it is not a failure count, and the caller has nothing to
     *                  undo
     */
    public record Refusals(int fewerThanFour, int targetAbsent, int targetPadding, int atLimit, int mayNotRun,
                           int overtaken) {
        public static final Refusals NONE = new Refusals(0, 0, 0, 0, 0, 0);
    }

    /**
     * @param submit   what to submit now, in this order
     * @param outbox   what to remember
     * @param newBatch the new batch, if one was filled; it is also in {@code submit}
     * @param refusals what was not proposed, or is not proposed again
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

        private final long applications;

        private long run;
        private long sequence;

        private int fewerThanFour;
        private int targetAbsent;
        private int targetPadding;
        private int atLimit;
        private int mayNotRun;
        private int overtaken;

        Turn(Inputs in) {
            this.in = in;
            this.self = in.node().self();
            this.maps = in.node().maps();
            this.ownership = maps.ownership();
            var outbox = in.node().outbox();
            applications = maps.applications();
            if (outbox.reports() != applications) {
                throw new IllegalStateException(
                "the maps have applied " + applications + " batches and the outbox has had " + outbox.reports()
                + " reports: every applied batch is reported before the node decides");
            }
            run = outbox.run();
            sequence = outbox.nextSequence();
            outbox.undecided().stream().filter(b -> !ownership.isApplied(b.id())).forEach(undecided::add);
            heldMoves.addAll(outbox.heldMoves());
            heldRemovals.addAll(outbox.heldRemovals());
            overtaken = outbox.givenUp();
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
                // Nothing new before the run is open: the log ignores it, and a node that runs nothing removes nothing.
                mayNotRun += in.removals().size();
            }
            if (maps.applications() != applications) {
                throw new IllegalStateException("a batch was applied while the node was deciding");
            }
            var next = in.node().outbox().decided(run, sequence, applications, undecided, heldMoves, heldRemovals);
            return new Decision(List.copyOf(submit), next, newBatch,
                                new Refusals(fewerThanFour, targetAbsent, targetPadding, atLimit, mayNotRun,
                                             overtaken));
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
                                      List.of(), maps.height());
                undecided.add(batch);
                submit.add(batch);
                sequence = 1;
            }
        }

        /**
         * The run is open, so the batches of earlier runs have no effect any more. They leave the undecided batches,
         * and what they held waits for a batch of this run, unless it is overtaken. A withdrawal is dropped: with its
         * batch dead the entity is the node's already. A reassignment's contents are computed again by
         * {@link Reassignment}.
         */
        private void retireClosedRuns() {
            var outbox = in.node().outbox();
            for (var iterator = undecided.iterator(); iterator.hasNext(); ) {
                var batch = iterator.next();
                if (batch.id().run() == run) {
                    continue;
                }
                for (var move : batch.moves()) {
                    if (!move.source().equals(self) || move.target().equals(self)) {
                        continue;
                    }
                    if (outbox.isOvertaken(batch.id(), move.entityId())) {
                        overtaken++;
                    } else {
                        heldMoves.add(move);
                    }
                }
                for (var removal : batch.removals()) {
                    if (outbox.isOvertaken(batch.id(), removal.entityId())) {
                        overtaken++;
                    } else {
                        heldRemovals.add(removal);
                    }
                }
                iterator.remove();
            }
        }

        /** Held items that are no longer this node's to propose: another version, or an entity that is not its own. */
        private void dropStale() {
            int held = heldMoves.size() + heldRemovals.size();
            heldMoves.removeIf(m -> m.version() != ownership.version(m.entityId()) || !mine(m.entityId()));
            heldRemovals.removeIf(r -> r.version() != ownership.version(r.entityId())
                                       || !ownership.owned(r.entityId())
                                                    .map(e -> e.owner().equals(self))
                                                    .orElse(false));
            overtaken += held - heldMoves.size() - heldRemovals.size();
        }

        /** Whether the entity is still this node's to move. One it no longer holds is not: it left with a block. */
        private boolean mine(String entityId) {
            if (!in.cells().containsKey(entityId)) {
                return false;
            }
            var entry = ownership.owned(entityId);
            if (entry.isPresent()) {
                return entry.get().owner().equals(self);
            }
            return ownership.tombstone(entityId).isEmpty() && in.created().contains(entityId)
                   && !in.node().rejected().contains(entityId);
        }

        /**
         * The removal of an entity that is in the map and that this node may run; one that never moved needs no batch.
         * An entity that is frozen, by an undecided batch or for placement, refuses a removal (RDR-025, "The entity
         * between proposal and decision").
         */
        private Optional<Removal> removal(String entityId) {
            if (!runs(entityId)) {
                mayNotRun++;
                return Optional.empty();
            }
            return ownership.owned(entityId)
                            .filter(e -> e.owner().equals(self))
                            .map(e -> new Removal(entityId, e.version()));
        }

        private RunRule.Verdict verdict(String entityId, TetreeKey<?> cell) {
            return RunRule.mayRun(entityId, in.created().contains(entityId), cell, in.node());
        }

        private boolean runs(String entityId) {
            var cell = in.cells().get(entityId);
            return cell != null && verdict(entityId, cell) == RunRule.Verdict.RUN;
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
            var outbox = in.node().outbox();
            // Entities with an undecided move of this node's, at their current version, to a node that is there.
            var goingSomewhere = undecided.stream()
                                          .flatMap(b -> b.moves().stream())
                                          .filter(m -> m.source().equals(self) && m.version() == ownership.version(
                                          m.entityId()) && (m.target().equals(self) || in.view().contains(m.target())))
                                          .map(Move::entityId)
                                          .collect(Collectors.toSet());
            for (var batch : undecided) {
                for (var move : batch.moves()) {
                    if (!move.source().equals(self) || move.target().equals(self) || in.view().contains(move.target())
                        || move.version() != ownership.version(move.entityId()) || !mine(move.entityId())
                        || outbox.isOvertaken(batch.id(), move.entityId())
                        || goingSomewhere.contains(move.entityId())) {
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
            var proposedAgain = new HashSet<String>();
            for (var held : heldMoves) {
                var entry = maps.placement().get(held.targetBubble()).orElse(null);
                if (entry == null || entry.node().equals(self) || named.contains(held.entityId())
                    || !proposable(entry.node())) {
                    continue;
                }
                named.add(held.entityId());
                proposedAgain.add(held.entityId());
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
                } else if (proposedAgain.contains(move.entityId())) {
                    heldMoves.add(move);
                }
            }
            if (takenRemovals.isEmpty() && takenMoves.isEmpty() && entries.isEmpty() && !tombstoneWaits()) {
                return null;
            }
            return add(entries, takenMoves, takenRemovals);
        }

        /**
         * An entity placed elsewhere (RDR-025, "a node that owns an entity whose bubble is placed on another node"): to
         * the bubble the ownership map names, or for one that never moved the entry that covers the bubble that holds
         * it, on the node where that entry is placed.
         * <p>
         * The bubble the map names can be this node's own while the node holds the entity in another, placed elsewhere:
         * two reassignments that overlap split a node's bubbles. The node then proposes a move to itself, which builds
         * the entity again in the bubble the map names. It goes to no other node, so four members are not needed.
         */
        private Optional<Move> frozenMove(Frozen frozen) {
            var cell = in.cells().get(frozen.entityId());
            if (cell == null || verdict(frozen.entityId(), cell) != RunRule.Verdict.PLACED_ELSEWHERE) {
                return Optional.empty();
            }
            var entry = ownership.owned(frozen.entityId())
                                 .map(e -> maps.placement().get(e.bubble()))
                                 .orElseGet(() -> maps.placement().covering(cell));
            if (entry.isEmpty()) {
                return Optional.empty();
            }
            var target = entry.get().node();
            if (!target.equals(self) && !proposable(target)) {
                return Optional.empty();
            }
            return Optional.of(new Move(frozen.entityId(), ownership.version(frozen.entityId()), self, target,
                                        entry.get().bubble(), frozen.state(), null));
        }

        private Optional<Move> crossingMove(Crossing crossing) {
            if (!runs(crossing.entityId())) {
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
         * the removal (rule 5). Such a batch is wanted unless one that will release it is on its way: an undecided one,
         * or one the log has decided above a lower sequence that it has not, which the map counts when the gap closes.
         */
        private boolean tombstoneWaits() {
            var height = ownership.highestTombstone(self);
            if (height.isEmpty()) {
                return false;
            }
            long removal = height.getAsLong();
            boolean decided = ownership.node(self)
                                       .filter(state -> state.run() == run)
                                       .map(state -> state.above().values().stream().anyMatch(seen -> seen >= removal))
                                       .orElse(false);
            return !decided && undecided.stream().noneMatch(b -> b.id().run() == run && b.seen() >= removal);
        }

        private Batch add(List<PlacementEntry> entries, List<Move> moves, List<Removal> removals) {
            var batch = new Batch(Batch.FORMAT, new BatchId(self, run, sequence++), false, entries, in.viewId(),
                                  in.tick(), moves, removals, maps.height());
            undecided.add(batch);
            submit.add(batch);
            return batch;
        }
    }
}
