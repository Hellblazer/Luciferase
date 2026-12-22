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
package com.hellblazer.luciferase.esvo.traversal;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.dag.DAGBuilder;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;
import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.sparse.core.PointerAddressingMode;
import com.hellblazer.luciferase.sparse.core.SparseVoxelData;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test DAG traversal correctness by comparing SVO and DAG results on same scene.
 *
 * <p>Validates that traversal using SparseVoxelData.resolveChildIndex() produces
 * correct results for both RELATIVE (SVO) and ABSOLUTE (DAG) addressing modes.
 *
 * @author hal.hildebrand
 */
@DisplayName("DAG Traversal Correctness Tests")
class DAGTraversalCorrectnessTest {

    /**
     * Test resolveChildIndex() with SVO data (RELATIVE mode).
     */
    @Test
    @DisplayName("resolveChildIndex() works with SVO (RELATIVE mode)")
    void testResolveChildIndexSVO() {
        var svo = createSimpleSVO();

        // Root at index 0 has children at octants 0 and 7
        var root = svo.getNode(0);
        assertNotNull(root);

        // Verify addressing mode
        assertEquals(PointerAddressingMode.RELATIVE, svo.getAddressingMode(),
            "SVO should use RELATIVE addressing");

        // Resolve child index for octant 0
        int childIdx0 = svo.resolveChildIndex(0, root, 0);
        assertTrue(childIdx0 >= 0 && childIdx0 < svo.nodeCount(),
            "Child index for octant 0 should be valid");

        // Resolve child index for octant 7
        int childIdx7 = svo.resolveChildIndex(0, root, 7);
        assertTrue(childIdx7 >= 0 && childIdx7 < svo.nodeCount(),
            "Child index for octant 7 should be valid");

        // Child indices should be different
        assertNotEquals(childIdx0, childIdx7,
            "Different octants should resolve to different child indices");
    }

    /**
     * Test resolveChildIndex() with DAG data (ABSOLUTE mode).
     */
    @Test
    @DisplayName("resolveChildIndex() works with DAG (ABSOLUTE mode)")
    void testResolveChildIndexDAG() {
        var svo = createSimpleSVO();
        var dag = DAGBuilder.from(svo).build();

        // Root at index 0 has children at octants 0 and 7
        var root = dag.getNode(0);
        assertNotNull(root);

        // Verify addressing mode
        assertEquals(PointerAddressingMode.ABSOLUTE, dag.getAddressingMode(),
            "DAG should use ABSOLUTE addressing");

        // Resolve child index for octant 0
        int childIdx0 = dag.resolveChildIndex(0, root, 0);
        assertTrue(childIdx0 >= 0 && childIdx0 < dag.nodeCount(),
            "Child index for octant 0 should be valid");

        // Resolve child index for octant 7
        int childIdx7 = dag.resolveChildIndex(0, root, 7);
        assertTrue(childIdx7 >= 0 && childIdx7 < dag.nodeCount(),
            "Child index for octant 7 should be valid");

        // Child indices should be different
        assertNotEquals(childIdx0, childIdx7,
            "Different octants should resolve to different child indices");
    }

    /**
     * The DAG unfolds to the source tree: walking both from the root through {@code resolveChildIndex}, every position holds a
     * node with the same child mask and the same leaf mask, and the walks visit the same number of positions. The indices
     * differ (the DAG shares subtrees, so its pool is shorter); what is compared is the tree each one stands for. Checked on
     * the corners tree, which shares nothing between its 8 chains but their tails, and on a tree of a block repeated in every
     * cell of a coarse grid, where the DAG must be much smaller than the source (so the sharing is real, not assumed).
     */
    @Test
    @DisplayName("SVO and DAG unfold to the same tree, node for node")
    void testStructuralEquivalence() {
        var corners = createMultiLevelSVO(3);
        var cornersDag = DAGBuilder.from(corners).build();
        assertEquals(corners.maxDepth(), cornersDag.maxDepth(), "SVO and DAG should have same max depth");
        assertUnfoldEqual(corners, cornersDag, "corners");

        var repeated = createRepeatedBlockSVO(6);
        var repeatedDag = DAGBuilder.from(repeated).build();
        assertTrue(repeatedDag.nodeCount() * 3 < repeated.nodeCount(),
                   "the repeated block is shared: " + repeatedDag.nodeCount() + " DAG nodes of " + repeated.nodeCount());
        assertUnfoldEqual(repeated, repeatedDag, "repeated block");
    }

