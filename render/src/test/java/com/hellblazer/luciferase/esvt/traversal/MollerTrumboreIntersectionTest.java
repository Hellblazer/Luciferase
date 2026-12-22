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

import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The ray-tetrahedron test's rule for a ray that starts inside the tetrahedron (Luciferase-r8jrw). Such a ray crosses
 * one face going forward. One forward hit is also what a ray gives that grazes a face of a tetrahedron it does not
 * start in, so the origin must be tested. The OpenCL kernel and the GLSL shader apply the same rule.
 *
 * @author hal.hildebrand
 */
class MollerTrumboreIntersectionTest {

    private static final Point3f V0 = new Point3f(0, 0, 0);
    private static final Point3f V1 = new Point3f(1, 0, 0);
    private static final Point3f V2 = new Point3f(0, 1, 0);
    private static final Point3f V3 = new Point3f(0, 0, 1);

    private static MollerTrumboreIntersection.TetrahedronResult cast(Point3f origin, Vector3f direction) {
        var result = new MollerTrumboreIntersection.TetrahedronResult();
        MollerTrumboreIntersection.testTetrahedron(origin, direction, V0, V1, V2, V3, result);
        return result;
    }

    @Test
    void aRayFromInsideLeavesThroughOneFaceAndHitsAtTZero() {
        // From (0.1,0.1,0.1) along +x the ray leaves through the slanted face x + y + z = 1, at x = 0.8
        var result = cast(new Point3f(0.1f, 0.1f, 0.1f), new Vector3f(1, 0, 0));
        assertTrue(result.hit, "the origin is inside the tetrahedron");
        assertEquals(0.0f, result.tEntry, "the ray starts inside");
        assertEquals(0.7f, result.tExit, 1e-5f);
        assertEquals(0, result.exitFace, "the slanted face is opposite v0");
    }

    @Test
    void aRayFromInsideHitsInEveryDirection() {
        var random = new Random(7);
        int checked = 0;
        for (int i = 0; i < 2000; i++) {
            var origin = new Point3f(0.05f + 0.25f * random.nextFloat(), 0.05f + 0.25f * random.nextFloat(),
                                     0.05f + 0.25f * random.nextFloat());
            var d = new Vector3f(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f, random.nextFloat() - 0.5f);
            if (d.lengthSquared() < 1e-6f) {
                continue;
            }
            d.normalize();
            var result = cast(origin, d);
            assertTrue(result.hit, "origin " + origin + " direction " + d + " starts inside");
            assertEquals(0.0f, result.tEntry);
            assertTrue(result.tExit > 0.0f);
            checked++;
        }
        assertTrue(checked > 1900);
    }

    @Test
    void aRayFromOutsideNeverHitsAtTZero() {
        // Origins outside the tetrahedron, rays aimed at it, among them rays that lie in the planes x = y, y = z and
        // x = z and in the face planes, which graze it. Whatever the reader reports, a hit starts at t > 0: a hit at
        // t = 0 from an outside origin was the camera drawn as a hit.
        var random = new Random(11);
        int hits = 0, grazing = 0;
        for (int i = 0; i < 20000; i++) {
            var origin = new Point3f(-0.5f + 2f * random.nextFloat(), -0.5f + 2f * random.nextFloat(),
                                     -0.5f + 2f * random.nextFloat());
            var target = new Point3f(0.3f * random.nextFloat(), 0.3f * random.nextFloat(), 0.3f * random.nextFloat());
            var d = new Vector3f(target.x - origin.x, target.y - origin.y, target.z - origin.z);
            // Every fourth ray is snapped into a plane that two root tetrahedra share
            switch (i % 4) {
                case 1 -> { origin.y = origin.x; d.y = d.x; grazing++; }
                case 2 -> { origin.z = origin.y; d.z = d.y; grazing++; }
                case 3 -> { origin.z = origin.x; d.z = d.x; grazing++; }
                default -> { }
            }
            // Only origins outside, with a margin for the boundary: snapping into a plane can move an origin in
            if (d.lengthSquared() < 1e-6f || (origin.x > -1e-3f && origin.y > -1e-3f && origin.z > -1e-3f
                                              && origin.x + origin.y + origin.z < 1.001f)) {
                continue;
            }
            d.normalize();
            var result = cast(origin, d);
            if (result.hit) {
                hits++;
                assertTrue(result.tEntry > 0.0f, "origin " + origin + " is outside; hit at t = " + result.tEntry);
            }
        }
        assertTrue(hits > 1000, "the rays reach the tetrahedron often enough to mean something: " + hits);
        assertTrue(grazing > 4000);
    }

    // ---- the barycentric slack of intersectTriangle (BOUNDARY_TOLERANCE, 1e-5) ----------------------------------

    /** A ray down -z through (x, y, 1) at the triangle (0,0,0), (1,0,0), (0,1,0): there u = x and v = y. */
    private static boolean hitsTriangleAt(float x, float y) {
        var result = new MollerTrumboreIntersection.TriangleResult();
        return MollerTrumboreIntersection.create().intersectTriangle(new Point3f(x, y, 1), new Vector3f(0, 0, -1),
                                                                      V0, V1, V2, result);
    }

    private static final float INSIDE = 0.5e-5f;   // within the 1e-5 slack
    private static final float OUTSIDE = 2e-5f;    // past it

    @Test
    void theSlackOnTheLowUBoundIsOneTolerance() {
        assertTrue(hitsTriangleAt(-INSIDE, 0.3f), "u = -0.5e-5 is within the slack");
        assertFalse(hitsTriangleAt(-OUTSIDE, 0.3f), "u = -2e-5 is past it");
    }

