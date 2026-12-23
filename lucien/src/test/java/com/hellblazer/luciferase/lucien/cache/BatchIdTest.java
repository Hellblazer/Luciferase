package com.hellblazer.luciferase.lucien.cache;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.BulkOperationConfig;
import com.hellblazer.luciferase.lucien.ParallelBulkOperations;
import com.hellblazer.luciferase.lucien.StackBasedTreeBuilder;
import com.hellblazer.luciferase.lucien.cache.KnnCacheCorrectnessTest.Id;
import com.hellblazer.luciferase.lucien.cache.KnnCacheCorrectnessTest.Kind;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ids a batch insert returns are in the order of its input, on every path a batch can take.
 *
 * @author hal.hildebrand
 */
// a separate thread: a generator that repeats used to hold the write lock in a loop that does not end
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BatchIdTest {

    /** Positions whose key order is not their input order: far, near, mid, and then many, some of them equal. */
    private static List<Point3f> positions(int count) {
        var random = new Random(0xba7c);
        var positions = new ArrayList<Point3f>();
        positions.add(new Point3f(900_000, 900_000, 900_000));
        positions.add(new Point3f(10, 10, 10));
        positions.add(new Point3f(40_000, 40_000, 40_000));
        while (positions.size() < count) {
            positions.add(positions.size() % 7 == 0 ? new Point3f(500, 500, 500)
                                                    : new Point3f(random.nextInt(900_000), random.nextInt(900_000),
                                                                  random.nextInt(900_000)));
        }
        return positions;
    }

    private static List<String> contents(int count) {
        var contents = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            contents.add("content " + i);
        }
        return contents;
    }

    private static void check(AbstractSpatialIndex<?, Id, String> index, List<Point3f> positions, List<Id> ids) {
        assertEquals(positions.size(), ids.size(), "ids");
        assertEquals(positions.size(), index.entityCount(), "entities");
        for (int i = 0; i < positions.size(); i++) {
            assertEquals(positions.get(i), index.getEntityPosition(ids.get(i)), "position of id " + i);
            assertEquals("content " + i, index.getEntity(ids.get(i)), "content of id " + i);
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSmallBatch(Kind kind) {
        var index = kind.create();
        var positions = positions(60);

        check(index, positions, index.insertBatch(positions, contents(60), (byte) 12));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aGroupedBatch(Kind kind) {
        var index = kind.create();
        // one level for the whole batch: the entities fall into many groups, stored in another order than given
        index.configureBulkOperations(
        BulkOperationConfig.highPerformance().withBatchSize(5).withDynamicLevelSelection(false));
        var positions = positions(60);

        check(index, positions, index.insertBatch(positions, contents(60), (byte) 12));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aStackBuiltBatchByEveryStrategy(Kind kind) {
        for (var strategy : StackBasedTreeBuilder.BuildStrategy.values()) {
            var index = kind.create();
            var config = BulkOperationConfig.highPerformance()
                                            .withStackBasedBuilder(true)
                                            .withStackBuilderThreshold(1);
            config.getStackBuilderConfig().withStrategy(strategy).withTrackInsertedIds(true);
            index.configureBulkOperations(config);
            var positions = positions(60);

            check(index, positions, index.insertBatch(positions, contents(60), (byte) 12));
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aParallelBatch(Kind kind) throws InterruptedException {
        var index = kind.create();
        var parallel = new ParallelBulkOperations.ParallelConfig().withThreadCount(4)
                                                                  .withTaskThreshold(8)
                                                                  .withBatchSize(10);
        index.configureParallelOperations(parallel);
        var positions = positions(200);
        // two of the four ranges the batch is cut into begin in one cell: neither may replace the other
        for (int i = 0; i < 120; i++) {
            positions.set(3 + i, new Point3f(500, 500, 500));
        }

        var result = index.insertBatchParallel(positions, contents(200), (byte) 12);

        check(index, positions, result.getInsertedIds());
    }

    /** A region that fails leaves its inputs' places empty: the other ids do not move up into them. */
    @Test
    void aParallelRegionThatThrowsKeepsThePlacesOfItsInputs() throws InterruptedException {
        var calls = new AtomicInteger();
        var index = parallel(() -> {
            var call = calls.incrementAndGet();
            if (call == 100) {
                throw new IllegalStateException("forced");
            }
            return new Id(call);
        }, 5000);
        var positions = positions(200);

        var result = index.insertBatchParallel(positions, contents(200), (byte) 12);

        var ids = result.getInsertedIds();
        assertEquals(200, ids.size(), "one place per input");
        var inserted = ids.stream().filter(Objects::nonNull).count();
        assertTrue(inserted > 0 && inserted < 200, "one region of several failed: " + inserted);
        assertEquals(inserted, index.entityCount());
        assertEquals((int) inserted, result.getStatistics().get("successfulInsertions").intValue());
        assertTrue(result.hasErrors());
        for (int i = 0; i < 200; i++) {
            if (ids.get(i) != null) {
                assertEquals(positions.get(i), index.getEntityPosition(ids.get(i)), "position of id " + i);
                assertEquals("content " + i, index.getEntity(ids.get(i)), "content of id " + i);
            }
        }
    }

    /** No region can store while another thread holds the lock: each is given up when its time runs out. */
    @Test
    void aParallelRegionThatTimesOutIsReported() throws Exception {
        var calls = new AtomicInteger();
        var index = parallel(() -> new Id(calls.incrementAndGet()), 100);
        var lockField = AbstractSpatialIndex.class.getDeclaredField("lock");
        lockField.setAccessible(true);
        var lock = (ReadWriteLock) lockField.get(index);
        lock.readLock().lock();
        try {
            var result = index.insertBatchParallel(positions(200), contents(200), (byte) 12);

            assertEquals(Collections.nCopies(200, null), result.getInsertedIds());
            assertTrue(result.hasErrors());
            assertTrue(result.getErrors().getFirst().getMessage().contains("did not begin"),
                       result.getErrors().getFirst().getMessage());
            assertEquals(IntStream.range(0, 200).boxed().toList(), result.getFailedInputs());
        } finally {
            lock.readLock().unlock();
        }
    }

    @Test
    void aSingleThreadedParallelInsertThatFailsKeepsItsPlaces() throws InterruptedException {
        var index = parallel(() -> {
            throw new IllegalStateException("forced");
        }, 5000);

        var result = index.insertBatchParallel(positions(10), contents(10), (byte) 12);

        assertEquals(Collections.nCopies(10, null), result.getInsertedIds());
        assertTrue(result.hasErrors());
    }

    private static Octree<Id, String> parallel(EntityIDGenerator<Id> generator, long lockTimeoutMs) {
        var index = new Octree<Id, String>(generator);
        index.configureParallelOperations(new ParallelBulkOperations.ParallelConfig().withThreadCount(4)
                                                                                     .withTaskThreshold(8)
                                                                                     .withBatchSize(10)
                                                                                     .withLockTimeout(lockTimeoutMs));
        return index;
    }

    @Test
    void untrackedIdsGiveAnEmptyList() {
        var index = Kind.OCTREE.create();
        var config = BulkOperationConfig.highPerformance().withStackBasedBuilder(true).withStackBuilderThreshold(1);
        config.getStackBuilderConfig().withTrackInsertedIds(false);
        index.configureBulkOperations(config);

        assertEquals(List.of(), index.insertBatch(positions(20), contents(20), (byte) 12));
        assertEquals(20, index.entityCount());
    }

    private static Octree<Id, String> repeating(int period) {
        var next = new AtomicInteger();
        EntityIDGenerator<Id> generator = () -> new Id(Math.floorMod(next.getAndIncrement(), period));
        return new Octree<>(generator);
    }

    @Test
    void aGeneratorThatRepeatsTakenIdsFails() {
        var index = repeating(2);
        var point = new Point3f(100, 100, 100);
        index.insert(point, (byte) 12, "one");
        index.insert(point, (byte) 12, "two");

        var failure = assertThrows(IllegalStateException.class, () -> index.insert(point, (byte) 12, "three"));
        assertTrue(failure.getMessage().contains("repeats"), failure.getMessage());
        assertEquals(2, index.entityCount());
    }

    @Test
    void aGeneratorThatRepeatsWithinABatchFails() {
        var index = repeating(3);
        var positions = positions(5);

        assertThrows(IllegalStateException.class, () -> index.insertBatch(positions, contents(5), (byte) 12));
        assertEquals(0, index.entityCount(), "nothing of the batch");
    }

    @Test
    void aGeneratorWithAsManyIdsAsTheBatchServesIt() {
        var index = repeating(5);
        var positions = positions(5);

        check(index, positions, index.insertBatch(positions, contents(5), (byte) 12));
    }
}
