// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        var index = index(() -> {
            try {
                assertTrue(release.await(30, TimeUnit.SECONDS), "released");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            return nextId();
        }, 100);
        var caller = Thread.currentThread();
        var returned = new AtomicBoolean();
        // Let the region that holds the write lock go on once the call is past its timeouts: it is waiting without
        // one, or it has returned
        var releaser = new Thread(() -> {
            while (!returned.get() && !waitingForABegunRegion(caller)) {
                Thread.yield();
            }
            release.countDown();
        });
        releaser.setDaemon(true);
        releaser.start();

        List<LongEntityID> ids;
        try {
            ids = index.insertBatchParallel(positions(), contents(), LEVEL).getInsertedIds();
        } finally {
            returned.set(true);
        }
        releaser.join(TimeUnit.SECONDS.toMillis(30));

        assertTrue(ids.stream().anyMatch(Objects::nonNull), "the region that had begun reports its ids");
        retryNulls(index, ids);
        drain(index);
        assertEquals(COUNT, index.entityCount(), "each input once");
    }

    private static boolean waitingForABegunRegion(Thread caller) {
        return caller.getState() == Thread.State.WAITING && java.util.Arrays.stream(caller.getStackTrace()).anyMatch(
        frame -> frame.getMethodName().equals("awaitBegunRegion"));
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
        var failed = result.getFailedInputs();
        assertTrue(failed.size() >= COUNT - stored && failed.size() < COUNT,
                   "the failed region's inputs, and only a region's: " + failed.size());
    }
}
