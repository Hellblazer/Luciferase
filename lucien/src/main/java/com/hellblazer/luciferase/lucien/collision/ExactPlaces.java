// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import java.math.BigInteger;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/**
 * Places worked out exactly, and the questions {@link Meet} asks of corners, each answered for certain. A coordinate of
 * a corner given as a double is taken as exact; a place where triangles cross is a ratio of whole numbers, and the
 * corner made there has only the nearest doubles to it, so it is asked about by its exact place. Each question is tried
 * in doubles with a bound on the error, and in whole numbers where that does not settle it.
 */
final class ExactPlaces {

    /** A place as whole numbers over a positive common one, in lowest terms: two places are one if they are equal. */
    record Place(BigInteger x, BigInteger y, BigInteger z, BigInteger w) {
        static Place reduced(BigInteger x, BigInteger y, BigInteger z, BigInteger w) {
            var g = x.gcd(y).gcd(z).gcd(w);
            if (w.signum() < 0) {
                g = g.negate();
            }
            return new Place(x.divide(g), y.divide(g), z.divide(g), w.divide(g));
        }

        private BigInteger get(int axis) {
            return axis == 0 ? x : axis == 1 ? y : z;
        }
    }

    private final Corners             corners;
    private final int                 shift;
    private final Map<Integer, Place> exact = new HashMap<>();
    private final Map<Place, Integer> ids   = new HashMap<>();
    /** Corners whose doubles are not their place. */
    private final BitSet              rough = new BitSet();

    /** For questions about these corners, and about any made from them. */
    ExactPlaces(Corners corners, int[][] triangles) {
        this.corners = corners;
        var lowest = Integer.MAX_VALUE;
        for (var triangle : triangles) {
            for (var q : triangle) {
                for (var x : corners.at(q)) {
                    if (x != 0) {
                        var exponent = Math.getExponent(x);
                        var bits = (long) Math.scalb(Math.abs(x), 52 - exponent);
                        lowest = Math.min(lowest, exponent - 52 + Long.numberOfTrailingZeros(bits));
                    }
                }
            }
        }
        shift = lowest == Integer.MAX_VALUE ? 0 : -lowest;
    }

    /** A coordinate as a whole number of 2^-shift. */
    private BigInteger whole(double v) {
        if (v == 0) {
            return BigInteger.ZERO;
        }
        var exponent = Math.getExponent(v);
        return BigInteger.valueOf((long) Math.scalb(v, 52 - exponent)).shiftLeft(exponent - 52 + shift);
    }

    Place place(int corner) {
        var p = exact.get(corner);
        if (p == null) {
            var a = corners.at(corner);
            p = new Place(whole(a[0]), whole(a[1]), whole(a[2]), BigInteger.ONE);
            exact.put(corner, p);
        }
        return p;
    }

    /** Take this corner to be the one at its place, if none is yet. */
    void note(int corner) {
        ids.putIfAbsent(place(corner), corner);
    }

    /** A corner of its own, outside what the questions are asked of: it is at no place that another can be found at. */
    int apart(double[] p) {
        var q = corners.add(p);
        exact.put(q, new Place(whole(p[0]), whole(p[1]), whole(p[2]), BigInteger.ONE));
        return q;
    }

    /** The corner at this place, made if there is none. */
    int corner(Place p) {
        var found = ids.get(p);
        if (found != null) {
            return found;
        }
        var q = corners.add(new double[] { nearest(p.x, p.w), nearest(p.y, p.w), nearest(p.z, p.w) });
        ids.put(p, q);
        exact.put(q, p);
        var fine = p.w.bitCount() == 1;
        for (var axis = 0; axis < 3; axis++) {
            var x = p.get(axis);
            fine &= x.signum() == 0 || x.bitLength() - x.getLowestSetBit() <= 53;
        }
        if (!fine) {
            rough.set(q);
        }
        return q;
    }

