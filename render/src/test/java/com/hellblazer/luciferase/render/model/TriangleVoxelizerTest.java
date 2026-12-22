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
package com.hellblazer.luciferase.render.model;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.hellblazer.luciferase.geometry.Point3i;

/**
 * {@link TriangleVoxelizer} against shapes whose voxels can be computed another way. The expected sets here come from
 * a brute-force rule (a voxel box against the faces of a cuboid; a point-to-triangle distance for a sphere) and share
 * no code with the separating-axis test.
 */
@Timeout(120)
class TriangleVoxelizerTest {

    private static final Path FILE = Path.of("test.obj");

    private static Set<Point3i> set(VoxelModel m) {
        return new HashSet<>(m.voxels());
    }

    private static SurfaceMesh cuboid(float lx, float ly, float lz) {
        float[] v = {0, 0, 0, lx, 0, 0, lx, ly, 0, 0, ly, 0, 0, 0, lz, lx, 0, lz, lx, ly, lz, 0, ly, lz};
        int[] t = {0, 2, 1, 0, 3, 2, 4, 5, 6, 4, 6, 7, 0, 1, 5, 0, 5, 4, 3, 7, 6, 3, 6, 2, 0, 4, 7, 0, 7, 3, 1, 2, 6,
                   1, 6, 5};
        return SurfaceMesh.of(v, t);
    }

    /** Voxels whose closed box meets the surface of the cuboid [0,l]^3 (per axis, in grid units). */
    private static Set<Point3i> expectedShell(int grid, double lx, double ly, double lz) {
        var out = new HashSet<Point3i>();
        double[] l = {lx, ly, lz};
        for (int i = 0; i < grid; i++) {
            for (int j = 0; j < grid; j++) {
                for (int k = 0; k < grid; k++) {
                    int[] c = {i, j, k};
                    boolean within = true, onFace = false;
                    for (int a = 0; a < 3; a++) {
                        double lo = c[a], hi = c[a] + 1;
                        if (hi < 0 || lo > l[a]) {
                            within = false;
                        }
                        if (lo <= 0 && 0 <= hi || lo <= l[a] && l[a] <= hi) {
                            onFace = true;
                        }
                    }
                    if (within && onFace) {
                        out.add(new Point3i(i, j, k));
                    }
                }
            }
        }
        return out;
    }

    @Test
    void aCubeWhoseFacesLieOnVoxelBoundariesGivesTheShellExactly() throws Exception {
        var m = TriangleVoxelizer.voxelize(ModelFixtures.cube(1f), 8, FILE);
        assertEquals(8 * 8 * 8 - 6 * 6 * 6, m.voxels().size(), "8^3 shell is 296 voxels");
        assertEquals(expectedShell(8, 8, 8, 8), set(m));
        assertEquals(8, m.grid());
    }

    @Test
    void aCuboidOffTheVoxelGridGivesExactlyTheVoxelsItsFacesCross() throws Exception {
        // longest side 8 -> scale 1; the shorter sides are 5.5 and 4.25 voxels, so their far faces cut voxels
        var m = TriangleVoxelizer.voxelize(cuboid(8f, 5.5f, 4.25f), 8, FILE);
        // the occupied box is normalised to 0, so compare in that frame (it starts at 0 already)
        assertEquals(expectedShell(8, 8, 5.5, 4.25), set(m));
        assertEquals(8, m.extentX());
        assertEquals(6, m.extentY());
        assertEquals(5, m.extentZ());
    }

