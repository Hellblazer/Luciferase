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

import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.traversal.StackBasedRayTraversal.MultiLevelOctree;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import org.junit.jupiter.api.Test;

import javax.vecmath.Vector3f;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
}
