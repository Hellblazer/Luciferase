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
package com.hellblazer.luciferase.esvo.app;

import com.hellblazer.luciferase.esvo.core.ESVORay;
import com.hellblazer.luciferase.esvo.core.ESVOTraversal;
import com.hellblazer.luciferase.esvo.core.OctreeBuilder;
import com.hellblazer.luciferase.esvo.io.ESVOSerializer;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Vector3f;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two ESVO modes that cast rays on the CPU read a tree {@link OctreeBuilder} wrote, in the one layout
 * {@link ESVOTraversal} reads (Luciferase-r8jrw). Before, the benchmark converted the nodes with a layout of its own
 * and the AO mode used eight nodes with child mask 0, so every ray hit at the root.
 */
class ESVOModesTreeTest {

    /** A ray along +z at (x, y), from z = -1 to z = 1: the span of a ray is t in [0,1], so the direction is 2 long. */
    private static ESVORay alongZ(float x, float y) {
        return new ESVORay(x, y, -1.0f, 0.0f, 0.0f, 2.0f);
    }

    @Test
    void theAmbientTreeIsHitWhereTheVoxelsAreAndMissedElsewhere() {
        // Level 3 is an 8 x 8 x 8 grid: voxel (1,1,1) is [0.125,0.25)^3 and (6,6,6) is [0.75,0.875)^3
        var points = List.of(new Vector3f(0.15f, 0.15f, 0.15f), new Vector3f(0.8f, 0.8f, 0.8f));
        var tree = ESVOAmbientMode.buildTree(points, ESVOAmbientMode.aoLevel(4));
        assertEquals(3, ESVOAmbientMode.aoLevel(4));

        assertTrue(ESVOTraversal.castRay(alongZ(0.2f, 0.2f), tree).hit, "a ray through the voxel at (1,1,1) hits");
        assertTrue(ESVOTraversal.castRay(alongZ(0.8f, 0.8f), tree).hit, "a ray through the voxel at (6,6,6) hits");
        assertFalse(ESVOTraversal.castRay(alongZ(0.5f, 0.5f), tree).hit, "a ray through empty space between them misses");
        assertFalse(ESVOTraversal.castRay(alongZ(0.2f, 0.8f), tree).hit, "a ray through a column without voxels misses");
        assertFalse(ESVOTraversal.castRay(alongZ(1.5f, 0.5f), tree).hit, "a ray beside the octree misses");
        assertFalse(ESVOTraversal.castRay(new ESVORay(0.2f, -1.0f, -2.0f, 0.0f, 2.0f, 0.0f), tree).hit,
                    "a ray that never enters the octree misses");
    }

    @Test
    void anAmbientTreeOfNoVoxelsMissesEveryRay() {
        var tree = ESVOAmbientMode.buildTree(List.of(), 3);
        assertFalse(ESVOTraversal.castRay(alongZ(0.5f, 0.5f), tree).hit);
    }

    @Test
    void pointsOnTheUpperBoundaryAreClampedIntoTheLastVoxel() {
        var tree = ESVOAmbientMode.buildTree(List.of(new Vector3f(1.0f, 1.0f, 1.0f)), 3);
        assertTrue(ESVOTraversal.castRay(alongZ(0.9f, 0.9f), tree).hit, "the voxel at (7,7,7) is [0.875,1)^3");
        assertFalse(ESVOTraversal.castRay(alongZ(0.5f, 0.5f), tree).hit);
    }

    @Test
    void theBenchmarkReadsAFileTheBuilderWroteAndAMissingRayMisses(@TempDir Path dir) throws Exception {
        var file = dir.resolve("block.esvo");
        try (var builder = new OctreeBuilder(5); var serializer = new ESVOSerializer()) {
            serializer.serialize(builder.buildFromVoxels(ContourFixtures.block(8, 24, 8, 24, 8, 24), 5), file);
        }
        var tree = ESVOBenchmarkMode.loadOctree(file.toString());

        assertTrue(ESVOTraversal.castRay(alongZ(0.5f, 0.5f), tree).hit, "a ray into the block [0.25,0.75]^3 hits");
        assertFalse(ESVOTraversal.castRay(alongZ(0.1f, 0.5f), tree).hit, "a ray beside the block misses");
        assertFalse(ESVOTraversal.castRay(alongZ(0.5f, 0.9f), tree).hit, "a ray above the block misses");
        assertFalse(ESVOTraversal.castRay(alongZ(1.5f, 0.5f), tree).hit, "a ray beside the octree misses");
    }

