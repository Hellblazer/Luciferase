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

import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test suite for ESVOBridge integration layer.
 * 
 * @author hal.hildebrand
 */
class ESVOBridgeTest {
    
    private ESVOBridge bridge;
    
    @BeforeEach
    void setUp() {
        bridge = new ESVOBridge();
    }
    
    @Test
    void testBridgeInitialization() {
        assertNotNull(bridge);
        assertFalse(bridge.hasOctree(), "New bridge should have no octree");
        assertEquals(0, bridge.getCurrentMaxDepth(), "Initial depth should be 0");
        assertNull(bridge.getCurrentOctree(), "Initial octree should be null");
        assertNotNull(bridge.getPerformanceMonitor(), "Performance monitor should be initialized");
    }
    
    @Test
    void testBuildOctreeFromSimpleVoxels() {
        var voxels = createSimpleVoxelCube(8);
        var maxDepth = 3;
        
        var octree = bridge.buildOctree(voxels, maxDepth);
        
        assertNotNull(octree, "Built octree should not be null");
        assertTrue(bridge.hasOctree(), "Bridge should have octree after build");
        assertEquals(octree, bridge.getCurrentOctree(), "Current octree should match returned octree");
        assertEquals(maxDepth, bridge.getCurrentMaxDepth(), "Max depth should be stored");
        assertTrue(octree.getNodeCount() > 0, "Octree should have nodes");
    }
    
    @Test
    void testBuildOctreeNullVoxels() {
        assertThrows(IllegalArgumentException.class, () -> {
            bridge.buildOctree(null, 5);
        }, "Should throw exception for null voxels");
    }
    
    @Test
    void testBuildOctreeInvalidDepth() {
        var voxels = createSimpleVoxelCube(8);
        
        assertThrows(IllegalArgumentException.class, () -> {
            bridge.buildOctree(voxels, 0);
        }, "Should throw exception for depth < 1");
        
        assertThrows(IllegalArgumentException.class, () -> {
            bridge.buildOctree(voxels, 16);
        }, "Should throw exception for depth > 15");
        
        assertThrows(IllegalArgumentException.class, () -> {
            bridge.buildOctree(voxels, -1);
        }, "Should throw exception for negative depth");
    }
    
    @Test
    void testBuildOctreeEmptyVoxels() {
        var emptyVoxels = new ArrayList<Point3i>();
        var maxDepth = 5;
        
        // Should not throw, but create minimal octree
        var octree = bridge.buildOctree(emptyVoxels, maxDepth);
        
        assertNotNull(octree, "Octree should be created even for empty voxel list");
        assertTrue(bridge.hasOctree(), "Bridge should have octree");
    }
    
    @Test
    void testBuildOctreeMultipleTimes() {
        var voxels1 = createSimpleVoxelCube(8);
        var voxels2 = createSimpleVoxelCube(16);
        
        var octree1 = bridge.buildOctree(voxels1, 3);
        var count1 = octree1.getNodeCount();
        
        var octree2 = bridge.buildOctree(voxels2, 4);
        var count2 = octree2.getNodeCount();
        
        assertNotEquals(octree1, octree2, "Second build should replace first");
        assertEquals(octree2, bridge.getCurrentOctree(), "Current should be second octree");
        assertEquals(4, bridge.getCurrentMaxDepth(), "Depth should be updated");
        assertTrue(count2 >= count1, "More voxels should generally mean more nodes");
    }
    
    @Test
    void testCastRayBeforeOctreeBuild() {
        var origin = new Vector3f(0.5f, 0.5f, 0.5f);
        var direction = new Vector3f(1.0f, 0.0f, 0.0f);
        
        assertThrows(IllegalStateException.class, () -> {
            bridge.castRay(origin, direction);
        }, "Should throw exception when no octree is available");
    }
    
    @Test
    void testCastRayWithOctree() {
        // Build a simple octree
        var voxels = createSimpleVoxelCube(16);
        bridge.buildOctree(voxels, 4);
        
        // Cast a ray through the center
        var origin = new Vector3f(0.5f, 0.5f, 0.5f);
        var direction = new Vector3f(1.0f, 0.0f, 0.0f);
        
        var result = bridge.castRay(origin, direction);
        
        // The ray starts inside the solid block
        assertHit(origin, direction, result);
    }
    
    @Test
    void testCastRayWithExplicitOctree() {
        var voxels = createSimpleVoxelCube(16);
        var octree = bridge.buildOctree(voxels, 4);
        
        var origin = new Vector3f(0.5f, 0.5f, 0.5f);
        var direction = new Vector3f(0.0f, 1.0f, 0.0f);
        
        var result = bridge.castRay(octree, origin, direction);
        
        assertHit(origin, direction, result);
    }
    
