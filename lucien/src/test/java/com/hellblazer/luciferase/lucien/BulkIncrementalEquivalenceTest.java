/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.lucien;

import java.util.stream.Stream;
import java.util.stream.Collectors;
import java.util.function.Supplier;
import java.util.Arrays;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.Arguments;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityData;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.octree.OctreeBalancer;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bulk insertion with the default configuration builds the index that incremental insertion builds: the same keys, and
 * the same entities in each node, including after nodes split.
 *
 * @author hal.hildebrand
 */
class BulkIncrementalEquivalenceTest {

    /** A level whose cells are 512 wide, so points in a 1000 cube crowd eight cells and nodes split repeatedly. */
    private static final byte LEVEL = 12;

    enum Kind {
        OCTREE, TETREE, SFC_ARRAY, PRISM, PYRAMID;

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            var generator = new SequentialLongIDGenerator();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(generator);
                case TETREE -> new Tetree<LongEntityID, String>(generator);
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(generator);
                case PRISM -> new Prism<LongEntityID, String>(generator, 2097152f, 21);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(generator);
            };
        }
    }

    // Below and above the default batch size of 1000, the two sizes at which insertBatch once took different paths
    private static final int SMALL = 600;
    private static final int LARGE = 3000;
    // Above highPerformance's batch size and stack builder threshold, and the deferred node cap
    private static final int HUGE  = 12000;

    /** The configurations that change how a batch is loaded, and must not change what it builds. */
    enum Config {
        DEFERRED, PRE_SORTED, PARALLEL_KEYS, HIGH_PERFORMANCE, LOW_LATENCY, MEMORY_EFFICIENT;

        BulkOperationConfig create() {
            return switch (this) {
                case DEFERRED -> new BulkOperationConfig().withDeferredSubdivision(true);
                case PRE_SORTED -> new BulkOperationConfig().withPreSortByMorton(true);
                // Below the batch size of these loads, so the keys are computed by the fork-join pool
                case PARALLEL_KEYS -> new BulkOperationConfig().withParallelProcessing(true)
                                                               .withParallelThreshold(1000);
                case HIGH_PERFORMANCE -> BulkOperationConfig.highPerformance();
                case LOW_LATENCY -> BulkOperationConfig.lowLatency();
                case MEMORY_EFFICIENT -> BulkOperationConfig.memoryEfficient();
            };
        }
    }

    static Stream<Arguments> configuredKinds() {
        return Arrays.stream(Config.values())
                     .flatMap(config -> Arrays.stream(Kind.values()).map(kind -> Arguments.of(config, kind)));
    }

    @ParameterizedTest
    @MethodSource("configuredKinds")
    void everyConfigurationBuildsTheIncrementalIndex(Config config, Kind kind) {
        var positions = positions(HUGE);
        var incremental = incremental(kind, positions);

        var batched = kind.create();
        batched.configureBulkOperations(config.create());
        var ids = batched.insertBatch(positions, contents(HUGE), LEVEL);
        assertEquals(HUGE, ids.size(), "an id for every entity");
        assertSameIndex(incremental, batched, config + " " + kind + " insertBatch");

        var all = kind.create();
        all.configureBulkOperations(config.create());
        all.insertAll(data(positions));
        assertSameIndex(incremental, all, config + " " + kind + " insertAll");
    }

    /**
     * More nodes go over capacity than the deferred candidate set holds (10000), so some are split during the load.
     * None may be dropped. Capacity 1, and a level fine enough that over ten thousand cells get two or more of the points.
     */
    @ParameterizedTest
    @CsvSource({ "OCTREE, 16, DEFERRED", "OCTREE, 16, MEMORY_EFFICIENT", "TETREE, 15, DEFERRED",
                 "TETREE, 15, MEMORY_EFFICIENT" })
    void aDeferredLoadPastTheCandidateCapSplitsEveryNode(Kind kind, byte level, Config config) {
        var positions = positions(40_000);
        Supplier<AbstractSpatialIndex<?, LongEntityID, String>> create = () -> kind == Kind.OCTREE
                                                                                ? new Octree<LongEntityID, String>(
        new SequentialLongIDGenerator(), 1, (byte) 21) : new Tetree<LongEntityID, String>(
        new SequentialLongIDGenerator(), 1, (byte) 21);

        var incremental = create.get();
        for (int i = 0; i < positions.size(); i++) {
            incremental.insert(new LongEntityID(i), positions.get(i), level, "e" + i);
        }
        var crowded = positions.stream()
                               .collect(Collectors.groupingBy(p -> incremental.calculateSpatialIndex(p, level),
                                                              Collectors.counting()))
                               .values()
                               .stream()
                               .filter(count -> count > 1)
                               .count();
        assertTrue(crowded > 10_000, "precondition: over the cap, " + crowded + " nodes over capacity");

        var batched = create.get();
        batched.configureBulkOperations(config.create());
        batched.insertBatch(positions, contents(positions.size()), level);

        assertSameIndex(incremental, batched, config + " " + kind);
        assertSplitAsFarAsSplittingHelps(batched, positions, 1);
    }

    /** The candidate set is bounded by splitting what it holds during the load, not only at the end of it. */
    @Test
    void aDeferredLoadPastTheCandidateCapSplitsDuringTheLoad() {
        // seen as the base class, whose node map this package can read
        AbstractSpatialIndex<MortonKey, LongEntityID, String> index = new Octree<>(new SequentialLongIDGenerator(), 1,
                                                                                   (byte) 21);
        index.enableBulkLoading();
        var positions = positions(40_000);
        for (int i = 0; i < positions.size(); i++) {
            index.insert(new LongEntityID(i), positions.get(i), (byte) 16, "e" + i);
        }

        assertTrue(index.getSpatialIndex().keySet().stream().anyMatch(k -> k.getLevel() > 16),
                   "nodes are split before the load is finalized");
        index.finalizeBulkLoading();
    }

    /** A node that left the index between being queued for a split and the split is not split. */
    @Test
    void aDeferredSplitOfANodeThatWasMergedAwayIsDropped() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 4, (byte) 21);
        AbstractSpatialIndex<MortonKey, LongEntityID, String> index = octree;
        var random = new Random(3);
        index.enableBulkLoading();
        for (int i = 0; i < 6; i++) {
            index.insert(new LongEntityID(i), new Point3f(random.nextFloat() * 500, random.nextFloat() * 500,
                                                          random.nextFloat() * 500), LEVEL, "e");
        }
        var cell = index.getSpatialIndex().keySet().iterator().next();
        var parent = cell.parent();
        var balancer = new OctreeBalancer<>(octree, octree.getEntityManager(), (byte) 21, 4);
        assertTrue(balancer.mergeNodes(Set.of(cell), parent), "precondition: merged away while queued");

        index.finalizeBulkLoading();

        assertEquals(Set.of(parent), index.getSpatialIndex().keySet(), "only the parent is left");
        assertEquals(6, index.getSpatialIndex().get(parent).getEntityCount());
        for (int i = 0; i < 6; i++) {
            assertEquals(Set.of(parent), index.getEntityLocations(new LongEntityID(i)), "held once, by the parent");
        }
    }

    /** Spanning entities are held where their bounds reach, whenever the nodes among them split. */
    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "TETREE" })
    void aDeferredLoadOfSpanningEntitiesBuildsTheIncrementalIndex(Kind kind) {
        var random = new Random(11);
        var data = new ArrayList<EntityData<LongEntityID, String>>();
        var positions = positions(LARGE);
        for (int i = 0; i < positions.size(); i++) {
            var p = positions.get(i);
            // One in twenty is wider than a cell and spans; the rest are points, so that nodes split
            var bounds = i % 20 == 0 ? cubeAround(p, 300 + random.nextFloat() * 300) : null;
            data.add(new EntityData<>(new LongEntityID(i), p, LEVEL, "e" + i, bounds));
        }
        Supplier<AbstractSpatialIndex<?, LongEntityID, String>> create = () -> spanningIndex(
        kind, EntitySpanningPolicy.withSpanning());

        var incremental = create.get();
        for (var d : data) {
            incremental.insert(d.id(), d.position(), d.level(), d.content(), d.bounds());
        }
        var batched = create.get();
        batched.configureBulkOperations(new BulkOperationConfig().withDeferredSubdivision(true));
        batched.insertAll(data);

        assertSameIndex(incremental, batched, kind + " insertAll with spanning entities");
        assertSplit(batched, kind + " insertAll with spanning entities");

        // Here every entity needs bounds, so the policy spans only those wider than a cell
        var wide = new EntitySpanningPolicy(EntitySpanningPolicy.SpanningStrategy.SPAN_TO_OVERLAPPING, false, 1.0f);
        var bounds = data.stream()
                         .map(d -> d.bounds() == null ? cubeAround(d.position(), 0.5f) : d.bounds())
                         .toList();
        var contents = data.stream().map(EntityData::content).toList();
        var immediate = spanningIndex(kind, wide);
        immediate.insertBatchWithSpanning(bounds, contents, LEVEL);
        var deferred = spanningIndex(kind, wide);
        deferred.configureBulkOperations(BulkOperationConfig.highPerformance());
        deferred.insertBatchWithSpanning(bounds, contents, LEVEL);
        assertSameIndex(immediate, deferred, kind + " insertBatchWithSpanning, deferred");
        assertSplit(deferred, kind + " insertBatchWithSpanning");
    }

    private static EntityBounds cubeAround(Point3f p, float half) {
        return new EntityBounds(new Point3f(Math.max(0, p.x - half), Math.max(0, p.y - half),
                                            Math.max(0, p.z - half)),
                                new Point3f(p.x + half, p.y + half, p.z + half));
    }

    private static AbstractSpatialIndex<?, LongEntityID, String> spanningIndex(Kind kind, EntitySpanningPolicy policy) {
        var generator = new SequentialLongIDGenerator();
        return kind == Kind.OCTREE ? new Octree<LongEntityID, String>(generator, 10, (byte) 21, policy)
                                   : new Tetree<LongEntityID, String>(generator, 10, (byte) 21, policy);
    }

    private static void assertSplit(AbstractSpatialIndex<?, LongEntityID, String> index, String what) {
        assertTrue(IndexStructure.of(index).values().stream().anyMatch(IndexStructure.Node::split),
                   what + ": precondition: no node was split");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void insertBatchBuildsTheIncrementalIndex(Kind kind) {
        for (int size : new int[] { SMALL, LARGE }) {
            var positions = positions(size);
            var bulk = kind.create();
            var ids = bulk.insertBatch(positions, contents(size), LEVEL);

            var incremental = incremental(kind, positions);
            assertEquals(size, ids.size());
            assertSameIndex(incremental, bulk, kind + " insertBatch of " + size);
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void insertAllBuildsTheIncrementalIndex(Kind kind) {
        var positions = positions(LARGE);
        var bulk = kind.create();
        bulk.insertAll(data(positions));

        assertSameIndex(incremental(kind, positions), bulk, kind + " insertAll");
    }

    @Test
    void tetreePrecomputingBatchesBuildTheIncrementalIndex() {
        var positions = positions(LARGE);
        var incremental = incremental(Kind.TETREE, positions);

        var precomputed = (Tetree<LongEntityID, String>) Kind.TETREE.create();
        var ids = precomputed.insertBatchWithPrecomputation(tetreeData(positions));
        assertEquals(data(positions).stream().map(EntityData::id).toList(), ids, "ids in the order given");
        assertSameIndex(incremental, precomputed, "insertBatchWithPrecomputation");

        var parallel = (Tetree<LongEntityID, String>) Kind.TETREE.create();
        parallel.insertBatchParallel(tetreeData(positions));
        assertSameIndex(incremental, parallel, "insertBatchParallel");
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, names = { "OCTREE", "TETREE" })
    void anExplicitBulkLoadSplitsItsNodesWhenItIsFinalized(Kind kind) {
        var positions = positions(SMALL);
        var index = kind.create();

        index.enableBulkLoading();
        for (int i = 0; i < positions.size(); i++) {
            index.insert(new LongEntityID(i), positions.get(i), LEVEL, "e" + i);
        }
        assertTrue(IndexStructure.of(index).keySet().stream().allMatch(k -> k.getLevel() == LEVEL),
                   "no split while loading");
        index.finalizeBulkLoading();

        assertTrue(IndexStructure.of(index).keySet().stream().anyMatch(k -> k.getLevel() > LEVEL),
                   kind + " split on finalize");
        assertSplitAsFarAsSplittingHelps(index, positions, 10);
    }

    /** The ghost layer hears of a batch's change to the tree whether or not the batch deferred its splits. */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void everyBatchTellsTheGhostLayerThatTheTreeChanged(boolean deferred) {
        var told = new AtomicInteger();
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator()) {
            @Override
            protected void triggerGhostUpdateAfterAdaptation() {
                told.incrementAndGet();
            }
        };
        octree.configureBulkOperations(new BulkOperationConfig().withDeferredSubdivision(deferred));
        var positions = positions(LARGE);
        var bounds = positions.stream()
                              .map(p -> new EntityBounds(p, new Point3f(p.x + 1, p.y + 1, p.z + 1)))
                              .toList();

        octree.insertBatch(positions, contents(LARGE), LEVEL);
        assertEquals(1, told.getAndSet(0), "insertBatch");
        octree.clear();
        octree.insertBatchWithSpanning(bounds, contents(LARGE), LEVEL);
        assertEquals(1, told.getAndSet(0), "insertBatchWithSpanning");
        octree.clear();
        octree.insertAll(data(positions));
        assertEquals(1, told.getAndSet(0), "insertAll");

        // inside the caller's own bulk loading it is the caller's finalize that reports
        octree.clear();
        octree.enableBulkLoading();
        octree.insertBatch(positions, contents(LARGE), LEVEL);
        octree.insertBatchWithSpanning(bounds, contents(LARGE), LEVEL);
        octree.insertAll(data(positions));
        assertEquals(0, told.get(), "while the caller is loading");
        octree.finalizeBulkLoading();
        assertEquals(1, told.get(), "finalize");
    }

    @Test
    void aBatchComputesEachKeyOnce() {
        var computed = new AtomicInteger();
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator()) {
            @Override
            protected TetreeKey<? extends TetreeKey<?>> calculateSpatialIndex(Point3f position, byte level) {
                computed.incrementAndGet();
                return super.calculateSpatialIndex(position, level);
            }
        };
        for (int size : new int[] { SMALL, LARGE }) {
            computed.set(0);
            tetree.clear();
            // level 17 cells are 16 wide, so no node reaches the split threshold and no key is needed for a child
            tetree.insertBatch(positions(size), contents(size), (byte) 17);

            assertEquals(size, computed.get(), "keys computed for a batch of " + size);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 3, 4 })
    void groupByNodeGroupsByTheNodeAtTheGivenLevel(int level) {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        var processor = new BulkOperationProcessor<>(octree);
        // two points in one cell, one far from them, at a key level finer than the grouping level
        var positions = List.of(new Point3f(10, 10, 10), new Point3f(1_000_000, 1_000_000, 1_000_000),
                                new Point3f(11, 11, 11));
        var entities = processor.preprocessBatch(positions, contents(3), LEVEL, false);

        var groups = processor.groupByNode(entities, (byte) level).getGroups();

        assertEquals(2, groups.size());
        assertTrue(groups.keySet().stream().allMatch(k -> k.getLevel() == level), groups.keySet().toString());
    }

    /** A node is over capacity only when a split would move all its entities into one child. */
    private static <K extends SpatialKey<K>> void assertSplitAsFarAsSplittingHelps(
    AbstractSpatialIndex<K, LongEntityID, String> index, List<Point3f> positions, int capacity) {
        for (var node : index.nodes().toList()) {
            if (node.entityIds().size() > capacity) {
                var key = node.sfcIndex();
                var children = node.entityIds()
                                   .stream()
                                   .map(id -> index.subdivisionChildOf(key, key.getLevel(),
                                                                       positions.get((int) id.getValue())))
                                   .distinct()
                                   .count();
                assertEquals(1, children, "over capacity and separable: " + key + " holds " + node.entityIds());
            }
        }
    }

    private static List<Point3f> positions(int size) {
        var random = new Random(42);
        var positions = new ArrayList<Point3f>(size);
        for (int i = 0; i < size; i++) {
            positions.add(new Point3f(random.nextFloat() * 1000, random.nextFloat() * 1000,
                                      random.nextFloat() * 1000));
        }
        return positions;
    }

    private static List<String> contents(int size) {
        var contents = new ArrayList<String>(size);
        for (int i = 0; i < size; i++) {
            contents.add("e" + i);
        }
        return contents;
    }

    private static List<EntityData<LongEntityID, String>> data(List<Point3f> positions) {
        var data = new ArrayList<EntityData<LongEntityID, String>>(positions.size());
        for (int i = 0; i < positions.size(); i++) {
            data.add(new EntityData<>(new LongEntityID(i), positions.get(i), LEVEL, "e" + i));
        }
        return data;
    }

    private static List<Tetree.EntityData<LongEntityID, String>> tetreeData(List<Point3f> positions) {
        var data = new ArrayList<Tetree.EntityData<LongEntityID, String>>(positions.size());
        for (int i = 0; i < positions.size(); i++) {
            data.add(new Tetree.EntityData<>(new LongEntityID(i), positions.get(i), LEVEL, "e" + i));
        }
        return data;
    }

    private static AbstractSpatialIndex<?, LongEntityID, String> incremental(Kind kind, List<Point3f> positions) {
        var index = kind.create();
        for (int i = 0; i < positions.size(); i++) {
            index.insert(new LongEntityID(i), positions.get(i), LEVEL, "e" + i);
        }
        return index;
    }

    private static void assertSameIndex(AbstractSpatialIndex<?, LongEntityID, String> expected,
                                        AbstractSpatialIndex<?, LongEntityID, String> actual, String what) {
        var want = IndexStructure.of(expected);
        var got = IndexStructure.of(actual);
        var keys = new HashSet<>(want.keySet());
        keys.addAll(got.keySet());
        var differing = keys.stream().filter(k -> !java.util.Objects.equals(want.get(k), got.get(k))).count();
        assertEquals(0, differing,
                     what + ": nodes that differ, of " + want.size() + " incremental and " + got.size() + " bulk");
        assertEquals(expected.entityCount(), actual.entityCount(), what);
    }
}
