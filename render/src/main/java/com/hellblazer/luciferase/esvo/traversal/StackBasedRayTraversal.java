/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * 
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 * 
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 * 
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.esvo.traversal;

import javax.vecmath.Vector3f;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.esvo.core.CoordinateSpace;
import com.hellblazer.luciferase.esvo.core.ESVONodeUnified;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;

/**
 * Phase 2: Stack-Based Deep Traversal Implementation
 *
 * Implements the ESVO algorithm for deep octree traversal with 23-level support.
 * This includes the 3 critical GLSL shader bug fixes identified from C++ analysis:
 * 1. Single stack read only (no double reads)
 * 2. Proper coordinate space using unified [0,1] space
 * 3. Conditional iteration limit
 *
 * Performance target: >60 FPS for 5-level octrees
 */
public class StackBasedRayTraversal {
    
    // CRITICAL: Must be 23 for proper ESVO support
    public static final int CAST_STACK_DEPTH = 23;
    
    // Maximum iterations (must match C++ MAX_RAYCAST_ITERATIONS)
    public static final int MAX_RAYCAST_ITERATIONS = 10000;
    
    
    /**
     * Result of deep stack-based traversal
     */
    public static class DeepTraversalResult {
        public final boolean hit;
        public final float distance;
        public final Vector3f hitPoint;
        public final Vector3f normal;
        /**
         * The index of the node that stopped the ray: a voxel when the ray met one, but an interior node when the ray's
         * footprint is wider than the node (a wide ray stops at the first node it cannot resolve, as the reader does,
         * and the node has children). -1 on a miss.
         */
        public final int leafNode;
        public final int traversalDepth;
        public final int iterations;
        
        public DeepTraversalResult(boolean hit, float distance, Vector3f hitPoint, 
                                 Vector3f normal, int leafNode, int traversalDepth, int iterations) {
            this.hit = hit;
            this.distance = distance;
            this.hitPoint = hitPoint != null ? new Vector3f(hitPoint) : null;
            this.normal = normal != null ? new Vector3f(normal) : null;
            this.leafNode = leafNode;
            this.traversalDepth = traversalDepth;
            this.iterations = iterations;
        }
    }
    
    /**
     * Multi-level octree for deep traversal testing
     */
    public static class MultiLevelOctree {
        private final ESVONodeUnified[] nodes;
        private final int maxDepth;
        private final Vector3f center;
        private final float size;
        /** The tree of the builder's data, read by {@link ESVOTraversal}; null for the synthetic octree of {@link #MultiLevelOctree(int)}. */
        private final ESVOTraversal.Tree tree;
        
        /**
         * A synthetic octree for tests that need nodes but no scene (the clock test of
         * {@code measureDeepTraversalPerformance}): its nodes sit at {@code 8 * node + 1 + rank} with a made-up mask
         * pattern, which no builder writes, and it is traversed by the old model of {@link #traverse}. Nothing reads a
         * built tree through it; {@link #MultiLevelOctree(ESVOOctreeData, int)} is the octree of data.
         */
        public MultiLevelOctree(int maxDepth) {
            this.tree = null;
            this.maxDepth = maxDepth;
            this.center = new Vector3f(0.5f, 0.5f, 0.5f); // Center of [0,1] space
            this.size = 1.0f; // Size of [0,1] space
            
            // Calculate total nodes needed for complete octree
            var totalNodes = calculateNodeCount(maxDepth);
            this.nodes = new ESVONodeUnified[totalNodes];
            
            // Initialize octree structure
            initializeOctree();
        }
        
        /**
         * Create octree from ESVOOctreeData.
         * Used for visualization and traversal of user-built octrees.
         * 
         * @param octreeData ESVO octree data from builder
         * @param maxDepth Maximum depth of the octree
         */
        public MultiLevelOctree(ESVOOctreeData octreeData, int maxDepth) {
            this.maxDepth = maxDepth;
            this.tree = treeOf(octreeData);
            this.center = new Vector3f(0.5f, 0.5f, 0.5f); // Center of [0,1] space
            this.size = 1.0f;
            this.nodes = tree.nodes().length == 0 ? new ESVONodeUnified[] { new ESVONodeUnified((byte) 0, (byte) 0, false, 0, (byte) 0, 0) }
                                                  : tree.nodes();
        }

