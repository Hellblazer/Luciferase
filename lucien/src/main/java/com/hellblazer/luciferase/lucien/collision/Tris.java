// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import java.math.BigDecimal;

/**
 * Plane geometry of triangles in double precision, for {@link MeshSolids}. A point is three doubles; a triangle is nine,
 * corner after corner.
 */
final class Tris {

    private Tris() {
    }

    static double[] minus(double[] a, double[] b) {
        return new double[] { a[0] - b[0], a[1] - b[1], a[2] - b[2] };
    }

    static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    static double[] cross(double[] a, double[] b) {
        return new double[] { a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0] };
    }

    /** The cross product of the sides from a to b and from a to c: twice the area of the triangle long. */
    static double[] front(double[] a, double[] b, double[] c) {
        return cross(minus(b, a), minus(c, a));
    }

    static double length(double[] a) {
        return Math.sqrt(dot(a, a));
    }

    static double distance2(double[] a, double[] b) {
        var x = a[0] - b[0];
        var y = a[1] - b[1];
        var z = a[2] - b[2];
        return x * x + y * y + z * z;
    }

    /** {@code v} scaled to length one, or left alone when it has none. */
    static double[] unit(double[] v) {
        var l = length(v);
        if (l > 0) {
            v[0] /= l;
            v[1] /= l;
            v[2] /= l;
        }
        return v;
    }

    /** The place at these weights of the second and third corners of a triangle. */
    static double[] at(double[] a, double[] b, double[] c, double u, double v) {
        var p = new double[3];
        for (var k = 0; k < 3; k++) {
            p[k] = a[k] + u * (b[k] - a[k]) + v * (c[k] - a[k]);
        }
        return p;
    }

    /**
     * A place inside a triangle that is on no line of a lattice, for casting a line from a face. Meshes put on a grid
     * have their sides, and what crosses them, at simple fractions of a face.
     */
    static double[] sample(double[] a, double[] b, double[] c) {
        return at(a, b, c, .2137, .3391);
    }

    static double[] corner(double[] t, int k) {
        return new double[] { t[3 * k], t[3 * k + 1], t[3 * k + 2] };
    }

    /** The box of a triangle, into {@code low} and {@code high}. */
    static void box(double[] t, double[] low, double[] high) {
        for (var k = 0; k < 3; k++) {
            low[k] = Math.min(t[k], Math.min(t[k + 3], t[k + 6]));
            high[k] = Math.max(t[k], Math.max(t[k + 3], t[k + 6]));
        }
    }

    /** The nearest point of the triangle to p, into {@code out}; a triangle of no area falls to its sides (Ericson). */
    static void closest(double[] p, double[] t, double[] out) {
        double ax = t[0], ay = t[1], az = t[2], bx = t[3], by = t[4], bz = t[5], cx = t[6], cy = t[7], cz = t[8];
        double abx = bx - ax, aby = by - ay, abz = bz - az, acx = cx - ax, acy = cy - ay, acz = cz - az;
        double nx = aby * acz - abz * acy, ny = abz * acx - abx * acz, nz = abx * acy - aby * acx;
        var nn = nx * nx + ny * ny + nz * nz;
        if (!(nn > 1e-24 * (abx * abx + aby * aby + abz * abz) * (acx * acx + acy * acy + acz * acz))) {
            closestOfSides(p, t, out);
            return;
        }
        double apx = p[0] - ax, apy = p[1] - ay, apz = p[2] - az;
        var d1 = abx * apx + aby * apy + abz * apz;
        var d2 = acx * apx + acy * apy + acz * apz;
        if (d1 <= 0 && d2 <= 0) {
            set(out, ax, ay, az);
            return;
        }
        double bpx = p[0] - bx, bpy = p[1] - by, bpz = p[2] - bz;
        var d3 = abx * bpx + aby * bpy + abz * bpz;
        var d4 = acx * bpx + acy * bpy + acz * bpz;
        if (d3 >= 0 && d4 <= d3) {
            set(out, bx, by, bz);
            return;
        }
        double cpx = p[0] - cx, cpy = p[1] - cy, cpz = p[2] - cz;
        var d5 = abx * cpx + aby * cpy + abz * cpz;
        var d6 = acx * cpx + acy * cpy + acz * cpz;
        if (d6 >= 0 && d5 <= d6) {
            set(out, cx, cy, cz);
            return;
        }
        var vc = d1 * d4 - d3 * d2;
        if (vc <= 0 && d1 >= 0 && d3 <= 0) {
            var s = d1 / (d1 - d3);
            set(out, ax + s * abx, ay + s * aby, az + s * abz);
            return;
        }
        var vb = d5 * d2 - d1 * d6;
        if (vb <= 0 && d2 >= 0 && d6 <= 0) {
            var s = d2 / (d2 - d6);
            set(out, ax + s * acx, ay + s * acy, az + s * acz);
            return;
        }
        var va = d3 * d6 - d5 * d4;
        if (va <= 0 && d4 - d3 >= 0 && d5 - d6 >= 0) {
            var s = (d4 - d3) / (d4 - d3 + (d5 - d6));
            set(out, bx + s * (cx - bx), by + s * (cy - by), bz + s * (cz - bz));
            return;
        }
        var s = (apx * nx + apy * ny + apz * nz) / nn;
        set(out, p[0] - s * nx, p[1] - s * ny, p[2] - s * nz);
    }

    private static void closestOfSides(double[] p, double[] t, double[] out) {
        var best = Double.POSITIVE_INFINITY;
        for (var k = 0; k < 3; k++) {
            var a = corner(t, k);
            var side = minus(corner(t, (k + 1) % 3), a);
            var l = dot(side, side);
            var s = l == 0 ? 0 : Math.max(0, Math.min(1, dot(minus(p, a), side) / l));
            double[] q = { a[0] + s * side[0], a[1] + s * side[1], a[2] + s * side[2] };
            var d = distance2(p, q);
            if (d < best) {
                best = d;
                set(out, q[0], q[1], q[2]);
            }
        }
    }

    private static void set(double[] out, double x, double y, double z) {
        out[0] = x;
        out[1] = y;
        out[2] = z;
    }

    /**
     * Whether the ray from p along +x crosses the triangle: 1 or -1 as the triangle faces along the ray or against it,
     * else 0. A ray through a side or a corner is decided as if p were moved by e in y and e squared in z, the same for
     * every triangle that has the side, so that it crosses a closed surface as often as it must.
     */
    static int crossingAlongX(double[] t, double[] p) {
        var s = sideSeenAlongX(t, 0, 3, p);
        if (sideSeenAlongX(t, 3, 6, p) != s || sideSeenAlongX(t, 6, 0, p) != s) {
            return 0;
        }
        var nx = (t[4] - t[1]) * (t[8] - t[2]) - (t[5] - t[2]) * (t[7] - t[1]);
        if (nx == 0) {
            return 0;
        }
        var ny = (t[5] - t[2]) * (t[6] - t[0]) - (t[3] - t[0]) * (t[8] - t[2]);
        var nz = (t[3] - t[0]) * (t[7] - t[1]) - (t[4] - t[1]) * (t[6] - t[0]);
        var x = t[0] - (ny * (p[1] - t[1]) + nz * (p[2] - t[2])) / nx;
        return x > p[0] ? s : 0;
    }

    /** Which side of the line from a to b of the triangle p is, seen along x: 1 or -1, never neither. */
    private static int sideSeenAlongX(double[] t, int a, int b, double[] p) {
        var left = (t[a + 1] - p[1]) * (t[b + 2] - p[2]);
        var right = (t[a + 2] - p[2]) * (t[b + 1] - p[1]);
        var both = left - right;
        if (Math.abs(both) <= 8 * Math.ulp(1.0) * (Math.abs(left) + Math.abs(right))) {
            both = exact(t[a + 1], p[1]).multiply(exact(t[b + 2], p[2]))
                                        .compareTo(exact(t[a + 2], p[2]).multiply(exact(t[b + 1], p[1])));
        }
        if (both != 0) {
            return both > 0 ? 1 : -1;
        }
        if (t[a + 2] != t[b + 2]) {
            return t[a + 2] > t[b + 2] ? 1 : -1;
        }
        return t[b + 1] > t[a + 1] ? 1 : -1;
    }

    private static BigDecimal exact(double a, double b) {
        return new BigDecimal(a).subtract(new BigDecimal(b));
    }

    /** Where a whole line crosses a triangle: how far along the line, and 1 or -1 as the triangle faces along it. */
    record Crossing(int sign, double depth) {
    }

    /**
     * Where the line through p along d crosses the triangle, or null. A line through a side is decided alike for the two
     * triangles that have it.
     */
    static Crossing crossing(double[] t, double[] p, double[] d) {
        var s = passes(t, 0, 3, p, d);
        if (passes(t, 3, 6, p, d) != s || passes(t, 6, 0, p, d) != s) {
            return null;
        }
        double[] a = { t[0] - p[0], t[1] - p[1], t[2] - p[2] };
        double[] u = { t[3] - t[0], t[4] - t[1], t[5] - t[2] };
        double[] v = { t[6] - t[0], t[7] - t[1], t[8] - t[2] };
        var n = cross(u, v);
        var along = dot(n, d);
        return along == 0 ? null : new Crossing(s, dot(n, a) / along);
    }

    /** Which way the line goes round the side from a to b, the same whichever way the side is named. */
    private static int passes(double[] t, int a, int b, double[] p, double[] d) {
        var sign = 1;
        if (t[a] > t[b] || t[a] == t[b] && (t[a + 1] > t[b + 1] || t[a + 1] == t[b + 1] && t[a + 2] > t[b + 2])) {
            var swap = a;
            a = b;
            b = swap;
            sign = -1;
        }
        double[] from = { t[a] - p[0], t[a + 1] - p[1], t[a + 2] - p[2] };
        double[] to = { t[b] - p[0], t[b + 1] - p[1], t[b + 2] - p[2] };
        return dot(d, cross(from, to)) >= 0 ? sign : -sign;
    }
}
