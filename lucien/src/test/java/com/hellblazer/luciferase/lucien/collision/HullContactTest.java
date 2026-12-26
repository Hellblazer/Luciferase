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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The contact of a capsule with a convex hull, and whether a small mesh triangle meets a small hull, against figures
 * worked out another way (the helpers of {@link MeshContactTest}).
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class HullContactTest {

    private static final int[][] CUBE_TRIANGLES = { { 0, 1, 2 }, { 1, 2, 3 }, { 4, 5, 6 }, { 5, 6, 7 }, { 0, 1, 4 },
                                                    { 1, 4, 5 }, { 2, 3, 6 }, { 3, 6, 7 }, { 0, 2, 4 }, { 2, 4, 6 },
                                                    { 1, 3, 5 }, { 3, 5, 7 } };

    /** A hull and what the test knows of it: its surface as triangles, and its faces' half spaces if it has any. */
    private record Solid(ConvexHullShape hull, List<Point3d[]> surface, List<double[]> halfSpaces) {
        static Solid of(Point3f[] corners, int[][] triangles) {
            var surface = new ArrayList<Point3d[]>();
            for (var t : triangles) {
                surface.add(MeshContactTest.doubles(new Point3f[] { corners[t[0]], corners[t[1]], corners[t[2]] }));
            }
            return new Solid(new ConvexHullShape(new Point3f(), List.of(corners)), surface,
                             corners.length > 3 ? MeshContactTest.halfSpaces(corners, triangles) : List.of());
        }

        /** How far the segment is from the hull, nothing if any of it is inside. */
        double distance(Point3d a, Point3d b) {
            if (!halfSpaces.isEmpty() && MeshContactTest.meets(new Point3d[] { a, b, b }, halfSpaces,
                                                               new Vector3d())) {
                return 0;
            }
            var nearest = Double.MAX_VALUE;
            for (var triangle : surface) {
                var pair = MeshContactTest.nearest(a, b, triangle);
                nearest = Math.min(nearest, pair[0].distance(pair[1]));
            }
            return nearest;
        }

        boolean onSurface(Point3d p) {
            var off = Double.MAX_VALUE;
            for (var triangle : surface) {
                off = Math.min(off, p.distance(MeshContactTest.nearest(p, triangle)));
            }
            return off < 1e-3;
        }
    }

    private static Point3d moved(Point3f p, Vector3d by) {
        var at = new Point3d(p);
        at.add(by);
        return at;
    }

    /**
     * Seeded capsules against a hull: the contact is on the hull's surface, moving the capsule by the depth along the
     * contact normal takes it clear, and no direction tried does so with less.
     */
    private static void checkCapsules(Solid solid, int seed, int cases, int throughAtLeast) {
        var random = new Random(seed);
        var meeting = 0;
        var through = 0;
        var off = new ArrayList<String>();
        var still = new ArrayList<String>();
        var shorter = new ArrayList<String>();
        for (var i = 0; meeting < cases; i++) {
            assertTrue(i < 100_000, "capsules that meet the hull: " + meeting);
            var a = MeshContactTest.point(random, 7, 19);
            var b = MeshContactTest.point(random, 7, 19);
            var radius = 0.25f + 1.5f * random.nextFloat();
            var gap = solid.distance(new Point3d(a), new Point3d(b));
            if (gap > radius - 1e-3) {
                continue;
            }
            meeting++;
            through += gap == 0 ? 1 : 0;

            var result = new CapsuleShape(a, b, radius).collidesWith(solid.hull());

            assertTrue(result.collides, "capsule " + i + " is " + gap + " from the hull, radius " + radius);
            if (!solid.onSurface(new Point3d(result.contactPoint))) {
                off.add("capsule " + i + " at " + result.contactPoint);
            }
            var move = new Vector3d(result.contactNormal);
            move.scale(result.penetrationDepth + 2e-3);
            if (solid.distance(moved(a, move), moved(b, move)) <= radius) {
                still.add("capsule " + i + " by " + result.penetrationDepth + " along " + result.contactNormal);
            }
            for (var tried = 0; tried < 100 && result.penetrationDepth > 0.05f; tried++) {
                var other = MeshContactTest.direction(random);
                other.scale(result.penetrationDepth - 0.02);
                if (solid.distance(moved(a, other), moved(b, other)) > radius) {
                    shorter.add("capsule " + i + " clear by less than " + result.penetrationDepth + " along " + other);
                    break;
                }
            }
        }
        assertTrue(through >= throughAtLeast, "segments that went into the hull: " + through);
        assertEquals(List.of(), off.subList(0, Math.min(3, off.size())),
                     off.size() + " of " + meeting + " contacts off the hull");
        assertEquals(List.of(), still.subList(0, Math.min(3, still.size())),
                     still.size() + " of " + meeting + " still on the hull once moved");
        assertEquals(List.of(), shorter.subList(0, Math.min(3, shorter.size())),
                     shorter.size() + " of " + meeting + " clear by a shorter move");
    }

    @Test
    void aCapsuleLeavesACubeByTheShortestMove() {
        checkCapsules(Solid.of(MeshContactTest.cube(), CUBE_TRIANGLES), 31, 200, 80);
    }

    @Test
    void aCapsuleLeavesASlantedHullByTheShortestMove() {
        checkCapsules(Solid.of(MeshContactTest.slanted(), MeshContactTest.SLANTED_FACES), 32, 200, 60);
    }

    @Test
    void aCapsuleLeavesAFlatHullByTheShortestMove() {
        var corners = new Point3f[] { new Point3f(9, 10, 9), new Point3f(17, 12, 10), new Point3f(11, 11, 18) };
        checkCapsules(Solid.of(corners, new int[][] { { 0, 1, 2 } }), 33, 200, 20);
    }

    /** A bar across a cube, sticking far out of both sides: the contact is on the cube, under the middle of the bar. */
    @Test
    void theContactOfACapsuleThroughAHullIsOnTheHull() {
        var cube = new ConvexHullShape(new Point3f(), List.of(MeshContactTest.cube()));
        var ends = new Point3f[] { new Point3f(0, 13.5f, 12), new Point3f(25, 13.5f, 12) };

        for (var turn : new int[] { 0, 1 }) {
            var result = new CapsuleShape(ends[turn], ends[1 - turn], 0.5f).collidesWith(cube);

            assertEquals(1, result.penetrationDepth, 1e-5f);
            assertEquals(1, result.contactNormal.y, 1e-5f, "out of the top");
            assertTrue(result.contactPoint.epsilonEquals(new Point3f(12, 14, 12), 1e-4f),
                       "on the top face, under the middle: " + result.contactPoint);
        }
    }

    /** Hulls and triangles a hundredth of a unit across: a triangle clear of the hull is not reported. */
    @Test
    void aSmallTriangleClearOfASmallHullIsNotReported() {
        var corners = new Point3f[8];
        for (var i = 0; i < 8; i++) {
            corners[i] = new Point3f((i & 4) == 0 ? 0 : 0.01f, (i & 2) == 0 ? 0 : 0.01f, (i & 1) == 0 ? 0 : 0.01f);
        }
        var hull = new ConvexHullShape(new Point3f(), List.of(corners));
        var halfSpaces = MeshContactTest.halfSpaces(corners, CUBE_TRIANGLES);
        var random = new Random(34);
        var wrong = new ArrayList<String>();
        var apart = 0;
        var met = 0;
        for (var i = 0; i < 6000; i++) {
            var triangle = new Point3f[] { MeshContactTest.point(random, -0.01f, 0.02f),
                                           MeshContactTest.point(random, -0.01f, 0.02f),
                                           MeshContactTest.point(random, -0.01f, 0.02f) };
            var grown = halfSpaces.stream().map(h -> new double[] { h[0], h[1], h[2], h[3] + 1e-6 }).toList();
            var shrunk = halfSpaces.stream().map(h -> new double[] { h[0], h[1], h[2], h[3] - 1e-6 }).toList();
            var doubles = MeshContactTest.doubles(triangle);
            var meets = MeshContactTest.meets(doubles, grown, new Vector3d());
            if (meets != MeshContactTest.meets(doubles, shrunk, new Vector3d())) {
                continue; // too close to call
            }
            apart += meets ? 0 : 1;
            met += meets ? 1 : 0;

            var result = MeshContactTest.mesh(triangle).collidesWith(hull);

            if (result.collides != meets) {
                wrong.add("triangle " + i + (meets ? " missed" : " reported at " + result.penetrationDepth));
            }
        }
        assertTrue(apart > 1000 && met > 1000, apart + " apart, " + met + " meeting");
        assertEquals(List.of(), wrong.subList(0, Math.min(3, wrong.size())), wrong.size() + " wrong");
    }
    /**
     * Triangles in the plane of a flat hull are apart only across an edge of one of them: those clear of the hull, with
     * boxes that overlap its box, are not reported, and those on it are.
     */
    @Test
    void aTriangleInThePlaneOfAFlatHullMeetsItOnlyWhereTheyOverlap() {
        var hull = new ConvexHullShape(new Point3f(), List.of(new Point3f(9, 10, 9), new Point3f(17, 10, 10),
                                                              new Point3f(11, 10, 18)));
        var clear = new Point3f[][] {
        { new Point3f(15, 10, 15), new Point3f(17, 10, 16), new Point3f(16, 10, 18) },
        { new Point3f(13, 10, 9), new Point3f(16, 10, 9.2f), new Point3f(15, 10, 9.4f) },
        { new Point3f(9, 10, 13), new Point3f(9.2f, 10, 15), new Point3f(9.5f, 10, 16) } };
        for (var i = 0; i < clear.length; i++) {
            assertFalse(MeshContactTest.mesh(clear[i]).collidesWith(hull).collides, "clear triangle " + i);
        }
        var on = new Point3f[][] { { new Point3f(12, 10, 11), new Point3f(14, 10, 11), new Point3f(13, 10, 13) },
                                   { new Point3f(14, 10, 13), new Point3f(19, 10, 15), new Point3f(15, 10, 17) } };
        for (var i = 0; i < on.length; i++) {
            assertTrue(MeshContactTest.mesh(on[i]).collidesWith(hull).collides, "overlapping triangle " + i);
        }
    }

}
