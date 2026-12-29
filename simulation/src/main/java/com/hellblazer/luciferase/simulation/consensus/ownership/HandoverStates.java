/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;

/**
 * The states that travel beside the log (RDR-025, "The state message"): those of the entities this node gave away, held
 * and sent again for as long as its map waits for them, and those it has received. They decide nothing. Who owns an
 * entity and whether its state is still awaited is read from the {@link OwnershipMap}, and what is lost with this object,
 * in a crash, is made up for by a {@link Release}.
 * <p>
 * What the caller does with it, on the thread that decides:
 * <ol>
 * <li>For each applied batch, in order, it calls {@link #applied} with the entities as they are, before it carries out
 * the batch's effects on its stores and before it reports the batch to its {@link Outbox}.</li>
 * <li>For each message it calls {@link #receive}, with the member digest of the sender's TLS identity.</li>
 * <li>Then it calls {@link #takeUp} and writes each state returned over the entity in its store, or puts the entity there
 * if the store has none. From then on {@link RunRule} lets the entity run. Not for a state that is
 * {@link HandoverState#removed() removed}: there is nothing to write, the entity does not run, and {@link SubmitRule}
 * submits its removal.</li>
 * <li>It sends what {@link #toSend} returns, again and again. How often is its own choice.</li>
 * </ol>
 * Between a move that makes this node the owner and {@link #takeUp}, the entity in the store is the snapshot from the
 * map, and does not run. A {@link Release} lets it run from there, and a state that has come and was not taken up by then
 * is dropped.
 * <p>
 * A message is known by entity, version and sender, which name one state because an identifier is used once
 * ({@link CreatedEntities}). Where a caller breaks that rule, a message of the identifier's earlier entity that comes
 * very late can be taken for the later one's.
 * <p>
 * A message for a move that the map does not show yet is kept whoever sends it, and there is no bound on how many: the
 * caller takes messages only from members of its view. The exception is a message about one of the last
 * {@link #REMOVALS_REMEMBERED} entities that this node saw leave the world: once a tombstone is dropped the map has
 * nothing of its entity, and a late copy of a message about it would read as an early one.
 * <p>
 * Not thread-safe.
 */
public final class HandoverStates {

    /** How many of the identifiers that it saw removed a node remembers, the latest ones. */
    static final int REMOVALS_REMEMBERED = 4096;

    /** A state to send, and the owner to send it to. */
    public record Send(Digest target, HandoverState message) {
    }

    /**
     * A state this node has taken up as the owner.
     *
     * @param entry   the version of the map's entry then
     * @param removed whether the state said that the entity left the world
     */
    private record Taken(OwnershipMap.Wait awaited, long entry, boolean removed) {
    }

    private final Digest                                   self;
    private final TreeMap<String, HandoverState>           held     = new TreeMap<>();
    /** By entity and sender: until the move is applied nobody can tell which sender owes the state. */
    private final Map<String, Map<Digest, HandoverState>>  received = new TreeMap<>();
    private final TreeMap<String, Taken>                   taken    = new TreeMap<>();
    /** The identifiers last seen removed, the oldest first: at most {@link #REMOVALS_REMEMBERED}. */
    private final LinkedHashSet<String>                    gone     = new LinkedHashSet<>();
    /** Whether a run of this node has opened since it started. Until then its stores have nothing but snapshots. */
    private       boolean                                  opened;
    /**
     * The entities whose entry in the map, or whose state here, may have changed since the last {@link #takeUp}: it looks
     * at no others. One batch changes few of the entities, and a node applies many batches in a row when it catches up.
     */
    private final TreeSet<String>                          changed  = new TreeSet<>();
    /** Whether the next {@link #takeUp} has to look at all: the first one, one after a checkpoint, or a change of hosts. */
    private       boolean                                  allChanged = true;

    /** The regions that changed hands since the last {@link #takeUp}: what was taken up in them before is void. */
    private final HashSet<UUID>                            regions  = new HashSet<>();

    /** @param self the node's member digest */
    public HandoverStates(Digest self) {
        this.self = Objects.requireNonNull(self, "self");
    }

