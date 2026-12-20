/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.esvo.core;

import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ESVOTraversal#castRay} reports a hit on a leaf voxel. The reader follows the CUDA reference, whose bits 0-7
 * are a NON-leaf mask: a child whose bit is set is descended into, a child that exists with its bit clear is a leaf and
 * is the hit. Before Luciferase-r8jrw the reader had no branch for the second case, stepped over every leaf voxel and
 * hit only through the size test, which these rays (size 0) never reach.
 *
 * <p>The rays run from the point {@code origin} along {@code direction}, whose length is the extent of the span t in
 * [0,1], as in the shader.
 */
class ESVOTraversalLeafHitTest {

    /** A node: child pointer (absolute), mask of children that exist, mask of the children that are not leaves. */
    private static ESVONode node(int childPointer, int childMask, int nonLeafMask) {
        return new ESVONode((childPointer << 17) | (childMask << 8) | nonLeafMask, 0);
    }

    private static ESVOResult cast(ESVONode[] nodes, float ox, float oy, float oz, float dx, float dy, float dz) {
        return ESVOTraversal.castRay(new ESVORay(ox, oy, oz, dx, dy, dz), nodes, 0);
    }

    @Test
    void aRayIntoASolidCubeHitsItAtTheFace() {
        // One node whose eight children all exist and are all leaves: the unit cube
        var nodes = new ESVONode[] { node(0, 0xFF, 0x00) };
        var result = cast(nodes, 0.5f, 0.5f, -0.5f, 0f, 0f, 2f);
        assertTrue(result.hit, "a ray down the middle of the cube hits it");
        assertEquals(0.25f, result.t, 1e-5f, "the face z = 0 is a quarter of the way along the ray");
        assertEquals(0.0f, result.z, 1e-5f);
    }

    @Test
    void aRayBesideTheCubeOrAwayFromItMisses() {
        var nodes = new ESVONode[] { node(0, 0xFF, 0x00) };
        assertFalse(cast(nodes, 2.5f, 0.5f, -0.5f, 0f, 0f, 2f).hit, "beside the cube");
        assertFalse(cast(nodes, 0.5f, 0.5f, -0.5f, 0f, 0f, -2f).hit, "pointing away from the cube");
        assertFalse(cast(nodes, 0.5f, 0.5f, -3.5f, 0f, 0f, 2f).hit, "the span ends before the cube");
    }

    @Test
    void aLeafChildIsHitOnlyWhereItIs() {
        // Only the child in slot 0, the octant [0,0.5]^3, exists and it is a leaf
        var nodes = new ESVONode[] { node(0, 0x01, 0x00) };
        var inside = cast(nodes, 0.25f, 0.25f, -0.5f, 0f, 0f, 2f);
        assertTrue(inside.hit, "the ray runs through the octant");
        assertEquals(0.25f, inside.t, 1e-5f);
        assertFalse(cast(nodes, 0.75f, 0.75f, -0.5f, 0f, 0f, 2f).hit, "the octant above (0.75, 0.75) is empty");
    }

    @Test
    void aLeafBelowANonLeafChildIsFound() {
        // The root has one child, slot 7 (the octant [0.5,1]^3), which is not a leaf; its node (index 1) has one
        // child, slot 0, a leaf: the voxel [0.5,0.75]^3
        var nodes = new ESVONode[] { node(1, 0x80, 0x80), node(0, 0x01, 0x00) };
        var inside = cast(nodes, 0.7f, 0.7f, -0.5f, 0f, 0f, 2f);
        assertTrue(inside.hit, "the ray runs through the voxel");
        assertEquals(0.5f, inside.t, 1e-5f, "its face z = 0.5 is half way along the ray");
        assertFalse(cast(nodes, 0.9f, 0.9f, -0.5f, 0f, 0f, 2f).hit, "the other voxels of the octant are empty");
        assertFalse(cast(nodes, 0.25f, 0.25f, -0.5f, 0f, 0f, 2f).hit, "the other octants are empty");
    }