        /**
         * The tree of {@code data} as {@link ESVOTraversal} reads it (child pointers, far-pointer table, leaf and
         * child masks as {@code OctreeBuilder} writes them), or an empty tree when it holds no node.
         *
         * @throws IllegalArgumentException when the node indices have gaps: the child offsets count positions, so they
         *                                  mean nothing over a gap (Luciferase-r8jrw)
         */
        private static ESVOTraversal.Tree treeOf(ESVOOctreeData data) {
            if (data == null) {
                throw new IllegalArgumentException("octreeData cannot be null");
            }
            if (data.getNodeCount() == 0) {
                return new ESVOTraversal.Tree(new ESVONodeUnified[0], new int[0]);
            }
            return ESVOTraversal.Tree.of(data);
        }

        private int calculateNodeCount(int depth) {
            // Limit node count to prevent memory issues
            // For testing, only allocate first few levels
            var maxTestDepth = Math.min(depth, 10); // Cap at 10 levels for testing
            var count = 0;
            var nodesAtLevel = 1;
            for (var i = 0; i <= maxTestDepth; i++) {
                count += nodesAtLevel;
                nodesAtLevel *= 8;
            }
            return Math.min(count, 1000000); // Cap at 1M nodes for safety
        }
        
        private void initializeOctree() {
            // Create root node with all children valid for testing
            nodes[0] = new ESVONodeUnified((byte)0xFF, (byte)0xFF, false, 0, (byte)0, 0);
            
            // For testing, create a simple pattern where:
            // - Even levels have all children valid
            // - Odd levels have checkerboard pattern
            // - Leaves at maxDepth
            initializeNode(0, 0, center, size);
        }
        
        private void initializeNode(int nodeIndex, int depth, Vector3f nodeCenter, float nodeSize) {
            if (nodeIndex >= nodes.length) {
                return; // Safety check - don't exceed array bounds
            }
            
            if (depth >= maxDepth || depth >= 10) { // Also limit to 10 actual levels
                // Leaf node - no children
                nodes[nodeIndex] = new ESVONodeUnified((byte)0, (byte)0, false, 0, (byte)0, 0);
                return;
            }
            
            // Internal node - determine which children to create
            var validMask = calculateValidMask(depth, nodeCenter);
            var leafMask = 0; // All valid children are non-leaf for internal nodes
            
            nodes[nodeIndex] = new ESVONodeUnified((byte)leafMask, (byte)validMask, false, 
                                             getFirstChildIndex(nodeIndex), (byte)0, 0);
            
            // Create children only if there's space
            var childSize = nodeSize * 0.5f;
            var childIndex = getFirstChildIndex(nodeIndex);
            
            for (var i = 0; i < 8; i++) {
                if ((validMask & (1 << i)) != 0) {
                    if (childIndex >= nodes.length) {
                        break; // Don't exceed array bounds
                    }
                    var childCenter = calculateChildCenter(nodeCenter, childSize, i);
                    initializeNode(childIndex, depth + 1, childCenter, childSize);
                    childIndex++;
                }
            }
        }
        
        private int calculateValidMask(int depth, Vector3f nodeCenter) {
            // Create interesting patterns for testing
            if (depth % 2 == 0) {
                return 0xFF; // All children valid
            } else {
                // Checkerboard pattern based on position
                var x = (int) (nodeCenter.x * 4) % 2;
                var y = (int) (nodeCenter.y * 4) % 2;
                var z = (int) (nodeCenter.z * 4) % 2;
                return ((x + y + z) % 2 == 0) ? 0xAA : 0x55; // Alternating pattern
            }
        }
        
        private Vector3f calculateChildCenter(Vector3f parentCenter, float childSize, int childIndex) {
            var offset = childSize * 0.5f;
            var center = new Vector3f(parentCenter);
            
            // Child index to offset mapping
            if ((childIndex & 1) != 0) center.x += offset; else center.x -= offset;
            if ((childIndex & 2) != 0) center.y += offset; else center.y -= offset;
            if ((childIndex & 4) != 0) center.z += offset; else center.z -= offset;
            
            return center;
        }
        
        private int getFirstChildIndex(int parentIndex) {
            // Use relative offset that fits in 14-bit limit (0-16383)
            // For testing, use a simple sequential allocation that respects the limit
            var baseOffset = Math.min(parentIndex + 1, 16383); // Stay within 14-bit limit
            return Math.min(baseOffset, 16383);
        }
        
