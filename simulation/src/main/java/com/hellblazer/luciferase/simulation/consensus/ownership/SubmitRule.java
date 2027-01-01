/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What does the node submit now? (RDR-025, "Submitting until it is decided", "Per tick: batching and back-pressure",
 * "Restart" and "Phase 2".)
 * <p>
 * The answer is some of: the batch that opens the node's run; an undecided batch again, because its submission ended;
 * a withdrawal; and at most one new batch. That new batch holds the regions that have arrived, those that
 * the node gives away and the takeovers, then removals, arrivals, releases and this tick's crossings, in that order, up
 * to the size limit; or it is empty, for a tombstone that waits for the node or because a beat ({@link Lease}) or a mark
 * is due. Beside all that it names the
 * nodes that this one finds silent ({@link SilenceWatch}). A function of its inputs: it keeps nothing, and returns the next
 * {@link Outbox}.
 * <p>
 * An entity with an undecided move goes on running here. It has at most one, apart from the withdrawal of it. If its
 * removal is asked for meanwhile, the entity stops and the removal is held: it is submitted if the log skips the move or
 * the move is withdrawn, and if the move is applied {@link HandoverStates} tells the new owner. An entity in no map and
 * in no batch needs no log to leave the world, and is named in {@link Decision#departed}.
 * <p>
 * A batch is of the format of the world whose maps the node has ({@link OwnershipMaps#kind}). In a direct world the node
 * submits no entity item, no region move and no takeover: a batch that would hold one is refused here, before it is
 * submitted. So is a save to load, since such a world has none. The operator's marks go as they are, and the maps refuse
 * what a mark asks to save. There the node says its newest backup that all its keepers have answered, with the keepers,
 * once the maps lack it and would take it, and that alone is reason for a batch; with it, or after the maps have it, it
 * says the arrival of each region that it waits for and that the backup has.
 * <p>
 * What the map waits for is read from the map on every call. An owner that has taken up the state says so, an owner
 * whose source says "removed" submits the removal instead, and a node that owes a state it does not have, after a
 * checkpoint, releases the entity. An owner proposes no move of an entity while the map waits for its state.
 * <p>
 * Three things are the caller's to do before it asks. It has told its {@link HandoverStates} of each applied batch and
 * has taken up what they return ({@link HandoverStates#takeUp}). It carries out what the blocks it has applied did to
 * its stores, so that {@link Inputs#cells} holds no entity that a block has taken away. A move of its own to itself, a
 * withdrawal, takes nothing away: the entity goes on from where it is, and only its bubble changes, to the one the map
 * names, if the one that holds it is placed on another node. That holds for a batch of the node's present run: after a
 * restart it meets the moves of its earlier runs again, and what it then has is an older snapshot, which gives way to
 * the move's. And it has reported to its outbox every batch applied to the maps it passes ({@link Outbox#report}), or
 * the checkpoint that replaced them ({@link Outbox#restored}): of a closed run the map no longer says which batches
 * took effect. {@link #decide} compares the number reported with the number the maps have applied, before it decides
 * and again after, and throws {@link IllegalStateException} if they differ. The second comparison is for a caller that
 * lets a block be applied to the maps it passed while the node decides; on a copy it cannot fail.
 * <p>
 * A checkpoint delivers no effects, so after one has replaced its maps the caller brings its stores to what the maps
 * hold, before it decides again. It keeps an entity that they give to this node, and one that this node created and that
 * they have no record of or record another creator for (a repeated identifier), and drops the rest. An entity that they
 * give it is built from their snapshot unless the node already holds it and their entry is the one the maps held before
 * the restore: the same creator, version, bubble, wait and snapshot.
 * <p>
 * A move or removal is taken up for one entity as the map then has it, and the node gives it up once the map's entry
 * for the entity has changed since, its wait apart: by the effects it is told of, and at a restore by a comparison of
 * the entries ({@link Outbox}). That reaches only what the node has still to submit. A batch already submitted is
 * applied by identifier, version and owner, and is submitted again until decided.
 * <p>
 * Identifier, version and owner name one state of one entity because an identifier is used once. A node of a cluster is
 * to mint the identifier of every entity it creates ({@link CreatedEntities}): no caller or seed is to supply one, and
 * a minted one is not given again, after a restart or a restore of a checkpoint included (RDR-025, "Entity
 * identifiers"). {@link Inputs#created} takes only what {@link CreatedEntities} holds. The one exception is a world
 * that begins from a save ({@link SavedWorld}): its entities keep their identifiers, in a new log.
 * <p>
 * The log does not check who made an identifier, and a store takes any string. A node that breaks the rule can use an
 * identifier again once its tombstone is dropped. The tombstone stays until no move and no removal of the earlier entity
 * can count any more (rule 5), so none of them reaches the next one. But two entities of one identifier that leave the
 * same entry across a restore cannot be told apart.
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
 * If processing the block throws, the lock stays held until CHOAM's next {@code beginBlock}, which has to report the
 * failure and let the lock go, and the node has to exit, as RDR-025 ("Failures") has a node that cannot apply a batch do.
 * With no next block the lock stays held. The tick holds the lock to copy the maps and take what is queued, then passes that to the
 * outbox, in order, and decides on the copy without the lock. The copy's count then matches, and its height, which a new
 * batch states as {@code seen}, is that of a block that is wholly in it.
 * <p>
 * Each queued report carries the batch's identifier and its effects. A restore of a checkpoint goes into the same
 * queue, in its place among the reports, with the maps as they were before it and a copy of the restored maps taken
 * before any later batch is applied to them: CHOAM's thread goes on applying into the restored ones. A report queued
 * before a restore and passed after {@link Outbox#restored} is counted against the new maps, which count only what they
 * apply themselves, whether or not the checkpoint covers its batch, and {@link #decide} throws until another restore.
 * <p>
 * {@link Outbox#restored} assumes that the checkpoint is newer than the node's maps. In Delos v0.5.6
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
 * Two things in Delos v0.5.6 bear on this. {@code BlockDispatcher} does not call {@code beginBlock} and
 * {@code endBlock} in pairs: the genesis block gets {@code endBlock} alone, and {@code processBlock} has no
 * {@code try}/{@code finally}, so a block whose processing throws gets no {@code endBlock}. A {@code beginBlock} or
 * {@code endBlock} that itself throws fails the member. And {@code CHOAM.execute} catches whatever a transaction's
 * execution throws and logs it without the cause, so a batch that cannot be applied has to be dealt with where it is
 * applied.
 * <p>
 * A node whose run is not open, before its first opening is applied or after a late opening of an older run has closed
 * it, runs nothing ({@link RunRule}) and takes up no removal: each one asked of it is refused and counted in
 * {@link Refusals#mayNotRun}, and none is held. A refused removal is not remembered. The caller keeps the entity and
 * asks again once {@link RunRule} lets it run. What the node had taken up or submitted in a run that is closed goes with
 * that run, as if the process had stopped: its new run gets the regions back, and the entities in them, through a
 * {@link Takeover}.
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

    /**
     * The newest backup of the node's run that all its holders have confirmed.
     *
     * @param name    the backup, or null as long as none of this run is confirmed
     * @param regions the regions whose state it has, each with its epoch
     * @param keepers in a direct world, who has it, each with the run in which it said so; else none
     */
    public record Confirmed(BackupName name, Map<UUID, Long> regions, Keepers keepers) {

        /** Before the first of the run is confirmed. */
        public static final Confirmed NOTHING = new Confirmed(null, Map.of());

        public Confirmed {
            regions = Map.copyOf(regions);
            Objects.requireNonNull(keepers, "keepers");
        }

        /** Of a world whose log names no keepers. */
        public Confirmed(BackupName name, Map<UUID, Long> regions) {
            this(name, regions, Keepers.NONE);
        }

        public static Confirmed of(Backup backup) {
            return new Confirmed(backup.name(), backup.regions()
                                                      .stream()
                                                      .collect(Collectors.toMap(RegionState::region,
                                                                                RegionState::epoch)));
        }

        long height() {
            return name == null ? 0 : name.height();
        }

        /**
         * In a direct world, the arrivals that rest on this backup of the node's run: of each region of it that the maps
         * still wait for, and that the backup has at the epoch of the present hosting, in the order of the regions. An
         * epoch is of one host, so the node hosts these. A region of the backup without its arrival would be started
         * again, after the node's failure, from a backup of before; an arrival of a region that the backup lacks would
         * end the wait for a state that no copy has. So both come from the backup. The one rule for it: {@link SubmitRule}
         * and {@link DirectBackups#confirmation} take it from here.
         */
        List<RegionArrival> arrivals(OwnershipMaps maps) {
            return regions.entrySet()
                          .stream()
                          .sorted(Map.Entry.comparingByKey())
                          .flatMap(region -> {
                              var hosting = maps.placement().hosting(region.getKey()).orElseThrow();
                              return hosting.awaited() != null && hosting.epoch() == region.getValue()
                                     ? Stream.of(new RegionArrival(region.getKey(), hosting.epoch(), name.tick()))
                                     : Stream.empty();
                          })
                          .toList();
        }
    }

    /**
     * @param node                 the node, its maps, its outbox and the identifiers it has rejected. The new batch's
     *                             {@code seen} is the height the maps carry, so the two cannot come from different
     *                             moments
     * @param created              entities this node created and has not forgotten ({@link CreatedEntities#snapshot})
     * @param cells                for each entity the node holds, the cell of the bubble that holds it
     * @param padding              whether this node is a padding member
     * @param seed                 the seed entries, on a node that forms the genesis; else empty
     * @param loads                the save that is to fill the regions of the seed, or null ({@link Batch#loads})
     * @param freshRun             a random value, used if the node has to open a new run now
     * @param viewId               the current view, for logs; may be null
     * @param tick                 the current tick, for logs
     * @param crossings            the entities that are outside their cells now, on every tick while they are
     * @param removals             this tick's removals, asked about entities the node holds after the blocks' effects
     *                             were carried out; the rule takes identifiers only and cannot tell a request about an
     *                             earlier entity of one. One of an entity that may not run is refused and not
     *                             remembered
     * @param takeovers            the closed runs whose regions this node is to give to others or to itself
     *                             ({@link Takeovers})
     * @param confirmed            the newest confirmed backup of the node's run; null on a node that makes no backups. The
     *                             latter reports a region as soon as it has its state, and what it then loses is lost
     * @param giving               the regions that this node is to give to others ({@link RegionsToGive#next}). An entity
     *                             crosses the border of one through the log, also to another region of this node
     * @param beatDue              whether a batch is to be made even if there is nothing to put in it
     *                             ({@link Lease#beatDue})
     * @param markDue              the mark that the node wants in the log, if any. It says so on every tick until it has
     *                             applied it; the rule puts no second mark beside an undecided one
     * @param silent               the nodes that have been silent for too long ({@link SilenceWatch#silent})
     * @param ended                batches whose submission has ended since the last call
     * @param view                 the members of the current Fireflies view
     * @param choamMembers         the members of CHOAM
     * @param maxUndecided         at this many undecided batches no new batch is made
     * @param maxBatchBytes        a new batch is cut here; it always takes at least one item
     * @param freshWorld           the name that a seed of a direct world carries: a random UUID from a source of the
     *                             caller's own, not from the node's seed. Null on a node that seeds no direct world
     * @param stops                in a direct world, the regions that this node asks to have stopped
     * @param restarts             in a direct world, the stopped regions that the operator wants started
     * @param absent               in a direct world, the nodes that never opened a run and whose regions the operator
     *                             wants given to others, on the tick on which he says so or on several. None unless he
     *                             does. The rule remembers no command: one given while the node is at its limit of
     *                             undecided batches is dropped, and has to be given again
     */
    public record Inputs(RunRule.NodeView node, CreatedEntities.Snapshot created, Map<String, TetreeKey<?>> cells,
                         boolean padding,
                         List<PlacementEntry> seed, Digest loads, long freshRun, Digest viewId, long tick,
                         List<Crossing> crossings, List<String> removals, List<Takeover> takeovers, Confirmed confirmed,
                         RegionsToGive.Now giving, boolean beatDue, Batch.Mark markDue,
                         List<Silent> silent,
                         Set<BatchId> ended,
                         Set<Digest> view, Set<Digest> choamMembers, int maxUndecided, int maxBatchBytes,
                         UUID freshWorld, List<RegionStop> stops, List<RegionRestart> restarts, List<Digest> absent) {
        public Inputs {
            Objects.requireNonNull(node, "node");
            Objects.requireNonNull(created, "created");
            Objects.requireNonNull(cells, "cells");
            Objects.requireNonNull(seed, "seed");
            Objects.requireNonNull(crossings, "crossings");
            Objects.requireNonNull(removals, "removals");
            Objects.requireNonNull(takeovers, "takeovers");
            Objects.requireNonNull(markDue, "markDue");
            Objects.requireNonNull(giving, "giving");
            Objects.requireNonNull(silent, "silent");
            Objects.requireNonNull(ended, "ended");
            Objects.requireNonNull(view, "view");
            Objects.requireNonNull(choamMembers, "choamMembers");
            Objects.requireNonNull(stops, "stops");
            Objects.requireNonNull(restarts, "restarts");
            Objects.requireNonNull(absent, "absent");
        }

        /** Of a node that has no command about nodes that never opened a run. */
        public Inputs(RunRule.NodeView node, CreatedEntities.Snapshot created, Map<String, TetreeKey<?>> cells,
                      boolean padding, List<PlacementEntry> seed, Digest loads, long freshRun, Digest viewId, long tick,
                      List<Crossing> crossings, List<String> removals, List<Takeover> takeovers, Confirmed confirmed,
                      RegionsToGive.Now giving, boolean beatDue, Batch.Mark markDue, List<Silent> silent,
                      Set<BatchId> ended, Set<Digest> view, Set<Digest> choamMembers, int maxUndecided,
                      int maxBatchBytes, UUID freshWorld, List<RegionStop> stops, List<RegionRestart> restarts) {
            this(node, created, cells, padding, seed, loads, freshRun, viewId, tick, crossings, removals, takeovers,
                 confirmed, giving, beatDue, markDue, silent, ended, view, choamMembers, maxUndecided, maxBatchBytes,
                 freshWorld, stops, restarts, List.of());
        }

        /** Of a node that asks for no stop and no restart. */
        public Inputs(RunRule.NodeView node, CreatedEntities.Snapshot created, Map<String, TetreeKey<?>> cells,
                      boolean padding, List<PlacementEntry> seed, Digest loads, long freshRun, Digest viewId, long tick,
                      List<Crossing> crossings, List<String> removals, List<Takeover> takeovers, Confirmed confirmed,
                      RegionsToGive.Now giving, boolean beatDue, Batch.Mark markDue, List<Silent> silent,
                      Set<BatchId> ended, Set<Digest> view, Set<Digest> choamMembers, int maxUndecided,
                      int maxBatchBytes, UUID freshWorld) {
            this(node, created, cells, padding, seed, loads, freshRun, viewId, tick, crossings, removals, takeovers,
                 confirmed, giving, beatDue, markDue, silent, ended, view, choamMembers, maxUndecided, maxBatchBytes,
                 freshWorld, List.of(), List.of());
        }

        /** Of a node that seeds no direct world. */
        public Inputs(RunRule.NodeView node, CreatedEntities.Snapshot created, Map<String, TetreeKey<?>> cells,
                      boolean padding, List<PlacementEntry> seed, Digest loads, long freshRun, Digest viewId, long tick,
                      List<Crossing> crossings, List<String> removals, List<Takeover> takeovers, Confirmed confirmed,
                      RegionsToGive.Now giving, boolean beatDue, Batch.Mark markDue, List<Silent> silent,
                      Set<BatchId> ended, Set<Digest> view, Set<Digest> choamMembers, int maxUndecided,
                      int maxBatchBytes) {
            this(node, created, cells, padding, seed, loads, freshRun, viewId, tick, crossings, removals, takeovers,
                 confirmed, giving, beatDue, markDue, silent, ended, view, choamMembers, maxUndecided, maxBatchBytes,
                 null);
        }

        /** Of a node that loads no world, is to give no region away and wants no mark. */
        public Inputs(RunRule.NodeView node, CreatedEntities.Snapshot created, Map<String, TetreeKey<?>> cells,
                      boolean padding, List<PlacementEntry> seed, long freshRun, Digest viewId, long tick,
                      List<Crossing> crossings, List<String> removals, List<Takeover> takeovers, Confirmed confirmed,
                      boolean beatDue, List<Silent> silent, Set<BatchId> ended, Set<Digest> view,
                      Set<Digest> choamMembers, int maxUndecided, int maxBatchBytes) {
            this(node, created, cells, padding, seed, null, freshRun, viewId, tick, crossings, removals, takeovers,
                 confirmed, RegionsToGive.Now.NOTHING, beatDue, Batch.Mark.NONE, silent, ended, view, choamMembers,
                 maxUndecided, maxBatchBytes);
        }
    }

    /**
     * Moves and removals counted by why they were not proposed, or are not proposed again; an overtaken one may already
     * have taken effect. Arrivals and releases count only at the limit.
     *
     * @param mayNotRun removals asked of an entity that the node may not run: it is frozen, its state has not come, it is
     *                  held by no bubble of the node, not the node's, or the node's run is not open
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
     * @param departed entities whose removal needs no log, since they are in no map and in no undecided batch: the
     *                 caller deletes them now and lets {@link CreatedEntities#forget} forget them, with this decision's
     *                 outbox
     * @param refusals what was not proposed, or is not proposed again
     */
    public record Decision(List<Batch> submit, Outbox outbox, Batch newBatch, List<String> departed,
                           Refusals refusals) {
    }

    private SubmitRule() {
    }

    public static Decision decide(Inputs in) {
        var node = in.node();
        if (!node.hasLog()) {
            return new Decision(List.of(), node.outbox(), null, List.of(), Refusals.NONE);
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
        private final List<Removal> heldRemovals = new ArrayList<>();
        private final List<String>  departed     = new ArrayList<>();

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
            heldRemovals.addAll(outbox.heldRemovals());
            overtaken = outbox.givenUp();
        }

        Decision decide() {
            resubmit();
            open();
            boolean open = ownership.isCurrent(self, run);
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
            var next = in.node().outbox().decided(run, sequence, applications, undecided, heldRemovals);
            return new Decision(List.copyOf(submit), next, newBatch, List.copyOf(departed),
                                new Refusals(fewerThanFour, targetAbsent, targetPadding, atLimit, mayNotRun,
                                             overtaken));
        }

        /** The same batch, with the same identifier, until the map records it as applied or its run as closed. */
        private void resubmit() {
            undecided.stream()
                     .filter(b -> in.ended().contains(b.id()) && !ownership.isClosed(self, b.id().run()))
                     .forEach(submit::add);
        }

        /**
         * The first act of a run: batch 0. A closed run is replaced by a new one, which begins with nothing, as after a
         * restart: what the old run had, others may start from its backup. So what waited for the log is given up.
         */
        private void open() {
            if (ownership.isClosed(self, run)) {
                run = in.freshRun();
                sequence = 0;
                overtaken += heldRemovals.size() + undecided.stream()
                                                            .mapToInt(b -> b.moves().size() + b.removals().size())
                                                            .sum();
                undecided.clear();
                heldRemovals.clear();
            }
            if (sequence == 0 && !ownership.isCurrent(self, run)) {
                var seed = in.padding() ? List.<PlacementEntry>of() : in.seed();
                var loads = seed.isEmpty() ? null : in.loads();
                if (direct() && loads != null) {
                    throw new IllegalArgumentException("a direct world has no saves: none is loaded into one");
                }
                var batch = new Batch(maps.kind().format(), new BatchId(self, run, 0), in.padding(), seed, loads,
                                      in.viewId(), in.tick(), List.of(), List.of(), List.of(), List.of(), List.of(),
                                      RegionItems.NONE, Batch.Mark.NONE, seen(),
                                      direct() && !seed.isEmpty() ? in.freshWorld() : null);
                batch.requireOfItsFormat();
                undecided.add(batch);
                submit.add(batch);
                sequence = 1;
            }
        }

        /** What rule 5 may take as safe: see {@link Inputs#confirmed}. A run has no backup before it is open. */
        private long seen() {
            return in.confirmed() == null ? maps.height() : sequence == 0 ? 0 : in.confirmed().height();
        }

        /** Held removals that are no longer this node's to propose: another version, or an entity that is not its own. */
        private void dropStale() {
            int held = heldRemovals.size();
            heldRemovals.removeIf(r -> r.version() != ownership.version(r.entityId())
                                       || !ownership.owned(r.entityId())
                                                    .map(e -> e.owner().equals(self))
                                                    .orElseGet(() -> mine(r.entityId())));
            overtaken += held - heldRemovals.size();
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
         * The removal of an entity that this node may run. An entity with an undecided removal refuses another, and so
         * does one whose state has not come (RDR-025, "The entity between proposal
         * and decision").
         */
        private Optional<Removal> removal(String entityId) {
            if (!runs(entityId)) {
                mayNotRun++;
                return Optional.empty();
            }
            return Optional.of(new Removal(entityId, ownership.version(entityId), leaves(entityId), 0));
        }

        /** The distance limit is left out: an entity that stands at it has a move undecided, and can be removed. */
        private RunRule.Verdict verdict(String entityId, TetreeKey<?> cell) {
            return RunRule.mayRun(entityId, in.created().contains(entityId), cell, false, in.node());
        }

        /** The region that a move or a removal takes the entity out of: the map's, or else the one that it stands in. */
        private UUID leaves(String entityId) {
            return ownership.owned(entityId)
                            .map(OwnershipMap.Owned::bubble)
                            .or(() -> Optional.ofNullable(in.cells().get(entityId))
                                              .flatMap(maps.placement()::covering)
                                              .map(PlacementEntry::bubble))
                            .orElse(null);
        }

        private long epoch(UUID region) {
            return maps.placement().hosting(region).orElseThrow().epoch();
        }

        private Move move(String entityId, UUID target, EntityState state) {
            var region = leaves(entityId);
            return new Move(entityId, ownership.version(entityId), region, epoch(region), target, state);
        }

        /** Whether the owner may propose a move of it: none is undecided, and the map does not wait for its state. */
        private boolean movable(String entityId) {
            return ownership.awaited(entityId).isEmpty() && !in.node()
                                                               .outbox()
                                                               .moves(entityId, ownership.version(entityId), maps);
        }

        /** Whether an undecided batch, one of this decision's included, moves the entity as the map has it. */
        private boolean moveUndecided(String entityId) {
            var version = ownership.version(entityId);
            return undecided.stream()
                            .flatMap(b -> b.moves().stream())
                            .anyMatch(m -> m.version() == version && m.entityId().equals(entityId));
        }

        /** The owner has the states: no undecided batch says so yet. */
        private List<Arrival> arrivals() {
            var said = undecided.stream().flatMap(b -> b.arrivals().stream()).collect(Collectors.toSet());
            var arrivals = new ArrayList<Arrival>();
            for (var id : ownership.waiting()) {
                var entry = ownership.owned(id).orElseThrow();
                // most of what waits is other nodes'
                if (entry.owner().equals(self) && RunRule.hosts(entry.bubble(), in.node())
                    && in.node().regions().has(entry.bubble(), maps.placement().hosting(entry.bubble()).orElseThrow())
                    && in.node().states().arrived(id, entry.awaited())) {
                    var arrival = new Arrival(id, entry.awaited().version());
                    if (!said.contains(arrival)) {
                        arrivals.add(arrival);
                    }
                }
            }
            return arrivals;
        }

        /** What this node owes and has lost: no undecided batch says so yet. */
        private List<Release> releases() {
            var said = undecided.stream().flatMap(b -> b.releases().stream()).collect(Collectors.toSet());
            var releases = new ArrayList<Release>();
            for (var id : ownership.waiting()) {
                var wait = ownership.awaited(id).orElseThrow();
                if (wait.from().equals(self) && wait.run() == run && !in.node().states().holds(id, wait)) {
                    var release = new Release(id, wait.version());
                    if (!said.contains(release)) {
                        releases.add(release);
                    }
                }
            }
            return releases;
        }

        /** The nodes that are silent: no undecided batch says so yet. */
        private List<Silent> silent() {
            var said = undecided.stream().flatMap(b -> b.silent().stream()).collect(Collectors.toSet());
            return in.silent().stream().filter(s -> !said.contains(s)).toList();
        }

        /**
         * In a direct world, the backup that the new batch is to say: the maps lack it and would take it, and no
         * undecided batch says it. Else null.
         */
        private BackupName toConfirm() {
            var candidate = in.confirmed();
            if (candidate == null || candidate.name() == null) {
                return null;
            }
            long tick = candidate.name().tick();
            var had = maps.ownership().confirmed(self, run).filter(n -> n.tick() >= tick).isPresent();
            var said = undecided.stream()
                                .map(b -> b.regions().confirmed())
                                .anyMatch(n -> n != null && n.tick() >= tick);
            var refused = maps.refusalOfKeepers(self, candidate.keepers()).isPresent();
            return had || said || refused ? null : candidate.name();
        }

        private boolean inTheMaps(BackupName backup) {
            return maps.ownership().confirmed(self, run).equals(Optional.of(backup));
        }

        /**
         * The same in a direct world: an arrival rests on a backup, so it goes with the one that the batch says, or
         * after the maps have taken that one, and only for a region that the backup has at its present epoch.
         */
        private List<RegionArrival> regionArrivalsOnABackup() {
            var candidate = in.confirmed();
            if (candidate == null || candidate.name() == null || toConfirm() == null && !inTheMaps(candidate.name())) {
                return List.of();
            }
            var said = undecided.stream()
                                .flatMap(b -> b.regions().arrivals().stream())
                                .map(a -> Map.entry(a.region(), a.epoch()))
                                .collect(Collectors.toSet());
            return candidate.arrivals(maps)
                            .stream()
                            .filter(a -> !said.contains(Map.entry(a.region(), a.epoch())))
                            .toList();
        }

        /** The regions whose state this node has, and a confirmed backup of its own: no undecided batch says so yet. */
        private List<RegionArrival> regionArrivals() {
            if (direct()) {
                return regionArrivalsOnABackup();
            }
            var said = undecided.stream().flatMap(b -> b.regions().arrivals().stream()).collect(Collectors.toSet());
            return in.node()
                     .regions()
                     .arrived(maps, run)
                     .stream()
                     .filter(a -> in.confirmed() == null || Long.valueOf(a.epoch())
                                                                .equals(in.confirmed().regions().get(a.region())))
                     .filter(a -> !said.contains(a))
                     .toList();
        }

        /** The takeovers asked for, of runs that no undecided batch takes over. */
        private List<Takeover> takeovers() {
            var said = undecided.stream()
                                .flatMap(b -> b.regions().takeovers().stream())
                                .map(t -> new BatchId(t.node(), t.run(), 0))
                                .collect(Collectors.toSet());
            return in.takeovers().stream().filter(t -> !said.contains(new BatchId(t.node(), t.run(), 0))).toList();
        }

        /** The stops asked for, one for a region, of regions for which no undecided batch asks. */
        private List<RegionStop> stops() {
            var said = undecided.stream()
                                .flatMap(b -> b.regions().stops().stream())
                                .map(RegionStop::region)
                                .collect(Collectors.toSet());
            return in.stops().stream().filter(s -> said.add(s.region())).toList();
        }

        /** The operator's restarts, one for a region, of regions for which no undecided batch holds one. */
        private List<RegionRestart> restarts() {
            var said = undecided.stream()
                                .flatMap(b -> b.regions().restarts().stream())
                                .map(RegionRestart::region)
                                .collect(Collectors.toSet());
            return in.restarts().stream().filter(r -> said.add(r.region())).toList();
        }

        /**
         * On the operator's command, one item for each region that is still placed on a node that he names and that has
         * never opened a run, but for the regions of which an undecided batch holds an item. The new hosts are shared out
         * as in a takeover, among the nodes in the view that can get regions; with none there, there is nothing to say.
         */
        private List<UnopenedTakeover> unopened() {
            if (in.absent().isEmpty()) {
                return List.of();
            }
            var placement = maps.placement();
            var said = undecided.stream()
                                .flatMap(b -> b.regions().unopened().stream())
                                .map(UnopenedTakeover::region)
                                .collect(Collectors.toSet());
            var regions = placement.unopened()
                                   .stream()
                                   .filter(r -> in.absent().contains(placement.get(r).orElseThrow().node())
                                                && !said.contains(r))
                                   .toList();
            var receivers = Takeovers.receivers(maps, in.view());
            if (regions.isEmpty() || receivers.isEmpty()) {
                return List.of();
            }
            var shares = Takeovers.share(regions, maps, receivers);
            return regions.stream()
                          .map(r -> new UnopenedTakeover(r, placement.get(r).orElseThrow().node(), epoch(r),
                                                         shares.get(r)))
                          .toList();
        }

        private boolean direct() {
            return maps.kind() == WorldKind.DIRECT;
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
         * A target whose host left the view: the source takes its entities back through the log. Not counted as the
         * tick's new batch.
         */
        private void withdraw() {
            var moves = new LinkedHashMap<String, Move>();
            var outbox = in.node().outbox();
            // Entities with an undecided move, at their current version, to a region whose host is there.
            var goingSomewhere = undecided.stream()
                                          .flatMap(b -> b.moves().stream())
                                          .filter(m -> m.version() == ownership.version(m.entityId()) && isThere(m))
                                          .map(Move::entityId)
                                          .collect(Collectors.toSet());
            for (var batch : undecided) {
                for (var move : batch.moves()) {
                    if (isThere(move) || move.version() != ownership.version(move.entityId()) || !mine(move.entityId())
                        || outbox.isOvertaken(batch.id(), move.entityId())
                        || goingSomewhere.contains(move.entityId())) {
                        continue;
                    }
                    var cell = in.cells().get(move.entityId());
                    var entry = cell == null ? Optional.<PlacementEntry>empty() : maps.placement().covering(cell);
                    if (entry.filter(e -> RunRule.hosts(e.bubble(), in.node())).isPresent()) {
                        moves.put(move.entityId(), move(move.entityId(), entry.get().bubble(), move.state()));
                    }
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
                add(cut, List.of(), List.of(), List.of(), List.of(), RegionItems.NONE, Batch.Mark.NONE);
            }
        }

        /** Whether the region that the move goes to has a host that is in the view, or this node as its host. */
        private boolean isThere(Move move) {
            return maps.placement()
                       .get(move.targetBubble())
                       .filter(e -> e.node().equals(self) || in.view().contains(e.node()))
                       .isPresent();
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
            var gone = new TreeSet<>(in.node().states().removed());
            gone.addAll(in.node().regions().removed());
            for (var entityId : gone) {
                // Removed at its source. The removal ends the wait: an arrival before it could be the last that is heard
                // of this node, and the entity would come back from the snapshot.
                var version = ownership.version(entityId);
                if (!in.node().outbox().freezes(entityId, version, maps) && RunRule.hosts(leaves(entityId), in.node())
                    && named.add(entityId)) {
                    removals.add(new Removal(entityId, version, leaves(entityId), 0));
                }
            }
            heldRemovals.clear();
            // One whose entity has a move undecided waits for the outcome: decided after that move it would be skipped,
            // and the entity would come back at the target. One that never moved leaves without the log.
            removals.removeIf(r -> {
                if (moveUndecided(r.entityId())) {
                    heldRemovals.add(r);
                    return true;
                }
                if (r.version() == 0) {
                    departed.add(r.entityId());
                    return true;
                }
                return false;
            });
            removals.replaceAll(r -> {
                var region = leaves(r.entityId());
                return new Removal(r.entityId(), r.version(), region, epoch(region));
            });
            var arrivals = arrivals();
            var releases = releases();
            var regionArrivals = regionArrivals();
            var takeovers = takeovers();
            var stops = stops();
            var restarts = restarts();
            var unopened = unopened();
            var given = in.giving().move() != null && proposable(in.giving().move().target()) ? in.giving().move() : null;

            var moves = new ArrayList<Move>();
            // In one batch the move of an entity counts before that of its target region. The state of the region is what
            // the node had before the batch, without the entity, so that move waits for the next one.
            var going = given == null ? Set.<UUID>of()
                                      : given.regions().stream().map(RegionMove.Given::region).collect(Collectors.toSet());
            for (var crossing : in.crossings()) {
                if (!named.contains(crossing.entityId()) && !going.contains(crossing.targetBubble())) {
                    crossingMove(crossing).ifPresent(m -> {
                        named.add(m.entityId());
                        moves.add(m);
                    });
                }
            }

            if (limited) {
                atLimit += removals.size() + arrivals.size() + releases.size() + regionArrivals.size()
                           + takeovers.size() + stops.size() + restarts.size() + unopened.size()
                           + (given == null ? 0 : 1) + moves.size();
                heldRemovals.addAll(removals);
                return null;
            }

            // Cut at the size limit, which regions do not count against: a takeover names all of a run's at once, and so do
            // the items of a node that never opened. Arrivals and releases that are left out are found in the map again.
            var silent = silent();
            var bytes = silent.stream().mapToInt(OwnershipCodec::sizeOf).sum();
            var takenRemovals = new ArrayList<Removal>();
            var takenMoves = new ArrayList<Move>();
            boolean full = false;
            for (var removal : removals) {
                bytes += OwnershipCodec.sizeOf(removal);
                full |= !takenRemovals.isEmpty() && bytes > in.maxBatchBytes();
                (full ? heldRemovals : takenRemovals).add(removal);
            }
            var takenArrivals = new ArrayList<Arrival>();
            for (var arrival : arrivals) {
                bytes += OwnershipCodec.sizeOf(arrival);
                full |= !(takenRemovals.isEmpty() && takenArrivals.isEmpty()) && bytes > in.maxBatchBytes();
                if (!full) {
                    takenArrivals.add(arrival);
                }
            }
            var takenReleases = new ArrayList<Release>();
            for (var release : releases) {
                bytes += OwnershipCodec.sizeOf(release);
                full |= !(takenRemovals.isEmpty() && takenArrivals.isEmpty() && takenReleases.isEmpty())
                        && bytes > in.maxBatchBytes();
                if (!full) {
                    takenReleases.add(release);
                }
            }
            var mark = undecided.stream().allMatch(b -> b.mark() == Batch.Mark.NONE) ? in.markDue() : Batch.Mark.NONE;
            boolean settling = !(takenRemovals.isEmpty() && takenArrivals.isEmpty() && takenReleases.isEmpty());
            for (var move : moves) {
                bytes += OwnershipCodec.sizeOf(move);
                full |= (settling || !takenMoves.isEmpty()) && bytes > in.maxBatchBytes();
                if (!full) {
                    takenMoves.add(move);
                }
            }
            // The log of a direct world takes a confirmation only with its keepers, and waits for it: it is reason
            // enough for a batch. In a logged world the name goes along with a batch that there is for something else.
            var said = direct() ? toConfirm() : null;
            if (!settling && takenMoves.isEmpty() && silent.isEmpty() && regionArrivals.isEmpty() && takeovers.isEmpty()
                && stops.isEmpty() && restarts.isEmpty() && unopened.isEmpty() && given == null && !in.beatDue()
                && mark == Batch.Mark.NONE && said == null && !tombstoneWaits()) {
                return null;
            }
            var name = direct() ? said : in.confirmed() == null ? null : in.confirmed().name();
            return add(takenMoves, takenRemovals, takenArrivals, takenReleases, silent,
                       new RegionItems(name, said == null ? Keepers.NONE : in.confirmed().keepers(), regionArrivals,
                                       given, takeovers, stops, restarts, unopened), mark);
        }

        private Optional<Move> crossingMove(Crossing crossing) {
            if (!runs(crossing.entityId()) || !movable(crossing.entityId())) {
                return Optional.empty();
            }
            var entry = maps.placement().get(crossing.targetBubble());
            if (entry.isEmpty() || entry.get().node().equals(self) && !crossesAClosedBorder(crossing)
                || !proposable(entry.get().node())) {
                return Optional.empty();
            }
            return Optional.of(move(crossing.entityId(), crossing.targetBubble(), crossing.state()));
        }

        /** Whether it goes from one region of this node to another, and one of them is to be given away. */
        private boolean crossesAClosedBorder(Crossing crossing) {
            var target = crossing.targetBubble();
            var closed = in.giving().closed();
            var from = maps.placement().covering(in.cells().get(crossing.entityId())).map(PlacementEntry::bubble);
            return (closed.contains(target) || from.filter(closed::contains).isPresent())
                   && !target.equals(leaves(crossing.entityId())) && RunRule.hosts(target, in.node())
                   && in.node().regions().has(target, maps.placement().hosting(target).orElseThrow());
        }

        /**
         * A tombstone is dropped only after every run that has a region, or that a region's state is awaited from, has a
         * batch whose {@code seen} is at or above the removal (rule 5). Such a batch is wanted of this node if it can make
         * one now, and unless one is on its way: an undecided one, or one the log has decided above a lower sequence that
         * it has not, which the map counts when the gap closes.
         */
        private boolean tombstoneWaits() {
            var height = ownership.highestTombstone();
            if (height.isEmpty() || seen() < height.getAsLong()
                || maps.placement().hostedBy(self, run).isEmpty() && maps.placement().awaitedFrom(self, run).isEmpty()) {
                return false;
            }
            long removal = height.getAsLong();
            boolean decided = ownership.node(self)
                                       .filter(state -> state.run() == run)
                                       .map(state -> state.appliedThroughSeen() >= removal
                                                     || state.above().values().stream().anyMatch(seen -> seen >= removal))
                                       .orElse(false);
            return !decided && undecided.stream().noneMatch(b -> b.id().run() == run && b.seen() >= removal);
        }

        private Batch add(List<Move> moves, List<Removal> removals, List<Arrival> arrivals, List<Release> releases,
                          List<Silent> silent, RegionItems regions, Batch.Mark mark) {
            var batch = new Batch(maps.kind().format(), new BatchId(self, run, sequence), false, List.of(), null,
                                  in.viewId(), in.tick(), moves, removals, arrivals, releases, silent, regions, mark,
                                  seen());
            batch.requireOfItsFormat();
            sequence++;
            undecided.add(batch);
            submit.add(batch);
            return batch;
        }
    }
}
