/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * Luciferase is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * Luciferase is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with Luciferase.  If not, see
 * <https://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.visitor;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * Traversal of trees whose nodes are not one level apart. Entities inserted at different levels, or far apart, leave
 * several roots at different levels and chains with levels missing. A root is a node with no ancestor in the index, a
 * child is a node whose nearest present ancestor is its parent, and every strategy must visit each node once.
 */
@Timeout(60)
class SparseTreeTraversalTest {

    private static final byte[] CHAIN = { 4, 5, 8, 9 };

    enum Kind {
        OCTREE, TETREE
    }

    @SuppressWarnings("rawtypes")
    private static AbstractSpatialIndex newIndex(Kind kind) {
        return switch (kind) {
            case OCTREE -> new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 20);
            case TETREE -> new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 20);
        };
    }

    /**
     * Two entities far apart at levels 10 and 12, and a chain at levels 4, 5, 8 and 9 above one point, where the levels
     * 6 and 7 between 5 and 8 hold no node. Every node holds one entity.
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static void populate(AbstractSpatialIndex index) {
        index.insert(new Point3f(100f, 100f, 100f), (byte) 10, "level10");
        index.insert(new Point3f(1_000_000f, 1_000_000f, 1_000_000f), (byte) 12, "level12");
        var chainPoint = new Point3f(300_000f, 5_000f, 7_000f);
        for (var level : CHAIN) {
            index.insert(chainPoint, level, "chain" + level);
        }
    }

    private static final class Recorder<K extends SpatialKey<K>> extends AbstractTreeVisitor<K, LongEntityID, String> {
        final List<K>       order   = new ArrayList<>();
        final List<Integer> levels  = new ArrayList<>();
        final Map<K, K>     parents = new HashMap<>();

        @Override
        public boolean visitNode(SpatialIndex.SpatialNode<K, LongEntityID> node, int level, K parentIndex) {
            order.add(node.sfcIndex());
            levels.add(level);
            parents.put(node.sfcIndex(), parentIndex);
            return true;
        }
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static Recorder record(AbstractSpatialIndex index, TraversalStrategy strategy) {
        var recorder = new Recorder();
        index.traverse(recorder, strategy);
        return recorder;
    }

    /** The nearest ancestor of {@code key} that is in {@code keys}, or null: the oracle for parents and roots. */
    @SuppressWarnings({ "rawtypes" })
    private static Object nearestPresentAncestor(SpatialKey key, Set keys) {
        for (Object p = key.parent(); p != null; p = ((SpatialKey) p).parent()) {
            if (keys.contains(p)) {
                return p;
            }
        }
        return null;
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void everyStrategyVisitsEveryNodeOnce(Kind kind) {
        var index = newIndex(kind);
        populate(index);
        assertEquals(6, index.nodeCount(), "fixture: two single nodes and a four-node chain with a gap");

        for (var strategy : TraversalStrategy.values()) {
            var recorder = record(index, strategy);
            assertEquals(6, recorder.order.size(), kind + " " + strategy + " must visit every node");
            assertEquals(6, new HashSet<>(recorder.order).size(), kind + " " + strategy + " must visit each node once");
            assertEquals(new HashSet<>(index.getSpatialKeys()), new HashSet<>(recorder.order),
                         kind + " " + strategy + " must visit exactly the nodes in the index");
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void rootsHaveNoAncestorAndParentsAreTheNearestPresentAncestor(Kind kind) {
        var index = newIndex(kind);
        populate(index);
        Set keys = new HashSet<>(index.getSpatialKeys());

        for (var strategy : TraversalStrategy.values()) {
            var recorder = record(index, strategy);
            var roots = 0;
            for (var key : (List<SpatialKey>) recorder.order) {
                var expected = nearestPresentAncestor(key, keys);
                assertEquals(expected, recorder.parents.get(key),
                             kind + " " + strategy + ": parent of " + key + " must be its nearest present ancestor");
                if (expected == null) {
                    roots++;
                }
            }
            assertEquals(3, roots, kind + " " + strategy + ": the level-10 node, the level-12 node and the chain head");
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void reportedLevelIsDepthFromTheRoot(Kind kind) {
        var index = newIndex(kind);
        populate(index);

        for (var strategy : TraversalStrategy.values()) {
            var recorder = record(index, strategy);
            var depth = new HashMap<Object, Integer>();
            for (var i = 0; i < recorder.order.size(); i++) {
                depth.put(recorder.order.get(i), (Integer) recorder.levels.get(i));
            }
            for (var key : (List<Object>) recorder.order) {
                var parent = recorder.parents.get(key);
                var expected = parent == null ? 0 : depth.get(parent) + 1;
                assertEquals(expected, depth.get(key), kind + " " + strategy + ": depth of " + key);
            }
            // The chain 4, 5, 8, 9 is four deep although its levels are not consecutive
            assertEquals(3, depth.values().stream().mapToInt(Integer::intValue).max().orElseThrow(),
                         kind + " " + strategy + ": the chain head is at depth 0 and its last node at depth 3");
        }
    }

    @ParameterizedTest
    @EnumSource(value = TraversalStrategy.class, names = { "BREADTH_FIRST", "LEVEL_ORDER" })
    void breadthFirstLevelsNeverDecrease(TraversalStrategy strategy) {
        for (var kind : Kind.values()) {
            var index = newIndex(kind);
            populate(index);
            var recorder = record(index, strategy);
            for (var i = 1; i < recorder.levels.size(); i++) {
                assertTrue((Integer) recorder.levels.get(i) >= (Integer) recorder.levels.get(i - 1),
                           kind + " " + strategy + " went back a level: " + recorder.levels);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void traverseFromAMiddleNodeVisitsItsSubtreeOnce(Kind kind) {
        var index = newIndex(kind);
        populate(index);
        // The chain node at level 5: its descendants are the nodes at levels 8 and 9, with 6 and 7 missing
        var keys = new ArrayList<SpatialKey>((Set<SpatialKey>) (Set) index.getSpatialKeys());
        SpatialKey start = null;
        for (var k : keys) {
            if (k.getLevel() == 5) {
                start = k;
            }
        }
        assertNotNull(start);

        for (var strategy : TraversalStrategy.values()) {
            var recorder = new Recorder();
            index.traverseFrom(recorder, strategy, start);
            var levelsSeen = new ArrayList<Byte>();
            for (var k : (List<SpatialKey>) recorder.order) {
                levelsSeen.add(k.getLevel());
            }
            levelsSeen.sort(null);
            assertEquals(List.of((byte) 5, (byte) 8, (byte) 9), levelsSeen,
                         kind + " " + strategy + " from the level-5 node must reach the nodes at 8 and 9");
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void traverseRegionVisitsEachNodeOnce(Kind kind) {
        var index = newIndex(kind);
        populate(index);
        // A cube around the chain point holds the chain nodes; every strategy visits each of them once
        var region = new com.hellblazer.luciferase.lucien.Spatial.Cube(250_000f, 0f, 0f, 400_000f);
        for (var strategy : TraversalStrategy.values()) {
            var recorder = new Recorder();
            index.traverseRegion(recorder, region, strategy);
            assertFalse(recorder.order.isEmpty(), kind + " " + strategy + ": the region holds the chain");
            assertEquals(recorder.order.size(), new HashSet<>(recorder.order).size(),
                         kind + " " + strategy + ": no node twice");
            var levelsSeen = new HashSet<Byte>();
            for (var k : (List<SpatialKey>) recorder.order) {
                levelsSeen.add(k.getLevel());
            }
            for (var level : CHAIN) {
                assertTrue(levelsSeen.contains(level), kind + " " + strategy + ": chain node at level " + level);
            }
        }
    }

    /**
     * A region node that an earlier region node reaches as a descendant is reported one level below that node, with
     * that node as parent, under every strategy. The region holds the chain at levels 4, 5, 8 and 9: the nodes at 8
     * and 9 are reached from the one at 5 and report 6 and 7, not their key levels.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void traverseRegionReportsAGapChainBelowItsAncestorUnderEveryStrategy(Kind kind) {
        var index = newIndex(kind);
        populate(index);
        var region = new com.hellblazer.luciferase.lucien.Spatial.Cube(250_000f, 0f, 0f, 400_000f);
        for (var strategy : TraversalStrategy.values()) {
            var recorder = new Recorder();
            index.traverseRegion(recorder, region, strategy);
            var reportedByKeyLevel = new HashMap<Integer, Integer>();
            var parentLevelByKeyLevel = new HashMap<Integer, Integer>();
            for (var i = 0; i < recorder.order.size(); i++) {
                var key = (SpatialKey) recorder.order.get(i);
                if (key.getLevel() > 9) {
                    continue; // a region query also returns the other two nodes, which are not part of the chain
                }
                reportedByKeyLevel.put((int) key.getLevel(), (Integer) recorder.levels.get(i));
                var parent = (SpatialKey) recorder.parents.get(key);
                parentLevelByKeyLevel.put((int) key.getLevel(), parent == null ? null : (int) parent.getLevel());
            }
            var label = kind + " " + strategy;
            assertEquals(Map.of(4, 4, 5, 5, 8, 6, 9, 7), reportedByKeyLevel, label + ": reported levels by key level");
            assertNull(parentLevelByKeyLevel.get(4), label + ": the chain head has no parent");
            assertEquals(4, parentLevelByKeyLevel.get(5), label);
            assertEquals(5, parentLevelByKeyLevel.get(8), label);
            assertEquals(8, parentLevelByKeyLevel.get(9), label);
        }
    }

    /** Check that every strategy visits each node once, with the nearest present ancestor as parent and depth below it. */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static void checkStructure(String label, AbstractSpatialIndex index, int expectedNodes, int expectedRoots,
                                       int expectedMaxDepth) {
        assertEquals(expectedNodes, index.getSpatialKeys().size(), label + ": fixture size");
        Set keys = new HashSet<>(index.getSpatialKeys());
        for (var strategy : TraversalStrategy.values()) {
            var recorder = record(index, strategy);
            assertEquals(expectedNodes, recorder.order.size(), label + " " + strategy + " visits every node");
            assertEquals(keys, new HashSet<>(recorder.order), label + " " + strategy + " visits each node once");
            var depth = new HashMap<Object, Integer>();
            for (var i = 0; i < recorder.order.size(); i++) {
                depth.put(recorder.order.get(i), (Integer) recorder.levels.get(i));
            }
            var roots = 0;
            for (var key : (List<SpatialKey>) recorder.order) {
                var expected = nearestPresentAncestor(key, keys);
                assertEquals(expected, recorder.parents.get(key), label + " " + strategy + ": parent of " + key);
                assertEquals(expected == null ? 0 : depth.get(expected) + 1, depth.get(key),
                             label + " " + strategy + ": depth of " + key);
                if (expected == null) {
                    roots++;
                }
            }
            assertEquals(expectedRoots, roots, label + " " + strategy + ": roots");
            assertEquals(expectedMaxDepth, depth.values().stream().mapToInt(Integer::intValue).max().orElseThrow(),
                         label + " " + strategy + ": deepest node");
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void aNodeWithoutEntitiesAboveOthersIsVisited(Kind kind) {
        // The 11th entity in one level-10 cell (limit 10) splits it, which empties the cell and leaves it above its
        // children. No entity is inserted after that: an insert into an empty split node goes into the node again.
        var index = newIndex(kind);
        // Points with y < z < x, which is inside one Tetree cell at level 10, and spread over both halves of x
        for (var i = 0; i < 11; i++) {
            index.insert(new Point3f(1000f + 80f * i, 100f + 10f * i, 500f + 30f * i), (byte) 10, "e" + i);
        }
        var emptyNodes = new int[1];
        index.traverse(new AbstractTreeVisitor() {
            @Override
            public boolean visitNode(SpatialIndex.SpatialNode node, int level, SpatialKey parentIndex) {
                if (node.entityIds().isEmpty()) {
                    emptyNodes[0]++;
                }
                return true;
            }
        }, TraversalStrategy.DEPTH_FIRST);
        assertTrue(emptyNodes[0] >= 1, kind + ": fixture has an empty node with nodes below it");
        var nodes = index.getSpatialKeys().size();
        assertTrue(nodes > 2, kind + ": the split made children, saw " + nodes + " nodes");
        checkStructure(kind + " empty parent", index, nodes, 1, 1);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aChainCrossingLevelTenToEleven(Kind kind) {
        // Tetree keys above level 10 are a different key class; the chain 9, 10, 11, 13 crosses it. The two other
        // nodes are separate roots.
        var index = newIndex(kind);
        var point = new Point3f(300_000f, 5_000f, 7_000f);
        for (var level : new byte[] { 9, 10, 11, 13 }) {
            index.insert(point, level, "chain" + level);
        }
        checkStructure(kind + " chain", index, 4, 1, 3);
    }
}
