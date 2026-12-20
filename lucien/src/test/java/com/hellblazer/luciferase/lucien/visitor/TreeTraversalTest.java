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

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for tree traversal with visitor pattern.
 *
 * <p>The fixtures are multi-level trees. {@link #populateTree()} builds the nine nodes {@code a3..a7} and
 * {@code b4..b7}: {@code a3} is the only root, it has the children {@code a4} and {@code b4}, and each of those
 * heads a chain down to level 7. Tests that depend on the tree shape assert the node count first, so a fixture
 * that collapses to one node fails there instead of passing the order and depth assertions trivially.
 *
 * @author hal.hildebrand
 */
public class TreeTraversalTest {

    private static final byte ROOT_LEVEL = 3;
    private static final byte DEEPEST    = 7;
    private static final int  TREE_NODES = 9;

    private Octree<LongEntityID, String> octree;

    @BeforeEach
    public void setUp() {
        octree = new Octree<>(new SequentialLongIDGenerator(), 10,     // max entities per node
                              (byte) 10  // max depth
        );
    }

    /**
     * Chain {@code a3..a7} around one corner plus a second branch {@code b4..b7} that splits off at level 4: nine
     * nodes, one root, depth 4.
     */
    private void populateTree() {
        var a = new Point3f(100f, 100f, 100f);
        var b = new Point3f(140_000f, 100f, 100f);
        for (var level = ROOT_LEVEL; level <= DEEPEST; level++) {
            octree.insert(a, level, "a" + level);
        }
        for (var level = (byte) (ROOT_LEVEL + 1); level <= DEEPEST; level++) {
            octree.insert(b, level, "b" + level);
        }
        assertEquals(TREE_NODES, octree.nodeCount(), "fixture must be a nine-node tree");
    }

    private static final class Recorder extends AbstractTreeVisitor<MortonKey, LongEntityID, String> {
        final List<MortonKey> order  = new ArrayList<>();
        final List<Integer>   levels = new ArrayList<>();
        final List<MortonKey> left   = new ArrayList<>();
        final List<MortonKey> parents = new ArrayList<>();

        @Override
        public void leaveNode(SpatialIndex.SpatialNode<MortonKey, LongEntityID> node, int level, int childCount) {
            left.add(node.sfcIndex());
        }

        @Override
        public boolean visitNode(SpatialIndex.SpatialNode<MortonKey, LongEntityID> node, int level,
                                 MortonKey parentIndex) {
            order.add(node.sfcIndex());
            levels.add(level);
            parents.add(parentIndex);
            return true;
        }
    }

    /**
     * A visitor that returns false from {@code visitNode} prunes that node's subtree. It is a prune, not a stop of the
     * whole traversal: siblings are still visited. Pruning at the first child of the root drops its whole chain.
     */
    @Test
    public void testVisitNodeFalsePrunesTheSubtree() {
        populateTree();

        var all = new Recorder();
        octree.traverse(all, TraversalStrategy.DEPTH_FIRST);
        assertEquals(TREE_NODES, all.order.size());

        // Prune at level 4 of the traversal depth (a4 and b4, depth 1): each of them hides a four-node chain.
        var visited = new ArrayList<MortonKey>();
        TreeVisitor<MortonKey, LongEntityID, String> pruning = new AbstractTreeVisitor<>() {
            @Override
            public boolean visitNode(SpatialIndex.SpatialNode<MortonKey, LongEntityID> node, int level,
                                     MortonKey parentIndex) {
                visited.add(node.sfcIndex());
                return level < 1;
            }
        };
        octree.traverse(pruning, TraversalStrategy.DEPTH_FIRST);

        // The root and its two children are visited; everything below the children is skipped.
        assertEquals(3, visited.size(), "root plus two pruned children, got " + visited);
        assertEquals(all.order.get(0), visited.get(0));
        assertTrue(all.order.containsAll(visited));
    }

    @Test
    public void testEntityCollectorVisitor() {
        // 30 entities in 30 separate nodes: spread far enough apart that no two share a level-10 cell.
        for (int i = 0; i < 30; i++) {
            Point3f pos = new Point3f(i * 30_000, i * 30_000, i * 30_000);
            String content = i % 2 == 0 ? "EVEN_" + i : "ODD_" + i;
            octree.insert(pos, (byte) 10, content);
        }
        assertEquals(30, octree.nodeCount(), "fixture must put each entity in its own node");

        // Collect only even entities
        EntityCollectorVisitor<MortonKey, LongEntityID, String> visitor = new EntityCollectorVisitor<>(
        content -> content.startsWith("EVEN"));

        octree.traverse(visitor, TraversalStrategy.BREADTH_FIRST);

        // Verify results
        assertEquals(15, visitor.getCollectedEntities().size(), "Should collect only even entities");
        assertTrue(visitor.getContents().stream().allMatch(c -> c.startsWith("EVEN")),
                   "All collected entities should be even");
    }

    @Test
    public void testMaxDepthLimit() {
        populateTree();

        // Without a limit the traversal reaches the deepest level (a3 is depth 0, a7 is depth 4).
        var unlimited = new NodeCountVisitor<MortonKey, LongEntityID, String>();
        octree.traverse(unlimited, TraversalStrategy.DEPTH_FIRST);
        assertEquals(TREE_NODES, unlimited.getTotalNodes());
        assertEquals(DEEPEST - ROOT_LEVEL, unlimited.getMaxLevelObserved());

        // With a limit of 3: depths 0-3 only. a3, a4..a6, b4..b6 = 7 nodes; a7 and b7 are cut.
        var limited = new NodeCountVisitor<MortonKey, LongEntityID, String>();
        limited.setMaxDepth(3);
        octree.traverse(limited, TraversalStrategy.DEPTH_FIRST);
        assertEquals(3, limited.getMaxLevelObserved(), "Should not traverse beyond max depth");
        assertEquals(TREE_NODES - 2, limited.getTotalNodes(), "the two depth-4 nodes must be cut");
    }

    @Test
    public void testNodeCountVisitor() {
        populateTree();

        NodeCountVisitor<MortonKey, LongEntityID, String> visitor = new NodeCountVisitor<>();
        octree.traverse(visitor, TraversalStrategy.DEPTH_FIRST);

        assertEquals(TREE_NODES, visitor.getTotalNodes(), "every node of the tree is visited once");
        assertEquals(TREE_NODES, visitor.getTotalEntities(), "one entity per node");
        // Level 0: a3. Level 1: a4, b4. Level 2, 3, 4: one chain node under each of them.
        assertEquals(1, visitor.getNodesAtLevel(0));
        assertEquals(2, visitor.getNodesAtLevel(1));
        assertEquals(2, visitor.getNodesAtLevel(2));
        assertEquals(2, visitor.getNodesAtLevel(3));
        assertEquals(2, visitor.getNodesAtLevel(4));
    }

    @Test
    public void testTraverseFrom() {
        populateTree();

        // Start at the b4 branch: b4..b7 are the four nodes below it, a-side nodes are not reached.
        var collector = new EntityCollectorVisitor<MortonKey, LongEntityID, String>(c -> c.equals("b4"));
        octree.traverse(collector, TraversalStrategy.DEPTH_FIRST);
        assertEquals(1, collector.getCollectedEntities().size());
        var b4 = collector.getCollectedEntities().get(0).nodeIndex();

        var visitor = new Recorder();
        octree.traverseFrom(visitor, TraversalStrategy.DEPTH_FIRST, b4);

        assertEquals(4, visitor.order.size(), "b4..b7 are the nodes at and below the start node");
        assertEquals(b4, visitor.order.get(0));
        assertEquals(List.of(4, 5, 6, 7), visitor.levels, "traverseFrom reports key levels");
    }

    @Test
    public void testTraverseRegion() {
        populateTree();

        // A region around the a-chain corner and nowhere near b (x = 140,000).
        Spatial.Cube region = new Spatial.Cube(90, 90, 90, 30);

        EntityCollectorVisitor<MortonKey, LongEntityID, String> visitor = new EntityCollectorVisitor<>();
        octree.traverseRegion(visitor, region, TraversalStrategy.LEVEL_ORDER);

        var contents = new HashSet<>(visitor.getContents());
        // Every a-chain node holds the corner point, so every one of them is in the region.
        for (var level = ROOT_LEVEL; level <= DEEPEST; level++) {
            assertTrue(contents.contains("a" + level), "region must reach a" + level + ", got " + contents);
        }
        // The visited set is a set of distinct nodes: no entity is reported twice.
        assertEquals(contents.size(), visitor.getContents().size(), "a node must not be visited twice");
    }

    @Test
    public void testVisitorCallbacks() {
        populateTree();

        List<String> callOrder = new ArrayList<>();

        TreeVisitor<MortonKey, LongEntityID, String> trackingVisitor = new TreeVisitor<>() {
            @Override
            public void beginTraversal(int totalNodes, int totalEntities) {
                callOrder.add("beginTraversal:" + totalNodes + ":" + totalEntities);
            }

            @Override
            public void endTraversal(int nodesVisited, int entitiesVisited) {
                callOrder.add("endTraversal:" + nodesVisited + ":" + entitiesVisited);
            }

            @Override
            public void leaveNode(SpatialIndex.SpatialNode<MortonKey, LongEntityID> node, int level,
                                  int childCount) {
                callOrder.add("leaveNode:" + node.sfcIndex() + ":" + childCount);
            }

            @Override
            public void visitEntity(LongEntityID entityId, String content, MortonKey nodeIndex, int level) {
                callOrder.add("visitEntity:" + content);
            }

            @Override
            public boolean visitNode(SpatialIndex.SpatialNode<MortonKey, LongEntityID> node, int level,
                                     MortonKey parentIndex) {
                callOrder.add("visitNode:" + node.sfcIndex());
                return true;
            }
        };

        octree.traverse(trackingVisitor, TraversalStrategy.DEPTH_FIRST);

        assertEquals("beginTraversal:" + TREE_NODES + ":" + TREE_NODES, callOrder.get(0));
        assertEquals("endTraversal:" + TREE_NODES + ":" + TREE_NODES, callOrder.get(callOrder.size() - 1));
        assertEquals(TREE_NODES, callOrder.stream().filter(s -> s.startsWith("visitNode")).count());
        assertEquals(TREE_NODES, callOrder.stream().filter(s -> s.startsWith("leaveNode")).count());
        assertEquals(TREE_NODES, callOrder.stream().filter(s -> s.startsWith("visitEntity")).count());

        // Nesting: every visitNode is matched by a later leaveNode of the same node, and a node's
        // visitNode comes before its entities and before any child's visitNode.
        var stack = new ArrayList<String>();
        for (var call : callOrder) {
            if (call.startsWith("visitNode:")) {
                stack.add(call.substring("visitNode:".length()));
            } else if (call.startsWith("leaveNode:")) {
                var key = call.substring("leaveNode:".length(), call.lastIndexOf(':'));
                assertEquals(stack.remove(stack.size() - 1), key, "leaveNode must close the innermost open node");
            }
        }
        assertTrue(stack.isEmpty(), "every visited node must be left");

        // The root has two children (a4, b4); the chain nodes below them have one each.
        var childCounts = callOrder.stream().filter(s -> s.startsWith("leaveNode")).map(
        s -> Integer.parseInt(s.substring(s.lastIndexOf(':') + 1))).sorted().toList();
        assertEquals(List.of(0, 0, 1, 1, 1, 1, 1, 1, 2), childCounts);
    }

    /**
     * Every strategy except POST_ORDER visits a parent before its children, and every strategy visits each node
     * exactly once. For the breadth-first strategies the reported levels never decrease.
     */
    @ParameterizedTest
    @EnumSource(value = TraversalStrategy.class, names = { "DEPTH_FIRST", "PRE_ORDER", "IN_ORDER", "BREADTH_FIRST",
                                                           "LEVEL_ORDER" })
    public void testStrategiesVisitParentBeforeChildren(TraversalStrategy strategy) {
        populateTree();

        var recorder = new Recorder();
        octree.traverse(recorder, strategy);

        assertEquals(TREE_NODES, recorder.order.size(), strategy + " must visit every node");
        assertEquals(TREE_NODES, new HashSet<>(recorder.order).size(), strategy + " visited a node twice");
        for (var i = 0; i < recorder.order.size(); i++) {
            assertEquals(recorder.levels.get(i), recorder.order.get(i).getLevel() - ROOT_LEVEL,
                         "reported level is the depth from the root");
        }
        // A node at depth d has its parent (depth d - 1) earlier in the order.
        for (var i = 0; i < recorder.levels.size(); i++) {
            var depth = recorder.levels.get(i);
            if (depth > 0) {
                assertTrue(recorder.levels.subList(0, i).contains(depth - 1),
                           strategy + ": depth " + depth + " visited before any node at depth " + (depth - 1));
            }
            // The parent the traversal reports is the node one level up, and it was visited earlier.
            var parent = recorder.parents.get(i);
            if (depth == 0) {
                assertNull(parent, strategy + ": the root has no parent");
            } else {
                assertNotNull(parent, strategy + ": " + recorder.order.get(i) + " reported no parent");
                assertEquals(recorder.order.get(i).getLevel() - 1, parent.getLevel());
                assertTrue(recorder.order.subList(0, i).contains(parent),
                           strategy + ": parent " + parent + " not visited before its child");
            }
        }
        if (strategy == TraversalStrategy.BREADTH_FIRST || strategy == TraversalStrategy.LEVEL_ORDER) {
            for (var i = 1; i < recorder.levels.size(); i++) {
                assertTrue(recorder.levels.get(i) >= recorder.levels.get(i - 1),
                           strategy + ": level decreased at position " + i + ": " + recorder.levels);
            }
        }
    }

    /**
     * With two roots the breadth-first strategies queue both and drain once: the reported levels never decrease across
     * the roots. A per-root drain visits the whole first chain before the second root and reports 0..4, 0..4.
     */
    @ParameterizedTest
    @EnumSource(value = TraversalStrategy.class, names = { "BREADTH_FIRST", "LEVEL_ORDER" })
    public void testBreadthFirstOrdersLevelsAcrossRoots(TraversalStrategy strategy) {
        var a = new Point3f(100f, 100f, 100f);
        var c = new Point3f(1_000_000f, 100f, 100f);
        for (var level = ROOT_LEVEL; level <= DEEPEST; level++) {
            octree.insert(a, level, "a" + level);
            octree.insert(c, level, "c" + level);
        }
        assertEquals(10, octree.nodeCount(), "fixture must be two five-node chains");

        var recorder = new Recorder();
        octree.traverse(recorder, strategy);

        assertEquals(10, recorder.order.size(), strategy + " must visit every node");
        assertEquals(List.of(0, 0, 1, 1, 2, 2, 3, 3, 4, 4), recorder.levels,
                     strategy + " must report the two roots, then their children, level by level");
        assertEquals(2, recorder.parents.stream().filter(java.util.Objects::isNull).count(), "two roots");
    }

    /**
     * Region traversal queues all the region's nodes and drains once, shallowest first, so no node is visited twice and
     * the nodes the traversal starts from (reported with no parent) come in non-decreasing level order.
     */
    @ParameterizedTest
    @EnumSource(value = TraversalStrategy.class, names = { "BREADTH_FIRST", "LEVEL_ORDER" })
    public void testBreadthFirstRegionStartsShallowestFirst(TraversalStrategy strategy) {
        populateTree();

        var recorder = new Recorder();
        octree.traverseRegion(recorder, new Spatial.Cube(90, 90, 90, 30), strategy);

        assertFalse(recorder.order.isEmpty(), "the region holds the a-chain");
        assertEquals(recorder.order.size(), new HashSet<>(recorder.order).size(), "a node must not be visited twice");
        var startLevels = new ArrayList<Integer>();
        for (var i = 0; i < recorder.order.size(); i++) {
            if (recorder.parents.get(i) == null) {
                startLevels.add(recorder.levels.get(i));
            }
        }
        for (var i = 1; i < startLevels.size(); i++) {
            assertTrue(startLevels.get(i) >= startLevels.get(i - 1), "start nodes out of level order: " + startLevels);
        }
    }

    /**
     * Two disjoint subtrees: a chain at levels 5 to 8 and a chain at levels 6 and 7 in another level-5 cell. A region
     * that holds both starts a traversal at every node in it. Draining the queue once per start node would visit the
     * first chain down to level 8 before the second chain's level-6 node, and the reported levels would go back from
     * 8 to 6. With one queue for the whole region they never decrease.
     */
    @ParameterizedTest
    @EnumSource(value = TraversalStrategy.class, names = { "BREADTH_FIRST", "LEVEL_ORDER" })
    public void testBreadthFirstRegionLevelsNeverDecreaseAcrossDisjointSubtrees(TraversalStrategy strategy) {
        var a = new Point3f(100f, 100f, 100f);
        var b = new Point3f(70_000f, 100f, 100f);
        for (var level = (byte) 5; level <= 8; level++) {
            octree.insert(a, level, "a" + level);
        }
        for (var level = (byte) 6; level <= 7; level++) {
            octree.insert(b, level, "b" + level);
        }
        assertEquals(6, octree.nodeCount(), "fixture: two disjoint chains");

        var recorder = new Recorder();
        octree.traverseRegion(recorder, new Spatial.Cube(0, 0, 0, 80_000), strategy);

        assertEquals(6, recorder.order.size(), "every node of both chains is in the region");
        assertEquals(6, new HashSet<>(recorder.order).size(), "a node must not be visited twice");
        for (var i = 1; i < recorder.levels.size(); i++) {
            assertTrue(recorder.levels.get(i) >= recorder.levels.get(i - 1),
                       "reported levels went back: " + recorder.levels);
        }
        assertEquals(5, recorder.levels.get(0), "the shallowest start node comes first");
    }

    /**
     * Luciferase-lsy13: IN_ORDER is documented as carrying no distinct spatial-traversal behavior — for the
     * (non-binary) Octree/Tetree it is treated identically to PRE_ORDER. Lock that contract so the documented
     * alias can't silently drift: the node visit order under IN_ORDER must equal the order under PRE_ORDER.
     */
    @Test
    public void inOrderTraversalEqualsPreOrderForSpatialTrees() {
        populateTree();
        insertTestEntities(150);
        assertTrue(octree.nodeCount() > TREE_NODES, "the random entities must add nodes to the fixture");

        var preOrder = collectVisitOrder(TraversalStrategy.PRE_ORDER);
        var inOrder = collectVisitOrder(TraversalStrategy.IN_ORDER);

        assertTrue(preOrder.size() > TREE_NODES, "expected a multi-node traversal, got " + preOrder.size());
        assertEquals(preOrder, inOrder,
                     "IN_ORDER must visit nodes in the same order as PRE_ORDER for spatial trees (Luciferase-lsy13)");
    }

    private List<MortonKey> collectVisitOrder(TraversalStrategy strategy) {
        var order = new ArrayList<MortonKey>();
        var visitor = new AbstractTreeVisitor<MortonKey, LongEntityID, String>() {
            @Override
            public boolean visitNode(SpatialIndex.SpatialNode<MortonKey, LongEntityID> node, int level,
                                     MortonKey parentIndex) {
                order.add(node.sfcIndex());
                return true;
            }
        };
        octree.traverse(visitor, strategy);
        return order;
    }

    /** Random points, each inserted at levels 3, 4 and 5 so that they nest under the level-3 roots. */
    private void insertTestEntities(int count) {
        Random rand = new Random(42);
        for (int i = 0; i < count; i++) {
            Point3f pos = new Point3f(rand.nextFloat() * 1_000_000, rand.nextFloat() * 1_000_000,
                                      rand.nextFloat() * 1_000_000);
            for (byte level = ROOT_LEVEL; level <= ROOT_LEVEL + 2; level++) {
                octree.insert(pos, level, "Entity_" + i + "_" + level);
            }
        }
    }
}
