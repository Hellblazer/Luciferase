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
package com.hellblazer.luciferase.esvo.traversal;

import com.hellblazer.luciferase.esvo.core.ESVOOctreeData;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.traversal.StackBasedRayTraversal.MultiLevelOctree;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import javax.vecmath.Vector3f;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StackBasedRayTraversal#traverse} (the reader behind the portal's {@code ESVOBridge.castRay}) on a tree
 * {@link OctreeBuilder} wrote, against the analytic box of the voxels (Luciferase-r8jrw).
 *
 * <p>It used to find a node's children at {@code 8 * node + 1 + rank} whatever the node's child pointer said, counted
 * a node with no children as a hit, and took the octant of a point at every depth against the centre of the unit cube,
 * so on a builder tree it hit the empty space around a block and missed the block. It follows the child pointers, the
 * far-pointer table and the masks of the tree now, as the ESVO reader does.
 */
class StackBasedRayTraversalBuilderTreeTest {

    private static final float TARGET_STEP = 0.0123f;

    /** A block of voxels from {@code lo} to {@code hi} (in voxels) at {@code depth}; the box is [lo, hi) / 2^depth. */
    private record Scene(MultiLevelOctree octree, float lo, float hi, int farPointers, int depth) {}

    private static Scene scene(int lo, int hi, int depth) {
        try (var builder = new OctreeBuilder(depth)) {
            var data = builder.buildFromVoxels(ContourFixtures.block(lo, hi, lo, hi, lo, hi), depth);
            float size = 1 << depth;
            return new Scene(new MultiLevelOctree(data, depth), lo / size, hi / size, data.getFarPointers().length, depth);
        }
    }

    /** The entry of the ray into the box: distance and the axis of the face (0, 1, 2), or null when it misses. */
    private static double[] entry(Vector3f origin, Vector3f direction, float lo, float hi) {
        double tMin = Double.NEGATIVE_INFINITY, tMax = Double.POSITIVE_INFINITY;
        int axisOfEntry = -1;
        float[] o = { origin.x, origin.y, origin.z }, d = { direction.x, direction.y, direction.z };
        for (int axis = 0; axis < 3; axis++) {
            if (Math.abs(d[axis]) < 1e-9) {
                if (o[axis] < lo || o[axis] > hi) {
                    return null;
                }
                continue;
            }
            double t1 = (lo - o[axis]) / d[axis], t2 = (hi - o[axis]) / d[axis];
            if (Math.min(t1, t2) > tMin) {
                tMin = Math.min(t1, t2);
                axisOfEntry = axis;
            }
            tMax = Math.min(tMax, Math.max(t1, t2));
        }
        return tMin <= tMax && tMin > 0 ? new double[] { tMin, axisOfEntry } : null;
    }

