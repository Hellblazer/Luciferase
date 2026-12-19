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
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.tetree.Tet;

import javax.vecmath.Point3i;

/**
 * Exact "do these two closed tetrahedra touch" test (Luciferase-nasdz), used to prune the finer-leaf descent in
 * {@link TetreeBubbleGrid#resolveAdjacentLeafKeys}.
 * <p>
 * Two compact convex polyhedra are disjoint iff some axis strictly separates their projections; for
 * tetrahedra it is enough to try the four face normals of each and the 36 edge-edge cross products. Touching
 * (a shared vertex, edge or face, or one inside the other) is therefore "no strictly separating axis". All
 * arithmetic is integer: the vertices are lattice points, taken relative to the first vertex of {@code a} and
 * divided by their common power-of-two factor so the products stay small; {@code Math.*Exact} fails loudly if
 * they ever would not. <b>The two tetrahedra must be near each other in level</b>: with a level-1 tet against a
 * level-21 tet that touch or overlap in bounding box, the products approach the {@code long} limit and
 * {@code Math.*Exact} throws {@code ArithmeticException}. Leaves of one grid differ by a few levels, far inside
 * the limit. Tetrahedra whose bounding boxes are apart are rejected before any such arithmetic.
 *
 * @author hal.hildebrand
 */
final class TetTouch {

    private TetTouch() {
    }

    /** True iff the closed tetrahedra {@code a} and {@code b} share at least one point. */
    static boolean touches(Tet a, Tet b) {
        Point3i[] ca = a.coordinates(), cb = b.coordinates();
        if (boxesApart(ca, cb)) {
            return false; // cheap reject, and keeps far-apart tets out of the long arithmetic
        }
        long[][] pa = new long[4][3], pb = new long[4][3];
        long bits = 0;
        for (int i = 0; i < 4; i++) {
            pa[i] = new long[] { (long) ca[i].x - ca[0].x, (long) ca[i].y - ca[0].y, (long) ca[i].z - ca[0].z };
            pb[i] = new long[] { (long) cb[i].x - ca[0].x, (long) cb[i].y - ca[0].y, (long) cb[i].z - ca[0].z };
            for (int d = 0; d < 3; d++) {
                bits |= Math.abs(pa[i][d]) | Math.abs(pb[i][d]);
            }
        }
        if (bits != 0) {
            long unit = Long.lowestOneBit(bits); // vertices are lattice points, so every coordinate shares it
            for (int i = 0; i < 4; i++) {
                for (int d = 0; d < 3; d++) {
                    pa[i][d] /= unit;
                    pb[i][d] /= unit;
                }
            }
        }

        for (int skip = 0; skip < 4; skip++) {
            if (separates(faceNormal(pa, skip), pa, pb) || separates(faceNormal(pb, skip), pa, pb)) {
                return false;
            }
        }
        for (int i = 0; i < 4; i++) {
            for (int j = i + 1; j < 4; j++) {
                long[] ea = sub(pa[j], pa[i]);
                for (int k = 0; k < 4; k++) {
                    for (int l = k + 1; l < 4; l++) {
                        if (separates(cross(ea, sub(pb[l], pb[k])), pa, pb)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    /** True iff the axis-aligned bounding boxes of the two vertex sets do not meet (closed boxes). */
    private static boolean boxesApart(Point3i[] a, Point3i[] b) {
        for (int d = 0; d < 3; d++) {
            int minA = Integer.MAX_VALUE, maxA = Integer.MIN_VALUE, minB = Integer.MAX_VALUE, maxB = Integer.MIN_VALUE;
            for (int i = 0; i < 4; i++) {
                int va = d == 0 ? a[i].x : d == 1 ? a[i].y : a[i].z;
                int vb = d == 0 ? b[i].x : d == 1 ? b[i].y : b[i].z;
                minA = Math.min(minA, va);
                maxA = Math.max(maxA, va);
                minB = Math.min(minB, vb);
                maxB = Math.max(maxB, vb);
            }
            if (maxA < minB || maxB < minA) {
                return true;
            }
        }
        return false;
    }

    private static long[] faceNormal(long[][] p, int skip) {
        int[] f = new int[3];
        int n = 0;
        for (int i = 0; i < 4; i++) {
            if (i != skip) {
                f[n++] = i;
            }
        }
        return cross(sub(p[f[1]], p[f[0]]), sub(p[f[2]], p[f[0]]));
    }

    /** True iff the projections of {@code pa} and {@code pb} on {@code axis} are strictly apart. */
    private static boolean separates(long[] axis, long[][] pa, long[][] pb) {
        if (axis[0] == 0 && axis[1] == 0 && axis[2] == 0) {
            return false; // parallel edges give no axis
        }
        long minA = Long.MAX_VALUE, maxA = Long.MIN_VALUE, minB = Long.MAX_VALUE, maxB = Long.MIN_VALUE;
        for (int i = 0; i < 4; i++) {
            long da = dot(axis, pa[i]), db = dot(axis, pb[i]);
            minA = Math.min(minA, da);
            maxA = Math.max(maxA, da);
            minB = Math.min(minB, db);
            maxB = Math.max(maxB, db);
        }
        return maxA < minB || maxB < minA;
    }

    private static long[] sub(long[] a, long[] b) {
        return new long[] { a[0] - b[0], a[1] - b[1], a[2] - b[2] };
    }

    private static long[] cross(long[] a, long[] b) {
        return new long[] { Math.subtractExact(Math.multiplyExact(a[1], b[2]), Math.multiplyExact(a[2], b[1])),
                            Math.subtractExact(Math.multiplyExact(a[2], b[0]), Math.multiplyExact(a[0], b[2])),
                            Math.subtractExact(Math.multiplyExact(a[0], b[1]), Math.multiplyExact(a[1], b[0])) };
    }

    private static long dot(long[] a, long[] b) {
        return Math.addExact(Math.addExact(Math.multiplyExact(a[0], b[0]), Math.multiplyExact(a[1], b[1])),
                             Math.multiplyExact(a[2], b[2]));
    }
}
