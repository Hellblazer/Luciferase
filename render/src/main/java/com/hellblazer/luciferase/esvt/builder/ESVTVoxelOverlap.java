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

/**
 * Whether a tetrahedron and an axis-aligned box share interior (Luciferase-r8jrw).
 *
 * <p>The test is the separating-axis test, which is exact for two convex polyhedra: they are apart when some axis
 * separates their projections, and the axes to try are the face normals of both and the cross products of an edge of
 * one with an edge of the other. For a box and a tetrahedron that is the 3 box axes, the 4 tetrahedron face
 * normals and the 6 x 3 cross products of a tetrahedron edge with a box axis: 25 axes. It runs in double precision.
 *
 * <p><b>Touching is not overlap.</b> Two shapes that meet only in a face, an edge or a point do not overlap; a gap
 * or an overlap narrower than {@link #TOLERANCE} (in the units of the coordinates passed in) counts as touching. The
 * builder works in Tetree units, where the unit cube is 2^21 wide, so the tolerance is about 5e-13 of the cube.
 *
 * @author hal.hildebrand
 */
public final class ESVTVoxelOverlap {

    /** An overlap or a gap narrower than this, along any of the axes, is touching. */
    public static final double TOLERANCE = 1e-6;

    private ESVTVoxelOverlap() {
    }

    /**
     * True when the interiors of the tetrahedron and the box meet.
     *
     * @param tet four vertices as {@code double[12]} (v0.xyz ... v3.xyz)
     * @param box box bounds as {@code double[6]}: lo.xyz then hi.xyz
     */
    public static boolean overlaps(double[] tet, double[] box) {
        return overlaps(tet, box[0], box[1], box[2], box[3], box[4], box[5]);
    }

    /** As {@link #overlaps(double[], double[])}, with the box bounds as arguments. */
    public static boolean overlaps(double[] t, double x0, double y0, double z0, double x1, double y1, double z1) {
        // The three box axes: the tetrahedron's bounds against the box
        double tx0 = Math.min(Math.min(t[0], t[3]), Math.min(t[6], t[9]));
        double tx1 = Math.max(Math.max(t[0], t[3]), Math.max(t[6], t[9]));
        if (tx1 <= x0 + TOLERANCE || tx0 >= x1 - TOLERANCE) {
            return false;
        }
        double ty0 = Math.min(Math.min(t[1], t[4]), Math.min(t[7], t[10]));
        double ty1 = Math.max(Math.max(t[1], t[4]), Math.max(t[7], t[10]));
        if (ty1 <= y0 + TOLERANCE || ty0 >= y1 - TOLERANCE) {
            return false;
        }
        double tz0 = Math.min(Math.min(t[2], t[5]), Math.min(t[8], t[11]));
        double tz1 = Math.max(Math.max(t[2], t[5]), Math.max(t[8], t[11]));
        if (tz1 <= z0 + TOLERANCE || tz0 >= z1 - TOLERANCE) {
            return false;
        }
        double cx = 0.5 * (x0 + x1), cy = 0.5 * (y0 + y1), cz = 0.5 * (z0 + z1);
        double hx = 0.5 * (x1 - x0), hy = 0.5 * (y1 - y0), hz = 0.5 * (z1 - z0);

        // The four face normals: the face opposite vertex i, from the other three
        for (int i = 0; i < 4; i++) {
            int a = (i + 1) & 3, b = (i + 2) & 3, c = (i + 3) & 3;
            double ux = t[3 * b] - t[3 * a], uy = t[3 * b + 1] - t[3 * a + 1], uz = t[3 * b + 2] - t[3 * a + 2];
            double vx = t[3 * c] - t[3 * a], vy = t[3 * c + 1] - t[3 * a + 1], vz = t[3 * c + 2] - t[3 * a + 2];
            if (separated(t, uy * vz - uz * vy, uz * vx - ux * vz, ux * vy - uy * vx, cx, cy, cz, hx, hy, hz)) {
                return false;
            }
        }
        // The six edges crossed with the three box axes
        for (int i = 0; i < 4; i++) {
            for (int j = i + 1; j < 4; j++) {
                double ex = t[3 * j] - t[3 * i], ey = t[3 * j + 1] - t[3 * i + 1], ez = t[3 * j + 2] - t[3 * i + 2];
                // e x (1,0,0), e x (0,1,0), e x (0,0,1)
                if (separated(t, 0, ez, -ey, cx, cy, cz, hx, hy, hz)
                    || separated(t, -ez, 0, ex, cx, cy, cz, hx, hy, hz)
                    || separated(t, ey, -ex, 0, cx, cy, cz, hx, hy, hz)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** True when the axis {@code (ax, ay, az)} (any length, not zero-length) separates the tetrahedron and the box. */
    private static boolean separated(double[] t, double ax, double ay, double az, double cx, double cy, double cz,
                                     double hx, double hy, double hz) {
        double length = Math.sqrt(ax * ax + ay * ay + az * az);
        if (length < 1e-12) {
            return false; // a degenerate axis (parallel edge and box axis) separates nothing
        }
        ax /= length;
        ay /= length;
        az /= length;
        double p0 = t[0] * ax + t[1] * ay + t[2] * az;
        double p1 = t[3] * ax + t[4] * ay + t[5] * az;
        double p2 = t[6] * ax + t[7] * ay + t[8] * az;
        double p3 = t[9] * ax + t[10] * ay + t[11] * az;
        double lo = Math.min(Math.min(p0, p1), Math.min(p2, p3));
        double hi = Math.max(Math.max(p0, p1), Math.max(p2, p3));
        double centre = cx * ax + cy * ay + cz * az;
        double radius = hx * Math.abs(ax) + hy * Math.abs(ay) + hz * Math.abs(az);
        return centre - radius >= hi - TOLERANCE || centre + radius <= lo + TOLERANCE;
    }
}
