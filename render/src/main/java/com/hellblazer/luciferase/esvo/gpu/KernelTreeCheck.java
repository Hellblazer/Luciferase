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
package com.hellblazer.luciferase.esvo.gpu;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVOTreeShape;
import com.hellblazer.luciferase.esvo.dag.DAGOctreeData;

import java.util.Arrays;

/**
 * Whether the OpenCL kernels can walk a tree (Luciferase-r8jrw). The kernels read {@code octree[]}, {@code
 * farPointers[]} and the DAG's {@code childPointers[]} at the indices the nodes name, and keep a stack of one frame per
 * level; a tree with a child that is no node, a node that is the child of two slots (or its own ancestor), or more
 * levels than the stack holds is refused here with the reason, before anything is uploaded. The kernels check the same
 * bounds again for every index they read, and flag the ray, so a tree that gets past this (a hand-built one with a
 * count that is wrong) is not read out of bounds either.
 */
final class KernelTreeCheck {

    /** The levels below the root a tree can have: the kernels' stack holds 24 frames, the reader of the format 23 levels. */
    static final int MAX_LEVELS = ESVOTreeShape.MAX_DEPTH;

    private KernelTreeCheck() {}

    /** The reason the kernel cannot walk {@code data}, or null if it can. */
    static String problem(ESVOOctreeData data) {
        if (data.getNodeCount() == 0) {
            return null;
        }
        var indices = data.getNodeIndices();
        if (indices[0] != 0) {
            return "there is no node 0 (the lowest index is " + indices[0] + "): the kernel starts at node 0";
        }
        if (indices[indices.length - 1] != indices.length - 1) {
            return "the node indices are not 0 to " + (indices.length - 1) + " (the last is " + indices[indices.length - 1]
                   + "): the kernel reads the node at position n as node n";
        }
        if (data.maxDepth() > MAX_LEVELS) {
            return "the data says its depth is " + data.maxDepth() + " levels; the kernel's stack holds " + (MAX_LEVELS + 1)
                   + " frames and the format " + MAX_LEVELS + " levels";
        }
        var shape = data.shape();
        if (shape.invalidEdges() > 0) {
            return shape.invalidEdges() + " child slots lead to no node (an index outside the " + data.getNodeCount()
                   + " nodes, or a far-pointer entry outside the table of " + data.getFarPointers().length + ")";
        }
        if (shape.revisits() > 0) {
            return shape.revisits() + " child slots lead to a node that another slot or an ancestor already leads to: the layout is not a tree";
        }
        if (shape.depth() > MAX_LEVELS) {
            return "the tree is " + shape.depth() + " levels deep; the kernel's stack holds " + (MAX_LEVELS + 1) + " frames and the format "
                   + MAX_LEVELS + " levels";
        }
        return null;
    }

    /**
     * The reason the kernel cannot walk {@code dag}, or null if it can. A node may be the child of many parents (that is
     * the point of a DAG); a child that is no node, an entry the child-pointer table does not have, a page the page base
     * table does not have, a far flag, a cycle, or a path with more levels than the stack holds is refused.
     */
    static String problem(DAGOctreeData dag) {
        int count = dag.nodeCount();
        if (count == 0) {
            return null;
        }
        var pointers = dag.getChildPointers();
        int entries = pointers == null ? 0 : pointers.length;
        var bases = dag.getPageBases() == null ? new int[0] : dag.getPageBases();
        if (bases.length != DAGOctreeData.pageCount(count)) {
            return "the page base table has " + bases.length + " entries and " + count + " nodes need " + DAGOctreeData.pageCount(count);
        }
        // the levels below each node on its longest path; -1 not yet known, -2 on the path being walked
        var below = new int[count];
        Arrays.fill(below, -1);
        var stack = new int[count + 1];
        var slot = new int[count + 1];
        int top = 0;
        stack[0] = 0;
        slot[0] = 0;
        below[0] = -2;
        while (top >= 0) {
            int at = stack[top];
            var node = dag.getNode(at);
            int mask = node.getChildMask();
            int s = slot[top];
            while (s < 8 && (mask & (1 << s)) == 0) {
                s++;
            }
            if (s == 8) {
                // all children done: the node is as deep as its deepest child plus one
                int deepest = -1;
                for (int i = 0; i < 8; i++) {
                    if ((mask & (1 << i)) != 0) {
                        deepest = Math.max(deepest, below[pointers[DAGOctreeData.childEntry(at, node, i, bases)]]);
                    }
                }
                below[at] = deepest + 1;
                top--;
                continue;
            }
            slot[top] = s + 1;
            if (node.isFar()) {
                return "node " + at + " has the far flag, which a DAG does not use: the kernel reads pageBases[node >> " + DAGOctreeData.PAGE_SHIFT
                       + "] + childPtr";
            }
            long entry = (long) bases[at >> DAGOctreeData.PAGE_SHIFT] + node.getChildPtr() + Integer.bitCount(mask & ((1 << s) - 1));
            if (entry < 0 || entry >= entries) {
                return "node " + at + " slot " + s + " reads child-pointer entry " + entry + " and the table has " + entries;
            }
            int child = pointers[(int) entry];
            if (child < 0 || child >= count) {
                return "node " + at + " slot " + s + " leads to node " + child + " and the DAG has " + count;
            }
            if (below[child] == -2) {
                return "node " + at + " slot " + s + " leads to node " + child + ", which is its own ancestor: the DAG has a cycle";
            }
            if (below[child] == -1) {
                below[child] = -2;
                stack[++top] = child;
                slot[top] = 0;
            }
        }
        if (below[0] > MAX_LEVELS) {
            return "the DAG is " + below[0] + " levels deep; the kernel's stack holds " + (MAX_LEVELS + 1) + " frames and the format "
                   + MAX_LEVELS + " levels";
        }
        return null;
    }
}