    @Test
    void theBenchmarkReadsFarPointersFromTheFile(@TempDir Path dir) throws Exception {
        var file = dir.resolve("far.esvo");
        int far;
        try (var builder = new OctreeBuilder(6); var serializer = new ESVOSerializer()) {
            var data = builder.buildFromVoxels(ContourFixtures.block(4, 60, 4, 60, 4, 60), 6);
            far = data.getFarPointers().length;
            serializer.serialize(data, file);
        }
        assertTrue(far > 0, "the tree uses far pointers");
        var tree = ESVOBenchmarkMode.loadOctree(file.toString());
        assertEquals(far, tree.farPointers().length, "the far-pointer table is read back");

        assertTrue(ESVOTraversal.castRay(alongZ(0.5f, 0.5f), tree).hit);
        assertTrue(ESVOTraversal.castRay(alongZ(0.2f, 0.8f), tree).hit);
        assertFalse(ESVOTraversal.castRay(alongZ(0.03f, 0.5f), tree).hit, "[0, 4/64) is outside the block");
        assertFalse(ESVOTraversal.castRay(alongZ(0.5f, 0.97f), tree).hit);
    }

    /** A wall of voxels at level 3, x in [0.5, 0.625), over the whole of y and z, and the voxel of the vertex. */
    private static ESVOTraversal.Tree wallAndVertex(Vector3f vertex) {
        var points = new java.util.ArrayList<Vector3f>();
        points.add(vertex);
        for (int y = 0; y < 8; y++) {
            for (int z = 0; z < 8; z++) {
                points.add(new Vector3f(0.55f, (y + 0.5f) / 8, (z + 0.5f) / 8));
            }
        }
        return ESVOAmbientMode.buildTree(points, 3);
    }

    /**
     * Four samples around the normal (1,0,0): the direction of sample i has x = sqrt((i + 0.5) / 4) = 0.354, 0.612,
     * 0.791, 0.935 (the tangent is (0,0,1), the bitangent (0,-1,0), so the x component is cos(phi)). The vertex is at
     * x = 0.25 and the wall begins at x = 0.5; a ray of radius 0.4 reaches 0.25 + 0.4 x = 0.391, 0.495, 0.566, 0.624.
     * Two of the four reach the wall, so the value is 1 - 2/4 = 0.5. Before Luciferase-r8jrw every ray started in the
     * vertex's own voxel and hit it at t = 0: the value was 0 for the vertex beside the wall and for the one in open
     * space.
     */
    @Test
    void aVertexBesideAWallIsHalfOccludedAndOneInOpenSpaceIsNot() {
        var vertex = new Vector3f(0.25f, 0.5f, 0.5f);
        var normal = new Vector3f(1, 0, 0);
        int level = ESVOAmbientMode.aoLevel(4);
        assertEquals(0.5f, ESVOAmbientMode.aoValue(wallAndVertex(vertex), vertex, normal, 4, 0.4f, level), 1e-6f);

        var alone = ESVOAmbientMode.buildTree(List.of(vertex), level);
        assertEquals(1.0f, ESVOAmbientMode.aoValue(alone, vertex, normal, 4, 0.4f, level), 1e-6f);
    }

    @Test
    void theSampleDirectionsAreTheOnesTheHandCountUses() {
        var normal = new Vector3f(1, 0, 0);
        float[] x = { 0.35355f, 0.61237f, 0.79057f, 0.93541f };
        for (int i = 0; i < 4; i++) {
            assertEquals(x[i], ESVOAmbientMode.hemisphereRay(normal, i, 4).x, 1e-4f, "sample " + i);
        }
    }

