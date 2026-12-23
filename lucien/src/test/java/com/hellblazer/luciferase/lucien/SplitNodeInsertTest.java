// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.octree.OctreeBalancer;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeBalancer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A node that has been split stays split: an entity inserted at its level goes to a cell below it, even though the split
 * left the node with no entities of its own. A node whose children have been merged back into it is a leaf again.
 *
 * @author hal.hildebrand
 */
class SplitNodeInsertTest {

    private static final byte LEVEL = 10;
    private static final int  SIZE  = Constants.lengthAtLevel(LEVEL);

    /** An index with entities spread through one cell at {@link #LEVEL}, enough to have split it. */
    private static <Key extends SpatialKey<Key>> Key split(AbstractSpatialIndex<Key, LongEntityID, String> index) {
        var random = new Random(31);
        Key node = null;
        for (int i = 0; i < 9; i++) {
            var id = index.insert(inCell(random), LEVEL, "e" + i);
            if (i == 0) {
                node = index.getEntityLocations(id).iterator().next();
            }
        }
        assertTrue(index.hasChildren(node), "the node split");
        return node;
    }

    /** A point in the tetrahedron, and so the cube cell, the first insert goes to. */
    private static Point3f inCell(Random random) {
        float a = random.nextFloat(), b = random.nextFloat(), c = random.nextFloat();
        var high = Math.max(a, Math.max(b, c));
        var low = Math.min(a, Math.min(b, c));
        var middle = a + b + c - high - low;
        return new Point3f(SIZE * (5 + high * 0.98f + 0.01f), SIZE * (5 + middle * 0.98f + 0.01f),
                           SIZE * (5 + low * 0.98f + 0.01f));
    }

    private static <Key extends SpatialKey<Key>> void assertGoesBelow(
    AbstractSpatialIndex<Key, LongEntityID, String> index, Key node) {
        assertEquals(0, entitiesOn(index, node), "the split left the node empty");
        var random = new Random(32);
        var strays = new ArrayList<Point3f>();
        for (int i = 0; i < 5; i++) {
            var p = inCell(random);
            var id = index.insert(p, LEVEL, "late" + i);
            if (index.getEntityLocations(id).stream().anyMatch(key -> key.getLevel() <= LEVEL)) {
                strays.add(p);
            }
        }
        assertEquals(List.of(), strays, "entities taken by the split node");
    }

    private static <Key extends SpatialKey<Key>> int entitiesOn(AbstractSpatialIndex<Key, LongEntityID, String> index,
                                                                Key node) {
        return (int) index.nodes()
                          .filter(n -> n.sfcIndex().equals(node))
                          .mapToLong(n -> n.entityIds().size())
                          .sum();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aSplitNodeSendsNewEntitiesToItsChildren(boolean octree) {
        if (octree) {
            var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 4, (byte) 15);
            assertGoesBelow(index, split(index));
        } else {
            var index = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 4, (byte) 15);
            assertGoesBelow(index, split(index));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aNodeItsChildrenAreMergedIntoIsALeaf(boolean octree) {
        if (octree) {
            var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 32, (byte) 15);
            var balancer = new OctreeBalancer<>(index, index.getEntityManager(), (byte) 15, 32);
            assertLeafAfterMerge(index, balancer::mergeNodes);
        } else {
            var index = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 32, (byte) 15);
            var balancer = new TetreeBalancer<>(index, index.getEntityManager(), (byte) 15, 32);
            assertLeafAfterMerge(index, balancer::mergeNodes);
        }
    }

    private interface Merge<Key> {
        boolean merge(java.util.Set<Key> nodes, Key parent);
    }

    private static <Key extends SpatialKey<Key>> void assertLeafAfterMerge(
    AbstractSpatialIndex<Key, LongEntityID, String> index, Merge<Key> merge) {
        var random = new Random(33);
        var ids = new ArrayList<LongEntityID>();
        var positions = new ArrayList<Point3f>();
        Key node = null;
        for (int i = 0; i < 12; i++) {
            positions.add(inCell(random));
            ids.add(index.insert(positions.get(i), LEVEL, "e" + i));
            if (i == 0) {
                node = index.getEntityLocations(ids.get(0)).iterator().next();
            }
        }
        var parent = node;
        assertTrue(index.subdivide(parent), "the node split");
        var children = new HashSet<Key>();
        ids.forEach(id -> children.addAll(index.getEntityLocations(id)));
        assertTrue(!children.contains(parent) && children.size() > 1, () -> "children " + children);

        assertTrue(merge.merge(children, parent));

        assertEquals(12, entitiesOn(index, parent));
        assertTrue(!index.hasChildren(parent), "the merged node has no children");
        for (int i = 0; i < ids.size(); i++) {
            var found = index.lookup(positions.get(i), LEVEL);
            assertTrue(found.contains(ids.get(i)), "lookup at " + positions.get(i) + " found " + found);
        }
        var late = index.insert(inCell(random), LEVEL, "late");
        assertEquals(java.util.Set.of(parent), index.getEntityLocations(late));
    }
}
