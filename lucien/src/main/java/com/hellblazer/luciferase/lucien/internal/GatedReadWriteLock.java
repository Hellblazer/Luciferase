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
 */
public final class GatedReadWriteLock extends ReentrantReadWriteLock {

    private static final long serialVersionUID = 1L;

    private final ReentrantReadWriteLock gate  = new ReentrantReadWriteLock();
    private final GatedWriteLock         write = new GatedWriteLock(this);

    /** The gate: writes share it, and whoever holds its write lock is the only writer. */
    public ReentrantReadWriteLock gate() {
        return gate;
    }

    @Override
    public WriteLock writeLock() {
        return write;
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
