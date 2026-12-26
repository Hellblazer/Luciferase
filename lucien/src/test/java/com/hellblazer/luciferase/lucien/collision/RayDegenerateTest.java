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
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.Ray3D;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rays a shape's intersection arithmetic has least room for: along an axis, nearly along it, in the plane of a box
 * face, through the edge two triangles share, and level over terrain that they never reach.
 *
 * @author hal.hildebrand
 */
class RayDegenerateTest {

    private static final float RADIUS = 2;

    /**
     * Upright, from y = 16 to y = 24 round x = z = 20. A height of 8 leaves no rounding in the old quadratic's leading
     * coefficient: it is exactly zero for a ray along the axis.
     */
    private static CapsuleShape capsule() {
        return new CapsuleShape(new Point3f(20, 20, 20), 8, RADIUS);
    }

    private static Ray3D ray(float x, float y, float z, float dx, float dy, float dz) {
        return new Ray3D(new Point3f(x, y, z), new Vector3f(dx, dy, dz));
    }

    private static void assertHitAt(float distance, CollisionShape shape, Ray3D ray, float tolerance) {
        var hit = shape.intersectRay(ray);
        assertTrue(hit.intersects, () -> "missed: " + ray);
        assertEquals(distance, hit.distance, tolerance, () -> "distance along " + ray);
    }

    private static void assertMiss(CollisionShape shape, Ray3D ray) {
        assertFalse(shape.intersectRay(ray).intersects, () -> "hit: " + ray);
    }

    @Test
    void capsuleIsHitByARayAlongItsAxis() {
        assertHitAt(14, capsule(), ray(20, 0, 20, 0, 1, 0), 1e-4f);
        var hit = capsule().intersectRay(ray(20, 0, 20, 0, 1, 0));
        assertEquals(-1, hit.normal.y, 1e-4f, "the normal of the end that was entered");
        assertHitAt(14, capsule(), ray(20, 40, 20, 0, -1, 0), 1e-4f);
    }

    @Test
    void capsuleIsHitByAParallelRayInsideItsRadius() {
        assertHitAt(16 - (float) Math.sqrt(3), capsule(), ray(21, 0, 20, 0, 1, 0), 1e-4f);
    }

    @Test
    void capsuleIsMissedByAParallelRayOutsideItsRadius() {
        assertMiss(capsule(), ray(23, 0, 20, 0, 1, 0));
    }

    @Test
    void capsuleHoldingAParallelRaysOriginIsLeftThroughItsEnd() {
        assertHitAt(6, capsule(), ray(20, 20, 20, 0, 1, 0), 1e-4f);
        assertHitAt(4 + (float) Math.sqrt(3), capsule(), ray(21, 20, 20, 0, -1, 0), 1e-4f);
    }

    @Test
    void capsuleBehindAParallelRayIsMissed() {
        assertMiss(capsule(), ray(20, 0, 20, 0, -1, 0));
        assertMiss(capsule(), ray(21, 40, 20, 0, 1, 0));
    }

    @Test
    void capsuleIsLeftThroughItsSideByARayNearlyParallelToIt() {
        // 0.001 inside the side and moving out by 2e-4 a unit: it leaves the side 5 along, halfway down the capsule
        assertHitAt(5, capsule(), ray(21.999f, 16, 20, 2e-4f, 1, 0), 0.05f);
        // the same, moving in: it enters the end below, and leaves only past the far end
        assertHitAt(16 - (float) Math.sqrt(4 - 1.999 * 1.999), capsule(), ray(21.999f, 0, 20, -1e-7f, 1, 0), 0.01f);
    }

    @Test
    void capsuleIsHitByASlantedRayThatStartsBelowItsEnd() {
        // x = 10 + s and y = 1 + 2s: it reaches the side at x = 18, where y = 17
        assertHitAt(8 * (float) Math.sqrt(5), capsule(), ray(10, 1, 20, 1, 2, 0), 1e-3f);
    }

    @Test
    void capsuleWithNoLengthIsABall() {
        var ball = new CapsuleShape(new Point3f(20, 20, 20), new Point3f(20, 20, 20), RADIUS);
        assertHitAt(18, ball, ray(20, 0, 20, 0, 1, 0), 1e-4f);
        assertMiss(ball, ray(23, 0, 20, 0, 1, 0));
    }

