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
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An over-full node whose entities all map to one child cell declines to split. Each try rebuilds the redistribution
 * map from every entity in the node, so trying again on every insert made n inserts into one cell cost O(n^2). The
 * node now remembers the count at which the split was declined and tries again only when the count has doubled or
 * when an entity for a different child arrives. These tests count the calls to the subdivision hook, so they hold no
 * wall-clock bound.
 */
@Timeout(60)
class OverfullNodeSplitTest {

    private static final int  MAX_ENTITIES = 4;
    private static final byte LEVEL        = 10;

    /** An Octree that counts how often the subdivision hook is called. */
    private static final class CountingOctree extends Octree<LongEntityID, String> {
        final AtomicInteger tries = new AtomicInteger();

        CountingOctree(EntityIDGenerator<LongEntityID> gen) {
            super(gen, MAX_ENTITIES, (byte) 20);
        }

        @Override
        protected void handleNodeSubdivision(MortonKey parentMorton, byte parentLevel,
                                             SpatialNodeImpl<LongEntityID> parentNode) {
            tries.incrementAndGet();
            super.handleNodeSubdivision(parentMorton, parentLevel, parentNode);
        }

        /** Add an entity to the nodes its bounds intersect, the way a spanning insert does (a bypass of insertAtPosition). */
        void spanInto(LongEntityID id, Point3f position, EntityBounds bounds, byte level) {
            entityManager.createOrUpdateEntity(id, "span", position, bounds);
            insertWithSpanning(id, bounds, level);
        }

        MortonKey cell(Point3f position, byte level) {
            return calculateSpatialIndex(position, level);
        }
    }

    /** A Tetree that counts how often the subdivision hook is called. */
    private static final class CountingTetree extends Tetree<LongEntityID, String> {
        final AtomicInteger tries = new AtomicInteger();

        CountingTetree(EntityIDGenerator<LongEntityID> gen) {
            super(gen, MAX_ENTITIES, (byte) 20);
        }

        @Override
        protected void handleNodeSubdivision(TetreeKey<? extends TetreeKey<?>> parentTetIndex, byte parentLevel,
                                             SpatialNodeImpl<LongEntityID> parentNode) {
            tries.incrementAndGet();
            super.handleNodeSubdivision(parentTetIndex, parentLevel, parentNode);
        }

        /** Add an entity to the nodes its bounds intersect, the way a spanning insert does (a bypass of insertAtPosition). */
        void spanInto(LongEntityID id, Point3f position, EntityBounds bounds, byte level) {
            entityManager.createOrUpdateEntity(id, "span", position, bounds);
            insertWithSpanning(id, bounds, level);
        }

        TetreeKey<? extends TetreeKey<?>> cell(Point3f position, byte level) {
            return calculateSpatialIndex(position, level);
        }

        TetreeKey<? extends TetreeKey<?>> childOf(Point3f position) {
            return subdivisionChildOf(cell(position, LEVEL), LEVEL, position);
        }
    }

    /**
     * Two points in the same level-10 tetrahedron that the subdivision puts in different level-11 children, found by
     * scanning a fixed grid, so the test needs no hand-computed tetrahedron geometry. Neither point is on the
     * main diagonal, where the tetrahedra meet.
     */
    private static Point3f[] tetreePair(CountingTetree tetree) {
        var base = new Point3f(30f, 10f, 5f);
        var cell = tetree.cell(base, LEVEL);
        var baseChild = tetree.childOf(base);
        for (var x = 7f; x < 2048f; x += 97f) {
            for (var y = 3f; y < 2048f; y += 89f) {
                for (var z = 1f; z < 2048f; z += 83f) {
                    var q = new Point3f(x, y, z);
                    if (tetree.cell(q, LEVEL).equals(cell) && !tetree.childOf(q).equals(baseChild)) {
                        return new Point3f[] { base, q };
                    }
                }
            }
        }
        throw new AssertionError("no second child found in the cell of " + base);
    }

    /** The most tries n inserts into one declined cell may cost: one per doubling plus the first, with slack. */
    private static int triesBound(int n) {
        return 2 * (32 - Integer.numberOfLeadingZeros(n)) + 4;
    }

