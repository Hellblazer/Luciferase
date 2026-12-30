// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The depth of a shape in a heightmap is that of its deepest point, and a shape wholly under the ground is in it.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class HeightmapContactTest {

    /** Ground over 0 to 20 in x and z, {@code 10 + rise * x} high. */
    private static HeightmapShape ground(float rise) {
        var heights = new float[21][21];
        for (var x = 0; x < heights.length; x++) {
            Arrays.fill(heights[x], 10 + rise * x);
        }
        return new HeightmapShape(new Point3f(), heights, 1);
    }

    /** The shape moved by its depth along the contact normal is at most touching. */
    private static void assertOneMoveSeparates(CollisionShape shape, HeightmapShape ground) {
        var result = shape.collidesWith(ground);
        var move = new Vector3f(result.contactNormal);
        move.scale(result.penetrationDepth + 1e-4f);
        var moved = shape.copy();
        moved.translate(move);
        assertFalse(moved.collidesWith(ground).collides, "clear once moved by " + move);
    }

    @Test
    void aTiltedCapsuleIsSeparatedByOneMove() {
        var ends = new Point3f[] { new Point3f(8, 10.8f, 10), new Point3f(12, 11, 10) };
        for (var turn : new int[] { 0, 1 }) {
            var capsule = new CapsuleShape(ends[turn], ends[1 - turn], 1);

            assertEquals(0.2f, capsule.collidesWith(ground(0)).penetrationDepth, 1e-5f);
            assertOneMoveSeparates(capsule, ground(0));
        }
    }

    @Test
    void aBoxOnASlopeHasTheDepthOfItsDeepestPoint() {
        var box = new BoxShape(new Point3f(10, 11.5f, 10), new Vector3f(1, 1, 1));

        var result = box.collidesWith(ground(0.1f));

        assertEquals(0.6f, result.penetrationDepth, 1e-5f);
        assertOneMoveSeparates(box, ground(0.1f));
    }

    @Test
    void aMeshAndAHullHaveTheDepthOfTheirDeepestCorner() {
        var corners = List.of(new Point3f(9, 9.9f, 9), new Point3f(11, 9.5f, 9), new Point3f(10, 10.5f, 11),
                              new Point3f(10, 11, 10));
        var data = new TriangleMeshData();
        corners.forEach(c -> data.addVertex(new Point3f(c)));
        data.addTriangle(0, 1, 2);
        data.addTriangle(0, 2, 3);
        for (var shape : new CollisionShape[] { new MeshShape(new Point3f(), data),
                                                new ConvexHullShape(new Point3f(), corners) }) {
            assertEquals(0.5f, shape.collidesWith(ground(0)).penetrationDepth, 1e-5f, shape.getClass().getSimpleName());
            assertOneMoveSeparates(shape, ground(0));
        }
    }

    @Test
    void anOrientedBoxIsMeasuredAtItsTurnedCorners() {
        var turn = new javax.vecmath.Matrix3f();
        turn.rotZ((float) (Math.PI / 4));
        var box = new OrientedBoxShape(new Point3f(10, 10.5f, 10), new Vector3f(1, 0.1f, 0.1f), turn);

        var result = box.collidesWith(ground(0));

        assertTrue(result.collides, "its low end is in the ground");
        assertEquals(1.1f * (float) Math.sqrt(0.5) - 0.5f, result.penetrationDepth, 1e-5f);
        assertOneMoveSeparates(box, ground(0));
    }

    /** Points as deep as one another give the contact at their middle, so a level landing gets no turning push. */
    @Test
    void aShapeLyingLevelInTheGroundIsMetUnderItsMiddle() {
        var turn = new javax.vecmath.Matrix3f();
        turn.setIdentity();
        var middle = new Point3f(10, 10.5f, 10);
        var half = new Vector3f(1, 1, 1);
        var level = List.of(new BoxShape(middle, half), new OrientedBoxShape(middle, half, turn),
                            new CapsuleShape(new Point3f(8, 10.5f, 10), new Point3f(12, 10.5f, 10), 1));
        for (var shape : level) {
            var contact = shape.collidesWith(ground(0)).contactPoint;

            assertTrue(contact.epsilonEquals(new Point3f(10, 10, 10), 1e-4f),
                       shape.getClass().getSimpleName() + " at " + contact);
        }
    }

    /** Ground 9 high, rising to 11 at a peak at (10, 10), or along a crest at x = 10. */
    private static HeightmapShape hill(boolean crest) {
        var heights = new float[21][21];
        for (var x = 0; x < heights.length; x++) {
            for (var z = 0; z < heights[x].length; z++) {
                var out = crest ? Math.abs(x - 10) : Math.max(Math.abs(x - 10), Math.abs(z - 10));
                heights[x][z] = Math.max(9, 11 - out);
            }
        }
        return new HeightmapShape(new Point3f(), heights, 1);
    }

    /** Every corner of the box is clear of the ground: only the middle of its bottom is in it. */
    @Test
    void aHillUnderTheMiddleOfAnOrientedBoxIsMet() {
        var middle = new Point3f(10, 12, 10);
        var half = new Vector3f(2, 2, 2);
        for (var crest : new boolean[] { false, true }) {
            var expected = new BoxShape(middle, half).collidesWith(hill(crest)).penetrationDepth;
            assertEquals(1, expected, 1e-5f);
            for (var angle : new float[] { 0, 0.5f }) {
                var turn = new javax.vecmath.Matrix3f();
                turn.rotY(angle);

                var result = new OrientedBoxShape(middle, half, turn).collidesWith(hill(crest));

                var at = (crest ? "crest" : "peak") + ", turned " + angle;
                assertTrue(result.collides, at);
                assertEquals(expected, result.penetrationDepth, 1e-5f, at);
            }
        }
    }

    /** Below all of the ground, where the shape's box and the heightmap's box do not meet. */
    @Test
    void aShapeWhollyUnderTheGroundIsInIt() {
        var flat = new TriangleMeshData();
        flat.addVertex(new Point3f(9, 9.8f, 9));
        flat.addVertex(new Point3f(11, 9.8f, 9));
        flat.addVertex(new Point3f(10, 9.8f, 11));
        flat.addTriangle(0, 1, 2);
        var middle = new Point3f(10, 9, 10);
        var half = new Vector3f(0.5f, 0.5f, 0.5f);
        var turn = new javax.vecmath.Matrix3f();
        turn.setIdentity();
        var corners = List.of(new Point3f(9, 9, 9), new Point3f(11, 9, 9), new Point3f(10, 9, 11),
                              new Point3f(10, 9.5f, 10));

        var under = List.of(new MeshShape(new Point3f(), flat), new BoxShape(middle, half),
                            new OrientedBoxShape(middle, half, turn), new ConvexHullShape(new Point3f(), corners));
        var depths = new float[] { 0.2f, 1.5f, 1.5f, 1 };
        for (var i = 0; i < under.size(); i++) {
            var shape = under.get(i);
            var name = shape.getClass().getSimpleName();
            var result = shape.collidesWith(ground(0));

            assertTrue(result.collides, name);
            assertEquals(depths[i], result.penetrationDepth, 1e-5f, name);

            var aside = shape.copy();
            aside.translate(new Vector3f(40, 0, 0));
            assertFalse(aside.collidesWith(ground(0)).collides, name + " beside the grid");
            var above = shape.copy();
            above.translate(new Vector3f(0, 5, 0));
            assertFalse(above.collidesWith(ground(0)).collides, name + " above the ground");
        }
    }
}