    /** Against the distance to the segment, which is convex along a ray: find its least, then bisect to the surface. */
    @Test
    void capsuleAgreesWithItsOwnSurfaceForAnyRay() {
        var random = new Random(0x5eed);
        var from = new Point3f(18, 16, 19);
        var to = new Point3f(23, 24, 22);
        var shape = new CapsuleShape(from, to, RADIUS);
        var checked = 0;
        var hits = 0;
        for (var i = 0; i < 20_000; i++) {
            Point3f origin;
            Vector3f direction;
            if (i % 2 == 0) {
                // nearly the axis, from 1e-2 of it down to 1e-8, from somewhere close along the axis line
                origin = new Point3f();
                origin.interpolate(from, to, 5 * random.nextFloat() - 2);
                origin.add(new Point3f(6 * random.nextFloat() - 3, 6 * random.nextFloat() - 3,
                                       6 * random.nextFloat() - 3));
                var off = (float) Math.pow(10, -2 - random.nextInt(7));
                direction = new Vector3f(to.x - from.x + off * random.nextFloat(),
                                         to.y - from.y - off * random.nextFloat(),
                                         to.z - from.z + off * random.nextFloat());
                if (i % 4 == 0) {
                    direction.negate();
                }
            } else {
                // at a point near the capsule, from anywhere round it
                origin = new Point3f(12 + 16 * random.nextFloat(), 10 + 20 * random.nextFloat(),
                                     13 + 16 * random.nextFloat());
                direction = new Vector3f(16 + 9 * random.nextFloat() - origin.x,
                                         14 + 12 * random.nextFloat() - origin.y,
                                         17 + 7 * random.nextFloat() - origin.z);
            }
            var ray = new Ray3D(origin, direction);

            double low = 0, high = 100;
            for (var step = 0; step < 100; step++) {
                var a = low + (high - low) / 3;
                var b = high - (high - low) / 3;
                if (beyond(ray, a, from, to) < beyond(ray, b, from, to)) {
                    high = b;
                } else {
                    low = a;
                }
            }
            var deepest = low;
            var depth = beyond(ray, deepest, from, to);
            var start = beyond(ray, 0, from, to);
            if (Math.abs(depth) < 1e-2 || Math.abs(start) < 1e-2) {
                continue; // grazing, or starting on the surface: rounding decides
            }
            checked++;
            var hit = shape.intersectRay(ray);
            if (depth > 0) {
                assertFalse(hit.intersects, () -> "hit: " + ray);
                continue;
            }
            hits++;
            double outside = start > 0 ? 0 : 100;
            double inside = start > 0 ? deepest : 0;
            for (var step = 0; step < 100; step++) {
                var middle = (outside + inside) / 2.0;
                if (beyond(ray, middle, from, to) > 0) {
                    outside = middle;
                } else {
                    inside = middle;
                }
            }
            var expected = (float) inside;
            assertTrue(hit.intersects, () -> "missed at " + expected + ": " + ray);
            assertEquals(expected, hit.distance, 0.02f, () -> "distance along " + ray);
        }
        assertTrue(checked > 15_000 && hits > 5_000, "too few rays were judged: " + checked + " with " + hits + " hits");
    }

    /** How far outside the capsule the ray is at the distance: negative inside. */
    private static double beyond(Ray3D ray, double distance, Point3f from, Point3f to) {
        double px = ray.origin().x + distance * ray.direction().x - from.x;
        double py = ray.origin().y + distance * ray.direction().y - from.y;
        double pz = ray.origin().z + distance * ray.direction().z - from.z;
        double ax = to.x - from.x, ay = to.y - from.y, az = to.z - from.z;
        var along = Math.max(0, Math.min(1, (px * ax + py * ay + pz * az) / (ax * ax + ay * ay + az * az)));
        var x = px - along * ax;
        var y = py - along * ay;
        var z = pz - along * az;
        return Math.sqrt(x * x + y * y + z * z) - RADIUS;
    }

    @Test
    void boxIsHitByARayThatIsOnlyNearlyParallelToItsFace() {
        // 5e-5 below the box, rising 5e-7 a unit: under the bottom face for 100 units, then through it
        var box = new BoxShape(new Point3f(1000, 20, 20), 1000, 1, 1);
        assertHitAt(100, box, ray(0, 18.99995f, 20, 1, 5e-7f, 0), 5);
    }

