/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.lucien.tetree.Tet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3i;
import java.math.BigInteger;
import java.util.Random;
import java.util.function.ToDoubleFunction;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 3a: point-to-tetrahedron distance, checked against oracles that do not share its code: exact
 * integer hull membership, a brute-force sample of the tetrahedron's surface with a rigorous error bound,
 * analytic cases built from the outward face normals (face, edge and vertex regions), and, for the
 * point-to-triangle routine on its own, an enumeration of vertices, edges and face interior. Zero-ness is also
 * checked against {@link Tet#contains12DOP}. Seeded and deterministic; no clocks.
 * <p>
 * Levels: 12 (edge 512), 18 (edge 8) and 6 (edge 32768, anchored so that the tetrahedron straddles the
 * coordinate 2^20, where a float spacing is 0.125).
 */
@Timeout(60)
class TetPointDistanceTest {

    private static final byte[] LEVELS = { 12, 18, 6 };
    private static final long   SEED   = 24_0319L;

    private static Tet tetAt(byte level, byte type) {
        int h = 1 << (21 - level);
        return level == 6 ? new Tet(32 * h, 31 * h, 33 * h, level, type) : new Tet(3 * h, 5 * h, 2 * h, level, type);
    }

    // ---- inside ----------------------------------------------------------------------------------------

    @Test
    void zeroExactlyWhereContains12DOP() {
        var rnd = new Random(SEED);
        int inside = 0, outside = 0;
        for (byte level : LEVELS) {
            for (byte type = 0; type < 6; type++) {
                var tet = tetAt(level, type);
                int h = tet.length();
                for (int i = 0; i < 1500; i++) {
                    // Cube of the tet grown by an eighth of an edge each way: a tet is 1/6 of its cube, so
                    // about 8% of these land inside, the rest outside, many close to the surface.
                    float x = tet.x - h / 8f + rnd.nextFloat() * 1.25f * h;
                    float y = tet.y - h / 8f + rnd.nextFloat() * 1.25f * h;
                    float z = tet.z - h / 8f + rnd.nextFloat() * 1.25f * h;
                    double d = TetPointDistance.distance(tet, x, y, z);
                    if (tet.contains12DOP(x, y, z)) {
                        assertEquals(0.0, d, "contained point must be at distance 0, type " + type);
                        inside++;
                    } else {
                        assertTrue(d > 0.0, "point outside must be at distance > 0, type " + type + " d=" + d);
                        outside++;
                    }
                }
            }
        }
        // Non-vacuity: both branches were exercised.
        assertTrue(inside > 1500, "inside samples: " + inside);
        assertTrue(outside > 6000, "outside samples: " + outside);
    }

    @Test
    void verticesAndEdgeMidpointsAreAtZero() {
        for (byte level : LEVELS) {
            for (byte type = 0; type < 6; type++) {
                var tet = tetAt(level, type);
                var v = tet.coordinates();
                for (int i = 0; i < 4; i++) {
                    assertEquals(0.0, TetPointDistance.distance(tet, v[i].x, v[i].y, v[i].z), "vertex " + i);
                    for (int j = i + 1; j < 4; j++) {
                        float mx = (v[i].x + v[j].x) / 2f, my = (v[i].y + v[j].y) / 2f, mz = (v[i].z + v[j].z) / 2f;
                        assertEquals(0.0, TetPointDistance.distance(tet, mx, my, mz), "edge " + i + "-" + j);
                    }
                }
            }
        }
    }

    // ---- exact hull oracle -----------------------------------------------------------------------------

    private static BigInteger big(long v) {
        return BigInteger.valueOf(v);
    }

    /** Sign of the determinant of (b - a, c - a, p - a): which side of the plane abc the point p is on. */
    private static int orient(long[] a, long[] b, long[] c, long[] p) {
        var ux = big(b[0] - a[0]); var uy = big(b[1] - a[1]); var uz = big(b[2] - a[2]);
        var vx = big(c[0] - a[0]); var vy = big(c[1] - a[1]); var vz = big(c[2] - a[2]);
        var wx = big(p[0] - a[0]); var wy = big(p[1] - a[1]); var wz = big(p[2] - a[2]);
        var det = ux.multiply(vy.multiply(wz).subtract(vz.multiply(wy)))
                    .subtract(uy.multiply(vx.multiply(wz).subtract(vz.multiply(wx))))
                    .add(uz.multiply(vx.multiply(wy).subtract(vy.multiply(wx))));
        return det.signum();
    }

    /**
     * Exact closed-hull membership by signed volumes. Coordinates are in units of 1/8, so the vertices (integers)
     * are scaled by 8 and a point on the 1/8 lattice is an integer vector.
     */
    private static boolean inHull(long[][] v8, long[] p8) {
        for (int omit = 0; omit < 4; omit++) {
            var a = v8[(omit + 1) & 3];
            var b = v8[(omit + 2) & 3];
            var c = v8[(omit + 3) & 3];
            int apex = orient(a, b, c, v8[omit]);
            int pt = orient(a, b, c, p8);
            if (pt != 0 && pt != apex) {
                return false;
            }
        }
        return true;
    }

    private static boolean onBoundary(long[][] v8, long[] p8) {
        for (int omit = 0; omit < 4; omit++) {
            if (orient(v8[(omit + 1) & 3], v8[(omit + 2) & 3], v8[(omit + 3) & 3], p8) == 0) {
                return true;
            }
        }
        return false;
    }

    private static long[][] scaledVertices(Tet tet) {
        var c = tet.coordinates();
        var v8 = new long[4][];
        for (int i = 0; i < 4; i++) {
            v8[i] = new long[] { 8L * c[i].x, 8L * c[i].y, 8L * c[i].z };
        }
        return v8;
    }

    private static void assertAgainstHull(Tet tet, long[][] v8, long[] p8, int[] counts, boolean nearOffset) {
        float x = p8[0] / 8f, y = p8[1] / 8f, z = p8[2] / 8f;
        assertTrue(p8[0] == x * 8.0 && p8[1] == y * 8.0 && p8[2] == z * 8.0, "float must hold the 1/8 lattice exactly");
        boolean hull = inHull(v8, p8);
        double d = TetPointDistance.distance(tet, x, y, z);
        assertEquals(hull, tet.contains12DOP(x, y, z),
                     "contains12DOP vs exact hull, type " + tet.type + " level " + tet.l + " at " + x + "," + y + "," + z);
        assertEquals(hull, d == 0.0, "distance == 0 iff in hull, type " + tet.type + " level " + tet.l + ", d=" + d);
        if (hull) {
            counts[onBoundary(v8, p8) ? 1 : 0]++;
        } else {
            counts[2]++;
            if (nearOffset) {
                counts[3]++;
                assertTrue(d <= 0.125 + 1e-9, "a point 1/8 off a hull point is within 1/8 of the hull, d=" + d);
            }
        }
    }

    @Test
    void zeroIffInExactHull_forEveryTypeAndLevel() {
        var rnd = new Random(SEED + 7);
        // counts: [0] strictly inside, [1] on the boundary, [2] outside, [3] outside by one lattice step
        var counts = new int[4];
        for (byte level : LEVELS) {
            for (byte type = 0; type < 6; type++) {
                var tet = tetAt(level, type);
                var v8 = scaledVertices(tet);
                int h = tet.length();
                // Random points on the 1/8 lattice in the grown cube.
                for (int i = 0; i < 300; i++) {
                    var p8 = new long[] { 8L * tet.x - h + rnd.nextInt(10 * h), 8L * tet.y - h + rnd.nextInt(10 * h),
                                          8L * tet.z - h + rnd.nextInt(10 * h) };
                    assertAgainstHull(tet, v8, p8, counts, false);
                }
                // Lattice points of every face (edges and vertices are the faces' edges and corners), then
                // each of them moved one lattice step along each axis, both ways: on, just inside, just outside.
                for (int omit = 0; omit < 4; omit++) {
                    var a = v8[(omit + 1) & 3];
                    var b = v8[(omit + 2) & 3];
                    var c = v8[(omit + 3) & 3];
                    for (int i = 0; i <= 8; i++) {
                        for (int j = 0; j <= 8 - i; j++) {
                            int k = 8 - i - j;
                            // a, b, c are 8 * integer, so (i a + j b + k c) / 8 stays a lattice vector
                            var p8 = new long[3];
                            for (int ax = 0; ax < 3; ax++) {
                                p8[ax] = (i * a[ax] + j * b[ax] + k * c[ax]) / 8;
                            }
                            assertTrue(onBoundary(v8, p8), "face lattice point must lie on the hull's boundary");
                            assertAgainstHull(tet, v8, p8, counts, false);
                            for (int ax = 0; ax < 3; ax++) {
                                for (int sign = -1; sign <= 1; sign += 2) {
                                    var q8 = p8.clone();
                                    q8[ax] += sign;
                                    assertAgainstHull(tet, v8, q8, counts, true);
                                }
                            }
                        }
                    }
                }
            }
        }
        // Non-vacuity.
        assertTrue(counts[0] > 1000, "strictly inside: " + counts[0]);
        assertTrue(counts[1] > 5000, "on the boundary: " + counts[1]);
        assertTrue(counts[2] > 5000, "outside: " + counts[2]);
        assertTrue(counts[3] > 3000, "outside by one lattice step: " + counts[3]);
    }

    // ---- brute-force oracle: sample the surface --------------------------------------------------------

    /**
     * Least distance over a barycentric lattice of n subdivisions on each of the four faces. This is an upper
     * bound on the true distance, and it is close to it:
     * <p>
     * Let q be the nearest point of the surface to p, and d the true distance. q lies in the interior of a face,
     * on an edge, or is a vertex. Take the lattice point l in that same feature (the lattice has the points of
     * every face, every edge and every vertex). Then p - q is normal to the feature, and q - l lies in it, so the
     * cross term of {@code |p - l|^2 = |p - q|^2 + |q - l|^2 + 2 (p - q).(q - l)} vanishes, and
     * {@code sampled^2 <= d^2 + |q - l|^2}. A face of a Kuhn tetrahedron is a right or an equilateral triangle;
     * its lattice cells are similar copies scaled by 1/n, so l can be chosen within the cell's circumradius,
     * at most longestEdge / (2n), and on an edge within half the spacing; a vertex is itself a lattice point.
     * Hence {@code |q - l| <= longestEdge / (2n)} and the bound used below, {@code longestEdge / n}, is valid and
     * about 2x loose.
     */
    private static double sampledSurfaceDistance(Tet tet, float px, float py, float pz, int n) {
        var c = tet.coordinates();
        double best = Double.POSITIVE_INFINITY;
        for (int omit = 0; omit < 4; omit++) {
            var a = c[(omit + 1) & 3];
            var b = c[(omit + 2) & 3];
            var d = c[(omit + 3) & 3];
            for (int i = 0; i <= n; i++) {
                for (int j = 0; j <= n - i; j++) {
                    double u = (double) i / n, v = (double) j / n, w = 1.0 - u - v;
                    double sx = u * b.x + v * d.x + w * a.x;
                    double sy = u * b.y + v * d.y + w * a.y;
                    double sz = u * b.z + v * d.z + w * a.z;
                    double dx = px - sx, dy = py - sy, dz = pz - sz;
                    best = Math.min(best, Math.sqrt(dx * dx + dy * dy + dz * dz));
                }
            }
        }
        return best;
    }

    @Test
    void agreesWithSurfaceSamplingOracle() {
        var rnd = new Random(SEED + 1);
        final int n = 48;
        int checked = 0;
        for (byte level : LEVELS) {
            for (byte type = 0; type < 6; type++) {
                var tet = tetAt(level, type);
                int h = tet.length();
                double bound = Math.sqrt(3.0) * h / n;          // longest edge is h * sqrt(3)
                for (int i = 0; i < 120; i++) {
                    float x = tet.x - h + rnd.nextFloat() * 3 * h;
                    float y = tet.y - h + rnd.nextFloat() * 3 * h;
                    float z = tet.z - h + rnd.nextFloat() * 3 * h;
                    if (tet.contains12DOP(x, y, z)) {
                        continue;                                // inside is covered by the zero test
                    }
                    double exact = TetPointDistance.distance(tet, x, y, z);
                    double sampled = sampledSurfaceDistance(tet, x, y, z, n);
                    assertTrue(exact <= sampled * (1 + 1e-12) + 1e-9,
                               "exact " + exact + " exceeds a sampled surface point " + sampled
                               + " (type " + type + " level " + level + ")");
                    assertTrue(sampled * sampled <= exact * exact + bound * bound + 1e-6,
                               "sampled " + sampled + " too far above exact " + exact + " (type " + type
                               + " level " + level + ", bound " + bound + ")");
                    checked++;
                }
            }
        }
        assertTrue(checked > 1200, "outside points checked: " + checked);
    }

    // ---- analytic oracle: face, edge and vertex regions ------------------------------------------------

    private static double[] sub(double[] a, double[] b) {
        return new double[] { a[0] - b[0], a[1] - b[1], a[2] - b[2] };
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double[] unit(double[] a) {
        double len = Math.sqrt(dot(a, a));
        return new double[] { a[0] / len, a[1] / len, a[2] / len };
    }

    private static double[] pt(Point3i p) {
        return new double[] { p.x, p.y, p.z };
    }

    /** Outward unit normal of the face opposite vertex {@code omit}. */
    private static double[] outwardNormal(Point3i[] c, int omit) {
        var a = pt(c[(omit + 1) & 3]);
        var b = pt(c[(omit + 2) & 3]);
        var d = pt(c[(omit + 3) & 3]);
        var e1 = sub(b, a);
        var e2 = sub(d, a);
        var n = unit(new double[] { e1[1] * e2[2] - e1[2] * e2[1], e1[2] * e2[0] - e1[0] * e2[2],
                                    e1[0] * e2[1] - e1[1] * e2[0] });
        if (dot(n, sub(pt(c[omit]), a)) > 0) {
            n = new double[] { -n[0], -n[1], -n[2] };
        }
        return n;
    }

    /**
     * A point at distance t from {@code foot} along {@code dir}, rounded to float. Rounding moves it a few float
     * spacings, so the expected distance is computed from the point actually used: for a face the offset's
     * component along the normal, for an edge its component perpendicular to the edge, for a vertex its length.
     * The nearest feature stays the same because the direction is well inside the feature's normal cone.
     */
    private static void assertRegion(Tet tet, double[] foot, double[] dir, double t, String what,
                                     ToDoubleFunction<double[]> expectedFromOffset) {
        float x = (float) (foot[0] + t * dir[0]);
        float y = (float) (foot[1] + t * dir[1]);
        float z = (float) (foot[2] + t * dir[2]);
        double expected = expectedFromOffset.applyAsDouble(new double[] { x - foot[0], y - foot[1], z - foot[2] });
        assertFalse(tet.contains12DOP(x, y, z), what + ": point should be outside");
        assertEquals(expected, TetPointDistance.distance(tet, x, y, z), 1e-6, what);
    }

    @Test
    void faceEdgeAndVertexRegionsMatchAnalyticDistance() {
        var rnd = new Random(SEED + 2);
        int cases = 0;
        for (byte level : LEVELS) {
            for (byte type = 0; type < 6; type++) {
                var tet = tetAt(level, type);
                var c = tet.coordinates();
                double h = tet.length();
                var normals = new double[4][];
                for (int f = 0; f < 4; f++) {
                    normals[f] = outwardNormal(c, f);
                }
                for (int rep = 0; rep < 5; rep++) {
                    double t = h * (0.05 + rnd.nextDouble() * 1.5);
                    // Face regions: foot is the centroid of the face, direction its outward normal.
                    for (int f = 0; f < 4; f++) {
                        var a = pt(c[(f + 1) & 3]);
                        var b = pt(c[(f + 2) & 3]);
                        var d = pt(c[(f + 3) & 3]);
                        var foot = new double[] { (a[0] + b[0] + d[0]) / 3, (a[1] + b[1] + d[1]) / 3,
                                                  (a[2] + b[2] + d[2]) / 3 };
                        var n = normals[f];
                        assertRegion(tet, foot, n, t, "face " + f + " type " + type + " level " + level,
                                     off -> dot(off, n));
                        cases++;
                    }
                    // Edge regions: the two faces that contain the edge are the faces omitting its two other
                    // vertices; the sum of their outward normals is perpendicular to the edge and in its normal
                    // cone.
                    for (int i = 0; i < 4; i++) {
                        for (int j = i + 1; j < 4; j++) {
                            int k = -1, l = -1;
                            for (int m = 0; m < 4; m++) {
                                if (m != i && m != j) {
                                    if (k < 0) k = m; else l = m;
                                }
                            }
                            var dir = unit(new double[] { normals[k][0] + normals[l][0],
                                                          normals[k][1] + normals[l][1],
                                                          normals[k][2] + normals[l][2] });
                            var foot = new double[] { (c[i].x + c[j].x) / 2.0, (c[i].y + c[j].y) / 2.0,
                                                      (c[i].z + c[j].z) / 2.0 };
                            var edge = unit(sub(pt(c[j]), pt(c[i])));
                            assertRegion(tet, foot, dir, t, "edge " + i + "-" + j + " type " + type + " level " + level,
                                         off -> {
                                             double along = dot(off, edge);
                                             return Math.sqrt(Math.max(0, dot(off, off) - along * along));
                                         });
                            cases++;
                        }
                    }
                    // Vertex regions: the sum of the three outward normals at the vertex.
                    for (int v = 0; v < 4; v++) {
                        double[] sum = new double[3];
                        for (int f = 0; f < 4; f++) {
                            if (f != v) {                       // faces containing v are those omitting another vertex
                                for (int a = 0; a < 3; a++) sum[a] += normals[f][a];
                            }
                        }
                        assertRegion(tet, pt(c[v]), unit(sum), t, "vertex " + v + " type " + type + " level " + level,
                                     off -> Math.sqrt(dot(off, off)));
                        cases++;
                    }
                }
            }
        }
        assertEquals(3 * 6 * 5 * (4 + 6 + 4), cases);
    }

    // ---- hand-derived case, exact in floats --------------------------------------------------------------

    @Test
    void typeZeroFacePlaneDistanceIsExact() {
        // Type 0 at the origin, level 12 (edge 512): v = (0,0,0), (h,0,0), (h,0,h), (h,h,h). The face
        // v1 v2 v3 lies in the plane x = h; its triangle in (y, z) is (0,0), (0,h), (h,h), so (y, z) =
        // (128, 256) (y <= z) is interior. A point 100 beyond the plane is at distance exactly 100.
        var tet = new Tet(0, 0, 0, (byte) 12, (byte) 0);
        assertEquals(100.0, TetPointDistance.distance(tet, 612f, 128f, 256f), 0.0);
        assertEquals(10000.0, TetPointDistance.distanceSquared(tet, 612f, 128f, 256f), 0.0);
        // Nearest the vertex (h, h, h) = (512, 512, 512): from (515, 516, 524) the offset is (3, 4, 12), 13.
        assertEquals(13.0, TetPointDistance.distance(tet, 515f, 516f, 524f), 1e-12);
    }

    @Test
    void nonFiniteCoordinatesAreRefused() {
        var tet = new Tet(0, 0, 0, (byte) 12, (byte) 0);
        for (float bad : new float[] { Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY }) {
            for (int axis = 0; axis < 3; axis++) {
                float[] p = { 100f, 50f, 70f };
                p[axis] = bad;
                var e1 = assertThrows(IllegalArgumentException.class,
                                      () -> TetPointDistance.distance(tet, p[0], p[1], p[2]));
                assertTrue(e1.getMessage().contains(String.valueOf(bad)), e1.getMessage());
                assertThrows(IllegalArgumentException.class,
                             () -> TetPointDistance.distanceSquared(tet, p[0], p[1], p[2]));
            }
        }
    }

    // ---- the point-to-triangle routine on its own ----------------------------------------------------------

    /** Squared distance from p to the closed segment ab. */
    private static double segmentSquared(double[] a, double[] b, double[] p) {
        var ab = sub(b, a);
        double t = Math.max(0, Math.min(1, dot(sub(p, a), ab) / dot(ab, ab)));
        var q = new double[] { a[0] + t * ab[0], a[1] + t * ab[1], a[2] + t * ab[2] };
        var d = sub(p, q);
        return dot(d, d);
    }

    /**
     * Oracle: the least of the three vertices, the three edge segments, and, when the projection of p on the
     * plane falls inside the triangle, the plane distance. No Voronoi-region logic. Returns the squared distance
     * and which kind of feature gave it (0 vertex, 1 edge, 2 interior).
     */
    private static double[] triangleOracleSquared(Point3i pa, Point3i pb, Point3i pc, double[] p) {
        var a = pt(pa);
        var b = pt(pb);
        var c = pt(pc);
        double best = Double.POSITIVE_INFINITY;
        int kind = 0;
        for (var v : new double[][] { a, b, c }) {
            var d = sub(p, v);
            best = Math.min(best, dot(d, d));
        }
        double edges = Math.min(segmentSquared(a, b, p), Math.min(segmentSquared(b, c, p), segmentSquared(a, c, p)));
        if (edges < best) {
            best = edges;
            kind = 1;
        }
        var ab = sub(b, a);
        var ac = sub(c, a);
        var n = new double[] { ab[1] * ac[2] - ab[2] * ac[1], ab[2] * ac[0] - ab[0] * ac[2],
                               ab[0] * ac[1] - ab[1] * ac[0] };
        double nn = dot(n, n);
        var ap = sub(p, a);
        double h = dot(ap, n) / nn;
        var q = new double[] { p[0] - h * n[0], p[1] - h * n[1], p[2] - h * n[2] };
        // q is inside when it is on the inner side of all three edges
        double s1 = dot(cross(sub(b, a), sub(q, a)), n);
        double s2 = dot(cross(sub(c, b), sub(q, b)), n);
        double s3 = dot(cross(sub(a, c), sub(q, c)), n);
        if (s1 >= 0 && s2 >= 0 && s3 >= 0 && h * h * nn < best) {
            best = h * h * nn;
            kind = 2;
        }
        return new double[] { best, kind };
    }

    private static double[] cross(double[] u, double[] v) {
        return new double[] { u[1] * v[2] - u[2] * v[1], u[2] * v[0] - u[0] * v[2], u[0] * v[1] - u[1] * v[0] };
    }

    @Test
    void triangleDistanceMatchesVertexEdgeInteriorOracle() {
        var rnd = new Random(SEED + 3);
        final int world = 1 << 20;
        var kinds = new int[3];
        for (int i = 0; i < 6000; i++) {
            // Three scales: small, world scale (coordinates near 2^20, edges up to a few thousand) and huge.
            int base, span;
            switch (i % 3) {
                case 0 -> { base = 0; span = 1000; }
                case 1 -> { base = world - 2000; span = 4000; }
                default -> { base = 0; span = world; }
            }
            var a = new Point3i(base + rnd.nextInt(span), base + rnd.nextInt(span), base + rnd.nextInt(span));
            var b = new Point3i(base + rnd.nextInt(span), base + rnd.nextInt(span), base + rnd.nextInt(span));
            var c = new Point3i(base + rnd.nextInt(span), base + rnd.nextInt(span), base + rnd.nextInt(span));
            var ab = sub(pt(b), pt(a));
            var ac = sub(pt(c), pt(a));
            var n = cross(ab, ac);
            if (dot(n, n) < 1.0e4) {
                continue;                                   // skip (near-)degenerate triangles
            }
            double cx = (a.x + b.x + c.x) / 3.0, cy = (a.y + b.y + c.y) / 3.0, cz = (a.z + b.z + c.z) / 3.0;
            double scale = Math.sqrt(Math.max(dot(ab, ab), dot(ac, ac)));
            double[] p;
            if (i % 2 == 0) {
                // A point near the triangle: its centroid plus a Gaussian offset of about the triangle's size.
                p = new double[] { (float) (cx + rnd.nextGaussian() * scale), (float) (cy + rnd.nextGaussian() * scale),
                                   (float) (cz + rnd.nextGaussian() * scale) };
            } else {
                // A point above or below the triangle's interior: a random convex combination of the vertices
                // plus an offset along the normal.
                double u = rnd.nextDouble(), v = rnd.nextDouble() * (1 - u), w = 1 - u - v;
                double nl = Math.sqrt(dot(n, n)), off = rnd.nextGaussian() * scale / 4;
                p = new double[] { (float) (u * a.x + v * b.x + w * c.x + off * n[0] / nl),
                                   (float) (u * a.y + v * b.y + w * c.y + off * n[1] / nl),
                                   (float) (u * a.z + v * b.z + w * c.z + off * n[2] / nl) };
            }
            var oracle = triangleOracleSquared(a, b, c, p);
            double expected = oracle[0];
            double got = TetPointDistance.triangleDistanceSquared(a, b, c, p[0], p[1], p[2]);
            assertEquals(Math.sqrt(expected), Math.sqrt(got), 1e-7 * Math.max(1.0, Math.sqrt(expected)),
                         "triangle " + a + b + c + " point " + java.util.Arrays.toString(p));
            kinds[(int) oracle[1]]++;
        }
        // Non-vacuity: the nearest feature was a vertex, an edge and the interior in many cases.
        assertTrue(kinds[0] > 500 && kinds[1] > 500 && kinds[2] > 500,
                   "vertex / edge / interior cases: " + java.util.Arrays.toString(kinds));
    }

    /**
     * The seven Voronoi regions of the triangle (0,0,0), (4,0,0), (0,4,0): probe and its squared distance. The edge
     * probes are off-centre (feet at 1/4 and 3/4 along the edges, and 1/4 along bc from b) so a fixed edge
     * parameter such as 0.5 gives a wrong answer.
     */
    private static final double[][] REGION_PROBES = {
        // vertex a, vertex b, vertex c, edge ab, edge ac, edge bc, face interior
        { -1, -1, 1, 3 }, { 5, -1, 2, 6 }, { -1, 5, 2, 6 }, { 1, -1, 1, 2 }, { -1, 3, 1, 2 }, { 3.5, 1.5, 1, 1.5 },
        { 1, 1, 3, 9 } };

    private static final String[] REGION_NAMES = { "vertex a", "vertex b", "vertex c", "edge ab", "edge ac", "edge bc",
                                                   "face" };

    @Test
    void triangleDistanceInEachVoronoiRegionUnderAllVertexPermutations() {
        var verts = new Point3i[] { new Point3i(0, 0, 0), new Point3i(4, 0, 0), new Point3i(0, 4, 0) };
        int[][] perms = { { 0, 1, 2 }, { 0, 2, 1 }, { 1, 0, 2 }, { 1, 2, 0 }, { 2, 0, 1 }, { 2, 1, 0 } };
        int cases = 0;
        for (int offset : new int[] { 0, 1 << 20 }) {                   // at the origin and at world scale
            for (var perm : perms) {
                var a = new Point3i(verts[perm[0]].x + offset, verts[perm[0]].y + offset, verts[perm[0]].z + offset);
                var b = new Point3i(verts[perm[1]].x + offset, verts[perm[1]].y + offset, verts[perm[1]].z + offset);
                var c = new Point3i(verts[perm[2]].x + offset, verts[perm[2]].y + offset, verts[perm[2]].z + offset);
                for (int r = 0; r < REGION_PROBES.length; r++) {
                    var probe = REGION_PROBES[r];
                    double got = TetPointDistance.triangleDistanceSquared(a, b, c, probe[0] + offset,
                                                                          probe[1] + offset, probe[2] + offset);
                    assertEquals(probe[3], got, 1e-9, REGION_NAMES[r] + " with vertices " + java.util.Arrays.toString(perm)
                                                      + " offset " + offset);
                    cases++;
                }
            }
        }
        assertEquals(2 * 6 * 7, cases);
    }
}