        public ESVONodeUnified getNode(int index) {
            return (index >= 0 && index < nodes.length) ? nodes[index] : null;
        }
        
        public int getMaxDepth() { return maxDepth; }
        public Vector3f getCenter() { return new Vector3f(center); }
        public float getSize() { return size; }
    }
    
    /**
     * Traversal stack entry
     */
    private static class StackEntry {
        public int nodeIndex;
        public float tMax;
        
        public StackEntry() {}
        
        public void set(int nodeIndex, float tMax) {
            this.nodeIndex = nodeIndex;
            this.tMax = tMax;
        }
    }
    
    /**
     * Perform deep stack-based octree traversal
     * Implements the 3 critical GLSL shader bug fixes
     */
    public static DeepTraversalResult traverse(EnhancedRay ray, MultiLevelOctree octree) {
        if (octree.tree != null) {
            return traverseTree(ray, octree.tree);
        }
        // Calculate intersection with octree bounds [0,1]
        var intersection = CoordinateSpace.calculateOctreeIntersection(ray.origin, ray.direction);
        if (intersection == null) {
            return new DeepTraversalResult(false, 0, null, null, -1, 0, 0);
        }
        
        var tEnter = intersection[0];
        var tExit = intersection[1];
        
        if (tEnter >= tExit || tExit <= 0) {
            return new DeepTraversalResult(false, 0, null, null, -1, 0, 0);
        }
        
        // Apply octant mirroring for traversal optimization
        var octantMask = CoordinateSpace.calculateOctantMask(ray.direction);
        var mirroredOrigin = CoordinateSpace.applyOctantMirroringToOrigin(ray.origin, octantMask);
        var mirroredDirection = CoordinateSpace.applyOctantMirroring(ray.direction, octantMask);
        var mirroredRay = new EnhancedRay(mirroredOrigin, ray.originSize, mirroredDirection, ray.directionSize);
        
        // Initialize traversal state
        var stack = new StackEntry[CAST_STACK_DEPTH];
        for (var i = 0; i < CAST_STACK_DEPTH; i++) {
            stack[i] = new StackEntry();
        }
        
        var stackPtr = 0;
        var currentNode = 0;
        var t = Math.max(tEnter, 0.001f); // Avoid starting exactly on surface
        var tMax = tExit;
        var iterations = 0;
        var maxDepth = 0;
        
        // Main traversal loop with critical bug fixes
        while (stackPtr < CAST_STACK_DEPTH && 
               (MAX_RAYCAST_ITERATIONS == 0 || iterations < MAX_RAYCAST_ITERATIONS)) {
            
            // Critical Bug Fix #3: Conditional iteration limit
            if (MAX_RAYCAST_ITERATIONS > 0) iterations++;
            
            var node = octree.getNode(currentNode);
            if (node == null) break;
            
            // Track maximum depth reached
            maxDepth = Math.max(maxDepth, stackPtr);
            
            // Calculate current position
            var currentPos = mirroredRay.pointAt(t);
            
            // Check if we've reached a leaf or empty node
            if (node.getChildMask() == 0 || node.getLeafMask() == 0xFF) {
                // Hit a leaf or empty node
                var hitPoint = ray.pointAt(t);
                var normal = calculateSurfaceNormal(hitPoint, octree.getCenter());
                return new DeepTraversalResult(true, t, hitPoint, normal, currentNode, maxDepth, iterations);
            }
            
            // Determine which child octant to enter
            var childOctant = calculateChildOctant(currentPos, octree.getCenter(), stackPtr);
            childOctant ^= octantMask; // Apply octant mirroring
            
            // Check if child is valid
            if (!node.hasChild(childOctant)) {
                // Child doesn't exist, pop from stack
                if (stackPtr == 0) break; // No more nodes to pop
                
                // Critical Bug Fix #1: Single stack read only
                stackPtr--;
                var stackEntry = stack[stackPtr];
                currentNode = stackEntry.nodeIndex;
                tMax = stackEntry.tMax;
                t = tMax + 0.001f; // Advance past current cell
                continue;
            }
            
            // Calculate child bounds for t-value computation
            var childBounds = calculateChildBounds(octree.getCenter(), octree.getSize(), 
                                                 stackPtr, childOctant);
            var childTMax = calculateChildTMax(mirroredRay, childBounds);
            
            // Push current state if we need to return to this level
            if (childTMax < tMax && stackPtr < CAST_STACK_DEPTH - 1) {
                stack[stackPtr].set(currentNode, tMax);
                stackPtr++;
            }
            
            // Move to child node
            currentNode = calculateChildIndex(currentNode, childOctant, node.getChildMask());
            tMax = childTMax;
            t += 0.001f; // Small step to avoid numerical issues
        }
        
        // No intersection found
        return new DeepTraversalResult(false, 0, null, null, -1, maxDepth, iterations);
    }
    
