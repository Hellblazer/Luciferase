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

import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialNodeImpl;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A full traversal does a number of index lookups linear in the number of nodes. The count comes from a map that
 * counts its lookups, installed through {@code createSpatialIndexMap}; there is no wall clock. The trees are dense:
 * every cell at levels 0 to D holds one entity, so every node has eight children but the leaves.
 */
@Timeout(60)
class TraversalLookupCostTest {

    /** Counts every lookup that is not an update, and every key a range scan touches. */
    private static final class CountingMap extends ConcurrentSkipListMap<MortonKey, SpatialNodeImpl<LongEntityID>> {
        final AtomicLong lookups = new AtomicLong();

        @Override
        public SpatialNodeImpl<LongEntityID> get(Object key) {
            lookups.incrementAndGet();
            return super.get(key);
        }

        @Override
        public boolean containsKey(Object key) {
            lookups.incrementAndGet();
            return super.containsKey(key);
        }

        @Override
        public MortonKey ceilingKey(MortonKey key) {
            lookups.incrementAndGet();
            return super.ceilingKey(key);
        }

        @Override
        public MortonKey higherKey(MortonKey key) {
            lookups.incrementAndGet();
            return super.higherKey(key);
        }

        @Override
        public MortonKey floorKey(MortonKey key) {
            lookups.incrementAndGet();
            return super.floorKey(key);
        }

        @Override
        public MortonKey lowerKey(MortonKey key) {
            lookups.incrementAndGet();
            return super.lowerKey(key);
        }

        @Override
        public MortonKey lastKey() {
            lookups.incrementAndGet();
            return super.lastKey();
        }

        @Override
        public MortonKey firstKey() {
            lookups.incrementAndGet();
            return super.firstKey();
        }

        /** A range scan touches every key in the range, so each of them counts as a lookup. */
        @Override
        public ConcurrentNavigableMap<MortonKey, SpatialNodeImpl<LongEntityID>> subMap(MortonKey from,
                                                                                       boolean fromInclusive,
                                                                                       MortonKey to,
                                                                                       boolean toInclusive) {
            var view = super.subMap(from, fromInclusive, to, toInclusive);
            lookups.addAndGet(1 + view.size());
            return view;
        }
    }

    private static final class CountingOctree extends Octree<LongEntityID, String> {
        CountingOctree() {
            super(new SequentialLongIDGenerator(), 10, (byte) 20);
        }

        @Override
        protected ConcurrentNavigableMap<MortonKey, SpatialNodeImpl<LongEntityID>> createSpatialIndexMap() {
            return new CountingMap();
        }

        long lookups() {
            return ((CountingMap) spatialIndex).lookups.get();
        }

        void resetLookups() {
            ((CountingMap) spatialIndex).lookups.set(0);
        }
    }

    private static final class Counter extends AbstractTreeVisitor<MortonKey, LongEntityID, String> {
        int nodes;

        @Override
        public boolean visitNode(SpatialIndex.SpatialNode<MortonKey, LongEntityID> node, int level,
                                 MortonKey parentIndex) {
            nodes++;
            return true;
        }
    }

    /** One entity in every cell at levels 0 to {@code deepest}. */
    private static CountingOctree denseTree(int deepest) {
        var octree = new CountingOctree();
        for (var level = 0; level <= deepest; level++) {
            var cells = 1 << level;
            var size = (float) (1 << 21) / cells;
            for (var i = 0; i < cells; i++) {
                for (var j = 0; j < cells; j++) {
                    for (var k = 0; k < cells; k++) {
                        octree.insert(new Point3f((i + 0.5f) * size, (j + 0.5f) * size, (k + 0.5f) * size),
                                      (byte) level, "e");
                    }
                }
            }
        }
        return octree;
    }

    @Test
    void fullTraversalOfADenseTreeDoesLookupsLinearInTheNodeCount() {
        // Levels 0 to 3: 585 nodes. Levels 0 to 4: 4681 nodes, eight times as many.
        long[] lookups = new long[2];
        int[] nodes = new int[2];
        for (var d = 0; d < 2; d++) {
            var octree = denseTree(3 + d);
            var counter = new Counter();
            octree.resetLookups();
            octree.traverse(counter, TraversalStrategy.DEPTH_FIRST);
            lookups[d] = octree.lookups();
            nodes[d] = counter.nodes;
            assertEquals(octree.nodeCount(), nodes[d], "the traversal visits every node");
        }
        System.out.println("LOOKUPS " + nodes[0] + " nodes " + lookups[0] + " lookups; " + nodes[1] + " nodes " + lookups[1] + " lookups");
        assertEquals(585, nodes[0]);
        assertEquals(4681, nodes[1]);
        for (var d = 0; d < 2; d++) {
            assertTrue(lookups[d] <= (long) BOUND_PER_NODE * nodes[d],
                       "lookups " + lookups[d] + " for " + nodes[d] + " nodes exceed " + BOUND_PER_NODE + " per node");
        }
        // Linear: eight times the nodes must not cost more than about eight times the lookups (a quadratic walk
        // would cost sixty-four times)
        assertTrue(lookups[1] <= 10 * lookups[0],
                   "8x the nodes cost " + lookups[1] + " lookups against " + lookups[0]);
    }

    /**
     * Lookups per node. Measured on 2026-12-20: 4.27 per node at 585 nodes and 4.28 at 4681 (2501 and 20054 lookups).
     * The earlier implementation, which scanned every present descendant at every deeper level and walked
     * {@code parent()} for each, measured 7.86 and 9.86 on the same trees (4597 and 46142), growing with the depth,
     * and fails this bound.
     */
    private static final int BOUND_PER_NODE = 6;
}