    @Test
    void meshIsHitByARayInThePlaneOfOneOfItsBoxes() {
        // a flat square of 8 by 8 quads: the boxes of its tree meet on grid lines
        var mesh = new TriangleMeshData();
        for (var x = 0; x <= 8; x++) {
            for (var y = 0; y <= 8; y++) {
                mesh.addVertex(new Point3f(x, y, 10));
            }
        }
        for (var x = 0; x < 8; x++) {
            for (var y = 0; y < 8; y++) {
                var corner = x * 9 + y;
                mesh.addTriangle(corner, corner + 9, corner + 10);
                mesh.addTriangle(corner, corner + 10, corner + 1);
            }
        }
        var shape = new MeshShape(new Point3f(0, 0, 0), mesh);
        for (var x = 0; x <= 8; x++) {
            for (var y = 0; y <= 8; y++) {
                assertHitAt(10, shape, ray(x, y, 0, 0, 0, 1), 1e-4f);
                assertHitAt(5, shape, ray(x, y, 15, 0, 0, -1), 1e-4f);
            }
        }
    }

    @Test
    void meshOfSmallTrianglesIsHit() {
        var mesh = new TriangleMeshData();
        mesh.addVertex(new Point3f(1, 1, 1));
        mesh.addVertex(new Point3f(1.0005f, 1, 1));
        mesh.addVertex(new Point3f(1, 1.0005f, 1));
        mesh.addTriangle(0, 1, 2);
        var shape = new MeshShape(new Point3f(0, 0, 0), mesh);
        assertHitAt(1, shape, ray(1.0001f, 1.0001f, 0, 0, 0, 1), 1e-4f);
    }

    @Test
    void meshBeyondTheEndOfARayIsMissed() {
        var mesh = new TriangleMeshData();
        mesh.addVertex(new Point3f(1, 1, 10));
        mesh.addVertex(new Point3f(3, 1, 10));
        mesh.addVertex(new Point3f(1, 3, 10));
        mesh.addTriangle(0, 1, 2);
        var shape = new MeshShape(new Point3f(0, 0, 0), mesh);
        var down = ray(1.5f, 1.5f, 0, 0, 0, 1);
        assertMiss(shape, down.withMaxDistance(5));
        assertHitAt(10, shape, down.withMaxDistance(10), 1e-4f);
    }

    @Test
    void sphereFarAlongARayIsHitWhereItsSurfaceIs() {
        var sphere = new SphereShape(new Point3f(1, 1, 10_000), 1);
        assertHitAt(10_000 - (float) Math.sqrt(0.75), sphere, ray(1.5f, 1, 0, 0, 0, 1), 2e-3f);
    }

    /** The eight corners in the order a hull reads them as a box, none of them a round number. */
    private static List<Point3f> boxCorners() {
        return List.of(new Point3f(-2.1f, -2.3f, -2.7f), new Point3f(3.3f, -2.3f, -2.7f),
                       new Point3f(3.3f, 3.7f, -2.7f), new Point3f(-2.1f, 3.7f, -2.7f),
                       new Point3f(-2.1f, -2.3f, 3.9f), new Point3f(3.3f, -2.3f, 3.9f), new Point3f(3.3f, 3.7f, 3.9f),
                       new Point3f(-2.1f, 3.7f, 3.9f));
    }

    private static final int[][] BOX_TRIANGLES = { { 0, 4, 5 }, { 0, 5, 1 }, { 2, 6, 7 }, { 2, 7, 3 }, { 0, 1, 2 },
                                                   { 0, 2, 3 }, { 5, 4, 7 }, { 5, 7, 6 }, { 4, 0, 3 }, { 4, 3, 7 },
                                                   { 1, 5, 6 }, { 1, 6, 2 } };

    /**
     * Rays from outside, each through a point on an edge that two triangles share and on into the box, so the near side
     * of the box is that point.
     */
    private static void assertNoRaySlipsBetweenTriangles(CollisionShape shape, Point3f at) {
        var random = new Random(0x0dd);
        var corners = boxCorners();
        var centre = new Point3f(at.x + 0.6f, at.y + 0.7f, at.z + 0.6f);
        var missed = 0;
        var rays = 0;
        for (var triangle : BOX_TRIANGLES) {
            for (var edge = 0; edge < 3; edge++) {
                var from = new Point3f(corners.get(triangle[edge]));
                var to = new Point3f(corners.get(triangle[(edge + 1) % 3]));
                from.add(at);
                to.add(at);
                for (var i = 0; i < 500; i++) {
                    var on = new Point3f();
                    on.interpolate(from, to, 0.05f + 0.9f * random.nextFloat());
                    var direction = new Vector3f();
                    direction.sub(centre, on);
                    direction.normalize();
                    direction.x += 0.2f * (random.nextFloat() - 0.5f);
                    direction.y += 0.2f * (random.nextFloat() - 0.5f);
                    direction.z += 0.2f * (random.nextFloat() - 0.5f);
                    direction.normalize();
                    var origin = new Point3f();
                    origin.scaleAdd(-10, direction, on);
                    var hit = shape.intersectRay(new Ray3D(origin, direction));
                    rays++;
                    if (!hit.intersects || Math.abs(hit.distance - 10) > 1e-2f) {
                        missed++;
                    }
                }
            }
        }
        assertEquals(0, missed, "of " + rays + " rays through shared edges, this many passed them by");
    }

