// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Matrix3f;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A capsule lying along a face, an edge or another capsule is held at the two ends of the length that lies there, and so
 * is one tilted a little with both ends of that length in reach.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class CapsuleLengthContactTest {

    private static CapsuleShape capsule(float x1, float y1, float z1, float x2, float y2, float z2) {
        return new CapsuleShape(new Point3f(x1, y1, z1), new Point3f(x2, y2, z2), 0.5f);
    }

    /** Both orders of the pair carry the contacts given and no others. */
    private static void assertHeld(CollisionShape shape, CapsuleShape capsule, Point3f... contacts) {
        for (var result : List.of(shape.collidesWith(capsule), capsule.collidesWith(shape))) {
            assertTrue(result.collides, "no hit");
            assertEquals(contacts.length, result.contactManifold.size(), result.contactManifold.toString());
            for (var contact : contacts) {
                assertTrue(result.contactManifold.stream().anyMatch(p -> p.epsilonEquals(contact, 1e-4f)),
                           result.contactManifold + " lacks " + contact);
            }
        }
    }

    /** The box from (-2, -2, -2) to (2, 0, 2) as a hull. */
    private static ConvexHullShape hull() {
        var corners = new java.util.ArrayList<Point3f>();
        for (var i = 0; i < 8; i++) {
            corners.add(new Point3f((i & 1) == 0 ? -2 : 2, (i & 2) == 0 ? -2 : 0, (i & 4) == 0 ? -2 : 2));
        }
        return new ConvexHullShape(new Point3f(), corners);
    }

    /** A floor at height zero from -3 to 3, as two triangles. */
    private static MeshShape mesh() {
        var data = new TriangleMeshData();
        data.addVertex(new Point3f(-3, 0, -3));
        data.addVertex(new Point3f(3, 0, -3));
        data.addVertex(new Point3f(3, 0, 3));
        data.addVertex(new Point3f(-3, 0, 3));
        data.addTriangle(0, 1, 2);
        data.addTriangle(0, 2, 3);
        return new MeshShape(new Point3f(), data);
    }

    @Test
    void onAFaceOfAHull() {
        assertHeld(hull(), capsule(-1.5f, 0.4f, 0, 0.5f, 0.4f, 0.3f), new Point3f(-1.5f, 0, 0),
                   new Point3f(0.5f, 0, 0.3f));
        // past one edge of the face: the part over it ends at the edge
        assertHeld(hull(), capsule(-1, 0.4f, 0, 5, 0.4f, 0), new Point3f(-1, 0, 0), new Point3f(2, 0, 0));
        // tilted with both ends into the face, and with one only
        assertHeld(hull(), capsule(-1.5f, 0.4f, 0, 0.5f, 0.45f, 0), new Point3f(-1.5f, 0, 0),
                   new Point3f(0.5f, 0, 0));
        assertHeld(hull(), capsule(-1.5f, 0.4f, 0, 0.5f, 0.6f, 0), new Point3f(-1.5f, 0, 0));
    }

    @Test
    void alongAnEdgeOfAHull() {
        var off = (float) (0.4 / Math.sqrt(2));
        assertHeld(hull(), capsule(2 + off, off, -1, 2 + off, off, 1.5f), new Point3f(2, 0, -1),
                   new Point3f(2, 0, 1.5f));
    }

    @Test
    void onAMesh() {
        // across the line the two triangles share
        assertHeld(mesh(), capsule(-1.5f, 0.4f, 0.5f, 1.5f, 0.4f, -0.5f), new Point3f(-1.5f, 0, 0.5f),
                   new Point3f(1.5f, 0, -0.5f));
        assertHeld(mesh(), capsule(-1.5f, 0.4f, 0.5f, 1.5f, 0.45f, -0.5f), new Point3f(-1.5f, 0, 0.5f),
                   new Point3f(1.5f, 0, -0.5f));
        assertHeld(mesh(), capsule(-1.5f, 0.4f, 0.5f, 1.5f, 0.6f, -0.5f), new Point3f(-1.5f, 0, 0.5f));
    }

    @Test
    void sideBySideWithAnotherCapsule() {
        var other = capsule(0, 0, 0, 4, 0, 0);
        assertHeld(other, capsule(1, 0.9f, 0, 6, 0.9f, 0), new Point3f(1, 0.45f, 0), new Point3f(4, 0.45f, 0));
        assertHeld(other, capsule(3, 0.9f, 0, 1, 0.95f, 0), new Point3f(1, 0.475f, 0), new Point3f(3, 0.45f, 0));
        // crossed, they meet at one place
        assertHeld(other, capsule(2, 0.9f, -2, 2, 0.9f, 2), new Point3f(2, 0.45f, 0));
    }

    @Test
    void onAHeightmap() {
        var heights = new float[10][10];
        for (var row : heights) {
            java.util.Arrays.fill(row, 5);
        }
        var ground = new HeightmapShape(new Point3f(), heights, 1);
        assertHeld(ground, capsule(2, 5.4f, 5, 7, 5.4f, 5), new Point3f(2, 5, 5), new Point3f(7, 5, 5));
        assertHeld(ground, capsule(2, 5.4f, 5, 7, 5.45f, 5), new Point3f(2, 5, 5), new Point3f(7, 5, 5));
        // past the edge of the grid: the part over it ends at the edge
        assertHeld(ground, capsule(-2, 5.4f, 5, 3, 5.4f, 5), new Point3f(0, 5, 5), new Point3f(3, 5, 5));
    }

    /** A tilt too small to matter used to leave a box holding the capsule by one end alone. */
    @Test
    void tiltedOnAFaceOfABoxWithBothEndsIn() {
        var half = new Vector3f(2, 1, 1.5f);
        var turn = new Matrix3f();
        turn.setIdentity();
        for (var box : List.of(new BoxShape(new Point3f(), half), new OrientedBoxShape(new Point3f(), half, turn))) {
            assertHeld(box, capsule(-1.5f, 1.4f, 0, 0.5f, 1.450f, 0), new Point3f(-1.5f, 1, 0),
                       new Point3f(0.5f, 1, 0));
            assertHeld(box, capsule(-1.5f, 1.4f, 0, 0.5f, 1.400003f, 0), new Point3f(-1.5f, 1, 0),
                       new Point3f(0.5f, 1, 0));
            // sunk until its axis is under the face
            assertHeld(box, capsule(-1.5f, 0.9f, 0, 0.5f, 0.95f, 0), new Point3f(-1.5f, 1, 0),
                       new Point3f(0.5f, 1, 0));
        }
    }

    private static Point3f off(Point3f from, Vector3f by, float times) {
        var point = new Point3f();
        point.scaleAdd(times, by, from);
        return point;
    }

    @Test
    void theContactsOfANearlyParallelPairAreTheSameEitherWayRound() {
        var random = new java.util.Random(23);
        var differ = new java.util.ArrayList<String>();
        var two = 0;
        for (var i = 0; i < 200_000; i++) {
            var from = new Point3f(10 * random.nextFloat(), 10 * random.nextFloat(), 10 * random.nextFloat());
            var along = new Vector3f(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f, random.nextFloat() - 0.5f);
            along.normalize();
            var side = new Vector3f();
            side.cross(along, new Vector3f(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f, random.nextFloat() - 0.5f));
            side.normalize();
            var radius = 0.1f + random.nextFloat();
            var other = 0.1f + random.nextFloat();
            var length = 0.2f + 4 * random.nextFloat();
            // beside the first and just in reach, turned from it by little enough to lie near the limits of side by side
            var lean = (float) Math.pow(10, -6 + 5 * random.nextFloat());
            var near = off(off(from, side, (radius + other) * (0.999f - 0.01f * random.nextFloat())), along,
                           length * (random.nextFloat() - 0.5f));
            var far = off(off(near, along, 0.2f + 4 * random.nextFloat()), side, lean * (random.nextFloat() - 0.5f));
            var first = new CapsuleShape(from, off(from, along, length), radius);
            var second = random.nextBoolean() ? new CapsuleShape(near, far, other) : new CapsuleShape(far, near, other);
            var one = first.collidesWith(second);
            var swapped = second.collidesWith(first);
            if (!one.collides || !swapped.collides) {
                continue;
            }
            var same = one.contactManifold.size() == swapped.contactManifold.size();
            if (same && one.contactManifold.size() == 2) {
                two++;
                for (var contact : one.contactManifold) {
                    same &= swapped.contactManifold.stream().anyMatch(p -> p.epsilonEquals(contact, 1e-4f));
                }
            }
            if (!same) {
                differ.add("pair " + i + " " + one.contactManifold + " " + swapped.contactManifold);
            }
        }
        assertTrue(two > 10_000, "only " + two + " held at two places");
        assertTrue(differ.isEmpty(), differ.size() + " differ, first " + differ.stream().limit(3).toList());
    }
}
