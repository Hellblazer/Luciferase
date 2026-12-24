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

    @Test
    @DisplayName("a degenerate triangle is rejected")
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
    }

    /**
     * Three points on one line up to the rounding of their coordinates: the determinant is not zero, it is that rounding,
     * here up to about 1e-2, far over any fixed threshold that keeps small triangles.
     */
    @Test
    @DisplayName("a triangle that is collinear up to rounding is rejected")
    void sliversOfRoundingAreRejected() {
        var random = new Random(9);
        var v0 = new Point3f(0, 0, 0);
        var v1 = new Point3f(100.1f, 200.2f, 300.3f);
        var v2 = new Point3f(v1.x * 3.1f, v1.y * 3.1f, v1.z * 3.1f);
        int hits = 0;
        for (int i = 0; i < 2000; i++) {
            var direction = new Vector3f(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f, random.nextFloat() - 0.5f);
            direction.normalize();
            float along = random.nextFloat();
            var origin = new Point3f(v1.x * along - 10 * direction.x, v1.y * along - 10 * direction.y,
                                     v1.z * along - 10 * direction.z);
            if (intersector.intersectTriangle(origin, direction, v0, v1, v2, result)) {
                hits++;
            }
        }
        assertEquals(0, hits, "hits on a sliver of rounding");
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
}
