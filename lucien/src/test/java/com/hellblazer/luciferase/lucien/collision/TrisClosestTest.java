// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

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
     * Two corners close together by the origin, off a line through it by a few of their last places, and the third far
     * along that line, the point on the triangle. The normal of such a needle is sound, but how far its foot is inside
     * each side is not to be had from it: every side is walked as well. Walked by their signs alone, one of some of
     * these came back units off a point lying on it.
     */
    @Test
    void needlesWithThePointOnThem() {
        var random = new Random(477);
        for (var low : new int[] { 26, 30, 36 }) {
            var worst = 0.0;
            for (var i = 0; i < 3000; i++) {
                var d = new double[3];
                for (var k = 0; k < 3; k++) {
                    d[k] = (random.nextBoolean() ? 1 : -1) * (1 + random.nextInt(5));
                }
                var at = Math.scalb(1.0, -low - random.nextInt(4));
                var step = Math.scalb(1.0, -1 - random.nextInt(12));
                var far = (1 + random.nextInt(2048)) / 256.0 * (i % 2 == 0 ? 1 : -1);
                var t = new double[9];
                for (var k = 0; k < 3; k++) {
                    t[k] = (float) (at * d[k]);
                    t[3 + k] = (float) (at * (1 + step) * d[k]);
                    t[6 + k] = (float) (far * d[k]);
                }
                var moved = random.nextInt(3);
                for (var n = random.nextInt(3); n >= 0; n--) {
                    t[moved] = Math.nextUp((float) t[moved]);
                }
                var w = random.nextDouble();
                var v = i % 4 < 2 ? 0 : (1 - w) * random.nextDouble();
                var p = new double[3];
                for (var k = 0; k < 3; k++) {
                    p[k] = t[k] + v * (t[3 + k] - t[k]) + w * (t[6 + k] - t[k]);
                }
                worst = Math.max(worst, error(p, turned(t, i)));
            }
            assertThat(worst).as("near corners about 2^-%s", low).isLessThan(1e-9);
        }
    }

    /**
     * What {@link MeshSolids#distance} says it is wrong by, on triangles and points of many shapes and sizes: ones of one
     * size, needles, and long sides running past a point by a near corner.
     */
    @Test
    void theErrorIsWithinWhatDistanceSays() {
        var random = new Random(14);
        for (var kind = 0; kind < 4; kind++) {
            var beyond = 0.0; // the most a case is over the bound, as a share of the bound
            for (var i = 0; i < 1500; i++) {
                var size = Math.pow(10, 16 * random.nextDouble());
                var u = unit(random);
                var t = new double[9];
                for (var k = 0; k < 9; k++) {
                    t[k] = (float) switch (kind) {
                        case 0 -> size * (2 * random.nextDouble() - 1);
                        case 1 -> (k < 3 ? 0 : k < 6 ? 1 : size) * u[k % 3]
                                  + (2 * random.nextDouble() - 1) * Math.pow(10, -8 * random.nextDouble());
                        case 2 -> k < 6 ? 10 * random.nextDouble() : size * (2 * random.nextDouble() - 1);
                        default -> 60 * (2 * random.nextDouble() - 1);
                    };
                }
                var w = random.nextDouble();
                var v = (1 - w) * random.nextDouble();
                if (kind == 3) { // two corners far off on opposite sides, the point by the third
                    t[4] = (float) -size;
                    t[5] = (float) size;
                    t[7] = (float) size;
                    t[8] = (float) -size;
                    w *= Math.min(1, 40 / size);
                    v = (1 - w) * Math.min(1, 40 / size) * random.nextDouble();
                }
                var away = i % 2 == 0 ? 0 : Math.pow(10, -8 + 12 * random.nextDouble());
                var p = new double[3];
                for (var k = 0; k < 3; k++) {
                    p[k] = t[k] + v * (t[3 + k] - t[k]) + w * (t[6 + k] - t[k]) + away * random.nextGaussian();
                }
                beyond = Math.max(beyond, overTheBound(p, turned(t, i)));
            }
            assertThat(beyond).as("kind %s", kind).isLessThanOrEqualTo(1);
        }
    }

    /** At coordinates near 3e8 it is wrong by their rounding, which is far more than that of the distance. */
    @Test
    void theErrorGoesWithTheCoordinates() {
        var random = new Random(15);
        var most = 0.0;
        for (var i = 0; i < 1500; i++) {
            var t = new double[9];
            for (var k = 0; k < 9; k++) {
                t[k] = (float) (3e8 + 1000 * random.nextDouble());
            }
            var w = random.nextDouble();
            var v = (1 - w) * random.nextDouble();
            var p = new double[3];
            for (var k = 0; k < 3; k++) {
                p[k] = t[k] + v * (t[3 + k] - t[k]) + w * (t[6 + k] - t[k]) + .02 * random.nextDouble();
            }
            var out = new double[3];
            Tris.closest(p, t, out);
            most = Math.max(most, Math.abs(Math.sqrt(Tris.distance2(p, out)) - exact(p, t)));
            assertThat(overTheBound(p, t)).isLessThanOrEqualTo(1);
        }
        assertThat(most).isGreaterThan(1e-9); // a distance of about .01 known to a part in a million or worse
    }

    /**
     * The answer is the least over all the triangles, each worked out in doubles. A triangle with corners far off
     * counts in what the answer may be wrong by wherever it passes about as near as the nearest does: here one 1.01
     * off is worked out as 0.96, and answered though the nearest is 1 off. That is past what the nearest's own size
     * allows, and within 16 last places of the far one's.
     */
    @Test
    void theBoundGoesWithTheLargestCornerOfAnyTriangleThatComesNear() {
        double[] far = { 0x1p50, 0, -0x1p50, 0, 0x1p51, -0x1p51, -0x1p50, -0x1p51, 3 * 0x1p50 };
        double[] near = { 0, 0, 2, 1, 0, 2, 0, 1, 2 };
        var p = new double[] { .5, .25, 1 };
        var data = new TriangleMeshData();
        for (var t : new double[][] { far, near }) {
            var id = new int[3];
            for (var c = 0; c < 3; c++) {
                id[c] = data.addVertex(new Point3f((float) t[3 * c], (float) t[3 * c + 1], (float) t[3 * c + 2]));
            }
            data.addTriangle(id[0], id[1], id[2]);
        }
        assertThat(exact(p, near)).isEqualTo(1);
        var truth = Math.min(exact(p, near), exact(p, far));
        var distance = MeshSolids.of(data).distance(new Point3d(p[0], p[1], p[2]));
        var farPlaces = 16 * 0x1p-52 * 3 * 0x1p50; // 12: the term of the bound that goes with the far one's corners
        assertThat(Math.abs(distance - truth)).isGreaterThan(bound(p, near)).isLessThanOrEqualTo(farPlaces);
    }

    /** A triangle with two corners far off is answered by its sides, units off where it passes the point. */
    @Test
    void aTriangleWithFarCornersIsWithinTheBound() {
        double[] t = { 60.36f, -26.02f, 35.64f, -31.3f, -1e14f, 1e14f, 47.0f, 1e14f, -1e14f };
        var p = new double[] { 43.0f, -26.0f, 25.3f };
        var data = new TriangleMeshData();
        var id = new int[3];
        for (var c = 0; c < 3; c++) {
            id[c] = data.addVertex(new Point3f((float) t[3 * c], (float) t[3 * c + 1], (float) t[3 * c + 2]));
        }
        data.addTriangle(id[0], id[1], id[2]);
        var distance = MeshSolids.of(data).distance(new Point3d(p[0], p[1], p[2]));
        assertThat(exact(p, t)).isCloseTo(5.02, within(.02));
        assertThat(distance).isCloseTo(exact(p, t), within(bound(p, t)));
        // the bound is 141 here, and what is answered is far inside it: by its sides it is nearly 14 off, not more
        assertThat(distance).isBetween(exact(p, t), exact(p, t) + 20);
    }

    /** How far off the distance is, as a share of the most {@link MeshSolids#distance} says it may be. */
    private static double overTheBound(double[] p, double[] t) {
        var out = new double[3];
        Tris.closest(p, t, out);
        return Math.abs(Math.sqrt(Tris.distance2(p, out)) - exact(p, t)) / bound(p, t);
    }

    /** What {@link MeshSolids#distance} says it may be wrong by for one triangle. */
    private static double bound(double[] p, double[] t) {
        var largest = 0.0;
        for (var x : t) {
            largest = Math.max(largest, Math.abs(x));
        }
        for (var x : p) {
            largest = Math.max(largest, Math.abs(x));
        }
        var shortest = Double.MAX_VALUE;
        for (var c = 0; c < 3; c++) {
            var d = (c + 1) % 3;
            var x = t[3 * c] - t[3 * d];
            var y = t[3 * c + 1] - t[3 * d + 1];
            var z = t[3 * c + 2] - t[3 * d + 2];
            shortest = Math.min(shortest, Math.sqrt(x * x + y * y + z * z));
        }
        return Math.max(16 * 0x1p-52 * largest, 1e-12 * shortest);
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

    /**
     * A place beyond a corner, as seen along both the sides from it, is answered by that corner, to the bit. Worked out
     * by way of the plane and the sides instead, one in a few tens is a last place or so off it.
     */
    @Test
    void beyondACornerIsThatCorner() {
        var random = new Random(1);
        var beyond = 0;
        for (var i = 0; i < 20_000; i++) {
            var t = new double[9];
            for (var k = 0; k < 9; k++) {
                t[k] = (float) (4 * random.nextDouble());
            }
            var normal = Tris.cross(new double[] { t[3] - t[0], t[4] - t[1], t[5] - t[2] },
                                    new double[] { t[6] - t[0], t[7] - t[1], t[8] - t[2] });
            var corner = 3 * random.nextInt(3);
            var off = random.nextInt(21) - 10;
            var p = new double[3];
            for (var k = 0; k < 3; k++) {
                p[k] = t[corner + k] + off * normal[k] / Math.sqrt(Tris.dot(normal, normal));
            }
            var a = Tris.nearest(p, t);
            if (!beyond(p, t, a, (a + 3) % 9) || !beyond(p, t, a, (a + 6) % 9)) {
                continue;
            }
            beyond++;
            var out = new double[3];
            Tris.closest(p, t, out);
            assertThat(out).as("case %s", i).containsExactly(t[a], t[a + 1], t[a + 2]);
        }
        assertThat(beyond).as("places beyond a corner").isGreaterThan(1_000);
    }

    /** Whether p is not past the corner at {@code a} towards the one at {@code b}. */
    private static boolean beyond(double[] p, double[] t, int a, int b) {
        return (p[0] - t[a]) * (t[b] - t[a]) + (p[1] - t[a + 1]) * (t[b + 1] - t[a + 1])
               + (p[2] - t[a + 2]) * (t[b + 2] - t[a + 2]) <= 0;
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
