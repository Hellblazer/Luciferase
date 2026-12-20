/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The ghosts a bubble holds for one tick, keyed by the sender's leaf key and the entity id (RDR-024 step 3b,
 * Luciferase-rfxk9.7).
 * <ul>
 *   <li>A {@link GhostBatch} replaces everything held from its sender, so the result of several batches does not
 *       depend on the order they arrive in.</li>
 *   <li>Nothing expires by a clock and nothing caps the count: a bubble holds as many ghosts as its neighbours
 *       send, more than it owns if that is what they send.</li>
 *   <li>{@link #clear()} is the only thing that discards ghosts, besides replacement and {@link #purge}: the demo's
 *       tick calls it at each snapshot.</li>
 *   <li>{@link #purge} drops an id from every sender; {@code EnhancedBubble} calls it in the same tick-thread
 *       operation that takes ownership of that id (a ghost held before the bubble took the id).</li>
 *   <li>{@link #accept(GhostBatch, java.util.function.Predicate)} leaves out a ghost of an id the receiver owns (a
 *       ghost that arrives after the bubble took the id). Both together keep a bubble from holding an id as owned and as
 *       a ghost, in the ordinary state and in the duplicate-id state.</li>
 * </ul>
 * Not the {@code GhostStateManager} family, which this does not use. Methods are synchronized; the tick is
 * single-threaded and a reader outside it gets a consistent view.
 *
 * @author hal.hildebrand
 */
public final class GhostStore {

    private static final Comparator<TetreeKey<?>> BY_KEY = Comparator.<TetreeKey<?>>comparingInt(k -> k.getLevel())
        .thenComparingLong(TetreeKey::getHighBits).thenComparingLong(TetreeKey::getLowBits);

    private final Map<TetreeKey<?>, Map<String, GhostRecord>> bySender = new HashMap<>();

    /** Replaces everything held from {@code batch.leafKey()} with the batch's ghosts. */
    public synchronized void accept(GhostBatch batch) {
        accept(batch, id -> false);
    }

    /**
     * As {@link #accept(GhostBatch)}, leaving out each ghost whose id satisfies {@code owned}: the ids the receiving
     * bubble owns. The filter and the store are one operation, so the store never holds an id the receiver owns. Only
     * the owner sends an entity and ownership is exclusive, so a ghost of an owned id arrives only in a duplicate-id
     * state, which an earlier bug can cause.
     *
     * @return how many ghosts of the batch were left out
     */
    public synchronized int accept(GhostBatch batch, java.util.function.Predicate<String> owned) {
        var held = new TreeMap<String, GhostRecord>();
        int skipped = 0;
        for (var ghost : batch.ghosts()) {
            if (owned.test(ghost.id())) {
                skipped++;
            } else {
                held.put(ghost.id(), ghost);
            }
        }
        bySender.put(batch.leafKey(), held);
        return skipped;
    }

    /** Drops the ghost of {@code entityId} from every sender; returns how many were dropped. */
    public synchronized int purge(String entityId) {
        int dropped = 0;
        for (var held : bySender.values()) {
            if (held.remove(entityId) != null) {
                dropped++;
            }
        }
        return dropped;
    }

    /** Discards every ghost, from every sender. */
    public synchronized void clear() {
        bySender.clear();
    }

    /** The number of ghosts held, counting an id once for each sender that holds it. */
    public synchronized int size() {
        int n = 0;
        for (var held : bySender.values()) {
            n += held.size();
        }
        return n;
    }

    /** True when some sender's ghost of {@code entityId} is held. */
    public synchronized boolean holds(String entityId) {
        for (var held : bySender.values()) {
            if (held.containsKey(entityId)) {
                return true;
            }
        }
        return false;
    }

    /** The ids of the ghosts held. */
    public synchronized Set<String> ids() {
        var ids = new HashSet<String>();
        for (var held : bySender.values()) {
            ids.addAll(held.keySet());
        }
        return ids;
    }

    /** The senders that have a batch held, whether or not it holds a ghost. */
    public synchronized Set<TetreeKey<?>> senders() {
        return new HashSet<>(bySender.keySet());
    }

    /** The ghosts held from {@code sender}, in id order; empty when none. */
    public synchronized List<GhostRecord> from(TetreeKey<?> sender) {
        var held = bySender.get(sender);
        return held == null ? List.of() : List.copyOf(held.values());
    }

    /**
     * Every ghost held, in id order, an id held from two senders (a state a bug can cause) in the order of the
     * senders' keys. The same for any order the batches arrived in.
     */
    public synchronized List<GhostRecord> records() {
        var senders = new ArrayList<>(bySender.keySet());
        senders.sort(BY_KEY);
        var all = new ArrayList<GhostRecord>();
        for (var sender : senders) {
            all.addAll(bySender.get(sender).values());
        }
        all.sort(Comparator.comparing(GhostRecord::id));   // stable: equal ids keep the sender order
        return all;
    }
}