    @Test
    void testCastRayNullOctree() {
        var origin = new Vector3f(0.5f, 0.5f, 0.5f);
        var direction = new Vector3f(1.0f, 0.0f, 0.0f);
        
        assertThrows(IllegalArgumentException.class, () -> {
            bridge.castRay(null, origin, direction);
        }, "Should throw exception for null octree");
    }
    
    @Test
    void testCastRayNullOrigin() {
        var voxels = createSimpleVoxelCube(8);
        var octree = bridge.buildOctree(voxels, 3);
        
        var direction = new Vector3f(1.0f, 0.0f, 0.0f);
        
        assertThrows(IllegalArgumentException.class, () -> {
            bridge.castRay(octree, null, direction);
        }, "Should throw exception for null origin");
    }
    
    @Test
    void testCastRayNullDirection() {
        var voxels = createSimpleVoxelCube(8);
        var octree = bridge.buildOctree(voxels, 3);
        
        var origin = new Vector3f(0.5f, 0.5f, 0.5f);
        
        assertThrows(IllegalArgumentException.class, () -> {
            bridge.castRay(octree, origin, null);
        }, "Should throw exception for null direction");
    }
    
    @Test
    void testCastRayZeroDirection() {
        var voxels = createSimpleVoxelCube(8);
        var octree = bridge.buildOctree(voxels, 3);
        
        var origin = new Vector3f(0.5f, 0.5f, 0.5f);
        var zeroDirection = new Vector3f(0.0f, 0.0f, 0.0f);
        
        assertThrows(IllegalArgumentException.class, () -> {
            bridge.castRay(octree, origin, zeroDirection);
        }, "Should throw exception for zero direction vector");
    }
    
    @Test
    void testClear() {
        var voxels = createSimpleVoxelCube(8);
        bridge.buildOctree(voxels, 3);
        
        assertTrue(bridge.hasOctree(), "Should have octree after build");
        
        bridge.clear();
        
        assertFalse(bridge.hasOctree(), "Should have no octree after clear");
        assertNull(bridge.getCurrentOctree(), "Current octree should be null");
        assertEquals(0, bridge.getCurrentMaxDepth(), "Depth should be reset");
    }
    
    @Test
    void testGetOctreeStats() {
        // Before building
        var statsBefore = bridge.getOctreeStats();
        assertEquals("No octree loaded", statsBefore, "Should report no octree");
        
        // After building
        var voxels = createSimpleVoxelCube(8);
        bridge.buildOctree(voxels, 3);
        
        var statsAfter = bridge.getOctreeStats();
        assertTrue(statsAfter.contains("depth=3"), "Stats should include depth");
        assertTrue(statsAfter.contains("nodes="), "Stats should include node count");
    }
    
    @Test
    void testPerformanceMonitoring() {
        var voxels = createSimpleVoxelCube(16);
        bridge.buildOctree(voxels, 4);
        
        var origin = new Vector3f(0.5f, 0.5f, 0.5f);
        var direction = new Vector3f(1.0f, 0.0f, 0.0f);
        
        // Cast multiple rays
        for (int i = 0; i < 5; i++) {
            bridge.castRay(origin, direction);
        }
        
        var monitor = bridge.getPerformanceMonitor();
        assertNotNull(monitor, "Performance monitor should be available");
        
        // Verify stats were recorded (basic check)
        assertTrue(monitor.getTotalRaysTraced() > 0, "Should have recorded ray traces");
    }
    
    @Test
    void testMultipleRayCasts() {
        var voxels = createSimpleVoxelCube(16);
        bridge.buildOctree(voxels, 4);
        
        // Test rays from different origins and directions
        var origins = List.of(
            new Vector3f(0.5f, 0.5f, 0.5f),
            new Vector3f(0.2f, 0.3f, 0.4f),
            new Vector3f(0.8f, 0.7f, 0.6f)
        );
        
        var directions = List.of(
            new Vector3f(1.0f, 0.0f, 0.0f),
            new Vector3f(0.0f, 1.0f, 0.0f),
            new Vector3f(0.0f, 0.0f, 1.0f),
            new Vector3f(0.577f, 0.577f, 0.577f) // Diagonal
        );
        
        var hits = 0;
        for (var origin : origins) {
            for (var direction : directions) {
                var result = bridge.castRay(origin, direction);
                assertEquals(meetsBlock(origin, direction), result.hit, origin + " toward " + direction);
                if (result.hit) {
                    assertHit(origin, direction, result);
                    hits++;
                }
            }
        }
        // 4 from the center, 2 of the 4 from (0.2, 0.3, 0.4), none from (0.8, 0.7, 0.6)
        assertEquals(6, hits);
    }