    @Test
    void aSceneAtAnotherScaleAndPositionGivesTheSameVoxels() throws Exception {
        var a = TriangleVoxelizer.voxelize(cuboid(8f, 5.5f, 4.25f), 8, FILE);
        // the same cuboid scaled 3x and moved: the bounding box is mapped to the grid, so the voxels are the same
        var big = cuboid(24f, 16.5f, 12.75f);
        float[] xyz = new float[big.vertexCount() * 3];
        for (int v = 0; v < big.vertexCount(); v++) {
            xyz[3 * v] = big.x(v) - 100;
            xyz[3 * v + 1] = big.y(v) + 40;
            xyz[3 * v + 2] = big.z(v) + 7;
        }
        int[] tri = new int[big.triangleCount() * 3];
        for (int t = 0; t < big.triangleCount(); t++) {
            for (int c = 0; c < 3; c++) {
                tri[3 * t + c] = big.index(t, c);
            }
        }
        var b = TriangleVoxelizer.voxelize(SurfaceMesh.of(xyz, tri), 8, FILE);
        assertEquals(set(a), set(b));
    }

    // ---------------------------------------------------------------- sphere

    private static double[] closestOnTriangle(double[] p, double[] a, double[] b, double[] c) {
        // Ericson, Real-Time Collision Detection, 5.1.5
        double[] ab = sub(b, a), ac = sub(c, a), ap = sub(p, a);
        double d1 = dot(ab, ap), d2 = dot(ac, ap);
        if (d1 <= 0 && d2 <= 0) {
            return a;
        }
        double[] bp = sub(p, b);
        double d3 = dot(ab, bp), d4 = dot(ac, bp);
        if (d3 >= 0 && d4 <= d3) {
            return b;
        }
        double vc = d1 * d4 - d3 * d2;
        if (vc <= 0 && d1 >= 0 && d3 <= 0) {
            return add(a, mul(ab, d1 / (d1 - d3)));
        }
        double[] cp = sub(p, c);
        double d5 = dot(ab, cp), d6 = dot(ac, cp);
        if (d6 >= 0 && d5 <= d6) {
            return c;
        }
        double vb = d5 * d2 - d1 * d6;
        if (vb <= 0 && d2 >= 0 && d6 <= 0) {
            return add(a, mul(ac, d2 / (d2 - d6)));
        }
        double va = d3 * d6 - d5 * d4;
        if (va <= 0 && d4 - d3 >= 0 && d5 - d6 >= 0) {
            return add(b, mul(sub(c, b), (d4 - d3) / ((d4 - d3) + (d5 - d6))));
        }
        double denom = 1.0 / (va + vb + vc);
        return add(a, add(mul(ab, vb * denom), mul(ac, vc * denom)));
    }

