package com.hellblazer.luciferase.esvo.core;

import java.util.Objects;

/**
 * CPU ESVO ray traversal over {@link ESVONodeUnified} nodes, the layout {@link OctreeBuilder}, the serializer and the
 * {@code raycast.comp} shader use: bits 0-7 of a descriptor are the leaf mask (a set bit means the child is a leaf voxel),
 * bits 8-15 the child mask (which children exist), bit 16 the far flag, bits 17-30 the child pointer and bit 31 the
 * valid flag, which the traversal does not read. The pointer is a node offset from the parent; with the far flag set it
 * is an index into the far-pointer table and the table holds the offset. The child in slot c is at
 * {@code parent + offset + } the number of children that exist below c ({@link ESVONodeUnified#getChildIndex}).
 *
 * <p>The algorithm is the traversal of Laine and Karras' {@code Raycast.inl}, adapted: the octree is [0,1] where the
 * reference's is [1,2], so the POP bit tricks run on {@code position + 1}; the leaf mask has the opposite polarity to
 * the reference's non-leaf mask (a set bit ends the descent instead of continuing it); and the child index counts
 * every existing child, where the reference packs only the non-leaf ones. It is not a line-for-line port. The render
 * test {@code ESVTGPUIntegrationTest.testEsvoShaderLitPixelsMatchTheCpuHits} checks it against analytic ray-box tests.
 */
public class ESVOTraversal {

    // Constants from reference
    private static final int CAST_STACK_DEPTH = 23;
    private static final int MAX_RAYCAST_ITERATIONS = 10000;
    private static final float EPSILON = (float)Math.pow(2, -CAST_STACK_DEPTH);

    /**
     * The nodes of a tree and its far-pointer table, as the reader takes them.
     *
     * @param nodes the nodes in index order, none null
     * @param farPointers the far-pointer table, empty when no node has the far flag
     */
    public record Tree(ESVONodeUnified[] nodes, int[] farPointers) {
        public Tree {
            Objects.requireNonNull(nodes, "nodes");
            farPointers = farPointers == null ? new int[0] : farPointers;
        }

        /**
         * The tree held by {@code data}; an empty tree when it holds no node.
         *
         * @throws IllegalArgumentException when the node indices are not 0 to n-1, since child offsets count positions
         */
        public static Tree of(ESVOOctreeData data) {
            var indices = data.getNodeIndices();
            for (int i = 0; i < indices.length; i++) {
                if (indices[i] != i) {
                    throw new IllegalArgumentException("the node indices must be 0 to " + (indices.length - 1) + " but index "
                                                       + i + " is " + indices[i]);
                }
            }
            return new Tree(data.nodes(), data.getFarPointers());
        }

        /**
         * The index of the child in {@code slot} of the node {@code parent}, as {@code OctreeBuilder} lays it out; -1
         * when the node has no child there, the far-pointer entry is missing, or the index is not a node of the tree.
         */
        public int childOf(int parent, int slot) {
            if (parent < 0 || parent >= nodes.length || slot < 0 || slot > 7 || !nodes[parent].hasChild(slot)) {
                return -1;
            }
            var node = nodes[parent];
            if (node.isFar() && (farPointers == null || node.getChildPtr() >= farPointers.length)) {
                return -1;
            }
            int child = node.getChildIndex(slot, parent, node.isFar() ? farPointers : null);
            return child > parent && child < nodes.length ? child : -1;
        }
    }

    /** Cast a ray through {@code tree}, whose root is node 0. */
    public static ESVOResult castRay(ESVORay ray, Tree tree) {
        return castRay(ray, tree.nodes(), tree.farPointers(), 0);
    }

