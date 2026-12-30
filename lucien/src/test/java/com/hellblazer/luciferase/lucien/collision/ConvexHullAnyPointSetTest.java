// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.Ray3D;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@link ConvexHullShape} is the convex hull of its points, in whatever order they come. The oracle knows no faces: a
 * point is inside when it is on the inner side of every plane through three of the points that has all the others on one
 * side, and a ray is clipped by those planes.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ConvexHullAnyPointSetTest {

    enum Points {
        SHUFFLED_BOX, TETRAHEDRON, RANDOM, GRID
    }

    /** Points with no negative coordinate, as a ray's origin may have none. */
    private static List<Point3f> points(Points kind, Random random) {
        var points = new ArrayList<Point3f>();
        switch (kind) {
            case SHUFFLED_BOX -> {
                for (var i = 0; i < 8; i++) {
                    points.add(new Point3f((i & 1) == 0 ? 5.9f : 11.3f, (i & 2) == 0 ? 5.7f : 11.7f,
                                           (i & 4) == 0 ? 5.3f : 11.9f));
                }
                Collections.shuffle(points, random);
            }
            case TETRAHEDRON -> {
                for (var i = 0; i < 4; i++) {
                    points.add(new Point3f(4 + 8 * random.nextFloat(), 4 + 8 * random.nextFloat(),
                                           4 + 8 * random.nextFloat()));
                }
            }
            case RANDOM -> {
                var count = 5 + random.nextInt(20);
                for (var i = 0; i < count; i++) {
                    points.add(new Point3f(4 + 8 * random.nextFloat(), 4 + 8 * random.nextFloat(),
                                           4 + 8 * random.nextFloat()));
                }
            }
            // many points in one plane or one line, some of them twice, and most not on the hull
            case GRID -> {
                for (var corner = 0; corner < 4; corner++) {
                    points.add(new Point3f(6 + (corner == 1 ? 3 : 0), 6 + (corner == 2 ? 3 : 0),
                                           6 + (corner == 3 ? 3 : 0)));
                }
                for (var i = 0; i < 20; i++) {
                    points.add(new Point3f(6 + random.nextInt(4), 6 + random.nextInt(4), 6 + random.nextInt(4)));
                }
                Collections.shuffle(points, random);
            }
        }
        return points;
    }

    /** A supporting plane: every point has {@code normal . (p - on) <= 0}. */
    private record Plane(BigDecimal[] normal, BigDecimal[] on) {
        int side(BigDecimal[] p) {
            var sum = BigDecimal.ZERO;
            for (var i = 0; i < 3; i++) {
                sum = sum.add(normal[i].multiply(p[i].subtract(on[i])));
            }
            return sum.signum();
        }
    }

    private static BigDecimal[] exact(Point3f p) {
        return new BigDecimal[] { new BigDecimal(p.x), new BigDecimal(p.y), new BigDecimal(p.z) };
    }

    private static List<Plane> supportingPlanes(List<Point3f> points) {
        var all = points.stream().map(ConvexHullAnyPointSetTest::exact).toList();
        var planes = new ArrayList<Plane>();
        for (var i = 0; i < all.size(); i++) {
            for (var j = i + 1; j < all.size(); j++) {
                for (var k = j + 1; k < all.size(); k++) {
                    var a = all.get(i);
                    var u = new BigDecimal[3];
                    var v = new BigDecimal[3];
                    for (var axis = 0; axis < 3; axis++) {
                        u[axis] = all.get(j)[axis].subtract(a[axis]);
                        v[axis] = all.get(k)[axis].subtract(a[axis]);
                    }
                    var normal = new BigDecimal[] { u[1].multiply(v[2]).subtract(u[2].multiply(v[1])),
                                                    u[2].multiply(v[0]).subtract(u[0].multiply(v[2])),
                                                    u[0].multiply(v[1]).subtract(u[1].multiply(v[0])) };
                    if (normal[0].signum() == 0 && normal[1].signum() == 0 && normal[2].signum() == 0) {
                        continue;
                    }
                    var plane = new Plane(normal, a);
                    var above = false;
                    var below = false;
                    for (var p : all) {
                        var side = plane.side(p);
                        above |= side > 0;
                        below |= side < 0;
                    }
                    if (!above) {
                        planes.add(plane);
                    } else if (!below) {
                        planes.add(new Plane(new BigDecimal[] { normal[0].negate(), normal[1].negate(),
                                                                normal[2].negate() }, a));
                    }
                }
            }
        }
        return planes;
    }

    /** The distance at which the ray first meets the surface, -1 for a miss, null where it only grazes. */
    private static Double clip(List<Plane> planes, Ray3D ray) {
        var enter = Double.NEGATIVE_INFINITY;
        var leave = Double.POSITIVE_INFINITY;
        var origin = ray.origin();
        var direction = ray.direction();
        for (var plane : planes) {
            var nx = plane.normal[0].doubleValue();
            var ny = plane.normal[1].doubleValue();
            var nz = plane.normal[2].doubleValue();
            var toward = nx * direction.x + ny * direction.y + nz * direction.z;
            var above = nx * (origin.x - plane.on[0].doubleValue()) + ny * (origin.y - plane.on[1].doubleValue())
            + nz * (origin.z - plane.on[2].doubleValue());
            if (toward == 0) {
                if (above > 0) {
                    return -1.0;
                }
            } else if (toward < 0) {
                enter = Math.max(enter, -above / toward);
            } else {
                leave = Math.min(leave, -above / toward);
            }
        }
        if (Math.abs(leave - enter) < 1e-4 || Math.abs(leave) < 1e-4) {
            return null;
        }
        if (enter > leave || leave < 0) {
            return -1.0;
        }
        return enter >= 0 ? enter : leave;
    }

    @ParameterizedTest
    @EnumSource(Points.class)
    void raysAndPointsAgreeWithTheSupportingPlanes(Points kind) {
        var random = new Random(31 + kind.ordinal());
        var inside = 0;
        var hits = 0;
        for (var set = 0; set < 20; set++) {
            var points = points(kind, random);
            var planes = supportingPlanes(points);
            var hull = new ConvexHullShape(new Point3f(), points);
            for (var query = 0; query < 200; query++) {
                var point = kind == Points.GRID ? new Point3f(5 + random.nextInt(5), 5 + random.nextInt(5),
                                                              5 + random.nextInt(5))
                                                : new Point3f(3 + 10 * random.nextFloat(), 3 + 10 * random.nextFloat(),
                                                              3 + 10 * random.nextFloat());
                if (query % 2 == 1) {
                    // among the points, so that it is in the hull or on it
                    point.interpolate(points.get(random.nextInt(points.size())),
                                      points.get(random.nextInt(points.size())), random.nextFloat());
                    point.interpolate(points.get(random.nextInt(points.size())), random.nextFloat());
                }
                var expected = planes.stream().allMatch(plane -> plane.side(exact(point)) <= 0);
                assertEquals(expected, hull.containsPoint(point), point + " in the hull of " + points);
                inside += expected ? 1 : 0;

                var origin = new Point3f(16 * random.nextFloat(), 16 * random.nextFloat(), 16 * random.nextFloat());
                var at = new Point3f();
                at.interpolate(points.get(random.nextInt(points.size())), points.get(random.nextInt(points.size())),
                               random.nextFloat());
                var toward = new Vector3f(at.x - origin.x + 0.3f * random.nextFloat(), at.y - origin.y,
                                          at.z - origin.z);
                var ray = new Ray3D(origin, toward);
                var distance = clip(planes, ray);
                if (distance == null) {
                    continue;
                }
                var hit = hull.intersectRay(ray);
                assertEquals(distance >= 0, hit.intersects, ray + " at the hull of " + points);
                if (hit.intersects) {
                    assertEquals(distance, hit.distance, 1e-3, ray + " at the hull of " + points);
                    hits++;
                }
            }
        }
        assertTrue(inside > 100 && hits > 1000, "queries that meet the hull: inside " + inside + ", hit " + hits);
    }

    /** A flat hull holds nothing off its triangle, so a sphere beside its plane does not meet it. */
    @Test
    void aSphereAwayFromAFlatHullDoesNotMeetIt() {
        var hull = new ConvexHullShape(new Point3f(), List.of(new Point3f(0, 0, 10), new Point3f(10, 0, 10),
                                                              new Point3f(5, 10, 10)));
        for (var z : new float[] { 2, 18 }) {
            assertFalse(hull.collidesWith(new SphereShape(new Point3f(5, 5, z), 3)).collides, "a sphere at z " + z);
        }
    }

    @Test
    void pointsThatEncloseNoVolumeAreRefused() {
        var origin = new Point3f();
        var line = List.of(new Point3f(0, 0, 0), new Point3f(1, 1, 1), new Point3f(2, 2, 2), new Point3f(5, 5, 5));
        var flat = List.of(new Point3f(0, 0, 1), new Point3f(1, 0, 1), new Point3f(0, 1, 1), new Point3f(1, 1, 1),
                           new Point3f(0.5f, 0.5f, 1));
        // in the plane z = x + y, on numbers no tenth is exact in
        var tilted = List.of(new Point3f(0.25f, 0.5f, 0.75f), new Point3f(1.5f, 0.5f, 2), new Point3f(0.25f, 2, 2.25f),
                             new Point3f(1.5f, 2, 3.5f));
        var one = Collections.nCopies(6, new Point3f(3, 3, 3));

        var three = List.of(new Point3f(0, 0, 0), new Point3f(1, 1, 1), new Point3f(2, 2, 2));
        for (var points : List.of(line, three, flat, tilted, one, List.of(new Point3f(), new Point3f(1, 0, 0)))) {
            assertThrows(IllegalArgumentException.class, () -> new ConvexHullShape(origin, points), points.toString());
        }
    }

    /**
     * Points exactly in the plane z = x + y, whose coordinates take all of a float: the determinant of four of them is
     * nothing, and in double it need not come out so.
     */
    @Test
    void pointsInAPlaneThatDoubleRoundsOffItAreRefused() {
        var random = new Random(17);
        var unit = 1.0f / (1 << 22);
        for (var set = 0; set < 200; set++) {
            var points = new ArrayList<Point3f>();
            for (var i = 0; i < 4; i++) {
                var x = ((1 << 22) + random.nextInt(1 << 22)) * unit;
                var y = ((1 << 22) + random.nextInt(1 << 22)) * unit;
                points.add(new Point3f(x, y, x + y));
            }
            assertThrows(IllegalArgumentException.class, () -> new ConvexHullShape(new Point3f(), points),
                         points.toString());
        }
    }
}
