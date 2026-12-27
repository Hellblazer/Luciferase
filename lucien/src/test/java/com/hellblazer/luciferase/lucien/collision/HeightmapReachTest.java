// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Matrix3f;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a heightmap meets between the places a shape used to be sampled at: a grazed slope, a peak under a face, and
 * nothing beside the grid.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class HeightmapReachTest {

    private static HeightmapShape flat(float height) {
        var heights = new float[10][10];
        for (var row : heights) {
            Arrays.fill(row, height);
        }
        return new HeightmapShape(new Point3f(), heights, 1);
    }

    /** Ground at zero but for one node at (3, 5), two high. */
    private static HeightmapShape peak() {
        var heights = new float[10][10];
        heights[3][5] = 2;
        return new HeightmapShape(new Point3f(), heights, 1);
    }

    /** Ground rising as x does. */
    private static HeightmapShape slope() {
        var heights = new float[10][10];
        for (var x = 0; x < 10; x++) {
            Arrays.fill(heights[x], x);
        }
        return new HeightmapShape(new Point3f(), heights, 1);
    }

    @Test
    void aSphereOrACapsuleGrazingASlopeIsMet() {
        // 1.2 above the slope straight down, 0.85 from it: clear underneath, met side on
        var out = new Vector3f(-1, 1, 0);
        out.normalize();
        var depth = (float) (1 - 1.2 / Math.sqrt(2));
        for (var shape : List.of(new SphereShape(new Point3f(3, 4.2f, 5), 1),
                                 new CapsuleShape(new Point3f(3, 4.2f, 3), new Point3f(3, 4.2f, 7), 1))) {
            var result = shape.collidesWith(slope());
            assertTrue(result.collides, shape.getClass().getSimpleName());
            assertEquals(depth, result.penetrationDepth, 1e-4f);
            assertTrue(result.contactNormal.epsilonEquals(out, 1e-4f), result.contactNormal.toString());
            assertEquals(3.6f, result.contactPoint.x, 1e-4f);
            assertEquals(3.6f, result.contactPoint.y, 1e-4f);
            assertEquals(5, result.contactPoint.z, 1e-4f);
        }
    }

    @Test
    void aCapsuleOverAPeakIsMetThere() {
        // tried at x = 0.5, 1.5 and so on, it passed either side of the peak
        var result = new CapsuleShape(new Point3f(0.5f, 2.5f, 5), new Point3f(5.5f, 2.5f, 5), 0.6f).collidesWith(peak());
        assertTrue(result.collides);
        assertEquals(0.1f, result.penetrationDepth, 1e-3f);
        assertTrue(result.contactPoint.epsilonEquals(new Point3f(3, 2, 5), 1e-2f), result.contactPoint.toString());
    }

    @Test
    void aPeakBetweenTheSamplesOfAFaceIsMet() {
        var turn = new Matrix3f();
        turn.setIdentity();
        var at = new Point3f(3.5f, 2.4f, 5.5f);
        var half = new Vector3f(2, 0.5f, 2);
        var corners = new ArrayList<Point3f>();
        for (var i = 0; i < 8; i++) {
            corners.add(new Point3f(at.x + ((i & 1) == 0 ? -half.x : half.x), at.y + ((i & 2) == 0 ? -half.y : half.y),
                                    at.z + ((i & 4) == 0 ? -half.z : half.z)));
        }
        var sheet = new TriangleMeshData();
        sheet.addVertex(new Point3f(1.5f, 1.9f, 3.5f));
        sheet.addVertex(new Point3f(5.5f, 1.9f, 3.5f));
        sheet.addVertex(new Point3f(5.5f, 1.9f, 7.5f));
        sheet.addVertex(new Point3f(1.5f, 1.9f, 7.5f));
        sheet.addTriangle(0, 1, 2);
        sheet.addTriangle(0, 2, 3);
        for (var shape : List.of(new BoxShape(at, half), new OrientedBoxShape(at, half, turn),
                                 new ConvexHullShape(new Point3f(), corners), new MeshShape(new Point3f(), sheet))) {
            var name = shape.getClass().getSimpleName();
            var result = shape.collidesWith(peak());
            assertTrue(result.collides, name);
            assertEquals(0.1f, result.penetrationDepth, 1e-4f, name);
            assertTrue(result.contactPoint.epsilonEquals(new Point3f(3, 2, 5), 1e-4f),
                       name + " " + result.contactPoint);
            assertTrue(result.contactNormal.epsilonEquals(new Vector3f(0, 1, 0), 1e-4f),
                       name + " " + result.contactNormal);
        }
    }

    @Test
    void nothingBesideTheGridIsMet() {
        var ground = flat(5);
        assertFalse(new SphereShape(new Point3f(-3, 5, 5), 1).collidesWith(ground).collides, "sphere");
        assertFalse(new CapsuleShape(new Point3f(-3, 5, 3), new Point3f(-3, 5, 7), 1).collidesWith(ground).collides,
                    "capsule");

        // a long box turned across the corner of the grid: its bounding box overlaps the grid, it does not
        var turn = new Matrix3f();
        turn.rotY((float) (Math.PI / 4));
        var across = new OrientedBoxShape(new Point3f(-0.6f, 4.9f, -0.6f), new Vector3f(2, 0.5f, 0.1f), turn);
        assertTrue(across.getAABB().getMaxX() > 0 && across.getAABB().getMaxZ() > 0);
        assertFalse(across.collidesWith(ground).collides, "oriented box");

        // within its radius of the edge, a sphere meets the edge
        var at = new SphereShape(new Point3f(-0.6f, 5, 5), 1).collidesWith(ground);
        assertTrue(at.collides);
        assertEquals(0.4f, at.penetrationDepth, 1e-4f);
        assertTrue(at.contactPoint.epsilonEquals(new Point3f(0, 5, 5), 1e-4f), at.contactPoint.toString());
    }
}
