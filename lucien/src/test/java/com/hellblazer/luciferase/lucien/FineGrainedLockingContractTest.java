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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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

    /** Two holders of one stamp: A and B, A gone, then C, which is given the stamp B has. */
    private static List<FineGrainedLockingStrategy.LockResult> twoHoldersOfOneStamp(
    FineGrainedLockingStrategy<?, ?> locking) {
        var a = locking.acquireReadLock(3L);
        var b = locking.acquireReadLock(3L);
        locking.releaseLock(a);
        var c = locking.acquireReadLock(3L);
        assertEquals(b.getStamp(), c.getStamp(), "precondition: equal stamps");
        return List.of(b, c);
    }

    private static boolean writeLockIsFree(FineGrainedLockingStrategy<?, ?> locking, long node) {
        var attempt = locking.acquireWriteLock(node);
        if (attempt.isSuccess()) {
            locking.releaseLock(attempt);
        }
        return attempt.isSuccess();
    }

    /** Release two holds of one stamp by stamp from two threads at once, many times over. */
    private static void releaseTogether(int trials, Supplier<List<FineGrainedLockingStrategy.LockResult>> acquire,
                                        Consumer<FineGrainedLockingStrategy.LockResult> release, Runnable check)
    throws Exception {
        var pairs = new ArrayBlockingQueue<FineGrainedLockingStrategy.LockResult>(1);
        var start = new CyclicBarrier(2);
        var done = new CyclicBarrier(2);
        var failure = new ConcurrentLinkedQueue<Throwable>();
        var other = new Thread(() -> {
            try {
                for (var i = 0; i < trials; i++) {
                    var mine = pairs.take();
                    start.await(30, TimeUnit.SECONDS);
                    release.accept(mine);
                    done.await(30, TimeUnit.SECONDS);
                }
            } catch (Throwable t) {
                failure.add(t);
            }
        });
        other.setDaemon(true);
        other.start();
        for (var i = 0; i < trials; i++) {
            var pair = acquire.get();
            pairs.put(pair.get(1));
            start.await(30, TimeUnit.SECONDS);
            release.accept(pair.get(0));
            done.await(30, TimeUnit.SECONDS);
            assertEquals(List.of(), List.copyOf(failure));
            check.run();
        }
        other.join();
    }

    @Test
    void readHoldsOfOneStampReleasedByStampAtOnceAreBothReleased() throws Exception {
        var locking = locking(FineGrainedLockingStrategy.defaultConfig().withLockTimeout(1)
                                                        .withDeadlockDetection(false));

        releaseTogether(5_000, () -> twoHoldersOfOneStamp(locking),
                        held -> locking.releaseLock(3L, held.getStamp(), false, false),
                        () -> assertTrue(writeLockIsFree(locking, 3L), "a read hold was left behind"));
    }

    @Test
    void optimisticReadsOfOneStampReleasedByStampAtOnceLeaveNothingBehind() throws Exception {
        var locking = locking(FineGrainedLockingStrategy.highConcurrencyConfig().withDeadlockDetection(false));

        releaseTogether(5_000, () -> {
            var first = locking.acquireReadLock(3L);
            var second = locking.acquireReadLock(3L);
            assertTrue(first.isOptimistic() && first.getStamp() == second.getStamp(), "precondition");
            return List.of(first, second);
        }, held -> locking.releaseLock(3L, held.getStamp(), true, false), () -> {
            cleanEverything(locking);
            assertEquals(0, nodeLocks(locking), "something of a released read was kept");
        });
    }

    @Test
    void releasingOneHolderByStampAndTheOtherByItsResultReleasesBoth() {
        var locking = locking(FineGrainedLockingStrategy.defaultConfig().withLockTimeout(1)
                                                        .withDeadlockDetection(false));

        for (var i = 0; i < 200; i++) {
            var pair = twoHoldersOfOneStamp(locking);

            locking.releaseLock(3L, pair.get(0).getStamp(), false, false);
            locking.releaseLock(pair.get(1));

            assertTrue(writeLockIsFree(locking, 3L), "a read hold was left behind on trial " + i);
        }
    }

    @Test
    void anOptimisticReadThatIsValidatedAndDroppedKeepsNothing() {
        var locking = locking(FineGrainedLockingStrategy.highConcurrencyConfig().withDeadlockDetection(false));
        for (var i = 0; i < 1_000; i++) {
            var read = locking.acquireReadLock(3L);
            assertTrue(read.isOptimistic() && locking.validateOptimisticLock(3L, read.getStamp()));
        }

        cleanEverything(locking);

        assertEquals(0, nodeLocks(locking));
    }

    @Test
    void anOptimisticReadNeverValidatesOnceItsNodeWasWrittenOrItsLockReplaced() {
        var locking = locking(FineGrainedLockingStrategy.highConcurrencyConfig().withDeadlockDetection(false));
        var overwritten = locking.acquireReadLock(3L);
        locking.executeWrite(3L, () -> null);
        assertFalse(locking.validateOptimisticLock(3L, overwritten.getStamp()), "a writer has been through");

        var orphaned = locking.acquireReadLock(4L);
        cleanEverything(locking);
        assertFalse(locking.validateOptimisticLock(4L, orphaned.getStamp()), "the lock is gone");
        var replacement = locking.acquireReadLock(4L); // as new, and as unwritten, as the one that is gone
        assertFalse(locking.validateOptimisticLock(4L, orphaned.getStamp()), "a replacement does not vouch");
        assertTrue(locking.validateOptimisticLock(4L, replacement.getStamp()));
    }

    /**
     * One optimistic read is overtaken before its stamp is named: a writer goes through and a second read is named. The
     * late naming of the first must not displace the second.
     */
    @Test
    void anOvertakenOptimisticReadDoesNotDisplaceALaterOne() {
        var later = new AtomicReference<FineGrainedLockingStrategy.LockResult>();
        var overtake = new AtomicBoolean(true);
        var config = FineGrainedLockingStrategy.highConcurrencyConfig().withDeadlockDetection(false);
        var locking = new FineGrainedLockingStrategy<LongEntityID, String>(
        new Octree<>(new SequentialLongIDGenerator()), config, clock) {
            @Override
            void beforeNaming() {
                if (overtake.getAndSet(false)) {
                    executeWrite(3L, () -> null);
                    later.set(acquireReadLock(3L));
                }
            }
        };

        var first = locking.acquireReadLock(3L);

        assertTrue(locking.validateOptimisticLock(3L, later.get().getStamp()), "nothing was written since the read");
        assertFalse(locking.validateOptimisticLock(3L, first.getStamp()), "a writer has been through");
    }

    /** An interrupted thread is refused the lock and stays interrupted. */
    @Test
    void anInterruptedAcquisitionLeavesTheThreadInterrupted() {
        var locking = locking(FineGrainedLockingStrategy.defaultConfig().withDeadlockDetection(false));
        List<Supplier<FineGrainedLockingStrategy.LockResult>> acquisitions = List.of(
        () -> locking.acquireReadLock(3L), () -> locking.acquireWriteLock(3L));

        for (var acquisition : acquisitions) {
            Thread.currentThread().interrupt();
            var result = acquisition.get();

            assertTrue(Thread.interrupted(), "the interrupt is kept"); // and cleared for the next round
            assertFalse(result.isSuccess());
            assertInstanceOf(InterruptedException.class, result.getError());
        }
        assertTrue(writeLockIsFree(locking, 3L));
    }

    /**
     * Readers give their holds back by stamp and by result in turn, so equal stamps meet in every combination, while
     * writers and the cleanup run. Nothing may be left held.
     */
    @Test
    void readHoldsReleasedEitherWayAreAllGivenBack() throws InterruptedException {
        var locking = locking(FineGrainedLockingStrategy.defaultConfig().withLockTimeout(2_000).withMaxRetries(1)
                                                        .withDeadlockDetection(false));
        var inside = new AtomicInteger();
        var overlaps = new AtomicInteger();
        var failures = new ConcurrentLinkedQueue<Throwable>();
        var running = new AtomicBoolean(true);

        var cleaner = new Thread(() -> {
            while (running.get()) {
                cleanEverything(locking);
            }
        });
        var threads = new ArrayList<Thread>();
        for (var r = 0; r < 4; r++) {
            var byStamp = r % 2 == 0;
            threads.add(new Thread(() -> {
                try {
                    for (var i = 0; i < 5_000; i++) {
                        var held = locking.acquireReadLock(3L);
                        assertTrue(held.isSuccess(), "a reader could not get in");
                        if (inside.get() < 0) {
                            overlaps.incrementAndGet();
                        }
                        if (byStamp || i % 2 == 0) {
                            locking.releaseLock(3L, held.getStamp(), false, false);
                        } else {
                            locking.releaseLock(held);
                        }
                    }
                } catch (Throwable t) {
                    failures.add(t);
                }
            }));
        }
        threads.add(new Thread(() -> {
            try {
                for (var i = 0; i < 2_000; i++) {
                    var held = locking.acquireWriteLock(3L);
                    assertTrue(held.isSuccess(), "the writer could not get in");
                    inside.set(-1);
                    Thread.yield();
                    inside.set(0);
                    locking.releaseLock(3L, held.getStamp(), false, true);
                }
            } catch (Throwable t) {
                failures.add(t);
            }
        }));

        cleaner.start();
        threads.forEach(Thread::start);
        for (var thread : threads) {
            thread.join();
        }
        running.set(false);
        cleaner.join();

        assertEquals(List.of(), List.copyOf(failures));
        assertEquals(0, overlaps.get(), "a reader was inside with a writer");
        assertTrue(writeLockIsFree(locking, 3L), "a read hold was left behind");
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
                                if (i % 4 < 2) {
                                    locking.releaseLock(held);
                                } else {
                                    locking.releaseLock(node, held.getStamp(), false, true);
                                }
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
