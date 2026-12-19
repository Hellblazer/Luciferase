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
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 3a: point-to-tetrahedron distance, checked against two oracles that do not share its code: a
 * brute-force sample of the tetrahedron's surface with a rigorous error bound, and analytic cases built from
 * the outward face normals (face, edge and vertex regions). Zero-ness is checked against
 * {@link Tet#contains12DOP}. Seeded and deterministic; no clocks.
 */
@Timeout(60)
class TetDistanceTest {

    private static final byte[] LEVELS = {12, 18};          // edge 512 and 8
    private static final long   SEED   = 24_0319L;

    private static Tet tetAt(byte level, byte type) {
        int h = 1 << (21 - level);
        return new Tet(3 * h, 5 * h, 2 * h, level, type);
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
                    double d = TetDistance.distance(tet, x, y, z);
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
        assertTrue(inside > 1000, "inside samples: " + inside);
        assertTrue(outside > 3000, "outside samples: " + outside);
    }

    @Test
    void verticesAndEdgeMidpointsAreAtZero() {
        for (byte level : LEVELS) {
            for (byte type = 0; type < 6; type++) {
                var tet = tetAt(level, type);
                var v = tet.coordinates();
                for (int i = 0; i < 4; i++) {
                    assertEquals(0.0, TetDistance.distance(tet, v[i].x, v[i].y, v[i].z), "vertex " + i);
                    for (int j = i + 1; j < 4; j++) {
                        float mx = (v[i].x + v[j].x) / 2f, my = (v[i].y + v[j].y) / 2f, mz = (v[i].z + v[j].z) / 2f;
                        assertEquals(0.0, TetDistance.distance(tet, mx, my, mz), "edge " + i + "-" + j);
                    }
                }
            }
        }
    }

    // ---- brute-force oracle: sample the surface --------------------------------------------------------

    /**
     * Least distance over a barycentric lattice of n subdivisions on each of the four faces. This is an upper
     * bound on the true distance. Every point of a face lies within {@code longestEdge / n} of a lattice point
     * (a face of a Kuhn tetrahedron is a right or equilateral triangle, whose lattice cell has circumradius at
     * most longestEdge / n), so {@code sampled^2 <= true^2 + (longestEdge / n)^2}.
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
                    double exact = TetDistance.distance(tet, x, y, z);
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
        assertTrue(checked > 800, "outside points checked: " + checked);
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
     * A point at distance t from {@code foot} along {@code dir}, rounded to float, and the distance the float
     * point really has from the foot (the rounding changes the offset by at most a few float spacings).
     */
    private static void assertRegion(Tet tet, double[] foot, double[] dir, double t, String what) {
        float x = (float) (foot[0] + t * dir[0]);
        float y = (float) (foot[1] + t * dir[1]);
        float z = (float) (foot[2] + t * dir[2]);
        double dx = x - foot[0], dy = y - foot[1], dz = z - foot[2];
        double expected = Math.sqrt(dx * dx + dy * dy + dz * dz);
        assertFalse(tet.contains12DOP(x, y, z), what + ": point should be outside");
        assertEquals(expected, TetDistance.distance(tet, x, y, z), 1e-9 * Math.max(1, expected), what);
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
                        assertRegion(tet, foot, normals[f], t, "face " + f + " type " + type + " level " + level);
                        cases++;
                    }
                    // Edge regions: an edge is shared by the two faces that omit its two endpoints' complements;
                    // the sum of those two outward normals is perpendicular to the edge and in its normal cone.
                    for (int i = 0; i < 4; i++) {
                        for (int j = i + 1; j < 4; j++) {
                            // faces containing both i and j are the faces omitting the other two vertices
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
                            assertRegion(tet, foot, dir, t, "edge " + i + "-" + j + " type " + type + " level " + level);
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
                        assertRegion(tet, pt(c[v]), unit(sum), t, "vertex " + v + " type " + type + " level " + level);
                        cases++;
                    }
                }
            }
        }
        assertEquals(2 * 6 * 5 * (4 + 6 + 4), cases);
    }

    // ---- hand-derived case, exact in floats --------------------------------------------------------------

    @Test
    void typeZeroFacePlaneDistanceIsExact() {
        // Type 0 at the origin, level 12 (edge 512): v = (0,0,0), (h,0,0), (h,0,h), (h,h,h). The face
        // v1 v2 v3 lies in the plane x = h; its triangle in (y, z) is (0,0), (0,h), (h,h), so (y, z) =
        // (128, 256) (y <= z) is interior. A point 100 beyond the plane is at distance exactly 100.
        var tet = new Tet(0, 0, 0, (byte) 12, (byte) 0);
        assertEquals(100.0, TetDistance.distance(tet, 612f, 128f, 256f), 0.0);
        assertEquals(10000.0, TetDistance.distanceSquared(tet, 612f, 128f, 256f), 0.0);
        // Nearest the vertex (h, h, h) = (512, 512, 512): from (515, 516, 524) the offset is (3, 4, 12), 13.
        assertEquals(13.0, TetDistance.distance(tet, 515f, 516f, 524f), 1e-12);
    }
}