    /**
     * Traverse a tree the builder wrote, with the reader that follows its layout: the child pointer of each node, the
     * far-pointer table, the leaf mask that marks a voxel and the child mask that marks a child (Luciferase-r8jrw). The
     * ray is cast over a span that reaches past the far side of the unit cube from wherever it starts; the distance in
     * the result is in the units of the ray's direction, which {@link EnhancedRay} normalizes.
     */
    private static DeepTraversalResult traverseTree(EnhancedRay ray, ESVOTraversal.Tree tree) {
        // The unit cube is at most sqrt(3) across, so |origin| + 2 reaches past it from any start
        float span = ray.origin.length() + 2.0f;
        // The reader counts the footprint of a ray per unit of its t, which is {@code span} units of distance
        var esvoRay = new ESVORay(ray.origin.x, ray.origin.y, ray.origin.z,
                                  ray.direction.x * span, ray.direction.y * span, ray.direction.z * span,
                                  ray.originSize, ray.directionSize * span);
        var result = ESVOTraversal.castRay(esvoRay, tree);
        if (!result.hit) {
            return new DeepTraversalResult(false, 0, null, null, -1, 0, result.iterations);
        }
        // The reader names the parent and the slot; the node that stopped the ray is the child of the parent in the slot.
        // The parent is at level (CAST_STACK_DEPTH - 1 - scale), the child one below, the root's children being level 1.
        int node = tree.childOf(result.nodeIndex, result.childIndex);
        int level = CAST_STACK_DEPTH - result.stackPtr;
        return new DeepTraversalResult(true, result.t * span, new Vector3f(result.x, result.y, result.z),
                                       new Vector3f(result.nx, result.ny, result.nz), node, level, result.iterations);
    }
    
    /**
     * Calculate which child octant a point belongs to
     */
    private static int calculateChildOctant(Vector3f point, Vector3f center, int depth) {
        var octant = 0;
        var scale = 1.0f / (1 << depth); // Scale for current depth
        var scaledCenter = new Vector3f(center);
        
        if (point.x > scaledCenter.x) octant |= 1;
        if (point.y > scaledCenter.y) octant |= 2;
        if (point.z > scaledCenter.z) octant |= 4;
        
        return octant;
    }
    
    /**
     * Calculate bounds for a child octant
     */
    private static Vector3f[] calculateChildBounds(Vector3f center, float size, int depth, int octant) {
        var childSize = size / (1 << (depth + 1));
        var offset = childSize * 0.5f;
        
        var childCenter = new Vector3f(center);
        if ((octant & 1) != 0) childCenter.x += offset; else childCenter.x -= offset;
        if ((octant & 2) != 0) childCenter.y += offset; else childCenter.y -= offset;
        if ((octant & 4) != 0) childCenter.z += offset; else childCenter.z -= offset;
        
        var min = new Vector3f(childCenter);
        min.sub(new Vector3f(offset, offset, offset));
        
        var max = new Vector3f(childCenter);
        max.add(new Vector3f(offset, offset, offset));
        
        return new Vector3f[]{min, max};
    }
    
    /**
     * Calculate t_max for entering a child octant
     */
    private static float calculateChildTMax(EnhancedRay ray, Vector3f[] bounds) {
        var tMax = Float.MAX_VALUE;
        
        // Calculate intersection with each face of the child bounds
        for (var axis = 0; axis < 3; axis++) {
            var origin = getAxisValue(ray.origin, axis);
            var direction = getAxisValue(ray.direction, axis);
            
            if (Math.abs(direction) > 0.001f) {
                var tMin = (getAxisValue(bounds[0], axis) - origin) / direction;
                var tMaxAxis = (getAxisValue(bounds[1], axis) - origin) / direction;
                
                if (tMin > tMaxAxis) {
                    var temp = tMin;
                    tMin = tMaxAxis;
                    tMaxAxis = temp;
                }
                
                tMax = Math.min(tMax, tMaxAxis);
            }
        }
        
        return tMax;
    }
    
