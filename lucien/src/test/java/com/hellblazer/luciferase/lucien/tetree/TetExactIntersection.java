// SPDX-License-Identifier: AGPL-3.0
package com.hellblazer.luciferase.lucien.tetree;

import javax.vecmath.Point3i;
import java.util.ArrayList;

/**
 * Test oracle: exact tetrahedron-vs-tetrahedron intersection (closed convention) by the separating axis
 * test over the 4+4 face normals and the 6x6 edge-edge cross products of {@link Tet#coordinates()}.
 * Arithmetic is {@code long} with {@link Math#multiplyExact}/{@link Math#addExact}, so an overflow fails
 * loudly. At level 10 (cell size 2^11, coordinates up to about 2^14) the largest dot product is about 2^37.
 */
final class TetExactIntersection {
    private TetExactIntersection() {
    }

    /**
     * @return true iff the closed tetrahedra {@code a} and {@code b} share at least one point
     */
    static boolean intersects(Tet a, Tet b) {
        long[][] va = vertices(a);
        long[][] vb = vertices(b);
        var axes = new ArrayList<long[]>();
        for (long[][] t : new long[][][] { va, vb }) {
            for (int f = 0; f < 4; f++) {
                int i = (f + 1) % 4, j = (f + 2) % 4, k = (f + 3) % 4;
                axes.add(cross(sub(t[j], t[i]), sub(t[k], t[i])));
            }
        }
        for (int i = 0; i < 4; i++) {
            for (int j = i + 1; j < 4; j++) {
                for (int m = 0; m < 4; m++) {
                    for (int n = m + 1; n < 4; n++) {
                        axes.add(cross(sub(va[j], va[i]), sub(vb[n], vb[m])));
                    }
                }
            }
        }
        for (long[] axis : axes) {
            if (axis[0] == 0 && axis[1] == 0 && axis[2] == 0) {
                continue; // parallel edges: no information
            }
            long minA = Long.MAX_VALUE, maxA = Long.MIN_VALUE, minB = Long.MAX_VALUE, maxB = Long.MIN_VALUE;
            for (long[] v : va) {
                long d = dot(axis, v);
                minA = Math.min(minA, d);
                maxA = Math.max(maxA, d);
            }
            for (long[] v : vb) {
                long d = dot(axis, v);
                minB = Math.min(minB, d);
                maxB = Math.max(maxB, d);
            }
            if (maxA < minB || maxB < minA) {
                return false; // strict gap: separated
            }
        }
        return true;
    }

    private static long[][] vertices(Tet t) {
        Point3i[] c = t.coordinates();
        var v = new long[4][];
        for (int i = 0; i < 4; i++) {
            v[i] = new long[] { c[i].x, c[i].y, c[i].z };
        }
        return v;
    }

    private static long[] sub(long[] p, long[] q) {
        return new long[] { Math.subtractExact(p[0], q[0]), Math.subtractExact(p[1], q[1]), Math.subtractExact(p[2], q[2]) };
    }

    private static long[] cross(long[] p, long[] q) {
        return new long[] { Math.subtractExact(Math.multiplyExact(p[1], q[2]), Math.multiplyExact(p[2], q[1])),
                            Math.subtractExact(Math.multiplyExact(p[2], q[0]), Math.multiplyExact(p[0], q[2])),
                            Math.subtractExact(Math.multiplyExact(p[0], q[1]), Math.multiplyExact(p[1], q[0])) };
    }

    private static long dot(long[] p, long[] q) {
        return Math.addExact(Math.addExact(Math.multiplyExact(p[0], q[0]), Math.multiplyExact(p[1], q[1])),
                             Math.multiplyExact(p[2], q[2]));
    }

}