    /**
     * {@code createSimpleVoxelCube(16)} fills the voxels [4, 12) of 16 in each axis, which is the block
     * [0.25, 0.75]^3 of the unit cube the rays are cast in.
     */
    private static boolean meetsBlock(Vector3f origin, Vector3f direction) {
        var o = new float[] { origin.x, origin.y, origin.z };
        var d = new float[] { direction.x, direction.y, direction.z };
        var enter = 0.0f;
        var exit = Float.MAX_VALUE;
        for (int axis = 0; axis < 3; axis++) {
            if (d[axis] == 0) {
                if (o[axis] < 0.25f || o[axis] > 0.75f) {
                    return false;
                }
            } else {
                var a = (0.25f - o[axis]) / d[axis];
                var b = (0.75f - o[axis]) / d[axis];
                enter = Math.max(enter, Math.min(a, b));
                exit = Math.min(exit, Math.max(a, b));
            }
        }
        return enter <= exit;
    }

    private static void assertHit(Vector3f origin, Vector3f direction,
                                  com.hellblazer.luciferase.esvo.traversal.StackBasedRayTraversal.DeepTraversalResult result) {
        assertTrue(result.hit, "hit expected from " + origin + " toward " + direction);
        for (var coordinate : new float[] { result.hitPoint.x, result.hitPoint.y, result.hitPoint.z }) {
            assertTrue(coordinate >= 0.25f - 1e-3f && coordinate <= 0.75f + 1e-3f,
                       "hit point " + result.hitPoint + " outside the filled block, from " + origin + " toward "
                       + direction);
        }
    }
    
    @Test
    void testBuildWithDifferentDepths() {
        var voxels = createSimpleVoxelCube(32);
        
        // Test various depths
        for (int depth = 1; depth <= 8; depth++) {
            var octree = bridge.buildOctree(voxels, depth);
            assertNotNull(octree, "Should build octree at depth " + depth);
            assertEquals(depth, bridge.getCurrentMaxDepth(), "Depth should match");
        }
    }
    
    // ==================== BuildResult unambiguous-failure-signal tests ====================

    @Test
    void testBuildFromVoxels_failure_setsOkFalseAndNullData() {
        // null voxels triggers IllegalArgumentException inside buildOctree → catch block
        var result = bridge.buildFromVoxels(null, 5, 64);

        assertNotNull(result, "buildFromVoxels must return a non-null wrapper even on failure");
        assertFalse(result.ok(), "ok flag must be false on failure");
        assertFalse(result.isSuccess(), "isSuccess() must be false on failure");
        assertNull(result.data(), "data must be null on failure");
        assertNotNull(result.message(), "failure message should be non-null");
        assertTrue(result.message().startsWith("Build failed:"), "message should describe failure");
    }

    @Test
    void testBuildFromVoxels_success_setsOkTrueAndNonNullData() {
        var voxels = createSimpleVoxelCube(8);
        var result = bridge.buildFromVoxels(voxels, 3, 64);

        assertNotNull(result, "buildFromVoxels must return a non-null wrapper on success");
        assertTrue(result.ok(), "ok flag must be true on success");
        assertTrue(result.isSuccess(), "isSuccess() must be true on success");
        assertNotNull(result.data(), "data must be non-null on success");
        assertTrue(result.data().getNodeCount() > 0, "octree must have nodes");
    }

    @Test
    void testBuildResult_okFlagIsAuthoritative_notWrapperNullCheck() {
        // Demonstrate that the wrapper is always non-null — callers who check
        // `if (result != null)` would incorrectly treat failure as success.
        // The ok flag is the ONLY correct signal.
        var failResult = bridge.buildFromVoxels(null, 5, 64);

        // wrapper is not null — null-checking the wrapper is WRONG
        assertNotNull(failResult, "wrapper is never null; null-checking it silently passes failures");
        // ok flag is false — this is the correct check
        assertFalse(failResult.ok(), "ok is the authoritative failure signal");
        // isSuccess delegates to ok, not to data != null
        assertFalse(failResult.isSuccess(), "isSuccess() must agree with ok flag");
    }

    // castRay on a tree the builder wrote, against the analytic box of the voxels (Luciferase-r8jrw). The 16-voxel cube
    // at depth 4 holds voxels 4 to 11 on every axis, the box [0.25, 0.75]^3.

    @Test
    void testCastRayHitsTheBoxOfTheBuilderTreeAtItsEntry() {
        bridge.buildOctree(createSimpleVoxelCube(16), 4);

        // Along +z from z = -1: enters the box at z = 0.25, a distance of 1.25, by its -z face
        var hit = bridge.castRay(new Vector3f(0.5073f, 0.4931f, -1.0f), new Vector3f(0.0f, 0.0f, 1.0f));
        assertTrue(hit.hit, "a ray through the middle of the box hits it");
        assertEquals(1.25f, hit.distance, 2e-3f, "the entry of the box is 1.25 from the origin");
        assertEquals(-1.0f, hit.normal.z, 1e-6f, "the face the ray enters by faces the origin");

        // At an angle, from the other side: along -x from x = 2 it enters at x = 0.75, a distance of 1.25
        var side = bridge.castRay(new Vector3f(2.0f, 0.4931f, 0.5073f), new Vector3f(-1.0f, 0.0f, 0.0f));
        assertTrue(side.hit);
        assertEquals(1.25f, side.distance, 2e-3f);
        assertEquals(1.0f, side.normal.x, 1e-6f);
    }

