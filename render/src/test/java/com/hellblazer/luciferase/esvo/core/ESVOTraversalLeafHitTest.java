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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ESVOTraversal#castRay} reads {@link ESVONodeUnified} nodes, the layout the builder, the serializer and the
 * shader use: a set bit of the leaf mask (bits 0-7) is a leaf voxel, the child mask (bits 8-15) says which children
 * exist, and the pointer is an offset from the parent, through the far-pointer table when the far flag is set.
 *
 * <p>Before Luciferase-r8jrw the reader read a hybrid (a set bit in bits 0-7 meant descend, pointers were absolute),
 * had no branch for a leaf voxel, hit every ray at the root of a node with no children, and resolved far pointers
 * from the node array. The rays run from {@code origin} along {@code direction}, whose length is the extent of the
 * span t in [0,1], as in the shader.
 */
class ESVOTraversalLeafHitTest {

    /** A node: leaf mask, child mask, child pointer (an offset from the node). */
    private static ESVONodeUnified node(int leafMask, int childMask, int childPointer) {
        return new ESVONodeUnified((byte) leafMask, (byte) childMask, false, childPointer, (byte) 0, 0);
    }

    private static ESVONodeUnified farNode(int leafMask, int childMask, int farIndex) {
        return new ESVONodeUnified((byte) leafMask, (byte) childMask, true, farIndex, (byte) 0, 0);
    }

    private static ESVOResult cast(ESVONodeUnified[] nodes, float ox, float oy, float oz, float dx, float dy, float dz) {
        return ESVOTraversal.castRay(new ESVORay(ox, oy, oz, dx, dy, dz), nodes, null, 0);
    }

    @Test
    void aRayIntoASolidCubeHitsItAtTheFace() {
        // One node whose eight children all exist and are all leaves: the unit cube
        var nodes = new ESVONodeUnified[] { node(0xFF, 0xFF, 0) };
        var result = cast(nodes, 0.5f, 0.5f, -0.5f, 0f, 0f, 2f);
        assertTrue(result.hit, "a ray down the middle of the cube hits it");
        assertEquals(0.25f, result.t, 1e-5f, "the face z = 0 is a quarter of the way along the ray");
        assertEquals(0.0f, result.z, 1e-5f);
    }

    @Test
    void aRayBesideTheCubeOrAwayFromItMisses() {
        var nodes = new ESVONodeUnified[] { node(0xFF, 0xFF, 0) };
        assertFalse(cast(nodes, 2.5f, 0.5f, -0.5f, 0f, 0f, 2f).hit, "beside the cube");
        assertFalse(cast(nodes, 0.5f, 0.5f, -0.5f, 0f, 0f, -2f).hit, "pointing away from the cube");
        assertFalse(cast(nodes, 0.5f, 0.5f, -3.5f, 0f, 0f, 2f).hit, "the span ends before the cube");
    }

    @Test
    void aRootWithNoChildrenAndAnEmptyTreeAreMissed() {
        // The reader used to take a node with no children for a leaf and hit every ray at the root
        assertFalse(cast(new ESVONodeUnified[] { node(0, 0, 0) }, 0.5f, 0.5f, -0.5f, 0f, 0f, 2f).hit, "a root with no children");
        assertFalse(cast(new ESVONodeUnified[0], 0.5f, 0.5f, -0.5f, 0f, 0f, 2f).hit, "no nodes");
        assertFalse(ESVOTraversal.castRay(new ESVORay(0.5f, 0.5f, -0.5f, 0f, 0f, 2f), new ESVOOctreeData(1024).nodes(), null, 0).hit,
                    "the tree of an empty ESVOOctreeData");
    }

    @Test
    void aLeafChildIsHitOnlyWhereItIs() {
        // Only the child in slot 0, the octant [0,0.5]^3, exists and it is a leaf
        var nodes = new ESVONodeUnified[] { node(0x01, 0x01, 0) };
        var inside = cast(nodes, 0.25f, 0.25f, -0.5f, 0f, 0f, 2f);
        assertTrue(inside.hit, "the ray runs through the octant");
        assertEquals(0.25f, inside.t, 1e-5f);
        assertFalse(cast(nodes, 0.75f, 0.75f, -0.5f, 0f, 0f, 2f).hit, "the octant above (0.75, 0.75) is empty");
    }

    @Test
    void aLeafBelowANonLeafChildIsFound() {
        // The root has one child, slot 7 (the octant [0.5,1]^3), which is not a leaf; its node (offset 1) has one
        // child, slot 0, a leaf: the voxel [0.5,0.75]^3
        var nodes = new ESVONodeUnified[] { node(0x00, 0x80, 1), node(0x01, 0x01, 0) };
        var inside = cast(nodes, 0.7f, 0.7f, -0.5f, 0f, 0f, 2f);
        assertTrue(inside.hit, "the ray runs through the voxel");
        assertEquals(0.5f, inside.t, 1e-5f, "its face z = 0.5 is half way along the ray");
        assertFalse(cast(nodes, 0.9f, 0.9f, -0.5f, 0f, 0f, 2f).hit, "the other voxels of the octant are empty");
        assertFalse(cast(nodes, 0.25f, 0.25f, -0.5f, 0f, 0f, 2f).hit, "the other octants are empty");
    }

