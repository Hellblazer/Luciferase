// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Keeps the queries of a forest from running while an entity is between two of its trees. The indices that are the
 * forest's trees join its gate; a query of the forest runs in {@link #query}, and whatever takes an entity out of one
 * index to put it in another runs in {@link #move}.
 * <p>
 * Lock order. A query holds the gate to read, and then takes the read lock of one index at a time. A move takes the gate
 * to write and then the write locks of both indices, and it does not wait for any of them for long: when one is not free
 * in time it gives all of them up and starts again. So no thread waits for a move without end, and no cycle of waiting
 * threads can pass through a move, in whatever order the others took their locks.
 * <p>
 * What a caller that holds an index's read lock, as a traversal visitor does, may do: it may query the forest, whatever
 * moves and writers are waiting; the query then takes the other trees' read locks ahead of waiting writers. It may not
 * change any tree of the forest: no insert, remove, update, split, merge or migration, and no call of a
 * {@code ForestEntityManager}. A move out of or into an index whose read lock the calling thread holds is refused with
 * an {@link IllegalStateException}; the other changes would wait for the caller's own lock.
 * <p>
 * The gate is fair, so queries and moves take turns: a query waits for the move in progress, not for the moves after it.
 * A move waits up to a second at a time for the queries and traversals in progress, so ones that each run longer than
 * that, without a pause between them, hold a move off.
 *
 * @author hal.hildebrand
 */
public final class MoveGate {

    private static final long FIRST_WAIT   = TimeUnit.MILLISECONDS.toNanos(1);
    private static final long LONGEST_WAIT = TimeUnit.SECONDS.toNanos(1);
    private static final long PAUSE        = TimeUnit.MICROSECONDS.toNanos(100);

    private final ReentrantReadWriteLock                          lock    = new ReentrantReadWriteLock(true);
    private final Set<AbstractSpatialIndex<?, ?, ?>>              indices = new CopyOnWriteArraySet<>();
    private final BiConsumer<SpatialIndex<?, ?, ?>, EntityBounds> arrivals;

    /**
     * @param arrivals told of each entity a move puts into one of the joined indices: the index, and the entity's box, or
     *                 its position as a box of no size
     */
    public MoveGate(BiConsumer<SpatialIndex<?, ?, ?>, EntityBounds> arrivals) {
        this.arrivals = Objects.requireNonNull(arrivals, "arrivals cannot be null");
    }

    /** Guard the moves out of and into {@code index}. */
    public void join(AbstractSpatialIndex<?, ?, ?> index) {
        indices.add(index);
        index.moveGates.add(this);
    }

    /** No longer guard the moves out of and into {@code index}. */
    public void leave(AbstractSpatialIndex<?, ?, ?> index) {
        indices.remove(index);
        index.moveGates.remove(this);
    }

    /** Run a query of the joined indices with no entity between two of them. */
    public <T> T query(Supplier<T> query) {
        lock.readLock().lock();
        try {
            if (!callerHoldsAnIndex()) {
                return query.get();
            }
            // The caller is inside one tree. Waiting behind a writer queued for another, which may itself be waiting
            // for a reader of this one, could not end: take the read locks ahead of the queued writers.
            var held = new ArrayList<Lock>(indices.size());
            try {
                for (var index : indices) {
                    var read = index.lock.readLock();
                    while (!read.tryLock()) {
                        LockSupport.parkNanos(PAUSE); // a writer is at work, and it does not wait for this thread
                    }
                    held.add(read);
                }
                return query.get();
            } finally {
                held.forEach(Lock::unlock);
            }
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Whether the calling thread holds the read lock of one of the joined indices. */
    public boolean callerHoldsAnIndex() {
        for (var index : indices) {
            if (holdsReadOnly(index.lock)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Run {@code step}, which takes an entity out of {@code from} and puts it in {@code to}, with no query of a gate
     * either index has joined, and no other use of either index, in progress.
     *
     * @throws IllegalStateException if the calling thread holds the read lock of either index, or of one of their gates
     */
    public static <T> T move(SpatialIndex<?, ?, ?> from, SpatialIndex<?, ?, ?> to, Supplier<T> step) {
        var locks = writeLocks(from, to);
        var wait = FIRST_WAIT;
        var interrupted = false;
        try {
            while (true) {
                var held = new ArrayList<Lock>(locks.size());
                try {
                    for (var next : locks) {
                        if (!next.tryLock(wait, TimeUnit.NANOSECONDS)) {
                            break;
                        }
                        held.add(next);
                    }
                    if (held.size() == locks.size()) {
                        return step.get();
                    }
                } catch (InterruptedException e) {
                    interrupted = true; // the move is made or not made whole: go on, and say so afterwards
                } finally {
                    for (var i = held.size() - 1; i >= 0; i--) {
                        held.get(i).unlock();
                    }
                }
                wait = Math.min(2 * wait, LONGEST_WAIT);
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Tell the gates {@code index} has joined that a move has put an entity into it. To be called within the move.
     *
     * @param where the entity's box, or its position as a box of no size
     */
    public static void arrived(SpatialIndex<?, ?, ?> index, EntityBounds where) {
        if (index instanceof AbstractSpatialIndex<?, ?, ?> joined) {
            joined.moveGates.forEach(gate -> gate.arrivals.accept(index, where));
        }
    }

    /** The gates of both indices, then the indices, in the order a move takes them. */
    private static List<Lock> writeLocks(SpatialIndex<?, ?, ?> from, SpatialIndex<?, ?, ?> to) {
        var gates = new LinkedHashSet<MoveGate>();
        var indexLocks = new LinkedHashSet<ReadWriteLock>();
        for (var end : Arrays.asList(from, to)) {
            if (end instanceof AbstractSpatialIndex<?, ?, ?> index) {
                gates.addAll(index.moveGates);
                indexLocks.add(index.lock);
            }
        }
        var locks = new ArrayList<Lock>();
        for (var gate : gates) {
            refuseUpgrade(gate.lock, "a query of the forest");
            locks.add(gate.lock.writeLock());
        }
        for (var indexLock : indexLocks) {
            refuseUpgrade(indexLock, "a traversal of a tree the entity moves between");
            locks.add(indexLock.writeLock());
        }
        return locks;
    }

    private static void refuseUpgrade(ReadWriteLock lock, String holder) {
        if (holdsReadOnly(lock)) {
            throw new IllegalStateException("an entity cannot be moved from inside " + holder);
        }
    }

    private static boolean holdsReadOnly(ReadWriteLock lock) {
        return lock instanceof ReentrantReadWriteLock rw && rw.getReadHoldCount() > 0
        && !rw.isWriteLockedByCurrentThread();
    }
}
