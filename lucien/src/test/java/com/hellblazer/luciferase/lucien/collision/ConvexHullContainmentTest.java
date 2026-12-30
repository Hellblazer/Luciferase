// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A shape partly or wholly inside a convex hull. Against a sphere or a capsule the normal points out of the hull, toward
 * the shape, as it does when the shape is outside: moving the shape that way by the depth takes it clear.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ConvexHullContainmentTest {

    private static final float LOW   = 10;
    private static final float HIGH  = 14;
    private static final float CLOSE = 1e-4f;

    /** A face of the cube: the point of it under a point, and the way out of it. */
    private record Side(int axis, int sign) {
        Vector3f out() {
            var out = new float[3];
            out[axis] = sign;
            return new Vector3f(out);
        }

        /** A point {@code depth} inside this face, off the cube's middle; outside it if the depth is negative. */
        Point3f at(float depth) {
            var at = new float[] { 11.5f, 12.25f, 12.5f };
            at[axis] = (sign > 0 ? HIGH : LOW) - sign * depth;
            return new Point3f(at);
        }
    }

    private static final List<Side> SIDES = List.of(new Side(0, 1), new Side(0, -1), new Side(1, 1), new Side(1, -1),
                                                    new Side(2, 1), new Side(2, -1));

    private static ConvexHullShape cube() {
        var corners = new ArrayList<Point3f>();
        for (var x : new float[] { 0, 4 }) {
            for (var y : new float[] { 0, 4 }) {
                for (var z : new float[] { 0, 4 }) {
                    corners.add(new Point3f(x, y, z));
                }
            }
        }
        return new ConvexHullShape(new Point3f(LOW, LOW, LOW), corners);
    }

    private static void assertNear(Point3f expected, Point3f actual, String what) {
        assertTrue(expected.distance(actual) < CLOSE, what + ": expected " + expected + " but was " + actual);
    }

    private static void assertNear(Vector3f expected, Vector3f actual, String what) {
        var apart = new Vector3f(expected);
        apart.sub(actual);
        assertTrue(apart.length() < CLOSE, what + ": expected " + expected + " but was " + actual);
    }

    /** The result for the shape first, and, its normal turned, for the hull first. */
    private static CollisionShape.CollisionResult against(CollisionShape shape, ConvexHullShape hull) {
        var result = shape.collidesWith(hull);
        var turned = hull.collidesWith(shape);
        assertEquals(result.collides, turned.collides, "either way round");
        if (result.collides) {
            var back = new Vector3f(turned.contactNormal);
            back.negate();
            assertNear(result.contactNormal, back, "the hull first");
            assertEquals(result.penetrationDepth, turned.penetrationDepth, CLOSE, "the hull first");
        }
        return result;
    }

    /** The move that takes the shape out: its normal by its depth, and a little more. */
    private static Vector3f out(CollisionShape.CollisionResult result) {
        var move = new Vector3f(result.contactNormal);
        move.scale(result.penetrationDepth + 1e-3f);
        return move;
    }

    @Test
    void aSphereCentredInsideIsPushedOutThroughTheNearestFace() {
        for (var side : SIDES) {
            var sphere = new SphereShape(side.at(0.5f), 1);

            var result = against(sphere, cube());

            assertTrue(result.collides, side.toString());
            assertNear(side.out(), result.contactNormal, side + " normal");
            assertEquals(1.5f, result.penetrationDepth, CLOSE, side + " depth");
            assertNear(side.at(0), result.contactPoint, side + " contact on the face");
            sphere.translate(out(result));
            assertFalse(sphere.collidesWith(cube()).collides, side + " clear once moved");
        }
    }

    @Test
    void aSphereAtTheCentreIsPushedOutThroughAFace() {
        var sphere = new SphereShape(new Point3f(12, 12, 12), 1);

        var result = against(sphere, cube());

        assertEquals(3, result.penetrationDepth, CLOSE, "the radius and the way to a face");
        assertTrue(SIDES.stream().anyMatch(side -> side.out().epsilonEquals(result.contactNormal, CLOSE)),
                   "out through a face: " + result.contactNormal);
        var surface = new Point3f(result.contactNormal);
        surface.scaleAdd(2, result.contactNormal, new Point3f(12, 12, 12));
        assertNear(surface, result.contactPoint, "contact on that face");
        sphere.translate(out(result));
        assertFalse(sphere.collidesWith(cube()).collides, "clear once moved");
    }

    @Test
    void aSpheresContactDoesNotJumpAsItsCentreCrossesAFace() {
        for (var side : SIDES) {
            var inside = against(new SphereShape(side.at(1e-3f), 1), cube());
            var outside = against(new SphereShape(side.at(-1e-3f), 1), cube());

            assertNear(outside.contactNormal, inside.contactNormal, side + " normal");
            assertEquals(1.001f, inside.penetrationDepth, CLOSE, side + " depth inside");
            assertEquals(0.999f, outside.penetrationDepth, CLOSE, side + " depth outside");
            assertNear(outside.contactPoint, inside.contactPoint, side + " contact");
        }
    }

    @Test
    void aSphereInsideASlantedFaceIsPushedOutThroughIt() {
        var hull = new ConvexHullShape(new Point3f(), List.of(new Point3f(0, 0, 0), new Point3f(4, 0, 0),
                                                              new Point3f(0, 4, 0), new Point3f(0, 0, 4)));
        var slant = new Vector3f(1, 1, 1);
        slant.normalize();
        // on x + y + z = 4, then half a unit in
        var face = new Point3f(1.5f, 1.25f, 1.25f);
        var centre = new Point3f();
        centre.scaleAdd(-0.5f, slant, face);
        var sphere = new SphereShape(centre, 0.25f);

        var result = against(sphere, hull);

        assertNear(slant, result.contactNormal, "normal");
        assertEquals(0.75f, result.penetrationDepth, CLOSE, "depth");
        assertNear(face, result.contactPoint, "contact");
        sphere.translate(out(result));
        assertFalse(sphere.collidesWith(hull).collides, "clear once moved");
    }

    /** A capsule whose segment enters the hull: the depth takes its deepest end past the face it is pushed through. */
    @Test
    void aCapsuleInsideIsPushedOutThroughTheNearestFace() {
        for (var side : SIDES) {
            var capsule = new CapsuleShape(side.at(0.5f), side.at(0.75f), 0.25f);

            var result = against(capsule, cube());

            assertTrue(result.collides, side.toString());
            assertNear(side.out(), result.contactNormal, side + " normal");
            assertEquals(1.0f, result.penetrationDepth, CLOSE, side + " depth");
            assertNear(side.at(0), result.contactPoint, side + " contact on the face");
            capsule.translate(out(result));
            assertFalse(capsule.collidesWith(cube()).collides, side + " clear once moved");
        }
    }

    @Test
    void aCapsuleThroughAFaceIsPushedOutThroughIt() {
        for (var side : SIDES) {
            var capsule = new CapsuleShape(side.at(-2), side.at(0.5f), 0.25f);

            var result = against(capsule, cube());

            assertNear(side.out(), result.contactNormal, side + " normal");
            assertEquals(0.75f, result.penetrationDepth, CLOSE, side + " depth");
            capsule.translate(out(result));
            assertFalse(capsule.collidesWith(cube()).collides, side + " clear once moved");
        }
    }

    /** Deeper than its radius from every face, a capsule still meets the hull it is in. */
    @Test
    void aThinCapsuleAtTheCentreCollides() {
        var capsule = new CapsuleShape(new Point3f(11.75f, 12, 12), new Point3f(12.25f, 12, 12), 0.1f);

        var result = against(capsule, cube());

        assertTrue(result.collides, "inside");
        capsule.translate(out(result));
        assertFalse(capsule.collidesWith(cube()).collides, "clear once moved");
    }

    /** Only the second end of the segment is within the radius of the hull. */
    @Test
    void aCapsuleWhoseSecondEndAloneReachesAFaceCollides() {
        for (var side : SIDES) {
            var result = against(new CapsuleShape(side.at(-3), side.at(-0.2f), 0.25f), cube());

            assertTrue(result.collides, side.toString());
            assertNear(side.out(), result.contactNormal, side + " normal");
            assertEquals(0.05f, result.penetrationDepth, CLOSE, side + " depth");
        }
    }

    /** A box pair's normal points from the first shape to the second, so the box leaves against it. */
    @Test
    void aBoxInsideIsPushedOutThroughTheNearestFace() {
        for (var side : SIDES) {
            var box = new BoxShape(side.at(0.75f), new Vector3f(0.25f, 0.25f, 0.25f));

            var result = box.collidesWith(cube());

            assertTrue(result.collides, side.toString());
            var move = out(result);
            move.negate();
            assertEquals(1.0f, result.penetrationDepth, 0.01f, side + " depth");
            var normal = side.out();
            normal.negate();
            assertNear(normal, result.contactNormal, side + " normal");
            box.translate(move);
            assertFalse(box.collidesWith(cube()).collides, side + " clear once moved");
        }
    }

    /** A triangle with its first corner at {@code corner} and the other two out past a face, on a mesh at {@code place}. */
    private static MeshShape triangle(Point3f corner, Side side, Point3f place) {
        var across = new Vector3f(side.out().y, side.out().z, side.out().x);
        var corners = new ArrayList<Point3f>();
        corners.add(corner);
        for (var turn : new float[] { 1, -1 }) {
            var away = new Point3f();
            away.scaleAdd(3, side.out(), corner);
            away.scaleAdd(turn, across, away);
            corners.add(away);
        }
        var mesh = new TriangleMeshData();
        for (var at : corners) {
            var local = new Point3f();
            local.sub(at, place);
            mesh.addVertex(local);
        }
        mesh.addTriangle(0, 1, 2);
        return new MeshShape(place, mesh);
    }

    @Test
    void aMeshVertexInsideIsPushedOutThroughTheNearestFace() {
        for (var side : SIDES) {
            for (var place : new Point3f[] { new Point3f(), new Point3f(5, 6, 7) }) {
                var result = against(triangle(side.at(0.5f), side, place), cube());

                var at = side + " mesh at " + place;
                assertTrue(result.collides, at);
                assertNear(side.out(), result.contactNormal, at + " normal");
                assertEquals(0.5f, result.penetrationDepth, CLOSE, at + " depth");
                assertNear(side.at(0.5f), result.contactPoint, at + " contact");
            }
        }
    }
}
