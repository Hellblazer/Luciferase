// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Matrix3f;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Supplier;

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

    /** A coordinate on a lattice a float holds as it is at 131,072 as at the origin. */
    private static float lattice(Random random, float low, float high) {
        return (random.nextInt((int) ((high - low) * 32)) + low * 32) / 32;
    }

    /** Ground of one cell to the unit, a plane or bumps, with its corner at {@code (at, 0, at)}. */
    private static HeightmapShape ground(boolean bumps, float at) {
        var random = new Random(17);
        var heights = new float[13][13];
        for (var x = 0; x < 13; x++) {
            for (var z = 0; z < 13; z++) {
                heights[x][z] = bumps ? random.nextFloat() : 0.3f * x;
            }
        }
        return new HeightmapShape(new Point3f(at, 0, at), heights, 1);
    }

    /** A box, oriented box, hull or mesh set down on the ground, its corners on the lattice, moved by {@code (at, 0, at)}. */
    private static CollisionShape scene(int kind, long seed, HeightmapShape ground, float at) {
        var random = new Random(seed);
        var x = lattice(random, 3, 9);
        var z = lattice(random, 3, 9);
        var y = Math.round(ground.getHeightAtPosition(x, z) * 32) / 32f + lattice(random, -0.25f, 0.75f);
        var centre = new Point3f(x + at, y, z + at);
        return switch (kind) {
            case 0 -> new BoxShape(centre, new Vector3f(lattice(random, 0.25f, 1.5f), lattice(random, 0.25f, 1.5f),
                                                        lattice(random, 0.25f, 1.5f)));
            case 1 -> {
                // turned by the angle of the 3, 4, 5 triangle, and its sides in fives, the corners stay on the lattice
                var turn = new Matrix3f(0.6f, -0.8f, 0, 0.8f, 0.6f, 0, 0, 0, 1);
                if (random.nextBoolean()) {
                    turn = new Matrix3f(1, 0, 0, 0, 0.6f, -0.8f, 0, 0.8f, 0.6f);
                }
                var half = new Vector3f(5 * (1 + random.nextInt(6)) / 32f, 5 * (1 + random.nextInt(6)) / 32f,
                                        5 * (1 + random.nextInt(6)) / 32f);
                yield new OrientedBoxShape(centre, half, turn);
            }
            case 4 -> new SphereShape(centre, lattice(random, 0.25f, 1.5f));
            case 5 -> {
                var reach = new Vector3f(lattice(random, -1, 1), lattice(random, -0.5f, 0.5f), lattice(random, -1, 1));
                var one = new Point3f(centre);
                one.sub(reach);
                var two = new Point3f(centre);
                two.add(reach);
                yield new CapsuleShape(one, two, lattice(random, 0.25f, 1));
            }
            default -> {
                var corners = new ArrayList<Point3f>();
                for (var i = 0; i < (kind == 2 ? 8 : 4); i++) {
                    corners.add(new Point3f(x + lattice(random, -1, 1) + at, y + lattice(random, -0.5f, 0.5f),
                                            z + lattice(random, -1, 1) + at));
                }
                if (kind == 2) {
                    yield new ConvexHullShape(new Point3f(), corners);
                }
                var data = new TriangleMeshData();
                corners.forEach(data::addVertex);
                data.addTriangle(0, 1, 2);
                data.addTriangle(1, 3, 2);
                yield new MeshShape(new Point3f(), data);
            }
        };
    }

    @Test
    void theSameSceneFarFromTheOriginIsMetTheSameWay() {
        var moved = new ArrayList<String>();
        var met = 0;
        for (var bumps : new boolean[] { false, true }) {
            var home = ground(bumps, 0);
            for (var at : new float[] { 1024, 4096, 32768, 131072 }) {
                var away = ground(bumps, at);
                for (var i = 0; i < 1000; i++) {
                    var near = scene(i % 6, i, home, 0).collidesWith(home);
                    var far = scene(i % 6, i, home, at).collidesWith(away);
                    var name = (bumps ? "bumps " : "plane ") + at + " scene " + i;
                    if (near.collides != far.collides) {
                        moved.add(name + " met " + near.collides + " " + far.collides);
                        continue;
                    }
                    if (!near.collides) {
                        continue;
                    }
                    met++;
                    var back = new Point3f(far.contactPoint.x - at, far.contactPoint.y, far.contactPoint.z - at);
                    // a contact point far out is rounded to the floats there
                    if (!near.contactNormal.epsilonEquals(far.contactNormal, 1e-3f)
                        || Math.abs(near.penetrationDepth - far.penetrationDepth) > 1e-4f
                        || back.distance(near.contactPoint) > 0.03f) {
                        moved.add(name + " normal " + near.contactNormal + " " + far.contactNormal + " depth "
                                  + near.penetrationDepth + " " + far.penetrationDepth + " point " + near.contactPoint
                                  + " " + back);
                    }
                }
            }
        }
        assertTrue(met > 3000, "only " + met + " met");
        assertTrue(moved.isEmpty(), moved.size() + " moved, first " + moved.stream().limit(5).toList());
    }

    @Test
    void aCapsuleReachingVeryFarPastBothSidesOfTheGridIsAnswered() throws Exception {
        // the grid is 19 wide: the shares of the way at its two sides are next to one another among the doubles
        var heights = new float[20][20];
        var ground = new HeightmapShape(new Point3f(), heights, 1);
        var capsule = new CapsuleShape(new Point3f(-1e17f, 0.5f, 5), new Point3f(1e17f, 0.5f, 5), 1);

        var result = answered(heights, () -> capsule.collidesWith(ground));

        assertTrue(result.collides);
        assertEquals(0.5f, result.penetrationDepth, 1e-6f);
        assertTrue(result.contactNormal.epsilonEquals(new Vector3f(0, 1, 0), 1e-6f), result.contactNormal.toString());
        var point = result.contactPoint;
        assertTrue(point.x >= 0 && point.x <= 19 && point.y == 0 && point.z == 5, point.toString());
    }

    @Test
    void aCapsuleReachingFarPastBothSidesOfALongGridMeetsTheGroundNearItsFarSide() throws Exception {
        // ground at zero but for its last fifteen cells, two high, a long way past which the capsule ends. Its ends are
        // about 6e14 cells apart, where some fifteen doubles lie between the shares of the way at two lines of the grid
        var heights = new float[1001][2];
        for (var x = 985; x <= 1000; x++) {
            Arrays.fill(heights[x], 2);
        }
        var ground = new HeightmapShape(new Point3f(), heights, 1);
        var capsule = new CapsuleShape(new Point3f(-2.924e14f, 0.5f, 0.5f), new Point3f(2.924e14f, 0.5f, 0.5f), 1);

        var result = answered(heights, () -> capsule.collidesWith(ground));

        assertTrue(result.collides);
        assertEquals(2.5f, result.penetrationDepth, 1e-4f);
    }

    @Test
    void aWalkWorksOutNoMoreLinesOfALargeGridThanOfASmallOne() {
        // the same box and capsule, as far in from the far corner of each grid, over the same bump
        var small = linesWorkedOut(65, 65);
        // some hundreds: a dozen walks of the box's edges and faces and the capsule's two, over three cells each
        assertTrue(small > 0 && small <= 1000, "lines worked out on a small grid: " + small);
        assertEquals(small, linesWorkedOut(2049, 2049), "on a large one");
        assertEquals(small, linesWorkedOut(100_001, 5), "on a long one");
    }

    /** The shares of grid lines worked out for a box and a capsule near the far corner of a grid of this many nodes. */
    private static int linesWorkedOut(int nodesX, int nodesZ) {
        var heights = new float[nodesX][nodesZ];
        float x = nodesX - 1, z = nodesZ - 1;
        heights[nodesX - 3][nodesZ - 3] = 0.75f;
        var ground = new HeightmapShape(new Point3f(), heights, 1);

        var corners = new Point3f[8];
        for (var i = 0; i < 8; i++) {
            corners[i] = new Point3f(x - 2 + ((i & 1) == 0 ? -1.5f : 1.5f), (i & 2) == 0 ? 0.5f : 1.5f,
                                     z - 2 + ((i & 4) == 0 ? -1.5f : 1.5f));
        }
        var faces = new ArrayList<Point3f[]>();
        for (var face : new int[][] { { 0, 1, 3, 2 }, { 4, 5, 7, 6 }, { 0, 1, 5, 4 }, { 2, 3, 7, 6 }, { 0, 2, 6, 4 },
                                      { 1, 3, 7, 5 } }) {
            faces.add(new Point3f[] { corners[face[0]], corners[face[1]], corners[face[2]] });
            faces.add(new Point3f[] { corners[face[0]], corners[face[2]], corners[face[3]] });
        }
        var box = new HeightmapContact(ground);
        assertTrue(box.faced(List.of(corners), faces).collides, "the box");

        var capsule = new HeightmapContact(ground);
        assertTrue(capsule.swept(new Point3f(x - 3, 0.5f, z - 3), new Point3f(x - 1, 0.5f, z - 1), 1).collides,
                   "the capsule");
        return box.linesWorkedOut + capsule.linesWorkedOut;
    }

    /**
     * What a query of the ground answers, asked on a thread of its own that does not outlast this call: the rows of
     * heights are taken from under a walk that has not ended by then, which ends it.
     */
    private static CollisionResult answered(float[][] heights, Supplier<CollisionResult> query) throws Exception {
        var task = new FutureTask<>(query::get);
        var thread = new Thread(task, "heightmap query");
        thread.setDaemon(true);
        thread.start();
        try {
            return task.get(50, TimeUnit.SECONDS);
        } finally {
            Arrays.fill(heights, null);
            thread.join(5_000);
            assertFalse(thread.isAlive(), "the query is still running");
        }
    }

    @Test
    void aCapsuleLyingOnTheGroundHasAsManyContactsWhereverThePairStands() {
        var random = new Random(41);
        var changed = new ArrayList<String>();
        int one = 0, two = 0;
        for (var cell : new float[] { 1, 0.25f }) {
            for (var slope : new float[] { 0, 0.25f }) {
                var heights = new float[13][13];
                for (var i = 0; i < 13; i++) {
                    Arrays.fill(heights[i], slope * i * cell);
                }
                var home = new HeightmapShape(new Point3f(), heights, cell);
                for (var scene = 0; scene < 500; scene++) {
                    var radius = lattice(random, 0.125f, 0.5f);
                    var a = new Point3f(lattice(random, 0, 12 * cell), 0, lattice(random, 0, 12 * cell));
                    var b = new Point3f(lattice(random, 0, 12 * cell), 0, lattice(random, 0, 12 * cell));
                    // each end from just clear of the ground to a little into it, both as far in half the time
                    var lift = radius * (float) Math.sqrt(1 + slope * slope);
                    var depth = radius * (0.055f * random.nextFloat() - 0.005f);
                    a.y = slope * a.x + lift - depth;
                    b.y = slope * b.x + lift - (scene % 2 == 0 ? depth : radius * (0.055f * random.nextFloat() - 0.005f));
                    var near = new CapsuleShape(a, b, radius).collidesWith(home);
                    var count = near.collides ? near.contactManifold.size() : 0;
                    one += count == 1 ? 1 : 0;
                    two += count == 2 ? 1 : 0;
                    for (var at : new float[] { 1024, 4096, 32768, 131072 }) {
                        var far = new CapsuleShape(new Point3f(a.x + at, a.y, a.z + at),
                                                   new Point3f(b.x + at, b.y, b.z + at), radius).collidesWith(
                        new HeightmapShape(new Point3f(at, 0, at), heights, cell));
                        var there = far.collides ? far.contactManifold.size() : 0;
                        if (there != count) {
                            changed.add("cell " + cell + " slope " + slope + " scene " + scene + " at " + at + ": "
                                        + count + " then " + there);
                        }
                    }
                }
            }
        }
        assertTrue(one > 100 && two > 100, "one contact " + one + ", two " + two);
        assertEquals(0, changed.size(),
                     () -> changed.size() + " changed: " + changed.subList(0, Math.min(5, changed.size())));
    }

    /** Uneven ground with its corner at the origin. */
    private static float[][] rough(long seed, int nodes, float height) {
        var random = new Random(seed);
        var heights = new float[nodes][nodes];
        for (var row : heights) {
            for (var j = 0; j < nodes; j++) {
                row[j] = height * random.nextFloat();
            }
        }
        return heights;
    }

    /** The height of the bilinear surface, worked out apart from the code under test. */
    private static double surface(float[][] heights, double cell, double x, double z) {
        var i = (int) Math.max(0, Math.min(heights.length - 2, Math.floor(x / cell)));
        var j = (int) Math.max(0, Math.min(heights[0].length - 2, Math.floor(z / cell)));
        var u = Math.max(0, Math.min(1, x / cell - i));
        var v = Math.max(0, Math.min(1, z / cell - j));
        return (heights[i][j] * (1 - u) + heights[i + 1][j] * u) * (1 - v)
               + (heights[i][j + 1] * (1 - u) + heights[i + 1][j + 1] * u) * v;
    }

    private static double toSegment(Point3f a, Point3f b, double x, double y, double z) {
        double dx = b.x - a.x, dy = b.y - a.y, dz = b.z - a.z;
        var along = dx * dx + dy * dy + dz * dz;
        var t = along == 0 ? 0 : ((x - a.x) * dx + (y - a.y) * dy + (z - a.z) * dz) / along;
        t = Math.max(0, Math.min(1, t));
        var ox = a.x + t * dx - x;
        var oy = a.y + t * dy - y;
        var oz = a.z + t * dz - z;
        return Math.sqrt(ox * ox + oy * oy + oz * oz);
    }

    /** The smallest of {@code of} over a rectangle: tried across it, then closer about the best few, three times. */
    private static double least(double lowU, double highU, double lowV, double highV, int across,
                                BiFunction<Double, Double, Double> of) {
        var best = new double[16][3];
        for (var row : best) {
            row[0] = Double.MAX_VALUE;
        }
        var stepU = (highU - lowU) / across;
        var stepV = (highV - lowV) / across;
        var acrossV = highV > lowV ? across : 0; // along a line, there is nothing to try to the side
        var sides = highV > lowV ? 10 : 0;
        for (var i = 0; i <= across; i++) {
            for (var j = 0; j <= acrossV; j++) {
                var u = lowU + i * stepU;
                var v = lowV + j * stepV;
                var value = of.apply(u, v);
                if (value < best[15][0]) {
                    var at = 15;
                    for (; at > 0 && value < best[at - 1][0]; at--) {
                        best[at] = best[at - 1];
                    }
                    best[at] = new double[] { value, u, v };
                }
            }
        }
        var least = best[0][0];
        for (var start : best) {
            if (start[0] == Double.MAX_VALUE) {
                continue;
            }
            double value = start[0], u = start[1], v = start[2], reachU = stepU, reachV = stepV;
            for (var round = 0; round < 3; round++) {
                double nextU = u, nextV = v;
                for (var i = -10; i <= 10; i++) {
                    for (var j = -sides; j <= sides; j++) {
                        var tryU = Math.max(lowU, Math.min(highU, u + i * reachU / 10));
                        var tryV = Math.max(lowV, Math.min(highV, v + j * reachV / 10));
                        var tried = of.apply(tryU, tryV);
                        if (tried < value) {
                            value = tried;
                            nextU = tryU;
                            nextV = tryV;
                        }
                    }
                }
                u = nextU;
                v = nextV;
                reachU /= 10;
                reachV /= 10;
            }
            least = Math.min(least, value);
        }
        return least;
    }

    /**
     * How far into the ground a ball swept from {@code a} to {@code b} reaches, by trying points: its radius and how
     * far the segment is under the surface, or else its radius less the distance to the surface.
     */
    private static double bruteReach(Point3f a, Point3f b, float radius, float[][] heights, float cell) {
        var extent = (heights.length - 1) * (double) cell;
        var length = a.distance(b);
        var under = -least(0, 1, 0, 0, length == 0 ? 1 : (int) Math.ceil(length / cell * 200), (t, none) -> {
            var x = a.x + t * (b.x - a.x);
            var z = a.z + t * (b.z - a.z);
            return x < 0 || x > extent || z < 0 || z > extent ? Double.MAX_VALUE
                                                              : a.y + t * (b.y - a.y) - surface(heights, cell, x, z);
        });
        if (under >= 0) {
            return radius + under;
        }
        var margin = radius + cell;
        var lowX = Math.max(0, Math.min(a.x, b.x) - margin);
        var highX = Math.min(extent, Math.max(a.x, b.x) + margin);
        var lowZ = Math.max(0, Math.min(a.z, b.z) - margin);
        var highZ = Math.min(extent, Math.max(a.z, b.z) + margin);
        if (lowX > highX || lowZ > highZ) {
            return -Double.MAX_VALUE;
        }
        var across = (int) Math.ceil(Math.max(highX - lowX, highZ - lowZ) / cell * 10);
        return radius - least(lowX, highX, lowZ, highZ, across,
                              (x, z) -> toSegment(a, b, x, surface(heights, cell, x, z), z));
    }

    @Test
    void sphereCapsuleAndBoxDepthsAgreeWithPointsTried() {
        var wrong = new ArrayList<String>();
        var met = 0;
        var clear = 0;
        var thin = 0;
        for (var i = 0; i < 90; i++) {
            var random = new Random(1000 + i);
            var long_ = i % 3 == 2; // a long thin capsule, crossing many cells and meeting few of their tops
            var cell = long_ || i % 2 == 0 ? 0.1f : 1;
            var heights = rough(i, long_ ? 101 : 14, long_ ? 0.2f : cell == 1 ? 1.5f : 0.15f);
            var ground = new HeightmapShape(new Point3f(), heights, cell);
            var extent = (heights.length - 1) * cell;
            var radius = long_ ? 0.005f : cell * (0.2f + 3 * random.nextFloat());
            Point3f a, b;
            if (long_) {
                var y = 0.165f + 0.035f * random.nextFloat();
                a = new Point3f(0.3f, y, 0.3f + 9 * random.nextFloat());
                b = new Point3f(9.3f, y + 0.01f * (random.nextFloat() - 0.5f), 0.3f + 9 * random.nextFloat());
            } else {
                var x = extent * (0.1f + 0.8f * random.nextFloat());
                var z = extent * (0.1f + 0.8f * random.nextFloat());
                var highest = cell == 1 ? 1.5f : 0.15f;
                var y = highest * random.nextFloat() + radius * (3 * random.nextFloat() - 0.5f);
                a = new Point3f(x, y, z);
                b = i % 6 == 0 ? new Point3f(a) : new Point3f(x + extent * (random.nextFloat() - 0.5f) / 2,
                                                              y + radius * (random.nextFloat() - 0.5f),
                                                              z + extent * (random.nextFloat() - 0.5f) / 2);
            }
            var shape = a.equals(b) ? new SphereShape(a, radius) : new CapsuleShape(a, b, radius);
            var result = shape.collidesWith(ground);
            var reach = bruteReach(a, b, radius, heights, cell);
            var name = "case " + i + " radius " + radius + " cell " + cell + " tried " + reach + " found "
                       + (result.collides ? result.penetrationDepth : "nothing");
            if (reach > 1e-4) {
                met++;
                thin += long_ ? 1 : 0;
                if (!result.collides || result.penetrationDepth < reach - 1e-4) {
                    wrong.add("missed: " + name);
                }
            } else if (reach < -1e-4) {
                clear++;
            }
            if (result.collides && result.penetrationDepth > reach + 2e-4) {
                wrong.add("phantom: " + name);
            }
        }
        var boxes = 0;
        for (var i = 0; i < 60; i++) {
            var random = new Random(2000 + i);
            var cell = i % 2 == 0 ? 0.25f : 1;
            var heights = rough(i, 14, cell == 1 ? 1.5f : 0.4f);
            var ground = new HeightmapShape(new Point3f(), heights, cell);
            var extent = 13 * cell;
            var centre = new Point3f(extent * (0.2f + 0.6f * random.nextFloat()),
                                     (cell == 1 ? 2 : 0.5f) * random.nextFloat() + cell / 2,
                                     extent * (0.2f + 0.6f * random.nextFloat()));
            var half = new Vector3f(cell * (0.2f + random.nextFloat()), cell * (0.2f + random.nextFloat()),
                                    cell * (0.2f + random.nextFloat()));
            var turn = new Matrix3f();
            turn.rotY(6.28f * random.nextFloat());
            var about = new Matrix3f();
            about.rotX(i % 4 < 2 ? 0 : random.nextFloat() - 0.5f);
            turn.mul(about);
            var box = new OrientedBoxShape(centre, half, turn);
            var result = box.collidesWith(ground);
            var depth = -Double.MAX_VALUE;
            for (var side = 0; side < 6; side++) {
                var axis = side / 2;
                var sign = side % 2 == 0 ? -1.0f : 1.0f;
                for (var p = 0; p <= 200; p++) {
                    for (var q = 0; q <= 200; q++) {
                        float s = p / 100.0f - 1, t = q / 100.0f - 1;
                        var at = box.localToWorld(
                        new Point3f(half.x * (axis == 0 ? sign : s), half.y * (axis == 1 ? sign : axis == 0 ? s : t),
                                    half.z * (axis == 2 ? sign : t)));
                        if (at.x >= 0 && at.x <= extent && at.z >= 0 && at.z <= extent) {
                            depth = Math.max(depth, surface(heights, cell, at.x, at.z) - at.y);
                        }
                    }
                }
            }
            var name = "case " + i + " cell " + cell + " tried " + depth + " found "
                       + (result.collides ? result.penetrationDepth : "nothing");
            if (depth > 1e-4) {
                boxes++;
                if (!result.collides || result.penetrationDepth < depth - 1e-4) {
                    wrong.add("missed: " + name);
                }
            }
            // points stand within half a step of the deepest, where the ground falls no steeper than its height a cell
            if (result.collides && result.penetrationDepth > depth + 0.03 * cell) {
                wrong.add("phantom: " + name);
            }
        }
        assertTrue(wrong.isEmpty(), wrong.size() + " wrong: " + wrong);
        assertTrue(met > 30 && clear > 10 && thin > 10, met + " met " + clear + " clear " + thin + " thin");
        assertTrue(boxes > 15, boxes + " boxes met");
    }
}
