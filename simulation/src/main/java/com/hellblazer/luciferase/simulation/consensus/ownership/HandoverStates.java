/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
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
 * <li>Then it calls {@link #takeUp} and writes each state returned over the entity in its store. From then on
 * {@link RunRule} lets the entity run.</li>
 * <li>It sends what {@link #toSend} returns, again and again. How often is its own choice.</li>
 * </ol>
 * Between a move that makes this node the owner and {@link #takeUp}, the entity in the store is the snapshot from the
 * map, and does not run. A {@link Release} lets it run from there.
 * <p>
 * A message is known by entity, version and sender, which name one state because an identifier is used once
 * ({@link CreatedEntities}). Where a caller breaks that rule, a message of the identifier's earlier entity that comes
 * very late can be taken for the later one's.
 * <p>
 * Not thread-safe.
 */
public final class HandoverStates {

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
    /** Received, not taken up, and no longer awaited, because the source released the entity after it had sent it. */
    private final Map<String, HandoverState>               released = new TreeMap<>();

    /** @param self the node's member digest */
    public HandoverStates(Digest self) {
        this.self = Objects.requireNonNull(self, "self");
    }

    /**
     * The node applied a batch. An entity that the batch gave away stops here: its state is held for sending, or the
     * mark "removed" if its removal waited for the move.
     * <p>
     * That holds only for a move of the node's present run. A node that starts again applies moves that it made before,
     * and what its stores have of those entities then comes from earlier snapshots: it has lost them.
     *
     * @param batch   the batch
     * @param result  what {@link OwnershipMaps#apply} answered
     * @param outbox  the node's, before the batch is reported to it
     * @param current the state of an entity in the node's stores, before the batch's effects; null if it is in none
     */
    public void applied(BatchId batch, ApplyResult result, Outbox outbox, Function<String, EntityState> current) {
        for (var settled : result.settled()) {
            var state = message(settled.entityId(), settled.awaited());
            if (settled.released() && settled.owner().equals(self) && state != null
                && !isTaken(settled.entityId(), settled.awaited())) {
                released.put(settled.entityId(), state);
            }
        }
        for (var moved : result.moved()) {
            var id = moved.move().entityId();
            var now = moved.now();
            if (now.owner().equals(self)) {
                continue;
            }
            released.remove(id);
            var had = taken.remove(id);
            var wait = now.awaited();
            if (wait == null || !wait.from().equals(self)) {
                continue;
            }
            boolean ran = had != null && wait.equals(had.awaited());
            if (!ran && holds(id, wait)) {
                continue; // reassigned before this node's state got to the first owner: the new one gets it
            }
            if (ran) {
                hold(id, wait.version(), had.removed(), current.apply(id));
            } else if (batch.node().equals(self) && batch.run() == outbox.run() && moved.move().sourceRun() == null) {
                hold(id, wait.version(), outbox.holdsRemoval(id, moved.move().version()), current.apply(id));
            }
        }
    }

    /**
     * The node's maps {@code before} were replaced by a checkpoint's, {@code after}, which delivers no effects. The node
     * calls this before it brings its stores to the new maps. An entity whose state they now wait for this node to send
     * is held, if a store still has it.
     *
     * @param outbox  the node's, before it is told of the restore
     * @param current as in {@link #applied}
     */
    public void restored(OwnershipMaps before, OwnershipMaps after, Outbox outbox,
                         Function<String, EntityState> current) {
        var now = after.ownership();
        // Until its run has opened, a node has nothing but snapshots.
        boolean opened = before.ownership().isCurrent(self, outbox.run()) || before.ownership()
                                                                                   .isClosed(self, outbox.run());
        for (var id : now.waiting()) {
            var entry = now.owned(id).orElseThrow();
            var wait = entry.awaited();
            if (!wait.from().equals(self)) {
                continue;
            }
            var had = taken.get(id);
            boolean ran = had != null && wait.equals(had.awaited());
            if (ran && !entry.owner().equals(self)) {
                hold(id, wait.version(), had.removed(), current.apply(id));
            } else if (!ran && opened && !holds(id, wait)) {
                hold(id, wait.version(), outbox.holdsRemoval(id, wait.version() - 1), current.apply(id));
            }
        }
        // An entity whose entry has changed is built again from the snapshot, so its state is to be taken up again. One
        // that left the world stays marked for as long as it is this node's at the same version.
        taken.entrySet().removeIf(e -> !e.getValue().removed()
                                       && !before.ownership().owned(e.getKey()).equals(now.owned(e.getKey())));
        prune(now);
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
     * @return whether it was kept. It is not if the sender does not owe the state, or the map no longer waits for it
     */
    public boolean receive(Digest from, HandoverState message, OwnershipMaps maps) {
        if (from.equals(self) || !useful(from, message, maps.ownership())) {
            return false;
        }
        received.computeIfAbsent(message.entityId(), id -> new TreeMap<>(OwnershipMap.NODE_ORDER))
                .merge(from, message, (was, is) -> is.version() >= was.version() ? is : was);
        return true;
    }

    private static boolean useful(Digest from, HandoverState message, OwnershipMap map) {
        var wait = map.awaited(message.entityId()).orElse(null);
        if (wait != null && wait.version() == message.version()) {
            return wait.from().equals(from);
        }
        return message.version() > map.version(message.entityId());
    }

    /**
     * The states this node, as the owner, can go on from now, each returned once. The caller writes them over what its
     * stores hold before it asks {@link RunRule} again. For one that is {@link HandoverState#removed() removed} there is
     * nothing to write: the entity stays where it is and does not run, and {@link SubmitRule} submits its removal.
     */
    public List<HandoverState> takeUp(OwnershipMaps maps) {
        var map = maps.ownership();
        var states = new ArrayList<HandoverState>();
        released.forEach((id, state) -> map.owned(id)
                                           .filter(e -> e.owner().equals(self) && e.awaited() == null)
                                           .ifPresent(e -> {
                                               if (state.removed()) {
                                                   taken.put(id, new Taken(null, e.version(), true));
                                               }
                                               states.add(state);
                                           }));
        released.clear();
        for (var id : map.waiting()) {
            var entry = map.owned(id).orElseThrow();
            var state = message(id, entry.awaited());
            if (entry.owner().equals(self) && state != null && !isTaken(id, entry.awaited())) {
                taken.put(id, new Taken(entry.awaited(), entry.version(), state.removed()));
                states.add(state);
            }
        }
        prune(map);
        return states;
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

    private void prune(OwnershipMap map) {
        held.keySet().removeIf(id -> !map.awaited(id).filter(wait -> holds(id, wait)).isPresent());
        received.entrySet().removeIf(e -> {
            e.getValue().entrySet().removeIf(m -> !useful(m.getKey(), m.getValue(), map));
            return e.getValue().isEmpty();
        });
        taken.entrySet().removeIf(e -> {
            var entry = map.owned(e.getKey()).orElse(null);
            if (entry == null || !entry.owner().equals(self)) {
                return true;
            }
            return e.getValue().removed() ? entry.version() != e.getValue().entry()
                                          : !e.getValue().awaited().equals(entry.awaited());
        });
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

    /** How many states are held for sending, for the operator. */
    public int held() {
        return held.size();
    }

    @Override
    public String toString() {
        return "HandoverStates[held=" + held.values() + ", received=" + received + ", taken=" + taken + ", released="
               + released.values() + "]";
    }
}