    @Test
    void hullIsHitThroughTheEdgesItsFacesShare() {
        var at = new Point3f(17.3f, 23.9f, 31.7f);
        assertNoRaySlipsBetweenTriangles(new ConvexHullShape(at, boxCorners()), at);
    }

    @Test
    void meshIsHitThroughTheEdgesItsTrianglesShare() {
        var at = new Point3f(17.3f, 23.9f, 31.7f);
        var mesh = new TriangleMeshData();
        boxCorners().forEach(mesh::addVertex);
        for (var triangle : BOX_TRIANGLES) {
            mesh.addTriangle(triangle[0], triangle[1], triangle[2]);
        }
        assertNoRaySlipsBetweenTriangles(new MeshShape(at, mesh), at);
    }

    /** The containment test counts what a ray along x crosses, and here that ray runs through a shared edge. */
    @Test
    void meshHoldsThePointWhoseRayRunsThroughASharedEdge() {
        var mesh = new TriangleMeshData();
        for (var x : new float[] { 1, 3 }) {
            for (var y : new float[] { 1, 3 }) {
                for (var z : new float[] { 1, 3 }) {
                    mesh.addVertex(new Point3f(x, y, z));
                }
            }
        }
        for (var face : new int[][] { { 0, 1, 3, 2 }, { 4, 5, 7, 6 }, { 0, 1, 5, 4 }, { 2, 3, 7, 6 }, { 0, 2, 6, 4 },
                                      { 1, 3, 7, 5 } }) {
            mesh.addTriangle(face[0], face[1], face[2]);
            mesh.addTriangle(face[0], face[2], face[3]);
        }
        for (var x = 0; x <= 8; x++) {
            for (var y = 0; y <= 8; y++) {
                for (var z = 0; z <= 8; z++) {
                    var point = new Point3f(x * 0.5f, y * 0.5f, z * 0.5f);
                    var onSurface = (x == 2 || x == 6 || y == 2 || y == 6 || z == 2 || z == 6);
                    if (onSurface) {
                        continue;
                    }
                    var inside = x > 2 && x < 6 && y > 2 && y < 6 && z > 2 && z < 6;
                    assertEquals(inside, mesh.containsPoint(point), "contains " + point);
                }
            }
        }
    }

    /** Ground at y = 10 to 14: high along x = 10, level with the bottom everywhere else. */
    private static HeightmapShape ridge() {
        return new HeightmapShape(new Point3f(10, 10, 10), new float[][] { { 4, 4, 4 }, { 0, 0, 0 }, { 0, 0, 0 } }, 1);
    }

    @Test
    void heightmapIsHitFromAboveAlongItsEdge() {
        var flat = new HeightmapShape(new Point3f(10, 10, 10), new float[3][3], 1);
        for (var x = 10; x <= 12; x++) {
            for (var z = 10; z <= 12; z++) {
                assertHitAt(10, flat, ray(x, 20, z, 0, -1, 0), 1e-2f);
            }
        }
    }

    @Test
    void heightmapIsHitAtItsSideAndNotBeforeIt() {
        assertHitAt(10, ridge(), ray(0, 12, 11, 1, 0, 0), 2e-2f);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void heightmapIsLeftBehindByARayThatNeverReachesTheGround() {
        // level over the low ground, away from the ridge
        assertMiss(ridge(), ray(11.5f, 12, 11, 1, 0, 0));
        // and straight up from above it
        assertMiss(ridge(), ray(11.5f, 13, 11, 0, 1, 0));
    }

    @Test
    void heightmapOneSampleWideIsHit() {
        var strip = new HeightmapShape(new Point3f(10, 10, 10), new float[][] { { 0, 0, 0 } }, 1);
        assertHitAt(10, strip, ray(10, 20, 11, 0, -1, 0), 1e-2f);
    }
}
