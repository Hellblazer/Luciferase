/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * What a node has submitted or still has to submit. It is the node's own and is lost when the node stops; the two maps
 * are the log's. Immutable: {@link SubmitRule} returns the next one. Two are equal when their parts are.
 * <p>
 * A move or removal is taken up for one entity as the map then has it. A node is to mint its identifiers and use each
 * once ({@link CreatedEntities}); a node that breaks that rule can use one again once its tombstone is dropped, and the
 * next entity of it can have the same version and owner. So an item names what it was taken up for only for as long as
 * the map's entry for the identifier stands. The outbox is told when an entry changes:
 * by the effects of each applied batch ({@link #report}) and, where a checkpoint delivers none, by the maps before and
 * after it ({@link #restored}). From then on the item is overtaken. One that is held is given up at once. One in an
 * undecided batch is marked: the batch is still submitted until it is decided, but the item is not taken out of it to
 * be proposed again if its run closes, and no withdrawal is made for it. {@link SubmitRule} counts what is given up in
 * {@link SubmitRule.Refusals#overtaken}.
 * <p>
 * Two changes do not overtake a removal that is held because a move of its entity is undecided. If the move gives the
 * entity away, {@link HandoverStates} hands the removal on. If it is a withdrawal, the entity is still the node's, one
 * version higher, and the removal follows it. Arrivals and releases are not kept here: {@link SubmitRule} reads from the
 * maps what is due, so one whose wait has ended is not made again.
 * <p>
 * A class rather than a record, for the index of {@link #freezes}: a node asks it of every entity, every tick.
 */
public final class Outbox {

    /** A move or removal of an entity at a version that waits: in {@code batch}, or held for the next one. */
    private record Waiting(long version, BatchId batch, boolean removal) {
    }

    /** The move or removal of an entity in an undecided batch, whose entry in the map has changed since. */
    private record Overtaken(BatchId batch, String entityId) {
    }

    private final long                       run;
    private final long                       nextSequence;
    private final long                       reports;
    private final List<Batch>                undecided;
    private final List<Move>                 heldMoves;
    private final List<Removal>              heldRemovals;
    private final Set<Overtaken>             overtaken;
    private final int                        givenUp;
    private final Map<String, List<Waiting>> waiting;

    /**
     * @param run          the node's run, a random value chosen when it started (and again when a run is closed)
     * @param nextSequence the sequence of the next batch of that run; 0 before its batch 0 is made
     * @param reports      how many applied batches the node has told this outbox of, to be compared with
     *                     {@link OwnershipMaps#applications}
     * @param undecided    batches that the node did not yet know as applied or closed when it last decided, in the
     *                     order they were made. A closed run's stay until the new run opens
     * @param heldMoves    moves of a closed run's batches that have not gone into a batch of the new run
     * @param heldRemovals removals that are not in a batch yet: of an entity with an undecided move, held back at the
     *                     limit, cut for size, or taken out of a closed run's batch
     */
    public Outbox(long run, long nextSequence, long reports, List<Batch> undecided, List<Move> heldMoves,
                  List<Removal> heldRemovals) {
        this(run, nextSequence, reports, undecided, heldMoves, heldRemovals, Set.of(), 0);
    }

    private Outbox(long run, long nextSequence, long reports, List<Batch> undecided, List<Move> heldMoves,
                   List<Removal> heldRemovals, Set<Overtaken> overtaken, int givenUp) {
        this.run = run;
        this.nextSequence = nextSequence;
        this.reports = reports;
        this.undecided = List.copyOf(undecided);
        this.heldMoves = List.copyOf(heldMoves);
        this.heldRemovals = List.copyOf(heldRemovals);
        this.overtaken = Collections.unmodifiableSet(overtaken);
        this.givenUp = givenUp;
        this.waiting = new HashMap<>();
        for (var batch : this.undecided) {
            batch.moves().forEach(m -> index(m.entityId(), m.version(), batch.id(), false));
            batch.removals().forEach(r -> index(r.entityId(), r.version(), batch.id(), true));
        }
        this.heldMoves.forEach(m -> index(m.entityId(), m.version(), null, false));
        this.heldRemovals.forEach(r -> index(r.entityId(), r.version(), null, true));
    }

    private void index(String entityId, long version, BatchId batch, boolean removal) {
        waiting.computeIfAbsent(entityId, id -> new ArrayList<>(1)).add(new Waiting(version, batch, removal));
    }

    /** The same batches and held items, their index shared, with another count of reports. */
    private Outbox(Outbox from, long reports) {
        this.run = from.run;
        this.nextSequence = from.nextSequence;
        this.reports = reports;
        this.undecided = from.undecided;
        this.heldMoves = from.heldMoves;
        this.heldRemovals = from.heldRemovals;
        this.overtaken = from.overtaken;
        this.givenUp = from.givenUp;
        this.waiting = from.waiting;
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
     * This outbox after the node applied a batch to its maps: {@code id} is the batch and {@code result} what
     * {@link OwnershipMaps#apply} answered for it. The node reports every batch it applies, its own or not and with or
     * without effect, and has reported them all when it asks {@link SubmitRule} again. A block holds any number of
     * batches, none included, so the reports are counted and no height is compared.
     * <p>
     * A batch of the node's that took effect leaves the undecided batches. The map answers for its current run only,
     * so a run that a later block closes would otherwise leave the batch among the undecided, to be proposed again:
     * and an entity that has since been removed, and forgotten, would come back.
     * <p>
     * What waits for an entity that the batch moved or removed is overtaken: its entry has changed. The end of a wait
     * alone overtakes nothing, since the entity has the owner and the version it had.
     */
    public Outbox report(BatchId id, ApplyResult result) {
        var rest = undecided;
        if (result.status() == ApplyResult.Status.APPLIED && undecided.stream().anyMatch(b -> b.id().equals(id))) {
            rest = undecided.stream().filter(b -> !b.id().equals(id)).toList();
        }
        var changed = new HashSet<String>();
        Stream.concat(result.moved().stream().map(m -> m.move().entityId()),
                      result.removed().stream().map(ApplyResult.Removed::entityId))
              .filter(waiting::containsKey)
              .forEach(changed::add);
        // Of the held removals, those that a move of the node's own takes along, and whether to where it is.
        var following = new HashMap<String, Move>();
        for (var moved : result.moved()) {
            var move = moved.move();
            if (move.sourceRun() == null && holdsRemoval(move.entityId(), move.version())) {
                following.put(move.entityId(), move);
            }
        }
        return after(rest, reports + 1, changed, following);
    }

    /**
     * This outbox after the node's maps {@code before} were replaced by a checkpoint's, {@code after}. {@code before}
     * has every batch applied that has been reported; {@code after} is the restored maps before any batch is applied to
     * them, and the reports from here on are counted from its {@link OwnershipMaps#applications}. A checkpoint does not
     * say which batches of a closed run took effect; what they did is in the node's stores, which the node brings to
     * what the restored maps hold ({@link SubmitRule}) and which {@link SubmitRule} asks before it proposes anything
     * again.
     * <p>
     * It delivers no effects either. What waits for an entity whose entry differs between the two maps, its tombstone
     * included, is overtaken; a wait that began or ended is no difference here. That includes what the item's own batch
     * did, if that took effect unseen. Two entities of one identifier that leave the same entry cannot be told apart.
     * <p>
     * Every report of a batch applied before the restore is passed before this call. One passed after it is counted
     * against the new maps, and {@link SubmitRule#decide} throws until another restore.
     */
    public Outbox restored(OwnershipMaps before, OwnershipMaps after) {
        var was = before.ownership();
        var now = after.ownership();
        var changed = new HashSet<String>();
        waiting.keySet()
               .stream()
               .filter(id -> !was.owned(id).map(e -> e.waitingFor(null)).equals(
               now.owned(id).map(e -> e.waitingFor(null))) || !was.tombstone(id).equals(now.tombstone(id)))
               .forEach(changed::add);
        return after(undecided, after.applications(), changed, Map.of());
    }

    /**
     * This outbox with the undecided batches {@code rest} and {@code reportsNow} reports, after the entries of the
     * entities {@code changed} have changed. The held removals of those in {@code following} go where the move went.
     */
    private Outbox after(List<Batch> rest, long reportsNow, Set<String> changed, Map<String, Move> following) {
        if (changed.isEmpty() && rest == undecided) {
            return new Outbox(this, reportsNow);
        }
        var moves = heldMoves.stream().filter(m -> !changed.contains(m.entityId())).toList();
        var removals = new ArrayList<Removal>();
        int dropped = heldMoves.size() - moves.size();
        for (var removal : heldRemovals) {
            var move = following.get(removal.entityId());
            if (!changed.contains(removal.entityId())) {
                removals.add(removal);
            } else if (move == null || move.version() != removal.version()) {
                dropped++;
            } else if (move.target().equals(move.source())) {
                removals.add(new Removal(removal.entityId(), removal.version() + 1));
            }
        }
        return new Outbox(run, nextSequence, reportsNow, rest, moves, removals, marks(rest, changed),
                          givenUp + dropped);
    }

    /**
     * The items of {@code batches} that are marked, and those of the entities {@code changed}. The set keeps the order
     * of the batches, so that equal outboxes print alike.
     */
    private Set<Overtaken> marks(List<Batch> batches, Set<String> changed) {
        var marks = new LinkedHashSet<Overtaken>();
        for (var batch : batches) {
            Stream.concat(batch.moves().stream().map(Move::entityId), batch.removals().stream().map(Removal::entityId))
                  .filter(id -> changed.contains(id) || isOvertaken(batch.id(), id))
                  .forEach(id -> marks.add(new Overtaken(batch.id(), id)));
        }
        return marks;
    }

    /**
     * The outbox that {@link SubmitRule} remembers after a decision: the marks of the batches that are still undecided
     * stay, and what was given up has been counted.
     */
    Outbox decided(long run, long nextSequence, long reports, List<Batch> undecided, List<Move> heldMoves,
                   List<Removal> heldRemovals) {
        return new Outbox(run, nextSequence, reports, undecided, heldMoves, heldRemovals, marks(undecided, Set.of()),
                          0);
    }

    /** Whether the item of the entity in the undecided batch is overtaken. */
    boolean isOvertaken(BatchId batch, String entityId) {
        return !overtaken.isEmpty() && overtaken.contains(new Overtaken(batch, entityId));
    }

    /** How many held items have been given up since the last decision. */
    int givenUp() {
        return givenUp;
    }

    public long run() {
        return run;
    }

    public long nextSequence() {
        return nextSequence;
    }

    public long reports() {
        return reports;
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
     * Whether a removal of the entity at {@code version} is waiting for the log, which stops the entity: in an undecided
     * batch that the map does not record as applied, or held for a later one. A held removal is not yet in a batch and
     * freezes the entity all the same, because the behaviour already asked for it.
     * <p>
     * An overtaken item in an undecided batch still counts, here and in {@link #moves}: the batch is in flight, and the
     * log goes by identifier, version and owner.
     */
    public boolean freezes(String entityId, long version, OwnershipMaps maps) {
        return waits(entityId, version, maps, true);
    }

    /**
     * Whether a move of the entity at {@code version} is waiting for the log, in a batch or held. It does not stop the
     * entity, but another one is not proposed, and the entity runs no further than the distance limit.
     */
    public boolean moves(String entityId, long version, OwnershipMaps maps) {
        return waits(entityId, version, maps, false);
    }

    private boolean waits(String entityId, long version, OwnershipMaps maps, boolean removal) {
        for (var item : waiting.getOrDefault(entityId, List.of())) {
            if (item.removal() == removal && item.version() == version
                && (item.batch() == null || !maps.ownership().isApplied(item.batch()))) {
                return true;
            }
        }
        return false;
    }

    /** Whether a removal of the entity at {@code version} is held and in no batch. */
    boolean holdsRemoval(String entityId, long version) {
        return waiting.getOrDefault(entityId, List.of())
                      .stream()
                      .anyMatch(i -> i.removal() && i.batch() == null && i.version() == version);
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof Outbox o && run == o.run && nextSequence == o.nextSequence
               && reports == o.reports && undecided.equals(o.undecided) && heldMoves.equals(o.heldMoves)
               && heldRemovals.equals(o.heldRemovals) && overtaken.equals(o.overtaken) && givenUp == o.givenUp;
    }

    @Override
    public int hashCode() {
        return Objects.hash(run, nextSequence, reports, undecided, heldMoves, heldRemovals, overtaken, givenUp);
    }

    @Override
    public String toString() {
        return "Outbox[run=" + run + ", nextSequence=" + nextSequence + ", reports=" + reports + ", undecided="
               + undecided + ", heldMoves=" + heldMoves + ", heldRemovals=" + heldRemovals + ", overtaken="
               + overtaken + ", givenUp=" + givenUp + "]";
    }
}