    private static boolean nearAnEdge(Vector3f origin, Vector3f direction, double t, int entryAxis, float lo, float hi) {
        float[] o = { origin.x, origin.y, origin.z }, d = { direction.x, direction.y, direction.z };
        for (int axis = 0; axis < 3; axis++) {
            if (axis != entryAxis) {
                double p = o[axis] + t * d[axis];
                if (Math.abs(p - lo) < 0.004 || Math.abs(p - hi) < 0.004) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Within 0.05 voxel of a voxel edge along the entry face the nearest face of the voxel is a tie. */
    private static boolean nearAVoxelEdge(Vector3f origin, Vector3f direction, double t, int entryAxis, int depth) {
        float[] o = { origin.x, origin.y, origin.z }, d = { direction.x, direction.y, direction.z };
        for (int axis = 0; axis < 3; axis++) {
            if (axis != entryAxis) {
                double p = (o[axis] + t * d[axis]) * (1 << depth);
                double frac = p - Math.floor(p);
                if (Math.min(frac, 1.0 - frac) < 0.05) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void checkAgainstTheBox(Scene scene) {
        var origins = new Vector3f[] { new Vector3f(0.5073f, 0.4931f, -1.0f), new Vector3f(-0.7f, 1.4f, 0.3011f),
                                       new Vector3f(1.6f, -0.4f, 1.3f), new Vector3f(0.5073f, 2.0f, 0.4731f) };
        int hits = 0, misses = 0;
        for (var origin : origins) {
            for (float ty = -0.6f + 0.0213f; ty < 1.6f; ty += TARGET_STEP * 4) {
                for (float tx = -0.6f + 0.0317f; tx < 1.6f; tx += TARGET_STEP * 4) {
                    var direction = new Vector3f(tx - origin.x, ty - origin.y, 0.4037f - origin.z);
                    direction.normalize();
                    var expected = entry(origin, direction, scene.lo(), scene.hi());
                    if (expected != null && nearAnEdge(origin, direction, expected[0], (int) expected[1], scene.lo(), scene.hi())) {
                        continue; // the entry is at an edge of the box
                    }
                    var result = StackBasedRayTraversal.traverse(new EnhancedRay(origin, direction), scene.octree());
                    var where = "origin " + origin + " direction " + direction;
                    if (expected == null) {
                        assertFalse(result.hit, "the ray misses the block but traverse hit it: " + where);
                        misses++;
                    } else {
                        assertTrue(result.hit, "the ray enters the block at " + expected[0] + " but traverse missed: " + where);
                        assertEquals(expected[0], result.distance, 2e-3, "distance of the entry: " + where);
                        var n = new float[] { result.normal.x, result.normal.y, result.normal.z };
                        int axis = (int) expected[1];
                        if (!nearAVoxelEdge(origin, direction, expected[0], axis, scene.depth())) {
                            assertEquals(1.0f, Math.abs(n[axis]), 1e-6f, "the face by which the ray enters has axis " + axis + ": " + where);
                        }
                        hits++;
                    }
                }
            }
        }
        assertTrue(hits > 150 && misses > 50, "the sweep (targets from -0.6 to 1.6, so some rays pass outside the block) must mix hits and misses: " + hits + " hits, " + misses + " misses");
    }

    @Test
    void aBlockInTheMiddleIsHitWhereTheBoxIsAndMissedElsewhere() {
        var scene = scene(8, 24, 5);
        assertEquals(0, scene.farPointers(), "no far pointer in this tree");
        checkAgainstTheBox(scene);
    }

    @Test
    void aTreeWithFarPointersIsReadThroughTheTable() {
        var scene = scene(4, 60, 6);
        assertTrue(scene.farPointers() > 0, "this tree reaches its children through the far-pointer table");
        checkAgainstTheBox(scene);
    }

    @Test
    void anEmptyTreeIsAMiss() {
        try (var builder = new OctreeBuilder(3)) {
            var data = builder.buildFromVoxels(java.util.List.of(), 3);
            var result = StackBasedRayTraversal.traverse(
                    new EnhancedRay(new Vector3f(0.5f, 0.5f, -1.0f), new Vector3f(0.0f, 0.0f, 1.0f)), new MultiLevelOctree(data, 3));
            assertFalse(result.hit);
        }
    }

    private static ESVOOctreeData data(int depth, int[]... blocks) {
        var voxels = new ArrayList<com.hellblazer.luciferase.geometry.Point3i>();
        for (var b : blocks) {
            voxels.addAll(ContourFixtures.block(b[0], b[1], b[2], b[3], b[4], b[5]));
        }
        try (var builder = new OctreeBuilder(depth)) {
            return builder.buildFromVoxels(voxels, depth);
        }
    }

    /**
     * The node of the voxel (x, y, z) at {@code depth}, by walking the child pointers from the root the way the format
     * says (slot bit 0 is x, bit 1 is y, bit 2 is z), not by the reader under test.
     */
    private static int voxelNode(ESVOOctreeData data, int depth, int x, int y, int z) {
        int node = 0;
        for (int level = 1; level <= depth; level++) {
            int bit = depth - level;
            int slot = ((x >> bit) & 1) | (((y >> bit) & 1) << 1) | (((z >> bit) & 1) << 2);
            assertTrue(data.getNode(node).hasChild(slot), "the voxel has a path: level " + level);
            node = data.getNode(node).getChildIndex(slot, node, data.getFarPointers());
        }
        return node;
    }

    private static void assertHit(ESVOOctreeData data, int depth, StackBasedRayTraversal.DeepTraversalResult result, float distance,
                                  Vector3f point, Vector3f normal, int[] voxel) {
        assertTrue(result.hit, "the ray hits");
        assertEquals(distance, result.distance, 2e-3, "distance");
        assertEquals(point.x, result.hitPoint.x, 2e-3, "hit point x");
        assertEquals(point.y, result.hitPoint.y, 2e-3, "hit point y");
        assertEquals(point.z, result.hitPoint.z, 2e-3, "hit point z");
        assertEquals(normal.x, result.normal.x, 1e-6, "normal x");
        assertEquals(normal.y, result.normal.y, 1e-6, "normal y");
        assertEquals(normal.z, result.normal.z, 1e-6, "normal z");
        assertEquals(voxelNode(data, depth, voxel[0], voxel[1], voxel[2]), result.leafNode,
                     "leafNode is the node of the voxel " + java.util.Arrays.toString(voxel) + ", not its parent");
        assertEquals(depth, result.traversalDepth, "traversalDepth is the level of the voxel: the root's children are level 1");
        var node = data.getNode(result.leafNode);
        assertEquals(0, node.getChildMask(), "the node of the voxel has no children");
        assertEquals(0xFF, node.getLeafMask(), "the node of the voxel has the leaf mask 0xFF");
    }

    @Test
    void theResultNamesTheVoxelItHitAndItsLevel() {
        var data = data(5, new int[] { 8, 24, 8, 24, 8, 24 });
        var octree = new MultiLevelOctree(data, 5);
        // along +x at y = 0.51, z = 0.49 (voxels 16 and 15): enters the block at x = 8/32, 0.75 from the origin
        var result = StackBasedRayTraversal.traverse(new EnhancedRay(new Vector3f(-0.5f, 0.51f, 0.49f), new Vector3f(1, 0, 0)), octree);
        assertHit(data, 5, result, 0.75f, new Vector3f(0.25f, 0.51f, 0.49f), new Vector3f(-1, 0, 0), new int[] { 8, 16, 15 });
        // from the far side, -y: enters at y = 24/32
        result = StackBasedRayTraversal.traverse(new EnhancedRay(new Vector3f(0.52f, 1.75f, 0.48f), new Vector3f(0, -1, 0)), octree);
        assertHit(data, 5, result, 1.0f, new Vector3f(0.52f, 0.75f, 0.48f), new Vector3f(0, 1, 0), new int[] { 16, 23, 15 });
    }

    @Test
    void theVoxelIsNamedThroughTheFarPointerTableToo() {
        var data = data(6, new int[] { 4, 60, 4, 60, 4, 60 });
        assertTrue(data.getFarPointers().length > 0, "far pointers in the tree");
        var octree = new MultiLevelOctree(data, 6);
        var result = StackBasedRayTraversal.traverse(new EnhancedRay(new Vector3f(-0.5f, 0.51f, 0.49f), new Vector3f(1, 0, 0)), octree);
        assertHit(data, 6, result, 0.5f + 4.0f / 64, new Vector3f(4.0f / 64, 0.51f, 0.49f), new Vector3f(-1, 0, 0), new int[] { 4, 32, 31 });
    }

    @Test
    void aRayStartingInsideTheBlockHitsAtOnce() {
        var data = data(5, new int[] { 8, 24, 8, 24, 8, 24 });
        var octree = new MultiLevelOctree(data, 5);
        var origin = new Vector3f(0.51f, 0.49f, 0.53f);   // voxel (16, 15, 16)
        var result = StackBasedRayTraversal.traverse(new EnhancedRay(origin, new Vector3f(1, 0, 0)), octree);
        assertTrue(result.hit, "a ray that starts inside a voxel hits it");
        assertEquals(0.0f, result.distance, 1e-3, "at the origin");
        assertEquals(origin.x, result.hitPoint.x, 2e-3);
        assertEquals(voxelNode(data, 5, 16, 15, 16), result.leafNode, "the voxel the ray starts in");
        assertEquals(5, result.traversalDepth);
    }

    @Test
    void aNonConvexSceneIsHitFrontToBackFromInsideTheGapAndFromOutside() {
        // two blocks in x with a gap between them: [2,8) and [20,30), both y, z in [8,24)
        var data = data(5, new int[] { 2, 8, 8, 24, 8, 24 }, new int[] { 20, 30, 8, 24, 8, 24 });
        var octree = new MultiLevelOctree(data, 5);
        var y = 0.51f; var z = 0.49f;   // voxels 16 and 15
        // from the left: the first block, at x = 2/32
        assertHit(data, 5, StackBasedRayTraversal.traverse(new EnhancedRay(new Vector3f(-0.5f, y, z), new Vector3f(1, 0, 0)), octree),
                  0.5f + 2.0f / 32, new Vector3f(2.0f / 32, y, z), new Vector3f(-1, 0, 0), new int[] { 2, 16, 15 });
        // from the gap going right: the second block, at x = 20/32
        assertHit(data, 5, StackBasedRayTraversal.traverse(new EnhancedRay(new Vector3f(0.5f, y, z), new Vector3f(1, 0, 0)), octree),
                  20.0f / 32 - 0.5f, new Vector3f(20.0f / 32, y, z), new Vector3f(-1, 0, 0), new int[] { 20, 16, 15 });
        // from the gap going left: the far face of the first block, at x = 8/32
        assertHit(data, 5, StackBasedRayTraversal.traverse(new EnhancedRay(new Vector3f(0.5f, y, z), new Vector3f(-1, 0, 0)), octree),
                  0.5f - 8.0f / 32, new Vector3f(8.0f / 32, y, z), new Vector3f(1, 0, 0), new int[] { 7, 16, 15 });
        // from the right: the second block, at x = 30/32
        assertHit(data, 5, StackBasedRayTraversal.traverse(new EnhancedRay(new Vector3f(1.5f, y, z), new Vector3f(-1, 0, 0)), octree),
                  1.5f - 30.0f / 32, new Vector3f(30.0f / 32, y, z), new Vector3f(1, 0, 0), new int[] { 29, 16, 15 });
        // above the gap, along x: nothing
        assertFalse(StackBasedRayTraversal.traverse(new EnhancedRay(new Vector3f(-0.5f, 0.9f, z), new Vector3f(1, 0, 0)), octree).hit);
    }

    /**
     * {@code directionSize} is the growth of the ray's footprint per unit of distance; the reader counts it per unit of
     * its t, which spans {@code |origin| + 2} units. A ray that widens by one unit per unit of distance is wider than
     * the first voxels of the block long before it reaches it, so it stops at a coarse level, not at the voxel.
     */
    @Test
    void aWideningRayStopsAtACoarserLevelThanAThinOne() {
        var data = data(5, new int[] { 8, 24, 8, 24, 8, 24 });
        var octree = new MultiLevelOctree(data, 5);
        var origin = new Vector3f(-0.5f, 0.51f, 0.49f);
        var thin = StackBasedRayTraversal.traverse(new EnhancedRay(origin, 0.0f, new Vector3f(1, 0, 0), 0.0f), octree);
        var wide = StackBasedRayTraversal.traverse(new EnhancedRay(origin, 0.0f, new Vector3f(1, 0, 0), 1.0f), octree);
        assertEquals(5, thin.traversalDepth, "a thin ray goes to the voxel");
        assertTrue(wide.hit, "a wide ray still hits");
        assertTrue(wide.traversalDepth < 5 && wide.traversalDepth >= 1, "a wide ray stops above the voxels: level " + wide.traversalDepth);
        // it stops at the entry into a coarse cell of the tree: the cube is entered at x = 0, 0.5 from the origin
        assertTrue(wide.distance >= 0.5f - 1e-3f && wide.distance < thin.distance, "at a coarse cell before the block: " + wide.distance);
        assertTrue(wide.leafNode > 0 && wide.leafNode < data.getNodeCount(), "the node the ray stopped at is a node of the tree");
    }

    @Test
    void dataWithGapsInItsNodeIndicesIsRefused() {
        var data = new ESVOOctreeData(1024);
        data.setNode(0, new com.hellblazer.luciferase.esvo.core.ESVONodeUnified());
        data.setNode(5, new com.hellblazer.luciferase.esvo.core.ESVONodeUnified());
        var e = assertThrows(IllegalArgumentException.class, () -> new MultiLevelOctree(data, 4));
        assertTrue(e.getMessage().contains("0 to"), e.getMessage());
    }
}