    @Test
    void theValueFollowsTheRadiusAndAWallBeyondItIsNotSeen() {
        var vertex = new Vector3f(0.25f, 0.5f, 0.5f);
        var normal = new Vector3f(1, 0, 0);
        var tree = wallAndVertex(vertex);
        // 0.25 + R x reaches 0.5 for x >= 0.25 / R: R = 0.3 reaches it for none of the four (0.935 * 0.3 = 0.28 > 0.25
        // for sample 3 only) -- sample 3 alone: 1 - 1/4
        assertEquals(0.75f, ESVOAmbientMode.aoValue(tree, vertex, normal, 4, 0.3f, 3), 1e-6f);
        // R = 0.25 reaches 0.5 for x = 1.0: none
        assertEquals(1.0f, ESVOAmbientMode.aoValue(tree, vertex, normal, 4, 0.25f, 3), 1e-6f);
        // R = 0.7 reaches it for x >= 0.357: samples 1, 2, 3 (sample 0 has x = 0.354)
        assertEquals(0.25f, ESVOAmbientMode.aoValue(tree, vertex, normal, 4, 0.7f, 3), 1e-6f);
    }

    @Test
    void aRadiusShorterThanTheDistanceToTheWallSeesNoWall() {
        var vertex = new Vector3f(0.25f, 0.5f, 0.5f);
        var tree = wallAndVertex(vertex);
        // the wall begins 0.25 from the vertex; a ray of radius 0.2165 (one voxel diagonal at level 3) cannot reach it
        assertEquals(1.0f, ESVOAmbientMode.aoValue(tree, vertex, new Vector3f(1, 0, 0), 4, 0.2165f, 3), 1e-6f);
        // and a radius of 0.01 is no special case: the voxel of the vertex is ignored, nothing else is in reach
        assertEquals(1.0f, ESVOAmbientMode.aoValue(tree, vertex, new Vector3f(1, 0, 0), 64, 0.01f, 3), 1e-6f);
    }

