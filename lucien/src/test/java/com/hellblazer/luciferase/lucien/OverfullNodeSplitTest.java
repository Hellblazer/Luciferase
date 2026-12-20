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
}
