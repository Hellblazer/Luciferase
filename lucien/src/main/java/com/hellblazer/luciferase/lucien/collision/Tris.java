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

    /**
     * The nearest point of the triangle to p, into {@code out}. All is worked out from the corner nearest p, so that p is
     * not lost in the coordinates of a far one. It is the foot of p in the triangle's plane when that is inside all three
     * sides, else the nearest of the sides the foot is beyond, each walked from its end nearer p. A triangle of no area,
     * or next to none, has its sides only.
     */
    static void closest(double[] p, double[] t, double[] out) {
        var a = nearest(p, t);
        int b = (a + 3) % 9, c = (a + 6) % 9;
        double ux = t[b] - t[a], uy = t[b + 1] - t[a + 1], uz = t[b + 2] - t[a + 2];
        double wx = t[c] - t[a], wy = t[c + 1] - t[a + 1], wz = t[c + 2] - t[a + 2];
        double nx = uy * wz - uz * wy, ny = uz * wx - ux * wz, nz = ux * wy - uy * wx;
        var nn = nx * nx + ny * ny + nz * nz;
        // how far the foot is inside each side, times the squared length of the normal
        double inAb = -1, inCa = -1, inBc = -1;
        if (nn > 1e-24 * (ux * ux + uy * uy + uz * uz) * (wx * wx + wy * wy + wz * wz)) {
            double qx = p[0] - t[a], qy = p[1] - t[a + 1], qz = p[2] - t[a + 2];
            inAb = (ny * uz - nz * uy) * qx + (nz * ux - nx * uz) * qy + (nx * uy - ny * ux) * qz;
            inCa = (wy * nz - wz * ny) * qx + (wz * nx - wx * nz) * qy + (wx * ny - wy * nx) * qz;
            inBc = nn - inAb - inCa;
            if (inAb >= 0 && inCa >= 0 && inBc >= 0) {
                var h = (qx * nx + qy * ny + qz * nz) / nn;
                set(out, p[0] - h * nx, p[1] - h * ny, p[2] - h * nz);
                return;
            }
        }
        var best = Double.POSITIVE_INFINITY;
        if (!(inAb >= 0)) {
            best = side(p, t, a, b, best, out);
        }
        if (!(inCa >= 0)) {
            best = side(p, t, a, c, best, out);
        }
        if (!(inBc >= 0)) {
            var bNearer = squared(p, t, b) <= squared(p, t, c);
            side(p, t, bNearer ? b : c, bNearer ? c : b, best, out);
        }
    }

    /**
     * Where the corner nearest p starts. A plane worked out from it, with its sides taken in the order they have, is not
     * lost in the coordinates of a corner far off.
     */
    static int nearest(double[] p, double[] t) {
        double d0 = squared(p, t, 0), d1 = squared(p, t, 3), d2 = squared(p, t, 6);
        return d0 <= d1 ? (d0 <= d2 ? 0 : 6) : (d1 <= d2 ? 3 : 6);
    }

    /** The squared distance from p to the corner that starts at {@code a}. */
    private static double squared(double[] p, double[] t, int a) {
        double x = p[0] - t[a], y = p[1] - t[a + 1], z = p[2] - t[a + 2];
        return x * x + y * y + z * z;
    }

    /**
     * Put into {@code out} the point nearest p of the side between the corners that start at {@code from} and
     * {@code to}, when it is nearer than {@code best}, a squared distance. The lesser of that and {@code best}.
     */
    private static double side(double[] p, double[] t, int from, int to, double best, double[] out) {
        double ux = t[to] - t[from], uy = t[to + 1] - t[from + 1], uz = t[to + 2] - t[from + 2];
        double qx = p[0] - t[from], qy = p[1] - t[from + 1], qz = p[2] - t[from + 2];
        var l = ux * ux + uy * uy + uz * uz;
        var s = l > 0 ? Math.max(0, Math.min(1, (qx * ux + qy * uy + qz * uz) / l)) : 0;
        double rx = qx - s * ux, ry = qy - s * uy, rz = qz - s * uz;
        var d = rx * rx + ry * ry + rz * rz;
        if (d < best) {
            set(out, t[from] + s * ux, t[from + 1] + s * uy, t[from + 2] + s * uz);
            return d;
        }
        return best;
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
        var a = nearest(p, t);
        int b = (a + 3) % 9, c = (a + 6) % 9;
        var nx = (t[b + 1] - t[a + 1]) * (t[c + 2] - t[a + 2]) - (t[b + 2] - t[a + 2]) * (t[c + 1] - t[a + 1]);
        if (nx == 0) {
            return 0;
        }
        var ny = (t[b + 2] - t[a + 2]) * (t[c] - t[a]) - (t[b] - t[a]) * (t[c + 2] - t[a + 2]);
        var nz = (t[b] - t[a]) * (t[c + 1] - t[a + 1]) - (t[b + 1] - t[a + 1]) * (t[c] - t[a]);
        var x = t[a] - (ny * (p[1] - t[a + 1]) + nz * (p[2] - t[a + 2])) / nx;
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
        var o = nearest(p, t);
        int b = (o + 3) % 9, c = (o + 6) % 9;
        double[] a = { t[o] - p[0], t[o + 1] - p[1], t[o + 2] - p[2] };
        double[] u = { t[b] - t[o], t[b + 1] - t[o + 1], t[b + 2] - t[o + 2] };
        double[] v = { t[c] - t[o], t[c + 1] - t[o + 1], t[c + 2] - t[o + 2] };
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