    /**
     * An independent copy: what is held, received, taken up and remembered as removed. What the collections hold is not
     * changed once made and is shared.
     */
    HandoverStates copy() {
        var copy = new HandoverStates(self);
        copy.held.putAll(held);
        received.forEach((id, from) -> {
            var states = new TreeMap<Digest, HandoverState>(OwnershipMap.NODE_ORDER);
            states.putAll(from);
            copy.received.put(id, states);
        });
        copy.taken.putAll(taken);
        copy.gone.addAll(gone);
        copy.opened = opened;
        copy.changed.addAll(changed);
        copy.allChanged = allChanged;
        copy.regions.addAll(regions);
        return copy;
    }

    /**
     * The node applied a batch. An entity that the batch gave away stops here: its state is held for sending, or the
     * mark "removed" if its removal waited for the move.
     * <p>
     * That holds once the node has opened a run. A node that starts again first applies moves that it made before, and
     * what its stores have of those entities then comes from earlier snapshots: it has lost them.
     *
     * @param batch   the batch
     * @param result  what {@link OwnershipMaps#apply} answered
     * @param outbox  the node's, before the batch is reported to it
     * @param current the state of an entity in the node's stores, before the batch's effects; null if it is in none
     */
    public void applied(BatchId batch, ApplyResult result, Outbox outbox, Function<String, EntityState> current) {
        opened |= result.status() == ApplyResult.Status.APPLIED && batch.node().equals(self)
                  && batch.run() == outbox.run();
        result.removed().forEach(removed -> {
            remember(removed.entityId());
            changed.add(removed.entityId());
        });
        result.moved().forEach(moved -> changed.add(moved.move().entityId()));
        result.settled().forEach(settled -> changed.add(settled.entityId()));
        changed.addAll(result.dropped());
        // The entities of a region that changed hands have another owner, and no move of theirs says so. If it is this
        // node again, its stores are built anew, and the states that came for them are to be written over the snapshots.
        result.regions().stream().filter(ApplyResult.RegionChange::moved).forEach(r -> regions.add(r.region()));
        allChanged |= !regions.isEmpty();
        for (var moved : result.moved()) {
            var id = moved.move().entityId();
            var wait = moved.now().awaited();
            // One that goes to a region of the node's earlier run is the node's own, and awaited from itself.
            if (wait == null) {
                continue;
            }
            taken.remove(id);
            if (opened && wait.from().equals(self) && wait.run() == outbox.run()) {
                hold(id, wait.version(), outbox.holdsRemoval(id, moved.move().version()), current.apply(id));
            }
        }
    }

    /**
     * The node's maps {@code before} were replaced by a checkpoint's, {@code after}, which delivers no effects. The node
     * calls this before it brings its stores to the new maps. An entity whose state they now wait for this node to send
     * is held, if a store still has it. Not for a wait that {@code before} had already: a node that had that state holds
     * it, so what one that does not has in its stores is a copy of a snapshot, and it releases the entity.
     *
     * @param outbox  the node's, before it is told of the restore
     * @param current as in {@link #applied}
     */
    public void restored(OwnershipMaps before, OwnershipMaps after, Outbox outbox,
                         Function<String, EntityState> current) {
        var now = after.ownership();
        for (var id : now.waiting()) {
            var entry = now.owned(id).orElseThrow();
            var wait = entry.awaited();
            if (!wait.from().equals(self) || wait.run() != outbox.run()) {
                continue;
            }
            var had = taken.get(id);
            if (had != null && wait.equals(had.awaited())) {
                // The node has run it on from the state it took up, so what it has now is what it owes. That is so also
                // where the entity is its own again: the store is about to be built from the snapshot, and takeUp
                // writes the held state over it.
                hold(id, wait.version(), had.removed(), current.apply(id));
            } else if (opened && !wait.equals(before.ownership().awaited(id).orElse(null)) && !holds(id, wait)) {
                hold(id, wait.version(), outbox.holdsRemoval(id, wait.version() - 1), current.apply(id));
            }
        }
        // An entity whose entry has changed is built again from the snapshot, so its state is to be taken up again. One
        // that left the world stays marked for as long as it is this node's at the same version.
        taken.entrySet().removeIf(e -> !e.getValue().removed()
                                       && !before.ownership().owned(e.getKey()).equals(now.owned(e.getKey())));
        after.placement()
             .entries()
             .stream()
             .map(PlacementEntry::bubble)
             .filter(r -> before.placement()
                                .hosting(r)
                                .filter(h -> h.epoch() == after.placement().hosting(r).orElseThrow().epoch())
                                .isEmpty())
             .forEach(regions::add);
        opened |= now.isCurrent(self, outbox.run()) || now.isClosed(self, outbox.run());
        // The removals that the checkpoint covers: those with a tombstone, and those whose tombstone is gone already.
        before.ownership().entities().keySet().stream().filter(id -> now.version(id) == 0).forEach(this::remember);
        now.tombstones().keySet().forEach(this::remember);
        allChanged = true;
        prune(now, everything());
    }

