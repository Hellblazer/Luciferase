// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link Meet} alone, checked in whole numbers by {@link MeetCheck}. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MeetTest {

    /** Corners at distinct places and triangles over them, as {@link Cells} hands them on. */
    record Input(Corners corners, int[][] triangles) {
    }

    /** Triangles over corners drawn by {@code place}; a corner at a place already used is the one there. */
    static Input input(Random r, int corners, int triangles, java.util.function.Supplier<double[]> place) {
        var at = new ArrayList<double[]>();
        var ids = new HashMap<List<Double>, Integer>();
        var drawn = new int[corners];
        for (var i = 0; i < corners; i++) {
            var p = place.get();
            drawn[i] = ids.computeIfAbsent(List.of(p[0] + 0.0, p[1] + 0.0, p[2] + 0.0), k -> {
                at.add(p);
                return at.size() - 1;
            });
        }
        var out = new ArrayList<int[]>();
        var seen = new java.util.HashSet<List<Integer>>();
        for (var i = 0; i < triangles; i++) {
            int a = drawn[r.nextInt(corners)], b = drawn[r.nextInt(corners)], c = drawn[r.nextInt(corners)];
            var key = java.util.stream.Stream.of(a, b, c).sorted().toList();
            if (a != b && b != c && a != c && seen.add(key)) {
                out.add(new int[] { a, b, c });
            }
        }
        return new Input(new Corners(at.toArray(double[][]::new)), out.toArray(int[][]::new));
    }

    static Input kind(String kind, long seed) {
        var r = new Random(seed);
        var corners = 4 + r.nextInt(9);
        var triangles = 2 + r.nextInt(10);
        return switch (kind) {
            // a lattice of a few places: many coplanar overlaps, crossings through corners and along sides
            case "lattice" -> input(r, corners, triangles,
                                    () -> new double[] { r.nextInt(3), r.nextInt(3), r.nextInt(3) });
            // all in one plane
            case "flat" -> input(r, corners, triangles, () -> new double[] { r.nextInt(5), r.nextInt(5), 0 });
            // in general position
            case "random" -> input(r, corners, triangles,
                                   () -> new double[] { r.nextFloat(), r.nextFloat(), r.nextFloat() });
            // corners in one plane as nearly as floats have it
            case "nearplane" -> {
                float a = r.nextFloat() * 2 - 1, b = r.nextFloat() * 2 - 1, c = r.nextFloat();
                yield input(r, corners, triangles, () -> {
                    float x = r.nextInt(5) * .3f, y = r.nextInt(5) * .7f;
                    var z = a * x + b * y + c;
                    if (r.nextInt(3) == 0) {
                        z = Math.nextUp(z);
                    }
                    return new double[] { x, y, z };
                });
            }
            default -> throw new IllegalArgumentException(kind);
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "lattice", "flat", "random", "nearplane" })
    void noTwoPiecesMeetButAtCornersAndSidesAndNothingIsLost(String kind) {
        var pieces = 0;
        for (var seed = 0; seed < 300; seed++) {
            var input = kind(kind, seed);
            pieces += MeetCheck.check(input.corners, input.triangles, kind + " seed " + seed);
        }
        assertThat(pieces).as("pieces over %s: an input that is never cut checks nothing", kind).isGreaterThan(300);
    }

    @Test
    void whatTwoTrianglesInOnePlaneBothCoverIsOnePieceThatNamesBoth() {
        var corners = new Corners(new double[][] { { 0, 0, 0 }, { 4, 0, 0 }, { 0, 4, 0 }, { 1, 1, 0 }, { 5, 1, 0 },
                                                   { 1, 5, 0 } });
        var triangles = new int[][] { { 0, 1, 2 }, { 3, 5, 4 } };
        var meet = new Meet(corners, triangles, Budget.forTriangles(2));
        var pieces = meet.cut();
        assertThat(meet.replaced().cardinality()).isEqualTo(2);
        var both = pieces.stream().filter(p -> p.from().size() == 2).toList();
        assertThat(both).isNotEmpty();
        // the second faces the other way
        assertThat(both).allSatisfy(p -> assertThat(p.from()).containsExactly(1, -2));
        MeetCheck.check(new Corners(new double[][] { { 0, 0, 0 }, { 4, 0, 0 }, { 0, 4, 0 }, { 1, 1, 0 }, { 5, 1, 0 },
                                                     { 1, 5, 0 } }), triangles, "two in a plane");
    }

    @Test
    void trianglesThatMeetNothingAreLeftAlone() {
        var corners = new Corners(new double[][] { { 0, 0, 0 }, { 1, 0, 0 }, { 0, 1, 0 }, { 1, 1, 0 }, { 0, 0, 1 } });
        var triangles = new int[][] { { 0, 1, 2 }, { 1, 3, 2 }, { 0, 1, 4 } };
        var meet = new Meet(corners, triangles, Budget.forTriangles(3));
        assertThat(meet.cut()).isEmpty();
        assertThat(meet.replaced().isEmpty()).isTrue();
    }

    /** Which side of a plane a corner is on, against whole-number arithmetic, for corners all but in the plane. */
    @Test
    void sideOfAPlaneIsCertain() {
        var r = new Random(3);
        var near = 0;
        for (var run = 0; run < 20_000; run++) {
            var at = new double[4][3];
            var scale = Math.pow(10, r.nextInt(13) - 6);
            for (var i = 0; i < 3; i++) {
                for (var k = 0; k < 3; k++) {
                    at[i][k] = (float) (r.nextGaussian() * scale);
                }
            }
            double u = r.nextDouble(), v = r.nextDouble();
            for (var k = 0; k < 3; k++) {
                at[3][k] = (float) (at[0][k] + u * (at[1][k] - at[0][k]) + v * (at[2][k] - at[0][k]));
            }
            if (r.nextBoolean()) { // a plane floats hold exactly, and a corner exactly in it
                for (var i = 0; i < 4; i++) {
                    at[i][2] = at[i][0] + at[i][1];
                }
            }
            var places = new ExactPlaces(new Corners(at), new int[][] { { 0, 1, 2 }, { 1, 2, 3 } });
            var exact = sign(at);
            near += exact == 0 ? 1 : 0;
            assertThat(places.side(0, 1, 2, 3)).as("run %d", run).isEqualTo(exact);
        }
        assertThat(near).as("corners exactly in the plane").isGreaterThan(100);
    }

    private static int sign(double[][] at) {
        var d = new BigDecimal[3][3];
        for (var i = 0; i < 3; i++) {
            for (var k = 0; k < 3; k++) {
                d[i][k] = new BigDecimal(at[i + 1][k]).subtract(new BigDecimal(at[0][k]));
            }
        }
        var sum = BigDecimal.ZERO;
        for (var k = 0; k < 3; k++) {
            var u = (k + 1) % 3;
            var w = (k + 2) % 3;
            sum = sum.add(d[0][k].multiply(d[1][u].multiply(d[2][w]).subtract(d[1][w].multiply(d[2][u]))));
        }
        return sum.signum();
    }
}
