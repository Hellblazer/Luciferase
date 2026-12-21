/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.portal.esvo.bridge;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.esvo.app.ESVOPerformanceMonitor;
import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.traversal.RayTraversalUtils;
import com.hellblazer.luciferase.esvo.traversal.StackBasedRayTraversal;
import com.hellblazer.luciferase.esvo.traversal.StackBasedRayTraversal.DeepTraversalResult;
import com.hellblazer.luciferase.esvo.traversal.StackBasedRayTraversal.MultiLevelOctree;
import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.portal.inspector.SpatialBridge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Vector3f;
import java.util.Objects;
import java.util.List;

/**
 * Bridge between portal visualization layer and render module ESVO components.
 * Provides simplified interface for octree construction and ray casting operations.
 * Handles coordinate transformations and data structure conversions.
 *
 * @author hal.hildebrand
 */
public class ESVOBridge implements SpatialBridge<ESVOOctreeData> {
    private static final Logger log = LoggerFactory.getLogger(ESVOBridge.class);
    
    private final ESVOPerformanceMonitor performanceMonitor;
    private final Clock clock;
    private ESVOOctreeData currentOctree;
    private int currentMaxDepth;

    // The reader's view of the data of the last ray, so a ray does not copy and re-sort the node table: the key is the
    // data object, the depth, and the node and far-pointer counts. Data handed to the bridge is not changed in place
    // afterwards; a change that keeps both counts would not be seen.
    private MultiLevelOctree traversalOctree;
    private ESVOOctreeData traversalData;
    private int traversalDepth;
    private int traversalNodeCount;
    private int traversalFarCount;
    private int traversalBuilds;
    
    /**
     * Create a new ESVO bridge with performance monitoring.
     */
    public ESVOBridge() {
        this(Clock.system());
    }

    /**
     * Create a new ESVO bridge whose build times and frame timing are measured by the given clock.
     */
    public ESVOBridge(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
        this.performanceMonitor = new ESVOPerformanceMonitor(clock);
        log.debug("ESVOBridge initialized with performance monitoring");
    }
    
    /**
     * Build ESVO octree from voxel data.
     * Uses OctreeBuilder.buildFromVoxels() from render module.
     * 
     * @param voxels List of voxel coordinates (Point3i from common module)
     * @param maxDepth Maximum octree depth (1-15)
     * @return ESVO octree data structure
     * @throws IllegalArgumentException if maxDepth is out of range or voxels is null
     */
    public ESVOOctreeData buildOctree(List<Point3i> voxels, int maxDepth) {
        if (voxels == null) {
            throw new IllegalArgumentException("Voxels list cannot be null");
        }
        
        if (maxDepth < 1 || maxDepth > 15) {
            throw new IllegalArgumentException("Max depth must be between 1 and 15, got: " + maxDepth);
        }
        
        log.debug("Building octree from {} voxels at depth {}", voxels.size(), maxDepth);
        
        var startTime = clock.nanoTime();
        
        // Use OctreeBuilder.buildFromVoxels() from render module
        // Point3i is from com.hellblazer.luciferase.geometry package in common module
        try (var builder = new OctreeBuilder(maxDepth)) {
            currentOctree = builder.buildFromVoxels(voxels, maxDepth);
            currentMaxDepth = maxDepth;
            
            var buildTime = (clock.nanoTime() - startTime) / 1_000_000.0; // Convert to ms
            log.debug("Octree built in {}ms with {} nodes", String.format("%.2f", buildTime),
                      currentOctree.getNodeCount());
            
            return currentOctree;
        } catch (Exception e) {
            log.error("Failed to build octree", e);
            throw new RuntimeException("Octree construction failed", e);
        }
    }
    
    /**
     * Cast ray through octree and return traversal data.
     * Uses RayTraversalUtils for simplified ray creation.
     * 
     * @param octree ESVO octree data
     * @param cameraOrigin Camera position in world space [0,1]
     * @param cameraDirection Camera look direction
     * @return Traversal result with hit information. {@code distance} is in the units of the cube, whose side is 1,
     *         along the normalized direction: a ray that starts 1.25 in front of a face of a box meets it at 1.25.
     *         {@code leafNode} is the index of the voxel node that stopped the ray and {@code traversalDepth} its level,
     *         the root's children being level 1.
     * @throws IllegalArgumentException if octree is null or directions are invalid, or the node indices of the octree
     *         have gaps
     */
    public DeepTraversalResult castRay(ESVOOctreeData octree, 
                                       Vector3f cameraOrigin,
                                       Vector3f cameraDirection) {
        if (octree == null) {
            throw new IllegalArgumentException("Octree cannot be null");
        }
        
        if (cameraOrigin == null || cameraDirection == null) {
            throw new IllegalArgumentException("Camera origin and direction cannot be null");
        }
        
        // Validate direction vector (should not be zero)
        if (cameraDirection.lengthSquared() < 1e-6f) {
            throw new IllegalArgumentException("Camera direction vector is too small (near-zero)");
        }
        
        // Create ray using RayTraversalUtils (operates in [0,1] coordinate space)
        var ray = RayTraversalUtils.createRayFromCamera(cameraOrigin, cameraDirection);
        
        // Create octree for traversal
        var multiLevelOctree = octreeFor(octree);
        
        // Traverse and return result (static method)
        var result = StackBasedRayTraversal.traverse(ray, multiLevelOctree);
        
        // Record traversal statistics
        if (result != null) {
            performanceMonitor.recordTraversal(1, result.traversalDepth, result.hit ? 1 : 0);
        }
        
        return result;
    }
    
