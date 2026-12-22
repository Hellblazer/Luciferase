package com.hellblazer.luciferase.esvo.core;

import com.hellblazer.luciferase.esvo.dag.pipeline.CompressibleOctreeData;
import com.hellblazer.luciferase.render.inspector.SpatialData;
import com.hellblazer.luciferase.sparse.core.CoordinateSpace;
import com.hellblazer.luciferase.sparse.core.SparseVoxelData;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * ESVO Octree Data container for file I/O.
 *
 * <p>Manages octree nodes for serialization/deserialization. Implements both
 * {@link SpatialData} for inspector compatibility and {@link CompressibleOctreeData}
 * for the DAG compression pipeline.
 *
 * <p>Note: This implementation uses a Map-based storage internally but provides
 * array-based access through the {@link SparseVoxelData} interface.
 *
 * @author hal.hildebrand
 */
public class ESVOOctreeData implements SpatialData, CompressibleOctreeData {
    private static final Logger log = LoggerFactory.getLogger(ESVOOctreeData.class);

    private final Map<Integer, ESVONodeUnified> nodes;
    private final int maxSizeBytes;
    private int maxDepth = 0;
    private int leafCount = 0;
    private int internalCount = 0;

    /**
     * Counts the changes made through {@link #setNode}, {@link #setFarPointers} and {@link #clear}: whatever is derived
     * from the nodes (the traversal tree of a reader, the {@link #shape()}) is good for one value of it. A node object
     * that a caller keeps and changes in place is not seen; set it again (Luciferase-r8jrw).
     */
    private long modificationCount = 0;
    private ESVOTreeShape cachedShape;
    private long cachedShapeAt = -1;

    /**
     * Far pointers array for nodes that need offsets larger than 14 bits.
     * When a node has isFar()=true, its childPtr is an INDEX into this array,
     * and farPointers[childPtr] contains the actual relative offset.
     */
    private int[] farPointers = new int[0];

    /**
     * Create octree data with specified max size in bytes
     */
    public ESVOOctreeData(int maxSizeBytes) {
        this.maxSizeBytes = maxSizeBytes;
        this.nodes = new HashMap<>();
    }
    
    /**
     * Set a node at the specified index
     */
    public void setNode(int index, ESVONodeUnified node) {
        if (node != null) {
            nodes.put(index, node);
            modificationCount++;
        }
    }

    /**
     * The number of changes made to the nodes and the far-pointer table so far: a cache of anything derived from them
     * is valid while this is unchanged.
     */
    public long modificationCount() {
        return modificationCount;
    }

    /**
     * What a walk from the root finds ({@link ESVOTreeShape}), walked once for each state of the data.
     */
    public synchronized ESVOTreeShape shape() {
        if (cachedShape == null || cachedShapeAt != modificationCount) {
            cachedShape = ESVOTreeShape.walk(this);
            cachedShapeAt = modificationCount;
        }
        return cachedShape;
    }
    
    /**
     * Get a node at the specified index
     */
    public ESVONodeUnified getNode(int index) {
        return nodes.get(index);
    }
    
    /**
     * Check if a node exists at the specified index
     */
    public boolean hasNode(int index) {
        return nodes.containsKey(index);
    }
    
    /**
     * Get the number of nodes
     */
    public int getNodeCount() {
        return nodes.size();
    }
    
    /**
     * Get all node indices
     */
    public int[] getNodeIndices() {
        return nodes.keySet().stream().mapToInt(Integer::intValue).sorted().toArray();
    }
    
    /**
     * Clear all nodes
     */
    public void clear() {
        nodes.clear();
        modificationCount++;
    }
    
    /**
     * Get the maximum size in bytes
     */
    public int getMaxSizeBytes() {
        return maxSizeBytes;
    }
    
    /**
     * Get the capacity (same as max size in bytes for compatibility)
     */
    public int getCapacity() {
        return maxSizeBytes;
    }

    // SpatialData interface implementation

    @Override
    public int nodeCount() {
        return nodes.size();
    }

    @Override
    public int maxDepth() {
        return maxDepth;
    }

    @Override
    public int leafCount() {
        return leafCount;
    }

    @Override
    public int internalCount() {
        return internalCount;
    }

    @Override
    public int sizeInBytes() {
        return nodes.size() * ESVONodeUnified.SIZE_BYTES;
    }

    /**
     * Set the maximum depth of this octree.
     * @param depth maximum depth
     */
    public void setMaxDepth(int depth) {
        this.maxDepth = depth;
    }

    /**
     * Set the leaf count for this octree.
     * @param count number of leaf nodes
     */
    public void setLeafCount(int count) {
        this.leafCount = count;
    }

    /**
     * Set the internal node count for this octree.
     * @param count number of internal nodes
     */
    public void setInternalCount(int count) {
        this.internalCount = count;
    }

    /**
     * Update statistics by analyzing the octree structure.
     * Call this after building the octree.
     */
    public void updateStatistics() {
        leafCount = 0;
        internalCount = 0;
        maxDepth = 0;

        for (var node : nodes.values()) {
            if (node.getChildMask() == 0) {
                leafCount++;
            } else {
                internalCount++;
            }
        }

        // The depth of the tree, read from the tree: the level of the deepest node a walk from node 0 reaches (the
        // root is level 0). It was estimated as ceil(log8(node count)), which is below the real depth of a sparse
        // tree, and the OpenCL kernel treats a node at maxDepth as a leaf (Luciferase-r8jrw).
        if (nodes.isEmpty()) {
            return;
        }
        if (!nodes.containsKey(0)) {
            // A sparse file may hold nodes at other indices and none at 0 (the serializer round-trips one); the loader calls this
            // method, so it reports and does not throw. The depth stays 0 because it cannot be measured, and the log says so.
            log.warn("The tree has {} nodes but no node 0: there is no root to measure the depth from, so maxDepth is left at 0", nodes.size());
            return;
        }
        var shape = shape();
        if (shape.invalidEdges() > 0) {
            // The walk follows the edges that lead to a node. The depth is that of what it reached; say so.
            log.warn("The depth {} is that of the part of the tree a walk from the root can follow: {} child slots lead to no node "
                     + "(of {} reachable nodes)", shape.depth(), shape.invalidEdges(), shape.reachable());
        }
        maxDepth = shape.depth();
    }

