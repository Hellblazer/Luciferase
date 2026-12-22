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
package com.hellblazer.luciferase.esvo.dag;

import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.sparse.core.CoordinateSpace;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The DAG {@link DAGBuilder} builds and {@code DAGDeserializer} reads back: the nodes, the child-pointer table the
 * nodes index, the page base table that turns the 14-bit child pointer of a node into an entry of it, and the metadata.
 *
 * <p>The arrays are held, not copied: a DAG is built once and read.
 */
public final class DAGOctreeDataImpl implements DAGOctreeData {
    private final ESVONodeUnified[] nodes;
    private final int[] childPointers;
    private final int[] pageBases;
    private final DAGMetadata metadata;

    public DAGOctreeDataImpl(ESVONodeUnified[] nodes, int[] childPointers, int[] pageBases, DAGMetadata metadata) {
        this.nodes = nodes;
        this.childPointers = childPointers;
        this.pageBases = pageBases;
        this.metadata = metadata;
    }

    /**
     * The reason the tables and the nodes do not make a DAG, or null if they do: a page base table that does not have a
     * page per {@code NODES_PER_PAGE} nodes or holds an entry that is not an entry of the child-pointer table, a node with
     * the far flag (a DAG has none), children that begin or end outside the child-pointer table, a child that is no node,
     * or a node that is its own ancestor. Only what the walk from node 0 reaches is checked for cycles.
     */
    public static String problem(ESVONodeUnified[] nodes, int[] childPointers, int[] pageBases) {
        int count = nodes.length;
        if (pageBases.length != DAGOctreeData.pageCount(count)) {
            return "the page base table has " + pageBases.length + " entries and " + count + " nodes need "
                   + DAGOctreeData.pageCount(count) + " (" + DAGOctreeData.NODES_PER_PAGE + " nodes to a page)";
        }
        for (int i = 0; i < pageBases.length; i++) {
            if (pageBases[i] < 0 || pageBases[i] > childPointers.length) {
                return "page base " + i + " is " + pageBases[i] + ", outside the child-pointer table of " + childPointers.length;
            }
        }
        for (int i = 0; i < childPointers.length; i++) {
            if (childPointers[i] < 0 || childPointers[i] >= count) {
                return "child-pointer entry " + i + " is " + childPointers[i] + " and the DAG has " + count + " nodes";
            }
        }
        for (int i = 0; i < count; i++) {
            var node = nodes[i];
            if (node.isFar()) {
                return "node " + i + " has the far flag, which a DAG does not use (its children begin at a page base plus the child pointer)";
            }
            int mask = node.getChildMask();
            if (mask == 0) {
                continue;
            }
            long start = (long) pageBases[i >> DAGOctreeData.PAGE_SHIFT] + node.getChildPtr();
            if (start + Integer.bitCount(mask) > childPointers.length) {
                return "node " + i + " has " + Integer.bitCount(mask) + " children from child-pointer entry " + start
                       + " and the table has " + childPointers.length;
            }
        }
        if (count == 0) {
            return null;
        }
        // cycles: a depth-first walk from node 0; state 0 not seen, 1 on the path, 2 done
        var state = new byte[count];
        var stack = new int[count + 1];
        var slot = new int[count + 1];
        int top = 0;
        stack[0] = 0;
        state[0] = 1;
        while (top >= 0) {
            var node = nodes[stack[top]];
            int mask = node.getChildMask();
            int s = slot[top];
            while (s < 8 && (mask & (1 << s)) == 0) {
                s++;
            }
            if (s == 8) {
                state[stack[top]] = 2;
                top--;
                continue;
            }
            slot[top] = s + 1;
            int child = childPointers[DAGOctreeData.childEntry(stack[top], node, s, pageBases)];
            if (state[child] == 1) {
                return "node " + stack[top] + " slot " + s + " leads to node " + child + ", which is its own ancestor: the DAG has a cycle";
            }
            if (state[child] == 0) {
                state[child] = 1;
                stack[++top] = child;
                slot[top] = 0;
            }
        }
        return null;
    }

    @Override
    public ESVONodeUnified[] nodes() {
        return nodes;
    }

    @Override
    public int[] getChildPointers() {
        return childPointers;
    }

    @Override
    public int[] getPageBases() {
        return pageBases;
    }

    @Override
    public DAGMetadata getMetadata() {
        return metadata;
    }

    @Override
    public float getCompressionRatio() {
        return metadata.compressionRatio();
    }

    @Override
    public int[] getContours() {
        return new int[0]; // Contours stored separately
    }

    @Override
    public ByteBuffer nodesToByteBuffer() {
        var buffer = ByteBuffer.allocateDirect(DAGLimits.nodeBufferBytes(nodes.length)).order(ByteOrder.nativeOrder());
        for (var node : nodes) {
            node.writeTo(buffer);
        }
        buffer.flip();
        return buffer;
    }

    @Override
    public CoordinateSpace getCoordinateSpace() {
        return CoordinateSpace.UNIT_CUBE;
    }

    @Override
    public int nodeCount() {
        return nodes.length;
    }

    @Override
    public int maxDepth() {
        return metadata.maxDepth();
    }

    @Override
    public int leafCount() {
        int count = 0;
        for (var node : nodes) {
            if (node.getChildMask() == 0) {
                count++;
            }
        }
        return count;
    }

    @Override
    public int internalCount() {
        return nodes.length - leafCount();
    }

    @Override
    public int sizeInBytes() {
        // in long: a DAG of 2^28 nodes or more is more bytes than an int holds, and the figure stops at the largest int
        return (int) Math.min(Integer.MAX_VALUE, (long) nodes.length * ESVONodeUnified.SIZE_BYTES);
    }
}
