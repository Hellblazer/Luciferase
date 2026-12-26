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
 * The vertices run from the low corner of a box to its high one, moving along one axis at each step:
 * {@code v0 <= v1 <= v2 <= v3} in every coordinate. A Bey child of such a tetrahedron is again one, of an octant of the
 * box, so a region is that sub-box, {@code [v0, v3]}, and the order of its three axes. A point is in it when it is in
 * the sub-box and its coordinates, each scaled by the sub-box's extent on that axis, are in that order.
 * <p>
 * Containment is exact and partitions the box: each point of the closed box is held by exactly one of its six
 * tetrahedra, and each point of a tetrahedron by exactly one of its eight children. A point on a shared face is decided
 * as if it were moved an infinitesimal step, the same step everywhere: towards increasing coordinates, except on a
 * coordinate where it is on the box's high face, and by far more in x than in y, and in y than in z.
 * <p>
 * {@link #containsPoint} decides in double arithmetic when the differences from the sub-box's low corner and the
 * extents are exact in double, and in exact decimal arithmetic when one is not. A difference is not exact when its two
 * ends lie more than 53 bits apart, as a coordinate of 1e-30 does in a box that starts at -1048576. One limit remains,
 * in {@link #subdivide}: a midpoint that needs more than 53 bits is rounded. That takes about 29 halvings of a box whose
 * corners are of like size, and one where they are very far apart. The tetrahedra of one level still partition the box,
 * but a point next to a face may then be held by a child of the tetrahedron across it.
 *
 * CRITICAL: containsPoint() is exact tetrahedral geometry. The box of {@link #toAABB()} is only for broad-phase tests.
 *
 * @param v0     the first vertex, the low corner
 * @param v1     the second vertex
 * @param v2     the third vertex
 * @param v3     the fourth vertex, the high corner
 * @param domain the box this region was cut from
 * @throws IllegalArgumentException if the vertices do not run from v0 to v3 along one axis at each step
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

    public TetrahedralBounds {
        v0 = new Point3d(Objects.requireNonNull(v0));
        v1 = new Point3d(Objects.requireNonNull(v1));
        v2 = new Point3d(Objects.requireNonNull(v2));
        v3 = new Point3d(Objects.requireNonNull(v3));
        Objects.requireNonNull(domain);
        var moved = moves(v0, v1);
        var second = moves(v1, v2);
        var third = moves(v2, v3);
        // a step of a flat region moves nothing
        if (moved < 0 || second < 0 || third < 0 || (moved & second) != 0 || ((moved | second) & third) != 0) {
            throw new IllegalArgumentException(
            "not the vertex chain of a Kuhn tetrahedron: " + v0 + " " + v1 + " " + v2 + " " + v3);
        }
    }

    /** The axis of the step from a to b as a bit, 0 if it moves none, -1 if it is no step up one axis. */
    private static int moves(Point3d a, Point3d b) {
        var x = a.x != b.x ? 1 : 0;
        var y = a.y != b.y ? 2 : 0;
        var z = a.z != b.z ? 4 : 0;
        var axes = x | y | z;
        return b.x >= a.x && b.y >= a.y && b.z >= a.z && Integer.bitCount(axes) <= 1 ? axes : -1;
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
        if (v0.x == v3.x || v0.y == v3.y || v0.z == v3.z) {
            return false; // flat: holds nothing
        }
        // the step off a face goes up, except from the box's high face, where up would leave the box
        var upX = x < domain.getMaxX();
        var upY = y < domain.getMaxY();
        var upZ = z < domain.getMaxZ();
        if (!between(x, v0.x, v3.x, upX) || !between(y, v0.y, v3.y, upY) || !between(z, v0.z, v3.z, upZ)) {
            return false;
        }
        // the axis of the step v0 to v1, of the step v1 to v2, and the third
        var first = v1.x != v0.x ? 0 : v1.y != v0.y ? 1 : 2;
        var second = v2.x != v1.x ? 0 : v2.y != v1.y ? 1 : 2;
        var third = 3 - first - second;
        return precedes(first, second, x, y, z, upX, upY, upZ) && precedes(second, third, x, y, z, upX, upY, upZ);
    }

    /** Whether p, moved by the step, is between lo and hi. */
    private static boolean between(double p, double lo, double hi, boolean up) {
        return p > lo && p < hi || (p == lo ? up : p == hi && !up);
    }

    /** Whether, after the step, the point is further along axis a than along axis b, each as a share of the extent. */
    private boolean precedes(int a, int b, float x, float y, float z, boolean upX, boolean upY, boolean upZ) {
        double pa = a == 0 ? x : a == 1 ? y : z, loA = a == 0 ? v0.x : a == 1 ? v0.y : v0.z,
        hiA = a == 0 ? v3.x : a == 1 ? v3.y : v3.z;
        double pb = b == 0 ? x : b == 1 ? y : z, loB = b == 0 ? v0.x : b == 1 ? v0.y : v0.z,
        hiB = b == 0 ? v3.x : b == 1 ? v3.y : v3.z;
        var order = compareShares(pa, loA, hiA, pb, loB, hiB);
        if (order != 0) {
            return order > 0;
        }
        // a tie goes by the step, which moves the earlier axis by far more than the later one
        var lead = Math.min(a, b);
        var up = lead == 0 ? upX : lead == 1 ? upY : upZ;
        return lead == a == up;
    }

    /** The sign of (pa - loA) * (hiB - loB) - (pb - loB) * (hiA - loA), exact. */
    private static int compareShares(double pa, double loA, double hiA, double pb, double loB, double hiB) {
        double offA = pa - loA, offB = pb - loB, extentA = hiA - loA, extentB = hiB - loB;
        if (lost(pa, loA, offA) || lost(pb, loB, offB) || lost(hiA, loA, extentA) || lost(hiB, loB, extentB)) {
            return exact(pa).subtract(exact(loA))
                            .multiply(exact(hiB).subtract(exact(loB)))
                            .compareTo(exact(pb).subtract(exact(loB)).multiply(exact(hiA).subtract(exact(loA))));
        }
        var left = offA * extentB;
        var right = offB * extentA;
        if (left != right) {
            return left > right ? 1 : -1; // rounding keeps the order of the two products
        }
        // the products round to one double: what was rounded off each tells them apart
        return Double.compare(Math.fma(offA, extentB, -left) + 0.0, Math.fma(offB, extentA, -right) + 0.0);
    }

    /** Whether {@code difference}, which is a - b as rounded, differs from a - b. */
    private static boolean lost(double a, double b, double difference) {
        var taken = a - difference;
        var kept = difference + taken;
        return (a - kept) + (taken - b) != 0;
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
