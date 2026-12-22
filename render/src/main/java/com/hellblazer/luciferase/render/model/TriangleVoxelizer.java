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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;

import com.hellblazer.luciferase.geometry.Point3i;

/**
 * Surface voxelizer: every voxel a triangle touches is set. The inside of a closed mesh is not filled.
 *
 * <p><b>Mapping.</b> The mesh's bounding box is moved to the origin and scaled by one factor,
 * {@code grid / longest side}, so the longest side spans {@code [0, grid]} and the aspect ratio is kept. Voxel
 * {@code (i, j, k)} is the box {@code [i, i+1) x [j, j+1) x [k, k+1)} of that space. Voxels that would lie at index
 * {@code grid} (a triangle exactly on the far face) are clamped into the grid.
 *
 * <p><b>Test.</b> A voxel is set when the closed triangle overlaps the closed voxel box, decided by the separating
 * axis test of Tomas Akenine-Moller, "Fast 3D Triangle-Box Overlap Testing", journal of graphics tools 6(1):29-33,
 * 2001: the triangle and the box overlap unless one of 13 axes separates them (the three box face normals, the
 * triangle normal, and the nine cross products of a box axis with a triangle edge). It is evaluated here directly from
 * its definition, in double precision, with the box grown by {@value #TOLERANCE} of a voxel on each side, so a
 * triangle that only touches a box face still sets that voxel: the result is conservative for surfaces. A triangle
 * lying on the plane between two voxels sets both.
 *
 * <p><b>Search.</b> For each triangle the cells of its projection along the normal's dominant axis are visited, row by
 * row, each row only over the interval its edges cover, and per cell the (at most four) voxels the triangle's plane
 * passes through, so a triangle costs the cells its projection touches and not its bounding box. The cells visited,
 * over all triangles, are counted against {@link ModelLimits#MAX_VOXELIZER_CELLS}: a mesh of many large or repeated
 * triangles is refused with the grid option's name instead of running for hours. A triangle of zero area has no normal; its longest edge is sampled every quarter voxel and the
 * voxel of each sample is set, which is not conservative for such a triangle (it is a segment).
 *
 * <p><b>Order and cap.</b> The result is sorted by (x, y, z), so it does not depend on the order of the triangles
 * and is the same on every run. More than {@link ModelLimits#MAX_VOXELS} voxels is a {@link ModelFormatException}
 * that says to lower the grid.
 *
 * @author hal.hildebrand
 */
public final class TriangleVoxelizer {

    /** Voxel fraction by which the box is grown in the overlap test. */
    public static final double TOLERANCE = 1e-6;

    private TriangleVoxelizer() {
    }

    /**
     * @param mesh the mesh, at least one triangle
     * @param grid voxels along the longest side, from 1 to 4096
     * @param file the file the mesh came from, for the message when the cap is hit
     */
    public static VoxelModel voxelize(SurfaceMesh mesh, int grid, Path file) throws ModelFormatException {
        return voxelize(mesh, grid, file, "the grid size");
    }