    /** The node's run is over: nothing that it held counts any more. What it saw removed it still remembers. */
    public void clear() {
        held.clear();
        received.clear();
        taken.clear();
        changed.clear();
        regions.clear();
        opened = false;
        allChanged = true;
    }

    /** The states held for sending, for the node's backup. */
    List<HandoverState> states() {
        return List.copyOf(held.values());
    }

    private void remember(String entityId) {
        gone.addLast(entityId);
        if (gone.size() > REMOVALS_REMEMBERED) {
            gone.removeFirst();
        }
    }

    private void hold(String entityId, long version, boolean removed, EntityState state) {
        if (removed) {
            held.put(entityId, new HandoverState(entityId, version, null));
        } else if (state != null) {
            held.put(entityId, new HandoverState(entityId, version, state));
        }
        // else the node has lost it, and SubmitRule releases it
    }

    /**
     * A state message came in. It may be early: the move it belongs to need not be applied here yet.
     *
     * @param from the sender, from its TLS identity
     * @param maps the node's
     * @return whether it was kept. It is not if the sender does not owe the state, or the map no longer waits for it, or
     * it is about an entity that this node has seen leave the world
     */
    public boolean receive(Digest from, HandoverState message, OwnershipMaps maps) {
        if (from.equals(self) || !useful(from, message, maps.ownership())) {
            return false;
        }
        received.computeIfAbsent(message.entityId(), id -> new TreeMap<>(OwnershipMap.NODE_ORDER))
                .merge(from, message, (was, is) -> is.version() >= was.version() ? is : was);
        changed.add(message.entityId());
        return true;
    }

    private boolean useful(Digest from, HandoverState message, OwnershipMap map) {
        var wait = map.awaited(message.entityId()).orElse(null);
        if (wait != null && wait.version() == message.version()) {
            return wait.from().equals(from);
        }
        var version = map.version(message.entityId());
        // Version 0 is that of an entity that the map has not shown, and of one whose tombstone has been dropped. An
        // identifier that a caller uses again is shown once its first move is applied, and its state is sent again.
        return message.version() > version && (version > 0 || !gone.contains(message.entityId()));
    }

    /**
     * The states this node, as the owner, can go on from now, each returned once. The caller writes them over what its
     * stores hold before it asks {@link RunRule} again. For one that is {@link HandoverState#removed() removed} there is
     * nothing to write: the entity stays where it is and does not run, and {@link SubmitRule} submits its removal.
     */
    public List<HandoverState> takeUp(OwnershipMaps maps) {
        var map = maps.ownership();
        var states = new ArrayList<HandoverState>();
        forgetTakenInMovedRegions(map);
        for (var id : allChanged ? map.waiting() : changed) {
            var entry = map.owned(id).orElse(null);
            if (entry == null || entry.awaited() == null || !entry.owner().equals(self)) {
                continue;
            }
            var state = message(id, entry.awaited());
            if (state != null && !isTaken(id, entry.awaited())) {
                taken.put(id, new Taken(entry.awaited(), entry.version(), state.removed()));
                states.add(state);
            }
        }
        prune(map, allChanged ? everything() : changed);
        changed.clear();
        allChanged = false;
        return states;
    }

    private void forgetTakenInMovedRegions(OwnershipMap map) {
        taken.keySet().removeIf(id -> map.owned(id).filter(e -> regions.contains(e.bubble())).isPresent());
        regions.clear();
    }

