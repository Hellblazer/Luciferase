package com.hellblazer.luciferase.lucien.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The gate in front of the write lock, by each of the ways of taking it. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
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

    /** Every way of taking the write lock of a retired index is refused, and leaves the gate as it was. */
    @Test
    void aRetiredIndexIsReadAndNotWritten() throws Exception {
        lock.gate().retire("its tree has gone");

        var thrown = assertThrows(IllegalStateException.class, () -> lock.writeLock().lock());
        assertTrue(thrown.getMessage().contains("its tree has gone"), thrown.getMessage());
        assertThrows(IllegalStateException.class, () -> lock.writeLock().lockInterruptibly());
        assertThrows(IllegalStateException.class, () -> lock.writeLock().tryLock());
        assertThrows(IllegalStateException.class, () -> lock.writeLock().tryLock(1, TimeUnit.MILLISECONDS));
        assertEquals(0, lock.gate().getReadLockCount());
        assertFalse(lock.isWriteLocked());
        assertTrue(lock.readLock().tryLock());
        lock.readLock().unlock();

        // the holder of the gate, which is what takes a tree away, still writes
        lock.gate().writeLock().lock();
        try {
            lock.writeLock().lock();
            lock.writeLock().unlock();
        } finally {
            lock.gate().writeLock().unlock();
        }

        lock.gate().hold(this, "tree");
        lock.writeLock().lock();
        lock.writeLock().unlock();
    }

    private static <T> T elsewhere(Callable<T> task) throws Exception {
        var future = new FutureTask<>(task);
        new Thread(future).start();
        return future.get(10, TimeUnit.SECONDS);
    }

    /** However a gate is taken, the thread counts as holding one until it has let it go. */
    @Test
    void everyWayOfTakingAGateIsCounted() throws InterruptedException {
        var lock = new GatedReadWriteLock();
        for (var side : new java.util.concurrent.locks.Lock[] { lock.gate().readLock(), lock.gate().writeLock() }) {
            assertFalse(GatedReadWriteLock.gateHeldByThisThread());
            side.lock();
            assertHeldUntilReleased(side);
            side.lockInterruptibly();
            assertHeldUntilReleased(side);
            assertTrue(side.tryLock());
            assertHeldUntilReleased(side);
            assertTrue(side.tryLock(1, java.util.concurrent.TimeUnit.SECONDS));
            assertHeldUntilReleased(side);
        }
        // the index's own write lock holds the gate with it
        var write = lock.writeLock();
        write.lock();
        assertHeldUntilReleased(write);
        assertTrue(lock.lockWriteUnlessRefused());
        assertHeldUntilReleased(write);
    }

    private static void assertHeldUntilReleased(java.util.concurrent.locks.Lock held) {
        assertTrue(GatedReadWriteLock.gateHeldByThisThread());
        held.unlock();
        assertFalse(GatedReadWriteLock.gateHeldByThisThread());
    }
}
