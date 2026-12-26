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
package com.hellblazer.luciferase.lucien.internal;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * A spatial index's lock, with a gate in front of its write lock.
 * <p>
 * <b>Not API.</b> This class and {@link GateAccess} are internal to the library, and may change or go in any release.
 * <p>
 * Taking the write lock takes the gate's read lock
 * first and keeps it until the write lock is released; taking the read lock does not touch the gate. So the holder of
 * the gate's write lock is the only thread that can write, for as long as it holds it and across as many writes as it
 * makes, while reads go on. A forest holds it over a split or a merge.
 * <p>
 * The gate comes before the lock: a thread that holds this lock's write lock must not then ask for the gate's write
 * lock, and a caller with a lock of its own that it writes under takes the gate before that lock.
 * <p>
 * An index whose tree has left every forest that held it is <em>retired</em>, and the index of a split tree is
 * <em>closed</em> until the tree is a leaf again. Taking the write lock of either, by any of the four ways, throws
 * {@link IllegalStateException} with the reason, so that a write which waited through a split, a merge or a removal does
 * not land in an index nothing reads any more. The read lock is untouched. The one thread that holds the gate's write
 * lock can still write, since it is the one reshaping the tree.
 * <p>
 * Each thread counts the gates it holds, of every index, so that {@link #gateHeldByThisThread} can tell a thread that
 * must not wait for another gate.
 */
public final class GatedReadWriteLock extends ReentrantReadWriteLock {

    private static final long serialVersionUID = 1L;

    /** How many holds this thread has on gates, of any index, whichever way it took them. */
    private static final ThreadLocal<int[]> GATE_HOLDS = ThreadLocal.withInitial(() -> new int[1]);

    private final Gate           gate  = new Gate();
    private final GatedWriteLock write = new GatedWriteLock(this);

    /**
     * The gate: writes share it, and whoever holds its write lock is the only writer. The library's other packages reach
     * it through {@link GateAccess}.
     */
    Gate gate() {
        return gate;
    }

    @Override
    public WriteLock writeLock() {
        return write;
    }

    /** Whether this thread holds the gate of any index, to read or to write. */
    public static boolean gateHeldByThisThread() {
        return GATE_HOLDS.get()[0] > 0;
    }

    /**
     * Take the write lock, unless the index takes no write from this thread, which {@link Gate#refusal} then says.
     *
     * @return false, holding nothing, when the write is refused
     */
    public boolean lockWriteUnlessRefused() {
        gate.readLock().lock();
        var locked = false;
        try {
            if (gate.refusal() != null) {
                return false;
            }
            write.lockGated();
            locked = true;
            return true;
        } finally {
            if (!locked) {
                gate.readLock().unlock();
            }
        }
    }

    /** A tree of a forest that holds an index. The forest is not kept alive by the index. */
    public static final class Holding {
        private final WeakReference<Object> forest;
        private final String                treeId;

        private Holding(Object forest, String treeId) {
            this.forest = new WeakReference<>(forest);
            this.treeId = treeId;
        }

        /** The forest, or null when it has been collected. */
        public Object forest() {
            return forest.get();
        }

        public String treeId() {
            return treeId;
        }
    }

    /**
     * The gate of one index, with what the forest has to know of it once it holds it. Whoever changes these holds the
     * gate's write lock, or has an index nothing else has yet, so a thread that reads them while it holds the gate sees
     * them as they are.
     */
    public final class Gate extends ReentrantReadWriteLock {
        private static final long serialVersionUID = 1L;

        private final    ReadLock  counted = new CountedReadLock(this);
        private final    WriteLock counting = new CountedWriteLock(this);
        private volatile String    retired;
        private volatile String    split;
        /** How many trees, of every forest, hold this index. Guarded by this gate's monitor. */
        private          int       holders;
        /** Which trees those are: replaced whole under this gate's monitor, read without it. */
        private volatile List<Holding> holdings = List.of();

        private Gate() {
        }

        @Override
        public ReadLock readLock() {
            return counted;
        }

        @Override
        public WriteLock writeLock() {
            return counting;
        }

        /**
         * The tree {@code treeId} of {@code forest} holds this index. The first tree to hold it opens it: it takes
         * writes.
         */
        public synchronized void hold(Object forest, String treeId) {
            if (holders++ == 0) {
                retired = null;
                split = null;
            }
            var next = new ArrayList<>(holdings);
            next.removeIf(holding -> holding.forest() == null);
            next.add(new Holding(forest, treeId));
            holdings = List.copyOf(next);
        }

        /** That tree no longer holds this index. With the last one gone, refuse writes, for this reason. */
        public synchronized void release(Object forest, String treeId, String reason) {
            holders--;
            var next = new ArrayList<>(holdings);
            next.removeIf(holding -> holding.forest() == forest && holding.treeId().equals(treeId));
            holdings = List.copyOf(next);
            retire(reason);
        }

        /** The trees that hold this index. */
        public List<Holding> holdings() {
            return holdings;
        }

        /** Refuse writes, for this reason, if no tree holds this index. */
        public synchronized void retire(String reason) {
            if (holders <= 0) {
                holders = 0;
                retired = reason;
            }
        }

        /** Why this index is retired, or null when a tree holds it or none ever has. */
        public String retired() {
            return retired;
        }

        /** The tree of this index has been split: refuse writes, for this reason, until {@link #unsplit}. */
        public void split(String reason) {
            split = reason;
        }

        /** The tree of this index is a leaf again. */
        public void unsplit() {
            split = null;
        }

        /** Why this thread may not write to the index, or null when it may. */
        public String refusal() {
            if (isWriteLockedByCurrentThread()) {
                return null;
            }
            var reason = retired;
            return reason != null ? reason : split;
        }

        /** Why nothing may be moved into this index, whoever holds the gate, or null when it may be. */
        public String closedToMoves() {
            var reason = retired;
            return reason != null ? reason : split;
        }

        /** Whether this thread holds the index's own lock, to read or to write. */
        public boolean indexLockHeld() {
            var index = GatedReadWriteLock.this;
            return index.getReadHoldCount() > 0 || index.isWriteLockedByCurrentThread();
        }
    }

    private static final class CountedReadLock extends ReentrantReadWriteLock.ReadLock {
        private static final long serialVersionUID = 1L;

        private CountedReadLock(ReentrantReadWriteLock lock) {
            super(lock);
        }

        @Override
        public void lock() {
            super.lock();
            GATE_HOLDS.get()[0]++;
        }

        @Override
        public void lockInterruptibly() throws InterruptedException {
            super.lockInterruptibly();
            GATE_HOLDS.get()[0]++;
        }

        @Override
        public boolean tryLock() {
            var locked = super.tryLock();
            if (locked) {
                GATE_HOLDS.get()[0]++;
            }
            return locked;
        }

        @Override
        public boolean tryLock(long timeout, TimeUnit unit) throws InterruptedException {
            var locked = super.tryLock(timeout, unit);
            if (locked) {
                GATE_HOLDS.get()[0]++;
            }
            return locked;
        }

        @Override
        public void unlock() {
            super.unlock();
            GATE_HOLDS.get()[0]--;
        }
    }

    private static final class CountedWriteLock extends ReentrantReadWriteLock.WriteLock {
        private static final long serialVersionUID = 1L;

        private CountedWriteLock(ReentrantReadWriteLock lock) {
            super(lock);
        }

        @Override
        public void lock() {
            super.lock();
            GATE_HOLDS.get()[0]++;
        }

        @Override
        public void lockInterruptibly() throws InterruptedException {
            super.lockInterruptibly();
            GATE_HOLDS.get()[0]++;
        }

        @Override
        public boolean tryLock() {
            var locked = super.tryLock();
            if (locked) {
                GATE_HOLDS.get()[0]++;
            }
            return locked;
        }

        @Override
        public boolean tryLock(long timeout, TimeUnit unit) throws InterruptedException {
            var locked = super.tryLock(timeout, unit);
            if (locked) {
                GATE_HOLDS.get()[0]++;
            }
            return locked;
        }

        @Override
        public void unlock() {
            super.unlock();
            GATE_HOLDS.get()[0]--;
        }
    }

    /** Called with the gate held shared, which is what keeps the answer true until the gate is let go. */
    private void refuse() {
        var reason = gate.refusal();
        if (reason != null) {
            // A retired index is finished with; a split one takes writes again once its tree is a leaf
            var how = gate.retired() != null ? "this index takes no more writes: "
                                             : "this index takes no writes while its tree is split: ";
            throw new WriteRefusedException(how + reason + ". Its entities can still be read; write through the forest",
                                            gate);
        }
    }

    private final class GatedWriteLock extends WriteLock {
        private static final long serialVersionUID = 1L;

        private GatedWriteLock(ReentrantReadWriteLock lock) {
            super(lock);
        }

        @Override
        public void lock() {
            gate.readLock().lock();
            var locked = false;
            try {
                refuse();
                super.lock();
                locked = true;
            } finally {
                if (!locked) {
                    gate.readLock().unlock();
                }
            }
        }

        @Override
        public void lockInterruptibly() throws InterruptedException {
            gate.readLock().lockInterruptibly();
            var locked = false;
            try {
                refuse();
                super.lockInterruptibly();
                locked = true;
            } finally {
                if (!locked) {
                    gate.readLock().unlock();
                }
            }
        }

        @Override
        public boolean tryLock() {
            if (!gate.readLock().tryLock()) {
                return false;
            }
            var locked = false;
            try {
                refuse();
                locked = super.tryLock();
                return locked;
            } finally {
                if (!locked) {
                    gate.readLock().unlock();
                }
            }
        }

        @Override
        public boolean tryLock(long timeout, TimeUnit unit) throws InterruptedException {
            // Each of the two waits is given the whole timeout
            if (!gate.readLock().tryLock(timeout, unit)) {
                return false;
            }
            var locked = false;
            try {
                refuse();
                locked = super.tryLock(timeout, unit);
                return locked;
            } finally {
                if (!locked) {
                    gate.readLock().unlock();
                }
            }
        }

        @Override
        public void unlock() {
            super.unlock();
            gate.readLock().unlock();
        }

        /** The write lock alone: the caller holds the gate. */
        private void lockGated() {
            super.lock();
        }
    }
}