    private synchronized MultiLevelOctree octreeFor(ESVOOctreeData data) {
        int farCount = data.getFarPointers() == null ? 0 : data.getFarPointers().length;
        if (traversalOctree == null || traversalData != data || traversalDepth != currentMaxDepth
            || traversalNodeCount != data.getNodeCount() || traversalFarCount != farCount) {
            traversalOctree = RayTraversalUtils.createOctreeFromData(data, currentMaxDepth);
            traversalData = data;
            traversalDepth = currentMaxDepth;
            traversalNodeCount = data.getNodeCount();
            traversalFarCount = farCount;
            traversalBuilds++;
        }
        return traversalOctree;
    }

    /** How many times a ray had to build the reader's view of the data: once per data object, not once per ray. */
    synchronized int traversalBuilds() {
        return traversalBuilds;
    }

    /**
     * Cast ray through the current octree.
     * Convenience method using the most recently built octree.
     * 
     * @param cameraOrigin Camera position in world space [0,1]
     * @param cameraDirection Camera look direction
     * @return Traversal result with hit information
     * @throws IllegalStateException if no octree has been built yet
     */
    public DeepTraversalResult castRay(Vector3f cameraOrigin, Vector3f cameraDirection) {
        if (currentOctree == null) {
            throw new IllegalStateException("No octree available. Call buildOctree() first.");
        }
        
        return castRay(currentOctree, cameraOrigin, cameraDirection);
    }
    
    /**
     * Get the currently active octree.
     * 
     * @return Current octree data, or null if none has been built
     */
    public ESVOOctreeData getCurrentOctree() {
        return currentOctree;
    }
    
    /**
     * Get the maximum depth of the current octree.
     * 
     * @return Current max depth, or 0 if no octree has been built
     */
    public int getCurrentMaxDepth() {
        return currentMaxDepth;
    }
    
    /**
     * Get performance monitor for metrics collection.
     * 
     * @return Performance monitor instance
     */
    public ESVOPerformanceMonitor getPerformanceMonitor() {
        return performanceMonitor;
    }
    
    /**
     * Clear the current octree and reset state.
     */
    public void clear() {
        currentOctree = null;
        currentMaxDepth = 0;
        synchronized (this) {
            traversalOctree = null;
            traversalData = null;
        }
        performanceMonitor.reset();
        log.debug("ESVOBridge cleared");
    }
    
    /**
     * Check if an octree is currently loaded.
     *
     * @return True if octree is available
     */
    public boolean hasOctree() {
        return currentOctree != null;
    }

    /**
     * Get statistics about the current octree.
     *
     * @return Octree statistics as formatted string
     */
    public String getOctreeStats() {
        if (currentOctree == null) {
            return "No octree loaded";
        }

        return String.format("Octree: depth=%d, nodes=%d",
                           currentMaxDepth,
                           currentOctree.getNodeCount());
    }

    // ==================== SpatialBridge Interface ====================

    private long lastBuildTimeMs = 0;

    @Override
    public BuildResult<ESVOOctreeData> buildFromVoxels(List<Point3i> voxels, int maxDepth, int gridResolution) {
        var startTime = clock.currentTimeMillis();
        int voxelCount = voxels != null ? voxels.size() : 0;
        try {
            var octree = buildOctree(voxels, maxDepth);
            lastBuildTimeMs = clock.currentTimeMillis() - startTime;
            return BuildResult.success(octree, lastBuildTimeMs, voxelCount,
                String.format("Built octree with %d nodes in %d ms", octree.getNodeCount(), lastBuildTimeMs));
        } catch (Exception e) {
            lastBuildTimeMs = clock.currentTimeMillis() - startTime;
            log.error("Failed to build octree", e);
            return BuildResult.failure(lastBuildTimeMs, voxelCount, "Build failed: " + e.getMessage());
        }
    }

    @Override
    public String getStructureTypeName() {
        return "Octree";
    }

    /**
     * Get the build time of the last operation in milliseconds.
     */
    public long getLastBuildTimeMs() {
        return lastBuildTimeMs;
    }
}
