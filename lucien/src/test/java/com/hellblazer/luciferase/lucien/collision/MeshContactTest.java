// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The contact of a sphere or a capsule with a mesh, and of a mesh triangle that crosses a convex hull, against figures
 * worked out here another way: the nearest distance of a segment and a triangle by narrowing down along the segment,
 * and whether a triangle meets a hull by cutting it to the hull's faces.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class MeshContactTest {

    private static final int CASES = 4000;

    // The oracle

    /** The point of a triangle nearest {@code p}: the foot on its plane if that is inside, else on an edge. */
    static Point3d nearest(Point3d p, Point3d[] t) {
        var normal = planeNormal(t);
        var foot = new Point3d();
        foot.scaleAdd(-height(p, t, normal), normal, p);
        var inside = true;
        for (var i = 0; i < 3; i++) {
            var edge = minus(t[(i + 1) % 3], t[i]);
            var across = new Vector3d();
            across.cross(edge, minus(foot, t[i]));
            inside &= across.dot(normal) >= 0;
        }
        if (inside) {
            return foot;
        }
        Point3d best = null;
        for (var i = 0; i < 3; i++) {
            var edge = minus(t[(i + 1) % 3], t[i]);
            var along = Math.max(0, Math.min(1, minus(p, t[i]).dot(edge) / edge.lengthSquared()));
            var on = new Point3d();
            on.scaleAdd(along, edge, t[i]);
            if (best == null || on.distance(p) < best.distance(p)) {
                best = on;
            }
        }
        return best;
    }

    /** The nearest points of a segment and a triangle: the distance along the segment has one low, so narrow to it. */
    static Point3d[] nearest(Point3d a, Point3d b, Point3d[] t) {
        var low = 0.0;
        var high = 1.0;
        for (var i = 0; i < 200; i++) {
            var first = low + (high - low) / 3;
            var second = high - (high - low) / 3;
            var p = between(a, b, first);
            var q = between(a, b, second);
            if (p.distance(nearest(p, t)) < q.distance(nearest(q, t))) {
                high = second;
            } else {
                low = first;
            }
        }
        var on = between(a, b, low);
        return new Point3d[] { on, nearest(on, t) };
    }

    private static Point3d between(Point3d a, Point3d b, double along) {
        var on = new Point3d();
        on.interpolate(a, b, along);
        return on;
    }

    private static Vector3d minus(Point3d to, Point3d from) {
        var difference = new Vector3d();
        difference.sub(to, from);
        return difference;
    }

    private static Vector3d planeNormal(Point3d[] t) {
        var normal = new Vector3d();
        normal.cross(minus(t[1], t[0]), minus(t[2], t[0]));
        normal.normalize();
        return normal;
    }

    private static double height(Point3d p, Point3d[] t, Vector3d normal) {
        return minus(p, t[0]).dot(normal);
    }

    /** Whether any of the triangle is left when it is cut to the inside of every half space. */
    static boolean meets(Point3d[] triangle, List<double[]> halfSpaces, Vector3d moved) {
        var polygon = new ArrayList<Point3d>();
        for (var corner : triangle) {
            var at = new Point3d(corner);
            at.add(moved);
            polygon.add(at);
        }
        for (var h : halfSpaces) {
            var kept = new ArrayList<Point3d>();
            for (var i = 0; i < polygon.size(); i++) {
                var p = polygon.get(i);
                var q = polygon.get((i + 1) % polygon.size());
                var a = h[0] * p.x + h[1] * p.y + h[2] * p.z - h[3];
                var b = h[0] * q.x + h[1] * q.y + h[2] * q.z - h[3];
                if (a <= 0) {
                    kept.add(p);
                }
                if ((a < 0 && b > 0) || (a > 0 && b < 0)) {
                    kept.add(between(p, q, a / (a - b)));
                }
            }
            polygon = kept;
            if (polygon.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    // Shapes

    static Point3f point(Random random, float from, float to) {
        return new Point3f(from + (to - from) * random.nextFloat(), from + (to - from) * random.nextFloat(),
                           from + (to - from) * random.nextFloat());
    }

    static MeshShape mesh(Point3f[] corners) {
        var data = new TriangleMeshData();
        for (var corner : corners) {
            data.addVertex(new Point3f(corner));
        }
        data.addTriangle(0, 1, 2);
        return new MeshShape(new Point3f(), data);
    }

    static Point3d[] doubles(Point3f[] corners) {
        return new Point3d[] { new Point3d(corners[0]), new Point3d(corners[1]), new Point3d(corners[2]) };
    }

    // Sphere and capsule against a mesh

    /**
     * What a capsule, or a sphere as a segment of no length, against one triangle must report, checked for both ways of
     * naming the two. Returns whether the segment met the triangle.
     */
    private static boolean check(CollisionShape shape, Point3f a, Point3f b, float radius, Point3f[] corners,
                                 String at) {
        var triangle = doubles(corners);
        var near = nearest(new Point3d(a), new Point3d(b), triangle);
        var distance = near[0].distance(near[1]);
        if (Math.abs(distance - radius) < 1e-3) {
            return false; // too close to call
        }
        var mesh = mesh(corners);

        var result = shape.collidesWith(mesh);
        var turned = mesh.collidesWith(shape);

        assertEquals(distance < radius, result.collides, at + ": " + distance + " from a radius of " + radius);
        assertEquals(result.collides, turned.collides, at + " either way round");
        if (!result.collides) {
            return false;
        }
        var fromMesh = new Vector3d(result.contactNormal);
        var back = new Vector3f(result.contactNormal);
        back.add(turned.contactNormal);
        assertTrue(back.length() < 1e-4f, at + ": the mesh first turns the normal");
        var toMesh = new Vector3f(result.normalFromFirst());
        toMesh.add(result.contactNormal);
        assertTrue(toMesh.length() < 1e-4f, at + ": from the shape to the mesh is against the contact normal");

        if (distance > 1e-3) {
            var expected = minus(near[0], near[1]);
            expected.normalize();
            expected.sub(fromMesh);
            assertTrue(expected.length() < 1e-2, at + ": normal " + result.contactNormal + " off by " + expected);
            assertEquals(radius - distance, result.penetrationDepth, 1e-3, at + " depth");
            assertTrue(new Point3d(result.contactPoint).distance(near[1]) < 1e-2, at + " contact on the triangle");
            return false;
        }
        if (distance > 1e-7) {
            return false;
        }
        // the segment meets the triangle: out along the triangle's normal, the shorter of the two ways
        var normal = planeNormal(triangle);
        var lowest = Math.min(height(new Point3d(a), triangle, normal), height(new Point3d(b), triangle, normal));
        var highest = Math.max(height(new Point3d(a), triangle, normal), height(new Point3d(b), triangle, normal));
        assertEquals(Math.min(radius - lowest, radius + highest), result.penetrationDepth, 1e-3, at + " depth");
        var move = new Vector3d(fromMesh);
        move.scale(result.penetrationDepth + 1e-3);
        var from = new Point3d(a);
        from.add(move);
        var to = new Point3d(b);
        to.add(move);
        var after = nearest(from, to, triangle);
        assertTrue(after[0].distance(after[1]) >= radius, at + ": clear once moved");
        return true;
    }

    @Test
    void aSphereAgainstAMeshIsPushedFromTheNearestPoint() {
        var random = new Random(21);
        var colliding = 0;
        for (var i = 0; i < CASES; i++) {
            var corners = new Point3f[] { point(random, 10, 20), point(random, 10, 20), point(random, 10, 20) };
            var centre = point(random, 8, 22);
            var radius = 0.5f + 3 * random.nextFloat();
            var sphere = new SphereShape(centre, radius);

            check(sphere, centre, centre, radius, corners, "sphere " + i);
            if (sphere.collidesWith(mesh(corners)).collides) {
                colliding++;
            }
        }
        assertTrue(colliding > CASES / 20, "enough spheres met their triangle: " + colliding);
    }

    @Test
    void aCapsuleAgainstAMeshHasTheDepthAndNormalOfItsNearestPoints() {
        var random = new Random(22);
        var colliding = 0;
        var meeting = 0;
        for (var i = 0; i < CASES; i++) {
            var corners = new Point3f[] { point(random, 10, 20), point(random, 10, 20), point(random, 10, 20) };
            var a = point(random, 8, 22);
            var b = point(random, 8, 22);
            var radius = 0.25f + 2 * random.nextFloat();
            var capsule = new CapsuleShape(a, b, radius);

            if (check(capsule, a, b, radius, corners, "capsule " + i)) {
                meeting++;
            }
            if (capsule.collidesWith(mesh(corners)).collides) {
                colliding++;
            }
        }
        assertTrue(colliding > CASES / 10, "enough capsules met their triangle: " + colliding);
        assertTrue(meeting > CASES / 50, "enough segments went through their triangle: " + meeting);
    }

    /** The deepest of the triangles answers, whichever comes first in the mesh. */
    @Test
    void theDeepestTriangleOfAMeshAnswers() {
        for (var order : new int[][] { { 0, 1 }, { 1, 0 } }) {
            var heights = new float[] { 10, 10.5f };
            var data = new TriangleMeshData();
            for (var i = 0; i < 2; i++) {
                var y = heights[order[i]];
                data.addVertex(new Point3f(5, y, 5));
                data.addVertex(new Point3f(5, y, 20));
                data.addVertex(new Point3f(20, y, 5));
                data.addTriangle(3 * i, 3 * i + 1, 3 * i + 2);
            }
            var mesh = new MeshShape(new Point3f(), data);
            var capsule = new CapsuleShape(new Point3f(8, 11, 8), new Point3f(10, 11, 8), 2);

            var result = capsule.collidesWith(mesh);

            assertEquals(1.5f, result.penetrationDepth, 1e-4f, "against the higher triangle");
            assertEquals(1, result.contactNormal.y, 1e-4f, "up, toward the capsule");
        }
    }

    /** A sphere centred on a triangle, and a capsule across a triangle that has no area, have no side to come from. */
    @Test
    void aShapeWithNoSideToComeFromIsStillPushedItsRadius() {
        var flat = mesh(new Point3f[] { new Point3f(5, 10, 5), new Point3f(5, 10, 20), new Point3f(20, 10, 5) });

        var onIt = new SphereShape(new Point3f(8, 10, 8), 2).collidesWith(flat);

        assertEquals(2, onIt.penetrationDepth, 1e-5f);
        assertEquals(1, Math.abs(onIt.contactNormal.y), 1e-5f, "off its plane");

        var line = mesh(new Point3f[] { new Point3f(5, 10, 5), new Point3f(10, 10, 5), new Point3f(20, 10, 5) });

        var across = new CapsuleShape(new Point3f(8, 10, 3), new Point3f(8, 10, 7), 1).collidesWith(line);

        assertEquals(1, across.penetrationDepth, 1e-5f);
        assertEquals(1, across.contactNormal.length(), 1e-5f);
        assertEquals(1, Math.abs(across.contactNormal.y), 1e-5f, "across the capsule and the line");
    }

    private static MeshShape mesh(List<Point3f> corners, int[][] faces) {
        var data = new TriangleMeshData();
        corners.forEach(c -> data.addVertex(new Point3f(c)));
        for (var face : faces) {
            data.addTriangle(face[0], face[1], face[2]);
        }
        return new MeshShape(new Point3f(), data);
    }

    /** A flat floor at {@code y = 5} over 10 by 10, in squares of side {@code step}, two triangles to a square. */
    private static MeshShape floor(float step) {
        var across = Math.round(10 / step);
        var corners = new ArrayList<Point3f>();
        var faces = new int[2 * across * across][];
        for (var x = 0; x <= across; x++) {
            for (var z = 0; z <= across; z++) {
                corners.add(new Point3f(x * step, 5, z * step));
            }
        }
        for (var x = 0; x < across; x++) {
            for (var z = 0; z < across; z++) {
                var at = x * (across + 1) + z;
                faces[2 * (x * across + z)] = new int[] { at, at + across + 1, at + across + 2 };
                faces[2 * (x * across + z) + 1] = new int[] { at, at + across + 2, at + 1 };
            }
        }
        return mesh(corners, faces);
    }

    private static final int[][] BOX_FACES = { { 0, 1, 2 }, { 1, 3, 2 }, { 4, 6, 5 }, { 5, 6, 7 }, { 0, 4, 1 },
                                               { 1, 4, 5 }, { 2, 3, 6 }, { 3, 7, 6 }, { 0, 2, 4 }, { 2, 6, 4 },
                                               { 1, 5, 3 }, { 3, 5, 7 } };

    /**
     * A box of side and height 1 and a spike with its point down, each dipping 0.1 to 0.5 into a floor, at seeded places:
     * one move by the depth against {@code normalFromFirst()} brings every corner back above the floor, however finely
     * the floor is divided.
     */
    @Test
    void aMeshDippingIntoAFloorIsLiftedOutByOneMove() {
        var random = new Random(27);
        for (var step : new float[] { 10, 2.5f, 1, 0.25f }) {
            var floor = floor(step);
            for (var i = 0; i < 50; i++) {
                var x = 1 + 7 * random.nextFloat();
                var z = 1 + 7 * random.nextFloat();
                var low = 5 - 0.1f - 0.4f * random.nextFloat();
                var box = new ArrayList<Point3f>();
                for (var c = 0; c < 8; c++) {
                    box.add(new Point3f(x + (c >> 2 & 1), low + (c >> 1 & 1), z + (c & 1)));
                }
                var spike = List.of(new Point3f(x, low, z), new Point3f(x - 0.5f, low + 1, z - 0.4f),
                                    new Point3f(x + 0.6f, low + 1, z - 0.3f), new Point3f(x, low + 1, z + 0.6f));
                var shapes = List.of(mesh(box, BOX_FACES),
                                     mesh(spike, new int[][] { { 0, 1, 2 }, { 0, 2, 3 }, { 0, 3, 1 }, { 1, 3, 2 } }));
                for (var shape : shapes) {
                    var at = (shape == shapes.getFirst() ? "box" : "spike") + " " + i + " on squares of " + step;

                    var result = shape.collidesWith(floor);

                    assertTrue(result.collides, at);
                    var move = result.normalFromFirst();
                    move.scale(-(result.penetrationDepth + 1e-4f));
                    for (var corner = 0; corner < shape.getMeshData().getVertexCount(); corner++) {
                        var lifted = shape.getMeshData().getVertex(corner).y + move.y;
                        assertTrue(lifted >= 5, at + ": a corner at " + lifted + " after moving " + move);
                    }
                }
            }
        }
    }

    /**
     * Two meshes answer with the first pair of triangles that meet, measured against the plane of the second mesh's
     * triangle, so the two orders need not agree: a spike {@code 0.2} into a floor is measured against the floor, and
     * the floor under the spike against a face of the spike.
     */
    @Test
    void aPairOfMeshesIsMeasuredAgainstThePlaneOfTheSecond() {
        var floor = mesh(List.of(new Point3f(0, 10, 0), new Point3f(20, 10, 0), new Point3f(20, 10, 20),
                                 new Point3f(0, 10, 20)), new int[][] { { 0, 1, 2 }, { 0, 2, 3 } });
        var corners = List.of(new Point3f(14, 9.8f, 5), new Point3f(13, 12, 4), new Point3f(15, 12, 4),
                              new Point3f(14, 12, 6));
        var faces = new int[][] { { 0, 1, 2 }, { 0, 2, 3 }, { 0, 3, 1 }, { 1, 3, 2 } };
        var spike = mesh(corners, faces);

        var result = spike.collidesWith(floor);
        var turned = floor.collidesWith(spike);

        assertEquals(0.2f, result.penetrationDepth, 1e-4f);
        assertEquals(-1, result.normalFromFirst().y, 1e-4f, "down, from the spike to the floor");
        assertTrue(turned.collides);
        assertTrue(turned.penetrationDepth > 1, "not the same move the other way about: " + turned.penetrationDepth);
        var along = new Vector3d(turned.normalFromFirst());
        var acrossAFace = false;
        for (var face : faces) {
            var triangle = doubles(new Point3f[] { corners.get(face[0]), corners.get(face[1]), corners.get(face[2]) });
            acrossAFace |= Math.abs(planeNormal(triangle).dot(along)) > 1 - 1e-4;
        }
        assertTrue(acrossAFace, "square to a face of the spike: " + along);
    }

    // A mesh triangle crossing a hull

    static List<double[]> halfSpaces(Point3f[] corners, int[][] faces) {
        var centre = new Point3d();
        for (var corner : corners) {
            centre.add(new Point3d(corner));
        }
        centre.scale(1.0 / corners.length);
        var halfSpaces = new ArrayList<double[]>();
        for (var face : faces) {
            var triangle = doubles(new Point3f[] { corners[face[0]], corners[face[1]], corners[face[2]] });
            var normal = planeNormal(triangle);
            var offset = minus(triangle[0], new Point3d()).dot(normal);
            var inward = normal.dot(minus(centre, new Point3d())) > offset;
            if (inward) {
                normal.negate();
                offset = -offset;
            }
            halfSpaces.add(new double[] { normal.x, normal.y, normal.z, offset });
        }
        return halfSpaces;
    }

    private static boolean outsideAll(Point3d[] triangle, List<double[]> halfSpaces) {
        for (var p : triangle) {
            if (halfSpaces.stream().allMatch(h -> h[0] * p.x + h[1] * p.y + h[2] * p.z - h[3] <= 1e-3)) {
                return false;
            }
        }
        return true;
    }

    static Vector3d direction(Random random) {
        var d = new Vector3d(random.nextGaussian(), random.nextGaussian(), random.nextGaussian());
        d.normalize();
        return d;
    }

    /**
     * Triangles that cross a hull, with no corner inside it or with one: moving the mesh by the depth along the contact
     * normal takes the triangle clear, and no direction tried does so with less.
     */
    private static void checkCrossing(Point3f[] hullCorners, int[][] faces, int seed, boolean cornerInside) {
        var hull = new ConvexHullShape(new Point3f(), List.of(hullCorners));
        var halfSpaces = halfSpaces(hullCorners, faces);
        var random = new Random(seed);
        var crossing = 0;
        var still = new ArrayList<String>();
        var shorter = new ArrayList<String>();
        for (var i = 0; crossing < 300; i++) {
            assertTrue(i < 200_000, "triangles that cross the hull: " + crossing);
            var corners = new Point3f[] { point(random, 4, 20), point(random, 4, 20), point(random, 4, 20) };
            var triangle = doubles(corners);
            if (outsideAll(triangle, halfSpaces) == cornerInside || !meets(triangle, halfSpaces, new Vector3d())) {
                continue;
            }
            crossing++;
            var mesh = mesh(corners);

            var result = mesh.collidesWith(hull);

            assertTrue(result.collides, "triangle " + i + " crosses the hull");
            var move = new Vector3d(result.contactNormal);
            move.scale(-1);
            var fromFirst = new Vector3d(result.normalFromFirst());
            move.sub(fromFirst);
            assertTrue(move.length() < 1e-4, "triangle " + i + ": the normal is from the hull to the mesh");
            var contact = new Point3d(result.contactPoint);
            assertTrue(contact.distance(nearest(contact, triangle)) < 1e-3
                       && !outsideAll(new Point3d[] { contact, contact, contact }, halfSpaces),
                       "triangle " + i + ": the contact is on the triangle, in the hull: " + contact);
            move.set(result.contactNormal);
            move.scale(result.penetrationDepth + 1e-3);
            if (meets(triangle, halfSpaces, move)) {
                still.add("triangle " + i + " by " + result.penetrationDepth + " along " + result.contactNormal);
            }
            for (var tried = 0; tried < 200 && result.penetrationDepth > 0.05f; tried++) {
                var other = direction(random);
                other.scale(result.penetrationDepth - 0.02);
                if (!meets(triangle, halfSpaces, other)) {
                    shorter.add("triangle " + i + " clear by less than " + result.penetrationDepth + " along " + other);
                    break;
                }
            }
        }
        assertEquals(List.of(), still.subList(0, Math.min(3, still.size())),
                     still.size() + " of " + crossing + " still in the hull once moved");
        assertEquals(List.of(), shorter.subList(0, Math.min(3, shorter.size())),
                     shorter.size() + " of " + crossing + " clear by a shorter move");
    }

    static Point3f[] cube() {
        var corners = new Point3f[8];
        for (var i = 0; i < 8; i++) {
            corners[i] = new Point3f((i & 4) == 0 ? 10 : 14, (i & 2) == 0 ? 10 : 14, (i & 1) == 0 ? 10 : 14);
        }
        return corners;
    }

    static final int[][] CUBE_FACES = { { 0, 1, 2 }, { 4, 5, 6 }, { 0, 1, 4 }, { 2, 3, 6 }, { 0, 2, 4 },
                                                { 1, 3, 5 } };

    static Point3f[] slanted() {
        return new Point3f[] { new Point3f(9, 9, 9), new Point3f(16, 10, 11), new Point3f(11, 16, 10),
                               new Point3f(12, 11, 17) };
    }

    static final int[][] SLANTED_FACES = { { 0, 1, 2 }, { 0, 1, 3 }, { 0, 2, 3 }, { 1, 2, 3 } };

    @Test
    void aTriangleCrossingACubeIsPushedOutOfIt() {
        checkCrossing(cube(), CUBE_FACES, 23, false);
    }

    @Test
    void aTriangleCrossingASlantedHullIsPushedOutOfIt() {
        checkCrossing(slanted(), SLANTED_FACES, 24, false);
    }

    @Test
    void aTriangleWithACornerInACubeIsPushedWhollyOutOfIt() {
        checkCrossing(cube(), CUBE_FACES, 25, true);
    }

    @Test
    void aTriangleWithACornerInASlantedHullIsPushedWhollyOutOfIt() {
        checkCrossing(slanted(), SLANTED_FACES, 26, true);
    }

    /** The deepest of the triangles answers, whichever comes first in the mesh. */
    @Test
    void theDeepestTriangleOfAMeshInAHullAnswers() {
        var hull = new ConvexHullShape(new Point3f(), List.of(cube()));
        for (var order : new int[][] { { 0, 1 }, { 1, 0 } }) {
            var heights = new float[] { 13.75f, 12.5f };
            var data = new TriangleMeshData();
            for (var i = 0; i < 2; i++) {
                var y = heights[order[i]];
                data.addVertex(new Point3f(0, y, 0));
                data.addVertex(new Point3f(0, y, 40));
                data.addVertex(new Point3f(40, y, 0));
                data.addTriangle(3 * i, 3 * i + 1, 3 * i + 2);
            }
            var mesh = new MeshShape(new Point3f(), data);

            var result = mesh.collidesWith(hull);

            assertEquals(1.5f, result.penetrationDepth, 1e-4f, "against the lower triangle");
            assertEquals(1, Math.abs(result.contactNormal.y), 1e-4f, "across the triangle");
        }
    }
}
