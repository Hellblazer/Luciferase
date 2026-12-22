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
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.FineGrainedLockingStrategy.LockingConfig;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the node locks promise: an operation runs once and its exception comes out as it went in, only acquisition is
 * retried, and no release can give up a hold that was not taken (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class FineGrainedLockingContractTest {

    private final TestClock clock = new TestClock(1_000);

    private FineGrainedLockingStrategy<LongEntityID, String> locking(LockingConfig config) {
        return new FineGrainedLockingStrategy<>(new Octree<>(new SequentialLongIDGenerator()), config, clock);
    }

    private static int nodeLocks(FineGrainedLockingStrategy<?, ?> locking) {
        return (int) locking.getLockingStatistics().get("totalNodeLocks");
    }

    private static int accesses(FineGrainedLockingStrategy<?, ?> locking) {
        return (int) locking.getLockingStatistics().get("totalLockAccesses");
    }

    private void cleanEverything(FineGrainedLockingStrategy<?, ?> locking) {
        locking.cleanupUnusedLocks(-1);
    }

    private static void runsOnceAndThrowsItsOwn(BiFunction<Long, Supplier<Object>, Object> execute) {
        var runs = new AtomicInteger();
        var failure = new IllegalStateException("the operation's own");

        var thrown = assertThrows(RuntimeException.class, () -> execute.apply(7L, () -> {
            runs.incrementAndGet();
            throw failure;
        }));

        assertSame(failure, thrown, "the exception comes out as it went in");
        assertEquals(1, runs.get(), "a failed operation is not run again");
    }

    @Test
    void aFailedWriteRunsOnceAndThrowsItsOwnException() {
        var locking = locking(FineGrainedLockingStrategy.defaultConfig().withLockTimeout(20));

        runsOnceAndThrowsItsOwn(locking::executeWrite);

        assertTrue(CompletableFuture.supplyAsync(() -> locking.acquireWriteLock(7L)).join().isSuccess(),
                   "and the lock is free");
    }

    @Test
    void aFailedLockedReadRunsOnceAndThrowsItsOwnException() {
        var locking = locking(FineGrainedLockingStrategy.defaultConfig().withOptimisticReads(false));

        runsOnceAndThrowsItsOwn(locking::executeRead);
    }

    @Test
    void aFailedOptimisticReadRunsOnceAndThrowsItsOwnException() {
        runsOnceAndThrowsItsOwn(locking(FineGrainedLockingStrategy.defaultConfig())::executeRead);
    }

    @Test
    void anAcquisitionIsRetriedAndThenGivenUp() {
        var locking = locking(FineGrainedLockingStrategy.defaultConfig().withLockTimeout(1).withMaxRetries(2));
        var held = locking.acquireWriteLock(7L);
        var runs = new AtomicInteger();
        var before = accesses(locking);

        // the lock is not reentrant, so the holding thread is as good as another one
        assertThrows(RuntimeException.class, () -> locking.executeWrite(7L, runs::incrementAndGet));

        assertTrue(held.isSuccess());
        assertEquals(0, runs.get(), "the operation never ran");
        assertEquals(3, accesses(locking) - before, "one attempt and two retries");
    }

    @Test
    void aReleaseWithAStampNobodyHoldsLeavesTheHolderExclusive() {
        var locking = locking(FineGrainedLockingStrategy.defaultConfig().withLockTimeout(1));
        var held = locking.acquireWriteLock(3L);

        assertThrows(IllegalMonitorStateException.class,
                     () -> locking.releaseLock(3L, held.getStamp() + 256, false, true));
        cleanEverything(locking);

        assertEquals(1, nodeLocks(locking), "the held lock survives the cleanup");
        assertFalse(CompletableFuture.supplyAsync(() -> locking.acquireWriteLock(3L)).join().isSuccess(),
                    "no second writer");
    }

    @Test
    void anOptimisticReleaseWithoutItsAcquisitionGivesUpNothing() {
        var locking = locking(FineGrainedLockingStrategy.highConcurrencyConfig());
        var held = locking.acquireReadLock(3L);
        assertTrue(held.isOptimistic(), "precondition");

        locking.releaseLock(3L, held.getStamp() + 256, true, false);
        cleanEverything(locking);

        assertEquals(1, nodeLocks(locking), "the other holder's lock is still kept");
        assertTrue(locking.validateOptimisticLock(3L, held.getStamp()));
    }

    @Test
    void aSecondReleaseOfAResultGivesUpNobodyElsesHold() {
        var locking = locking(FineGrainedLockingStrategy.highConcurrencyConfig());
        var first = locking.acquireReadLock(3L);
        var second = locking.acquireReadLock(3L);
        assertTrue(first.isOptimistic() && first.getStamp() == second.getStamp(), "precondition: equal stamps");

        locking.releaseLock(first);
        locking.releaseLock(first);
        cleanEverything(locking);
        assertEquals(1, nodeLocks(locking), "the second reader still holds it");

        locking.releaseLock(second);
        cleanEverything(locking);
        assertEquals(0, nodeLocks(locking));
    }

    @Test
    void aSecondReleaseOfAReadResultLeavesTheOtherReaderInPlace() {
        var locking = locking(FineGrainedLockingStrategy.defaultConfig().withLockTimeout(1));
        var first = locking.acquireReadLock(3L);
        var second = locking.acquireReadLock(3L);
        assertFalse(first.isOptimistic(), "precondition");

        locking.releaseLock(first);
        locking.releaseLock(first);

        assertFalse(locking.acquireWriteLock(3L).isSuccess(), "the second reader still excludes writers");
        locking.releaseLock(second);
        assertTrue(locking.acquireWriteLock(3L).isSuccess());
    }

    @Test
    void aResultTheStrategyDidNotHandOutIsRefused() {
        var locking = locking(FineGrainedLockingStrategy.defaultConfig());

        assertThrows(IllegalArgumentException.class,
                     () -> locking.releaseLock(FineGrainedLockingStrategy.LockResult.success(1, false)));
    }

    /**
     * Writers over two nodes while another thread removes every lock it may. A lock removed while a writer holds it is
     * replaced for the next writer, and the two are then inside together.
     */
    @Test
    void writersStayExclusiveWhileUnusedLocksAreCleanedUp() throws InterruptedException {
        var writers = 4;
        var operationsEach = 5_000;
        var locking = locking(FineGrainedLockingStrategy.defaultConfig().withDeadlockDetection(false));
        var inside = new AtomicInteger[] { new AtomicInteger(), new AtomicInteger() };
        var overlaps = new AtomicInteger();
        var completed = new AtomicInteger();
        var failures = new ConcurrentLinkedQueue<Throwable>();
        var writing = new AtomicBoolean(true);

        var cleaner = new Thread(() -> {
            try {
                while (writing.get()) {
                    cleanEverything(locking);
                }
            } catch (Throwable t) {
                failures.add(t);
            }
        });
        var threads = new ArrayList<Thread>();
        for (var w = 0; w < writers; w++) {
            var manual = w % 2 == 0;
            threads.add(new Thread(() -> {
                try {
                    for (var i = 0; i < operationsEach; i++) {
                        var node = i % inside.length;
                        Runnable critical = () -> {
                            if (inside[node].incrementAndGet() != 1) {
                                overlaps.incrementAndGet();
                            }
                            Thread.yield();
                            inside[node].decrementAndGet();
                            completed.incrementAndGet();
                        };
                        if (manual) {
                            var held = locking.acquireWriteLock(node);
                            try {
                                assertTrue(held.isSuccess());
                                critical.run();
                            } finally {
                                locking.releaseLock(held);
                            }
                        } else {
                            locking.executeWrite(node, () -> {
                                critical.run();
                                return null;
                            });
                        }
                    }
                } catch (Throwable t) {
                    failures.add(t);
                }
            }));
        }

        cleaner.start();
        threads.forEach(Thread::start);
        for (var thread : threads) {
            thread.join();
        }
        writing.set(false);
        cleaner.join();

        assertEquals(List.of(), List.copyOf(failures));
        assertEquals(0, overlaps.get(), "two writers were inside one node together");
        assertEquals(writers * operationsEach, completed.get());
    }
}