    @Test
    void testCastRayMissesBesideTheBoxOfTheBuilderTree() {
        bridge.buildOctree(createSimpleVoxelCube(16), 4);

        // Beside the box (x = 0.9 is outside [0.25, 0.75]) and past the whole cube
        assertFalse(bridge.castRay(new Vector3f(0.9013f, 0.4931f, -1.0f), new Vector3f(0.0f, 0.0f, 1.0f)).hit);
        assertFalse(bridge.castRay(new Vector3f(0.5073f, 0.4931f, 2.0f), new Vector3f(0.0f, 0.0f, 1.0f)).hit,
                   "a ray that points away from the cube misses it");
    }

    @Test
    void testRaysShareOneViewOfTheDataAndANewOctreeGetsItsOwn() {
        bridge.buildOctree(createSimpleVoxelCube(16), 4);
        var first = bridge.castRay(new Vector3f(0.5073f, 0.4931f, -1.0f), new Vector3f(0.0f, 0.0f, 1.0f));
        for (int i = 0; i < 50; i++) {
            bridge.castRay(new Vector3f(0.5073f + i * 0.001f, 0.4931f, -1.0f), new Vector3f(0.0f, 0.0f, 1.0f));
        }
        assertEquals(1, bridge.traversalBuilds(), "51 rays over one octree build the reader's view once");

        bridge.buildOctree(createSimpleVoxelCube(8), 4);   // a smaller block: a different data object
        // the new block is voxels 2 to 5 on every axis, the box [0.125, 0.375]^3, its face at z = 0.125
        var second = bridge.castRay(new Vector3f(0.2573f, 0.2431f, -1.0f), new Vector3f(0.0f, 0.0f, 1.0f));
        assertEquals(2, bridge.traversalBuilds(), "a new octree is read afresh");
        assertEquals(1.25f, first.distance, 2e-3f);
        assertTrue(second.hit, "the ray reads the new data, not the cached old: the old box does not reach x = 0.2573");
        assertEquals(1.125f, second.distance, 2e-3f);
    }

    @Test
    void testReplacingANodeInPlaceIsSeenByTheNextRay() {
        var octree = bridge.buildOctree(createSimpleVoxelCube(16), 4);
        var origin = new Vector3f(0.5073f, 0.4931f, -1.0f);
        var along = new Vector3f(0.0f, 0.0f, 1.0f);
        assertTrue(bridge.castRay(origin, along).hit);
        int nodes = octree.getNodeCount();
        long before = octree.modificationCount();

        // the root with no children, the same node count and far-pointer table: only the node at 0 is another one
        var root = octree.getNode(0);
        octree.setNode(0, new com.hellblazer.luciferase.esvo.core.ESVONodeUnified());
        assertEquals(nodes, octree.getNodeCount(), "the counts did not change");
        assertTrue(octree.modificationCount() > before);
        assertFalse(bridge.castRay(origin, along).hit, "a ray over the changed data reads the changed data, not the old view");

        octree.setNode(0, root);
        assertTrue(bridge.castRay(origin, along).hit, "and the changed-back data again");
        assertEquals(3, bridge.traversalBuilds(), "once for the first view and once for each change");

        octree.setFarPointers(new int[] {7});
        bridge.castRay(origin, along);
        assertEquals(4, bridge.traversalBuilds(), "a change to the far-pointer table is a change too");
    }

    @Test
    void testCastRayOnAnEmptyTreeMisses() {
        var octree = bridge.buildOctree(new ArrayList<>(), 3);
        assertFalse(bridge.castRay(octree, new Vector3f(0.5f, 0.5f, -1.0f), new Vector3f(0.0f, 0.0f, 1.0f)).hit);
    }

    // Helper method to create a simple cube of voxels
    private List<Point3i> createSimpleVoxelCube(int size) {
        var voxels = new ArrayList<Point3i>();
        var halfSize = size / 2;
        var quarterSize = size / 4;
        
        // Create a small cube in the center
        for (int x = quarterSize; x < quarterSize + halfSize; x++) {
            for (int y = quarterSize; y < quarterSize + halfSize; y++) {
                for (int z = quarterSize; z < quarterSize + halfSize; z++) {
                    voxels.add(new Point3i(x, y, z));
                }
            }
        }
        
        return voxels;
    }
}
