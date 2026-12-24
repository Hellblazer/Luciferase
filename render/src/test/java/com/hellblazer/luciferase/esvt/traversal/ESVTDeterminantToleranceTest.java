// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The determinant test of the triangle intersection rejects a ray by the angle it makes with the face, whatever the size
 * of the triangle and the length of the direction.
 */
class ESVTDeterminantToleranceTest {

    private final MollerTrumboreIntersection                intersector = MollerTrumboreIntersection.create();
    private final MollerTrumboreIntersection.TriangleResult result      = new MollerTrumboreIntersection.TriangleResult();

    /**
     * The triangle (0,0,0), (s,0,0), (0,s,0) seen head on from above its inside, along -z of length {@code speed}; the
     * origin is {@code speed} above it, so the hit is at {@code t = 1} (the triangle test drops a hit at {@code t <= 1e-7}).
     */
    private boolean headOn(float s, float speed) {
        return intersector.intersectTriangle(new Point3f(0.25f * s, 0.25f * s, speed), new Vector3f(0, 0, -speed),
                                             new Point3f(0, 0, 0), new Point3f(s, 0, 0), new Point3f(0, s, 0), result);
    }

    @Test
    @DisplayName("a small triangle seen head on is hit, down to the leaf of depth 23")
    void smallTrianglesAreHit() {
        for (int depth : new int[] { 0, 5, 11, 12, 16, 21, 23 }) {
            float s = Math.scalb(1f, -depth);
            assertTrue(headOn(s, 1f), "depth " + depth);
            assertEquals(1f, result.t, 1e-6f, "depth " + depth);
        }
    }

    @Test
    @DisplayName("the length of the direction does not decide")
    void theDirectionLengthDoesNotDecide() {
        assertTrue(headOn(1f, 1e-8f));
        assertTrue(headOn(1f, 1e8f));
    }

    /** A ray {@code angle} radians off the plane of the triangle, aimed at a point inside it. */
    private boolean grazingAt(float s, double angle) {
        var target = new Point3f(0.3f * s, 0.3f * s, 0);
        var direction = new Vector3f((float) Math.cos(angle), 0, (float) -Math.sin(angle));
        var origin = new Point3f(target.x - direction.x * s, target.y, target.z - direction.z * s);
        return intersector.intersectTriangle(origin, direction, new Point3f(0, 0, 0), new Point3f(s, 0, 0),
                                             new Point3f(0, s, 0), result);
    }

    @Test
    @DisplayName("the cut is at the same angle for every size: 1e-5 rad is kept, 1e-6 rad is rejected")
    void theCutIsAnAngle() {
        for (int depth : new int[] { 0, 8, 16, 21 }) {
            float s = Math.scalb(1f, -depth);
            assertTrue(grazingAt(s, 1e-5), "1e-5 rad at depth " + depth);
            assertFalse(grazingAt(s, 1e-6), "1e-6 rad at depth " + depth);
        }
    }

    /**
     * Exactly degenerate triangles give a determinant of zero. Three points on one line up to the rounding of their
     * coordinates give one that is that rounding, here up to about 1e-2, far over any fixed threshold that keeps small
     * triangles.
     */
    @Test
    @DisplayName("a degenerate triangle is rejected, exactly or up to rounding")
    void degenerateTrianglesAreRejected() {
        var down = new Vector3f(0, 0, -1);
        var origin = new Point3f(0.25f, 0, 1);
        var zero = new Point3f(0, 0, 0);
        // collinear edges, a doubled vertex, a point
        assertFalse(intersector.intersectTriangle(origin, down, zero, new Point3f(1, 0, 0), new Point3f(2, 0, 0), result));
        assertFalse(intersector.intersectTriangle(origin, down, zero, new Point3f(1, 0, 0), new Point3f(1, 0, 0), result));
        assertFalse(intersector.intersectTriangle(origin, down, zero, zero, zero, result));
        // no direction
        assertFalse(intersector.intersectTriangle(new Point3f(0.25f, 0.25f, 0), new Vector3f(), zero,
                                                  new Point3f(1, 0, 0), new Point3f(0, 1, 0), result));
        var random = new Random(9);
        var v1 = new Point3f(100.1f, 200.2f, 300.3f);
        var v2 = new Point3f(v1.x * 3.1f, v1.y * 3.1f, v1.z * 3.1f);
        int hits = 0;
        for (int i = 0; i < 2000; i++) {
            var direction = new Vector3f(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f, random.nextFloat() - 0.5f);
            direction.normalize();
            float along = random.nextFloat();
            var from = new Point3f(v1.x * along - 10 * direction.x, v1.y * along - 10 * direction.y,
                                   v1.z * along - 10 * direction.z);
            if (intersector.intersectTriangle(from, direction, zero, v1, v2, result)) {
                hits++;
            }
        }
        assertEquals(0, hits, "hits on a triangle that is collinear up to rounding");
    }

