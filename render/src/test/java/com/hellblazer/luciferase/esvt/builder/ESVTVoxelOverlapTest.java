/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.esvt.builder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.hellblazer.luciferase.esvt.traversal.ESVTChildGeometry;

/**
 * The tetrahedron-box overlap test of the voxel build (Luciferase-r8jrw), against an oracle that shares none of its
 * code: the intersection of the tetrahedron and the box as a convex polytope, found by solving every triple of its
 * ten bounding planes for a vertex and keeping the vertices the other planes allow. The polytope has volume exactly
 * when the interiors meet.
 *
 * <p>Seeded, no clocks.
 */
@Timeout(60)
class ESVTVoxelOverlapTest {

    // ------------------------------------------------------------------ the oracle

    /** The vertices of tet(v) intersected with the box, by plane-triple enumeration. */
    private static List<double[]> polytope(double[] v, double[] box) {
        var normals = new ArrayList<double[]>();
        var offsets = new ArrayList<Double>();
        for (int i = 0; i < 4; i++) {
            int a = (i + 1) & 3, b = (i + 2) & 3, c = (i + 3) & 3;
            double[] u = {v[3 * b] - v[3 * a], v[3 * b + 1] - v[3 * a + 1], v[3 * b + 2] - v[3 * a + 2]};
            double[] w = {v[3 * c] - v[3 * a], v[3 * c + 1] - v[3 * a + 1], v[3 * c + 2] - v[3 * a + 2]};
            double[] n = {u[1] * w[2] - u[2] * w[1], u[2] * w[0] - u[0] * w[2], u[0] * w[1] - u[1] * w[0]};
            double len = Math.sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2]);
            for (int k = 0; k < 3; k++) {
                n[k] /= len;
            }
            double d = n[0] * v[3 * a] + n[1] * v[3 * a + 1] + n[2] * v[3 * a + 2];
            double side = n[0] * v[3 * i] + n[1] * v[3 * i + 1] + n[2] * v[3 * i + 2] - d;
            if (side > 0) { // make n point away from the vertex the face is opposite
                for (int k = 0; k < 3; k++) {
                    n[k] = -n[k];
                }
                d = -d;
            }
            normals.add(n);
            offsets.add(d);
        }
        for (int k = 0; k < 3; k++) {
            double[] lo = new double[3], hi = new double[3];
            lo[k] = -1;
            hi[k] = 1;
            normals.add(lo);
            offsets.add(-box[k]);
            normals.add(hi);
            offsets.add(box[3 + k]);
        }
        var vertices = new ArrayList<double[]>();
        int n = normals.size();
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                for (int k = j + 1; k < n; k++) {
                    var p = solve(normals.get(i), normals.get(j), normals.get(k), offsets.get(i), offsets.get(j),
                                  offsets.get(k));
                    if (p == null) {
                        continue;
                    }
                    boolean feasible = true;
                    for (int m = 0; m < n && feasible; m++) {
                        var q = normals.get(m);
                        feasible = q[0] * p[0] + q[1] * p[1] + q[2] * p[2] <= offsets.get(m) + 1e-7;
                    }
                    if (feasible) {
                        vertices.add(p);
                    }
                }
            }
        }
        return vertices;
    }

    private static double[] solve(double[] a, double[] b, double[] c, double da, double db, double dc) {
        double det = a[0] * (b[1] * c[2] - b[2] * c[1]) - a[1] * (b[0] * c[2] - b[2] * c[0])
                     + a[2] * (b[0] * c[1] - b[1] * c[0]);
        if (Math.abs(det) < 1e-9) {
            return null;
        }
        double x = (da * (b[1] * c[2] - b[2] * c[1]) - a[1] * (db * c[2] - b[2] * dc) + a[2] * (db * c[1] - b[1] * dc))
                   / det;
        double y = (a[0] * (db * c[2] - b[2] * dc) - da * (b[0] * c[2] - b[2] * c[0]) + a[2] * (b[0] * dc - db * c[0]))
                   / det;
        double z = (a[0] * (b[1] * dc - db * c[1]) - a[1] * (b[0] * dc - db * c[0]) + da * (b[0] * c[1] - b[1] * c[0]))
                   / det;
        return new double[] {x, y, z};
    }

    /** The volume of the convex hull of the points, as the largest tetrahedron among them times a fixed factor. */
    private static double volumeOf(List<double[]> points) {
        double best = 0;
        int n = points.size();
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                for (int k = j + 1; k < n; k++) {
                    for (int l = k + 1; l < n; l++) {
                        var p = points.get(i);
                        var u = diff(points.get(j), p);
                        var v = diff(points.get(k), p);
                        var w = diff(points.get(l), p);
                        double det = u[0] * (v[1] * w[2] - v[2] * w[1]) - u[1] * (v[0] * w[2] - v[2] * w[0])
                                     + u[2] * (v[0] * w[1] - v[1] * w[0]);
                        best = Math.max(best, Math.abs(det) / 6);
                    }
                }
            }
        }
        return best;
    }

    private static double[] diff(double[] a, double[] b) {
        return new double[] {a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    }

    private static double[] grown(double[] box, double by) {
        return new double[] {box[0] - by, box[1] - by, box[2] - by, box[3] + by, box[4] + by, box[5] + by};
    }

    // ------------------------------------------------------------------ the cases

    private static double[] randomTet(Random random) {
        var v = new double[12];
        double scale = 1 + random.nextInt(60);
        double ox = random.nextDouble() * 100, oy = random.nextDouble() * 100, oz = random.nextDouble() * 100;
        for (int i = 0; i < 4; i++) {
            v[3 * i] = ox + random.nextDouble() * scale;
            v[3 * i + 1] = oy + random.nextDouble() * scale;
            v[3 * i + 2] = oz + random.nextDouble() * scale;
        }
        return v;
    }

    /** A box whose low corner is within the tetrahedron's bounding box grown by a quarter of its size. */
    private static double[] randomBox(Random random, double[] tet) {
        double[] lo = new double[3];
        for (int a = 0; a < 3; a++) {
            double min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
            for (int i = 0; i < 4; i++) {
                min = Math.min(min, tet[3 * i + a]);
                max = Math.max(max, tet[3 * i + a]);
            }
            double span = max - min;
            lo[a] = min - span / 4 + random.nextDouble() * span * 1.25;
        }
        double sx = 0.5 + random.nextDouble() * 20, sy = 0.5 + random.nextDouble() * 20,
        sz = 0.5 + random.nextDouble() * 20;
        return new double[] {lo[0], lo[1], lo[2], lo[0] + sx, lo[1] + sy, lo[2] + sz};
    }

    /** True when the four points span a volume (a tetrahedron the oracle can use). */
    private static boolean solid(double[] v) {
        var u = diff(new double[] {v[3], v[4], v[5]}, new double[] {v[0], v[1], v[2]});
        var w = diff(new double[] {v[6], v[7], v[8]}, new double[] {v[0], v[1], v[2]});
        var x = diff(new double[] {v[9], v[10], v[11]}, new double[] {v[0], v[1], v[2]});
        double det = u[0] * (w[1] * x[2] - w[2] * x[1]) - u[1] * (w[0] * x[2] - w[2] * x[0])
                     + u[2] * (w[0] * x[1] - w[1] * x[0]);
        return Math.abs(det) / 6 > 1.0;
    }

    @Test
    void randomTetrahedraAndBoxesAgreeWithThePolytopeOracleOutsideTheStatedGap() {
        var random = new Random(0x7e7b0dL);
        int cases = 0, overlapping = 0, apart = 0, between = 0;
        while (cases < 3000) {
            var tet = randomTet(random);
            if (!solid(tet)) {
                continue;
            }
            var box = randomBox(random, tet);
            cases++;
            boolean sat = ESVTVoxelOverlap.overlaps(tet, box);
            // Box shrunk by 0.05 on each side (when it still has volume) and still meeting the tetrahedron: overlap
            var shrunk = grown(box, -0.05);
            if (shrunk[0] < shrunk[3] && shrunk[1] < shrunk[4] && shrunk[2] < shrunk[5]
                && volumeOf(polytope(tet, shrunk)) > 1e-6) {
                overlapping++;
                assertTrue(sat, "the oracle has volume in the shrunk box, the test says apart: tet "
                                + java.util.Arrays.toString(tet) + " box " + java.util.Arrays.toString(box));
            } else if (polytope(tet, grown(box, 0.05)).isEmpty()) {
                // Not even a point of the box grown by 0.05 is in the tetrahedron: apart
                apart++;
                assertFalse(sat, "the oracle has nothing in the grown box, the test says overlap: tet "
                                 + java.util.Arrays.toString(tet) + " box " + java.util.Arrays.toString(box));
            } else {
                between++;
            }
        }
        System.out.printf("OVERLAP random: %d cases, %d overlapping, %d apart, %d within 0.05 of touching (either answer ok)%n",
                          cases, overlapping, apart, between);
        assertTrue(overlapping > 300 && apart > 300 && between > 0, "both answers are exercised: " + overlapping + ", " + apart);
    }

    /**
     * The real use: tetrahedra of a level against boxes on a lattice whose boundaries meet the tetrahedra's faces and
     * vertices exactly, where touching is common. The oracle is exact here: a touching pair has a polytope of zero
     * volume, an overlapping one a volume of at least a hundredth of the box.
     */
    @Test
    void latticeBoxesAgainstTheTetrahedraOfALevelTouchingIsNotOverlap() {
        int level = 1;
        double cell = 1 << (21 - level);
        double[] unit = {cell / 2, cell};
        int overlapping = 0, touching = 0, apart = 0;
        var verts = new float[12];
        for (int type = 0; type < 6; type++) {
            ESVTChildGeometry.cubeRootChildVertices(type, verts);
            // the level-0 tetrahedra scaled to Tetree units, and their children at level 1 and 2 by Bey
            var level0 = verts.clone();
            var children = new ArrayList<float[]>();
            var types = new ArrayList<Integer>();
            collect(level0, type, 0, level, children, types);
            for (var tet32 : children) {
                var tet = new double[12];
                for (int i = 0; i < 12; i++) {
                    tet[i] = (double) tet32[i] * (1 << 21);
                }
                for (double u : unit) {
                    int last = (int) (2 * cell / u);
                    for (int ix = -1; ix <= last; ix++) {
                        for (int iy = -1; iy <= last; iy++) {
                            for (int iz = -1; iz <= last; iz++) {
                                var box = new double[] {ix * u, iy * u, iz * u, (ix + 1) * u, (iy + 1) * u,
                                                        (iz + 1) * u};
                                var poly = polytope(tet, box);
                                double volume = poly.isEmpty() ? 0 : volumeOf(poly);
                                boolean expected = volume > 1e-6 * u * u * u;
                                assertEquals(expected, ESVTVoxelOverlap.overlaps(tet, box),
                                             "tet " + java.util.Arrays.toString(tet) + " box "
                                             + java.util.Arrays.toString(box) + " volume " + volume);
                                if (expected) {
                                    overlapping++;
                                } else if (poly.isEmpty()) {
                                    apart++;
                                } else {
                                    touching++;
                                }
                            }
                        }
                    }
                }
            }
        }
        System.out.printf("OVERLAP lattice: %d overlapping, %d touching only, %d apart%n", overlapping, touching, apart);
        assertTrue(touching > 300 && overlapping > 200 && apart > 300,
                   "all three kinds of pair are exercised: " + overlapping + ", " + touching + ", " + apart);
    }

    private static void collect(float[] verts, int type, int level, int target, List<float[]> out,
                                List<Integer> types) {
        if (level == target) {
            out.add(verts);
            types.add(type);
            return;
        }
        var child = new float[12];
        for (int m = 0; m < 8; m++) {
            ESVTChildGeometry.childVertices(verts, m, type, child);
            collect(child.clone(), ESVTChildGeometry.childType(type, m), level + 1, target, out, types);
        }
    }

    @Test
    void aBoxHoldingTheWholeTetrahedronAndABoxInsideItBothOverlap() {
        double[] tet = {0, 0, 0, 10, 0, 0, 0, 10, 0, 0, 0, 10};
        assertTrue(ESVTVoxelOverlap.overlaps(tet, new double[] {-1, -1, -1, 11, 11, 11}), "a box around it");
        assertTrue(ESVTVoxelOverlap.overlaps(tet, new double[] {1, 1, 1, 2, 2, 2}), "a box inside it");
        assertFalse(ESVTVoxelOverlap.overlaps(tet, new double[] {4, 4, 4, 9, 9, 9}), "beyond the slanted face");
        assertFalse(ESVTVoxelOverlap.overlaps(tet, new double[] {10, 0, 0, 12, 5, 5}), "touching at a vertex only");
        assertFalse(ESVTVoxelOverlap.overlaps(tet, new double[] {-5, 0, 0, 0, 5, 5}), "touching at a face only");
    }
}
