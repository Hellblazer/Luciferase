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
import com.hellblazer.luciferase.lucien.internal.GatedReadWriteLock;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

/**
 * The write gates ({@link AbstractSpatialIndex#writeGate()}) of some of a forest's trees, held until closed.
 * <p>
 * A split, a merge or the removal of a tree holds its trees <em>exclusively</em>: no other thread writes to them until
 * it has finished, and reads go on. A write that takes more than one step, such as a managed insert or a move between
 * two trees, holds its trees <em>shared</em>, so that nothing splits or merges them under it.
 * <p>
 * Order: tree gates, then a {@link ForestEntityManager}'s lock, then an index's own lock. A thread that holds any of
 * the three {@link #mustNotWait must not wait} for a gate: a manager write, a split, a merge, a removal and a balancer
 * move only try for one then. A write made straight to an index waits for its gate whatever the thread holds.
 * <p>
 * Several gates are taken all or none. An index that is not an {@link AbstractSpatialIndex} has no gate, and nothing
 * here holds it.
 */
final class TreeGates implements AutoCloseable {

    /** A first timed attempt at a gate, and the longest one: each round of a wait that fails doubles the attempt. */
    private static final long FIRST_ATTEMPT_MILLIS  = 10;
    private static final long LONGEST_ATTEMPT_MILLIS = 640;

    /** How many manager writes this thread is inside: a manager's lock is held, whichever forest it manages. */
    private static final ThreadLocal<int[]> MANAGER_WRITES = ThreadLocal.withInitial(() -> new int[1]);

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

    /**
     * Take all of these: wait for one while holding none, then take the rest; on failure wait for that one instead. An
     * attempt at one of the rest is timed, {@value #FIRST_ATTEMPT_MILLIS} ms at first and twice as long after each
     * round that fails, up to {@value #LONGEST_ATTEMPT_MILLIS} ms, so that writes which hold the others in turn cannot
     * keep failing it by each lasting longer than an attempt. At that length it goes on trying: it does not give up, so
     * writes that each last longer than {@value #LONGEST_ATTEMPT_MILLIS} ms and overlap could still keep it out. Writes
     * to the gates already taken stand still while an attempt lasts.
     */
    private static TreeGates all(List<Lock> locks) {
        var gates = new TreeGates();
        var first = 0;
        var attempt = FIRST_ATTEMPT_MILLIS;
        while (!locks.isEmpty()) {
            locks.get(first).lock();
            gates.held.add(locks.get(first));
            var failed = -1;
            for (var i = 0; i < locks.size() && failed < 0; i++) {
                if (i != first) {
                    if (tryFor(locks.get(i), attempt)) {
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
            attempt = Math.min(attempt * 2, LONGEST_ATTEMPT_MILLIS);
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

    /** Mark the start of a manager write on this thread, which holds that manager's lock until {@link #wrote}. */
    static void writing() {
        MANAGER_WRITES.get()[0]++;
    }

    static void wrote() {
        MANAGER_WRITES.get()[0]--;
    }

    /**
     * Whether this thread must not wait for a gate: it is inside a manager write, or holds the gate or the lock of one
     * of these indexes. Whoever holds the gate it would wait for may be waiting for what this thread holds.
     */
    static boolean mustNotWait(Collection<? extends SpatialIndex<?, ?, ?>> indexes) {
        if (MANAGER_WRITES.get()[0] > 0) {
            return true;
        }
        for (var gate : gatesOf(indexes)) {
            if (gate.getReadHoldCount() > 0 || gate.isWriteLockedByCurrentThread() || gate.indexLockHeld()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Retire an index whose tree has left the forest: writes to it throw from now on. The caller holds its gate
     * exclusively.
     */
    static void retire(SpatialIndex<?, ?, ?> index, String reason) {
        gatesOf(List.of(index)).forEach(gate -> gate.retire(reason));
    }

    /** An index is in a forest again. */
    static void revive(SpatialIndex<?, ?, ?> index) {
        gatesOf(List.of(index)).forEach(GatedReadWriteLock.Gate::revive);
    }

    /** Say whether the tree of an index is split, which keeps a balancer from moving entities into it. */
    static void split(SpatialIndex<?, ?, ?> index, boolean split) {
        gatesOf(List.of(index)).forEach(gate -> gate.split(split));
    }

    /** Why nothing may be moved out of this index, or null when it may be. The caller holds its gate. */
    static String gone(SpatialIndex<?, ?, ?> index) {
        for (var gate : gatesOf(List.of(index))) {
            return gate.retired();
        }
        return null;
    }

    /** Why nothing may be moved into this index, or null when it may be. The caller holds its gate. */
    static String closedTo(SpatialIndex<?, ?, ?> index) {
        for (var gate : gatesOf(List.of(index))) {
            return gate.retired() != null ? gate.retired() : gate.isSplit() ? "its tree is split" : null;
        }
        return null;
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

    private static List<GatedReadWriteLock.Gate> gatesOf(Collection<? extends SpatialIndex<?, ?, ?>> indexes) {
        var gates = new ArrayList<GatedReadWriteLock.Gate>(indexes.size());
        for (var index : indexes) {
            if (index instanceof AbstractSpatialIndex<?, ?, ?> gated
            && gated.writeGate() instanceof GatedReadWriteLock.Gate gate && !gates.contains(gate)) {
                gates.add(gate);
            }
        }
        return gates;
    }

    /** A timed attempt, which holds back new writers while it waits for those inside to leave. */
    private static boolean tryFor(Lock lock, long millis) {
        var interrupted = false;
        try {
            while (true) {
                try {
                    return lock.tryLock(millis, TimeUnit.MILLISECONDS);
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
