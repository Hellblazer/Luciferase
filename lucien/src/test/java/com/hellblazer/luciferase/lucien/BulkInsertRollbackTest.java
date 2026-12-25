// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A batch insert that throws stores nothing, so that the inputs a parallel bulk insert reports as not inserted can be
 * inserted again without duplicating any (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BulkInsertRollbackTest {

    /** The strategy {@code insertBatch} stores a batch by. */
    enum Path { DIRECT, DEFERRED, STACK, STACK_UNTRACKED }

    /** How the batch is handed in: regions on the pool, the small-batch path, or {@code insertBatch} itself. */
    enum Call { PARALLEL, SMALL, SEQUENTIAL }

    private static final byte LEVEL = 12;

    private final AtomicLong    next    = new AtomicLong();
    private final AtomicBoolean armed   = new AtomicBoolean(true);
    private final AtomicInteger changes = new AtomicInteger();

    private static List<Point3f> positions(int count) {
        var random = new Random(0xd0b1e);
        return IntStream.range(0, count)
                        .mapToObj(i -> new Point3f(random.nextInt(900_000), random.nextInt(900_000),
                                                   random.nextInt(900_000)))
                        .toList();
    }

    private static List<String> contents(int count) {
        return IntStream.range(0, count).mapToObj(i -> "content " + i).toList();
    }

    private LongEntityID nextId() {
        return new LongEntityID(next.incrementAndGet());
    }

    private static void configure(Octree<LongEntityID, String> index, Path path) {
        index.configureParallelOperations(new ParallelBulkOperations.ParallelConfig().withThreadCount(4)
                                                                                     .withTaskThreshold(8)
                                                                                     .withBatchSize(10)
                                                                                     .withLockTimeout(30_000));
        var bulk = new BulkOperationConfig();
        switch (path) {
            case DIRECT -> {
            }
            case DEFERRED -> bulk.withDeferredSubdivision(true);
            case STACK, STACK_UNTRACKED -> {
                bulk = BulkOperationConfig.highPerformance().withStackBasedBuilder(true).withStackBuilderThreshold(1);
                bulk.getStackBuilderConfig().withTrackInsertedIds(path == Path.STACK);
            }
        }
        index.configureBulkOperations(bulk);
    }

    private static Stream<Arguments> pathsAndCalls() {
        return Stream.of(Path.values())
                     .flatMap(path -> Stream.of(Call.values()).map(call -> Arguments.of(path, call)));
    }

    /**
     * A change listener that throws part way through, and goes on throwing while the batch is taken out again. The
     * batch fails; nothing of it stays.
     */
    @ParameterizedTest
    @MethodSource("pathsAndCalls")
    void aBatchFailedByAListenerStoresNothing(Path path, Call call) throws InterruptedException {
        var count = call == Call.SMALL ? 20 : 200;
        var positions = positions(count);
        var contents = contents(count);
        var index = new Octree<LongEntityID, String>(this::nextId);
        configure(index, path);
        // two changes for each entity: a parallel call gets some of its regions of 25 in before this
        var failAt = call == Call.SMALL ? 15 : 150;
        index.getEntityManager().addChangeListener(id -> {
            if (armed.get() && changes.incrementAndGet() >= failAt) {
                throw new IllegalStateException("forced");
            }
        });

        if (call == Call.SEQUENTIAL) {
            assertThrows(IllegalStateException.class, () -> index.insertBatch(positions, contents, LEVEL));
            armed.set(false);
            assertHolds(index, List.of());
            index.insertBatch(positions, contents, LEVEL);
        } else {
            var result = index.insertBatchParallel(positions, contents, LEVEL);
            armed.set(false);
            var failed = result.getFailedInputs();
            assertTrue(result.hasErrors() && !failed.isEmpty(), "the listener failed the batch");
            assertHolds(index, IntStream.range(0, count)
                                        .filter(i -> !failed.contains(i))
                                        .mapToObj(contents::get)
                                        .toList());
            retry(index, positions, contents, failed);
        }

        assertHolds(index, contents);
    }

    /** The ghost update runs after the batch is stored; one that throws takes the batch out again. */
    @ParameterizedTest
    @EnumSource(Call.class)
    void aBatchFailedByTheGhostUpdateStoresNothing(Call call) throws InterruptedException {
        var count = call == Call.SMALL ? 20 : 200;
        var positions = positions(count);
        var contents = contents(count);
        var updates = new AtomicInteger();
        var index = new Octree<LongEntityID, String>(this::nextId) {
            @Override
            protected void triggerGhostUpdateAfterBulkInsert() {
                if (updates.incrementAndGet() == (call == Call.PARALLEL ? 2 : 1)) {
                    throw new IllegalStateException("forced");
                }
            }
        };
        configure(index, Path.DIRECT);

        if (call == Call.SEQUENTIAL) {
            assertThrows(IllegalStateException.class, () -> index.insertBatch(positions, contents, LEVEL));
            assertHolds(index, List.of());
            index.insertBatch(positions, contents, LEVEL);
        } else {
            var result = index.insertBatchParallel(positions, contents, LEVEL);
            var failed = result.getFailedInputs();
            assertEquals(call == Call.PARALLEL ? 25 : count, failed.size(), "one region, or the whole small batch");
            assertEquals(count - failed.size(), index.entityCount(), "what is not reported as failed");
            retry(index, positions, contents, failed);
        }

        assertHolds(index, contents);
    }

    private static void retry(Octree<LongEntityID, String> index, List<Point3f> positions, List<String> contents,
                              List<Integer> failed) {
        index.insertBatch(failed.stream().map(positions::get).toList(), failed.stream().map(contents::get).toList(),
                          LEVEL);
    }

    /** The index holds one entity for each of the contents and no other, each in a node, and no node holds another. */
    private static void assertHolds(Octree<LongEntityID, String> index, List<String> contents) {
        var manager = index.getEntityManager();
        var ids = manager.getAllEntityIds();
        assertEquals(contents.stream().sorted().toList(),
                     ids.stream().map(manager::getEntityContent).sorted().toList());
        var inNodes = index.nodes()
                           .flatMap((SpatialIndex.SpatialNode<MortonKey, LongEntityID> node) -> node.entityIds()
                                                                                                    .stream())
                           .collect(Collectors.toSet());
        assertEquals(new HashSet<>(ids), inNodes, "the nodes hold the entities and nothing else");
    }
}
