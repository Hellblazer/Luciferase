// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import java.math.BigDecimal;

/**
 * Plane geometry of triangles in double precision, for {@link MeshSolids}. A point is three doubles; a triangle is nine,
 * corner after corner.
 */
final class Tris {

    /** One over the least square of the sine of an angle at which the plain cross product of its sides is trusted. */
    private static final double WIDE = 64;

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

    /**
     * One component of the normal of the triangle, the cross product of two of its sides in the order the corners have.
     * It is worked out from the corner opposite the longest side as the triangle is seen along that axis: the two sides
     * there are the two shortest, and the component is not lost as it is from two long ones all but parallel, nor by a
     * corner far off taking the others' coordinates with it into its differences.
     */
    private static double normal(double[] t, int axis) {
        int i = (axis + 1) % 3, j = (axis + 2) % 3;
        double ab = seen(t, 0, 3, i, j), bc = seen(t, 3, 6, i, j), ca = seen(t, 6, 0, i, j);
        var o = ab >= bc ? (ab >= ca ? 6 : 3) : (bc >= ca ? 0 : 3);
        int b = (o + 3) % 9, c = (o + 6) % 9;
        return differenceOfProducts(t[b + i] - t[o + i], t[c + j] - t[o + j], t[b + j] - t[o + j],
                                    t[c + i] - t[o + i]);
    }

    /** The squared length of the side from a to b as it is seen along the axis that is neither i nor j. */
    private static double seen(double[] t, int a, int b, int i, int j) {
        double x = t[b + i] - t[a + i], y = t[b + j] - t[a + j];
        return x * x + y * y;
    }

    private static double squaredSide(double[] t, int a, int b) {
        double x = t[b] - t[a], y = t[b + 1] - t[a + 1], z = t[b + 2] - t[a + 2];
        return x * x + y * y + z * z;
    }

    /** The cross product of two sides of the triangle, in the order its corners have, into a new array. */
    static double[] normal(double[] t) {
        return new double[] { normal(t, 0), normal(t, 1), normal(t, 2) };
    }

    /** a b - c d, to within a place or two of it however much the two cancel. */
    private static double differenceOfProducts(double a, double b, double c, double d) {
        var cd = c * d;
        return Math.fma(a, b, -cd) + Math.fma(-c, d, cd);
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
     * The nearest point of the triangle to p, into {@code out}. The foot of p is found from the corner nearest p, so
     * that p is not lost in the coordinates of a far one; the normal of the triangle is worked out a component at a time,
     * from whichever corner serves for it ({@link #normal(double[], int)}). Where the sides from that corner are well
     * apart in direction, it is the foot of p in the triangle's plane when that is inside all three sides, else the
     * nearest of the sides the foot is beyond, each walked from its end nearer p. Where they are not, how far the foot is
     * inside a side can be all rounding, though the normal is sound, so a foot not inside all three is answered by the
     * nearest of all three sides. A triangle of no area, or next to none, has its sides only.
     */
    static void closest(double[] p, double[] t, double[] out) {
        var a = nearest(p, t);
        int b = (a + 3) % 9, c = (a + 6) % 9;
        double ux = t[b] - t[a], uy = t[b + 1] - t[a + 1], uz = t[b + 2] - t[a + 2];
        double wx = t[c] - t[a], wy = t[c + 1] - t[a + 1], wz = t[c + 2] - t[a + 2];
        double qx = p[0] - t[a], qy = p[1] - t[a + 1], qz = p[2] - t[a + 2];
        if (qx * ux + qy * uy + qz * uz <= 0 && qx * wx + qy * wy + qz * wz <= 0) {
            // p is beyond that corner, as seen along both its sides: nothing of the triangle is nearer. What follows
            // finds the same corner, now and then a last place or so off it. It is also faster, 6 ns a call against 14
            // on a laptop
            set(out, t[a], t[a + 1], t[a + 2]);
            return;
        }
        // Where the two sides from this corner are well apart in direction, their cross product is the normal as well
        // as it can be had, and cheaply. Where they are not, it is worked out with care.
        double nx = uy * wz - uz * wy, ny = uz * wx - ux * wz, nz = ux * wy - uy * wx;
        var nn = nx * nx + ny * ny + nz * nz;
        var wide = WIDE * nn > (ux * ux + uy * uy + uz * uz) * (wx * wx + wy * wy + wz * wz);
        var sound = wide;
        if (!wide) {
            nx = normal(t, 0);
            ny = normal(t, 1);
            nz = normal(t, 2);
            nn = nx * nx + ny * ny + nz * nz;
            double ab = squaredSide(t, 0, 3), bc = squaredSide(t, 3, 6), ca = squaredSide(t, 6, 0);
            // the product of the two shortest sides
            var least = ab >= bc ? (ab >= ca ? bc * ca : ab * bc) : (bc >= ca ? ab * ca : ab * bc);
            sound = nn > 1e-24 * least;
        }
        // how far the foot is inside each side, times the squared length of the normal
        double inAb = -1, inCa = -1, inBc = -1;
        if (sound) {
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
        if (!wide) {
            inAb = inCa = inBc = -1; // their signs are nothing to go by, and no side is left out for them
        }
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
        var nx = normal(t, 0);
        if (nx == 0) {
            return 0;
        }
        double ny = normal(t, 1), nz = normal(t, 2);
        var a = nearest(p, t);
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
        var from = nearest(p, t);
        double[] a = { t[from] - p[0], t[from + 1] - p[1], t[from + 2] - p[2] };
        var n = normal(t);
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