    @Test
    void theSlackOnTheHighUBoundIsOneTolerance() {
        assertTrue(hitsTriangleAt(1 + INSIDE, 0.0f), "u = 1 + 0.5e-5 is within the slack");
        assertFalse(hitsTriangleAt(1 + OUTSIDE, 0.0f), "u = 1 + 2e-5 is past it");
    }

    @Test
    void theSlackOnTheLowVBoundIsOneTolerance() {
        assertTrue(hitsTriangleAt(0.3f, -INSIDE), "v = -0.5e-5 is within the slack");
        assertFalse(hitsTriangleAt(0.3f, -OUTSIDE), "v = -2e-5 is past it");
    }

    @Test
    void theSlackOnTheUPlusVBoundIsOneTolerance() {
        assertTrue(hitsTriangleAt(0.6f, 0.4f + INSIDE), "u + v = 1 + 0.5e-5 is within the slack");
        assertFalse(hitsTriangleAt(0.6f, 0.4f + OUTSIDE), "u + v = 1 + 2e-5 is past it");
    }

    @Test
    void aPointWellInsideAndWellOutsideStillBehave() {
        assertTrue(hitsTriangleAt(0.25f, 0.25f));
        assertFalse(hitsTriangleAt(0.8f, 0.8f));
        assertFalse(hitsTriangleAt(-0.1f, 0.3f));
    }

    @Test
    void theOriginInsideSlackIsOneTolerance() {
        // In the corner tetrahedron V0..V3 the barycentric coordinates of (x, y, z) are x, y, z and 1 - x - y - z; each of the four is tested (the last by a sum of 1 + slack)
        assertTrue(MollerTrumboreIntersection.containsPoint(new Point3f(-INSIDE, 0.2f, 0.2f), V0, V1, V2, V3));
        assertFalse(MollerTrumboreIntersection.containsPoint(new Point3f(-OUTSIDE, 0.2f, 0.2f), V0, V1, V2, V3));
        assertTrue(MollerTrumboreIntersection.containsPoint(new Point3f(0.2f, -INSIDE, 0.2f), V0, V1, V2, V3));
        assertFalse(MollerTrumboreIntersection.containsPoint(new Point3f(0.2f, -OUTSIDE, 0.2f), V0, V1, V2, V3));
        assertTrue(MollerTrumboreIntersection.containsPoint(new Point3f(0.2f, 0.2f, -INSIDE), V0, V1, V2, V3));
        assertFalse(MollerTrumboreIntersection.containsPoint(new Point3f(0.2f, 0.2f, -OUTSIDE), V0, V1, V2, V3));
        assertTrue(MollerTrumboreIntersection.containsPoint(new Point3f(0.4f, 0.3f, 0.3f + INSIDE), V0, V1, V2, V3));
        assertFalse(MollerTrumboreIntersection.containsPoint(new Point3f(0.4f, 0.3f, 0.3f + OUTSIDE), V0, V1, V2, V3));
        assertTrue(MollerTrumboreIntersection.containsPoint(new Point3f(0.2f, 0.2f, 0.2f), V0, V1, V2, V3));
    }

    /**
     * The slack of a bound is the float error of the ray's position over the length of the edge the coordinate runs
     * along: u along edge 1, v along edge 2, u + v along both, so the shorter edge sets it. A triangle with a long
     * edge 1 and a short edge 2 (here 0.5 and 1/512) must take a ray 2e-7 outside edge 1 (the line v = 0) or outside
     * the hypotenuse's far end, which is under the 3e-7 the position is known to; the slack from edge 1 alone is
     * 1e-5 of 1/512, 2e-8.
     */
    @Test
    void theSlackOfVAndOfUPlusVFollowsTheShorterEdge() {
        var t = MollerTrumboreIntersection.create();
        var result = new MollerTrumboreIntersection.TriangleResult();
        var v0 = new Point3f(0, 0, 0);
        var v1 = new Point3f(0.5f, 0, 0);
        var v2 = new Point3f(0, 1f / 512, 0);
        var down = new Vector3f(0, 0, -1);
        // 2e-7 below the line v = 0
        assertTrue(t.intersectTriangle(new Point3f(0.25f, -2e-7f, 1), down, v0, v1, v2, result),
                   "v = -2e-7 / (1/512) = -1e-4 is within the float error of the position");
        // 2e-7 past the vertex v2, where u + v = 1 + 1e-4 on the short edge's side
        assertTrue(t.intersectTriangle(new Point3f(0, 1f / 512 + 2e-7f, 1), down, v0, v1, v2, result),
                   "u + v = 1 + 1e-4 is within the float error of the position");
        // well outside: 1e-5 of the cube, over the float error
        assertFalse(t.intersectTriangle(new Point3f(0.25f, -1e-5f, 1), down, v0, v1, v2, result));
        assertFalse(t.intersectTriangle(new Point3f(0, 1f / 512 + 1e-5f, 1), down, v0, v1, v2, result));
    }

    /** The slack is not below the constant for an edge of 0.04 or more: BOUNDARY_FLOAT_ERROR / 0.04 = 1e-5. */
    @Test
    void theScaledSlackStartsAtAnEdgeOf004() {
        assertEquals(MollerTrumboreIntersection.BOUNDARY_TOLERANCE,
                     MollerTrumboreIntersection.BOUNDARY_FLOAT_ERROR / 0.04f, 1e-9f);
    }
}
