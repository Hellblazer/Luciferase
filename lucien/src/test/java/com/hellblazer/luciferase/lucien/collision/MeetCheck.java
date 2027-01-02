// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Whether what {@link Meet} made of some triangles is what it says, worked out here in whole numbers over the exact
 * places of the corners and with none of its predicates: no two triangles have anything in common but corners and whole
 * sides, and the pieces that name a triangle have its area between them.
 */
final class MeetCheck {

    /** A point as whole numbers over a positive one. */
    private record P(BigInteger x, BigInteger y, BigInteger z, BigInteger w) {
        BigInteger[] minus(P o) {
            return new BigInteger[] { x.multiply(o.w).subtract(o.x.multiply(w)),
                                      y.multiply(o.w).subtract(o.y.multiply(w)),
                                      z.multiply(o.w).subtract(o.z.multiply(w)) };
        }

        boolean same(P o) {
            var d = minus(o);
            return d[0].signum() == 0 && d[1].signum() == 0 && d[2].signum() == 0;
        }
    }

    private static BigInteger[] cross(BigInteger[] a, BigInteger[] b) {
        return new BigInteger[] { a[1].multiply(b[2]).subtract(a[2].multiply(b[1])),
                                  a[2].multiply(b[0]).subtract(a[0].multiply(b[2])),
                                  a[0].multiply(b[1]).subtract(a[1].multiply(b[0])) };
    }

    private static BigInteger dot(BigInteger[] a, BigInteger[] b) {
        return a[0].multiply(b[0]).add(a[1].multiply(b[1])).add(a[2].multiply(b[2]));
    }

    private static BigInteger[] normal(P[] t) {
        return cross(t[1].minus(t[0]), t[2].minus(t[0]));
    }

    private static boolean flat(P[] t) {
        var n = normal(t);
        return n[0].signum() == 0 && n[1].signum() == 0 && n[2].signum() == 0;
    }

    /** Which side of the plane of t the point is on. */
    private static int side(P[] t, P p) {
        return dot(normal(t), p.minus(t[0])).signum();
    }

    /** Whether a point in the plane of t is in it or on its rim. */
    private static boolean in(P[] t, P p) {
        var n = normal(t);
        for (var k = 0; k < 3; k++) {
            if (dot(cross(t[(k + 1) % 3].minus(t[k]), p.minus(t[k])), n).signum() < 0) {
                return false;
            }
        }
        return true;
    }

    /** The points that bound what two triangles have in common. */
    private static List<P> common(P[] a, P[] b) {
        var out = new ArrayList<P>();
        for (var w = 0; w < 2; w++) {
            var p = w == 0 ? a : b;
            var q = w == 0 ? b : a;
            for (var k = 0; k < 3; k++) {
                if (side(q, p[k]) == 0 && in(q, p[k])) {
                    out.add(p[k]);
                }
                P from = p[k], to = p[(k + 1) % 3];
                int f = side(q, from), g = side(q, to);
                if (f * g < 0) {
                    var x = crossing(q, from, to);
                    if (in(q, x)) {
                        out.add(x);
                    }
                } else if (f == 0 && g == 0) {
                    for (var e = 0; e < 3; e++) {
                        var x = inPlane(from, to, q[e], q[(e + 1) % 3], normal(q));
                        if (x != null) {
                            out.add(x);
                        }
                    }
                }
            }
        }
        return out;
    }

    private static P crossing(P[] t, P from, P to) {
        var n = normal(t);
        var f = dot(n, from.minus(t[0])).multiply(to.w);
        var g = dot(n, to.minus(t[0])).multiply(from.w);
        // from + f/(f-g) (to - from), over a common denominator
        var d = f.subtract(g);
        var x = to.x.multiply(from.w).multiply(f).subtract(from.x.multiply(to.w).multiply(g));
        var y = to.y.multiply(from.w).multiply(f).subtract(from.y.multiply(to.w).multiply(g));
        var z = to.z.multiply(from.w).multiply(f).subtract(from.z.multiply(to.w).multiply(g));
        var w = from.w.multiply(to.w).multiply(d);
        return w.signum() < 0 ? new P(x.negate(), y.negate(), z.negate(), w.negate()) : new P(x, y, z, w);
    }

    /** Where two sides in one plane cross, when each goes across the line of the other. */
    private static P inPlane(P a, P b, P c, P d, BigInteger[] n) {
        var ab = b.minus(a);
        var across = cross(n, ab);
        var f = dot(across, c.minus(a)).multiply(d.w);
        var g = dot(across, d.minus(a)).multiply(c.w);
        if (f.signum() * g.signum() >= 0) {
            return null;
        }
        var cd = d.minus(c);
        var other = cross(n, cd);
        if (dot(other, a.minus(c)).signum() * dot(other, b.minus(c)).signum() >= 0) {
            return null;
        }
        var den = f.subtract(g);
        var x = d.x.multiply(c.w).multiply(f).subtract(c.x.multiply(d.w).multiply(g));
        var y = d.y.multiply(c.w).multiply(f).subtract(c.y.multiply(d.w).multiply(g));
        var z = d.z.multiply(c.w).multiply(f).subtract(c.z.multiply(d.w).multiply(g));
        var w = c.w.multiply(d.w).multiply(den);
        return w.signum() < 0 ? new P(x.negate(), y.negate(), z.negate(), w.negate()) : new P(x, y, z, w);
    }