    /**
     * The reader finds what a tree holds. A block and a sphere of voxels, built by {@code OctreeBuilder}, are cast at
     * from five eyes through a grid of points, and the rays that hit are the rays that meet one of the voxel boxes.
     * Leaving a voxel and climbing to the next one is the POP step, which gave the wrong level (it ran the CUDA
     * bit tricks on positions in [0,1), where they need [1,2)) and lost the voxels behind the first one a ray left:
     * 38 percent of the block's hits were found from the first eye.
     */
    @Test
    void aBuiltTreeIsFoundWhereItsVoxelsAre() {
        var eyes = new float[][] { { 1.25f, 1.15f, 1.05f }, { -0.8f, 0.45f, 0.9f }, { 0.55f, -0.8f, 0.35f },
                                   { 0.3f, 0.6f, 1.9f }, { 2.4f, 1.8f, 3.2f } };
        var scenes = List.of(ContourFixtures.block(8, 24, 8, 24, 8, 24), ContourFixtures.sphere(16, 16, 16, 10f));
        for (var voxels : scenes) {
            try (var builder = new OctreeBuilder(5)) {
                var data = builder.buildFromVoxels(voxels, 5);
                var nodes = readerNodes(data);
                int rays = 0, boxHits = 0, differ = 0;
                for (var eye : eyes) {
                    for (int i = 0; i < 48; i++) {
                        for (int j = 0; j < 48; j++) {
                            float tx = -0.1f + 1.2f * i / 47f, ty = -0.1f + 1.2f * j / 47f, tz = 0.5f;
                            // The ray covers three times the way from the eye to the target, so it crosses the cube
                            float dx = 3 * (tx - eye[0]), dy = 3 * (ty - eye[1]), dz = 3 * (tz - eye[2]);
                            boolean box = meetsAVoxel(voxels, eye, dx, dy, dz);
                            boolean hit = cast(nodes, eye[0], eye[1], eye[2], dx, dy, dz).hit;
                            rays++;
                            if (box) {
                                boxHits++;
                            }
                            if (box != hit) {
                                differ++;
                            }
                        }
                    }
                }
                assertTrue(boxHits > 1500, "the rays must hit the tree often enough to mean something: " + boxHits + " of " + rays);
                assertTrue(differ <= 0.005 * boxHits,
                           "the reader differs from the voxel boxes on " + differ + " of " + rays + " rays (" + boxHits
                           + " meet a voxel)");
            }
        }
    }

    /** The tree as the reader takes it: non-leaf masks in bits 0-7, absolute child pointers, no valid flag. */
    private static ESVONode[] readerNodes(ESVOOctreeData data) {
        var unified = data.nodes();
        var nodes = new ESVONode[unified.length];
        for (int i = 0; i < unified.length; i++) {
            int nonLeaf = unified[i].getChildMask() & ~unified[i].getLeafMask() & 0xFF;
            nodes[i] = new ESVONode(((unified[i].getChildPtr() + i) << 17) | (unified[i].getChildMask() << 8) | nonLeaf, 0);
        }
        return nodes;
    }

    /** Whether origin + t * direction, t in [0,1], meets a box of the voxels, 1/32 across. */
    private static boolean meetsAVoxel(List<Point3i> voxels, float[] eye, float dx, float dy, float dz) {
        var origin = new double[] { eye[0], eye[1], eye[2] };
        var direction = new double[] { dx, dy, dz };
        for (var v : voxels) {
            double tMin = 0, tMax = 1;
            var lo = new double[] { v.x / 32.0, v.y / 32.0, v.z / 32.0 };
            boolean empty = false;
            for (int axis = 0; axis < 3 && !empty; axis++) {
                double t1 = (lo[axis] - origin[axis]) / direction[axis];
                double t2 = (lo[axis] + 1 / 32.0 - origin[axis]) / direction[axis];
                tMin = Math.max(tMin, Math.min(t1, t2));
                tMax = Math.min(tMax, Math.max(t1, t2));
                empty = tMin > tMax;
            }
            if (!empty) {
                return true;
            }
        }
        return false;
    }
}
