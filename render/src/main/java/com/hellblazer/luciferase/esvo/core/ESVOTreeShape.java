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

/**
 * What a walk from the root of an {@link ESVOOctreeData} finds, reading the children the way
 * {@link ESVOTraversal} does: the child in slot c of a node is at {@code node + offset + popcount(childMask & ((1 << c)
 * - 1))}, the offset coming through the far-pointer table when the node has the far flag (Luciferase-r8jrw).
 *
 * <p>A node with no children is a terminal node: in a tree {@code OctreeBuilder} writes, each is a voxel (it has leaf
 * mask 0xFF), and the voxel count is also the number of set leaf-mask bits among the interior nodes. The depth is the
 * level of the deepest node reached, the root being level 0, so a builder tree of depth d has depth d.
 *
 * @param nodes         the nodes the data holds
 * @param reachable     the nodes a walk from node 0 reaches
 * @param interior      reachable nodes with a child mask
 * @param terminal      reachable nodes without one
 * @param voxels        the leaf-mask bits set among the child-mask bits of the interior nodes
 * @param depth         the level of the deepest reachable node
 * @param invalidEdges  child slots that name no node, or a far entry the table does not have
 * @param revisits      child slots that lead to a node the walk had already reached (a shared subtree or a cycle)
 * @param farNodes      reachable nodes with the far flag
 * @param childSlots    child slots over the interior nodes
 */
public record ESVOTreeShape(int nodes, int reachable, int interior, int terminal, int voxels, int depth, int invalidEdges,
                            int revisits, int farNodes, int childSlots) {

    /**
     * The deepest tree the format holds: the reader {@link ESVOTraversal} has 23 scales (the root's children are scale 22
     * and level 1), and the OpenCL kernels keep a stack of 24 frames.
     */
    public static final int MAX_DEPTH = 23;

    /** Nodes the data holds that a walk from the root does not reach. */
    public int orphaned() {
        return nodes - reachable;
    }

    /**
     * The index of the child in {@code slot} of {@code node}, which is at {@code index}; -1 when the node has no such
     * child, the far entry is not in the table, or the index is not a node of {@code data}.
     */
    public static int childIndex(ESVOOctreeData data, ESVONodeUnified node, int index, int slot) {
        if (!node.hasChild(slot)) {
            return -1;
        }
        long offset = ESVOOctreeData.firstChildOffset(node, data.getFarPointers());
        if (offset == Long.MIN_VALUE) {
            return -1;
        }
        long child = (long) index + offset + node.getChildOffset(slot);
        return child >= 0 && child <= Integer.MAX_VALUE && data.hasNode((int) child) ? (int) child : -1;
    }

    /**
     * Walk {@code data} from node 0, or return what its last walk found if it has not changed since. An empty tree has
     * every figure 0.
     */
    public static ESVOTreeShape of(ESVOOctreeData data) {
        return data.shape();
    }

    /**
     * The walk itself: breadth first over an int queue with the level of each queued node beside it, and a bit set for
     * the nodes seen, so a tree of 1.6 million nodes needs two int arrays of its node count and a bit set of its largest
     * index, where boxed collections took a quarter of a gigabyte. A sparse file can hold a node at an index near 2^31
     * (a far pointer reaches there), and a bit set of that index is 256 MB for one node: when the largest index is more
     * than {@value #DENSE_FACTOR} times the node count (and 1024), the nodes seen go in a hash set instead.
     */
    static ESVOTreeShape walk(ESVOOctreeData data) {
        return walk(data, DENSE_FACTOR);
    }

    /** The bit set is used when the largest node index is at most this many times the node count (plus 1024). */
    static final int DENSE_FACTOR = 8;

    /** Whether the walk of {@code data} would use a bit set; a test hook. */
    static boolean usesBitSet(ESVOOctreeData data, int denseFactor) {
        int max = Integer.MIN_VALUE;
        for (int index : data.getNodeIndices()) {
            max = Math.max(max, index);
        }
        return max <= (long) denseFactor * data.getNodeCount() + 1024;
    }

    static ESVOTreeShape walk(ESVOOctreeData data, int denseFactor) {
        int count = data.getNodeCount();
        if (count == 0 || !data.hasNode(0)) {
            return new ESVOTreeShape(count, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }
        int reachable = 0, interior = 0, terminal = 0, voxels = 0, depth = 0, invalid = 0, revisits = 0, far = 0, slots = 0;
        boolean dense = usesBitSet(data, denseFactor);
        var seen = dense ? new java.util.BitSet() : null;
        var seenSparse = dense ? null : new java.util.HashSet<Integer>();
        var queue = new int[count];
        var levels = new int[count];
        int head = 0, tail = 0;
        if (dense) {
            seen.set(0);
        } else {
            seenSparse.add(0);
        }
        queue[tail++] = 0;
        while (head < tail) {
            int index = queue[head];
            int level = levels[head++];
            var node = data.getNode(index);
            reachable++;
            depth = Math.max(depth, level);
            far += node.isFar() && node.getChildMask() != 0 ? 1 : 0;
            if (node.getChildMask() == 0) {
                terminal++;
                continue;
            }
            interior++;
            voxels += Integer.bitCount(node.getLeafMask() & node.getChildMask());
            for (int slot = 0; slot < 8; slot++) {
                if (!node.hasChild(slot)) {
                    continue;
                }
                slots++;
                int child = childIndex(data, node, index, slot);
                if (child < 0) {
                    invalid++;
                } else if (dense ? seen.get(child) : !seenSparse.add(child)) {
                    revisits++;
                } else {
                    if (dense) {
                        seen.set(child);
                    }
                    queue[tail] = child;
                    levels[tail++] = level + 1;
                }
            }
        }
        return new ESVOTreeShape(count, reachable, interior, terminal, voxels, depth, invalid, revisits, far, slots);
    }
}
