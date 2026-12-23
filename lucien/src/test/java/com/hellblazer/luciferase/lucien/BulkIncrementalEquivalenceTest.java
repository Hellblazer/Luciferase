/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityData;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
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
        assertTrue(shape(index).keySet().stream().allMatch(k -> k.getLevel() == LEVEL), "no split while loading");
        index.finalizeBulkLoading();

        assertTrue(shape(index).keySet().stream().anyMatch(k -> k.getLevel() > LEVEL), kind + " split on finalize");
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

    private static Map<SpatialKey<?>, Set<LongEntityID>> shape(AbstractSpatialIndex<?, LongEntityID, String> index) {
        var shape = new HashMap<SpatialKey<?>, Set<LongEntityID>>();
        index.nodes().forEach(node -> shape.put(node.sfcIndex(), new HashSet<>(node.entityIds())));
        return shape;
    }

    private static void assertSameIndex(AbstractSpatialIndex<?, LongEntityID, String> expected,
                                        AbstractSpatialIndex<?, LongEntityID, String> actual, String what) {
        var want = shape(expected);
        var got = shape(actual);
        var keys = new HashSet<>(want.keySet());
        keys.addAll(got.keySet());
        var differing = keys.stream().filter(k -> !java.util.Objects.equals(want.get(k), got.get(k))).count();
        assertEquals(0, differing,
                     what + ": nodes that differ, of " + want.size() + " incremental and " + got.size() + " bulk");
        assertEquals(expected.entityCount(), actual.entityCount(), what);
    }
}
