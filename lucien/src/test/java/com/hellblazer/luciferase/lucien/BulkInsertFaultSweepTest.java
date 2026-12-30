// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityData;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A change listener that throws once, at each notification in turn, on every bulk path and every kind of index: no
 * entity is left listed twice or unrecorded, a path that stores all or nothing stores nothing, the path can be run
 * again, and removing everything then leaves no node listing anything (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BulkInsertFaultSweepTest {

    private static final int  HELD  = 12;
    private static final int  BATCH = 24;
    private static final byte LEVEL = IndexKind.LEVEL;

    enum Path {
        BATCH_DIRECT, BATCH_GROUPED, BATCH_DEFERRED, BATCH_STACK, BATCH_STACK_UNTRACKED, SPANNING, INSERT_ALL,
        // splitting each node as it fills, not once at the end
        BATCH_IMMEDIATE, SPANNING_IMMEDIATE,
        PARALLEL_SMALL, PARALLEL_REGIONS, UPDATE_BATCH, REMOVE_BATCH, REBALANCE, SUBDIVIDE,
        // Tetree's own bulk loaders
        PRECOMPUTED, LOADER_PARALLEL, LOADER_THRESHOLD, LOCALITY;

        private boolean tetreeOnly() {
            return ordinal() >= PRECOMPUTED.ordinal();
        }
    }

    static Stream<Arguments> kindsAndPaths() {
        return Stream.of(IndexKind.values())
                     .flatMap(kind -> Stream.of(Path.values())
                                            .filter(path -> !path.tetreeOnly() || kind == IndexKind.TETREE)
                                            // only the octree's balancer rebalances a tree
                                            .filter(path -> path != Path.REBALANCE || kind == IndexKind.OCTREE)
                                            // and only these two split a node when asked to
                                            .filter(path -> path != Path.SUBDIVIDE || kind == IndexKind.OCTREE
                                                            || kind == IndexKind.TETREE)
                                            .map(path -> Arguments.of(kind, path)));
    }

    /** Throws at one notification, and counts them all. */
    private static final class Fault {
        private int     at;
        private int     seen;
        private boolean armed;

        private void tell() {
            if (armed && ++seen == at) {
                armed = false;
                throw new IllegalStateException("forced at " + at);
            }
        }
    }

    private static final class Run<K extends SpatialKey<K>> {
        private final AbstractSpatialIndex<K, LongEntityID, String> index;
        private final Path                                          path;
        private final Fault                                         fault     = new Fault();
        private final Set<LongEntityID>                             held      = new HashSet<>();
        private final List<Point3f>                                 positions = IndexKind.positions(8, BATCH);
        private final List<Point3f>                                 moved     = IndexKind.positions(9, HELD);
        private final List<String>                                  contents  = IntStream.range(0, BATCH)
                                                                                         .mapToObj(i -> "c" + i)
                                                                                         .toList();
        private       List<Integer>                                 failedInputs;
        private final AtomicInteger                                 ghosts    = new AtomicInteger();

        @SuppressWarnings("unchecked")
        private Run(IndexKind kind, Path path) {
            this.path = path;
            index = (AbstractSpatialIndex<K, LongEntityID, String>) kind.create(new SequentialLongIDGenerator(),
                                                                                ghosts::incrementAndGet);
            configure();
            var preload = IndexKind.positions(7, HELD);
            if (path == Path.REBALANCE || path == Path.SUBDIVIDE) {
                // one cell left over its threshold, for the balancer or a caller to split
                index.enableBulkLoading();
                preload = IntStream.range(0, HELD).mapToObj(i -> new Point3f(1000 + 40 * i, 500 + 20 * i, 100 + i))
                                   .toList();
            }
            for (var position : preload) {
                held.add(index.insert(position, LEVEL, "held"));
            }
            index.getEntityManager().addChangeListener(id -> fault.tell());
        }

        private void configure() {
            var bulk = new BulkOperationConfig();
            switch (path) {
                case BATCH_GROUPED -> bulk.withBatchSize(5);
                case BATCH_DEFERRED -> bulk.withBatchSize(5).withDeferredSubdivision(true);
                case BATCH_IMMEDIATE -> bulk.withBatchSize(5).withDeferredSubdivision(false);
                case SPANNING_IMMEDIATE -> bulk.withDeferredSubdivision(false);
                case BATCH_STACK, BATCH_STACK_UNTRACKED -> {
                    bulk = BulkOperationConfig.highPerformance().withStackBasedBuilder(true)
                                              .withStackBuilderThreshold(1);
                    bulk.getStackBuilderConfig().withTrackInsertedIds(path == Path.BATCH_STACK);
                }
                default -> {
                }
            }
            index.configureBulkOperations(bulk);
            index.configureParallelOperations(ParallelBulkOperations.defaultConfig()
                                                                    .withThreadCount(4)
                                                                    .withTaskThreshold(
                                                                    path == Path.PARALLEL_SMALL ? 1000 : 2)
                                                                    .withBatchSize(6)
                                                                    .withLockTimeout(30_000));
        }

        private boolean allOrNothing() {
            return switch (path) {
                case BATCH_DIRECT, BATCH_GROUPED, BATCH_DEFERRED, BATCH_STACK, BATCH_STACK_UNTRACKED, SPANNING,
                     BATCH_IMMEDIATE, SPANNING_IMMEDIATE, PARALLEL_SMALL, PRECOMPUTED, LOADER_PARALLEL,
                     LOADER_THRESHOLD, LOCALITY -> true;
                default -> false;
            };
        }

        private List<EntityData<LongEntityID, String>> data() {
            return IntStream.range(0, BATCH)
                            .mapToObj(i -> new EntityData<>(new LongEntityID(10_000 + i), positions.get(i), LEVEL,
                                                            contents.get(i), i % 2 == 0 ? bounds(i) : null))
                            .toList();
        }

        private List<Tetree.EntityData<LongEntityID, String>> tetreeData() {
            return IntStream.range(0, BATCH)
                            .mapToObj(i -> new Tetree.EntityData<>(new LongEntityID(10_000 + i), positions.get(i),
                                                                   LEVEL, contents.get(i)))
                            .toList();
        }

        /** A box around the entity, large for every third one, so that it spans. */
        private EntityBounds bounds(int i) {
            var p = positions.get(i);
            var half = Math.min(i % 3 == 0 ? 2500f : 10f, Math.min(p.x, Math.min(p.y, p.z)));
            return new EntityBounds(p, half);
        }

        private void go() throws Exception {
            switch (path) {
                case SPANNING, SPANNING_IMMEDIATE -> index.insertBatchWithSpanning(
                IntStream.range(0, BATCH).mapToObj(this::bounds).toList(), contents, LEVEL);
                case INSERT_ALL -> index.insertAll(data());
                case PARALLEL_SMALL, PARALLEL_REGIONS -> {
                    var inputs = failedInputs == null ? IntStream.range(0, BATCH).boxed().toList() : failedInputs;
                    var result = index.insertBatchParallel(inputs.stream().map(positions::get).toList(),
                                                           inputs.stream().map(contents::get).toList(), LEVEL);
                    failedInputs = result.getFailedInputs();
                }
                case UPDATE_BATCH -> {
                    var ids = held.stream().sorted((a, b) -> a.compareTo(b)).toList();
                    index.updateBatchParallel(ids, moved, LEVEL).join();
                }
                case REMOVE_BATCH -> index.removeBatchParallel(List.copyOf(held)).join();
                case REBALANCE -> index.rebalanceTree();
                case SUBDIVIDE -> index.getSpatialIndex()
                                       .keySet()
                                       .stream()
                                       .filter(key -> key.getLevel() == LEVEL)
                                       .toList()
                                       .forEach(index::subdivide);
                case PRECOMPUTED -> tetree().insertBatchWithPrecomputation(tetreeData());
                case LOADER_PARALLEL -> tetree().insertBatchParallel(tetreeData());
                case LOADER_THRESHOLD -> tetree().insertBatchParallelThreshold(tetreeData(), 1000);
                case LOCALITY -> tetree().insertLocalityAware(tetreeData());
                default -> index.insertBatch(positions, contents, LEVEL);
            }
        }

        @SuppressWarnings("unchecked")
        private Tetree<LongEntityID, String> tetree() {
            return (Tetree<LongEntityID, String>) (AbstractSpatialIndex<?, LongEntityID, String>) index;
        }

        /** Whether the run with the fault threw, or reported inputs not inserted. */
        private boolean fails(int at) {
            fault.at = at;
            fault.seen = 0;
            fault.armed = true;
            try {
                go();
                return failedInputs != null && !failedInputs.isEmpty();
            } catch (Exception e) {
                return true;
            } finally {
                fault.armed = false;
            }
        }
    }

    @ParameterizedTest
    @MethodSource("kindsAndPaths")
    void aFailureAtAnyNotificationLeavesNoEntityListedTwiceOrLost(IndexKind kind, Path path) throws Exception {
        var clean = new Run<>(kind, path);
        clean.fails(Integer.MAX_VALUE);
        var notifications = clean.fault.seen;
        assertTrue(notifications > 0, "the path tells the listeners something");

        for (var at = 1; at <= notifications; at++) {
            var message = "failure at notification " + at + " of " + notifications;
            var run = new Run<>(kind, path);
            var failed = run.fails(at);
            var manager = run.index.getEntityManager();

            assertDoesNotThrow(message, () -> IndexKind.assertFiled(run.index));
            assertDoesNotThrow(message, () -> assertPointsInOneNode(run.index));
            if (failed && run.allOrNothing()) {
                assertEquals(run.held, manager.getAllEntityIds(), message + ": nothing stored");
            }
            if (failed) {
                run.go();
                if (path == Path.PARALLEL_REGIONS || path == Path.PARALLEL_SMALL) {
                    assertEquals(List.of(), run.failedInputs, message + ": the retry");
                }
                assertDoesNotThrow(message + ", after the retry", () -> IndexKind.assertFiled(run.index));
                var expected = switch (path) {
                    case REMOVE_BATCH -> 0;
                    case UPDATE_BATCH, REBALANCE, SUBDIVIDE -> HELD;
                    default -> HELD + BATCH;
                };
                assertEquals(expected, run.index.entityCount(), message + ": after the retry");
            }
            assertDoesNotThrow(message + ", removing all", () -> IndexKind.assertRemovable(run.index));
        }
    }

    /** A split moves an entity or leaves it: one that has no box is never left in both the node and its child. */
    private static void assertPointsInOneNode(AbstractSpatialIndex<?, LongEntityID, String> index) {
        var manager = index.getEntityManager();
        manager.getAllEntityIds()
               .stream()
               .filter(id -> manager.getEntityBounds(id) == null)
               .forEach(id -> assertEquals(1, manager.getEntityLocations(id).size(), "the nodes of point " + id));
    }

    /**
     * The ghost updates a batch makes, of both kinds: of the adaptation, for a tree that changed, and of the bulk
     * insert. A position batch whose tree changed makes one of each; a spanning batch and a stack-built one make one.
     */
    @ParameterizedTest
    @MethodSource("kindsAndPaths")
    void aBatchPathUpdatesTheGhosts(IndexKind kind, Path path) throws Exception {
        var run = new Run<>(kind, path);
        run.go();
        var updates = run.ghosts.get();
        switch (path) {
            case INSERT_ALL, UPDATE_BATCH, REMOVE_BATCH, REBALANCE, SUBDIVIDE -> assertEquals(0, updates);
            case PARALLEL_REGIONS -> assertTrue(updates > 2, "for each region: " + updates);
            case BATCH_DIRECT, BATCH_GROUPED, BATCH_DEFERRED, BATCH_IMMEDIATE, PARALLEL_SMALL ->
            assertEquals(2, updates);
            default -> assertEquals(1, updates);
        }
    }

    private static void assertDoesNotThrow(String message, Runnable check) {
        try {
            check.run();
        } catch (AssertionError e) {
            throw new AssertionError(message + ": " + e.getMessage(), e);
        }
    }
}