    /** Rays inside the tilted plane of a triangle, whose determinant is nothing but the rounding of the direction. */
    @Test
    @DisplayName("an edge-on triangle is rejected, at sizes from 2^-21 to 64")
    void edgeOnTrianglesAreRejected() {
        var random = new Random(3);
        for (float s : new float[] { 64f, 1f, Math.scalb(1f, -10), Math.scalb(1f, -21) }) {
            var v0 = new Point3f(0, 0, 0);
            var v1 = new Point3f(s, s, 0);
            var v2 = new Point3f(0, s, s);
            int hits = 0;
            for (int i = 0; i < 2000; i++) {
                float p = random.nextFloat() * 2 - 1, q = random.nextFloat() * 2 - 1;
                var direction = new Vector3f(p * s, p * s + q * s, q * s);
                direction.normalize();
                // from a point of the plane, a triangle's size before a point inside the triangle
                var origin = new Point3f(0.3f * s - direction.x * s, 0.6f * s - direction.y * s,
                                         0.3f * s - direction.z * s);
                if (intersector.intersectTriangle(origin, direction, v0, v1, v2, result)) {
                    hits++;
                }
            }
            assertEquals(0, hits, "edge-on hits at size " + s);
        }
    }

    /**
     * The SIMD intersector has the same relative test: it reports a leaf of depth 15, whose determinant for a head-on ray
     * is about 1e-9, through both of its entry points, and no hit on a flat tetrahedron.
     */
    @Test
    @DisplayName("the SIMD intersector hits a leaf of depth 15")
    void theSimdIntersectorHitsSmallTetrahedra() {
        assertTrue(MollerTrumboreSIMD.isAvailable(), "the module's tests run with jdk.incubator.vector");
        var simd = MollerTrumboreSIMD.create();
        float h = 0x1p-15f, lo = 0.5f, hi = lo + h;
        // the ray runs along +z through (0.75, 0.5) of the cell: in at the bottom face, out after half the edge
        float x = lo + 0.75f * h, y = lo + 0.5f * h;
        var result = new MollerTrumboreSIMD.TetrahedronResult();
        assertTrue(simd.intersectTetrahedron(x, y, -0.5f, 0, 0, 1, lo, lo, lo, hi, lo, lo, hi, hi, lo, hi, hi, hi,
                                             result), "one ray");
        assertEquals(1f, result.tEntry, 1e-6f);
        assertEquals(1f + 0.5f * h, result.tExit, 1e-6f);

        var results = new MollerTrumboreSIMD.TetrahedronResult[4];
        for (int i = 0; i < 4; i++) {
            results[i] = new MollerTrumboreSIMD.TetrahedronResult();
        }
        var four = new float[] { x, x, x, x };
        var ys = new float[] { y, y, y, y };
        var zs = new float[] { -0.5f, -0.5f, -0.5f, -0.5f };
        var zero = new float[4];
        var one = new float[] { 1, 1, 1, 1 };
        assertEquals(4, simd.intersect4RaysTet(four, ys, zs, zero, zero, one, lo, lo, lo, hi, lo, lo, hi, hi, lo, hi, hi,
                                               hi, results), "four rays");
        assertEquals(1f, results[3].tEntry, 1e-6f);

        // all four vertices in one plane that holds the ray
        assertFalse(simd.intersectTetrahedron(x, lo, -0.5f, 0, 0, 1, lo, lo, lo, hi, lo, lo, hi, lo, hi, lo, lo, hi,
                                              result), "a flat tetrahedron along the ray");
    }
}
