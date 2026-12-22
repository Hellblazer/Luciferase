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
import com.hellblazer.luciferase.esvo.dag.pipeline.CompressibleOctreeData;
import com.hellblazer.luciferase.sparse.core.PointerAddressingMode;
import com.hellblazer.luciferase.sparse.core.SparseVoxelData;

/**
 * DAG (Directed Acyclic Graph) Octree Data interface.
 *
 * <p>Extends {@link CompressibleOctreeData} with DAG-specific semantics:
 *
 * <h3>Addressing</h3>
 * <p>The children of a DAG node are not stored next to it: a node may be the child of many parents. The child in
 * slot {@code s} of a node is read from the child-pointer table:
 * <pre>{@code
 * // start = the entry of the table where the children of the node begin
 * //   start = getPageBases()[nodeIdx >> PAGE_SHIFT] + childPtr
 * // child = getChildPointers()[start + popcount(childMask & ((1 << s) - 1))]
 * }</pre>
 *
 * <p>{@code childPtr} is the 14-bit field of the node, an offset within a page of {@link #NODES_PER_PAGE} nodes: the
 * builder gives each unique node its run of the table in the order of the node indices, so the runs of the nodes of a page
 * are one after another and the offset of the last of them is under {@code 8 * NODES_PER_PAGE = 16384}. The page base
 * table holds the entry where the run of the first node of each page begins. The far flag is never set in a DAG, and
 * {@link #getFarPointers()} is empty. There is no limit on the size of the table below the range of an {@code int}
 * (Luciferase-r8jrw; before it, 16384 entries direct and a far table of 16384 more).
 *
 * <p>This enables node sharing (multiple parents pointing to the same subtree),
 * which is the foundation of DAG compression.
 *
 * <h3>Child Index Resolution</h3>
 * <p>The {@link #resolveChildIndex(int, ESVONodeUnified, int)} method returns the node index of a child by the rule
 * above; {@code parentIdx} is the index of {@code node}, which the rule needs to find the page.
 *
 * <h3>Compression Metadata</h3>
 * <p>DAGs provide compression statistics through {@link #getMetadata()}:
 * <ul>
 * <li>Compression ratio (originalNodeCount / uniqueNodeCount)</li>
 * <li>Memory saved (in bytes)</li>
 * <li>Sharing distribution by tree depth</li>
 * <li>Build time and configuration</li>
 * </ul>
 *
 * @author hal.hildebrand
 * @see SparseVoxelData
 * @see PointerAddressingMode
 * @see DAGMetadata
 */
public interface DAGOctreeData extends CompressibleOctreeData {

    /**
     * Get the addressing mode for this data structure.
     *
     * <p>DAGs always use {@link PointerAddressingMode#ABSOLUTE} addressing,
     * which enables node sharing (multiple parents pointing to the same child).
     *
     * @return {@link PointerAddressingMode#ABSOLUTE}
     */
    @Override
    default PointerAddressingMode getAddressingMode() {
        return PointerAddressingMode.ABSOLUTE;
    }

    /** A page is {@code 1 << PAGE_SHIFT} nodes: 2048, so the run offsets in a page are under 8 * 2048 = 16384 (14 bits). */
    int PAGE_SHIFT = 11;

    /** The nodes of a page. */
    int NODES_PER_PAGE = 1 << PAGE_SHIFT;

    /** The largest child pointer a node holds: the 14-bit field, an offset within the page of the node. */
    int MAX_PAGE_OFFSET = (1 << 14) - 1;

    /** The pages of a DAG of {@code nodeCount} nodes: the entries of the page base table. */
    static int pageCount(int nodeCount) {
        return (int) (((long) nodeCount + NODES_PER_PAGE - 1) >> PAGE_SHIFT);
    }

    /**
     * The child-pointer table: the entries from the start of the children of a node, as many as it has children, are the
     * node indices of those children in the order of their slots. A DAG with no node that has a child has none.
     *
     * @return the table (never null)
     */
    int[] getChildPointers();

