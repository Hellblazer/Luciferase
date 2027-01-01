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

    /** Two corners a width apart and one a length from them, the point within a few units of the near ones. */
    @Test
    void longThinTriangles() {
        var random = new Random(9);
        for (var length : new float[] { 1e2f, 1e4f, 1e6f, 1e9f }) {
            for (var width : new float[] { 1f, 1e-2f, 1e-4f }) {
                var worst = 0.0;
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
                    var along = i % 4 == 0 ? random.nextDouble() * Math.min(length, 100) : 0;
                    var p = new double[3];
                    for (var k = 0; k < 3; k++) {
                        p[k] = base[k] + along * u[k] + 4 * random.nextDouble() - 2;
                    }
                    worst = Math.max(worst, error(p, turned(t, i)));
                }
                assertThat(worst).as("length %s width %s", length, width).isLessThan(1e-6);
            }
        }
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
