/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.visitor;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Traversal ordering and level reporting for {@link AbstractSpatialIndex#traverse}, {@code traverseFrom} and
 * {@code traverseRegion}.
 *
 * @author hal.hildebrand
 */
public class TraversalOrderAndLevelTest {

    private static final byte ROOT_LEVEL = 3;
    private static final byte DEEPEST    = 5;

    /** Records every node visit in call order, with the level and parent the traversal reported. */
    private static final class Recorder<K extends SpatialKey<K>> extends AbstractTreeVisitor<K, LongEntityID, String> {
        final List<K>       order   = new ArrayList<>();
        final List<Integer> levels  = new ArrayList<>();
        final List<K>       parents = new ArrayList<>();

        @Override
        public boolean visitNode(SpatialIndex.SpatialNode<K, LongEntityID> node, int level, K parentIndex) {
            order.add(node.sfcIndex());
            levels.add(level);
            parents.add(parentIndex);
            return true;
        }
    }

    /**
     * Nested chain ROOT_LEVEL..DEEPEST around one corner, plus a second branch that splits at ROOT_LEVEL+1, so the
     * tree has depth >= 2 and more than one child under some node.
     */
    private static <K extends SpatialKey<K>> void populate(AbstractSpatialIndex<K, LongEntityID, String> index) {
        var a = new Point3f(100f, 100f, 100f);
        var b = new Point3f(140_000f, 100f, 100f);
        for (var level = ROOT_LEVEL; level <= DEEPEST; level++) {
            index.insert(a, level, "a" + level);
        }
        for (var level = (byte) (ROOT_LEVEL + 1); level <= DEEPEST; level++) {
            index.insert(b, level, "b" + level);
        }
    }

    private static <K extends SpatialKey<K>> void assertPostOrder(Recorder<K> post, Recorder<K> pre) {
        assertTrue(post.order.size() >= 4, "expected a multi-level tree, got " + post.order.size() + " nodes");
        assertTrue(post.levels.stream().mapToInt(Integer::intValue).max().orElse(0)
                   - post.levels.stream().mapToInt(Integer::intValue).min().orElse(0) >= 2,
                   "tree must have depth >= 2");

        // every node exactly once
        assertEquals(post.order.size(), new HashSet<>(post.order).size(), "node visited more than once");
        // same node set as the pre-order traversal of the same tree
        assertEquals(new HashSet<>(pre.order), new HashSet<>(post.order),
                     "POST_ORDER must visit the same nodes as PRE_ORDER");
        // each child before its parent
        for (var i = 0; i < post.order.size(); i++) {
            var parent = post.parents.get(i);
            if (parent != null) {
                var parentPos = post.order.indexOf(parent);
                assertTrue(parentPos > i, "parent " + parent + " visited at " + parentPos + " before its child "
                                          + post.order.get(i) + " at " + i);
            }
        }
    }

    @Test
    void octreePostOrderVisitsEveryNodeChildrenBeforeParent() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 10);
        populate(octree);

        var pre = new Recorder<MortonKey>();
        octree.traverse(pre, TraversalStrategy.PRE_ORDER);
        var post = new Recorder<MortonKey>();
        octree.traverse(post, TraversalStrategy.POST_ORDER);

        assertPostOrder(post, pre);
    }

    @Test
    @SuppressWarnings("unchecked")
    void tetreePostOrderVisitsEveryNodeChildrenBeforeParent() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 10);
        populate(tetree);

        var pre = new Recorder<TetreeKey<? extends TetreeKey<?>>>();
        tetree.traverse(pre, TraversalStrategy.PRE_ORDER);
        var post = new Recorder<TetreeKey<? extends TetreeKey<?>>>();
        tetree.traverse(post, TraversalStrategy.POST_ORDER);

        assertPostOrder(post, pre);
    }

    // ===== Luciferase-230pk: traverseFrom / traverseRegion report the node key's own level =====

    private static <K extends SpatialKey<K>> void assertReportedLevelsAreKeyLevels(Recorder<K> r) {
        assertFalse(r.order.isEmpty(), "expected visits");
        for (var i = 0; i < r.order.size(); i++) {
            assertEquals((int) r.order.get(i).getLevel(), r.levels.get(i),
                         "level reported for " + r.order.get(i) + " must be its key level");
        }
    }

    private static <K extends SpatialKey<K>> void assertTraverseFromReportsKeyLevel(
    AbstractSpatialIndex<K, LongEntityID, String> index, Recorder<K> full) {
        // pick a level-(ROOT_LEVEL+1) node that has a child
        K start = null;
        for (var key : full.order) {
            if (key.getLevel() == ROOT_LEVEL + 1) {
                start = key;
                break;
            }
        }
        assertNotNull(start, "fixture must contain a level " + (ROOT_LEVEL + 1) + " node");
        var k = (int) start.getLevel();
        assertTrue(k > 0);

        var from = new Recorder<K>();
        index.traverseFrom(from, TraversalStrategy.PRE_ORDER, start);

        assertEquals(start, from.order.get(0));
        assertEquals(k, from.levels.get(0), "start node must report its own key level");
        assertTrue(from.order.size() >= 2, "start node must have descendants in the fixture");
        for (var i = 1; i < from.order.size(); i++) {
            assertEquals((int) from.order.get(i).getLevel(), from.levels.get(i));
        }
        assertEquals(k + 1, from.levels.get(1), "first child must report k+1");
    }

    @Test
    void octreeTraverseFromReportsStartKeyLevel() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 10);
        populate(octree);
        var full = new Recorder<MortonKey>();
        octree.traverse(full, TraversalStrategy.PRE_ORDER);
        assertTraverseFromReportsKeyLevel(octree, full);
    }

    @Test
    void tetreeTraverseFromReportsStartKeyLevel() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 10);
        populate(tetree);
        var full = new Recorder<TetreeKey<? extends TetreeKey<?>>>();
        tetree.traverse(full, TraversalStrategy.PRE_ORDER);
        assertTraverseFromReportsKeyLevel(tetree, full);
    }

    @Test
    void octreeTraverseRegionReportsEachNodesOwnLevel() {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 10);
        populate(octree);
        // an unrelated node that is not a descendant of anything traversed first: a lone level-5 cell
        octree.insert(new Point3f(1_500_000f, 1_500_000f, 1_500_000f), DEEPEST, "c");

        var region = new Recorder<MortonKey>();
        octree.traverseRegion(region, new Spatial.Cube(0f, 0f, 0f, 2_000_000f), TraversalStrategy.PRE_ORDER);

        assertReportedLevelsAreKeyLevels(region);
        assertTrue(region.levels.contains((int) ROOT_LEVEL), "level-" + ROOT_LEVEL + " node must report its level");
        assertTrue(region.levels.contains((int) DEEPEST), "level-" + DEEPEST + " nodes must report their level");
        var startsAtDeepest = 0;
        for (var i = 0; i < region.order.size(); i++) {
            if (region.parents.get(i) == null && region.levels.get(i) == DEEPEST) {
                startsAtDeepest++;
            }
        }
        assertEquals(1, startsAtDeepest, "the lone level-" + DEEPEST + " node is its own region start and reports " + DEEPEST);
    }
}