    private double nearest(BigInteger x, BigInteger w) {
        if (x.signum() == 0) {
            return 0;
        }
        var a = Math.max(0, x.bitLength() - 62);
        var b = Math.max(0, w.bitLength() - 62);
        return Math.scalb(x.shiftRight(a).doubleValue() / w.shiftRight(b).doubleValue(), a - b - shift);
    }

    /** b less a, times both their denominators. */
    private static BigInteger[] less(Place b, Place a) {
        if (a.w.equals(BigInteger.ONE) && b.w.equals(BigInteger.ONE)) {
            return new BigInteger[] { b.x.subtract(a.x), b.y.subtract(a.y), b.z.subtract(a.z) };
        }
        return new BigInteger[] { b.x.multiply(a.w).subtract(a.x.multiply(b.w)),
                                  b.y.multiply(a.w).subtract(a.y.multiply(b.w)),
                                  b.z.multiply(a.w).subtract(a.z.multiply(b.w)) };
    }

    /**
     * Six times the volume of p, q, r and x, up to a positive factor that depends on p, q and r and on x's denominator:
     * positive when x is on the side of their plane that they are seen counterclockwise from.
     */
    BigInteger volume(int p, int q, int r, Place x) {
        var origin = place(p);
        var a = less(place(q), origin);
        var b = less(place(r), origin);
        var c = less(x, origin);
        return a[0].multiply(b[1].multiply(c[2]).subtract(b[2].multiply(c[1])))
                   .add(a[1].multiply(b[2].multiply(c[0]).subtract(b[0].multiply(c[2]))))
                   .add(a[2].multiply(b[0].multiply(c[1]).subtract(b[1].multiply(c[0]))));
    }

    /** Which side of the plane of p, q and r the corner x is on: 1, -1, or 0 for in it. */
    int side(int p, int q, int r, int x) {
        if (rough.isEmpty() || !rough.get(p) && !rough.get(q) && !rough.get(r) && !rough.get(x)) {
            double[] o = corners.at(p), a = corners.at(q), b = corners.at(r), c = corners.at(x);
            double ax = a[0] - o[0], ay = a[1] - o[1], az = a[2] - o[2];
            double bx = b[0] - o[0], by = b[1] - o[1], bz = b[2] - o[2];
            double cx = c[0] - o[0], cy = c[1] - o[1], cz = c[2] - o[2];
            double bc = by * cz, cb = bz * cy, ca = bz * cx, ac = bx * cz, ab = bx * cy, ba = by * cx;
            var d = ax * (bc - cb) + ay * (ca - ac) + az * (ab - ba);
            var bound = Math.abs(ax) * (Math.abs(bc) + Math.abs(cb)) + Math.abs(ay) * (Math.abs(ca) + Math.abs(ac))
                        + Math.abs(az) * (Math.abs(ab) + Math.abs(ba));
            if (bound == 0) {
                return 0;
            }
            if (Math.abs(d) > 1e-15 * bound) {
                return d > 0 ? 1 : -1;
            }
        }
        return volume(p, q, r, place(x)).signum();
    }