    /** A plane of voxels one thick at level 3, z in [0.375, 0.5), over the whole of x and y: nothing above it. */
    private static ESVOTraversal.Tree flatPlane(Vector3f... extra) {
        var points = new java.util.ArrayList<Vector3f>(List.of(extra));
        for (int x = 0; x < 8; x++) {
            for (int y = 0; y < 8; y++) {
                points.add(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, 0.4f));
            }
        }
        return ESVOAmbientMode.buildTree(points, 3);
    }

    /**
     * A vertex on a flat surface with nothing above it is fully lit. It sits at the bottom of its voxel (z = 0.38, the
     * layer's top is 0.5), where a ray at a low angle (the first of 4 samples rises 0.354 of its length) starts at
     * z = 0.38 + 0.354 * 0.2165 = 0.457, inside the layer, and met a voxel of the surface the vertex is on: the value was
     * 0.75 for 4 samples and below 1 for 64.
     */
    @Test
    void aVertexOnAFlatSurfaceWithNothingAboveItReadsOne() {
        var vertex = new Vector3f(0.5f, 0.5f, 0.38f);
        var normal = new Vector3f(0, 0, 1);
        var tree = flatPlane();
        assertEquals(1.0f, ESVOAmbientMode.aoValue(tree, vertex, normal, 4, 0.5f, 3), 1e-6f);
        assertEquals(1.0f, ESVOAmbientMode.aoValue(tree, vertex, normal, 64, 0.5f, 3), 1e-6f);
        // at the top of its voxel, and at the edge of the plane
        assertEquals(1.0f, ESVOAmbientMode.aoValue(tree, new Vector3f(0.5f, 0.5f, 0.49f), normal, 64, 0.5f, 3), 1e-6f);
        assertEquals(1.0f, ESVOAmbientMode.aoValue(tree, new Vector3f(0.99f, 0.5f, 0.38f), normal, 64, 0.5f, 3), 1e-6f);
    }

    /** A wall above the surface still counts: a second plane of voxels 0.3 above the vertex covers every ray that reaches it. */
    @Test
    void aCeilingAboveAFlatSurfaceOccludesIt() {
        var points = new java.util.ArrayList<Vector3f>();
        for (int x = 0; x < 8; x++) {
            for (int y = 0; y < 8; y++) {
                points.add(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, 0.4f));    // the surface, z in [0.375, 0.5)
                points.add(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, 0.8f));    // the ceiling, z in [0.75, 0.875)
            }
        }
        var tree = ESVOAmbientMode.buildTree(points, 3);
        var vertex = new Vector3f(0.5f, 0.5f, 0.38f);
        // The ceiling is 0.37 above the vertex (z = 0.75). A ray of direction z-component x starts 0.2165 x up and has
        // 0.2835 of length left, so it reaches the ceiling when 0.2165 x + 0.2835 x >= 0.37, x >= 0.74: samples 2 and 3
        // (0.791, 0.935), not 0 and 1 (0.354, 0.612): 1 - 2/4.
        assertEquals(0.5f, ESVOAmbientMode.aoValue(tree, vertex, new Vector3f(0, 0, 1), 4, 0.5f, 3), 1e-6f);
    }

    /** The floor of {@link #flatPlane} (z in [0.375, 0.5)) and a wall one voxel thick (x in [0.5, 0.625)) from the floor up. */
    private static ESVOTraversal.Tree creaseOfFloorAndWall() {
        var points = new java.util.ArrayList<Vector3f>();
        for (int x = 0; x < 8; x++) {
            for (int y = 0; y < 8; y++) {
                points.add(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, 0.4f));    // the floor, z in [0.375, 0.5)
            }
        }
        for (int y = 0; y < 8; y++) {
            for (int z = 4; z < 8; z++) {
                points.add(new Vector3f(0.5625f, (y + 0.5f) / 8, (z + 0.5f) / 8)); // the wall, x in [0.5, 0.625), z from 0.5
            }
        }
        return ESVOAmbientMode.buildTree(points, 3);
    }

    /**
     * A crease of a floor and a wall, with vertices of the floor at 0.4, 0.12, 0.05 and 0.01 from the wall: the value falls
     * as the vertex nears the wall. A hit is ignored as the vertex's own surface only when the plane through the vertex passes
     * through the voxel that was hit, so the lowest voxels of the wall (a voxel above the floor's layer) count however near the
     * vertex is. The rule used to ignore any hit less than a voxel diagonal above the plane, so the corner got lighter: 1.0 at
     * 0.4, 0.61 at 0.12 and 0.81 at 0.05. The values are pinned (64 samples; 4 samples give 0.75 from 0.3 to 0.01).
     */
    @Test
    void aCreaseOfAFloorAndAWallDarkensTowardTheWall() {
        var tree = creaseOfFloorAndWall();
        var normal = new Vector3f(0, 0, 1);
        float at04 = ESVOAmbientMode.aoValue(tree, new Vector3f(0.1f, 0.5f, 0.38f), normal, 64, 0.5f, 3);
        float at012 = ESVOAmbientMode.aoValue(tree, new Vector3f(0.38f, 0.5f, 0.38f), normal, 64, 0.5f, 3);
        float at005 = ESVOAmbientMode.aoValue(tree, new Vector3f(0.45f, 0.5f, 0.38f), normal, 64, 0.5f, 3);
        float at001 = ESVOAmbientMode.aoValue(tree, new Vector3f(0.49f, 0.5f, 0.38f), normal, 64, 0.5f, 3);
        assertEquals(1.0f, at04, 1e-6f, "0.4 from the wall is beyond what a ray of radius 0.5 reaches above the floor's layer");
        assertEquals(0.609375f, at012, 1e-6f);
        assertEquals(0.546875f, at005, 1e-6f);
        assertEquals(0.515625f, at001, 1e-6f);
        assertTrue(at005 <= at012 && at012 <= at04, "0.05: " + at005 + ", 0.12: " + at012 + ", 0.4: " + at04);
        assertTrue(at001 <= at005, "0.01: " + at001 + ", 0.05: " + at005);
        assertEquals(0.75f, ESVOAmbientMode.aoValue(tree, new Vector3f(0.38f, 0.5f, 0.38f), normal, 4, 0.5f, 3), 1e-6f);
    }

    /**
     * A step one voxel high: the floor (z in [0.375, 0.5)) with a second layer (z in [0.5, 0.625)) over x from 0.5. The plane
     * through a vertex of the lower floor does not pass through a voxel of the upper layer, whether the vertex is at the bottom
     * of its voxel (z = 0.38) or at the top (0.49, 0.01 from the layer), so the step's voxels count. The same floor without the
     * step reads 1.
     */
    @Test
    void aStepOneVoxelHighOccludes() {
        var floor = new java.util.ArrayList<Vector3f>();
        for (int x = 0; x < 8; x++) {
            for (int y = 0; y < 8; y++) {
                floor.add(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, 0.4f));
            }
        }
        var withStep = new java.util.ArrayList<>(floor);
        for (int x = 4; x < 8; x++) {
            for (int y = 0; y < 8; y++) {
                withStep.add(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, 0.55f));   // the step, z in [0.5, 0.625)
            }
        }
        var flat = ESVOAmbientMode.buildTree(floor, 3);
        var stepped = ESVOAmbientMode.buildTree(withStep, 3);
        var normal = new Vector3f(0, 0, 1);
        for (float z : new float[] {0.38f, 0.49f}) {
            var vertex = new Vector3f(0.45f, 0.5f, z);
            assertEquals(1.0f, ESVOAmbientMode.aoValue(flat, vertex, normal, 64, 0.5f, 3), 1e-6f, "no step, z " + z);
            float value = ESVOAmbientMode.aoValue(stepped, vertex, normal, 64, 0.5f, 3);
            assertTrue(value <= 0.75f, "the step occludes a quarter or more of the hemisphere, z " + z + ": " + value);
        }
        assertEquals(0.578125f, ESVOAmbientMode.aoValue(stepped, new Vector3f(0.45f, 0.5f, 0.38f), normal, 64, 0.5f, 3), 1e-6f);
    }

    /**
     * A plane tilted 45 degrees about y, as the staircase of voxels one thick at level 3 (a voxel per 1/8 step in x and z). A
     * vertex on it, with the normal of the plane: the value the rule gives is pinned; the staircase's voxels are all
     * ones the vertex's plane passes through, so the rule skips them.
     */
    @Test
    void aTiltedPlaneIsPinned() {
        var points = new java.util.ArrayList<Vector3f>();
        for (int x = 0; x < 8; x++) {
            for (int y = 0; y < 8; y++) {
                points.add(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, (x + 0.5f) / 8));   // z = x, one voxel per step
            }
        }
        var tree = ESVOAmbientMode.buildTree(points, 3);
        var vertex = new Vector3f(0.5f, 0.5f, 0.5f);
        var normal = new Vector3f(-0.70710678f, 0, 0.70710678f);
        // the plane passes through every voxel of the staircase, so the whole plane reads 1
        assertEquals(1.0f, ESVOAmbientMode.aoValue(tree, vertex, normal, 4, 0.5f, 3), 1e-6f);
        assertEquals(1.0f, ESVOAmbientMode.aoValue(tree, vertex, normal, 64, 0.5f, 3), 1e-6f);
        assertEquals(1.0f, ESVOAmbientMode.aoValue(tree, new Vector3f(0.3f, 0.5f, 0.3f), normal, 64, 0.5f, 3), 1e-6f);
    }

    @Test
    void zeroOrFewerLevelsAreRefusedWithAMessage() {
        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> ESVOAmbientMode.aoLevel(0));
        assertTrue(e.getMessage().contains("at least 1") && e.getMessage().contains("0"), e.getMessage());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> ESVOAmbientMode.aoLevel(-3));
        assertEquals(0, ESVOAmbientMode.aoLevel(1));
        assertEquals(3, ESVOAmbientMode.aoLevel(9));
    }

    @Test
    void aFailedVertexFailsTheComputationInsteadOfLeavingAZero() throws Exception {
        var values = ESVOAmbientMode.computeInParallel(100, 4, i -> i * 0.01f);
        assertEquals(0.5f, values[50], 1e-6f);
        assertEquals(0.99f, values[99], 1e-6f);
        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> ESVOAmbientMode.computeInParallel(100, 4, i -> {
            if (i == 37) {
                throw new ArithmeticException("vertex 37");
            }
            return 1.0f;
        }));
        assertTrue(e.getMessage().contains("vertex 37"), e.getMessage());
    }
}
