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
 * //   direct node (far flag clear): start = childPtr
 * //   far node (far flag set):      start = getFarPointers()[childPtr]
 * // child = getChildPointers()[start + popcount(childMask & ((1 << s) - 1))]
 * }</pre>
 *
 * <p>{@code childPtr} is the 14-bit field of the node, so a node whose children begin at entry 16384 or later takes
 * the far flag and an index into the far table, as a node of the ESVO tree whose first child is far away does (there
 * the table holds relative offsets, here the entry of the child-pointer table). The far table holds at most
 * {@link #MAX_FAR_POINTERS} entries: a DAG has at most {@code 16384} nodes with a direct locator and
 * {@code 16384} with a far one, and the builder refuses a source tree that needs more.
 *
 * <p>This enables node sharing (multiple parents pointing to the same subtree),
 * which is the foundation of DAG compression.
 *
 * <h3>Child Index Resolution</h3>
 * <p>The {@link #resolveChildIndex(int, ESVONodeUnified, int)} method returns the node index of a child by the rule
 * above. {@code parentIdx} is not used.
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

    /** The most entries the far table holds: the far index is the 14-bit child-pointer field of a node. */
    int MAX_FAR_POINTERS = 1 << 14;

    /**
     * The child-pointer table: the entries from the start of the children of a node, as many as it has children, are the
     * node indices of those children in the order of their slots. A DAG with no node that has a child has none.
     *
     * @return the table (never null)
     */
    int[] getChildPointers();

    /**
     * The far table: for a node with the far flag, {@code getFarPointers()[childPtr]} is the entry of
     * {@link #getChildPointers()} where its children begin.
     *
     * @return the table, empty when no node is far (never null)
     */
    @Override
    int[] getFarPointers();

    /**
     * The entry of {@link #getChildPointers()} that holds the child of {@code node} in slot {@code octant}.
     *
     * @param node the parent node
     * @param octant the slot [0-7]
     * @param farPointers the far table
     * @return the entry
     * @throws IndexOutOfBoundsException if the octant is not in [0, 7] or a far node names an entry the far table lacks
     */
    static int childEntry(ESVONodeUnified node, int octant, int[] farPointers) {
        if (octant < 0 || octant > 7) {
            throw new IndexOutOfBoundsException("Octant must be in [0, 7], got: " + octant);
        }
        int start = node.getChildPtr();
        if (node.isFar()) {
            if (farPointers == null || start >= farPointers.length) {
                throw new IndexOutOfBoundsException("Far pointer " + start + " out of bounds [0, "
                                                    + (farPointers == null ? 0 : farPointers.length) + ")");
            }
            start = farPointers[start];
        }
        return start + Integer.bitCount(node.getChildMask() & ((1 << octant) - 1));
    }

    /**
     * Resolve the child index for a given parent node and octant: the node index the child-pointer table holds at
     * {@link #childEntry}. {@code parentIdx} is ignored.
     *
     * @param parentIdx parent node index (ignored for DAGs)
     * @param node parent node
     * @param octant child octant [0-7]
     * @return the node index of the child
     * @throws IndexOutOfBoundsException if octant is not in [0, 7], or the entry is not in the child-pointer table
     */
    @Override
    default int resolveChildIndex(int parentIdx, ESVONodeUnified node, int octant) {
        int entry = childEntry(node, octant, getFarPointers());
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