    /** Which way p, q and r go round, seen along an axis: 1 counterclockwise, -1 clockwise, 0 in line. */
    int turn(int p, int q, int r, int axis) {
        int u = (axis + 1) % 3, v = (axis + 2) % 3;
        double[] a = corners.at(p), b = corners.at(q), o = corners.at(r);
        double ax = a[u] - o[u], ay = a[v] - o[v], bx = b[u] - o[u], by = b[v] - o[v];
        double left = ax * by, right = ay * bx, d = left - right, bound = Math.abs(left) + Math.abs(right);
        if (!rough.get(p) && !rough.get(q) && !rough.get(r)) {
            if (bound == 0 && (ax == 0 || by == 0) && (ay == 0 || bx == 0)) {
                return 0;
            }
            if (Math.abs(d) > 1e-15 * bound) {
                return d > 0 ? 1 : -1;
            }
            if (exactDifference(a[u], o[u], ax) && exactDifference(a[v], o[v], ay) && exactDifference(b[u], o[u], bx)
                && exactDifference(b[v], o[v], by) && Math.fma(ax, by, -left) == 0 && Math.fma(ay, bx, -right) == 0) {
                return Integer.signum(Double.compare(left, right));
            }
        } else {
            var e = 0x1p-49 * Math.max(Math.max(Math.abs(a[u]), Math.abs(a[v])),
                                       Math.max(Math.max(Math.abs(b[u]), Math.abs(b[v])),
                                                Math.max(Math.abs(o[u]), Math.abs(o[v]))));
            if (Math.abs(d) > 1e-15 * bound + e * (Math.abs(ax) + Math.abs(ay) + Math.abs(bx) + Math.abs(by)) + e * e) {
                return d > 0 ? 1 : -1;
            }
        }
        var o1 = place(r);
        var f = less(place(p), o1);
        var g = less(place(q), o1);
        return f[u].multiply(g[v]).subtract(f[v].multiply(g[u])).signum();
    }

    private static boolean exactDifference(double a, double b, double difference) {
        var z = a - difference;
        return a - (difference + z) + (z - b) == 0;
    }

    /** Whether, seen along an axis, x lies from a towards b: the angle at a between them is sharp. */
    boolean ahead(int a, int b, int x, int axis) {
        if (x == a) {
            return false;
        }
        double[] o = corners.at(a), to = corners.at(b), p = corners.at(x);
        double sum = 0, bound = 0;
        for (var k = 0; k < 3; k++) {
            if (k == axis) {
                continue;
            }
            double f = to[k] - o[k], h = p[k] - o[k];
            var e = 0x1p-49 * Math.max(Math.abs(o[k]), Math.max(Math.abs(to[k]), Math.abs(p[k])));
            sum += f * h;
            bound += e * (Math.abs(f) + Math.abs(h)) + e * e + 1e-15 * Math.abs(f * h);
        }
        if (Math.abs(sum) > bound) {
            return sum > 0;
        }
        var origin = place(a);
        var f = less(place(b), origin);
        var h = less(place(x), origin);
        var exactSum = BigInteger.ZERO;
        for (var k = 0; k < 3; k++) {
            if (k != axis) {
                exactSum = exactSum.add(f[k].multiply(h[k]));
            }
        }
        return exactSum.signum() > 0;
    }

    /** Twice the area of a, b and d seen along the axis, times their denominators: positive for counterclockwise. */
    BigInteger area(int a, int b, int d, int axis) {
        int u = (axis + 1) % 3, v = (axis + 2) % 3;
        Place p = place(a), q = place(b), r = place(d);
        BigInteger x0 = p.get(u), x1 = p.get(v), y0 = q.get(u), y1 = q.get(v);
        return x0.multiply(y1).subtract(x1.multiply(y0)).multiply(r.w)
                 .add(x1.multiply(q.w).subtract(p.w.multiply(y1)).multiply(r.get(u)))
                 .add(p.w.multiply(y0).subtract(x0.multiply(q.w)).multiply(r.get(v)));
    }

    /** Whether, of four corners in one plane, p and q are on one side of the line through a and b. */
    boolean sameSide(int a, int b, int p, int q) {
        var axis = dominantAxis(a, b, p);
        return turn(a, b, p, axis) == turn(a, b, q, axis);
    }

    /** The axis to see a triangle along: the one its front is most along, or else one it has an area seen along. */
    int dominantAxis(int a, int b, int c) {
        var n = Tris.front(corners.at(a), corners.at(b), corners.at(c));
        var axis = 0;
        for (var k = 1; k < 3; k++) {
            if (Math.abs(n[k]) > Math.abs(n[axis])) {
                axis = k;
            }
        }
        for (var k = 0; k < 3 && turn(a, b, c, axis) == 0; k++) {
            axis = k;
        }
        return axis;
    }
}
