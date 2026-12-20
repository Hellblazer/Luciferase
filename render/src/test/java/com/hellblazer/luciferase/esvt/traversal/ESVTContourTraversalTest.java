/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Vector3f;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The CPU reader against contours in the anchor frame (Luciferase-r8jrw).
 *
 * <p>The frame tests use a hand-built two-node structure so the leaf's geometry is exactly what the traversal
 * rebuilds: a type-0 root with one leaf child at a chosen Morton index. The child cells have different anchors
 * (Morton 0 sits at the origin, the others do not), so a reader that measures from the world origin instead of the
 * anchor, or scales by the parent's size instead of the child's, puts the plane in the wrong place for every child
 * but the first.
 */
class ESVTContourTraversalTest {

    /** Position quantum is 0.75 in normal units (|n| about 31) and the leaf is 0.5 across: 0.012 in world units. */
    private static final float TOLERANCE = 0.015f;

    private record Leaf(ESVTNodeUnified[] nodes, int[] contours, float[] verts, float anchorY, float size) {
        float planeY() {
            return anchorY + ContourFixtures.LEAF_PLANE * size;
        }
    }

    /** A type-0 root holding one leaf child at {@code morton}, carrying a horizontal plane or not. */
    private static Leaf leafWithHorizontalPlane(int morton, boolean withContour) {
        var data = ContourFixtures.leafWithHorizontalPlane(morton, withContour);
        var verts = ContourFixtures.leafVertices(morton);
        float anchorY = Math.min(Math.min(verts[1], verts[4]), Math.min(verts[7], verts[10]));
        float size = Math.max(Math.max(verts[0], verts[3]), Math.max(verts[6], verts[9]))
                     - Math.min(Math.min(verts[0], verts[3]), Math.min(verts[6], verts[9]));
        return new Leaf(data.nodes(), data.contours(), verts, anchorY, size);
    }

    /** Point inside the leaf tetrahedron from barycentric weights drawn from {@code random}. */
    private static float[] pointInside(float[] verts, Random random) {
        float a = random.nextFloat(), b = random.nextFloat(), c = random.nextFloat(), d = random.nextFloat();
        float sum = a + b + c + d;
        a /= sum;
        b /= sum;
        c /= sum;
        d /= sum;
        return new float[] { a * verts[0] + b * verts[3] + c * verts[6] + d * verts[9],
                             a * verts[1] + b * verts[4] + c * verts[7] + d * verts[10],
                             a * verts[2] + b * verts[5] + c * verts[8] + d * verts[11] };
    }

    /** The y range of the plain leaf along the vertical line at (x, z): {low, high}, or null when it misses. */
    private static float[] column(ESVTTraversal traversal, Leaf plain, float x, float z) {
        var down = traversal.castRay(new ESVTRay(x, 1.5f, z, 0, -1, 0), plain.nodes, null, 0);
        var up = traversal.castRay(new ESVTRay(x, -0.5f, z, 0, 1, 0), plain.nodes, null, 0);
        if (!down.hit || !up.hit) {
            return null;
        }
        return new float[] { -0.5f + up.t, 1.5f - down.t };
    }