    @Test
    void aFarPointerIsReadFromTheTable() {
        // As above, but the root's pointer is far: entry 0 of the table is the offset, 2, and node 1 is a filler
        var nodes = new ESVONodeUnified[] { farNode(0x00, 0x80, 0), node(0, 0, 0), node(0x01, 0x01, 0) };
        var table = new int[] { 2 };
        var hit = ESVOTraversal.castRay(new ESVORay(0.7f, 0.7f, -0.5f, 0f, 0f, 2f), nodes, table, 0);
        assertTrue(hit.hit, "the voxel is two nodes on");
        assertEquals(0.5f, hit.t, 1e-5f);
        assertFalse(ESVOTraversal.castRay(new ESVORay(0.9f, 0.9f, -0.5f, 0f, 0f, 2f), nodes, table, 0).hit);
    }

    @Test
    void aFarPointerTheTableDoesNotHaveIsAnError() {
        var nodes = new ESVONodeUnified[] { farNode(0x00, 0x80, 3), node(0x01, 0x01, 0) };
        var ray = new ESVORay(0.7f, 0.7f, -0.5f, 0f, 0f, 2f);
        assertThrows(IllegalStateException.class, () -> ESVOTraversal.castRay(ray, nodes, null, 0));
        assertThrows(IllegalStateException.class,
                     () -> ESVOTraversal.castRay(new ESVORay(0.7f, 0.7f, -0.5f, 0f, 0f, 2f), nodes, new int[] { 1 }, 0));
    }

    /** A ray along +z through (0.7, 0.7): it enters the root's slot 7, [0.5,1]^3. */
    private static ESVORay throughSlotSeven() {
        return new ESVORay(0.7f, 0.7f, -0.5f, 0f, 0f, 2f);
    }

    @Test
    void aChildPastTheEndOfTheArrayIsAnErrorThatNamesTheNodeAndTheSlot() {
        var nodes = new ESVONodeUnified[] { node(0x00, 0x80, 5), node(0x01, 0x01, 0) };
        var e = assertThrows(IllegalStateException.class, () -> ESVOTraversal.castRay(throughSlotSeven(), nodes, null, 0));
        assertEquals("child index out of bounds: 5 (node 0, slot 7, nodes.length 2)", e.getMessage());
    }

    @Test
    void aNegativeFarTableEntryIsAnErrorThatNamesTheNodeAndTheSlot() {
        var nodes = new ESVONodeUnified[] { farNode(0x00, 0x80, 0), node(0x01, 0x01, 0) };
        var e = assertThrows(IllegalStateException.class,
                             () -> ESVOTraversal.castRay(throughSlotSeven(), nodes, new int[] { -3 }, 0));
        assertEquals("child index out of bounds: -3 (node 0, slot 7, nodes.length 2)", e.getMessage());
    }

    @Test
    void aChildThatIsNotAfterItsParentIsAnErrorNotALoop() {
        var nodes = new ESVONodeUnified[] { node(0x00, 0x80, 0), node(0x01, 0x01, 0) };
        var e = assertThrows(IllegalStateException.class, () -> ESVOTraversal.castRay(throughSlotSeven(), nodes, null, 0));
        assertEquals("child index out of bounds: 0 (node 0, slot 7, nodes.length 2)", e.getMessage());
    }

    @Test
    void aRootThatIsNotInTheArrayIsAnError() {
        var nodes = new ESVONodeUnified[] { node(0x00, 0x80, 1), node(0x01, 0x01, 0) };
        var e = assertThrows(IllegalStateException.class, () -> ESVOTraversal.castRay(throughSlotSeven(), nodes, null, 2));
        assertEquals("node index out of bounds: 2 (nodes.length 2)", e.getMessage());
    }

    @Test
    void aTreeWhoseIndicesHaveAGapIsRefused() {
        // Child offsets count positions in the node array, so the array must have no holes
        var data = new ESVOOctreeData(1024);
        data.setNode(0, node(0x00, 0x80, 5));
        data.setNode(5, node(0x01, 0x01, 0));
        assertThrows(IllegalArgumentException.class, () -> ESVOTraversal.Tree.of(data));
    }

    @Test
    void aTreeOfNoNodesIsMissed() {
        var tree = ESVOTraversal.Tree.of(new ESVOOctreeData(1024));
        assertFalse(ESVOTraversal.castRay(new ESVORay(0.5f, 0.5f, -1f, 0f, 0f, 2f), tree).hit);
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
                var tree = ESVOTraversal.Tree.of(builder.buildFromVoxels(voxels, 5));
                int rays = 0, boxHits = 0, differ = 0;
                for (var eye : eyes) {
                    for (int i = 0; i < 48; i++) {
                        for (int j = 0; j < 48; j++) {
                            float tx = -0.1f + 1.2f * i / 47f, ty = -0.1f + 1.2f * j / 47f, tz = 0.5f;
                            // The ray covers three times the way from the eye to the target, so it crosses the cube
                            float dx = 3 * (tx - eye[0]), dy = 3 * (ty - eye[1]), dz = 3 * (tz - eye[2]);
                            boolean box = meetsAVoxel(voxels, eye, dx, dy, dz);
                            boolean hit = ESVOTraversal.castRay(new ESVORay(eye[0], eye[1], eye[2], dx, dy, dz), tree).hit;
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