    /**
     * Cast a ray through the octree, in [0,1] space. The ray is traversed over the span t in [0,1], so its direction
     * is the extent of the span: the ray covers {@code origin + t * direction}.
     *
     * @param ray The ray to cast (will be modified for epsilon handling)
     * @param nodes The octree nodes array
     * @param farPointers The far-pointer table; may be null when no node has the far flag
     * @param rootNodeIdx Index of the root node (usually 0)
     * @return The traversal result; a miss when the nodes are empty
     * @throws IllegalStateException when a node with the far flag names an entry the table does not have, or a child
     *         or the root is not a node of the array (the message names the node and the slot)
     */
    public static ESVOResult castRay(ESVORay ray, ESVONodeUnified[] nodes, int[] farPointers, int rootNodeIdx) {
        ESVOResult result = new ESVOResult();
        if (nodes.length == 0) {
            return result;
        }
        ESVOStack stack = new ESVOStack();

        float rayOrigSize = ray.originSize;
        int iter = 0;

        // Get rid of small ray direction components to avoid division by zero
        ray.prepareForTraversal();


        // Precompute the coefficients of tx(x), ty(y), and tz(z)
        // The octree is assumed to reside at coordinates [0, 1]
        float txCoef = 1.0f / -Math.abs(ray.directionX);
        float tyCoef = 1.0f / -Math.abs(ray.directionY);
        float tzCoef = 1.0f / -Math.abs(ray.directionZ);

        float txBias = txCoef * ray.originX;
        float tyBias = tyCoef * ray.originY;
        float tzBias = tzCoef * ray.originZ;

        // Select octant mask to mirror the coordinate system so
        // that ray direction is negative along each axis
        // For [0,1] space: mirror around center 0.5, so constant = 2*0.5 = 1.0
        int octantMask = 7;
        if (ray.directionX > 0.0f) {
            octantMask ^= 1;
            txBias = 1.0f * txCoef - txBias;
        }
        if (ray.directionY > 0.0f) {
            octantMask ^= 2;
            tyBias = 1.0f * tyCoef - tyBias;
        }
        if (ray.directionZ > 0.0f) {
            octantMask ^= 4;
            tzBias = 1.0f * tzCoef - tzBias;
        }


        // Initialize the active span of t-values
        // For [0,1] space: max bound is 1.0, so use 1.0 * coef instead of 2.0 * coef
        float tMin = Math.max(Math.max(1.0f * txCoef - txBias, 1.0f * tyCoef - tyBias),
                             1.0f * tzCoef - tzBias);
        float tMax = Math.min(Math.min(0.0f * txCoef - txBias, 0.0f * tyCoef - tyBias),
                             0.0f * tzCoef - tzBias);
        float h = tMax;
        tMin = Math.max(tMin, 0.0f);
        tMax = Math.min(tMax, 1.0f);

        // Initialize the current voxel to the first child of the root
        // For [0,1] space: start at origin (0,0,0) instead of (1,1,1)
        int parentIdx = rootNodeIdx;
        ESVONodeUnified childDescriptor = null;  // Invalid until fetched
        int idx = 0;
        float posX = 0.0f, posY = 0.0f, posZ = 0.0f;
        int scale = CAST_STACK_DEPTH - 1;
        float scaleExp2 = 0.5f;  // exp2f(scale - s_max)

        // For [0,1] space: center is 0.5 instead of 1.5
        if (0.5f * txCoef - txBias > tMin) {
            idx ^= 1;
            posX = 0.5f;
        }
        if (0.5f * tyCoef - tyBias > tMin) {
            idx ^= 2;
            posY = 0.5f;
        }
        if (0.5f * tzCoef - tzBias > tMin) {
            idx ^= 4;
            posZ = 0.5f;
        }
        
        
        // Traverse voxels along the ray as long as the current voxel
        // stays within the octree
        while (scale < CAST_STACK_DEPTH) {
            iter++;
            if (iter > MAX_RAYCAST_ITERATIONS) {
                break;
            }
            
            // Fetch child descriptor unless it is already valid
            if (childDescriptor == null) {
                if (parentIdx < 0 || parentIdx >= nodes.length) {
                    throw new IllegalStateException("node index out of bounds: " + parentIdx + " (nodes.length "
                                                    + nodes.length + ")");
                }
                childDescriptor = nodes[parentIdx];
            }
            
            // Determine maximum t-value of the cube by evaluating
            // tx(), ty(), and tz() at its corner
            float txCorner = posX * txCoef - txBias;
            float tyCorner = posY * tyCoef - tyBias;
            float tzCorner = posZ * tzCoef - tzBias;
            float tcMax = Math.min(Math.min(txCorner, tyCorner), tzCorner);
            
            // Process voxel if the corresponding child exists
            // and the active t-span is non-empty
            int childShift = idx ^ octantMask;  // Permute child slots based on mirroring
            
            // Shift the whole descriptor so that this slot's child-mask bit lands at bit 15 and its leaf-mask bit at bit 7
            int rawDescriptor = childDescriptor.getChildDescriptor();
            int childMasks = rawDescriptor << childShift;
            boolean childExists = (childMasks & 0x8000) != 0;
            if (childExists && tMin <= tMax) {
                // Bit 7 of the shifted descriptor is the leaf-mask bit of this slot: a set bit is a leaf voxel
                boolean isLeaf = (childMasks & 0x0080) != 0;
                
                // Terminate if the voxel is small enough (LOD check)
                if (tcMax * ray.directionSize + rayOrigSize >= scaleExp2) {
                    result.hit = true;
                    result.t = tMin;
                    result.x = ray.originX + tMin * ray.directionX;
                    result.y = ray.originY + tMin * ray.directionY;
                    result.z = ray.originZ + tMin * ray.directionZ;
                    result.nodeIndex = parentIdx;
                    result.childIndex = idx ^ octantMask ^ 7;
                    result.stackPtr = scale;
                    result.iterations = iter;
                    break;  // Hit at t_min
                }
                
                // INTERSECT
                float tvMax = Math.min(tMax, tcMax);
                float half = scaleExp2 * 0.5f;
                float txCenter = half * txCoef + txCorner;
                float tyCenter = half * tyCoef + tyCorner;
                float tzCenter = half * tzCoef + tzCorner;
                
                // The voxel exists and the ray is inside it: a leaf voxel is the hit (Raycast.inl: "Terminate if the
                // voxel is a leaf"). Without this branch a leaf voxel was stepped over and the reader hit nothing
                // but by the size test above.
                if (isLeaf && tMin <= tvMax) {
                    result.hit = true;
                    result.t = tMin;
                    result.x = ray.originX + tMin * ray.directionX;
                    result.y = ray.originY + tMin * ray.directionY;
                    result.z = ray.originZ + tMin * ray.directionZ;
                    result.nodeIndex = parentIdx;
                    result.childIndex = idx ^ octantMask ^ 7;
                    result.stackPtr = scale;
                    result.iterations = iter;
                    break;
                }

                // The child exists and is not a leaf: descend
                if (tMin <= tvMax) {
                    // PUSH - Write current parent to the stack
                    if (tcMax < h) {
                        stack.write(scale, parentIdx, tMax);
                    }
                    h = tcMax;
                    
                    // The child node: parent + offset + the number of children that exist below this slot
                    int slot = childShift ^ 7;
                    int childNodeIdx = childDescriptor.getChildIndex(slot, parentIdx, resolvedFarPointers(childDescriptor, farPointers));
                    if (childNodeIdx <= parentIdx || childNodeIdx >= nodes.length) {
                        // A child comes after its parent; one that does not would loop, and one past the array is no node
                        throw new IllegalStateException("child index out of bounds: " + childNodeIdx + " (node " + parentIdx
                                                        + ", slot " + slot + ", nodes.length " + nodes.length + ")");
                    }
                    
                    parentIdx = childNodeIdx;
                    
                    // Select child voxel that the ray enters first
                    idx = 0;
                    scale--;
                    scaleExp2 = half;
                    
                    if (txCenter > tMin) {
                        idx ^= 1;
                        posX += scaleExp2;
                    }
                    if (tyCenter > tMin) {
                        idx ^= 2;
                        posY += scaleExp2;
                    }
                    if (tzCenter > tMin) {
                        idx ^= 4;
                        posZ += scaleExp2;
                    }
                    
                    // Update active t-span and invalidate cached child descriptor
                    tMax = tvMax;
                    childDescriptor = null;
                    continue;
                }
            }
            
            // ADVANCE - Step along the ray
            int stepMask = 0;
            if (txCorner <= tcMax) {
                stepMask ^= 1;
                posX -= scaleExp2;
            }
            if (tyCorner <= tcMax) {
                stepMask ^= 2;
                posY -= scaleExp2;
            }
            if (tzCorner <= tcMax) {
                stepMask ^= 4;
                posZ -= scaleExp2;
            }
            
            // Update active t-span and flip bits of the child slot index
            tMin = tcMax;
            idx ^= stepMask;
            
            // Proceed with pop if the bit flips disagree with the ray direction
            if ((idx & stepMask) != 0) {
                // POP - Find the highest differing bit between the two positions. These bit tricks are the CUDA
                // reference's, written for an octree at [1,2), where the mantissa of a position is its fraction of
                // the octree and a step out of the octree flips the exponent. This port keeps the octree at [0,1],
                // where the exponent of a position changes with its value and a negative position has the sign bit
                // set, so they ran on the wrong level for every pop. They run on position + 1.0, the reference's frame.
                int differingBits = 0;
                if ((stepMask & 1) != 0) {
                    differingBits |= Float.floatToIntBits(posX + 1.0f) ^ Float.floatToIntBits(posX + 1.0f + scaleExp2);
                }
                if ((stepMask & 2) != 0) {
                    differingBits |= Float.floatToIntBits(posY + 1.0f) ^ Float.floatToIntBits(posY + 1.0f + scaleExp2);
                }
                if ((stepMask & 4) != 0) {
                    differingBits |= Float.floatToIntBits(posZ + 1.0f) ^ Float.floatToIntBits(posZ + 1.0f + scaleExp2);
                }
                
                // Position of the highest bit
                scale = (Float.floatToIntBits((float)differingBits) >> 23) - 127;
                scaleExp2 = Float.intBitsToFloat((scale - CAST_STACK_DEPTH + 127) << 23);
                
                // Restore parent voxel from the stack
                parentIdx = stack.readNode(scale);
                tMax = stack.readTmax(scale);
                
                // Round cube position and extract child slot index
                int shx = Float.floatToIntBits(posX + 1.0f) >> scale;
                int shy = Float.floatToIntBits(posY + 1.0f) >> scale;
                int shz = Float.floatToIntBits(posZ + 1.0f) >> scale;
                posX = Float.intBitsToFloat(shx << scale) - 1.0f;
                posY = Float.intBitsToFloat(shy << scale) - 1.0f;
                posZ = Float.intBitsToFloat(shz << scale) - 1.0f;
                idx = (shx & 1) | ((shy & 1) << 1) | ((shz & 1) << 2);
                
                // Prevent same parent from being stored again and invalidate cached child descriptor
                h = 0.0f;
                childDescriptor = null;
            }
        }
        
        // Indicate miss if we are outside the octree
        if (scale >= CAST_STACK_DEPTH || iter > MAX_RAYCAST_ITERATIONS) {
            result.t = 2.0f;
            result.hit = false;
        }
        
        // Undo mirroring of the coordinate system (for [0,1] space: 1.0 - scaleExp2 - x)
        if ((octantMask & 1) == 0) {
            posX = 1.0f - scaleExp2 - posX;
        }
        if ((octantMask & 2) == 0) {
            posY = 1.0f - scaleExp2 - posY;
        }
        if ((octantMask & 4) == 0) {
            posZ = 1.0f - scaleExp2 - posZ;
        }
        
        if (result.hit) {
            // The normal of the face of the voxel that the hit point is nearest to, as raycast.comp writes it: from the
            // hit point itself. The clamp below moves a point by EPSILON, which turns a tie between two faces into a
            // different winner than the shader's.
            float cx = result.x - (posX + scaleExp2 * 0.5f);
            float cy = result.y - (posY + scaleExp2 * 0.5f);
            float cz = result.z - (posZ + scaleExp2 * 0.5f);
            float ax = Math.abs(cx), ay = Math.abs(cy), az = Math.abs(cz);
            if (ax > ay && ax > az) {
                result.nx = cx < 0.0f ? -1.0f : 1.0f;
            } else if (ay > az) {
                result.ny = cy < 0.0f ? -1.0f : 1.0f;
            } else {
                result.nz = cz < 0.0f ? -1.0f : 1.0f;
            }

            // Clamp hit position to voxel bounds
            result.x = Math.min(Math.max(result.x, posX + EPSILON), posX + scaleExp2 - EPSILON);
            result.y = Math.min(Math.max(result.y, posY + EPSILON), posY + scaleExp2 - EPSILON);
            result.z = Math.min(Math.max(result.z, posZ + EPSILON), posZ + scaleExp2 - EPSILON);
        }
        
        result.iterations = iter;
        return result;
    }
    
    /**
     * The far-pointer table to read child offsets with: the table when the node has the far flag, else null (the
     * table is not read). Fails when the flag is set and the table has no such entry, since the offset would be read
     * as an index.
     */
    private static int[] resolvedFarPointers(ESVONodeUnified node, int[] farPointers) {
        if (!node.isFar()) {
            return null;
        }
        if (farPointers == null || node.getChildPtr() >= farPointers.length) {
            throw new IllegalStateException("a node with the far flag names far-pointer entry " + node.getChildPtr()
                                            + " and the table has " + (farPointers == null ? 0 : farPointers.length));
        }
        return farPointers;
    }

    /**
     * Cast multiple rays (batch processing)
     */
    public static ESVOResult[] castRays(ESVORay[] rays, Tree tree) {
        ESVOResult[] results = new ESVOResult[rays.length];
        for (int i = 0; i < rays.length; i++) {
            results[i] = castRay(rays[i], tree);
        }
        return results;
    }
}