    private static double[] sub(double[] a, double[] b) {
        return new double[] {a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    }

    private static double[] add(double[] a, double[] b) {
        return new double[] {a[0] + b[0], a[1] + b[1], a[2] + b[2]};
    }

    private static double[] mul(double[] a, double s) {
        return new double[] {a[0] * s, a[1] * s, a[2] * s};
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static final int SPHERE_GRID = 32;

    /** The sphere mesh mapped to grid space as the voxelizer maps it (bounding box to the origin, one scale). */
    private record Scene(SurfaceMesh mesh, double[][] v, double[] min, double scale) {
    }

    private static Scene scene(SurfaceMesh mesh, int grid) {
        double[] min = {Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE};
        double[] max = {-Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
        for (int i = 0; i < mesh.vertexCount(); i++) {
            double[] p = {mesh.x(i), mesh.y(i), mesh.z(i)};
            for (int a = 0; a < 3; a++) {
                min[a] = Math.min(min[a], p[a]);
                max[a] = Math.max(max[a], p[a]);
            }
        }
        double side = Math.max(max[0] - min[0], Math.max(max[1] - min[1], max[2] - min[2]));
        double scale = grid / side;
        var v = new double[mesh.vertexCount()][];
        for (int i = 0; i < v.length; i++) {
            v[i] = new double[] {(mesh.x(i) - min[0]) * scale, (mesh.y(i) - min[1]) * scale,
                                 (mesh.z(i) - min[2]) * scale};
        }
        return new Scene(mesh, v, min, scale);
    }

    @Test
    void everyVoxelTheSphereSurfaceCrossesIsSetAndNoVoxelIsMoreThanOneAway() throws Exception {
        var mesh = ModelFixtures.sphere(24, 48, 3f, 10f, -5f, 2f);
        var model = TriangleVoxelizer.voxelize(mesh, SPHERE_GRID, FILE);
        var sc = scene(mesh, SPHERE_GRID);

        // normalisation shifted the occupied box to 0; recover the shift from the grid-space bounding box
        double lox = Double.MAX_VALUE, loy = Double.MAX_VALUE, loz = Double.MAX_VALUE;
        for (var p : sc.v) {
            lox = Math.min(lox, p[0]);
            loy = Math.min(loy, p[1]);
            loz = Math.min(loz, p[2]);
        }
        int sx = Math.max(0, (int) Math.floor(lox - 1e-6));
        int sy = Math.max(0, (int) Math.floor(loy - 1e-6));
        int sz = Math.max(0, (int) Math.floor(loz - 1e-6));
        var voxels = new HashSet<Point3i>();
        for (var p : model.voxels()) {
            voxels.add(new Point3i(p.x + sx, p.y + sy, p.z + sz));
        }
        assertTrue(voxels.size() > 2000, "a sphere at grid 32 crosses a few thousand voxels, got " + voxels.size());

        // 1) every surface sample's voxel is set (samples on the triangles, away from voxel faces)
        var rnd = new Random(20261220L);
        int checked = 0;
        for (int t = 0; t < mesh.triangleCount(); t++) {
            var a = sc.v[mesh.index(t, 0)];
            var b = sc.v[mesh.index(t, 1)];
            var c = sc.v[mesh.index(t, 2)];
            for (int s = 0; s < 40; s++) {
                double u = rnd.nextDouble(), w = rnd.nextDouble();
                if (u + w > 1) {
                    u = 1 - u;
                    w = 1 - w;
                }
                double[] p = {a[0] + u * (b[0] - a[0]) + w * (c[0] - a[0]), a[1] + u * (b[1] - a[1]) + w * (c[1] - a[1]),
                              a[2] + u * (b[2] - a[2]) + w * (c[2] - a[2])};
                var cell = new Point3i((int) Math.floor(p[0]), (int) Math.floor(p[1]), (int) Math.floor(p[2]));
                assertTrue(voxels.contains(cell), "surface point " + java.util.Arrays.toString(p) + " lies in voxel "
                                                  + cell + " which is not set");
                checked++;
            }
        }
        assertTrue(checked > 40_000);

        // 2) every set voxel's box meets a triangle: the centre is within sqrt(3)/2 of some triangle
        double bound = Math.sqrt(3) / 2 + 1e-4;
        double worst = 0;
        for (var cell : voxels) {
            double[] centre = {cell.x + 0.5, cell.y + 0.5, cell.z + 0.5};
            double best = Double.MAX_VALUE;
            for (int t = 0; t < mesh.triangleCount(); t++) {
                var q = closestOnTriangle(centre, sc.v[mesh.index(t, 0)], sc.v[mesh.index(t, 1)],
                                          sc.v[mesh.index(t, 2)]);
                var d = sub(centre, q);
                best = Math.min(best, Math.sqrt(dot(d, d)));
            }
            worst = Math.max(worst, best);
            assertTrue(best <= bound, "voxel " + cell + " is " + best + " from the surface, more than " + bound);
        }
        System.out.printf("SPHERE grid %d: %d voxels, %d surface samples all set, farthest voxel centre %.3f from the"
                          + " surface (bound %.3f)%n", SPHERE_GRID, voxels.size(), checked, worst, bound);
    }

    @Test
    void theResultDoesNotDependOnTriangleOrder() throws Exception {
        var mesh = ModelFixtures.sphere(10, 16, 2f, 0f, 0f, 0f);
        var a = TriangleVoxelizer.voxelize(mesh, 20, FILE);
        int n = mesh.triangleCount();
        var order = new ArrayList<Integer>();
        for (int i = 0; i < n; i++) {
            order.add(i);
        }
        java.util.Collections.shuffle(order, new Random(7));
        int[] tri = new int[3 * n];
        for (int i = 0; i < n; i++) {
            for (int c = 0; c < 3; c++) {
                tri[3 * i + c] = mesh.index(order.get(i), c);
            }
        }
        float[] xyz = new float[3 * mesh.vertexCount()];
        for (int v = 0; v < mesh.vertexCount(); v++) {
            xyz[3 * v] = mesh.x(v);
            xyz[3 * v + 1] = mesh.y(v);
            xyz[3 * v + 2] = mesh.z(v);
        }
        var b = TriangleVoxelizer.voxelize(SurfaceMesh.of(xyz, tri), 20, FILE);
        assertEquals(a.voxels(), b.voxels(), "same voxels in the same (sorted) order");
        assertEquals(a.voxels(), TriangleVoxelizer.voxelize(mesh, 20, FILE).voxels(), "and the same on a second run");
    }

    @Test
    void aSingleTriangleSetsEveryVoxelItTouches() throws Exception {
        // a slanted triangle in an 8-grid: compare the scan conversion with a brute-force pass over every voxel
        float[] v = {0f, 0f, 0f, 8f, 1.3f, 0.7f, 2.1f, 7.9f, 5.2f};
        var mesh = SurfaceMesh.of(v, new int[] {0, 1, 2});
        var got = set(TriangleVoxelizer.voxelize(mesh, 8, FILE));
        // brute force: the box overlaps the triangle iff the 13-axis SAT passes; use sampled distance as a second
        // opinion, which is exact enough here because the sample is dense
        var sc = scene(mesh, 8);
        var want = new HashSet<Point3i>();
        var a = sc.v[0];
        var b = sc.v[1];
        var c = sc.v[2];
        int n = 400;
        for (int i = 0; i <= n; i++) {
            for (int j = 0; i + j <= n; j++) {
                double u = (double) i / n, w = (double) j / n;
                int x = (int) Math.floor(a[0] + u * (b[0] - a[0]) + w * (c[0] - a[0]));
                int y = (int) Math.floor(a[1] + u * (b[1] - a[1]) + w * (c[1] - a[1]));
                int z = (int) Math.floor(a[2] + u * (b[2] - a[2]) + w * (c[2] - a[2]));
                want.add(new Point3i(Math.min(7, x), Math.min(7, y), Math.min(7, z)));
            }
        }
        // the voxelizer is conservative (a vertex on a voxel face also sets the neighbour), so it holds every sampled
        // voxel, and anything extra must still touch the triangle
        assertTrue(got.containsAll(want), "missing: " + diff(want, got));
        for (var p : got) {
            double[] centre = {p.x + 0.5, p.y + 0.5, p.z + 0.5};
            var d = sub(centre, closestOnTriangle(centre, a, b, c));
            assertTrue(Math.sqrt(dot(d, d)) <= Math.sqrt(3) / 2 + 1e-4, "voxel " + p + " is too far from the triangle");
        }
    }

    private static Set<Point3i> diff(Set<Point3i> a, Set<Point3i> b) {
        var d = new HashSet<>(a);
        d.removeAll(b);
        return d;
    }

    @Test
    void aTriangleOfNoAreaSetsTheVoxelsAlongItsLongestEdge() throws Exception {
        float[] v = {0f, 0f, 0f, 6f, 0f, 0f, 3f, 0f, 0f, 0f, 1f, 0f};
        // collinear triangle (0,0,0) (6,0,0) (3,0,0) plus an anchor vertex to give the bounding box height
        var mesh = SurfaceMesh.of(v, new int[] {0, 1, 2});
        var got = set(TriangleVoxelizer.voxelize(mesh, 6, FILE));
        // the bounding box is only 6 x 0 x 0 (vertex 3 is not used by a triangle but counts for the box: 6 x 1 x 0)
        assertEquals(6, got.size());
        for (int i = 0; i < 6; i++) {
            assertTrue(got.contains(new Point3i(i, 0, 0)), "voxel " + i);
        }
    }

    @Test
    void anEmptyMeshGivesNoVoxels() throws Exception {
        var m = TriangleVoxelizer.voxelize(SurfaceMesh.of(new float[] {0, 0, 0}, new int[0]), 16, FILE);
        assertTrue(m.voxels().isEmpty());
    }

    @Test
    void aSurfaceBeyondTheVoxelCapIsRefusedNotBuilt() {
        // a 4096 x 4096 plane is 16.7 million voxels; the cap is 2 million
        float[] v = {0, 0, 0, 100, 0, 0, 100, 100, 0, 0, 100, 0, 0, 0, 100};
        var mesh = SurfaceMesh.of(v, new int[] {0, 1, 2, 0, 2, 3, 0, 3, 4});
        var e = assertThrows(ModelFormatException.class,
                             () -> TriangleVoxelizer.voxelize(mesh, 4096, FILE, "-g/--grid"));
        assertTrue(e.getMessage().contains("test.obj"), e.getMessage());
        assertTrue(e.getMessage().contains("lower -g/--grid"), e.getMessage());
        // a caller that gives no option name still gets a sentence that can be read
        var plain = assertThrows(ModelFormatException.class, () -> TriangleVoxelizer.voxelize(mesh, 4096, FILE));
        assertTrue(plain.getMessage().contains("lower the grid size"), plain.getMessage());
    }

    /**
     * F7: a mesh of one triangle repeated is bounded work, not an unbounded one. The triangle covers about a million
     * voxels, under the voxel cap on its own; 250 copies are 250 million cells of scanning, over the work budget.
     */
    @Test
    void aTriangleRepeatedWithoutEndIsRefusedOnTheWorkBudget() {
        // vertex 3 is used by no triangle and gives the box its 100 unit side
        float[] v = {0, 0, 0, 35, 0, 0, 0, 35, 0, 100, 100, 100};
        int[] t = new int[3 * 250];
        for (int i = 0; i < 250; i++) {
            t[3 * i + 1] = 1;
            t[3 * i + 2] = 2;
        }
        var mesh = SurfaceMesh.of(v, t);
        var once = assertDoesNotThrow(() -> TriangleVoxelizer.voxelize(SurfaceMesh.of(v, new int[] {0, 1, 2}), 4096, FILE,
                                                                       "-g/--grid"));
        assertTrue(once.voxels().size() > 900_000 && once.voxels().size() < 2_000_000, "" + once.voxels().size());
        var e = assertThrows(ModelFormatException.class, () -> TriangleVoxelizer.voxelize(mesh, 4096, FILE, "-g/--grid"));
        assertTrue(e.getMessage().contains("too much work") && e.getMessage().contains("lower -g/--grid"),
                   e.getMessage());
    }

    @Test
    void aCollinearTriangleRepeatedWithoutEndIsRefusedOnTheWorkBudget() {
        // zero-area triangles sample their longest edge (about 16,000 samples at grid 4096) and used to skip the budget
        float[] v = {0, 0, 0, 100, 0, 0, 50, 0, 0};
        int[] once = {0, 1, 2};
        assertDoesNotThrow(() -> TriangleVoxelizer.voxelize(SurfaceMesh.of(v, once), 4096, FILE, "-g/--grid"));
        int[] t = new int[3 * 13_000];
        for (int i = 0; i < 13_000; i++) {
            t[3 * i + 1] = 1;
            t[3 * i + 2] = 2;
        }
        var mesh = SurfaceMesh.of(v, t);
        var e = assertThrows(ModelFormatException.class, () -> TriangleVoxelizer.voxelize(mesh, 4096, FILE, "-g/--grid"));
        assertTrue(e.getMessage().contains("too much work") && e.getMessage().contains("lower -g/--grid"),
                   e.getMessage());
    }

    // ------------------------------------------------------------------ the clip oracle (F8)

    /**
     * Sutherland-Hodgman: the triangle clipped by the six planes of the box [lo, hi]^3 (each corner given). The
     * polygon that is left has vertices when the closed triangle and the closed box meet. Shares nothing with the
     * separating-axis test.
     */
    private static boolean clipsToSomething(double[] tri, double x0, double y0, double z0, double x1, double y1,
                                            double z1) {
        List<double[]> poly = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            poly.add(new double[] {tri[3 * i], tri[3 * i + 1], tri[3 * i + 2]});
        }
        double[] lo = {x0, y0, z0}, hi = {x1, y1, z1};
        for (int axis = 0; axis < 3 && !poly.isEmpty(); axis++) {
            for (int side = 0; side < 2 && !poly.isEmpty(); side++) {
                poly = clip(poly, axis, side == 0 ? lo[axis] : hi[axis], side == 0);
            }
        }
        return !poly.isEmpty();
    }

    /** Keep the part of the polygon with coordinate {@code axis} at or above {@code bound} (or at or below it). */
    private static List<double[]> clip(List<double[]> poly, int axis, double bound, boolean keepAbove) {
        var out = new ArrayList<double[]>();
        int n = poly.size();
        for (int i = 0; i < n; i++) {
            var a = poly.get(i);
            var b = poly.get((i + 1) % n);
            boolean aIn = keepAbove ? a[axis] >= bound : a[axis] <= bound;
            boolean bIn = keepAbove ? b[axis] >= bound : b[axis] <= bound;
            if (aIn) {
                out.add(a);
            }
            if (aIn != bIn) {
                double u = (bound - a[axis]) / (b[axis] - a[axis]);
                out.add(new double[] {a[0] + u * (b[0] - a[0]), a[1] + u * (b[1] - a[1]), a[2] + u * (b[2] - a[2])});
            }
        }
        return out;
    }

    private static double[] randomTriangle(Random rnd, int grid, int kind) {
        var p = new double[9];
        for (int i = 0; i < 9; i++) {
            p[i] = rnd.nextDouble() * grid;
        }
        switch (kind) {
            case 1 -> { // sliver: the third vertex almost on the first edge
                double u = rnd.nextDouble();
                for (int a = 0; a < 3; a++) {
                    p[6 + a] = p[a] + u * (p[3 + a] - p[a]) + (rnd.nextDouble() - 0.5) * 0.01;
                }
            }
            case 2 -> { // lies in a plane z = integer
                double z = 1 + rnd.nextInt(grid - 1);
                p[2] = z;
                p[5] = z;
                p[8] = z;
            }
            case 3 -> { // vertices on the lattice, edges along box edges and diagonals
                for (int i = 0; i < 9; i++) {
                    p[i] = rnd.nextInt(grid + 1);
                }
            }
            default -> { }
        }
        return p;
    }

    private static boolean hasArea(double[] p) {
        double e1x = p[3] - p[0], e1y = p[4] - p[1], e1z = p[5] - p[2];
        double e2x = p[6] - p[0], e2y = p[7] - p[1], e2z = p[8] - p[2];
        double nx = e1y * e2z - e1z * e2y, ny = e1z * e2x - e1x * e2z, nz = e1x * e2y - e1y * e2x;
        return Math.sqrt(nx * nx + ny * ny + nz * nz) > 1e-3;
    }

    /**
     * Seeded random triangles on a 12 grid, including slivers, triangles in a lattice plane and triangles on the
     * lattice, against every voxel of the grid, in both directions: a voxel whose box shrunk by 1e-4 holds a piece of
     * the triangle must be set (nothing missing), and a voxel set must hold a piece of the triangle in its box grown
     * by 1e-4 (nothing extra beyond that epsilon).
     */
    @Test
    void theVoxelsAgreeWithAClipOfTheTriangleAgainstEveryBoxInBothDirections() throws Exception {
        final int grid = 12;
        final double eps = 1e-4;
        var rnd = new Random(0x5c1a9L);
        int triangles = 0, missing = 0, extra = 0, setVoxels = 0, clipped = 0;
        for (int n = 0; triangles < 400; n++) {
            var p = randomTriangle(rnd, grid, n % 4);
            if (!hasArea(p)) {
                continue;
            }
            triangles++;
            var set = new TriangleVoxelizer.LongSet(FILE, "-g/--grid");
            TriangleVoxelizer.triangle(p, grid, set);
            var got = new HashSet<Long>();
            for (long k : set.sortedKeys()) {
                got.add(k);
            }
            for (int x = 0; x < grid; x++) {
                for (int y = 0; y < grid; y++) {
                    for (int z = 0; z < grid; z++) {
                        long key = ((long) x << 24) | ((long) y << 12) | z;
                        boolean inside = clipsToSomething(p, x + eps, y + eps, z + eps, x + 1 - eps, y + 1 - eps,
                                                          z + 1 - eps);
                        boolean near = clipsToSomething(p, x - eps, y - eps, z - eps, x + 1 + eps, y + 1 + eps,
                                                        z + 1 + eps);
                        boolean isSet = got.contains(key);
                        setVoxels += isSet ? 1 : 0;
                        clipped += inside ? 1 : 0;
                        if (inside && !isSet) {
                            missing++;
                        }
                        if (isSet && !near) {
                            extra++;
                        }
                    }
                }
            }
        }
        System.out.printf("VOXELIZER clip oracle: %d triangles, %d voxel boxes met by a triangle, %d set, %d missing, "
                          + "%d extra%n", triangles, clipped, setVoxels, missing, extra);
        assertEquals(0, missing, "voxels whose shrunk box meets the triangle and that are not set");
        assertEquals(0, extra, "voxels set whose grown box does not meet the triangle");
        assertTrue(clipped > 5000, "the oracle sees enough overlaps to mean something: " + clipped);
    }

    /** The oracle sees a defect: with the voxelizer's box grown by a voxel it reports extras. */
    @Test
    void theClipOracleSeesAVoxelizerThatSetsTooMuch() throws Exception {
        final int grid = 12;
        var rnd = new Random(11);
        int extra = 0;
        for (int n = 0; n < 40; n++) {
            var p = randomTriangle(rnd, grid, 0);
            var set = new TriangleVoxelizer.LongSet(FILE, "-g/--grid");
            // the same triangle shifted by 0.6 of a voxel along x: a different set
            var shifted = p.clone();
            for (int i = 0; i < 3; i++) {
                shifted[3 * i] += 0.6;
            }
            TriangleVoxelizer.triangle(shifted, grid + 1, set);
            for (long k : set.sortedKeys()) {
                int x = (int) (k >> 24), y = (int) ((k >> 12) & 0xFFF), z = (int) (k & 0xFFF);
                if (!clipsToSomething(p, x - 1e-4, y - 1e-4, z - 1e-4, x + 1 + 1e-4, y + 1 + 1e-4, z + 1 + 1e-4)) {
                    extra++;
                }
            }
        }
        assertTrue(extra > 20, "a shifted triangle's voxels are seen as extra: " + extra);
    }

    @Test
    void theGridMustBeInRange() {
        var mesh = ModelFixtures.cube(1f);
        assertThrows(IllegalArgumentException.class, () -> TriangleVoxelizer.voxelize(mesh, 0, FILE));
        assertThrows(IllegalArgumentException.class, () -> TriangleVoxelizer.voxelize(mesh, 4097, FILE));
    }
}
