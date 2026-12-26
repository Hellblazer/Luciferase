// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Keeps the queries of a forest from running while an entity is taken out of one of its trees to live in another. The
 * indices that are the forest's trees join its gate; a query of the forest runs in {@link #query}, and whatever takes
 * such an entity out of an index does so while it has a {@link Hold} on that index.
 * <p>
 * A move may have the entity in both trees for a while, and a query counts it once. What a query must not do is pass the
 * new tree before the entity is in it and reach the old one after the entity has left. So the removal from the old tree,
 * at least, is made under a hold.
 * <p>
 * Lock order. A query holds the gate to read, and then takes the read lock of one index at a time. A hold takes the gates
 * of its indices to write and then the write locks of the indices, and it does not wait for any of them for long: when
 * one is not free in time it gives all of them up and starts again. So no thread waits for a move without end, and no
 * cycle of waiting threads can pass through a move, in whatever order the others took their locks.
 * <p>
 * A thread that holds the lock of a tree, as a traversal visitor or a change listener inside a write does, may query the
 * forest, whatever moves and writers are waiting: the query takes the other trees' read locks ahead of waiting writers.
 * Such a thread is not made to wait to move an entity: it has the hold at once or not at all.
 * <p>
 * What can still be waited for in a circle is left to time. A thread that holds a lock of the forest and queries it may
 * be holding what the query's own wait depends on, as two threads that each hold the <em>write</em> lock of a tree and
 * each query the forest do. Such a query is refused when it has waited {@link #PATIENCE} seconds for a tree, or twice
 * that for a move, also when nothing was waiting for its thread and what it waited for was only slow. Threads that wait
 * for each other from the same moment can all be refused.
 * <p>
 * The gate is fair, so queries and moves take turns: a query waits for the move in progress, not for the moves after it.
 * A hold waits up to a second at a time for the queries and traversals in progress, so ones that each run longer than
 * that, without a pause between them, hold a move off.
 *
 * @author hal.hildebrand
 */
public final class MoveGate {

    /** How long a first attempt at a lock waits. */
    public static final  long FIRST_WAIT   = TimeUnit.MILLISECONDS.toNanos(10);
    private static final long LONGEST_WAIT = TimeUnit.SECONDS.toNanos(1);
    private static final long PAUSE        = TimeUnit.MICROSECONDS.toNanos(100);
    /** Seconds a query from a thread that holds a lock of the forest waits for a tree before it is refused. */
    public static final  int  PATIENCE     = 5;

    private final ReentrantReadWriteLock             lock    = new ReentrantReadWriteLock(true);
    private final Set<AbstractSpatialIndex<?, ?, ?>> indices = new CopyOnWriteArraySet<>();
    private final BiConsumer<SpatialIndex<?, ?, ?>, EntityBounds> received;

    /**
     * @param received told that a move has put an entity with these bounds into one of the joined indices, by a mover
     *                 that does not know which forest the index is a tree of
     */
    public MoveGate(BiConsumer<SpatialIndex<?, ?, ?>, EntityBounds> received) {
        this.received = Objects.requireNonNull(received);
    }

    /** Tell the gates that guard {@code index} that a move has put an entity with these bounds into it. */
    public static void received(SpatialIndex<?, ?, ?> index, EntityBounds where) {
        if (index instanceof AbstractSpatialIndex<?, ?, ?> joined) {
            joined.moveGates.forEach(gate -> gate.received.accept(index, where));
        }
    }

    /** The locks of a move, all held until closed. */
    public static final class Hold implements AutoCloseable {
        private final List<Lock> held;

        private Hold(List<Lock> held) {
            this.held = held;
        }

        @Override
        public void close() {
            for (var i = held.size() - 1; i >= 0; i--) {
                held.get(i).unlock();
            }
            held.clear();
        }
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

    /**
     * Run a query of the joined indices with no entity between two of them. It waits for a move in progress.
     *
     * @param holding whether the calling thread holds something that what the query waits for may be waiting for: a lock
     *                of a tree, or of an entity manager. Such a query waits at most {@link #PATIENCE} seconds for a tree,
     *                twice that for a move, and is then refused, so that no cycle of waiting threads lasts
     * @throws IllegalStateException when a query that is {@code holding} has waited too long
     */
    public <T> T query(boolean holding, Supplier<T> query) {
        var inside = callerHoldsAnIndex();
        if (holding || inside) {
            // Twice as long as the wait for a tree below, so that where one of each waits for the other, one gets on
            enterBy(System.nanoTime() + TimeUnit.SECONDS.toNanos(2 * PATIENCE));
        } else {
            lock.readLock().lock();
        }
        try {
            if (!inside) {
                return query.get();
            }
            // The caller is inside one tree. Waiting behind a writer queued for another, which may itself be waiting
            // for a reader of this one, could not end: take the read locks ahead of the queued writers.
            var held = new ArrayList<Lock>(indices.size());
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE);
            try {
                for (var index : indices) {
                    var read = index.lock.readLock();
                    while (!read.tryLock()) {
                        if (System.nanoTime() - deadline > 0) {
                            throw refusedQuery(PATIENCE, "a tree of the forest is being written to");
                        }
                        LockSupport.parkNanos(PAUSE); // a writer is at work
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

    private void enterBy(long deadline) {
        var interrupted = false;
        try {
            while (true) {
                try {
                    if (lock.readLock().tryLock(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                        return;
                    }
                    throw refusedQuery(2 * PATIENCE, "a move of an entity has not finished");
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

    private static IllegalStateException refusedQuery(int seconds, String why) {
        return new IllegalStateException("a query of the forest, made by a thread that holds a lock of it, is refused "
                                         + "after " + seconds + " seconds: " + why);
    }

    /** Whether the calling thread holds the lock, to read or to write, of one of the joined indices. */
    public boolean callerHoldsAnIndex() {
        for (var index : indices) {
            if (holds(index)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a move is being made: a query of the joined indices would wait for it. */
    public boolean isMoving() {
        return lock.isWriteLocked();
    }

    /**
     * Whether the calling thread holds the lock of one of these indices, or of a tree of a forest that any of them is a
     * tree of. Such a thread must not wait for a move: what holds the move off may be waiting for it.
     */
    public static boolean mustNotWait(Collection<? extends SpatialIndex<?, ?, ?>> indexes) {
        for (var each : indexes) {
            if (each instanceof AbstractSpatialIndex<?, ?, ?> index) {
                if (holds(index)) {
                    return true;
                }
                for (var gate : index.moveGates) {
                    if (gate.callerHoldsAnIndex()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Hold off the queries of every forest that one of these indices is a tree of, and every other use of the indices.
     * Waits for as long as it takes, unless the calling thread {@link #mustNotWait must not wait}.
     *
     * @return the hold, or null when this thread must not wait and cannot have it at once
     */
    public static Hold hold(Collection<? extends SpatialIndex<?, ?, ?>> indexes) {
        if (mustNotWait(indexes)) {
            return tryHold(indexes, FIRST_WAIT);
        }
        var wait = FIRST_WAIT;
        while (true) {
            var hold = tryHold(indexes, wait);
            if (hold != null) {
                return hold;
            }
            wait = longer(wait);
        }
    }

    /** Why a move was not made, as a refusal says it. */
    public static final String WHY_REFUSED =
    "this thread holds the lock of one of the forest's trees, so it cannot wait for the queries and traversals in "
    + "progress";

    /** The wait of the attempt after one that waited this long. */
    public static long longer(long wait) {
        return Math.min(2 * wait, LONGEST_WAIT);
    }

    /**
     * One attempt at {@link #hold}: the gates first, then the indices, each waited for at most {@code wait} nanoseconds.
     *
     * @return the hold, or null, holding nothing, when one of them was not free in time or the calling thread holds it
     * to read
     */
    public static Hold tryHold(Collection<? extends SpatialIndex<?, ?, ?>> indexes, long wait) {
        var gates = new LinkedHashSet<MoveGate>();
        var indexLocks = new LinkedHashSet<ReentrantReadWriteLock>();
        for (var each : indexes) {
            if (each instanceof AbstractSpatialIndex<?, ?, ?> index) {
                gates.addAll(index.moveGates);
                if (index.lock instanceof ReentrantReadWriteLock indexLock) {
                    indexLocks.add(indexLock);
                }
            }
        }
        var locks = new ArrayList<ReentrantReadWriteLock>();
        gates.forEach(gate -> locks.add(gate.lock));
        locks.addAll(indexLocks);

        var held = new ArrayList<Lock>(locks.size());
        var interrupted = false;
        try {
            for (var next : locks) {
                // A read hold cannot be turned into a write hold
                if (next.getReadHoldCount() > 0 && !next.isWriteLockedByCurrentThread()) {
                    return null;
                }
                var write = next.writeLock();
                var deadline = System.nanoTime() + wait;
                while (true) {
                    try {
                        if (!write.tryLock(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                            return null;
                        }
                        break;
                    } catch (InterruptedException e) {
                        interrupted = true; // a move is made or not made whole: go on, and say so afterwards
                    }
                }
                held.add(write);
            }
            var hold = new Hold(held);
            held = null;
            return hold;
        } finally {
            if (held != null) {
                new Hold(held).close();
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static boolean holds(AbstractSpatialIndex<?, ?, ?> index) {
        return index.lock instanceof ReentrantReadWriteLock rw
        && (rw.getReadHoldCount() > 0 || rw.isWriteLockedByCurrentThread());
    }
}
