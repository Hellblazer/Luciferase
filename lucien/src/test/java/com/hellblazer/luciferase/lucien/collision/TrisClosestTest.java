// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link Tris#closest} against the distance worked out in decimals of many places, on triangles with float corners that
 * are long and thin, or have corners very far from the others and from the point.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TrisClosestTest {

    private static final MathContext PLACES = new MathContext(150);

    /**
     * Two corners a width apart and one a length from them, the point within a few units of the near ones, of the far
     * one, or of the middle. Near the far corner the two sides that meet there are the long ones, all but parallel.
     */
    @Test
    void longThinTriangles() {
        var random = new Random(9);
        for (var length : new float[] { 1e2f, 1e4f, 1e6f, 1e8f, 1e9f }) {
            for (var width : new float[] { 1f, 1e-2f, 1e-3f }) {
                var worst = new double[3];
                for (var i = 0; i < 1500; i++) {
                    var u = unit(random);
                    var s = unit(random);
                    var base = new double[] { 10 * random.nextDouble(), 10 * random.nextDouble(), 10 * random.nextDouble() };
                    var t = new double[9];
                    for (var k = 0; k < 3; k++) {
                        t[k] = (float) base[k];
                        t[3 + k] = (float) (base[k] + width * s[k]);
                        t[6 + k] = (float) (base[k] + length * u[k]);
                    }
                    var end = i / 4 % 3; // the near end, the far one, the middle
                    var along = i % 4 == 0 ? random.nextDouble() * Math.min(length, 100) : 0;
                    var p = new double[3];
                    for (var k = 0; k < 3; k++) {
                        var from = end == 0 ? base[k] + along * u[k]
                                            : end == 1 ? t[6 + k] - along * u[k] : (t[k] + t[6 + k]) / 2;
                        p[k] = from + 4 * random.nextDouble() - 2;
                    }
                    worst[end] = Math.max(worst[end], error(p, turned(t, i)));
                }
                for (var end = 0; end < 3; end++) {
                    assertThat(worst[end]).as("length %s width %s, %s", length, width,
                                              new String[] { "near end", "far end", "middle" }[end])
                                          .isLessThan(1e-6);
                }
            }
        }
        // one seen: nearly 4e8 long and under a hundredth wide, the point by its far end
        double[] seen = { -0.016105874f, 0.036471557f, 0.017706065f, -0.021859933f, 0.04056041f, 0.0106228385f,
                          3.8184682E8f, -5.6691885E8f, 7.2992877E8f };
        var p = new double[] { 2.0357637399547493E8, -3.022449804146807E8, 3.891514755310691E8 };
        assertThat(error(p, seen)).isLessThan(1e-6);
    }

    /** A ray that crosses a long thin triangle, anywhere along it, is found on the side of the place that it is on. */
    @Test
    void raysCrossLongThinTriangles() {
        var random = new Random(12);
        for (var length : new float[] { 1e6f, 1e8f, 1e9f }) {
            for (var width : new float[] { 1f, 1e-2f, 1e-3f }) {
                var wrongAlongX = 0;
                var wrongOnALine = 0;
                for (var i = 0; i < 1500; i++) {
                    var u = unit(random);
                    var s = unit(random);
                    var base = new double[] { 10 * random.nextDouble(), 10 * random.nextDouble(), 10 * random.nextDouble() };
                    var t = new double[9];
                    for (var k = 0; k < 3; k++) {
                        t[k] = (float) base[k];
                        t[3 + k] = (float) (base[k] + width * s[k]);
                        t[6 + k] = (float) (base[k] + length * u[k]);
                    }
                    // a place half a unit along x from a point inside the triangle
                    double w = .02 + .96 * random.nextDouble(), v = (1 - w) * (.1 + .8 * random.nextDouble());
                    var p = new double[3];
                    for (var k = 0; k < 3; k++) {
                        p[k] = t[k] + v * (t[3 + k] - t[k]) + w * (t[6 + k] - t[k]);
                    }
                    p[0] += random.nextBoolean() ? .5 : -.5;
                    var turned = turned(t, i);
                    var truth = crossesAlongX(turned, p);
                    if (Tris.crossingAlongX(turned, p) != truth) {
                        wrongAlongX++;
                    }
                    var on = Tris.crossing(turned, p, new double[] { 1, 0, 0 });
                    if ((on != null && on.depth() > 0 ? on.sign() : 0) != truth) {
                        wrongOnALine++;
                    }
                }
                assertThat(wrongAlongX).as("along x, length %s width %s", length, width).isZero();
                assertThat(wrongOnALine).as("on a line, length %s width %s", length, width).isZero();
            }
        }
    }

    /**
     * No area: two corners in one place, all three, or three on a line. Among the lines are ones whose corners are so
     * unlike in size that the differences between them are rounded, so that the normal worked out is not nothing though
     * the triangle's is. A triangle whose normal is next to nothing beside its sides is taken by its sides too: the one
     * seen at the end is three float corners all but on a line, where the foot in its plane is 1.9 off.
     */
    @Test
    void trianglesOfNoArea() {
        var random = new Random(21);
        var worst = 0.0;
        for (var i = 0; i < 20000; i++) {
            var line = new int[] { 1 + random.nextInt(7), 1 + random.nextInt(7), 1 + random.nextInt(7) };
            var t = new double[9];
            var far = 0.0;
            for (var corner = 0; corner < 3; corner++) {
                var along = (1 + random.nextInt(7)) * Math.scalb(1.0, random.nextInt(3) == 0 ? 50 + random.nextInt(12)
                                                                                           : random.nextInt(3));
                far = Math.max(far, along);
                for (var k = 0; k < 3; k++) {
                    t[3 * corner + k] = (float) (along * line[k]);
                }
            }
            if (i % 5 == 1) {
                System.arraycopy(t, 0, t, 3, 3);
            } else if (i % 25 == 2) {
                System.arraycopy(t, 0, t, 3, 3);
                System.arraycopy(t, 0, t, 6, 3);
            }
            var p = new double[3];
            for (var k = 0; k < 3; k++) {
                p[k] = 40 * random.nextDouble() - 5;
            }
            worst = Math.max(worst, error(p, turned(t, i)));
        }
        assertThat(worst).isLessThan(1e-9);
        double[] seen = { 2.0077430215540736E16, -2.150281819193344E16, -2.251799813685248E16,
                          -1.606194417243259E17, 1.7202254553546752E17, 1.8014398509481984E17, 71.32936096191406,
                          -76.39335632324219, -80.0 };
        var p = new double[] { -67.39154873119489, 65.10736528715869, 68.05289282193738 };
        assertThat(error(p, seen)).isLessThan(1e-9);
    }

    /** Triangles of every shape in a small box, among them ones of no area, with the point anywhere about. */
    @Test
    void ordinaryTriangles() {
        var random = new Random(3);
        var worst = 0.0;
        for (var i = 0; i < 6000; i++) {
            var t = new double[9];
            var p = new double[3];
            for (var k = 0; k < 9; k++) {
                t[k] = (float) (4 * random.nextDouble());
            }
            for (var k = 0; k < 3; k++) {
                p[k] = 8 * random.nextDouble() - 2;
            }
            if (i % 5 == 1) {
                System.arraycopy(t, 0, t, 3, 3); // two corners in one place
            } else if (i % 5 == 2) {
                for (var k = 0; k < 3; k++) {
                    t[6 + k] = 2 * t[3 + k] - t[k]; // three on a line
                }
            }
            worst = Math.max(worst, error(p, turned(t, i)));
        }
        assertThat(worst).isLessThan(1e-9);
    }

    /** One corner, or two, very far from the rest: the point is not lost in their coordinates. */
    @Test
    void cornersVeryFarOff() {
        var random = new Random(5);
        for (var far : new int[] { 1, 2 }) {
            for (var size : new double[] { 1e7, 1e9, 1e12, 1e15, 1e20, 3e30 }) {
                var worst = 0.0;
                for (var i = 0; i < 1500; i++) {
                    var t = new double[9];
                    var p = new double[3];
                    for (var corner = 0; corner < 3; corner++) {
                        for (var k = 0; k < 3; k++) {
                            var x = corner >= far ? random.nextDouble() * 200 - 100
                                                  : size * (i % 2 == 0 ? 1 + random.nextDouble()
                                                                      : 2 * random.nextDouble() - 1);
                            t[3 * corner + k] = (float) x;
                        }
                    }
                    for (var k = 0; k < 3; k++) {
                        p[k] = random.nextDouble() * 200 - 100;
                    }
                    worst = Math.max(worst, error(p, turned(t, i)));
                }
                assertThat(worst).as("%s corners at %s", far, size).isLessThan(1e-6);
            }
        }
    }

    /** How far off the distance is, as a share of it, or in units where it is less than one. */
    private static double error(double[] p, double[] t) {
        var out = new double[3];
        Tris.closest(p, t, out);
        var truth = exact(p, t);
        return Math.abs(Math.sqrt(Tris.distance2(p, out)) - truth) / Math.max(1, truth);
    }

    /** The corners in one of their six orders, by {@code i}. */
    private static double[] turned(double[] t, int i) {
        var order = new int[][] { { 0, 1, 2 }, { 1, 2, 0 }, { 2, 0, 1 }, { 0, 2, 1 }, { 2, 1, 0 }, { 1, 0, 2 } }[i % 6];
        var turned = new double[9];
        for (var corner = 0; corner < 3; corner++) {
            System.arraycopy(t, 3 * order[corner], turned, 3 * corner, 3);
        }
        return turned;
    }

    private static double[] unit(Random random) {
        var v = new double[] { random.nextGaussian(), random.nextGaussian(), random.nextGaussian() };
        var length = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        return new double[] { v[0] / length, v[1] / length, v[2] / length };
    }

    /** Whether the ray from p along +x goes through the triangle, and which way it faces there, worked out exactly. */
    private static int crossesAlongX(double[] t, double[] point) {
        var p = decimals(point, 0);
        var a = decimals(t, 0);
        var b = decimals(t, 3);
        var c = decimals(t, 6);
        var u = minus(b, a);
        var v = minus(c, a);
        var n = new BigDecimal[] { u[1].multiply(v[2]).subtract(u[2].multiply(v[1])),
                                   u[2].multiply(v[0]).subtract(u[0].multiply(v[2])),
                                   u[0].multiply(v[1]).subtract(u[1].multiply(v[0])) };
        var s = turn(p, a, b);
        if (n[0].signum() == 0 || s == 0 || turn(p, b, c) != s || turn(p, c, a) != s) {
            return 0;
        }
        var ahead = dot(n, minus(a, p)).signum() * n[0].signum();
        return ahead > 0 ? s : 0;
    }

    /** Which way round a and b p is, seen along x. */
    private static int turn(BigDecimal[] p, BigDecimal[] a, BigDecimal[] b) {
        return a[1].subtract(p[1])
                   .multiply(b[2].subtract(p[2]))
                   .subtract(a[2].subtract(p[2]).multiply(b[1].subtract(p[1])))
                   .signum();
    }

    private static double exact(double[] point, double[] t) {
        var p = decimals(point, 0);
        var a = decimals(t, 0);
        var b = decimals(t, 3);
        var c = decimals(t, 6);
        var u = minus(b, a);
        var v = minus(c, a);
        var w = minus(p, a);
        BigDecimal uu = dot(u, u), uv = dot(u, v), vv = dot(v, v), wu = dot(w, u), wv = dot(w, v);
        var det = uu.multiply(vv, PLACES).subtract(uv.multiply(uv, PLACES), PLACES);
        if (det.signum() > 0) {
            var x = vv.multiply(wu, PLACES).subtract(uv.multiply(wv, PLACES), PLACES).divide(det, PLACES);
            var y = uu.multiply(wv, PLACES).subtract(uv.multiply(wu, PLACES), PLACES).divide(det, PLACES);
            if (x.signum() >= 0 && y.signum() >= 0 && x.add(y).compareTo(BigDecimal.ONE) <= 0) {
                return length(minus(w, plus(times(u, x), times(v, y))));
            }
        }
        return Math.min(segment(p, a, b), Math.min(segment(p, b, c), segment(p, c, a)));
    }

    private static double segment(BigDecimal[] p, BigDecimal[] a, BigDecimal[] b) {
        var side = minus(b, a);
        var l = dot(side, side);
        var s = l.signum() == 0 ? BigDecimal.ZERO
                                : dot(minus(p, a), side).divide(l, PLACES).max(BigDecimal.ZERO).min(BigDecimal.ONE);
        return length(minus(minus(p, a), times(side, s)));
    }

    private static BigDecimal[] decimals(double[] t, int at) {
        return new BigDecimal[] { new BigDecimal(t[at]), new BigDecimal(t[at + 1]), new BigDecimal(t[at + 2]) };
    }

    private static BigDecimal[] plus(BigDecimal[] a, BigDecimal[] b) {
        return new BigDecimal[] { a[0].add(b[0], PLACES), a[1].add(b[1], PLACES), a[2].add(b[2], PLACES) };
    }

    private static BigDecimal[] minus(BigDecimal[] a, BigDecimal[] b) {
        return new BigDecimal[] { a[0].subtract(b[0], PLACES), a[1].subtract(b[1], PLACES),
                                  a[2].subtract(b[2], PLACES) };
    }

    private static BigDecimal[] times(BigDecimal[] a, BigDecimal s) {
        return new BigDecimal[] { a[0].multiply(s, PLACES), a[1].multiply(s, PLACES), a[2].multiply(s, PLACES) };
    }

    private static BigDecimal dot(BigDecimal[] a, BigDecimal[] b) {
        return a[0].multiply(b[0], PLACES).add(a[1].multiply(b[1], PLACES), PLACES)
                   .add(a[2].multiply(b[2], PLACES), PLACES);
    }

    private static double length(BigDecimal[] a) {
        return Math.sqrt(dot(a, a).doubleValue());
    }
}