    private static boolean onSide(P a, P b, P p) {
        var ab = b.minus(a);
        var ap = p.minus(a);
        var n = cross(ab, ap);
        if (n[0].signum() != 0 || n[1].signum() != 0 || n[2].signum() != 0) {
            return false;
        }
        return dot(ap, ab).signum() >= 0 && dot(p.minus(b), a.minus(b)).signum() >= 0;
    }

    /** Fail if the two triangles have more in common than their shared corners and the side between them. */
    private static void meetOnlyAtCornersAndSides(P[] a, P[] b, String what) {
        var shared = new ArrayList<P>();
        for (var p : a) {
            for (var q : b) {
                if (p.same(q)) {
                    shared.add(p);
                }
            }
        }
        assertThat(shared.size()).as("corners in common of two triangles, %s", what).isLessThan(3);
        for (var x : common(a, b)) {
            var allowed = shared.size() == 1 && x.same(shared.get(0))
                          || shared.size() == 2 && onSide(shared.get(0), shared.get(1), x);
            assertThat(allowed).as("two triangles meet away from their shared corners and side, %s", what).isTrue();
        }
    }

    /** Cut the triangles and check the outcome; answer how many pieces there were. */
    static int check(Corners corners, int[][] triangles, String what) {
        var meet = new Meet(corners, triangles, new Budget(1_000_000, 100_000_000));
        var pieces = meet.cut();
        var places = meet.places();
        var at = new HashMap<Integer, P>();
        java.util.function.IntFunction<P> place = q -> at.computeIfAbsent(q, k -> {
            var p = places.place(k);
            return new P(p.x(), p.y(), p.z(), p.w());
        });
        var all = new ArrayList<P[]>();
        for (var piece : pieces) {
            var c = piece.corners();
            var t = new P[] { place.apply(c[0]), place.apply(c[1]), place.apply(c[2]) };
            assertThat(flat(t)).as("a piece with no area, %s", what).isFalse();
            all.add(t);
        }
        var replaced = meet.replaced();
        for (var i = 0; i < triangles.length; i++) {
            if (!replaced.get(i)) {
                var c = triangles[i];
                var t = new P[] { place.apply(c[0]), place.apply(c[1]), place.apply(c[2]) };
                if (!flat(t)) {
                    all.add(t);
                }
            }
        }
        for (var i = 0; i < all.size(); i++) {
            for (var j = i + 1; j < all.size(); j++) {
                meetOnlyAtCornersAndSides(all.get(i), all.get(j), what);
            }
        }
        covers(triangles, replaced, pieces, place, what);
        return pieces.size();
    }

    /** Each replaced triangle has the area of the pieces that name it, each facing as the piece says. */
    private static void covers(int[][] triangles, java.util.BitSet replaced, List<Meet.Piece> pieces,
                               java.util.function.IntFunction<P> place, String what) {
        Map<Integer, BigInteger[]> sums = new HashMap<>(); // by triangle: a fraction
        for (var piece : pieces) {
            var c = piece.corners();
            var t = new P[] { place.apply(c[0]), place.apply(c[1]), place.apply(c[2]) };
            var area = normal(t);
            var under = t[0].w.pow(2).multiply(t[1].w).multiply(t[2].w);
            for (var signed : piece.from()) {
                var i = Math.abs(signed) - 1;
                assertThat(replaced.get(i)).as("a piece names a triangle that was not replaced, %s", what).isTrue();
                var given = triangles[i];
                var of = normal(new P[] { place.apply(given[0]), place.apply(given[1]), place.apply(given[2]) });
                var along = dot(area, of);
                assertThat(along.signum()).as("the way a piece faces, %s", what).isEqualTo(Integer.signum(signed));
                // the area of the piece along the triangle's normal
                sums.merge(i, new BigInteger[] { along.abs(), under }, (a, b) -> {
                    var x = a[0].multiply(b[1]).add(b[0].multiply(a[1]));
                    var y = a[1].multiply(b[1]);
                    var g = x.gcd(y);
                    return new BigInteger[] { x.divide(g), y.divide(g) };
                });
            }
        }
        replaced.stream().forEach(i -> {
            var c = triangles[i];
            var t = new P[] { place.apply(c[0]), place.apply(c[1]), place.apply(c[2]) };
            var n = normal(t);
            var full = dot(n, n);
            var under = t[0].w.pow(2).multiply(t[1].w).multiply(t[2].w);
            var sum = sums.get(i);
            assertThat(sum).as("triangle %d was replaced by no piece, %s", i, what).isNotNull();
            assertThat(sum[0].multiply(under)).as("the area of triangle %d in pieces, %s", i, what)
                                              .isEqualTo(full.multiply(sum[1]));
        });
    }
}
