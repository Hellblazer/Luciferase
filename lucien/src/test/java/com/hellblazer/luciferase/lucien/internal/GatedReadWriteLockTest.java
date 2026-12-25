package com.hellblazer.luciferase.lucien.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The gate in front of the write lock, by each of the ways of taking it. */
@Timeout(60)
class GatedReadWriteLockTest {

    private final GatedReadWriteLock lock = new GatedReadWriteLock();

    @Test
    void aHeldGateKeepsOutWritersAndNotReaders() throws Exception {
        lock.gate().writeLock().lock();
        try {
            assertFalse(elsewhere(() -> lock.writeLock().tryLock()));
            assertFalse(elsewhere(() -> lock.writeLock().tryLock(1, TimeUnit.MILLISECONDS)));
            assertTrue(elsewhere(() -> {
                var read = lock.readLock().tryLock();
                lock.readLock().unlock();
                return read;
            }));
        } finally {
            lock.gate().writeLock().unlock();
        }
    }

    @Test
    void theHolderOfTheGateWrites() {
        lock.gate().writeLock().lock();
        try {
            lock.writeLock().lock();
            lock.writeLock().unlock();
        } finally {
            lock.gate().writeLock().unlock();
        }
        assertEquals(0, lock.gate().getReadLockCount());
        assertFalse(lock.isWriteLocked());
    }

    @Test
    void aWriterHoldsTheGateAsLongAsTheLock() throws Exception {
        lock.writeLock().lockInterruptibly();
        lock.writeLock().lock();
        assertEquals(2, lock.gate().getReadHoldCount());
        assertFalse(elsewhere(() -> lock.gate().writeLock().tryLock()));
        lock.writeLock().unlock();
        lock.writeLock().unlock();
        assertEquals(0, lock.gate().getReadLockCount());
    }

    /** A write lock that is not got leaves the gate as it was. */
    @Test
    void aRefusedWriteLockGivesTheGateBack() throws Exception {
        lock.readLock().lock();
        try {
            assertFalse(elsewhere(() -> lock.writeLock().tryLock()));
            assertFalse(elsewhere(() -> lock.writeLock().tryLock(1, TimeUnit.MILLISECONDS)));
            assertEquals(0, lock.gate().getReadLockCount());
        } finally {
            lock.readLock().unlock();
        }
    }

    private static <T> T elsewhere(Callable<T> task) throws Exception {
        var future = new FutureTask<>(task);
        new Thread(future).start();
        return future.get(10, TimeUnit.SECONDS);
    }
}
