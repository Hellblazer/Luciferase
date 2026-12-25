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

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * A spatial index's lock, with a gate in front of its write lock. Taking the write lock takes the gate's read lock
 * first and keeps it until the write lock is released; taking the read lock does not touch the gate. So the holder of
 * the gate's write lock is the only thread that can write, for as long as it holds it and across as many writes as it
 * makes, while reads go on. A forest holds it over a split or a merge.
 * <p>
 * The gate comes before the lock: a thread that holds this lock's write lock must not then ask for the gate's write
 * lock, and a caller with a lock of its own that it writes under takes the gate before that lock.
 * <p>
 * An index whose tree has left its forest is <em>retired</em>: taking its write lock, by any of the four ways, throws
 * {@link IllegalStateException} with the reason, so that a write which waited through a merge or a removal does not land
 * in an index nothing reads any more. The read lock is untouched. The one thread that holds the gate's write lock can
 * still write, since it is the one taking the tree away.
 */
public final class GatedReadWriteLock extends ReentrantReadWriteLock {

    private static final long serialVersionUID = 1L;

    private final Gate           gate  = new Gate();
    private final GatedWriteLock write = new GatedWriteLock(this);

    /** The gate: writes share it, and whoever holds its write lock is the only writer. */
    public Gate gate() {
        return gate;
    }

    @Override
    public WriteLock writeLock() {
        return write;
    }

    /**
     * The gate of one index, with what the forest has to know of it once it holds it. Whoever changes these holds the
     * gate's write lock, or has an index nothing else has yet, so a thread that reads them while it holds the gate sees
     * them as they are.
     */
    public final class Gate extends ReentrantReadWriteLock {
        private static final long serialVersionUID = 1L;

        private volatile String  retired;
        private volatile boolean split;

        private Gate() {
        }

        /** Refuse writes from now on. */
        public void retire(String reason) {
            retired = reason;
        }

        /** A tree holds this index again: it takes writes. */
        public void revive() {
            retired = null;
            split = false;
        }

        /** Why this index takes no writes, or null when it takes them. */
        public String retired() {
            return retired;
        }

        /** Whether the tree of this index is split: it takes writes, but nothing is moved into it. */
        public boolean isSplit() {
            return split;
        }

        public void split(boolean split) {
            this.split = split;
        }

        /** Whether this thread holds the index's own lock, to read or to write. */
        public boolean indexLockHeld() {
            var index = GatedReadWriteLock.this;
            return index.getReadHoldCount() > 0 || index.isWriteLockedByCurrentThread();
        }
    }

    /** Called with the gate held shared, which is what keeps the answer true until the gate is let go. */
    private void refuseIfRetired() {
        var reason = gate.retired();
        if (reason != null && !gate.isWriteLockedByCurrentThread()) {
            throw new IllegalStateException("this index takes no more writes: " + reason
                                            + ". Its entities can still be read; write through the forest");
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
                refuseIfRetired();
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
                refuseIfRetired();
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
                refuseIfRetired();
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
                refuseIfRetired();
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
    }
}