    @Test
    void octreeInsertsIntoOneCellTryFewSplits() {
        var octree = new CountingOctree(new SequentialLongIDGenerator());
        var p = new Point3f(10f, 10f, 10f);
        var n = 4000;
        for (var i = 0; i < n; i++) {
            octree.insert(p, LEVEL, "e" + i);
        }
        assertEquals(n, octree.entityCount());
        assertEquals(1, octree.nodeCount(), "every entity maps to one child, so no split can happen");
        assertTrue(octree.tries.get() >= 1, "the split is tried at least once");
        assertTrue(octree.tries.get() <= triesBound(n),
                   "split tries must grow with log n, was " + octree.tries.get() + " for " + n + " inserts");
    }

    @Test
    void tetreeInsertsIntoOneCellTryFewSplits() {
        var tetree = new CountingTetree(new SequentialLongIDGenerator());
        var p = new Point3f(10f, 10f, 10f);
        var n = 4000;
        for (var i = 0; i < n; i++) {
            tetree.insert(p, LEVEL, "e" + i);
        }
        assertEquals(n, tetree.entityCount());
        assertTrue(tetree.tries.get() >= 1, "the split is tried at least once");
        assertTrue(tetree.tries.get() <= triesBound(n),
                   "split tries must grow with log n, was " + tetree.tries.get() + " for " + n + " inserts");
    }

    @Test
    void declinedNodeSplitsWhenAnEntityForAnotherChildArrives() {
        var octree = new CountingOctree(new SequentialLongIDGenerator());
        var p = new Point3f(10f, 10f, 10f);
        // 1000 entities in one level-11 child of the level-10 cell; the split is declined and then left alone
        for (var i = 0; i < 1000; i++) {
            octree.insert(p, LEVEL, "e" + i);
        }
        assertEquals(1, octree.nodeCount());
        var triesBefore = octree.tries.get();

        // 1100 is in the other half of the 2048-wide level-10 cell along x, so a different level-11 child
        var other = new Point3f(1100f, 10f, 10f);
        octree.insert(other, LEVEL, "other");

        assertTrue(octree.tries.get() > triesBefore, "an entity for a second child must trigger a try at once");
        assertTrue(octree.nodeCount() > 1, "the node must have split into children");
        var found = octree.lookup(other, (byte) (LEVEL + 1));
        assertEquals(1, found.size(), "the new entity is alone in its own level-11 child node");
        assertEquals(1001, octree.entityCount());
    }

    @Test
    void shrunkNodeStartsOverAndTriesAgain() {
        var octree = new CountingOctree(new SequentialLongIDGenerator());
        var p = new Point3f(10f, 10f, 10f);
        var ids = new ArrayList<LongEntityID>();
        for (var i = 0; i < 40; i++) {
            ids.add(octree.insert(p, LEVEL, "e" + i));
        }
        var triesFull = octree.tries.get();
        assertTrue(triesFull >= 1);

        // Shrink to MAX_ENTITIES entities, well under half of the count at which the split was declined, so the
        // record is dropped.
        for (var i = MAX_ENTITIES; i < ids.size(); i++) {
            assertTrue(octree.removeEntity(ids.get(i)));
        }
        assertEquals(1, octree.nodeCount());

        // The node is over-full again from the fifth entity: that try is a new one, not suppressed by the old record.
        octree.insert(p, LEVEL, "again");
        assertEquals(triesFull + 1, octree.tries.get(),
                     "a node that shrank below half of the declined count tries the split afresh");
    }

    @Test
    void tetreeDeclinedNodeSplitsWhenAnEntityForAnotherChildArrives() {
        var tetree = new CountingTetree(new SequentialLongIDGenerator());
        var pair = tetreePair(tetree);
        for (var i = 0; i < 1000; i++) {
            tetree.insert(pair[0], LEVEL, "e" + i);
        }
        var triesBefore = tetree.tries.get();
        assertFalse(tetree.hasChildren(tetree.cell(pair[0], LEVEL)), "every entity maps to one child, so the split was declined");

        tetree.insert(pair[1], LEVEL, "other");

        assertTrue(tetree.tries.get() > triesBefore, "an entity for a second child must trigger a try at once");
        assertTrue(tetree.hasChildren(tetree.cell(pair[0], LEVEL)), "the node must have split");
    }