    /** Walks the two trees in step; returns the positions visited. */
    private static void assertUnfoldEqual(SparseVoxelData<ESVONodeUnified> source, SparseVoxelData<ESVONodeUnified> dag, String name) {
        int[] visited = { 0 };
        assertUnfoldEqual(source, 0, dag, 0, name, "root", visited);
        assertTrue(visited[0] >= source.nodeCount(), name + ": the walk visits every node of the source, " + visited[0] + " of " + source.nodeCount());
    }

    private static void assertUnfoldEqual(SparseVoxelData<ESVONodeUnified> source, int s, SparseVoxelData<ESVONodeUnified> dag, int d,
                                          String name, String path, int[] visited) {
        var a = source.getNode(s);
        var b = dag.getNode(d);
        visited[0]++;
        assertEquals(a.getChildMask(), b.getChildMask(), name + " at " + path + ": child mask");
        assertEquals(a.getLeafMask(), b.getLeafMask(), name + " at " + path + ": leaf mask");
        for (int octant = 0; octant < 8; octant++) {
            if (a.hasChild(octant)) {
                assertUnfoldEqual(source, source.resolveChildIndex(s, a, octant), dag, dag.resolveChildIndex(d, b, octant),
                                  name, path + "/" + octant, visited);
            }
        }
    }

    /** A 3-voxel pattern repeated in each cell of 8 x 8 x 8 voxels of a cube of {@code 2^depth}: much sharing. */
    private ESVOOctreeData createRepeatedBlockSVO(int depth) {
        var voxels = new java.util.ArrayList<Point3i>();
        int cells = (1 << depth) / 8;
        for (int cx = 0; cx < cells; cx++) {
            for (int cy = 0; cy < cells; cy++) {
                for (int cz = 0; cz < cells; cz++) {
                    int x = cx * 8, y = cy * 8, z = cz * 8;
                    voxels.add(new Point3i(x + 1, y + 2, z + 3));
                    voxels.add(new Point3i(x + 6, y + 6, z + 1));
                    voxels.add(new Point3i(x + 2, y + 5, z + 7));
                }
            }
        }
        try (var builder = new OctreeBuilder(depth)) {
            return builder.buildFromVoxels(voxels, depth);
        }
    }

    /**
     * Test traversal at various tree depths (3, 5, 8 levels).
     */
    @Test
    @DisplayName("Traversal works at various tree depths")
    void testVariousTreeDepths() {
        int[] depths = {3, 5, 8};

        for (int depth : depths) {
            var svo = createMultiLevelSVO(depth);
            var dag = DAGBuilder.from(svo).build();

            // Verify both have correct depth
            assertEquals(depth, svo.maxDepth(),
                String.format("SVO should have depth %d", depth));
            assertEquals(depth, dag.maxDepth(),
                String.format("DAG should have depth %d", depth));

            // Verify traversal works for both
            assertTraversalWorks(svo, "SVO at depth " + depth);
            assertTraversalWorks(dag, "DAG at depth " + depth);
        }
    }

    /**
     * Test leaf node detection works for both modes.
     */
    @Test
    @DisplayName("Leaf node detection works for both SVO and DAG")
    void testLeafDetection() {
        var svo = createSimpleSVO();
        var dag = DAGBuilder.from(svo).build();

        // Find a leaf node in SVO
        ESVONodeUnified svoLeaf = null;
        for (int i = 0; i < svo.nodeCount(); i++) {
            var node = svo.getNode(i);
            if (node != null && node.getChildMask() == 0) {
                svoLeaf = node;
                break;
            }
        }

        assertNotNull(svoLeaf, "SVO should have at least one leaf node");

        // Find a leaf node in DAG
        ESVONodeUnified dagLeaf = null;
        for (int i = 0; i < dag.nodeCount(); i++) {
            var node = dag.getNode(i);
            if (node != null && node.getChildMask() == 0) {
                dagLeaf = node;
                break;
            }
        }

        assertNotNull(dagLeaf, "DAG should have at least one leaf node");

        // Verify leaf nodes have no children
        assertEquals(0, svoLeaf.getChildMask(), "SVO leaf should have no children");
        assertEquals(0, dagLeaf.getChildMask(), "DAG leaf should have no children");
    }

