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
package com.hellblazer.luciferase.lucien.entity;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.BulkOperationConfig;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A change listener that fails while the index is writing leaves the index as if it had not: the write is finished,
 * nodes and entity locations agree, and the failure then reaches the caller. Each case is run twice, on an index with a
 * failing listener and on a control without one, and the two must end up the same.
 */
@Timeout(60)
class EntityListenerFailureTest {

    private static final byte LEVEL = 10;

    enum Kind {
        OCTREE, TETREE
    }

    private static final LongEntityID FIRST  = new LongEntityID(1);
    private static final LongEntityID SECOND = new LongEntityID(2);
    private static final LongEntityID THIRD  = new LongEntityID(3);

    // Positions inside one coarse cell, far enough apart to lie in different cells a few levels down
    private static final Point3f A = new Point3f(100, 60, 20);
    private static final Point3f B = new Point3f(1500, 900, 300);
    private static final Point3f D = new Point3f(9000, 7000, 5000);
    // In A's level 8 cell, cube and tetrahedron alike (x >= y >= z), but in other children of it
    private static final Point3f E = new Point3f(6000, 3600, 1200);
    private static final Point3f F = new Point3f(7000, 6500, 100);

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRemovalIsFinished(Kind kind) {
        compare(kind, 8, FIRST, index -> {
            index.insert(FIRST, A, LEVEL, "a");
            index.insert(SECOND, A, LEVEL, "b");
            index.insert(THIRD, D, LEVEL, "c");
        }, index -> index.removeEntity(FIRST));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void theRemovalOfTheOnlyEntityOfANodeDropsTheNode(Kind kind) {
        compare(kind, 8, FIRST, index -> {
            index.insert(FIRST, A, LEVEL, "a");
            index.insert(SECOND, D, LEVEL, "b");
        }, index -> index.removeEntity(FIRST));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void anInsertIsFinished(Kind kind) {
        compare(kind, 8, FIRST, index -> index.insert(SECOND, D, LEVEL, "b"),
                index -> index.insert(FIRST, A, LEVEL, "a"));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSpanningInsertIsFinished(Kind kind) {
        var bounds = new EntityBounds(new Point3f(1000, 1000, 1000), new Point3f(5000, 5000, 5000));
        compare(kind, 8, FIRST, index -> index.insert(SECOND, D, LEVEL, "b"),
                index -> index.insert(FIRST, new Point3f(3000, 3000, 3000), LEVEL, "a", bounds));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void anUpdateIsFinished(Kind kind) {
        compare(kind, 8, FIRST, index -> {
            index.insert(FIRST, A, LEVEL, "a", new EntityBounds(A, new Point3f(101, 61, 21)));
            index.insert(SECOND, B, LEVEL, "b");
        }, index -> index.updateEntity(FIRST, D, LEVEL));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSplitIsFinished(Kind kind) {
        // The listener fails for an entity the split moves, not the one being inserted
        compare(kind, 2, FIRST, index -> {
            index.insert(FIRST, A, (byte) 8, "a");
            index.insert(SECOND, A, (byte) 8, "b");
        }, index -> index.insert(THIRD, E, (byte) 8, "c"));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aDeferredSplitIsFinished(Kind kind) {
        compare(kind, 2, FIRST, index -> {
            index.enableBulkLoading();
            index.insert(FIRST, A, (byte) 8, "a");
            index.insert(SECOND, E, (byte) 8, "b");
            index.insert(THIRD, F, (byte) 8, "c");
        }, AbstractSpatialIndex::finalizeBulkLoading);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aBatchThatFailsStillStoresNothing(Kind kind) {
        var index = index(kind, 8);
        index.insert(FIRST, D, LEVEL, "a");
        var failure = new AssertionError("listener");
        index.getEntityManager().addChangeListener(id -> {
            if (id != null && !id.equals(FIRST)) {
                throw failure;
            }
        });
        var before = layout(index);
        assertSame(failure, assertThrows(AssertionError.class,
                                         () -> index.insertBatch(List.of(A, B), List.of("b", "c"), LEVEL)));
        assertEquals(before, layout(index));
        assertEquals(1, index.entityCount());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aBatchWhoseSplitMovesAnEarlierEntityFinishesTheSplit(Kind kind) {
        aBatchSplitIsFinished(kind, false);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aStackBuiltBatchWhoseSplitMovesAnEarlierEntityFinishesTheSplit(Kind kind) {
        aBatchSplitIsFinished(kind, true);
    }

    /** The batch is taken out again; the split it made of the earlier entities' node is complete. */
    private <Key extends SpatialKey<Key>> void aBatchSplitIsFinished(Kind kind, boolean stackBuilt) {
        AbstractSpatialIndex<Key, LongEntityID, String> control = index(kind, 2);
        AbstractSpatialIndex<Key, LongEntityID, String> failing = index(kind, 2);
        for (var index : List.of(control, failing)) {
            index.insert(FIRST, A, (byte) 8, "a");
            index.insert(SECOND, A, (byte) 8, "b");
            if (stackBuilt) {
                var config = new BulkOperationConfig();
                config.withStackBasedBuilder(true);
                config.withStackBuilderThreshold(1);
                index.configureBulkOperations(config);
            }
        }
        var failure = new AssertionError("listener");
        failing.getEntityManager().addChangeListener(id -> {
            if (FIRST.equals(id)) {
                throw failure;
            }
        });

        // The stack builder splits an earlier node only when the batch itself overflows a node, with four or more
        var batch = stackBuilt ? List.of(E, F, E, F) : List.of(E);
        var contents = stackBuilt ? List.of("c", "d", "e", "f") : List.of("c");
        var before = state(control);
        control.insertBatch(batch, contents, (byte) 8).forEach(control::removeEntity);
        assertNotEquals(before, state(control), "the batch must split the node of the earlier entities");

        assertSame(failure, assertThrows(AssertionError.class,
                                         () -> failing.insertBatch(batch, contents, (byte) 8)));
        assertEquals(state(control), state(failing));
    }

    @Test
    void aRebalancingIsFinished() {
        // Octree only: TetreeBalancer.rebalanceTree does nothing. Two entities do not split a node of capacity 2 on
        // insert; rebalancing splits a node over 90% full
        compare(Kind.OCTREE, 2, FIRST, index -> {
            index.insert(FIRST, A, (byte) 8, "a");
            index.insert(SECOND, E, (byte) 8, "b");
        }, AbstractSpatialIndex::rebalanceTree);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aStackBuiltTreeIsFinished(Kind kind) {
        compare(kind, 8, FIRST, index -> {
        }, index -> index.buildTreeStackBased(List.of(A, E, D), List.of("a", "b", "c"), (byte) 8));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aFailureIsThrownOnceAndLeavesNoHoldBehind(Kind kind) {
        var index = index(kind, 8);
        var failure = new AssertionError("listener");
        var armed = new AtomicBoolean(true);
        index.getEntityManager().addChangeListener(id -> {
            if (armed.get()) {
                throw failure;
            }
        });
        assertSame(failure, assertThrows(AssertionError.class, () -> index.insert(FIRST, A, LEVEL, "a")));

        armed.set(false);
        index.insert(SECOND, D, LEVEL, "b");

        // A direct write through the manager is not held: a hold left open would swallow this
        armed.set(true);
        assertSame(failure, assertThrows(AssertionError.class,
                                         () -> index.getEntityManager().updateEntityPosition(SECOND, A)));
    }

    /** An Error is not to be lost among the suppressed of a RuntimeException that came before it. */
    @Test
    void anErrorThatFollowsARuntimeExceptionIsTheOneThrown() {
        var first = new IllegalStateException("first listener");
        var second = new IllegalStateException("second listener");
        var error = new AssertionError("third listener");
        var index = index(Kind.OCTREE, 8);
        for (Throwable thrown : List.of(first, second, error)) {
            index.getEntityManager().addChangeListener(id -> {
                if (thrown instanceof Error e) {
                    throw e;
                }
                throw (RuntimeException) thrown;
            });
        }

        assertSame(error, assertThrows(AssertionError.class, () -> index.insert(FIRST, A, LEVEL, "a")));

        assertEquals(List.of(first, second), List.of(error.getSuppressed()));
        assertEquals(1, index.entityCount());
    }

    /**
     * Run {@code prepare} on two indexes, then {@code write} on both, with a listener that fails for every change to
     * {@code failOn} on one of them.
     */
    private <Key extends SpatialKey<Key>> void compare(
    Kind kind, int capacity, LongEntityID failOn, Consumer<AbstractSpatialIndex<Key, LongEntityID, String>> prepare,
    Consumer<AbstractSpatialIndex<Key, LongEntityID, String>> write) {
        AbstractSpatialIndex<Key, LongEntityID, String> control = index(kind, capacity);
        AbstractSpatialIndex<Key, LongEntityID, String> failing = index(kind, capacity);
        prepare.accept(control);
        prepare.accept(failing);

        var failure = new AssertionError("listener");
        var toldAfter = new ArrayList<LongEntityID>();
        failing.getEntityManager().addChangeListener(id -> {
            if (failOn.equals(id)) {
                throw failure;
            }
        });
        failing.getEntityManager().addChangeListener(toldAfter::add);

        var before = state(control);
        write.accept(control);
        assertNotEquals(before, state(control), "the write under test must change the index");

        assertSame(failure, assertThrows(AssertionError.class, () -> write.accept(failing)));
        assertEquals(state(control), state(failing));
        assertTrue(toldAfter.contains(failOn), "a listener after the failing one is still told");
    }

    /** The node layout, and for every entity its position and locations. */
    private <Key extends SpatialKey<Key>> List<Object> state(AbstractSpatialIndex<Key, LongEntityID, String> index) {
        var positions = new HashMap<LongEntityID, Point3f>(index.getEntitiesWithPositions());
        var locations = new HashMap<LongEntityID, Set<Key>>();
        positions.keySet()
                 .forEach(id -> locations.put(id, new HashSet<>(index.getEntityManager().getEntityLocations(id))));
        return List.of(layout(index), positions, locations);
    }

    private <Key extends SpatialKey<Key>> Map<Key, Set<LongEntityID>> layout(
    AbstractSpatialIndex<Key, LongEntityID, String> index) {
        var layout = new HashMap<Key, Set<LongEntityID>>();
        index.nodes().forEach(node -> layout.put(node.sfcIndex(), node.entityIds()));
        return layout;
    }

    @SuppressWarnings("unchecked")
    private <Key extends SpatialKey<Key>> AbstractSpatialIndex<Key, LongEntityID, String> index(Kind kind,
                                                                                              int capacity) {
        var ids = new SequentialLongIDGenerator();
        var spanning = EntitySpanningPolicy.withSpanning();
        return (AbstractSpatialIndex<Key, LongEntityID, String>) switch (kind) {
            case OCTREE -> new Octree<LongEntityID, String>(ids, capacity, (byte) 16, spanning);
            case TETREE -> new Tetree<LongEntityID, String>(ids, capacity, (byte) 16, spanning);
        };
    }
}