    private static float getAxisValue(Vector3f vec, int axis) {
        return switch (axis) {
            case 0 -> vec.x;
            case 1 -> vec.y;
            case 2 -> vec.z;
            default -> throw new IllegalArgumentException("Invalid axis: " + axis);
        };
    }
    
    /**
     * Calculate child node index using popc8 bit counting
     */
    private static int calculateChildIndex(int parentIndex, int childOctant, int validMask) {
        // Count valid children before this octant using popc8
        var mask = validMask & ((1 << childOctant) - 1);
        var offset = popc8(mask);
        
        // Simple linear indexing for testing
        // In real implementation, would use node's child pointer
        return parentIndex * 8 + 1 + offset;
    }
    
    /**
     * CRITICAL: popc8 - count bits in lower 8 bits only
     */
    private static int popc8(int mask) {
        return Integer.bitCount(mask & 0xFF);
    }
    
    /**
     * Calculate surface normal at hit point
     */
    private static Vector3f calculateSurfaceNormal(Vector3f hitPoint, Vector3f center) {
        var normal = new Vector3f(hitPoint);
        normal.sub(center);
        normal.normalize();
        return normal;
    }
    
    /**
     * Generate ray for pixel coordinates (using unified [0,1] coordinate space)
     */
    public static EnhancedRay generateRay(int x, int y, int width, int height,
                                        Vector3f cameraPos, Vector3f cameraDir, float fov) {

        // Generate ray in world space
        var aspectRatio = (float) width / height;
        var scale = (float) Math.tan(Math.toRadians(fov * 0.5));

        var u = (2.0f * (x + 0.5f) / width - 1.0f) * scale * aspectRatio;
        var v = (1.0f - 2.0f * (y + 0.5f) / height) * scale;

        var worldDir = new Vector3f(u, v, -1.0f);
        worldDir.normalize();

        // Transform to unified [0,1] octree coordinate space
        var octreeOrigin = CoordinateSpace.worldToOctree(cameraPos);
        var octreeDirection = CoordinateSpace.worldToOctreeDirection(worldDir);

        // Use default size parameters for legacy compatibility
        return new EnhancedRay(octreeOrigin, 0.001f, octreeDirection, 0.001f);
    }
    
    /**
     * Performance measurement for Phase 2 validation
     */
    public static double measureDeepTraversalPerformance(MultiLevelOctree octree, int rayCount) {
        return measureDeepTraversalPerformance(octree, rayCount, Clock.system());
    }

    /**
     * Performance measurement timed by the given clock
     */
    public static double measureDeepTraversalPerformance(MultiLevelOctree octree, int rayCount, Clock clock) {
        java.util.Objects.requireNonNull(clock, "clock cannot be null");
        var startTime = clock.nanoTime();

        // Camera outside [0,1] octree looking in along -Z
        var camera = new Vector3f(0.5f, 0.5f, 2.0f);
        var direction = new Vector3f(0, 0, -1);
        
        for (var i = 0; i < rayCount; i++) {
            var x = i % 640;
            var y = (i / 640) % 480;
            var ray = generateRay(x, y, 640, 480, camera, direction, 60.0f);
            traverse(ray, octree);
        }
        
        var endTime = clock.nanoTime();
        var elapsedSeconds = (endTime - startTime) / 1_000_000_000.0;
        
        return rayCount / elapsedSeconds;
    }
    
    /**
     * Get debug color for visualization
     */
    public static int getDepthDebugColor(int depth) {
        return switch (depth % 8) {
            case 0 -> 0xFF0000; // Red
            case 1 -> 0x00FF00; // Green  
            case 2 -> 0x0000FF; // Blue
            case 3 -> 0xFFFF00; // Yellow
            case 4 -> 0xFF00FF; // Magenta
            case 5 -> 0x00FFFF; // Cyan
            case 6 -> 0xFFFFFF; // White
            case 7 -> 0x808080; // Gray
            default -> 0x000000; // Black
        };
    }
}