    /**
     * Test edge case: single-node tree (root is leaf).
     */
    @Test
    @DisplayName("Single-node tree (root is leaf)")
    void testSingleNodeTree() {
        var svo = createSingleNodeSVO();
        var dag = DAGBuilder.from(svo).build();

        // Both should have exactly 1 node
        assertEquals(1, svo.nodeCount(), "SVO should have 1 node");
        assertEquals(1, dag.nodeCount(), "DAG should have 1 node");

        // Both roots should be leaves
        var svoRoot = svo.getNode(0);
        var dagRoot = dag.getNode(0);

        assertEquals(0, svoRoot.getChildMask(), "SVO root should be leaf");
        assertEquals(0, dagRoot.getChildMask(), "DAG root should be leaf");
    }

    /**
     * Test exception handling: invalid octant index.
     */
    @Test
    @DisplayName("Invalid octant index throws exception")
    void testInvalidOctantIndex() {
        var svo = createSimpleSVO();
        var root = svo.getNode(0);

        assertThrows(IndexOutOfBoundsException.class,
            () -> svo.resolveChildIndex(0, root, -1),
            "Negative octant should throw exception");

        assertThrows(IndexOutOfBoundsException.class,
            () -> svo.resolveChildIndex(0, root, 8),
            "Octant >= 8 should throw exception");
    }

    // === Helper Methods ===

    /**
     * Create a simple 2-level SVO for testing.
     *
     * <p>Structure:
     * <pre>
     * Root (index 0) has children at octants 0 and 7
     * Child 0 (index 1) is a leaf
     * Child 7 (index 2) is a leaf
     * </pre>
     */
    private ESVOOctreeData createSimpleSVO() {
        var nodes = new ESVONodeUnified[3];

        // Root node with children at octants 0 and 7
        nodes[0] = new ESVONodeUnified();
        nodes[0].setChildMask(0b10000001);  // children at 0 and 7
        nodes[0].setChildPtr(1);  // children start at index 1
        nodes[0].setValid(true);

        // Child 0 (leaf with specific mask pattern)
        nodes[1] = new ESVONodeUnified();
        nodes[1].setChildMask(0);  // no children
        nodes[1].setLeafMask(0x0F);  // lower 4 voxels
        nodes[1].setValid(true);

        // Child 7 (leaf with different mask pattern)
        nodes[2] = new ESVONodeUnified();
        nodes[2].setChildMask(0);  // no children
        nodes[2].setLeafMask(0xF0);  // upper 4 voxels (different from child 0)
        nodes[2].setValid(true);

        return ESVOOctreeData.fromNodes(nodes);
    }

    /**
     * Create a multi-level SVO of {@code depth} levels below the root, from {@link OctreeBuilder}: one voxel in each of
     * the 8 corners of the cube, so the root has 8 children and each is a chain of {@code depth - 1} nodes. The tree
     * the test built by hand put the first child's grandchildren between the first and second child, so the children of a
     * node were not contiguous, which the layout requires; the depth it reported was the depth of a different tree, and
     * the test was disabled over "tree depth calculation" (Luciferase-r8jrw).
     *
     * @param depth tree depth (number of levels)
     */
    private ESVOOctreeData createMultiLevelSVO(int depth) {
        int far = (1 << depth) - 1;
        var voxels = new java.util.ArrayList<Point3i>();
        for (int x = 0; x <= far; x += far) {
            for (int y = 0; y <= far; y += far) {
                for (int z = 0; z <= far; z += far) {
                    voxels.add(new Point3i(x, y, z));
                }
            }
        }
        try (var builder = new OctreeBuilder(depth)) {
            return builder.buildFromVoxels(voxels, depth);
        }
    }

    /**
     * Create a single-node SVO (root is leaf).
     */
    private ESVOOctreeData createSingleNodeSVO() {
        var nodes = new ESVONodeUnified[1];
        nodes[0] = new ESVONodeUnified();
        nodes[0].setChildMask(0);  // no children
        nodes[0].setLeafMask(0xFF);  // all leaf
        nodes[0].setValid(true);
        return ESVOOctreeData.fromNodes(nodes);
    }

    /**
     * Assert that traversal works for given data structure.
     */
    private void assertTraversalWorks(SparseVoxelData<ESVONodeUnified> data, String message) {
        var root = data.getNode(0);
        assertNotNull(root, message + ": should have root node");

        // Try to resolve each child
        for (int octant = 0; octant < 8; octant++) {
            if ((root.getChildMask() & (1 << octant)) != 0) {
                int childIdx = data.resolveChildIndex(0, root, octant);
                assertTrue(childIdx >= 0 && childIdx < data.nodeCount(),
                    message + String.format(": child index for octant %d should be valid", octant));

                var child = data.getNode(childIdx);
                assertNotNull(child,
                    message + String.format(": child at octant %d should exist", octant));
            }
        }
    }
}
