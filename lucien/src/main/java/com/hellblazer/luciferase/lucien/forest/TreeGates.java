/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialIndex;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The write gates ({@link AbstractSpatialIndex#writeGate()}) of some of a forest's trees, held until closed.
 * <p>
 * A split, a merge or the removal of a tree holds its trees <em>exclusively</em>: no other thread writes to them until
 * it has finished, and reads go on. A write that takes more than one step, such as a managed insert or a move between
 * two trees, holds its trees <em>shared</em>, so that nothing splits or merges them under it.
 * <p>
 * Order: tree gates, then a {@link ForestEntityManager}'s lock, then an index's own lock. A thread holding either of
 * the latter only ever tries for a gate, and several gates are taken all or none, so gates do not deadlock each other.
 * An index that is not an {@link AbstractSpatialIndex} has no gate, and nothing here holds it.
 */
final class TreeGates implements AutoCloseable {

    private final List<Lock> held = new ArrayList<>();

    private TreeGates() {
    }

    /**
     * Hold these indexes exclusively.
     *
     * @param mayWait whether to wait for them; a thread that already holds a gate must not
     * @return the gates, or null when this thread cannot have them: it may not wait and one is in use, or it is in the
     *         middle of a write to one of them
     */
    static TreeGates exclusive(Collection<? extends SpatialIndex<?, ?, ?>> indexes, boolean mayWait) {
        var locks = new ArrayList<Lock>();
        for (var gate : gatesOf(indexes)) {
            // A read hold cannot be turned into a write hold: waiting for one this thread has would never end
            if (gate.getReadHoldCount() > 0 && !gate.isWriteLockedByCurrentThread()) {
                return null;
            }
            locks.add(gate.writeLock());
        }
        if (mayWait) {
            return all(locks);
        }
        var gates = new TreeGates();
        for (var lock : locks) {
            if (!lock.tryLock()) {
                gates.close();
                return null;
            }
            gates.held.add(lock);
        }
        return gates;
    }

    /**
     * Hold these indexes shared.
     *
     * @param mayWait whether to wait for them; a thread that already holds a gate must not
     * @return the gates, or null when this thread may not wait and a split or a merge holds or waits for one of them
     */
    static TreeGates shared(Collection<? extends SpatialIndex<?, ?, ?>> indexes, boolean mayWait) {
        if (!mayWait) {
            return tryShared(indexes);
        }
        var locks = new ArrayList<Lock>();
        for (var gate : gatesOf(indexes)) {
            locks.add(gate.readLock());
        }
        return all(locks);
    }

    /** Take all of these: wait for one while holding none, then take the rest; on failure wait for that one instead. */
    private static TreeGates all(List<Lock> locks) {
        var gates = new TreeGates();
        var first = 0;
        while (!locks.isEmpty()) {
            locks.get(first).lock();
            gates.held.add(locks.get(first));
            var failed = -1;
            for (var i = 0; i < locks.size() && failed < 0; i++) {
                if (i != first) {
                    if (tryBriefly(locks.get(i))) {
                        gates.held.add(locks.get(i));
                    } else {
                        failed = i;
                    }
                }
            }
            if (failed < 0) {
                break;
            }
            gates.close();
            first = failed;
        }
        return gates;
    }

    /**
     * Hold these indexes shared, without waiting.
     *
     * @return the gates, or null when a split or a merge holds or waits for one of them
     */
    static TreeGates tryShared(Collection<? extends SpatialIndex<?, ?, ?>> indexes) {
        var gates = new TreeGates();
        for (var gate : gatesOf(indexes)) {
            // tryLock goes ahead of a waiting split, which a stream of writes could then keep out for good
            var behind = gate.hasQueuedThreads() && gate.getReadHoldCount() == 0
            && !gate.isWriteLockedByCurrentThread();
            if (behind || !gate.readLock().tryLock()) {
                gates.close();
                return null;
            }
            gates.held.add(gate.readLock());
        }
        return gates;
    }

    /** Wait until no split or merge holds this index. The caller holds no lock, and takes none away with it. */
    static void await(SpatialIndex<?, ?, ?> index) {
        for (var gate : gatesOf(List.of(index))) {
            gate.readLock().lock();
            gate.readLock().unlock();
        }
    }

    /** Whether this thread holds the gate of this index, shared or exclusive. */
    static boolean isHeld(SpatialIndex<?, ?, ?> index) {
        return index instanceof AbstractSpatialIndex<?, ?, ?> gated && (gated.writeGate().getReadHoldCount() > 0
                                                                        || gated.writeGate()
                                                                                .isWriteLockedByCurrentThread());
    }

    /** Also hold exclusively an index that nothing else has yet, so that taking it cannot wait. */
    void add(SpatialIndex<?, ?, ?> index) {
        for (var gate : gatesOf(List.of(index))) {
            gate.writeLock().lock();
            held.add(gate.writeLock());
        }
    }

    @Override
    public void close() {
        for (var i = held.size() - 1; i >= 0; i--) {
            held.get(i).unlock();
        }
        held.clear();
    }

    private static List<ReentrantReadWriteLock> gatesOf(Collection<? extends SpatialIndex<?, ?, ?>> indexes) {
        var gates = new ArrayList<ReentrantReadWriteLock>(indexes.size());
        for (var index : indexes) {
            if (index instanceof AbstractSpatialIndex<?, ?, ?> gated && !gates.contains(gated.writeGate())) {
                gates.add(gated.writeGate());
            }
        }
        return gates;
    }

    /** A timed attempt, which holds back new writers while it waits for those inside to leave. */
    private static boolean tryBriefly(Lock lock) {
        var interrupted = false;
        try {
            while (true) {
                try {
                    return lock.tryLock(10, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
