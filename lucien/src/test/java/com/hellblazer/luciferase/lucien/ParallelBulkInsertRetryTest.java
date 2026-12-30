// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.Collections;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.UnaryOperator;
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
        // Let the region that holds the write lock go on once the call is past its timeout: it is waiting for a region
        // that has begun, or it has returned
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
        assertFalse(releaser.isAlive(), "the releasing thread did not finish");

        assertEquals(COUNT, ids.stream().filter(Objects::nonNull).count(), "the region that had begun reports its ids");
        drain(index);
        assertEquals(COUNT, index.entityCount(), "each input once");
    }

    /**
     * Regions take the lock in turn, so most of them wait behind their siblings, however long those take. While a region
     * is storing, none is given up. The executor keeps the tasks: the caller's first wait starts another region than the
     * one awaited, which does not end until three waits have timed out.
     */
    @Test
    void aRegionWaitingBehindItsSiblingsIsNotGivenUp() throws Exception {
        var begun = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var index = index(() -> {
            begun.countDown();
            await(release);
            return nextId();
        }, 5_000);
        index.configureParallelOperations(config(5_000).withBatchSize(50).withWorkStealing(false));
        var tasks = new CopyOnWriteArrayList<FutureTask<?>>();
        var waits = new AtomicInteger();
        replacePool(index, pool -> new ForwardingExecutor(pool) {
            @Override
            protected <T> RunnableFuture<T> newTaskFor(Callable<T> callable) {
                return new FutureTask<T>(callable) {
                    @Override
                    public T get(long timeout, TimeUnit unit)
                    throws InterruptedException, ExecutionException, TimeoutException {
                        var wait = waits.incrementAndGet();
                        if (wait == 1) {
                            var awaited = this;
                            pool.execute(tasks.stream().filter(task -> task != awaited).findFirst().orElseThrow());
                            await(begun);
                        }
                        if (wait <= 3) {
                            throw new TimeoutException("scripted");
                        }
                        if (wait == 4) {
                            release.countDown();
                            tasks.forEach(pool::execute); // a task that is running or has run does not run again
                        }
                        return get();
                    }
                };
            }

            @Override
            public void execute(Runnable task) {
                tasks.add((FutureTask<?>) task);
            }
        });

        var result = index.insertBatchParallel(positions(), contents(), LEVEL);

        assertTrue(waits.get() >= 4, "the waits timed out");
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
     * caller. The interrupt comes while the region may still be given up, or in the wait that follows, for a region that
     * has begun.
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
        assertFalse(interrupter.isAlive(), "the interrupting thread did not finish");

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
        assertFalse(interrupter.isAlive(), "the interrupting thread did not finish");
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

    /**
     * A change listener that takes a lock the caller holds can never return: the region storing waits for the caller,
     * which waits for the region. The call gives that region up, and the others, and says why; the region takes out
     * what it stored once the caller lets the lock go.
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aRegionWaitingForALockTheCallerHoldsIsGivenUp(boolean reentrantLock) throws Exception {
        var monitor = new Object();
        var lock = new ReentrantLock();
        var begun = new CountDownLatch(1);
        var index = index(this::nextId, 100);
        index.configureParallelOperations(config(100).withWorkStealing(false));
        submitAfterARegionHasBegun(index, begun);
        index.getEntityManager().addChangeListener(id -> {
            begun.countDown();
            if (reentrantLock) {
                lock.lock();
                lock.unlock();
            } else {
                synchronized (monitor) {
                    Thread.onSpinWait();
                }
            }
        });

        ParallelBulkOperations.ParallelOperationResult<LongEntityID> result;
        if (reentrantLock) {
            lock.lock();
            try {
                result = index.insertBatchParallel(positions(), contents(), LEVEL);
            } finally {
                lock.unlock();
            }
        } else {
            synchronized (monitor) {
                result = index.insertBatchParallel(positions(), contents(), LEVEL);
            }
        }

        assertEquals(IntStream.range(0, COUNT).boxed().toList(), result.getFailedInputs());
        assertTrue(result.getErrors().stream().anyMatch(e -> e.getMessage().contains("the calling thread holds")),
                   "says why: " + result.getErrors());
        drain(index);
        assertEquals(0, index.entityCount(), "the region given up has taken out what it stored");
        assertEquals(0, index.nodes().count());
        retryNulls(index, result.getInsertedIds());
        assertEquals(COUNT, index.entityCount(), "each input once");
    }

    /** The same when the lock is met while a batch that failed in its ghost update is being taken out. */
    @Test
    void aRollbackWaitingForALockTheCallerHoldsIsGivenUp() throws Exception {
        var monitor = new Object();
        var begun = new CountDownLatch(1);
        var index = new Octree<LongEntityID, String>(this::nextId) {
            @Override
            protected void triggerGhostUpdateAfterBulkInsert() {
                throw new IllegalStateException("forced");
            }
        };
        index.configureParallelOperations(config(100).withBatchSize(COUNT).withWorkStealing(false)); // one region
        submitAfterARegionHasBegun(index, begun);
        var manager = index.getEntityManager();
        manager.addChangeListener(id -> {
            begun.countDown();
            if (!manager.containsEntity(id)) {
                synchronized (monitor) {
                    Thread.onSpinWait();
                }
            }
        });

        ParallelBulkOperations.ParallelOperationResult<LongEntityID> result;
        synchronized (monitor) {
            result = index.insertBatchParallel(positions(), contents(), LEVEL);
        }

        assertEquals(COUNT, result.getFailedInputs().size());
        drain(index);
        assertEquals(0, index.entityCount());
    }

    /**
     * The lock a region waits for is held by a thread that waits for the caller: the caller is waited for all the same,
     * through the owners in turn.
     */
    @Test
    void aRegionWaitingThroughAnotherThreadForTheCallerIsGivenUp() throws Exception {
        var monitor = new Object();
        var lock = new ReentrantLock();
        var lockHeld = new CountDownLatch(1);
        var begun = new CountDownLatch(1);
        var index = index(this::nextId, 100);
        index.configureParallelOperations(config(100).withWorkStealing(false));
        submitAfterARegionHasBegun(index, begun);
        index.getEntityManager().addChangeListener(id -> {
            begun.countDown();
            lock.lock();
            lock.unlock();
        });
        var between = new Thread(() -> {
            lock.lock();
            try {
                lockHeld.countDown();
                synchronized (monitor) {
                    Thread.onSpinWait();
                }
            } finally {
                lock.unlock();
            }
        });
        between.setDaemon(true);

        var done = new FutureTask<ParallelBulkOperations.ParallelOperationResult<LongEntityID>>(() -> {
            synchronized (monitor) {
                between.start();
                await(lockHeld);
                while (between.getState() != Thread.State.BLOCKED) {
                    Thread.yield();
                }
                return index.insertBatchParallel(positions(), contents(), LEVEL);
            }
        });
        daemon(done);
        var result = done.get(30, TimeUnit.SECONDS);
        join(between);

        assertEquals(COUNT, result.getFailedInputs().size());
        drain(index);
        assertEquals(0, index.entityCount());
    }

    /** A region the caller is already waiting for, as one that has begun, comes to need a lock the caller holds. */
    @Test
    void aBegunRegionThatComesToNeedTheCallersLockIsGivenUp() throws Exception {
        var lock = new ReentrantLock();
        var begun = new CountDownLatch(1);
        var caller = new AtomicReference<Thread>();
        var index = index(this::nextId, 100);
        index.configureParallelOperations(config(100).withThreadCount(1).withWorkStealing(false));
        submitAfterARegionHasBegun(index, begun);
        var waited = new AtomicBoolean();
        var seenWaiting = new AtomicBoolean();
        index.getEntityManager().addChangeListener(id -> {
            begun.countDown();
            // The first call takes the lock only once the caller waits for this region as for one that has begun
            if (waited.compareAndSet(false, true)) {
                var clock = Clock.system();
                for (var deadline = clock.nanoTime() + 20_000_000_000L; clock.nanoTime() < deadline; ) {
                    if (waitingForABegunRegion(caller.get())) {
                        seenWaiting.set(true);
                        break;
                    }
                    Thread.yield();
                }
            }
            lock.lock();
            lock.unlock();
        });

        var done = new FutureTask<ParallelBulkOperations.ParallelOperationResult<LongEntityID>>(() -> {
            caller.set(Thread.currentThread());
            lock.lock();
            try {
                // All at one point, so one region: the one that begins is the one the caller waits for
                var point = Collections.nCopies(COUNT, new Point3f(100, 100, 100));
                return index.insertBatchParallel(point, contents(), LEVEL);
            } finally {
                lock.unlock();
            }
        });
        daemon(done);
        var result = done.get(30, TimeUnit.SECONDS);

        assertTrue(seenWaiting.get(), "the region came to need the lock while the caller waited for it as begun");
        assertEquals(COUNT, result.getFailedInputs().size());
        drain(index);
        assertEquals(0, index.entityCount());
    }

    /** A ghost update that waits for the caller is met like a change listener that does: the region takes itself out. */
    @Test
    void aGhostUpdateWaitingForALockTheCallerHoldsIsGivenUp() throws Exception {
        var monitor = new Object();
        var index = new Octree<LongEntityID, String>(this::nextId) {
            @Override
            protected void triggerGhostUpdateAfterBulkInsert() {
                synchronized (monitor) {
                    Thread.onSpinWait();
                }
            }
        };
        index.configureParallelOperations(config(100));

        var done = new FutureTask<ParallelBulkOperations.ParallelOperationResult<LongEntityID>>(() -> {
            synchronized (monitor) {
                return index.insertBatchParallel(positions(), contents(), LEVEL);
            }
        });
        daemon(done);
        var result = done.get(30, TimeUnit.SECONDS);

        assertEquals(COUNT, result.getFailedInputs().size());
        drain(index);
        assertEquals(0, index.entityCount(), "the region given up has taken out what it stored");
        assertEquals(0, index.nodes().count());
    }

    /** An Error from a listener is recorded against the inputs, however the batch is stored. */
    @ParameterizedTest
    @ValueSource(ints = { 8, 1_000 })
    void anErrorFromAListenerIsReportedInTheResult(int taskThreshold) throws InterruptedException {
        var index = index(this::nextId, 5_000);
        index.configureParallelOperations(config(5_000).withTaskThreshold(taskThreshold));
        index.getEntityManager().addChangeListener(id -> {
            throw new AssertionError("from a listener");
        });

        var result = index.insertBatchParallel(positions(), contents(), LEVEL);

        assertEquals(COUNT, result.getFailedInputs().size());
        assertFalse(result.getErrors().isEmpty());
        drain(index);
        assertEquals(0, index.entityCount());
    }

    /** A region blocked on a lock that another thread holds will go on, and is waited for. */
    @Test
    void aRegionWaitingForAnotherThreadsLockIsWaitedFor() throws Exception {
        var monitor = new Object();
        var held = new CountDownLatch(1);
        var isBlocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var blocked = new AtomicReference<Thread>();
        var index = index(this::nextId, 5_000);
        index.configureParallelOperations(config(5_000).withBatchSize(COUNT).withWorkStealing(false)); // one region
        var timeouts = new AtomicInteger(3);
        replacePool(index, pool -> new ForwardingExecutor(pool) {
            @Override
            protected <T> RunnableFuture<T> newTaskFor(Callable<T> callable) {
                // each wait ends with the region blocked
                return timingOut(callable, timeouts, () -> await(isBlocked), release);
            }
        });
        index.getEntityManager().addChangeListener(id -> {
            blocked.compareAndSet(null, Thread.currentThread());
            synchronized (monitor) {
                Thread.onSpinWait();
            }
        });
        var holder = daemon(() -> {
            synchronized (monitor) {
                held.countDown();
                while (blocked.get() == null || blocked.get().getState() != Thread.State.BLOCKED) {
                    Thread.yield();
                }
                isBlocked.countDown();
                await(release);
            }
        });
        await(held);

        var result = index.insertBatchParallel(positions(), contents(), LEVEL);
        join(holder);

        assertTrue(timeouts.get() <= 0, "the waits timed out");
        assertEquals(List.of(), result.getFailedInputs());
        drain(index);
        assertEquals(COUNT, index.entityCount(), "each input once");
    }

    /**
     * A region that ended while the awaited one was waiting is progress, though nothing is storing when the wait times
     * out. The executor keeps the tasks and runs them from inside the caller's timed waits, so the order is forced and no
     * time passes: the first wait runs one other region and times out, the next runs the rest.
     */
    @Test
    void aRegionIsNotGivenUpWhenAnotherEndedDuringItsWait() throws Exception {
        var index = index(this::nextId, 5_000);
        index.configureParallelOperations(config(5_000).withWorkStealing(false));
        var tasks = new CopyOnWriteArrayList<FutureTask<?>>();
        var waits = new AtomicInteger();
        replacePool(index, pool -> new ForwardingExecutor(pool) {
            @Override
            protected <T> RunnableFuture<T> newTaskFor(Callable<T> callable) {
                return new FutureTask<T>(callable) {
                    @Override
                    public T get(long timeout, TimeUnit unit)
                    throws InterruptedException, ExecutionException, TimeoutException {
                        if (waits.incrementAndGet() == 1) {
                            var awaited = this;
                            tasks.stream().filter(task -> task != awaited).findFirst().orElseThrow().run();
                            throw new TimeoutException("scripted");
                        }
                        tasks.forEach(FutureTask::run); // a task that has run does not run again
                        return get();
                    }
                };
            }

            @Override
            public void execute(Runnable task) {
                tasks.add((FutureTask<?>) task);
            }
        });

        var result = index.insertBatchParallel(positions(), contents(), LEVEL);

        assertEquals(List.of(), result.getFailedInputs());
        assertTrue(tasks.size() > 1, "several regions");
        assertEquals(COUNT, index.entityCount(), "each input once");
    }

    /**
     * A region claims itself and stores under one hold of the write lock. From the moment a region first lets go of the
     * lock, the lock here is as if another thread had it: whoever gets it next steps back until the test opens the gate.
     * A region that had let go between claiming and storing would now be waiting at the gate, and the call, which waits
     * for a region that has claimed itself without a timeout, with it. The executor hands the other regions to the pool
     * only once the first has let go, so how long anything takes does not change what is stored.
     */
    @Test
    void aClaimedRegionDoesNotWaitForTheLockAgain() throws Exception {
        var index = index(this::nextId, 100);
        index.configureParallelOperations(config(100).withWorkStealing(false));
        var released = new CountDownLatch(1);
        var gate = new CountDownLatch(1);
        var waitedOut = new AtomicBoolean();
        var lock = new ReentrantReadWriteLock() {
            private final WriteLock write = new WriteLock(this) {
                @Override
                public void lock() {
                    super.lock();
                    if (released.getCount() == 0 && getHoldCount() == 1) {
                        super.unlock();
                        try {
                            // a hang guard: the test opens the gate as soon as the call returns
                            if (!gate.await(20, TimeUnit.SECONDS)) {
                                waitedOut.set(true);
                            }
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                        super.lock();
                    }
                }

                @Override
                public void unlock() {
                    if (getHoldCount() == 1) {
                        released.countDown(); // while still held, so every later holder sees it
                    }
                    super.unlock();
                }
            };

            @Override
            public WriteLock writeLock() {
                return write;
            }
        };
        var field = AbstractSpatialIndex.class.getDeclaredField("lock");
        field.setAccessible(true);
        field.set(index, lock); // the lock a region waits for; the insert itself keeps the index's own
        replacePool(index, pool -> new ForwardingExecutor(pool) {
            private boolean first = true;

            @Override
            public synchronized void execute(Runnable task) {
                super.execute(task);
                if (first) {
                    first = false;
                    await(released);
                }
            }
        });

        ParallelBulkOperations.ParallelOperationResult<LongEntityID> result;
        try {
            result = index.insertBatchParallel(positions(), contents(), LEVEL);
        } finally {
            gate.countDown();
        }

        assertFalse(waitedOut.get(), "the call waited for a region that was waiting for the lock");
        assertEquals(COUNT - 25, result.getFailedInputs().size(), "one region of eight stored, the others given up");
        drain(index);
        assertEquals(25, index.entityCount(), "what is not reported as failed is stored");
    }

    /**
     * Holds the submission of the first region until {@code begun} opens, so the caller's waits start when a region is
     * already storing: how long a thread takes to start does not change which region that is.
     */
    private static void submitAfterARegionHasBegun(Octree<LongEntityID, String> index, CountDownLatch begun)
    throws Exception {
        replacePool(index, pool -> new ForwardingExecutor(pool) {
            private boolean first = true;

            @Override
            public synchronized void execute(Runnable task) {
                super.execute(task);
                if (first) {
                    first = false;
                    await(begun);
                }
            }
        });
    }

    /** Hands everything to {@code pool}; a test changes what it wants of it. */
    private static class ForwardingExecutor extends AbstractExecutorService {
        private final ExecutorService pool;

        ForwardingExecutor(ExecutorService pool) {
            this.pool = pool;
        }

        @Override
        public void execute(Runnable task) {
            pool.execute(task);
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
    }

    /**
     * A task whose first {@code timeouts} timed waits time out at once; the next one opens {@code release} and waits
     * without a timeout. Every timed wait runs {@code before} first.
     */
    private static <T> FutureTask<T> timingOut(Callable<T> callable, AtomicInteger timeouts, Runnable before,
                                               CountDownLatch release) {
        return new FutureTask<T>(callable) {
            @Override
            public T get(long timeout, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
                before.run();
                if (timeouts.getAndDecrement() > 0) {
                    throw new TimeoutException("scripted");
                }
                release.countDown();
                return get();
            }
        };
    }

    /** Replaces the fixed pool of the index's parallel operations. */
    private static void replacePool(Octree<LongEntityID, String> index, UnaryOperator<ExecutorService> replacement)
    throws Exception {
        var field = ParallelBulkOperations.class.getDeclaredField("fixedThreadPool");
        field.setAccessible(true);
        var operations = index.parallelOperations;
        field.set(operations, replacement.apply((ExecutorService) field.get(operations)));
    }

    /** Puts an executor in the pool's place that reconfigures the index as soon as it has taken one task. */
    private static void closeAfterTheFirstTask(Octree<LongEntityID, String> index) throws Exception {
        replacePool(index, pool -> new ForwardingExecutor(pool) {
            private boolean taken;

            @Override
            public synchronized void execute(Runnable task) {
                super.execute(task);
                if (!taken) {
                    taken = true;
                    index.configureParallelOperations(config(5_000));
                }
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
        assertFalse(thread.isAlive(), () -> thread.getName() + " did not finish");
    }

    /** In the timed wait for a region. */
    private static boolean waitingForARegion(Thread caller) {
        return caller.getState() == Thread.State.TIMED_WAITING && in(caller, "awaitRegion")
        && !in(caller, "awaitBegunRegion");
    }

    private static boolean waitingForABegunRegion(Thread caller) {
        return caller.getState() == Thread.State.TIMED_WAITING && in(caller, "awaitBegunRegion");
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
