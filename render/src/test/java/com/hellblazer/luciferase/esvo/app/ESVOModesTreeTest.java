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
     * 0.4, 0.61 at 0.12 and 0.81 at 0.05. The values are pinned for the wall on +x (64 samples); {@link
     * #aCreaseDarkensTowardTheWallWhicheverSideTheWallIsOn} has the other three sides. Pinned before the sampler took its azimuth
     * from the radical inverse of the index: 1.0, 0.609375, 0.546875, 0.515625.
     */
    @Test
    void aCreaseOfAFloorAndAWallDarkensTowardTheWall() {
        var tree = creaseOfFloorAndWall();
        var normal = new Vector3f(0, 0, 1);
        float at04 = ESVOAmbientMode.aoValue(tree, new Vector3f(0.1f, 0.5f, 0.38f), normal, 64, 0.5f, 3);
        float at012 = ESVOAmbientMode.aoValue(tree, new Vector3f(0.38f, 0.5f, 0.38f), normal, 64, 0.5f, 3);
        float at005 = ESVOAmbientMode.aoValue(tree, new Vector3f(0.45f, 0.5f, 0.38f), normal, 64, 0.5f, 3);
        float at001 = ESVOAmbientMode.aoValue(tree, new Vector3f(0.49f, 0.5f, 0.38f), normal, 64, 0.5f, 3);
        // 0.4 from the wall a ray reaches it within 0.5 only when it lies within 37 degrees of the x axis, and it meets the wall
        // above the floor's layer (z 0.5) only when it also rises 0.3 per unit of x or more: 3 of the 64 rays do both
        assertEquals(0.953125f, at04, 1e-6f, "0.4 from the wall: 3 of 64 rays reach the wall above the floor's layer");
        assertEquals(0.71875f, at012, 1e-6f);
        assertEquals(0.640625f, at005, 1e-6f);
        assertEquals(0.640625f, at001, 1e-6f);
        assertTrue(at005 <= at012 && at012 <= at04, "0.05: " + at005 + ", 0.12: " + at012 + ", 0.4: " + at04);
        assertTrue(at001 <= at005, "0.01: " + at001 + ", 0.05: " + at005);
        assertEquals(0.75f, ESVOAmbientMode.aoValue(tree, new Vector3f(0.38f, 0.5f, 0.38f), normal, 4, 0.5f, 3), 1e-6f);
    }

    /** A point of {@link #creaseOfFloorAndWall} turned to put the wall on +x (0), -x (1), +y (2) or -y (3) of the vertices. */
    private static Vector3f orient(Vector3f p, int orientation) {
        return switch (orientation) {
            case 0 -> new Vector3f(p.x, p.y, p.z);
            case 1 -> new Vector3f(1.0f - p.x, p.y, p.z);
            case 2 -> new Vector3f(p.y, p.x, p.z);
            default -> new Vector3f(p.y, 1.0f - p.x, p.z);
        };
    }

    private static final String[] WALL_SIDES = { "+x", "-x", "+y", "-y" };

    /** The crease with the wall on one side: the floor and the wall of {@link #creaseOfFloorAndWall}, turned. */
    private static ESVOTraversal.Tree creaseWithWall(int orientation) {
        var points = new java.util.ArrayList<Vector3f>();
        for (int x = 0; x < 8; x++) {
            for (int y = 0; y < 8; y++) {
                points.add(orient(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, 0.4f), orientation));
            }
        }
        for (int y = 0; y < 8; y++) {
            for (int z = 4; z < 8; z++) {
                points.add(orient(new Vector3f(0.5625f, (y + 0.5f) / 8, (z + 0.5f) / 8), orientation));
            }
        }
        return ESVOAmbientMode.buildTree(points, 3);
    }

    /** The values at 0.4, 0.12, 0.05 and 0.01 from the wall of a crease with the wall on one side, 64 samples, radius 0.5. */
    private static float[] creaseValues(int orientation) {
        var tree = creaseWithWall(orientation);
        var normal = new Vector3f(0, 0, 1);
        float[] xs = { 0.1f, 0.38f, 0.45f, 0.49f };
        var values = new float[4];
        for (int k = 0; k < 4; k++) {
            values[k] = ESVOAmbientMode.aoValue(tree, orient(new Vector3f(xs[k], 0.5f, 0.38f), orientation), normal, 64, 0.5f, 3);
        }
        return values;
    }

    /**
     * The wall on any of the four sides: the value falls toward the wall for each, and the four agree. With the sampler that
     * took the azimuth and the elevation both from the sample's index, the rays lay on one spiral, and the value for the wall
     * on -y read 0.891, 0.609, 0.797 and 0.859 (lighter toward the wall) where the wall on +x read 1.0, 0.609, 0.547, 0.516.
     * Now the four read 0.953, 0.719, 0.641, 0.641 (+x), 0.953, 0.703, 0.656, 0.609 (-x), 0.953, 0.703, 0.641, 0.641 (+y) and
     * 0.953, 0.734, 0.641, 0.641 (-y).
     */
    @Test
    void aCreaseDarkensTowardTheWallWhicheverSideTheWallIsOn() {
        float[][] values = new float[4][];
        for (int o = 0; o < 4; o++) {
            values[o] = creaseValues(o);
            var v = values[o];
            String shown = WALL_SIDES[o] + ": " + java.util.Arrays.toString(v);
            assertTrue(v[3] <= v[2] && v[2] <= v[1] && v[1] <= v[0], "the value falls toward the wall, wall on " + shown);
        }
        for (int k = 0; k < 4; k++) {
            for (int o = 1; o < 4; o++) {
                assertEquals(values[0][k], values[o][k], CREASE_ORIENTATION_TOLERANCE,
                             "distance " + k + ": the wall on " + WALL_SIDES[o] + " against the wall on +x");
            }
        }
    }

    /** The values of the four orientations agree to this much at 64 samples (2.5 rays of 64; they differ by 2 rays at most). */
    private static final float CREASE_ORIENTATION_TOLERANCE = 0.04f;

    /**
     * The samples cover the hemisphere: at 64 samples, around each of three normals, every one of eight azimuth sectors has
     * rays below and above 45 degrees from the tangent plane (dot with the normal under and over 0.7), and the mean of the
     * directions (cosine-weighted already) lies along the normal: its component along the normal is 2/3 and each of its
     * components across the normal is 0. With the azimuth a function of the index that rose with the elevation, a sector held
     * only the low rays or only the high ones, and the mean leaned 0.12 across the normal.
     */
    @Test
    void theSamplesCoverTheHemisphereAndTheirMeanIsAlongTheNormal() {
        var normals = new Vector3f[] { new Vector3f(0, 0, 1), new Vector3f(0.6f, 0.0f, 0.8f), new Vector3f(-0.48f, 0.6f, -0.64f) };
        for (var normal : normals) {
            var tangent = new Vector3f();
            tangent.cross(normal, Math.abs(normal.x) < 0.9f ? new Vector3f(1, 0, 0) : new Vector3f(0, 1, 0));
            tangent.normalize();
            var bitangent = new Vector3f();
            bitangent.cross(normal, tangent);
            int[][] sectors = new int[8][2];
            var mean = new Vector3f();
            int samples = 64;
            for (int i = 0; i < samples; i++) {
                var d = ESVOAmbientMode.hemisphereRay(normal, i, samples);
                float along = d.dot(normal);
                assertTrue(along > 0, "above the tangent plane, sample " + i);
                assertEquals(1.0f, d.length(), 1e-5f);
                double azimuth = Math.atan2(d.dot(bitangent), d.dot(tangent));
                int sector = (int) Math.floor((azimuth + Math.PI) / (Math.PI / 4));
                sectors[Math.min(7, sector)][along < 0.7f ? 0 : 1]++;
                mean.add(d);
            }
            mean.scale(1.0f / samples);
            for (int sector = 0; sector < 8; sector++) {
                assertTrue(sectors[sector][0] >= 1 && sectors[sector][1] >= 1,
                           "sector " + sector + " holds " + sectors[sector][0] + " low and " + sectors[sector][1] + " high rays, normal " + normal);
            }
            assertEquals(2.0f / 3.0f, mean.dot(normal), 0.01f, "mean along the normal " + normal);
            assertEquals(0.0f, mean.dot(tangent), 0.02f, "mean across the normal " + normal);
            assertEquals(0.0f, mean.dot(bitangent), 0.02f, "mean across the normal " + normal);
        }
    }

    /**
     * A step one voxel high: the floor (z in [0.375, 0.5)) with a second layer (z in [0.5, 0.625)) over x from 0.5, turned to
     * each of the four sides. The plane through a vertex of the lower floor does not pass through a voxel of the upper layer,
     * whether the vertex is at the bottom of its voxel (z = 0.38) or at the top (0.49, 0.01 from the layer), so the step's
     * voxels count. The same floor without the step reads 1. Pinned for the step on +x at the bottom of the voxel: 0.625 (it was
     * 0.578125 before the sampler changed); at the bottom of the voxel the four sides read 0.625 (+x), 0.625 (-x), 0.640625 (+y) and 0.609375 (-y), and at the top 0.703125, 0.703125, 0.6875 and 0.6875.
     */
    @Test
    void aStepOneVoxelHighOccludes() {
        for (int o = 0; o < 4; o++) {
            var floor = new java.util.ArrayList<Vector3f>();
            for (int x = 0; x < 8; x++) {
                for (int y = 0; y < 8; y++) {
                    floor.add(orient(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, 0.4f), o));
                }
            }
            var withStep = new java.util.ArrayList<>(floor);
            for (int x = 4; x < 8; x++) {
                for (int y = 0; y < 8; y++) {
                    withStep.add(orient(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, 0.55f), o));   // the step, z in [0.5, 0.625)
                }
            }
            var flat = ESVOAmbientMode.buildTree(floor, 3);
            var stepped = ESVOAmbientMode.buildTree(withStep, 3);
            var normal = new Vector3f(0, 0, 1);
            for (float z : new float[] {0.38f, 0.49f}) {
                var vertex = orient(new Vector3f(0.45f, 0.5f, z), o);
                assertEquals(1.0f, ESVOAmbientMode.aoValue(flat, vertex, normal, 64, 0.5f, 3), 1e-6f, "no step, step side " + WALL_SIDES[o] + ", z " + z);
                float value = ESVOAmbientMode.aoValue(stepped, vertex, normal, 64, 0.5f, 3);
                assertTrue(value <= 0.75f, "the step occludes a quarter or more of the hemisphere, step on " + WALL_SIDES[o] + ", z " + z + ": " + value);
            }
        }
        var floor = new java.util.ArrayList<Vector3f>();
        var withStep = new java.util.ArrayList<Vector3f>();
        for (int x = 0; x < 8; x++) {
            for (int y = 0; y < 8; y++) {
                floor.add(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, 0.4f));
                if (x >= 4) {
                    withStep.add(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, 0.55f));
                }
            }
        }
        withStep.addAll(floor);
        var stepped = ESVOAmbientMode.buildTree(withStep, 3);
        assertEquals(0.625f, ESVOAmbientMode.aoValue(stepped, new Vector3f(0.45f, 0.5f, 0.38f), new Vector3f(0, 0, 1), 64, 0.5f, 3), 1e-6f);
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

    /**
     * The tilted plane of {@link #aTiltedPlaneIsPinned} with a second sheet of voxels two steps above it (z = x + 2, whose
     * centres lie 0.177 from the vertex's plane along the normal, 0.088 beyond the 0.0896 the plane reaches). The bare plane
     * reads 1.0 under the rule that ignored a hit less than a voxel diagonal (0.2165) above the plane and under the rule of the
     * voxel the plane passes through alike, so {@link #aTiltedPlaneIsPinned} cannot tell them apart. With the sheet, the distance
     * rule skipped the hits within 0.2165 of the plane and read 0.78125; the rule that asks whether the plane passes through
     * the voxel counts them: 0.0625.
     */
    @Test
    void aSheetTwoStepsAboveATiltedPlaneOccludesItWhichADistanceRuleDidNotSee() {
        var points = new java.util.ArrayList<Vector3f>();
        for (int x = 0; x < 8; x++) {
            for (int y = 0; y < 8; y++) {
                points.add(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, (x + 0.5f) / 8));
                if (x <= 5) {
                    points.add(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, (x + 2.5f) / 8));
                }
            }
        }
        var tree = ESVOAmbientMode.buildTree(points, 3);
        var vertex = new Vector3f(0.5f, 0.5f, 0.5f);
        var normal = new Vector3f(-0.70710678f, 0, 0.70710678f);
        float value = ESVOAmbientMode.aoValue(tree, vertex, normal, 64, 0.5f, 3);
        assertEquals(SHEET_VALUE, value, 1e-6f);
        assertTrue(value < 0.5f, "the sheet covers most of the hemisphere: " + value);
    }

    private static final float SHEET_VALUE = 0.0625f;

    /** The floor of {@link #flatPlane} and a pillar of one voxel at x, y in [0.5, 0.625) rising {@code layers} voxels from z = 0.375. */
    private static ESVOTraversal.Tree floorWithPillar(int layers) {
        var points = new java.util.ArrayList<Vector3f>();
        for (int x = 0; x < 8; x++) {
            for (int y = 0; y < 8; y++) {
                points.add(new Vector3f((x + 0.5f) / 8, (y + 0.5f) / 8, 0.4f));
            }
        }
        for (int z = 3; z < 3 + layers; z++) {
            points.add(new Vector3f(0.5625f, 0.5625f, (z + 0.5f) / 8));
        }
        return ESVOAmbientMode.buildTree(points, 3);
    }

    /**
     * A pillar that stands on the floor occludes from its second layer. The floor's layer is z in [0.375, 0.5); the plane
     * through a vertex of the floor passes through the pillar's base voxel (it is in that layer) and the rule skips it, so a
     * pillar of one voxel reads 1.0 (the limit of the rule: a wall whose only voxel in reach is its base in the floor's own
     * layer is not seen). With a second voxel, whose centre is 0.125 above the plane and so out of its reach, the pillar
     * counts (0.859375 for two layers, 0.84375 for four; the distance rule read 1.0 for two). The vertex is 0.04 from the pillar, on its -x side, where the pillar covers about a seventh of the hemisphere.
     */
    @Test
    void aPillarOnTheFloorOccludesFromItsSecondLayerAndNotFromItsBase() {
        var vertex = new Vector3f(0.46f, 0.5625f, 0.38f);
        var normal = new Vector3f(0, 0, 1);
        assertEquals(1.0f, ESVOAmbientMode.aoValue(floorWithPillar(1), vertex, normal, 64, 0.5f, 3), 1e-6f, "the base alone, in the floor's layer");
        float two = ESVOAmbientMode.aoValue(floorWithPillar(2), vertex, normal, 64, 0.5f, 3);
        float four = ESVOAmbientMode.aoValue(floorWithPillar(4), vertex, normal, 64, 0.5f, 3);
        assertEquals(PILLAR_TWO, two, 1e-6f);
        assertEquals(PILLAR_FOUR, four, 1e-6f);
        assertTrue(two < 1.0f && four <= two, "two layers " + two + ", four " + four);
    }

    private static final float PILLAR_TWO = 0.859375f, PILLAR_FOUR = 0.84375f;

    /** A vertex on a convex sphere is fully lit: the sphere lies below every tangent plane, so no voxel the plane misses is above it. */
    @Test
    void aVertexOnAConvexSphereReadsOne() {
        var points = new java.util.ArrayList<Vector3f>();
        var centre = new Vector3f(0.5f, 0.5f, 0.5f);
        float radius = 0.3f;
        var directions = new java.util.ArrayList<Vector3f>();
        for (int i = 0; i < 4000; i++) {
            // a Fibonacci spiral over the sphere
            double z = 1.0 - 2.0 * (i + 0.5) / 4000, r = Math.sqrt(1.0 - z * z), a = i * 2.399963229728653;
            directions.add(new Vector3f((float) (r * Math.cos(a)), (float) (r * Math.sin(a)), (float) z));
        }
        for (var d : directions) {
            points.add(new Vector3f(centre.x + radius * d.x, centre.y + radius * d.y, centre.z + radius * d.z));
        }
        var tree = ESVOAmbientMode.buildTree(points, 3);
        for (int i = 0; i < 4000; i += 97) {
            var d = directions.get(i);
            var vertex = new Vector3f(centre.x + radius * d.x, centre.y + radius * d.y, centre.z + radius * d.z);
            assertEquals(1.0f, ESVOAmbientMode.aoValue(tree, vertex, d, 64, 0.5f, 3), 1e-6f, "vertex " + i + " at " + vertex);
        }
    }

    /** A normal of no length, or not a number, has no hemisphere: the value would read open or occluded whatever it were. */
    @Test
    void aNormalOfNoLengthOrNotANumberIsRefused() {
        var tree = flatPlane();
        var vertex = new Vector3f(0.5f, 0.5f, 0.38f);
        for (var normal : new Vector3f[] { new Vector3f(0, 0, 0), new Vector3f(Float.NaN, 0, 1), new Vector3f(0, Float.POSITIVE_INFINITY, 0),
                                           new Vector3f(1e-30f, 0, 0) }) {
            var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                                                                  () -> ESVOAmbientMode.aoValue(tree, vertex, normal, 64, 0.5f, 3), "normal " + normal);
            assertTrue(e.getMessage().contains("normal"), e.getMessage());
        }
        // a normal that is not of unit length is the direction it points in
        assertEquals(1.0f, ESVOAmbientMode.aoValue(tree, vertex, new Vector3f(0, 0, 5), 64, 0.5f, 3), 1e-6f);
        assertEquals(0.953125f, ESVOAmbientMode.aoValue(creaseOfFloorAndWall(), new Vector3f(0.1f, 0.5f, 0.38f), new Vector3f(0, 0, 0.25f), 64, 0.5f, 3), 1e-6f);
    }

    /**
     * A vertex whose normal has zero length is skipped, not fatal (owner decision of 2026-12-22): the bake goes on, the vertex
     * gets 1.0, the count is in the result, in the output file's header and in the line the command prints. The mesh is a
     * floor of two triangles with unit normals and a fifth vertex whose normal in the file is "vn 0 0 0". Before, that vertex
     * failed the whole bake and no output was written.
     */
    @Test
    void aVertexWithAZeroLengthNormalIsSkippedAndCountedAndTheBakeGoesOn(@TempDir Path dir) throws Exception {
        var obj = dir.resolve("floor.obj");
        java.nio.file.Files.writeString(obj, """
            v 0.2 0.2 0.5
            v 0.8 0.2 0.5
            v 0.8 0.8 0.5
            v 0.2 0.8 0.5
            v 0.5 0.5 0.9
            vt 0 0
            vn 0 0 1
            vn 0 0 1
            vn 0 0 1
            vn 0 0 1
            vn 0 0 0
            f 1/1/1 2/1/2 3/1/3
            f 1/1/1 3/1/3 4/1/4
            """);
        var out = dir.resolve("floor_ao.txt");
        var config = new ESVOCommandLine.Config();
        config.inputFile = obj.toString();
        config.outputFile = out.toString();
        config.aoSamples = 16;
        config.aoRadius = 0.3f;
        config.numLevels = 4;
        config.maxThreads = 2;

        var printed = new java.io.ByteArrayOutputStream();
        var before = System.out;
        System.setOut(new java.io.PrintStream(printed, true));
        try {
            ESVOAmbientMode.runAmbient(config);
        } finally {
            System.setOut(before);
        }

        assertTrue(java.nio.file.Files.exists(out), "the bake wrote its output:\n" + printed);
        var lines = java.nio.file.Files.readAllLines(out);
        var vertexLines = lines.stream().filter(l -> l.startsWith("v ")).toList();
        assertEquals(5, vertexLines.size(), "every vertex has a value");
        assertTrue(vertexLines.get(4).endsWith("1.000000"), "the skipped vertex is unoccluded: " + vertexLines.get(4));
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("# Skipped vertices: 1")), "the file says how many were skipped: " + lines);
        assertTrue(printed.toString().contains("Skipped vertices: 1"), "the command prints the count:\n" + printed);
    }

    /** The bake counts each skipped vertex and still refuses a normal that is not a number, naming the vertex. */
    @Test
    void theBakeCountsZeroLengthNormalsAndRefusesANormalThatIsNotANumber() throws Exception {
        var tree = flatPlane();
        var vertices = List.of(new Vector3f(0.5f, 0.5f, 0.38f), new Vector3f(0.4f, 0.5f, 0.38f), new Vector3f(0.6f, 0.5f, 0.38f));
        var normals = List.of(new Vector3f(0, 0, 1), new Vector3f(0, 0, 0), new Vector3f(0, 0, 0));
        var bake = ESVOAmbientMode.bake(tree, vertices, normals, 8, 0.5f, 3, 2);
        assertEquals(2, bake.skippedVertices());
        assertEquals(1.0f, bake.values()[1], 0.0f);
        assertEquals(1.0f, bake.values()[2], 0.0f);
        assertEquals(ESVOAmbientMode.aoValue(tree, vertices.get(0), normals.get(0), 8, 0.5f, 3), bake.values()[0], 0.0f,
                     "a vertex with a normal is computed as before");

        var nan = List.of(new Vector3f(0, 0, 1), new Vector3f(Float.NaN, 0, 0), new Vector3f(0, 0, 0));
        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> ESVOAmbientMode.bake(tree, vertices, nan, 8, 0.5f, 3, 2));
        assertTrue(e.getMessage().contains("vertex 1"), e.getMessage());
        assertEquals("Skipped vertices: 0", ESVOAmbientMode.skippedMessage(0));
        assertTrue(ESVOAmbientMode.skippedMessage(3).startsWith("Skipped vertices: 3 "), ESVOAmbientMode.skippedMessage(3));
    }

    /**
     * Normals computed from the mesh (the file has none): a degenerate triangle has no normal and adds none, so a vertex it
     * shares with good triangles gets their normal, and a vertex only a degenerate triangle uses has zero length and is skipped.
     * Before, the degenerate triangle's NaN normal went into every vertex it touched and failed the bake.
     */
    @Test
    void aDegenerateTriangleDoesNotSpoilTheNormalsOfTheVerticesItSharesWithGoodOnes(@TempDir Path dir) throws Exception {
        var obj = dir.resolve("degenerate.obj");
        java.nio.file.Files.writeString(obj, """
            v 0.2 0.2 0.5
            v 0.8 0.2 0.5
            v 0.8 0.8 0.5
            v 0.2 0.8 0.5
            v 0.5 0.2 0.5
            vt 0 0
            f 1/1 2/1 3/1
            f 1/1 3/1 4/1
            f 1/1 2/1 5/1
            """);
        var out = dir.resolve("degenerate_ao.txt");
        var config = new ESVOCommandLine.Config();
        config.inputFile = obj.toString();
        config.outputFile = out.toString();
        config.aoSamples = 16;
        config.aoRadius = 0.3f;
        config.numLevels = 4;
        config.maxThreads = 2;

        var bake = ESVOAmbientMode.computeAmbient(config);

        // vertex 5 (index 4) lies on the edge 1-2 and only the degenerate triangle 1-2-5 uses it: zero normal, skipped. Vertices
        // 1 and 2 are also in good triangles and are computed.
        assertEquals(1, bake.skippedVertices());
        assertEquals(5, bake.values().length);
        assertEquals(1.0f, bake.values()[4], 0.0f);
        assertTrue(java.nio.file.Files.readAllLines(out).stream().anyMatch(l -> l.startsWith("# Skipped vertices: 1")));
    }

    /** A finite normal too large to square is not "zero, not a number or infinite": the message says what it is. */
    @Test
    void aLargeFiniteNormalWhoseSquareOverflowsGetsAMessageThatSaysSo() {
        var tree = flatPlane();
        var vertex = new Vector3f(0.5f, 0.5f, 0.38f);
        var large = new Vector3f(1e30f, 0, 0);
        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> ESVOAmbientMode.aoValue(tree, vertex, large, 8, 0.5f, 3));
        assertTrue(e.getMessage().contains("overflow") && !e.getMessage().contains("zero"), e.getMessage());
        // not a number or infinite keeps its message
        var nan = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                                                                () -> ESVOAmbientMode.aoValue(tree, vertex, new Vector3f(Float.NaN, 0, 1), 8, 0.5f, 3));
        assertTrue(nan.getMessage().contains("not a number or infinite"), nan.getMessage());
        // the bake does not skip it: it is not a zero normal
        var failed = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> ESVOAmbientMode.bake(tree, List.of(vertex), List.of(large), 8, 0.5f, 3, 1));
        assertTrue(failed.getMessage().contains("overflow"), failed.getMessage());
        // the threshold: a length under 1e-6 is zero (skipped), 1e-6 and over has a direction
        assertTrue(ESVOAmbientMode.hasZeroLength(new Vector3f(9e-7f, 0, 0)));
        assertFalse(ESVOAmbientMode.hasZeroLength(new Vector3f(1.1e-6f, 0, 0)));
    }

    /** The vertex with no usable normal is named in the failure, and the computation stops: there is no value to write for it. */
    @Test
    void aVertexWithoutAUsableNormalFailsTheComputationNamingIt() {
        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> ESVOAmbientMode.computeInParallel(10, 2, i -> {
            if (i == 7) {
                return ESVOAmbientMode.aoValue(flatPlane(), new Vector3f(0.5f, 0.5f, 0.38f), new Vector3f(Float.NaN, 0, 0), 4, 0.5f, 3);
            }
            return 1.0f;
        }));
        assertTrue(e.getMessage().contains("normal"), e.getMessage());
    }

    /**
     * Two limits of the rule, pinned as they behave. A vertex is judged by the plane through it, perpendicular to its normal,
     * so the normal decides which voxels are its own surface.
     * <p>A vertex at the crease of a floor and a wall, with the floor's normal, reads 0.656 (at the floor's top, 0.001 from the
     * wall's face); with the average of the floor's and the wall's normals, which a mesh gives a vertex both share, the plane
     * passes through the first voxels of the wall and of the floor, they are skipped, and it reads 0.75: lighter, where the
     * crease is the darkest place.
     * <p>The inside of a curved shell: the voxels of the shell beside the vertex lie below the plane on the side of the
     * vertex's own surface only for a flat surface; on a concave one they curve up out of the plane's reach and count as
     * occluders. Vertices on the inside of a sphere of radius 0.35 (voxels of 1/8, rays of 0.5) read 0.05 to 0.31, mean 0.21.
     */
    @Test
    void theLimitsOfTheRuleAreAnAveragedNormalAtACreaseAndTheInsideOfACurvedShell() {
        var tree = creaseOfFloorAndWall();
        float r = 0.70710678f;
        var corner = new Vector3f(0.499f, 0.5f, 0.499f);
        float floorNormal = ESVOAmbientMode.aoValue(tree, corner, new Vector3f(0, 0, 1), 64, 0.5f, 3);
        float averaged = ESVOAmbientMode.aoValue(tree, corner, new Vector3f(-r, 0, r), 64, 0.5f, 3);
        assertEquals(0.65625f, floorNormal, 1e-6f);
        assertEquals(0.75f, averaged, 1e-6f);

        var points = new java.util.ArrayList<Vector3f>();
        var directions = new java.util.ArrayList<Vector3f>();
        for (int i = 0; i < 6000; i++) {
            double z = 1.0 - 2.0 * (i + 0.5) / 6000, ring = Math.sqrt(1.0 - z * z), azimuth = i * 2.399963229728653;
            var d = new Vector3f((float) (ring * Math.cos(azimuth)), (float) (ring * Math.sin(azimuth)), (float) z);
            directions.add(d);
            points.add(new Vector3f(0.5f + 0.35f * d.x, 0.5f + 0.35f * d.y, 0.5f + 0.35f * d.z));
        }
        var shell = ESVOAmbientMode.buildTree(points, 3);
        float sum = 0, min = Float.MAX_VALUE, max = -1.0f;
        int count = 0;
        for (int i = 0; i < 6000; i += 61) {
            var d = directions.get(i);
            var vertex = new Vector3f(0.5f + 0.35f * d.x, 0.5f + 0.35f * d.y, 0.5f + 0.35f * d.z);
            float value = ESVOAmbientMode.aoValue(shell, vertex, new Vector3f(-d.x, -d.y, -d.z), 64, 0.5f, 3);
            sum += value;
            min = Math.min(min, value);
            max = Math.max(max, value);
            count++;
        }
        assertEquals(0.046875f, min, 1e-6f);
        assertEquals(0.3125f, max, 1e-6f);
        assertEquals(0.214f, sum / count, 0.005f);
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
    /** The ambient mode's output is read back as numbers, so it has a decimal point under any default locale. */
    @Test
    void ambientOutputUsesADecimalPointUnderACommaLocale(@TempDir Path dir) throws Exception {
        var obj = dir.resolve("triangle.obj");
        java.nio.file.Files.writeString(obj, """
            v 0.25 0.25 0.5
            v 0.75 0.25 0.5
            v 0.25 0.75 0.5
            vt 0 0
            f 1/1 2/1 3/1
            """);
        var out = dir.resolve("triangle_ao.txt");
        var config = new ESVOCommandLine.Config();
        config.inputFile = obj.toString();
        config.outputFile = out.toString();
        config.aoSamples = 4;
        config.numLevels = 4;
        config.maxThreads = 1;

        var previous = java.util.Locale.getDefault();
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY);
            ESVOAmbientMode.computeAmbient(config);
        } finally {
            java.util.Locale.setDefault(previous);
        }

        var vertices = java.nio.file.Files.readAllLines(out).stream().filter(line -> line.startsWith("v ")).toList();
        assertEquals(3, vertices.size());
        var first = vertices.get(0).split(" ");
        assertEquals(5, first.length, vertices.get(0));
        assertEquals("0.250000", first[1]);
        assertEquals("0.250000", first[2]);
        assertEquals("0.500000", first[3]);
        Float.parseFloat(first[4]);
    }
    /** Two triangles of a floor, the face lines as given, and what follows them. */
    private static float[] bakeFloor(Path dir, String name, String normalsAndFaces) throws Exception {
        var obj = dir.resolve(name + ".obj");
        java.nio.file.Files.writeString(obj, """
            v 0.2 0.2 0.5
            v 0.8 0.2 0.5
            v 0.8 0.8 0.5
            v 0.2 0.8 0.5
            """ + normalsAndFaces);
        var config = new ESVOCommandLine.Config();
        config.inputFile = obj.toString();
        config.outputFile = dir.resolve(name + "_ao.txt").toString();
        config.aoSamples = 16;
        config.aoRadius = 0.3f;
        config.numLevels = 4;
        config.maxThreads = 2;
        var bake = ESVOAmbientMode.computeAmbient(config);
        assertEquals(0, bake.skippedVertices(), name);
        return bake.values();
    }

    /** One normal shared by every corner is the file most exporters write (Luciferase-nojc7: it crashed the bake). */
    @Test
    void oneNormalSharedByEveryVertexBakes(@TempDir Path dir) throws Exception {
        var each = bakeFloor(dir, "each", """
            vn 0 0 1
            vn 0 0 1
            vn 0 0 1
            vn 0 0 1
            f 1//1 2//2 3//3
            f 1//1 3//3 4//4
            """);
        var shared = bakeFloor(dir, "shared", """
            vn 0 0 1
            f 1//1 2//1 3//1
            f 1//1 3//1 4//1
            """);
        assertEquals(4, shared.length);
        org.junit.jupiter.api.Assertions.assertArrayEquals(each, shared);
    }

    /** Faces without normals or texture coordinates bake with normals from the geometry, which point the same way. */
    @Test
    void bareFacesBakeWithNormalsFromTheGeometry(@TempDir Path dir) throws Exception {
        var stated = bakeFloor(dir, "stated", """
            vn 0 0 1
            f 1//1 2//1 3//1
            f 1//1 3//1 4//1
            """);
        var bare = bakeFloor(dir, "bare", """
            f 1 2 3
            f 1 3 4
            """);
        org.junit.jupiter.api.Assertions.assertArrayEquals(stated, bare);
    }

    /** The normal of a vertex is the mean direction of the different normals its corners name. */
    @Test
    void aVertexWithSeveralNormalsGetsTheirMeanDirection() {
        // normals: +z, +x twice as long, -z, +z again (the same value as the first)
        var normals = new float[] { 0, 0, 1, 2, 0, 0, 0, 0, -1, 0, 0, 1 };
        // corners as point, normal, texture coordinate; vertex 3 is used by none
        var faces = new int[] { 0, 0, 0, 1, 1, 0, 2, 0, 0,
                                0, 1, 0, 1, 1, 0, 2, 2, 0,
                                0, 3, 0, 1, 1, 0, 2, 0, 0 };
        var result = ESVOAmbientMode.vertexNormals(4, faces, normals);
        var half = (float) Math.sqrt(0.5);
        assertEquals(new Vector3f(half, 0, half), result.get(0), "+z and +x weigh the same whatever their lengths");
        assertEquals(new Vector3f(2, 0, 0), result.get(1), "one normal is kept as written");
        assertEquals(new Vector3f(0, 0, 0), result.get(2), "+z and -z cancel");
        assertEquals(new Vector3f(0, 0, 0), result.get(3), "no face, no normal");
    }
}
