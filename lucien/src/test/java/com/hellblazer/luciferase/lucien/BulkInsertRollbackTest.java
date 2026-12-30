// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import org.junit.jupiter.api.Test;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A batch insert that throws stores nothing, so that the inputs a parallel bulk insert reports as not inserted can be
 * inserted again without duplicating any, on every index (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BulkInsertRollbackTest {

    /** The strategy {@code insertBatch} stores a batch by. */
    enum Path { DIRECT, DEFERRED, STACK, STACK_UNTRACKED }

    /** How the batch is handed in: regions on the pool, the small-batch path, or {@code insertBatch} itself. */
    enum Call { PARALLEL, SMALL, SEQUENTIAL }

    private static final byte LEVEL = IndexKind.LEVEL;

    private final AtomicLong    next    = new AtomicLong();
    private final AtomicBoolean armed   = new AtomicBoolean(true);
    private final AtomicInteger changes = new AtomicInteger();

    private static List<Point3f> positions(int count) {
        return IndexKind.positions(0xd0b1e, count);
    }

    private static List<String> contents(int count) {
        return IntStream.range(0, count).mapToObj(i -> "content " + i).toList();
    }

    private LongEntityID nextId() {
        return new LongEntityID(next.incrementAndGet());
    }

    private AbstractSpatialIndex<?, LongEntityID, String> create(IndexKind kind) {
        return kind.create(this::nextId, () -> {
        });
    }

    private static void configure(AbstractSpatialIndex<?, LongEntityID, String> index, Path path) {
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

    private static Stream<Arguments> kindsPathsAndCalls() {
        return Stream.of(IndexKind.values())
                     .flatMap(kind -> Stream.of(Path.values())
                                            .flatMap(path -> Stream.of(Call.values())
                                                                   .map(call -> Arguments.of(kind, path, call))));
    }

    private static Stream<Arguments> kindsAndCalls() {
        return Stream.of(IndexKind.values())
                     .flatMap(kind -> Stream.of(Call.values()).map(call -> Arguments.of(kind, call)));
    }

    /**
     * A change listener that throws part way through, and goes on throwing while the batch is taken out again. The
     * batch fails; nothing of it stays.
     */
    @ParameterizedTest
    @MethodSource("kindsPathsAndCalls")
    void aBatchFailedByAListenerStoresNothing(IndexKind kind, Path path, Call call) throws InterruptedException {
        var count = call == Call.SMALL ? 20 : 200;
        var positions = positions(count);
        var contents = contents(count);
        var index = create(kind);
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

    /**
     * A held entity that a failed load wrote again is passed down from its node, which the load had split: the split
     * stays, for the held entity the load did not write is in a child of it, and the entity is left as it would have
     * left it.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aHeldEntityIsPassedDownFromANodeTheFailedLoadSplit() {
        var fail = new AtomicBoolean();
        var index = (Tetree<LongEntityID, String>) IndexKind.TETREE.create(this::nextId, () -> {
            if (fail.get()) {
                throw new IllegalStateException("forced");
            }
        });
        // four points of one tetrahedron of a cell at LEVEL, one more than a node holds before it splits
        var at = IntStream.range(0, 4).mapToObj(i -> new Point3f(1000 + 100 * i, 500 + 50 * i, 100 + 20 * i)).toList();
        var held = index.insert(at.get(0), LEVEL, "held");
        // not in the load: undoing the load empties no child that holds it, so the node stays split
        var other = index.insert(at.get(3), LEVEL, "other");
        var load = IntStream.range(0, 3)
                            .mapToObj(i -> new Tetree.EntityData<>(i == 0 ? held : nextId(), at.get(i), LEVEL, "held"))
                            .toList();
        fail.set(true);

        assertThrows(IllegalStateException.class, () -> index.insertBatchWithPrecomputation(load));

        assertTrue(index.spatialIndex.keySet().stream().anyMatch(index::hasChildren), "the load split the node");
        assertEquals(2, index.entityCount());
        assertEquals(List.of(), index.getEntityManager()
                                     .getEntityLocations(held)
                                     .stream()
                                     .filter(index::hasChildren)
                                     .toList(), "listed in a node that is split");
        IndexKind.assertFiled(index);
        assertTrue(index.lookup(at.get(0), LEVEL).contains(held));
        assertTrue(index.lookup(at.get(3), LEVEL).contains(other));
    }

    /** The ghost update runs after the batch is stored; one that throws takes the batch out again. */
    @ParameterizedTest
    @MethodSource("kindsAndCalls")
    void aBatchFailedByTheGhostUpdateStoresNothing(IndexKind kind, Call call) throws InterruptedException {
        var count = call == Call.SMALL ? 20 : 200;
        var positions = positions(count);
        var contents = contents(count);
        var updates = new AtomicInteger();
        var index = kind.create(this::nextId, () -> {
            if (updates.incrementAndGet() == (call == Call.PARALLEL ? 2 : 1)) {
                throw new IllegalStateException("forced");
            }
        });
        configure(index, Path.DIRECT);

        if (call == Call.SEQUENTIAL) {
            assertThrows(IllegalStateException.class, () -> index.insertBatch(positions, contents, LEVEL));
            assertHolds(index, List.of());
            index.insertBatch(positions, contents, LEVEL);
        } else {
            var result = index.insertBatchParallel(positions, contents, LEVEL);
            var failed = result.getFailedInputs();
            // Regions differ in size (two ranges that start in one cell are one region), and either may update second
            if (call == Call.PARALLEL) {
                assertEquals(1, result.getErrors().size(), "one region");
                assertTrue(!failed.isEmpty() && failed.size() < count, "and no other's inputs: " + failed.size());
            } else {
                assertEquals(count, failed.size(), "the whole small batch");
            }
            assertEquals(count - failed.size(), index.entityCount(), "what is not reported as failed");
            retry(index, positions, contents, failed);
        }

        assertHolds(index, contents);
    }

    /**
     * A reset listener is called before an entity is written and before it is removed, so one that goes on throwing
     * fails the batch and then every removal of it. The batch is taken out all the same, and the listener is still
     * asked about each entity taken out.
     */
    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void aBatchFailedByAResetListenerStoresNothing(IndexKind kind) {
        var positions = positions(40);
        var contents = contents(40);
        var asked = new ArrayList<LongEntityID>();
        var index = create(kind);
        index.getEntityManager().setEntityResetListener(id -> {
            asked.add(id);
            if (armed.get() && changes.incrementAndGet() > 15) {
                throw new IllegalStateException("forced");
            }
        });

        assertThrows(IllegalStateException.class, () -> index.insertBatch(positions, contents, LEVEL));
        armed.set(false);

        assertHolds(index, List.of());
        var written = asked.subList(0, 15);
        assertTrue(asked.subList(15, asked.size()).containsAll(written), "asked again as each was removed");
        index.insertBatch(positions, contents, LEVEL);
        assertHolds(index, contents);
    }

    /** A change listener that throws when the batch is taken out does not stop the others from being told. */
    @ParameterizedTest
    @EnumSource(IndexKind.class)
    void everyChangeListenerIsToldOfARollback(IndexKind kind) {
        var index = create(kind);
        var manager = index.getEntityManager();
        manager.addChangeListener(id -> {
            if (armed.get() && changes.incrementAndGet() > 15) {
                throw new IllegalStateException("forced");
            }
        });
        var gone = new HashSet<LongEntityID>();
        var seen = new HashSet<LongEntityID>();
        manager.addChangeListener(id -> {
            seen.add(id);
            if (!manager.containsEntity(id)) {
                gone.add(id);
            }
        });

        assertThrows(IllegalStateException.class, () -> index.insertBatch(positions(40), contents(40), LEVEL));

        assertHolds(index, List.of());
        assertTrue(!seen.isEmpty(), "the second listener heard of the batch");
        assertEquals(seen, gone, "and of the removal of every entity it heard of");
    }

    private static void retry(AbstractSpatialIndex<?, LongEntityID, String> index, List<Point3f> positions,
                              List<String> contents, List<Integer> failed) {
        index.insertBatch(failed.stream().map(positions::get).toList(), failed.stream().map(contents::get).toList(),
                          LEVEL);
    }

    /** The index holds one entity for each of the contents and no other, each in a node, and no node holds another. */
    private static void assertHolds(AbstractSpatialIndex<?, LongEntityID, String> index, List<String> contents) {
        var manager = index.getEntityManager();
        var ids = manager.getAllEntityIds();
        assertEquals(contents.stream().sorted().toList(),
                     ids.stream().map(manager::getEntityContent).sorted().toList());
        IndexKind.assertFiled(index);
    }
}
