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
package com.hellblazer.luciferase.esvo.core;

import com.hellblazer.luciferase.esvo.traversal.DAGTraversalHelper;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.sparse.core.SparseVoxelData;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SparseVoxelData#resolveChildIndex} on trees {@link OctreeBuilder} wrote (Luciferase-r8jrw). The default added the
 * node's child pointer to the node's index and ignored the far flag, so for a node that has one the pointer is an index
 * into the far-pointer table and the result was a node somewhere else; {@code DAGTraversalHelper} and the coherence
 * analyzers read children through it.
 */
class ESVOOctreeDataChildIndexTest {

    /** A block that needs far pointers (the builder's layout puts a node's children after those of the nodes before it). */
    private static ESVOOctreeData farTree() {
        var data = TreeRays.block(4, 60, 6);
        assertTrue(data.getFarPointers().length > 0, "the tree needs the far-pointer table");
        return data;
    }

    @Test
    void everyChildOfEveryNodeIsTheOneTheReaderFinds() {
        var data = farTree();
        int far = 0, checked = 0;
        for (int index = 0; index < data.getNodeCount(); index++) {
            var node = data.getNode(index);
            far += node.isFar() && node.getChildMask() != 0 ? 1 : 0;
            for (int slot = 0; slot < 8; slot++) {
                if (node.hasChild(slot)) {
                    assertEquals(ESVOTreeShape.childIndex(data, node, index, slot), data.resolveChildIndex(index, node, slot),
                                 "node " + index + " slot " + slot + (node.isFar() ? " (far)" : ""));
                    checked++;
                }
            }
        }
        assertTrue(far > 0, "the comparison covers nodes with the far flag");
        assertEquals(ESVOTreeShape.of(data).childSlots(), checked, "every child slot of the tree");
    }

    @Test
    void theVoxelsFoundThroughTheHelperAreTheVoxelsTheTreeWasBuiltFrom() {
        var data = farTree();
        var found = new HashSet<Long>();
        collect(data, 0, 0, 0, 0, found);
        assertEquals(TreeRays.encode(ContourFixtures.block(4, 60, 4, 60, 4, 60)), found);
    }

    private static void collect(ESVOOctreeData data, int index, int x, int y, int z, Set<Long> found) {
        var node = data.getNode(index);
        for (int slot = 0; slot < 8; slot++) {
            if (!node.hasChild(slot)) {
                continue;
            }
            int cx = x * 2 + (slot & 1), cy = y * 2 + ((slot >> 1) & 1), cz = z * 2 + ((slot >> 2) & 1);
            if (node.isChildLeaf(slot)) {
                found.add((long) cx | ((long) cy << 16) | ((long) cz << 32));
            } else {
                collect(data, DAGTraversalHelper.resolveChildIndex(data, index, node, slot), cx, cy, cz, found);
            }
        }
    }

    @Test
    void aPathOfOctantsLeadsToTheLeafThroughTheHelper() {
        var data = farTree();
        // follow the last child of every node from the root until a node with only leaf children
        var path = new java.util.ArrayList<Integer>();
        int index = 0;
        while (true) {
            var node = data.getNode(index);
            int slot = 31 - Integer.numberOfLeadingZeros(node.getChildMask());
            if (node.isChildLeaf(slot)) {
                break;
            }
            path.add(slot);
            index = ESVOTreeShape.childIndex(data, node, index, slot);
        }
        int expected = index;
        assertEquals(expected, DAGTraversalHelper.traverseToLeaf(data, path.stream().mapToInt(Integer::intValue).toArray()));
    }

    @Test
    void aFarFlagWithNoTableEntryIsReportedNotReadFromTheWrongNode() {
        var data = new ESVOOctreeData(1 << 12);
        data.setNode(0, new ESVONodeUnified((byte) 0, (byte) 1, true, 3, (byte) 0, 0));
        data.setFarPointers(new int[] {5});
        var node = data.getNode(0);
        var thrown = assertThrows(IllegalStateException.class, () -> data.resolveChildIndex(0, node, 0));
        assertTrue(thrown.getMessage().contains("far-pointer entry 3") && thrown.getMessage().contains("1 entries"), thrown.getMessage());
        assertThrows(IndexOutOfBoundsException.class, () -> data.resolveChildIndex(0, node, 8));
    }
}