    /**
     * @param mesh       the mesh, at least one triangle
     * @param grid       voxels along the longest side, from 1 to 4096
     * @param file       the file the mesh came from, for the messages when a limit is hit
     * @param gridOption how the caller's command line names the grid size (for example {@code -g/--grid}); the
     *                   messages that tell the user to lower it use it
     */
    public static VoxelModel voxelize(SurfaceMesh mesh, int grid, Path file, String gridOption)
    throws ModelFormatException {
        if (grid < 1 || grid > ModelLimits.MAX_BINVOX_DIM) {
            throw new IllegalArgumentException("grid must be 1 to " + ModelLimits.MAX_BINVOX_DIM + ", got " + grid);
        }
        if (mesh.triangleCount() == 0) {
            return new VoxelModel(java.util.List.of(), 0, 0, 0);
        }
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        for (int v = 0; v < mesh.vertexCount(); v++) {
            minX = Math.min(minX, mesh.x(v));
            minY = Math.min(minY, mesh.y(v));
            minZ = Math.min(minZ, mesh.z(v));
            maxX = Math.max(maxX, mesh.x(v));
            maxY = Math.max(maxY, mesh.y(v));
            maxZ = Math.max(maxZ, mesh.z(v));
        }
        double side = Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ));
        double scale = side > 0 ? grid / side : 1.0;

        var set = new LongSet(file, gridOption);
        var p = new double[9];
        for (int t = 0; t < mesh.triangleCount(); t++) {
            for (int c = 0; c < 3; c++) {
                int v = mesh.index(t, c);
                p[3 * c] = (mesh.x(v) - minX) * scale;
                p[3 * c + 1] = (mesh.y(v) - minY) * scale;
                p[3 * c + 2] = (mesh.z(v) - minZ) * scale;
            }
            triangle(p, grid, set);
        }

        var keys = set.sortedKeys();
        var voxels = new ArrayList<Point3i>(keys.length);
        for (long k : keys) {
            int x = (int) (k >> 24), y = (int) ((k >> 12) & 0xFFF), z = (int) (k & 0xFFF);
            voxels.add(new Point3i(x, y, z));
        }
        // Normalise to the occupied box, as the voxel formats do.
        return VoxelModel.normalized(voxels);
    }

    /**
     * The mesh's triangles in the frame {@link #voxelize} voxelises in: nine floats per triangle, vertex coordinates
     * in voxels from the mesh's bounding-box minimum on every axis, the longest side spanning {@code grid}. Voxel
     * {@code i} of the returned model spans {@code [i, i + 1]} in these coordinates, because the model's occupied
     * box starts at 0 on every axis (a vertex of the bounding box's minimum lies in voxel 0).
     */
    public static float[] gridTriangles(SurfaceMesh mesh, int grid) {
        if (mesh.triangleCount() == 0) {
            return new float[0];
        }
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        for (int v = 0; v < mesh.vertexCount(); v++) {
            minX = Math.min(minX, mesh.x(v));
            minY = Math.min(minY, mesh.y(v));
            minZ = Math.min(minZ, mesh.z(v));
            maxX = Math.max(maxX, mesh.x(v));
            maxY = Math.max(maxY, mesh.y(v));
            maxZ = Math.max(maxZ, mesh.z(v));
        }
        double side = Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ));
        double scale = side > 0 ? grid / side : 1.0;
        var out = new float[9 * mesh.triangleCount()];
        for (int t = 0; t < mesh.triangleCount(); t++) {
            for (int c = 0; c < 3; c++) {
                int v = mesh.index(t, c);
                out[9 * t + 3 * c] = (float) ((mesh.x(v) - minX) * scale);
                out[9 * t + 3 * c + 1] = (float) ((mesh.y(v) - minY) * scale);
                out[9 * t + 3 * c + 2] = (float) ((mesh.z(v) - minZ) * scale);
            }
        }
        return out;
    }

    /** Set every voxel of the grid that the triangle {@code p} (nine coordinates, in grid space) touches. */
    static void triangle(double[] p, int grid, LongSet set) throws ModelFormatException {
        double e1x = p[3] - p[0], e1y = p[4] - p[1], e1z = p[5] - p[2];
        double e2x = p[6] - p[0], e2y = p[7] - p[1], e2z = p[8] - p[2];
        double nx = e1y * e2z - e1z * e2y, ny = e1z * e2x - e1x * e2z, nz = e1x * e2y - e1y * e2x;
        double ax = Math.abs(nx), ay = Math.abs(ny), az = Math.abs(nz);
        double longest = Math.max(Math.sqrt(e1x * e1x + e1y * e1y + e1z * e1z), Math.sqrt(e2x * e2x + e2y * e2y + e2z * e2z));
        if (Math.max(ax, Math.max(ay, az)) <= 1e-12 * Math.max(1.0, longest * longest)) {
            segment(p, grid, set);
            return;
        }
        int a = ax >= ay && ax >= az ? 0 : ay >= az ? 1 : 2; // dominant axis of the normal
        int b = (a + 1) % 3, c = (a + 2) % 3;
        double[] n = {nx, ny, nz};
        double d = nx * p[0] + ny * p[1] + nz * p[2];

        double minB = Math.min(p[b], Math.min(p[3 + b], p[6 + b])), maxB = Math.max(p[b], Math.max(p[3 + b], p[6 + b]));
        int b0 = clamp((int) Math.floor(minB - TOLERANCE), grid), b1 = clamp((int) Math.floor(maxB + TOLERANCE), grid);
        var cell = new int[3];
        var range = new double[2];
        for (int ib = b0; ib <= b1; ib++) {
            // The c-interval of the triangle's projection inside the row's slab [ib, ib + 1], from the edges
            if (!rowInterval(p, b, c, ib - TOLERANCE, ib + 1 + TOLERANCE, range)) {
                continue;
            }
            int c0 = clamp((int) Math.floor(range[0] - TOLERANCE), grid);
            int c1 = clamp((int) Math.floor(range[1] + TOLERANCE), grid);
            set.charge(c1 - c0 + 1L);
            for (int ic = c0; ic <= c1; ic++) {
                // the plane's a-coordinate at the four corners of the cell bounds it over the cell
                double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
                for (int k = 0; k < 4; k++) {
                    double pb = ib + (k & 1), pc = ic + (k >> 1);
                    double pa = (d - n[b] * pb - n[c] * pc) / n[a];
                    lo = Math.min(lo, pa);
                    hi = Math.max(hi, pa);
                }
                int a0 = clamp((int) Math.floor(lo - TOLERANCE), grid), a1 = clamp((int) Math.floor(hi + TOLERANCE), grid);
                for (int ia = a0; ia <= a1; ia++) {
                    cell[a] = ia;
                    cell[b] = ib;
                    cell[c] = ic;
                    if (overlaps(p, cell[0], cell[1], cell[2])) {
                        set.add(key(cell[0], cell[1], cell[2]));
                    }
                }
            }
        }
    }

    /**
     * The extent along {@code c} of the triangle's projection on the (b, c) plane within the slab
     * {@code lo <= b <= hi}: the triangle clipped to the slab is convex, and its extremes in c are at the ends of its
     * clipped edges. False when the triangle does not reach the slab.
     */
    private static boolean rowInterval(double[] p, int b, int c, double lo, double hi, double[] out) {
        double cMin = Double.MAX_VALUE, cMax = -Double.MAX_VALUE;
        boolean any = false;
        for (int e = 0; e < 3; e++) {
            int i = 3 * e, j = 3 * ((e + 1) % 3);
            double b0 = p[i + b], b1 = p[j + b], c0 = p[i + c], c1 = p[j + c];
            double t0 = 0, t1 = 1;
            if (b0 == b1) {
                if (b0 < lo || b0 > hi) {
                    continue;
                }
            } else {
                double ta = (lo - b0) / (b1 - b0), tb = (hi - b0) / (b1 - b0);
                t0 = Math.max(0, Math.min(ta, tb));
                t1 = Math.min(1, Math.max(ta, tb));
                if (t0 > t1) {
                    continue;
                }
            }
            any = true;
            double ca = c0 + t0 * (c1 - c0), cb = c0 + t1 * (c1 - c0);
            cMin = Math.min(cMin, Math.min(ca, cb));
            cMax = Math.max(cMax, Math.max(ca, cb));
        }
        out[0] = cMin;
        out[1] = cMax;
        return any;
    }

    private static void segment(double[] p, int grid, LongSet set) throws ModelFormatException {
        int best = 0;
        double bestLen = -1;
        for (int e = 0; e < 3; e++) {
            int i = 3 * e, j = 3 * ((e + 1) % 3);
            double dx = p[j] - p[i], dy = p[j + 1] - p[i + 1], dz = p[j + 2] - p[i + 2];
            double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len > bestLen) {
                bestLen = len;
                best = e;
            }
        }
        int i = 3 * best, j = 3 * ((best + 1) % 3);
        int steps = (int) Math.min(1 << 20, Math.ceil(bestLen * 4)) + 1;
        set.charge(steps + 1L);
        for (int s = 0; s <= steps; s++) {
            double f = (double) s / steps;
            int x = clamp((int) Math.floor(p[i] + f * (p[j] - p[i])), grid);
            int y = clamp((int) Math.floor(p[i + 1] + f * (p[j + 1] - p[i + 1])), grid);
            int z = clamp((int) Math.floor(p[i + 2] + f * (p[j + 2] - p[i + 2])), grid);
            set.add(key(x, y, z));
        }
    }

    private static int clamp(int v, int grid) {
        return Math.max(0, Math.min(grid - 1, v));
    }

    private static long key(int x, int y, int z) {
        return ((long) x << 24) | ((long) y << 12) | z;
    }

    /**
     * The 13-axis separating axis test of the triangle {@code p} against the voxel box {@code [x,x+1] x [y,y+1] x
     * [z,z+1]} grown by {@link #TOLERANCE}. True when no axis separates them.
     */
    static boolean overlaps(double[] p, int x, int y, int z) {
        final double h = 0.5 + TOLERANCE;
        double cx = x + 0.5, cy = y + 0.5, cz = z + 0.5;
        double[] v = {p[0] - cx, p[1] - cy, p[2] - cz, p[3] - cx, p[4] - cy, p[5] - cz, p[6] - cx, p[7] - cy,
                      p[8] - cz};
        // 1) the three box face normals: the triangle's extent along each axis against the box
        for (int axis = 0; axis < 3; axis++) {
            double lo = Math.min(v[axis], Math.min(v[3 + axis], v[6 + axis]));
            double hi = Math.max(v[axis], Math.max(v[3 + axis], v[6 + axis]));
            if (lo > h || hi < -h) {
                return false;
            }
        }
        double[] e = {v[3] - v[0], v[4] - v[1], v[5] - v[2], v[6] - v[3], v[7] - v[4], v[8] - v[5], v[0] - v[6],
                      v[1] - v[7], v[2] - v[8]};
        // 2) the triangle normal
        double nx = e[1] * e[5] - e[2] * e[4], ny = e[2] * e[3] - e[0] * e[5], nz = e[0] * e[4] - e[1] * e[3];
        double dist = nx * v[0] + ny * v[1] + nz * v[2];
        if (Math.abs(dist) > h * (Math.abs(nx) + Math.abs(ny) + Math.abs(nz))) {
            return false;
        }
        // 3) the nine cross products of a box axis with a triangle edge
        for (int edge = 0; edge < 3; edge++) {
            double fx = e[3 * edge], fy = e[3 * edge + 1], fz = e[3 * edge + 2];
            for (int axis = 0; axis < 3; axis++) {
                // box axis u_axis x f
                double ax, ay, az;
                if (axis == 0) {
                    ax = 0;
                    ay = -fz;
                    az = fy;
                } else if (axis == 1) {
                    ax = fz;
                    ay = 0;
                    az = -fx;
                } else {
                    ax = -fy;
                    ay = fx;
                    az = 0;
                }
                double p0 = ax * v[0] + ay * v[1] + az * v[2];
                double p1 = ax * v[3] + ay * v[4] + az * v[5];
                double p2 = ax * v[6] + ay * v[7] + az * v[8];
                double r = h * (Math.abs(ax) + Math.abs(ay) + Math.abs(az));
                if (Math.min(p0, Math.min(p1, p2)) > r || Math.max(p0, Math.max(p1, p2)) < -r) {
                    return false;
                }
            }
        }
        return true;
    }

    /** An open-addressing set of non-negative longs with the voxel cap. */
    static final class LongSet {
        private final Path   file;
        private final String gridOption;
        private long[] table = new long[1 << 12];
        private int    size;
        private long   cells;

        LongSet(Path file, String gridOption) {
            this.file = file;
            this.gridOption = gridOption;
            Arrays.fill(table, -1L);
        }

        /** Count {@code n} grid cells visited by the scan against {@link ModelLimits#MAX_VOXELIZER_CELLS}. */
        void charge(long n) throws ModelFormatException {
            cells += n;
            if (cells > ModelLimits.MAX_VOXELIZER_CELLS) {
                throw new ModelFormatException(file, -1, "too much work: the triangles cover more than "
                                                         + ModelLimits.MAX_VOXELIZER_CELLS + " cells of the grid ("
                                                         + "many large or repeated triangles); lower " + gridOption);
            }
        }

        void add(long k) throws ModelFormatException {
            int mask = table.length - 1;
            int i = (int) (mix(k) & mask);
            while (table[i] != -1L) {
                if (table[i] == k) {
                    return;
                }
                i = (i + 1) & mask;
            }
            if (size >= ModelLimits.MAX_VOXELS) {
                throw new ModelFormatException(file, -1, "too many voxels: more than " + ModelLimits.MAX_VOXELS
                                                         + " surface voxels at this grid size; lower " + gridOption);
            }
            table[i] = k;
            size++;
            if (size * 2 > table.length) {
                grow();
            }
        }

        private void grow() {
            var old = table;
            table = new long[old.length * 2];
            Arrays.fill(table, -1L);
            int mask = table.length - 1;
            for (long k : old) {
                if (k != -1L) {
                    int i = (int) (mix(k) & mask);
                    while (table[i] != -1L) {
                        i = (i + 1) & mask;
                    }
                    table[i] = k;
                }
            }
        }

        long[] sortedKeys() {
            var out = new long[size];
            int n = 0;
            for (long k : table) {
                if (k != -1L) {
                    out[n++] = k;
                }
            }
            Arrays.sort(out);
            return out;
        }

        private static long mix(long k) {
            k ^= k >>> 33;
            k *= 0xff51afd7ed558ccdL;
            k ^= k >>> 33;
            return k;
        }
    }
}