    @ParameterizedTest(name = "leaf at Morton index {0}")
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5, 6, 7 })
    void contourPlaneIsMeasuredFromTheLeafAnchorInLeafSizeUnits(int morton) {
        var contoured = leafWithHorizontalPlane(morton, true);
        var plain = leafWithHorizontalPlane(morton, false);
        assertEquals(0.5f, contoured.size, 1e-6f, "a child of the root spans half the unit cube");
        var traversal = new ESVTTraversal();
        var random = new Random(1000 + morton);
        float plane = contoured.planeY();

        int refined = 0, kept = 0;
        for (int i = 0; i < 400; i++) {
            var p = pointInside(contoured.verts, random);
            var range = column(traversal, plain, p[0], p[2]);
            assertNotNull(range, "a column through a point of the leaf must cross it");
            float top = 1.5f;
            var uncontouredHit = traversal.castRay(new ESVTRay(p[0], top, p[2], 0, -1, 0), plain.nodes, null, 0);
            var contouredHit = traversal.castRay(new ESVTRay(p[0], top, p[2], 0, -1, 0), contoured.nodes, contoured.contours, 0);
            assertTrue(contouredHit.hit, "the contour must not lose a hit");
            float yPlain = top - uncontouredHit.t;
            float yContour = top - contouredHit.t;
            if (plane > range[0] + 2 * TOLERANCE && plane < range[1] - 2 * TOLERANCE) {
                // The plane is inside the leaf below the face the plain traversal stops at: the contour reaches it
                assertEquals(plane, yContour, TOLERANCE, "contoured hit must sit on the plane at x,z=" + p[0] + "," + p[2]);
                assertTrue(Math.abs(yContour - plane) < Math.abs(yPlain - plane), "contoured hit must be closer");
                refined++;
            } else if (plane < range[0] - 2 * TOLERANCE || plane > range[1] + 2 * TOLERANCE) {
                // The plane is not on this ray's path through the leaf
                assertEquals(yPlain, yContour, 1e-5f, "a plane outside the ray's span in the leaf changes nothing");
                kept++;
            }
        }
        assertTrue(refined >= 20, "the test must exercise refinement, got " + refined);
        assertTrue(kept >= 5, "the test must exercise unrefined columns, got " + kept);
    }

    @Test
    void contourNormalOnTheHitFacesTheRay() {
        var contoured = leafWithHorizontalPlane(1, true);
        var plain = leafWithHorizontalPlane(1, false);
        var random = new Random(7);
        var traversal = new ESVTTraversal();
        float plane = contoured.planeY();
        int checked = 0;
        for (int i = 0; i < 200; i++) {
            var p = pointInside(contoured.verts, random);
            var range = column(traversal, plain, p[0], p[2]);
            if (range == null || plane < range[0] + 2 * TOLERANCE || plane > range[1] - 2 * TOLERANCE) {
                continue;
            }
            var hit = traversal.castRay(new ESVTRay(p[0], 1.5f, p[2], 0, -1, 0), contoured.nodes, contoured.contours, 0);
            assertTrue(hit.hit);
            assertNotNull(hit.normal, "a refined hit carries the contour normal");
            assertEquals(1.0f, hit.normal.length(), 1e-4f);
            assertTrue(hit.normal.y > 0.98f, "downward ray meets an upward-facing plane: " + hit.normal);
            checked++;
        }
        assertTrue(checked >= 20, "got " + checked);
    }

    /**
     * Over structures built from voxels, a contour never makes a ray miss that the plain structure hits. The
     * plain and contoured trees have the same nodes; only the contours differ. A ray parallel to a contour plane
     * can pass beside the surface, but a random direction is parallel with probability zero.
     */
    @Test
    void contoursNeverTurnABuilderHitIntoAMiss() {
        var fx = new ContourFixtures(64);
        var scenes = new java.util.ArrayList<java.util.List<com.hellblazer.luciferase.geometry.Point3i>>();
        scenes.add(ContourFixtures.block(16, 48, 16, 48, 12, 30));
        scenes.add(ContourFixtures.sphere(32, 32, 32, 14f));
        var traversal = new ESVTTraversal();
        int hits = 0, moved = 0;
        for (var voxels : scenes) {
            var data = new ESVTBuilder().buildFromVoxels(voxels, 5, 64);
            assertTrue(data.hasContours());
            var random = new Random(2026);
            for (int i = 0; i < 3000; i++) {
                var origin = new float[] { 0.5f + 0.6f * (random.nextFloat() - 0.5f), 1.6f, 0.5f + 0.6f * (random.nextFloat() - 0.5f) };
                var target = new float[] { fx.unit(32) + (random.nextFloat() - 0.5f) * 0.3f, fx.unit(28) + (random.nextFloat() - 0.5f) * 0.2f,
                                           fx.unit(32) + (random.nextFloat() - 0.5f) * 0.3f };
                var dir = new Vector3f(target[0] - origin[0], target[1] - origin[1], target[2] - origin[2]);
                dir.normalize();
                var plain = traversal.castRay(new ESVTRay(origin[0], origin[1], origin[2], dir.x, dir.y, dir.z),
                                              data.nodes(), null, data.farPointers(), 0);
                var contoured = traversal.castRay(new ESVTRay(origin[0], origin[1], origin[2], dir.x, dir.y, dir.z),
                                                  data.nodes(), data.contours(), data.farPointers(), 0);
                if (plain.hit) {
                    hits++;
                    assertTrue(contoured.hit, "contour lost a hit at ray " + i);
                    if (Math.abs(contoured.t - plain.t) > 1e-5f) {
                        moved++;
                    }
                }
            }
        }
        assertTrue(hits > 100, "scene must be hit by many rays, got " + hits);
        assertTrue(moved > 0, "contours must change at least one hit, or this test checks nothing");
    }
}
