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
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Prism, Pyramid and the flat SFC array keep no node hierarchy ({@code hasNodeHierarchy()} is false), so a traversal
 * sees every node as a root at depth 0 with no parent and no children, whatever levels the entities were inserted at.
 */
@Timeout(60)
class FlatIndexTraversalTest {

    enum Kind {
        PRISM, PYRAMID, SFC
    }

    @SuppressWarnings("rawtypes")
    private static AbstractSpatialIndex newIndex(Kind kind) {
        return switch (kind) {
            case PRISM -> new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 100f, 10);
            case PYRAMID -> new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 20);
            case SFC -> new SFCArrayIndex<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 20);
        };
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static final class Recorder extends AbstractTreeVisitor {
        final List<Object>  keys    = new ArrayList<>();
        final List<Integer> levels  = new ArrayList<>();
        final List<Object>  parents = new ArrayList<>();
        final List<Integer> childCounts = new ArrayList<>();

        @Override
        public boolean visitNode(SpatialIndex.SpatialNode node, int level, SpatialKey parentIndex) {
            keys.add(node.sfcIndex());
            levels.add(level);
            parents.add(parentIndex);
            return true;
        }

        @Override
        public void leaveNode(SpatialIndex.SpatialNode node, int level, int childCount) {
            childCounts.add(childCount);
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void everyNodeIsARootAtDepthZeroWithNoChildren(Kind kind) {
        var index = newIndex(kind);
        // Different positions and levels: in an index with a hierarchy these would nest
        index.insert(new Point3f(10f, 10f, 10f), (byte) 4, "a");
        index.insert(new Point3f(10f, 10f, 10f), (byte) 6, "b");
        index.insert(new Point3f(30f, 20f, 40f), (byte) 5, "c");
        index.insert(new Point3f(60f, 30f, 70f), (byte) 8, "d");
        var nodes = index.nodeCount();
        assertTrue(nodes >= 3, kind + " fixture holds several nodes, had " + nodes);

        for (var strategy : TraversalStrategy.values()) {
            var recorder = new Recorder();
            index.traverse(recorder, strategy);
            assertEquals(nodes, recorder.keys.size(), kind + " " + strategy + " visits every node");
            assertEquals(nodes, new HashSet<>(recorder.keys).size(), kind + " " + strategy + " visits each node once");
            assertEquals(new HashSet<>(index.getSpatialKeys()), new HashSet<>(recorder.keys));
            assertTrue(recorder.levels.stream().allMatch(l -> l == 0), kind + " " + strategy + " depths " + recorder.levels);
            assertTrue(recorder.parents.stream().allMatch(p -> p == null), kind + " " + strategy + " parents " + recorder.parents);
            assertTrue(recorder.childCounts.stream().allMatch(c -> c == 0),
                       kind + " " + strategy + " child counts " + recorder.childCounts);
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void rebalancingAnIndexWithoutAHierarchyChangesNothing(Kind kind) {
        // The default balancer rebalances from every root, and here every node is a root. Its split and merge do
        // nothing without a hierarchy, so the rebalance must succeed and leave the index as it was.
        var index = newIndex(kind);
        for (var i = 0; i < 40; i++) {
            index.insert(new Point3f(10f + i, 10f + i, 10f + 2 * i), (byte) (3 + i % 6), "e" + i);
        }
        var nodesBefore = index.getSpatialKeys().size();
        var entitiesBefore = index.entityCount();

        var result = index.rebalanceTree();

        assertTrue(result.successful(), kind + " rebalance succeeded");
        assertEquals(0, result.totalModifications(), kind + " rebalance changed no node");
        assertEquals(nodesBefore, index.getSpatialKeys().size());
        assertEquals(entitiesBefore, index.entityCount());
    }
}
