package com.hellblazer.luciferase.esvo.core;

import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.resource.UnifiedResourceManager;
import com.hellblazer.luciferase.resource.ByteBufferResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import javax.vecmath.Vector3f;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * CPU-based octree builder for ESVO with resource tracking
 * 
 * Manages memory allocations during octree construction:
 * - Triangle voxelization
 * - Parallel subdivision with thread limits
 * - Thread-local batch management
 * - Error metric calculation
 * - Attribute filtering and quantization
 * - Automatic resource cleanup
 */
public class OctreeBuilder implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(OctreeBuilder.class);
    
    private final int maxDepth;
    private final List<VoxelData> voxels;
    private final UnifiedResourceManager resourceManager;
    private final AtomicLong totalMemoryAllocated;
    private final AtomicBoolean closed;
    private final List<ByteBuffer> allocatedBuffers;
    
    public OctreeBuilder(int maxDepth) {
        this.maxDepth = maxDepth;
        this.voxels = new ArrayList<>();
        this.resourceManager = UnifiedResourceManager.getInstance();
        this.totalMemoryAllocated = new AtomicLong(0);
        this.closed = new AtomicBoolean(false);
        this.allocatedBuffers = new ArrayList<>();
        
        log.debug("OctreeBuilder created with maxDepth={}", maxDepth);
    }
    
    /**
     * Add a voxel at the specified position and level
     */
    public void addVoxel(int x, int y, int z, int level, float density) {
        ensureNotClosed();
        
        // Calculate position in [0,1] coordinate space
        int resolution = 1 << level;
        float voxelSize = 1.0f / resolution;

        Vector3f position = new Vector3f(
            (x + 0.5f) * voxelSize,
            (y + 0.5f) * voxelSize,
            (z + 0.5f) * voxelSize
        );
        
        voxels.add(new VoxelData(position, level, density));
        
        // Track memory usage (approximate)
        totalMemoryAllocated.addAndGet(32); // Approximate size of VoxelData
    }
    
    /**
     * Build an ESVO octree from a list of voxel coordinates.
     * Constructs octree structure by adding each voxel and building proper node hierarchy
     * with child masks and indices.
     * 
     * <p>Layout: node 0 is the root; the children of a node take consecutive indices in octant order (slot c is
     * x = bit 0, y = bit 1, z = bit 2), and the groups of children are laid out depth first. A node's child pointer is
     * the offset from the node to its first child, 14 bits, so 0 to 16383. A node whose first child is further than 16383 away
     * takes a far pointer: the pointer holds an index into {@link ESVOOctreeData#getFarPointers()}, 14 bits again, which
     * could address 16384 entries; the builder allows 16383 of them ({@link #MAX_FAR_POINTERS}), one fewer than the field
     * holds, and throws an {@link IllegalStateException} for a tree that needs a 16384th. Measured:
     * a dense 64 x 64 x 64 block at depth 6 (299593 nodes) needs 39 far pointers, and the 56 x 56 x 56 block of the
     * parity test (200897 nodes) needs 26. No tree that needs 16383 has been built; the overflow is tested with a
     * smaller cap (the package-private overload), and a test checks that this method passes {@link #MAX_FAR_POINTERS}.
     *
     * @param voxelList List of voxel positions (integer coordinates)
     * @param depth Maximum octree depth
     * @return ESVOOctreeData containing the constructed octree
     * @throws IllegalStateException when the tree needs more than 16383 far pointers
     */
    public ESVOOctreeData buildFromVoxels(List<Point3i> voxelList, int depth) {
        return buildFromVoxels(voxelList, depth, MAX_FAR_POINTERS);
    }

    /** The most far pointers a tree can have: 16383, one fewer than the 14-bit far index could address (16384). */
    public static final int MAX_FAR_POINTERS = (1 << 14) - 1;

    /** The cap the last build used, so that a test can see what the public method passes. */
    int farPointerCapOfTheLastBuild;

    /**
     * As {@link #buildFromVoxels(List, int)}, with the far-pointer table capped at {@code maxFarPointers} entries,
     * for a test of the overflow message.
     */
    ESVOOctreeData buildFromVoxels(List<Point3i> voxelList, int depth, int maxFarPointers) {
        ensureNotClosed();
        farPointerCapOfTheLastBuild = maxFarPointers;
        
        if (voxelList == null || voxelList.isEmpty()) {
            log.warn("Building octree from empty voxel list");
            return new ESVOOctreeData(1024); // Return minimal structure
        }
        
        log.debug("Building octree from {} voxels at depth {}", voxelList.size(), depth);
        
        // Add all voxels to internal structure
        for (Point3i voxel : voxelList) {
            addVoxel(voxel.x, voxel.y, voxel.z, depth, 1.0f);
        }
        
        // Build octree structure using hierarchical construction
        Map<Long, OctreeNode> nodeMap = new HashMap<>();
        
        // Create leaf nodes for each voxel
        for (VoxelData voxel : voxels) {
            long nodeKey = computeNodeKey(voxel.position, voxel.level);
            nodeMap.putIfAbsent(nodeKey, new OctreeNode(nodeKey, voxel.level, true));
        }
        
        // Build parent nodes bottom-up
        for (int level = depth - 1; level >= 0; level--) {
            // Collect all keys at current child level first to avoid ConcurrentModificationException
            List<Long> childKeys = new ArrayList<>();
            for (Map.Entry<Long, OctreeNode> entry : nodeMap.entrySet()) {
                if (entry.getValue().level == level + 1) {
                    childKeys.add(entry.getKey());
                }
            }
            
            // Then add parent nodes
            for (long childKey : childKeys) {
                long parentKey = getParentKey(childKey);
                nodeMap.putIfAbsent(parentKey, new OctreeNode(parentKey, level, false));
            }
        }
        
        int leafVoxels = 0;
        int internalNodes = 0;
        // Convert to ESVOOctreeData structure
        int estimatedSize = nodeMap.size() * 8; // 8 bytes per node
        ESVOOctreeData octreeData = new ESVOOctreeData(estimatedSize);
        
        // Build ESVO nodes with proper child masks
        Map<Long, Integer> keyToIndex = new HashMap<>();
        
        // First pass: assign indices. The root is node 0. The children of one node must take consecutive indices in
        // octant order, because a reader finds child c of a node at childPtr + the number of children below c
        // (ESVONodeUnified.getChildOffset). They used to follow the iteration order of the HashMap, which interleaves
        // the children of different parents: on a block of 4096 voxels the decoded tree had 2048 of them missing and
        // 1848 that were never added. The groups of children are laid out depth first, each group right after its
        // parent's group is finished with the groups of the siblings before it, so a node sits near its children. A
        // level-by-level layout puts a node a whole level's width from its children, and a tree whose levels are wider
        // than 16383 nodes needs a far pointer for most of them: a 64 x 64 x 64 block of voxels at depth 6 needed
        // more far pointers than the table holds and the builder threw.
        if (!nodeMap.containsKey(ROOT_KEY)) {
            throw new IllegalStateException("the tree has no root: no node has key " + ROOT_KEY + " (level 0, Morton code 0)");
        }
        keyToIndex.put(ROOT_KEY, 0);
        placeChildren(ROOT_KEY, nodeMap, keyToIndex, 1);
        
        // Far pointer support: max value for 14-bit child pointer
        final int MAX_CHILD_PTR = (1 << 14) - 1; // 16383

        // Track far pointers - stores actual relative offsets for nodes that need them
        // Unlike inline far pointer nodes, this array is separate and indexed by childPtr when far=true
        var farPointersList = new ArrayList<Integer>();

        // Second pass: create ESVO nodes with proper child pointers and masks
        for (Map.Entry<Long, OctreeNode> entry : nodeMap.entrySet()) {
            long nodeKey = entry.getKey();
            OctreeNode node = entry.getValue();
            int currentIndex = keyToIndex.get(nodeKey);

            // Calculate child mask and leaf mask
            int childMask = 0;
            int leafMask = 0;
            int firstChildIndex = -1;

            if (!node.isLeaf) {
                // Check which children exist
                for (int childIdx = 0; childIdx < 8; childIdx++) {
                    long childKey = getChildKey(nodeKey, childIdx);
                    if (nodeMap.containsKey(childKey)) {
                        childMask |= (1 << childIdx);

                        // Track first child index for child pointer
                        int childIndex = keyToIndex.get(childKey);
                        if (firstChildIndex == -1) {
                            firstChildIndex = childIndex;
                        }

                        // Check if child is a leaf
                        if (nodeMap.get(childKey).isLeaf) {
                            leafMask |= (1 << childIdx);
                        }
                    }
                }
            } else {
                // Leaf nodes have no children but mark themselves as leaves
                leafMask = 0xFF; // All children would be leaves (leaf node convention)
            }

            // Create ESVO node with relative child pointer
            // Use relative offset from current node (not absolute index)
            int relativeOffset = firstChildIndex != -1 ? (firstChildIndex - currentIndex) : 0;

            // Check if we need a far pointer
            boolean useFarPointer = relativeOffset > MAX_CHILD_PTR || relativeOffset < 0;
            int childPtr;

            if (useFarPointer && firstChildIndex != -1) {
                // Store INDEX into farPointers array (not the offset itself)
                int farIndex = farPointersList.size();

                // Far-pointer table overflow guard (mirrors ESVTBuilder — Luciferase-8putk pattern).
                // The 14-bit childPtr field that holds the far-array index caps the table at
                // MAX_CHILD_PTR entries. Fail loud here rather than silently overflowing the
                // bit-field and producing wrong child indices on the GPU.
                if (farIndex >= maxFarPointers) {
                    throw new IllegalStateException(
                        "ESVO far-pointer table overflow: the tree needs more than " + maxFarPointers + " far pointers, "
                        + "the most the far-pointer table holds. The builder stopped at node " + currentIndex
                        + " (relativeOffset=" + relativeOffset + "). The tree is too wide for the current "
                        + "far-pointer encoding; a wider index or paged layout is required.");
                }

                // Add the actual relative offset to the far pointers array
                farPointersList.add(relativeOffset);

                // childPtr stores the index into farPointers
                childPtr = farIndex;

                log.debug("Using far pointer for node {}: farIndex={}, relativeOffset={}",
                         currentIndex, farIndex, relativeOffset);
            } else {
                childPtr = relativeOffset;
            }

            ESVONodeUnified esvoNode = new ESVONodeUnified(
                (byte) leafMask,
                (byte) childMask,
                useFarPointer,
                childPtr,
                (byte) 0,  // contour mask (not used in basic construction)
                0          // contour ptr (not used in basic construction)
            );

            octreeData.setNode(currentIndex, esvoNode);
            if (!node.isLeaf) {
                internalNodes++;
                leafVoxels += Integer.bitCount(leafMask);
            }
        }

        // Set far pointers array on octree data
        if (!farPointersList.isEmpty()) {
            int[] farPointersArray = farPointersList.stream().mapToInt(Integer::intValue).toArray();
            octreeData.setFarPointers(farPointersArray);
            log.debug("Created {} far pointers", farPointersArray.length);
        }

        // A voxel takes a slot in the node array, because a child's slot counts all its siblings, but it has no children
        // of its own: leafCount is the voxels and internalCount the nodes that have children. The header of a serialized
        // tree carries these. The viewer's ESVO path stops at maxDepth, so a tree that says 0
        // is drawn as one box over its whole region (Luciferase-r8jrw).
        octreeData.setMaxDepth(depth);
        octreeData.setLeafCount(leafVoxels);
        octreeData.setInternalCount(internalNodes);

        log.debug("Built octree with {} nodes from {} voxels",
                 nodeMap.size(), voxelList.size());
        
        return octreeData;
    }
    
    /**
     * Not implemented. It wrote a 12-byte header, the ESVO magic and then the maximum depth where the file format has its
     * version, and no nodes, so a reader took it for a file; it no longer pretends to write one.
     *
     * @throws UnsupportedOperationException always: build the tree with {@link #buildFromVoxels(List, int)} and write it
     *                                       with {@code com.hellblazer.luciferase.esvo.io.ESVOSerializer#serialize}, which
     *                                       writes a version-4 file
     */
    public void serialize(ByteBuffer buffer) {
        ensureNotClosed();
        throw new UnsupportedOperationException("OctreeBuilder.serialize(ByteBuffer) is not implemented: build the tree with "
                                                + "buildFromVoxels and write it with ESVOSerializer.serialize(octree, path), which "
                                                + "writes an ESVO file of version " + 4);
    }
    
    /**
     * Allocate a managed buffer for octree construction
     */
    public ByteBuffer allocateBuffer(int sizeBytes, String debugName) {
        ensureNotClosed();
        
        ByteBuffer buffer = resourceManager.allocateMemory(sizeBytes);
        allocatedBuffers.add(buffer);
        totalMemoryAllocated.addAndGet(sizeBytes);
        
        log.info("OctreeBuilder allocated buffer '{}' of size {} bytes, identity: {}, now tracking {} buffers", 
                debugName, sizeBytes, System.identityHashCode(buffer), allocatedBuffers.size());
        return buffer;
    }
    
    /**
     * Get total memory allocated during octree construction
     */
    public long getTotalMemoryAllocated() {
        return totalMemoryAllocated.get();
    }
    
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            log.debug("Closing OctreeBuilder, releasing {} bytes of memory from {} buffers", 
                     totalMemoryAllocated.get(), allocatedBuffers.size());
            
            // Release all allocated buffers
            int releasedCount = 0;
            for (ByteBuffer buffer : allocatedBuffers) {
                try {
                    log.info("OctreeBuilder releasing buffer {} (index {})", 
                             System.identityHashCode(buffer), releasedCount);
                    resourceManager.releaseMemory(buffer);
                    releasedCount++;
                    log.info("OctreeBuilder successfully released buffer {}, activeCount now: {}", 
                             System.identityHashCode(buffer), resourceManager.getActiveResourceCount());
                } catch (Exception e) {
                    log.error("Error releasing buffer", e);
                }
            }
            allocatedBuffers.clear();
            
            // Clear voxel data
            voxels.clear();
            
            log.info("OctreeBuilder closed, released {} buffers, {} bytes total", 
                    releasedCount, totalMemoryAllocated.getAndSet(0));
        }
    }
    
    private void ensureNotClosed() {
        if (closed.get()) {
            throw new IllegalStateException("OctreeBuilder has been closed");
        }
    }
    
    /**
     * Compute a unique key for a node based on its position and level.
     * Uses Morton encoding for spatial hashing.
     */
    private long computeNodeKey(Vector3f position, int level) {
        // Position is already in [0,1] coordinate space
        float x = position.x;
        float y = position.y;
        float z = position.z;
        
        // Convert to integer coordinates at this level
        int resolution = 1 << level;
        int ix = Math.min((int) (x * resolution), resolution - 1);
        int iy = Math.min((int) (y * resolution), resolution - 1);
        int iz = Math.min((int) (z * resolution), resolution - 1);
        
        // Encode: level in upper bits, Morton code in lower bits
        long morton = encodeMorton(ix, iy, iz);
        return ((long) level << 48) | morton;
    }
    
    /**
     * Encode three integers into a Morton code (Z-order curve).
     */
    private long encodeMorton(int x, int y, int z) {
        long result = 0;
        for (int i = 0; i < 16; i++) {
            result |= ((x & (1L << i)) << (2 * i)) |
                      ((y & (1L << i)) << (2 * i + 1)) |
                      ((z & (1L << i)) << (2 * i + 2));
        }
        return result;
    }
    
    /**
     * Get the parent key for a given node key.
     */
    private long getParentKey(long nodeKey) {
        int level = (int) (nodeKey >> 48);
        if (level == 0) {
            return nodeKey; // Root has no parent
        }
        
        long morton = nodeKey & 0xFFFFFFFFFFFFL;
        long parentMorton = morton >> 3; // Shift right by 3 bits (divide by 8)
        return ((long) (level - 1) << 48) | parentMorton;
    }
    
    /** The key of the root: level 0, Morton code 0. */
    private static final long ROOT_KEY = 0L;

    /**
     * Give the children of {@code nodeKey} the next consecutive indices in octant order, then lay out the children of
     * each of them in the same way, depth first.
     *
     * @return the next free index
     */
    private int placeChildren(long nodeKey, Map<Long, OctreeNode> nodeMap, Map<Long, Integer> keyToIndex, int next) {
        if (nodeMap.get(nodeKey).isLeaf) {
            return next;
        }
        var group = new long[8];
        int count = 0;
        for (int childIdx = 0; childIdx < 8; childIdx++) {
            long childKey = getChildKey(nodeKey, childIdx);
            if (nodeMap.containsKey(childKey)) {
                group[count++] = childKey;
                keyToIndex.put(childKey, next++);
            }
        }
        for (int i = 0; i < count; i++) {
            next = placeChildren(group[i], nodeMap, keyToIndex, next);
        }
        return next;
    }

    /**
     * Get the child key for a given node and child index.
     */
    private long getChildKey(long nodeKey, int childIdx) {
        int level = (int) (nodeKey >> 48);
        long morton = nodeKey & 0xFFFFFFFFFFFFL;
        long childMorton = (morton << 3) | childIdx; // Shift left by 3 bits, add child index
        return ((long) (level + 1) << 48) | childMorton;
    }
    
    /**
     * Internal voxel data structure
     */
    private static class VoxelData {
        final Vector3f position;
        final int level;
        final float density;
        
        VoxelData(Vector3f position, int level, float density) {
            this.position = position;
            this.level = level;
            this.density = density;
        }
    }
    
    /**
     * Internal octree node used during construction
     */
    private static class OctreeNode {
        final long key;
        final int level;
        final boolean isLeaf;

        OctreeNode(long key, int level, boolean isLeaf) {
            this.key = key;
            this.level = level;
            this.isLeaf = isLeaf;
        }
    }
}