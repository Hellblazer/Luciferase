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
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * TreeBounds implementation for tetrahedral regions.
 * <p>
 * A region is one of the six Kuhn tetrahedra of an axis-aligned box ({@link #ofBox}), or a Bey child of such a region
 * ({@link #subdivide}). The six tetrahedra of the unit cube map affinely onto any box, and midpoint subdivision survives
 * the map, so no box needs to be a cell of the tetrahedral grid. On a grid cell they are that cell's {@code Tet}s.
 * <p>
 * The vertices run from the box's low corner to its high one: {@code v0 <= v1 <= v2 <= v3} in every coordinate.
 * <p>
 * Containment is exact and partitions the box: each point of the closed box is held by exactly one of its six
 * tetrahedra, and each point of a tetrahedron by exactly one of its eight children. A point on a shared face is decided
 * as if it were moved an infinitesimal step, the same step everywhere: towards increasing coordinates, except on a
 * coordinate where it is on the box's high face, and by far more in x than in y, and in y than in z.
 *
 * CRITICAL: containsPoint() is exact tetrahedral geometry. The box of {@link #toAABB()} is only for broad-phase tests.
 *
 * @param v0     the first vertex, the low corner
 * @param v1     the second vertex
 * @param v2     the third vertex
 * @param v3     the fourth vertex, the high corner
 * @param domain the box this region was cut from
 * @author hal.hildebrand
 */
public record TetrahedralBounds(Point3d v0, Point3d v1, Point3d v2, Point3d v3, EntityBounds domain)
implements TreeBounds {

    /** For type k, the axis of the step v0 to v1 and of the step v1 to v2; the last step is the third axis. */
    private static final int[][] STEPS = { { 0, 2 }, { 0, 1 }, { 1, 0 }, { 1, 2 }, { 2, 1 }, { 2, 0 } };

    /** Bey's eight children, each as four of the parent's vertices and edge midpoints: ij is the midpoint of i and j. */
    private static final int[][][] CHILDREN = { { { 0, 0 }, { 0, 1 }, { 0, 2 }, { 0, 3 } },
                                                { { 0, 1 }, { 1, 1 }, { 1, 2 }, { 1, 3 } },
                                                { { 0, 2 }, { 1, 2 }, { 2, 2 }, { 2, 3 } },
                                                { { 0, 3 }, { 1, 3 }, { 2, 3 }, { 3, 3 } },
                                                { { 0, 1 }, { 0, 2 }, { 0, 3 }, { 1, 3 } },
                                                { { 0, 1 }, { 0, 2 }, { 1, 2 }, { 1, 3 } },
                                                { { 0, 2 }, { 0, 3 }, { 1, 3 }, { 2, 3 } },
                                                { { 0, 2 }, { 1, 2 }, { 1, 3 }, { 2, 3 } } };

    /** Lexicographic order, which is the order of the vertices of a Kuhn tetrahedron in every coordinate. */
    private static final Comparator<Point3d> CHAIN = Comparator.<Point3d>comparingDouble(p -> p.x)
                                                               .thenComparingDouble(p -> p.y)
                                                               .thenComparingDouble(p -> p.z);

    /** Relative error bound of the determinant in double arithmetic, with room to spare. */
    private static final double FILTER = 1e-14;

    public TetrahedralBounds {
        v0 = new Point3d(Objects.requireNonNull(v0));
        v1 = new Point3d(Objects.requireNonNull(v1));
        v2 = new Point3d(Objects.requireNonNull(v2));
        v3 = new Point3d(Objects.requireNonNull(v3));
        Objects.requireNonNull(domain);
    }

    /**
     * The six tetrahedra that tile a box, in the order of the tetrahedron types 0 to 5.
     */
    public static List<TetrahedralBounds> ofBox(EntityBounds box) {
        var low = new double[] { box.getMinX(), box.getMinY(), box.getMinZ() };
        var high = new double[] { box.getMaxX(), box.getMaxY(), box.getMaxZ() };
        var six = new ArrayList<TetrahedralBounds>(6);
        for (var steps : STEPS) {
            var at = low.clone();
            var first = new Point3d(at);
            at[steps[0]] = high[steps[0]];
            var second = new Point3d(at);
            at[steps[1]] = high[steps[1]];
            six.add(new TetrahedralBounds(first, second, new Point3d(at), new Point3d(high), box));
        }
        return six;
    }

    /**
     * The eight tetrahedra that tile this one, by Bey's midpoint subdivision.
     */
    public List<TetrahedralBounds> subdivide() {
        var v = vertices();
        var eight = new ArrayList<TetrahedralBounds>(8);
        for (var child : CHILDREN) {
            var corners = new Point3d[4];
            for (int i = 0; i < 4; i++) {
                var from = v[child[i][0]];
                var to = v[child[i][1]];
                corners[i] = new Point3d((from.x + to.x) * 0.5, (from.y + to.y) * 0.5, (from.z + to.z) * 0.5);
            }
            Arrays.sort(corners, CHAIN);
            eight.add(new TetrahedralBounds(corners[0], corners[1], corners[2], corners[3], domain));
        }
        return eight;
    }

    @Override
    public Point3d v0() {
        return new Point3d(v0);
    }

    @Override
    public Point3d v1() {
        return new Point3d(v1);
    }

    @Override
    public Point3d v2() {
        return new Point3d(v2);
    }

    @Override
    public Point3d v3() {
        return new Point3d(v3);
    }

    /** @return the four vertices, copied */
    public Point3d[] vertices() {
        return new Point3d[] { v0(), v1(), v2(), v3() };
    }

    @Override
    public boolean containsPoint(float x, float y, float z) {
        var p = new double[] { x, y, z };
        // the step off a face goes up, except from the box's high face, where up would leave the box
        var step = new int[] { x >= domain.getMaxX() ? -1 : 1, y >= domain.getMaxY() ? -1 : 1,
                               z >= domain.getMaxZ() ? -1 : 1 };
        var v = new double[][] { { v0.x, v0.y, v0.z }, { v1.x, v1.y, v1.z }, { v2.x, v2.y, v2.z },
                                 { v3.x, v3.y, v3.z } };
        for (int opposite = 0; opposite < 4; opposite++) {
            var a = v[(opposite + 1) & 3];
            var b = v[(opposite + 2) & 3];
            var c = v[(opposite + 3) & 3];
            var inside = side(a, b, c, v[opposite]);
            if (inside == 0) {
                return false; // flat: holds nothing
            }
            var side = side(a, b, c, p);
            if (side == 0) {
                side = sideOfStep(a, b, c, step);
            }
            if (side != inside) {
                return false;
            }
        }
        return true;
    }

    /** The sign of det(b - a, c - a, p - a), exact. */
    private static int side(double[] a, double[] b, double[] c, double[] p) {
        double ux = b[0] - a[0], uy = b[1] - a[1], uz = b[2] - a[2];
        double vx = c[0] - a[0], vy = c[1] - a[1], vz = c[2] - a[2];
        double wx = p[0] - a[0], wy = p[1] - a[1], wz = p[2] - a[2];
        var det = wx * (uy * vz - uz * vy) + wy * (uz * vx - ux * vz) + wz * (ux * vy - uy * vx);
        var magnitude = Math.abs(wx) * (Math.abs(uy * vz) + Math.abs(uz * vy))
                        + Math.abs(wy) * (Math.abs(uz * vx) + Math.abs(ux * vz))
                        + Math.abs(wz) * (Math.abs(ux * vy) + Math.abs(uy * vx));
        if (Math.abs(det) > FILTER * magnitude) {
            return det > 0 ? 1 : -1;
        }
        var exact = BigDecimal.ZERO;
        for (int axis = 0; axis < 3; axis++) {
            exact = exact.add(exact(p[axis]).subtract(exact(a[axis])).multiply(normal(a, b, c, axis)));
        }
        return exact.signum();
    }

    /** The side a point on the plane of a, b and c moves to under the step: the first axis the plane is not along. */
    private static int sideOfStep(double[] a, double[] b, double[] c, int[] step) {
        for (int axis = 0; axis < 3; axis++) {
            var sign = normal(a, b, c, axis).signum();
            if (sign != 0) {
                return sign * step[axis];
            }
        }
        return 0;
    }

    /** One component of (b - a) x (c - a), exact. */
    private static BigDecimal normal(double[] a, double[] b, double[] c, int axis) {
        int j = (axis + 1) % 3, k = (axis + 2) % 3;
        var uj = exact(b[j]).subtract(exact(a[j]));
        var uk = exact(b[k]).subtract(exact(a[k]));
        var vj = exact(c[j]).subtract(exact(a[j]));
        var vk = exact(c[k]).subtract(exact(a[k]));
        return uj.multiply(vk).subtract(uk.multiply(vj));
    }

    private static BigDecimal exact(double value) {
        return new BigDecimal(value);
    }

    @Override
    public EntityBounds toAABB() {
        // Used ONLY for ghost layer compatibility and broad-phase culling. v0 is the low corner and v3 the high one;
        // each is rounded outwards if a float cannot hold it
        return new EntityBounds(new Point3f(down(v0.x), down(v0.y), down(v0.z)),
                                new Point3f(up(v3.x), up(v3.y), up(v3.z)));
    }

    private static float down(double value) {
        var f = (float) value;
        return f > value ? Math.nextDown(f) : f;
    }

    private static float up(double value) {
        var f = (float) value;
        return f < value ? Math.nextUp(f) : f;
    }

    @Override
    public float volume() {
        // Volume of a tetrahedron: |det(v1-v0, v2-v0, v3-v0)| / 6
        double ux = v1.x - v0.x, uy = v1.y - v0.y, uz = v1.z - v0.z;
        double vx = v2.x - v0.x, vy = v2.y - v0.y, vz = v2.z - v0.z;
        double wx = v3.x - v0.x, wy = v3.y - v0.y, wz = v3.z - v0.z;
        var det = ux * (vy * wz - vz * wy) - uy * (vx * wz - vz * wx) + uz * (vx * wy - vy * wx);
        return (float) (Math.abs(det) / 6.0);
    }

    /**
     * Compute the centroid of this tetrahedron.
     * Formula: (v0 + v1 + v2 + v3) / 4
     *
     * CRITICAL: This is NOT the same as the box center.
     * Tetrahedral centroid is the average of the 4 vertices.
     *
     * @return the centroid point
     */
    public Point3f centroid() {
        return new Point3f((float) ((v0.x + v1.x + v2.x + v3.x) / 4), (float) ((v0.y + v1.y + v2.y + v3.y) / 4),
                           (float) ((v0.z + v1.z + v2.z + v3.z) / 4));
    }
}
