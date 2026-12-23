// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Retrying the inputs a parallel bulk insert reports as not inserted must not duplicate any of them
 * (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ParallelBulkInsertRetryTest {

    private static final int  COUNT = 200;
    private static final byte LEVEL = 12;

    private final AtomicLong next = new AtomicLong();

    private static List<Point3f> positions() {
        var random = new Random(0xd0b1e);
        return IntStream.range(0, COUNT)
                        .mapToObj(i -> new Point3f(random.nextInt(900_000), random.nextInt(900_000),
                                                   random.nextInt(900_000)))
                        .toList();
    }

    private static List<String> contents() {
        return IntStream.range(0, COUNT).mapToObj(i -> "content " + i).toList();
    }

    private static ParallelBulkOperations.ParallelConfig config(long lockTimeoutMs) {
        return new ParallelBulkOperations.ParallelConfig().withThreadCount(4)
                                                          .withTaskThreshold(8)
                                                          .withBatchSize(10)
                                                          .withLockTimeout(lockTimeoutMs);
    }

    private Octree<LongEntityID, String> index(EntityIDGenerator<LongEntityID> generator, long lockTimeoutMs) {
        var index = new Octree<LongEntityID, String>(generator);
        index.configureParallelOperations(config(lockTimeoutMs));
        return index;
    }

    private LongEntityID nextId() {
        return new LongEntityID(next.incrementAndGet());
    }

    /** Inserts the inputs again whose places hold no id. */
    private static void retryNulls(Octree<LongEntityID, String> index, List<LongEntityID> ids) {
        var positions = positions();
        var contents = contents();
        var again = IntStream.range(0, ids.size()).filter(i -> ids.get(i) == null).boxed().toList();
        if (!again.isEmpty()) {
            index.insertBatch(again.stream().map(positions::get).toList(),
                              again.stream().map(contents::get).toList(), LEVEL);
        }
    }

    /** Waits for every task of the index's parallel pools to end: the old pools are shut down and awaited. */
    private static void drain(Octree<LongEntityID, String> index) {
        index.configureParallelOperations(config(5_000));
    }

    @Test
    void aRegionThatTimedOutBeforeItBeganStoresNothing() throws InterruptedException {
        var index = index(this::nextId, 100);
        List<LongEntityID> ids;
        index.lock.readLock().lock(); // no region can begin
        try {
            var result = index.insertBatchParallel(positions(), contents(), LEVEL);
            ids = result.getInsertedIds();
            assertTrue(result.hasErrors());
            assertEquals(COUNT, ids.stream().filter(Objects::isNull).count(), "nothing was inserted in time");
            assertEquals(IntStream.range(0, COUNT).boxed().toList(), result.getFailedInputs());
        } finally {
            index.lock.readLock().unlock();
        }

        retryNulls(index, ids);
        drain(index);

        assertEquals(COUNT, index.entityCount(), "each input once");
    }

    /** A region that is storing when the time runs out cannot be stopped, so its ids are waited for. */
    @Test
    void aRegionThatHasBegunIsWaitedFor() throws InterruptedException {
        var release = new CountDownLatch(1);
        // one region, and time enough for it to begin on a stalled runner before the caller first times out
        var index = index(() -> awaitThenNextId(release), 3_000);
        index.configureParallelOperations(config(3_000).withBatchSize(COUNT));
        var caller = Thread.currentThread();
        var returned = new AtomicBoolean();
        // Let the region that holds the write lock go on once the call is past its timeout: it is waiting without
        // one, or it has returned
        var releaser = daemon(() -> {
            while (!returned.get() && !waitingForABegunRegion(caller)) {
                Thread.yield();
            }
            release.countDown();
        });

        List<LongEntityID> ids;
        try {
            ids = index.insertBatchParallel(positions(), contents(), LEVEL).getInsertedIds();
        } finally {
            returned.set(true);
        }
        releaser.join(TimeUnit.SECONDS.toMillis(30));

        assertEquals(COUNT, ids.stream().filter(Objects::nonNull).count(), "the region that had begun reports its ids");
        drain(index);
        assertEquals(COUNT, index.entityCount(), "each input once");
    }

    /**
     * Regions take the lock in turn, so most of them wait behind their siblings far longer than the lock timeout. While
     * the call is getting somewhere none of them is given up.
     */
    @Test
    void aRegionWaitingBehindItsSiblingsIsNotGivenUp() throws InterruptedException {
        var index = index(() -> {
            var id = nextId();
            if (id.getValue() % 50 == 1) {
                sleep(600); // each region of 50 takes longer to store than the timeout
            }
            return id;
        }, 500);
        index.configureParallelOperations(config(500).withBatchSize(50));

        var result = index.insertBatchParallel(positions(), contents(), LEVEL);

        assertEquals(List.of(), result.getFailedInputs());
        assertEquals(List.of(), result.getErrors());
        drain(index);
        assertEquals(COUNT, index.entityCount(), "each input once");
    }

    /**
     * A region that has said it is storing must not then wait for the lock: the caller no longer gives it up, and its
     * wait for it has no timeout. So nothing can get the lock between the claim and the insert.
     */
    @Test
    void aRegionHoldsTheLockFromItsClaimToItsInsert() throws InterruptedException {
        var readerGotIn = new AtomicBoolean();
        var index = new Octree<LongEntityID, String>(this::nextId) {
            @Override
            public List<LongEntityID> insertBatch(List<Point3f> positions, List<String> contents, byte level) {
                var reader = daemon(() -> {
                    var readLock = lock.readLock();
                    if (readLock.tryLock()) {
                        readerGotIn.set(true);
                        readLock.unlock();
                    }
                });
                join(reader);
                return super.insertBatch(positions, contents, level);
            }
        };
        index.configureParallelOperations(config(5_000));

        var result = index.insertBatchParallel(positions(), contents(), LEVEL);

        assertEquals(List.of(), result.getErrors());
        assertFalse(readerGotIn.get(), "another thread took the lock of a region that had claimed itself");
    }

    /**
     * An interrupt while the caller waits for a region that is storing does not end the wait, and is left for the
     * caller. The interrupt comes in the timed wait, or in the untimed one that follows it.
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anInterruptDoesNotEndTheWaitForARegionThatHasBegun(boolean pastTheTimeout) throws InterruptedException {
        var release = new CountDownLatch(1);
        var begun = new CountDownLatch(1);
        var lockTimeout = pastTheTimeout ? 3_000 : 50_000;
        var index = index(() -> {
            begun.countDown();
            return awaitThenNextId(release);
        }, lockTimeout);
        index.configureParallelOperations(config(lockTimeout).withBatchSize(COUNT));
        var caller = Thread.currentThread();
        var returned = new AtomicBoolean();
        var waitedOn = new AtomicBoolean();
        var interrupter = daemon(() -> {
            await(begun);
            while (!(pastTheTimeout ? waitingForABegunRegion(caller) : waitingForARegion(caller))) {
                Thread.yield();
            }
            caller.interrupt();
            // the wait takes the interrupt and goes on, or the call returns
            while (!returned.get() && !(!caller.isInterrupted() && waitingForABegunRegion(caller))) {
                Thread.yield();
            }
            waitedOn.set(!returned.get());
            release.countDown();
        });

        ParallelBulkOperations.ParallelOperationResult<LongEntityID> result;
        boolean interrupted;
        try {
            result = index.insertBatchParallel(positions(), contents(), LEVEL);
        } finally {
            returned.set(true);
            interrupted = Thread.interrupted();
        }
        interrupter.join(TimeUnit.SECONDS.toMillis(30));

        assertTrue(waitedOn.get(), "the call was still waiting after the interrupt");
        assertTrue(interrupted, "the interrupt status is left set");
        assertEquals(List.of(), result.getFailedInputs());
        assertEquals(COUNT, result.getInsertedIds().stream().filter(Objects::nonNull).count());
    }

    /** An interrupt while no region has begun gives them all up: nothing is stored and the interrupt status is left. */
    @Test
    void anInterruptGivesUpTheRegionsThatHaveNotBegun() throws InterruptedException {
        var index = index(this::nextId, 2_000);
        var caller = Thread.currentThread();
        var interrupter = daemon(() -> {
            while (!waitingForARegion(caller)) {
                Thread.yield();
            }
            caller.interrupt();
        });
        ParallelBulkOperations.ParallelOperationResult<LongEntityID> result;
        boolean interrupted;
        index.lock.readLock().lock(); // no region can begin
        try {
            result = index.insertBatchParallel(positions(), contents(), LEVEL);
        } finally {
            interrupted = Thread.interrupted();
            index.lock.readLock().unlock();
        }
        interrupter.join(TimeUnit.SECONDS.toMillis(30));
        drain(index);

        assertTrue(interrupted, "the interrupt status is left set");
        assertEquals(IntStream.range(0, COUNT).boxed().toList(), result.getFailedInputs());
        assertEquals(0, index.entityCount());
        assertTrue(result.getErrors().stream().allMatch(e -> e.getMessage().contains("interrupted")),
                   "given up for the interrupt: " + result.getErrors());
    }

    /**
     * The pool shut down while regions are being handed to it, as by a reconfiguration: the regions it took are stored
     * and the others are not, and the result says which.
     */
    @Test
    void aPoolShutDownDuringSubmissionReportsWhatWasStored() throws Exception {
        var index = index(this::nextId, 5_000);
        index.configureParallelOperations(config(5_000).withWorkStealing(false));
        closeAfterTheFirstTask(index);

        var result = index.insertBatchParallel(positions(), contents(), LEVEL);

        var failed = result.getFailedInputs();
        assertTrue(!failed.isEmpty() && failed.size() < COUNT, "some regions were taken, not all: " + failed.size());
        drain(index);
        assertEquals(COUNT - failed.size(), index.entityCount(), "what is not reported as failed is stored");
        var ids = result.getInsertedIds();
        assertEquals(failed, IntStream.range(0, COUNT).filter(i -> ids.get(i) == null).boxed().toList());
        retryNulls(index, ids);
        assertEquals(COUNT, index.entityCount(), "each input once");
    }

    /** Puts an executor in the pool's place that reconfigures the index as soon as it has taken one task. */
    private static void closeAfterTheFirstTask(Octree<LongEntityID, String> index) throws Exception {
        var field = ParallelBulkOperations.class.getDeclaredField("fixedThreadPool");
        field.setAccessible(true);
        var operations = index.parallelOperations;
        var pool = (ExecutorService) field.get(operations);
        field.set(operations, new AbstractExecutorService() {
            private boolean taken;

            @Override
            public synchronized void execute(Runnable task) {
                pool.execute(task);
                if (!taken) {
                    taken = true;
                    index.configureParallelOperations(config(5_000));
                }
            }

            @Override
            public void shutdown() {
                pool.shutdown();
            }

            @Override
            public List<Runnable> shutdownNow() {
                return pool.shutdownNow();
            }

            @Override
            public boolean isShutdown() {
                return pool.isShutdown();
            }

            @Override
            public boolean isTerminated() {
                return pool.isTerminated();
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
                return pool.awaitTermination(timeout, unit);
            }
        });
    }

    private LongEntityID awaitThenNextId(CountDownLatch latch) {
        await(latch);
        return nextId();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "latch");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static Thread daemon(Runnable task) {
        var thread = new Thread(task);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void join(Thread thread) {
        try {
            thread.join(TimeUnit.SECONDS.toMillis(30));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** In the timed wait for a region. */
    private static boolean waitingForARegion(Thread caller) {
        return caller.getState() == Thread.State.TIMED_WAITING && in(caller, "awaitRegion");
    }

    private static boolean waitingForABegunRegion(Thread caller) {
        return caller.getState() == Thread.State.WAITING && in(caller, "awaitBegunRegion");
    }

    private static boolean in(Thread thread, String method) {
        return Arrays.stream(thread.getStackTrace()).anyMatch(frame -> frame.getMethodName().equals(method));
    }

    /**
     * With ids not tracked there is no place to mark, so a failed region must not leave every place looking as if it
     * had not been inserted.
     */
    @Test
    void withUntrackedIdsAFailedRegionDoesNotMarkTheStoredInputsAsMissing() throws InterruptedException {
        var index = index(() -> {
            var id = nextId();
            if (id.getValue() == 100) {
                throw new IllegalStateException("forced");
            }
            return id;
        }, 5_000);
        var bulk = BulkOperationConfig.highPerformance().withStackBasedBuilder(true).withStackBuilderThreshold(1);
        bulk.getStackBuilderConfig().withTrackInsertedIds(false);
        index.configureBulkOperations(bulk);

        var result = index.insertBatchParallel(positions(), contents(), LEVEL);

        var stored = index.entityCount();
        assertTrue(stored > 0 && stored < COUNT, "one region of several failed: " + stored);
        assertTrue(result.hasErrors());
        var marked = new ArrayList<>(result.getInsertedIds()).stream().filter(Objects::isNull).count();
        assertTrue(marked <= COUNT - stored, marked + " places marked missing, " + (COUNT - stored) + " are");
        assertEquals(COUNT - stored, result.getFailedInputs().size(), "the failed region's inputs, none of them stored");
    }
}