    /**
     * This node has taken up a region ({@link RegionStates#takeUp}). An entity in it whose state the map still awaits had
     * come to the last host, which ran it on: that state counts, and not the one that the map waits for. To be called
     * before {@link #takeUp}.
     */
    public void came(RegionState region, OwnershipMaps maps) {
        var map = maps.ownership();
        forgetTakenInMovedRegions(map);
        for (var entity : region.entities()) {
            var wait = map.awaited(entity.entityId()).orElse(null);
            if (wait != null) {
                taken.put(entity.entityId(), new Taken(wait, entity.version(), entity.removing()));
            }
        }
    }

    /** What this node has for the wait: its own state, if it is the one that owes it, or the one it received. */
    private HandoverState message(String entityId, OwnershipMap.Wait wait) {
        var state = wait.from().equals(self) ? held.get(entityId)
                                             : received.getOrDefault(entityId, Map.of()).get(wait.from());
        return state != null && state.version() == wait.version() ? state : null;
    }

    private boolean isTaken(String entityId, OwnershipMap.Wait wait) {
        var state = taken.get(entityId);
        return state != null && wait.equals(state.awaited());
    }

    /** Every entity that there is something about here. */
    private Set<String> everything() {
        var ids = new TreeSet<>(held.keySet());
        ids.addAll(received.keySet());
        ids.addAll(taken.keySet());
        return ids;
    }

    /** Drops what the map does not need any more of these entities. */
    private void prune(OwnershipMap map, Set<String> ids) {
        for (var id : ids) {
            var entry = map.owned(id).orElse(null);
            var wait = entry == null ? null : entry.awaited();
            if (wait == null || !holds(id, wait)) {
                held.remove(id);
            }
            var from = received.get(id);
            if (from != null) {
                from.entrySet().removeIf(m -> !useful(m.getKey(), m.getValue(), map));
                if (from.isEmpty()) {
                    received.remove(id);
                }
            }
            var had = taken.get(id);
            if (had != null && (entry == null || !entry.owner().equals(self)
                                || (had.removed() ? entry.version() != had.entry() : !had.awaited().equals(wait)))) {
                taken.remove(id);
            }
        }
    }

    /** Whether this node, which owes the state, still has it. If not, it has to release the entity. */
    boolean holds(String entityId, OwnershipMap.Wait wait) {
        var state = held.get(entityId);
        return wait.from().equals(self) && state != null && state.version() == wait.version();
    }

    /** Whether this node, the owner, has taken up the state that the map waits for, and may go on from it. */
    boolean arrived(String entityId, OwnershipMap.Wait wait) {
        return isTaken(entityId, wait) && !taken.get(entityId).removed();
    }

    /** Whether the entity, which this node owns, left the world at its source: it does not run, and is to be removed. */
    boolean removed(String entityId) {
        var state = taken.get(entityId);
        return state != null && state.removed();
    }

    /** The entities {@link #removed}, in order. */
    List<String> removed() {
        return taken.entrySet().stream().filter(e -> e.getValue().removed()).map(Map.Entry::getKey).toList();
    }

    /** What to send now: each held state for which the map still waits, to the owner that the map names. */
    public List<Send> toSend(OwnershipMaps maps) {
        var sends = new ArrayList<Send>();
        held.forEach((id, state) -> maps.ownership()
                                        .owned(id)
                                        .filter(e -> e.awaited() != null && holds(id, e.awaited())
                                                     && !e.owner().equals(self))
                                        .ifPresent(e -> sends.add(new Send(e.owner(), state))));
        return sends;
    }

    /** Whether anything of the entity is left here: a state held or received, or the mark of one taken up. */
    boolean knows(String entityId) {
        return held.containsKey(entityId) || received.containsKey(entityId) || taken.containsKey(entityId);
    }

    /** How many states are held for sending, for the operator. */
    public int held() {
        return held.size();
    }

    @Override
    public String toString() {
        return "HandoverStates[held=" + held.values() + ", received=" + received + ", taken=" + taken + ", gone=" + gone
               + "]";
    }
}