    /**
     * Get the far pointers array.
     * When a node has isFar()=true, its childPtr is an index into this array,
     * and farPointers[childPtr] contains the actual relative offset.
     *
     * @return the far pointers array, or empty array if no far pointers
     */
    public int[] getFarPointers() {
        return farPointers;
    }

    /**
     * Set the far pointers array.
     *
     * @param farPointers array of relative offsets for far pointer resolution
     */
    public void setFarPointers(int[] farPointers) {
        this.farPointers = farPointers != null ? farPointers : new int[0];
        modificationCount++;
    }

    /**
     * The offset from a node to its first child: the child pointer, or the far-pointer table entry it indexes when the
     * node has the far flag. {@link Long#MIN_VALUE} when the table has no such entry. The one place the far flag is
     * read, for {@link #resolveChildIndex} and {@link ESVOTreeShape}.
     */
    static long firstChildOffset(ESVONodeUnified node, int[] farPointers) {
        int offset = node.getChildPtr();
        if (node.isFar()) {
            if (offset < 0 || offset >= farPointers.length) {
                return Long.MIN_VALUE;
            }
            return farPointers[offset];
        }
        return offset;
    }

    /**
     * The index of the child in slot {@code octant} of {@code node}, which sits at {@code parentIdx}: the node's offset
     * to its first child, through the far-pointer table when the node has the far flag, plus the number of children
     * below the slot. The default of {@link SparseVoxelData} ignores the far flag, which gave a wrong child for every
     * node of a builder tree that needs one (Luciferase-r8jrw).
     *
     * @throws IndexOutOfBoundsException if octant is not in [0, 7]
     * @throws IllegalStateException     if the node has the far flag and the table has no such entry
     */
    @Override
    public int resolveChildIndex(int parentIdx, ESVONodeUnified node, int octant) {
        if (octant < 0 || octant > 7) {
            throw new IndexOutOfBoundsException("Octant must be in [0, 7], got: " + octant);
        }
        long offset = firstChildOffset(node, farPointers);
        if (offset == Long.MIN_VALUE) {
            throw new IllegalStateException("node " + parentIdx + " has the far flag and far-pointer entry " + node.getChildPtr()
                                            + ", but the table has " + farPointers.length + " entries");
        }
        return (int) (parentIdx + offset + Integer.bitCount(node.getChildMask() & ((1 << octant) - 1)));
    }

    // === SparseVoxelData interface implementation ===

    /**
     * Get the coordinate space used by ESVO.
     *
     * @return {@link CoordinateSpace#UNIT_CUBE} ([0, 1] normalized space)
     */
    @Override
    public CoordinateSpace getCoordinateSpace() {
        return CoordinateSpace.UNIT_CUBE;
    }

    /**
     * Get all nodes as an array.
     *
     * <p>Nodes are returned in sorted index order. This method creates a new array
     * on each call (O(n) time and space); for frequent access, consider caching.
     *
     * <p><b>Null handling:</b> The returned array may contain null entries if
     * sparse indices have gaps (i.e., if a node was removed or never set at an
     * index that appears in the sorted key set). Callers should handle nulls
     * appropriately or use {@link #getNode(int)} for individual lookups.
     *
     * @return array of nodes in index order; may contain null entries for sparse data
     */
    @Override
    public ESVONodeUnified[] nodes() {
        var indices = getNodeIndices();
        var result = new ESVONodeUnified[indices.length];
        for (int i = 0; i < indices.length; i++) {
            result[i] = nodes.get(indices[i]);
        }
        return result;
    }

    /**
     * Pack all nodes into a ByteBuffer for GPU transfer.
     *
     * <p>Uses native byte order for performance.
     *
     * @return ByteBuffer containing packed node data
     */
    @Override
    public ByteBuffer nodesToByteBuffer() {
        var nodeArray = nodes();
        var buffer = ByteBuffer.allocateDirect(nodeArray.length * ESVONodeUnified.SIZE_BYTES)
                               .order(ByteOrder.nativeOrder());
        for (var node : nodeArray) {
            node.writeTo(buffer);
        }
        buffer.flip();
        return buffer;
    }

    /**
     * Get the contours array (empty for basic ESVO data).
     *
     * @return empty array (contours stored separately in ESVO)
     */
    @Override
    public int[] getContours() {
        return new int[0]; // ESVO contours are stored separately
    }

    // === Factory Methods ===

    /**
     * Create ESVOOctreeData from an array of nodes.
     *
     * <p>Useful for testing and constructing octree data programmatically.
     *
     * @param nodes array of nodes in depth-first order (index 0 = root)
     * @return new ESVOOctreeData containing the nodes
     */
    public static ESVOOctreeData fromNodes(ESVONodeUnified[] nodes) {
        var data = new ESVOOctreeData(nodes.length * ESVONodeUnified.SIZE_BYTES);

        for (int i = 0; i < nodes.length; i++) {
            data.setNode(i, nodes[i]);
        }

        data.updateStatistics();
        return data;
    }
}