    @Test
    void octreeSpanningInsertForAnotherChildClearsTheDeclinedRecord() {
        var octree = new CountingOctree(new SequentialLongIDGenerator());
        var a = new Point3f(10f, 10f, 10f);
        var b = new Point3f(1100f, 10f, 10f); // another level-11 child of the same level-10 cell
        for (var i = 0; i < 1000; i++) {
            octree.insert(a, LEVEL, "e" + i);
        }
        var cell = octree.cell(a, LEVEL);
        assertFalse(octree.hasChildren(cell));
        var triesBefore = octree.tries.get();

        // A spanning add goes straight to node.addEntity: no try, and no comparison with the declined record. The
        // entity's position is in child B.
        var spanning = new LongEntityID(5000);
        octree.spanInto(spanning, b, new EntityBounds(new Point3f(1000f, 5f, 5f), new Point3f(1200f, 15f, 15f)), LEVEL);
        assertTrue(octree.lookup(a, LEVEL).contains(spanning), "the spanning entity is in the declined node");
        assertEquals(triesBefore, octree.tries.get(), "a spanning add does not try a split");

        // The next insert for child A would have been suppressed by a record that says everything maps to A
        octree.insert(a, LEVEL, "next");
        // One try for the node, and one for the child the split fills beyond capacity, which declines
        assertEquals(triesBefore + 2, octree.tries.get(), "the node holds an entity for B, so the split is tried");
        assertTrue(octree.hasChildren(cell), "and it splits");
    }

    @Test
    void tetreeSpanningInsertForAnotherChildClearsTheDeclinedRecord() {
        var tetree = new CountingTetree(new SequentialLongIDGenerator());
        var pair = tetreePair(tetree);
        for (var i = 0; i < 1000; i++) {
            tetree.insert(pair[0], LEVEL, "e" + i);
        }
        var cell = tetree.cell(pair[0], LEVEL);
        assertFalse(tetree.hasChildren(cell));
        var triesBefore = tetree.tries.get();

        var q = pair[1];
        var spanning = new LongEntityID(5000);
        tetree.spanInto(spanning, q, new EntityBounds(new Point3f(q.x - 1f, q.y - 1f, q.z - 1f),
                                                      new Point3f(q.x + 1f, q.y + 1f, q.z + 1f)), LEVEL);
        assertTrue(tetree.lookup(pair[0], LEVEL).contains(spanning), "the spanning entity is in the declined node");
        assertEquals(triesBefore, tetree.tries.get(), "a spanning add does not try a split");

        tetree.insert(pair[0], LEVEL, "next");
        // One try for the node, and one for the child the split fills beyond capacity, which declines
        assertEquals(triesBefore + 2, tetree.tries.get(),
                     "the node holds an entity for another child, so the split is tried");
        assertTrue(tetree.hasChildren(cell), "and it splits");
    }

    @Test
    void updateIntoAnotherChildTriesTheSplit() {
        var octree = new CountingOctree(new SequentialLongIDGenerator());
        var a = new Point3f(10f, 10f, 10f);
        var b = new Point3f(1100f, 10f, 10f);
        var ids = new ArrayList<LongEntityID>();
        for (var i = 0; i < 1000; i++) {
            ids.add(octree.insert(a, LEVEL, "e" + i));
        }
        var cell = octree.cell(a, LEVEL);
        assertFalse(octree.hasChildren(cell));
        var triesBefore = octree.tries.get();

        // An update is a remove and an insert at the new position: the insert is the entity for child B
        octree.updateEntity(ids.get(0), b, LEVEL);

        assertTrue(octree.tries.get() > triesBefore, "the moved entity is for a second child, so the split is tried");
        assertTrue(octree.hasChildren(cell), "and it splits");
    }
}