    /**
     * The page base table: entry {@code p} is the entry of {@link #getChildPointers()} where the run of the first node of
     * page {@code p} begins (nodes {@code p * NODES_PER_PAGE} on); the child pointer of a node is an offset from it.
     *
     * @return the table, {@link #pageCount} entries (never null)
     */
    int[] getPageBases();

    /** A DAG has no far pointers: the far flag is never set, the page base table does what the far table did. */
    @Override
    default int[] getFarPointers() {
        return new int[0];
    }

    /**
     * The children of a DAG node begin at an entry of the child-pointer table that its page and its offset give, so the
     * node alone does not say where they are.
     *
     * @throws UnsupportedOperationException always; use {@link #resolveChildIndex(int, ESVONodeUnified, int)} or
     *                                       {@link #childEntry(int, ESVONodeUnified, int, int[])}
     */
    @Override
    default int resolveChildPtr(ESVONodeUnified node) {
        throw new UnsupportedOperationException("the children of a DAG node begin at pageBases[nodeIdx >> " + PAGE_SHIFT
                                                + "] + childPtr, which needs the index of the node: use resolveChildIndex(parentIdx, node, octant)");
    }

    /**
     * The entry of {@link #getChildPointers()} where the children of the node at {@code nodeIdx} begin.
     *
     * @throws IndexOutOfBoundsException if the page of the node is not in the page base table
     */
    static int firstEntry(int nodeIdx, ESVONodeUnified node, int[] pageBases) {
        int page = nodeIdx >> PAGE_SHIFT;
        if (nodeIdx < 0 || pageBases == null || page >= pageBases.length) {
            throw new IndexOutOfBoundsException("Node " + nodeIdx + " is in page " + page + " and the page base table has "
                                                + (pageBases == null ? 0 : pageBases.length) + " entries");
        }
        return pageBases[page] + node.getChildPtr();
    }

    /**
     * The entry of {@link #getChildPointers()} that holds the child of {@code node} in slot {@code octant}.
     *
     * @param nodeIdx the index of {@code node}
     * @param node the parent node
     * @param octant the slot [0-7]
     * @param pageBases the page base table
     * @return the entry
     * @throws IndexOutOfBoundsException if the octant is not in [0, 7] or the page of the node is not in the table
     */
    static int childEntry(int nodeIdx, ESVONodeUnified node, int octant, int[] pageBases) {
        if (octant < 0 || octant > 7) {
            throw new IndexOutOfBoundsException("Octant must be in [0, 7], got: " + octant);
        }
        return firstEntry(nodeIdx, node, pageBases) + Integer.bitCount(node.getChildMask() & ((1 << octant) - 1));
    }

    /**
     * Resolve the child index for a given parent node and octant: the node index the child-pointer table holds at
     * {@link #childEntry}.
     *
     * @param parentIdx the index of the parent node
     * @param node parent node
     * @param octant child octant [0-7]
     * @return the node index of the child
     * @throws IndexOutOfBoundsException if octant is not in [0, 7], or the entry is not in the child-pointer table
     */
    @Override
    default int resolveChildIndex(int parentIdx, ESVONodeUnified node, int octant) {
        int entry = childEntry(parentIdx, node, octant, getPageBases());
        var table = getChildPointers();
        if (entry < 0 || entry >= table.length) {
            throw new IndexOutOfBoundsException("Child pointer index " + entry + " out of bounds [0, " + table.length + ")");
        }
        return table[entry];
    }

    /**
     * Get comprehensive metadata about this DAG.
     *
     * <p>Includes compression statistics, build configuration, and performance metrics.
     *
     * @return DAG metadata (never null)
     */
    DAGMetadata getMetadata();

    /**
     * Get the compression ratio for this DAG.
     *
     * <p>Convenience method equivalent to {@code getMetadata().compressionRatio()}.
     *
     * @return compression ratio (originalNodeCount / uniqueNodeCount)
     */
    float getCompressionRatio();
}
