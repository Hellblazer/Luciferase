// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A ball, or a cube, with one corner pulled out along its own direction, by factors up to the end of floats. It stays a
 * simple closed surface, and what is inside it is held to a parity cast worked out exactly.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FarCornerTest {

    private static final int STACKS = 12;
    private static final int SLICES = 20;

    /** A cast from a place to a triangle's crossing is worked out from its near corners, not lost in its far one. */
    @Test
    void aRayCrossesATriangleWithAFarCornerWhereItDoes() {
        var random = new Random(8);
        for (var size : new double[] { 1e9, 1e12, 1e15, 1e20, 1e30 }) {
            var wrongAlongX = 0;
            var wrongOnALine = 0;
            for (var i = 0; i < 2000; i++) {
                var t = new double[9];
                for (var corner = 0; corner < 3; corner++) {
                    for (var k = 0; k < 3; k++) {
                        t[3 * corner + k] = (float) (corner == 0 ? size * (2 * random.nextDouble() - 1)
                                                                 : 100 * random.nextDouble() - 50);
                    }
                }
                // a place a little off a point of the triangle near its near side, along x
                double u = .45 * random.nextDouble() + .02, w = .45 * random.nextDouble() + .02;
                var p = new double[3];
                for (var k = 0; k < 3; k++) {
                    p[k] = t[3 + k] + u * (t[6 + k] - t[3 + k]) + w * 1e-3 * (t[k] - t[3 + k]) / size * 50;
                }
                p[0] += random.nextBoolean() ? .5 : -.5;
                var turned = turned(t, i);
                var truth = crossesAlongX(decimals(turned), p);
                if (Tris.crossingAlongX(turned, p) != truth) {
                    wrongAlongX++;
                }
                var on = Tris.crossing(turned, p, new double[] { 1, 0, 0 });
                if ((on != null && on.depth() > 0 ? on.sign() : 0) != truth) {
                    wrongOnALine++;
                }
            }
            assertThat(wrongAlongX).as("crossings along x, far corner at %s", size).isZero();
            assertThat(wrongOnALine).as("crossings of a line, far corner at %s", size).isZero();
        }
    }

    /**
     * The solid is still there and no bigger, at the origin and far from it, where a corner's last place is 1/16. Three
     * things lost it: one allowance for rounding for a whole body, taken from its worst triangle; a triangle taken as
     * flat for being thin beside its length; and casts worked out from a far corner.
     */
    @Test
    void aBallWithOneCornerFarOffKeepsItsInside() {
        var random = new Random(4);
        var corners = (STACKS - 1) * SLICES + 2;
        var chosen = new int[] { 0, 2 + random.nextInt(corners - 2), 2 + random.nextInt(corners - 2),
                                 2 + random.nextInt(corners - 2) };
        for (var centre : new float[] { 0, 1e6f }) {
            for (var factor : new double[] { 3e7, 1e8, 1e11, 1e13, 1e17, 1e30 }) {
                var wrong = 0;
                var held = 0;
                for (var which : chosen) {
                    var counted = held(ball(which, factor, centre, STACKS, SLICES), centre);
                    held += counted[0];
                    wrong += counted[1];
                }
                assertThat(held).as("places inside, factor %s about %s", factor, centre).isGreaterThan(40);
                assertThat(wrong).as("places read wrong, factor %s about %s", factor, centre).isZero();
            }
        }
    }

    /**
     * The same on a ball of some ten thousand triangles. Telling it from a sheet took every face against every other,
     * under an allowance nothing could meet, and so more steps than the build has.
     */
    @Test
    void aFineBallWithOneCornerFarOffKeepsItsInside() {
        var random = new Random(4);
        for (var k = 0; k < 4; k++) {
            var which = 2 + random.nextInt(49 * 100);
            var solids = MeshSolids.of(ball(which, 3e7, 0, 50, 100));
            assertThat(solids.fallback()).as("corner %s", which).isEqualTo(MeshSolids.Fallback.NONE);
            assertThat(solids.inside(new Point3d(1, 2, 3))).as("corner %s", which).isTrue();
        }
    }

    /** Twelve triangles, of which as many as half run out to the far corner. */
    @Test
    void aCubeWithOneCornerFarOffKeepsItsInside() {
        for (var factor : new double[] { 1e8, 1e13, 1e30 }) {
            for (var which = 0; which < 8; which++) {
                var counted = held(cube(which, factor), 0);
                assertThat(counted[0]).as("places inside, corner %s at %s", which, factor).isGreaterThan(10);
                assertThat(counted[1]).as("places read wrong, corner %s at %s", which, factor).isZero();
            }
        }
    }

    /**
     * Four triangles, three of them out to the far corner, or, with two corners far, all four: the allowance for one
     * cannot be found by looking at how the others are off, when most are.
     */
    @Test
    void aTetrahedronWithMostFacesAtAFarCornerKeepsItsInside() {
        var at = List.of(new float[] { -20, -20, -20 }, new float[] { 30, 0, 0 }, new float[] { 0, 30, 0 },
                         new float[] { 1, 1, 1 });
        var faces = List.of(new int[] { 0, 2, 1 }, new int[] { 0, 1, 3 }, new int[] { 1, 2, 3 }, new int[] { 2, 0, 3 });
        for (var factor : new float[] { 1e8f, 1e13f, 1e20f, 1e30f }) {
            for (var two : new boolean[] { false, true }) {
                var data = new TriangleMeshData();
                for (var i = 0; i < at.size(); i++) {
                    var c = at.get(i);
                    var f = i == 3 || two && i == 1 ? factor : 1;
                    data.addVertex(new Point3f(c[0] * f, c[1] * f, c[2] * f));
                }
                faces.forEach(f -> data.addTriangle(f[0], f[1], f[2]));
                var counted = held(data, 0, 600);
                assertThat(counted[0]).as("places inside, %s corners at %s", two ? 2 : 1, factor).isGreaterThan(2);
                assertThat(counted[1]).as("places read wrong, %s corners at %s", two ? 2 : 1, factor).isZero();
            }
        }
    }

    /**
     * A tilted square and, from a far corner in the same plane, a cone to its rim: all of it one flat thing, out of the
     * plane by no more than its corners are rounded. The finer test, which this far corner sends it to, finds no depth
     * in it either.
     */
    @Test
    void aFlatThingWithOneCornerFarOffHoldsNothing() {
        for (var far : new double[] { 1e4, 1e7, 1e10 }) {
            var at = new ArrayList<Point3f>();
            var n = 4;
            for (var i = 0; i <= n; i++) {
                for (var j = 0; j <= n; j++) {
                    at.add(onThePlane(i * 2.5, j * 2.5));
                }
            }
            at.add(onThePlane(far, 1.3 * far));
            var apex = at.size() - 1;
            var data = new TriangleMeshData();
            at.forEach(data::addVertex);
            for (var i = 0; i < n; i++) {
                for (var j = 0; j < n; j++) {
                    var a = i * (n + 1) + j;
                    data.addTriangle(a, a + n + 1, a + n + 2);
                    data.addTriangle(a, a + n + 2, a + 1);
                }
            }
            for (var i = 0; i < n; i++) {
                data.addTriangle(apex, (i + 1) * (n + 1), i * (n + 1));
                data.addTriangle(apex, i * (n + 1) + n, (i + 1) * (n + 1) + n);
                data.addTriangle(apex, i, i + 1);
                data.addTriangle(apex, n * (n + 1) + i + 1, n * (n + 1) + i);
            }
            var solids = MeshSolids.of(data);
            assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
            assertThat(solids.solids()).as("far corner at %s", far).isZero();
        }
    }

    /**
     * With a corner far off, each face is allowed its own rounding where a line crosses it, and a gap has to be wider
     * than the allowance of both the faces it lies between. Here the faces over the gap are at x = 16 and beyond, where a
     * last place is twice what it is just under 16, where the faces below it are. The gap of one such last place is
     * within what the upper faces allow, whichever way a line comes, though not within what the lower ones do.
     */
    @Test
    void aGapWithinTheRoundingOfOneOfItsFacesIsNone() {
        var under = Math.nextDown(Math.nextDown(16f));
        var one = Math.nextUp(16f);
        var three = Math.nextUp(Math.nextUp(one));
        assertThat(pillow(under, one, 1e4f).solids()).isZero();
        assertThat(pillow(under, three, 1e4f).solids()).isEqualTo(1);
    }

    /**
     * Where floats are far finer than the mesh is large, faces are still no thinner apart than a part in 1e12 of it: the
     * crossings of lines are no better known than that.
     */
    @Test
    void aGapFarUnderThePrecisionOfTheCrossingsIsNone() {
        for (var far : new float[] { 7, 1e4f }) {
            assertThat(tent(1e-13f, far).solids()).as("far corner at %s", far).isZero();
            assertThat(tent(1e-15f, far).solids()).as("far corner at %s", far).isZero();
            assertThat(tent(1e-9f, far).solids()).as("far corner at %s", far).isEqualTo(1);
        }
    }

    /**
     * Three sides of a tetrahedron, the corners of the fourth side's neighbour so far off that it is a line to within
     * their rounding: nothing is left between the other two to hold anything.
     */
    @Test
    void aFaceThatIsALineToWithinItsRoundingHoldsNothing() {
        var data = new TriangleMeshData();
        data.addVertex(new Point3f(1, -1, Math.nextUp(1f)));
        data.addVertex(new Point3f(1e-20f, 3e38f, 0));
        data.addVertex(new Point3f(Float.MIN_VALUE, 0, 0));
        data.addVertex(new Point3f(1e20f, -3e38f, 0));
        data.addTriangle(2, 3, 1);
        data.addTriangle(2, 0, 3);
        data.addTriangle(1, 0, 2);
        var solids = MeshSolids.of(data);
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(solids.solids()).isZero();
    }

    /**
     * Two fans over one four-sided rim at x = {@code rim}, one about a middle at x = {@code over} and one about a middle
     * in the plane of the rim; the third corner of the rim is {@code far} off along both y and z.
     */
    private static MeshSolids pillow(float rim, float over, float far) {
        var data = new TriangleMeshData();
        var corners = new int[4];
        float[][] at = { { 0, 0 }, { 10, 0 }, { far, far }, { 0, 10 } };
        for (var i = 0; i < at.length; i++) {
            corners[i] = data.addVertex(new Point3f(rim, at[i][0], at[i][1]));
        }
        var above = data.addVertex(new Point3f(over, 5, 5));
        var below = data.addVertex(new Point3f(rim, 5, 5));
        for (var i = 0; i < at.length; i++) {
            var j = (i + 1) % at.length;
            data.addTriangle(above, corners[i], corners[j]);
            data.addTriangle(corners[j], corners[i], below);
        }
        return MeshSolids.of(data);
    }

    /** The same over a rim at y = 0, the upper middle {@code up} above it. */
    private static MeshSolids tent(float up, float far) {
        var data = new TriangleMeshData();
        var corners = new int[4];
        float[][] at = { { 0, 0 }, { 10, 0 }, { far, far }, { 0, 10 } };
        for (var i = 0; i < at.length; i++) {
            corners[i] = data.addVertex(new Point3f(at[i][0], 0, at[i][1]));
        }
        var above = data.addVertex(new Point3f(5, up, 5));
        var below = data.addVertex(new Point3f(5, 0, 5));
        for (var i = 0; i < at.length; i++) {
            var j = (i + 1) % at.length;
            data.addTriangle(above, corners[j], corners[i]);
            data.addTriangle(corners[i], corners[j], below);
        }
        return MeshSolids.of(data);
    }

    /**
     * An open surface with one corner of its rim drawn far off encloses nothing. The sides that run to that corner are
     * known by its rounding, which is wider than the surface is; matched by that, the corners beside an opening are taken
     * for one and it is welded shut.
     */
    @Test
    void anOpenSurfaceWithOneCornerFarOffHoldsNothing() {
        for (var shape : new String[] { "bowl", "saddle", "roof", "tent" }) {
            for (var far : new float[] { 1e7f, 3e7f, 1e8f, 1e20f }) {
                for (var n : new int[] { 8, 32 }) {
                    for (var doubled : new boolean[] { false, true }) {
                        var solids = MeshSolids.of(openSurface(shape, n, far, doubled));
                        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
                        assertThat(solids.solids()).as("%s %s, far %s, double %s", shape, n, far, doubled).isZero();
                    }
                }
            }
        }
    }

    /** A grid of n by n squares over 100 by 100, bent to the shape, one way round or both, a rim corner drawn out. */
    private static TriangleMeshData openSurface(String shape, int n, float far, boolean doubled) {
        var data = new TriangleMeshData();
        var id = new int[n + 1][n + 1];
        for (var i = 0; i <= n; i++) {
            for (var j = 0; j <= n; j++) {
                float x = 100f * i / n - 50, z = 100f * j / n - 50;
                var y = switch (shape) {
                    case "saddle" -> (float) (1e-3 * (x * x - z * z));
                    case "roof" -> 5 - Math.abs(x) / 10;
                    case "tent" -> 5 - (Math.abs(x) + Math.abs(z)) / 10;
                    default -> (float) (1e-3 * (x * x + z * z));
                };
                if (i == n && j == n / 2) {
                    x = 50 * far;
                    y = 0;
                    z = 0;
                }
                id[i][j] = data.addVertex(new Point3f(x, y, z));
            }
        }
        for (var i = 0; i < n; i++) {
            for (var j = 0; j < n; j++) {
                int a = id[i][j], b = id[i + 1][j], c = id[i + 1][j + 1], d = id[i][j + 1];
                data.addTriangle(a, b, c);
                data.addTriangle(a, c, d);
                if (doubled) {
                    data.addTriangle(a, c, b);
                    data.addTriangle(a, d, c);
                }
            }
        }
        return data;
    }

    private static Point3f onThePlane(double x, double y) {
        return new Point3f((float) x, (float) y, (float) (.3 * x + .7 * y + 1));
    }

    /** Of sixty places about the centre, how many are inside the mesh, and how many of all are read wrong. */
    private static int[] held(TriangleMeshData data, float centre) {
        return held(data, centre, 60);
    }

    /** As {@link #held(TriangleMeshData, float)}, of {@code many} places. */
    private static int[] held(TriangleMeshData data, float centre, int many) {
        var faces = new ArrayList<BigDecimal[][]>();
        for (var face : data.getTriangles()) {
            faces.add(new BigDecimal[][] { decimals(data.getVertex(face.v0)), decimals(data.getVertex(face.v1)),
                                           decimals(data.getVertex(face.v2)) });
        }
        var solids = MeshSolids.of(data);
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        var places = new Random(11);
        var held = 0;
        var wrong = 0;
        for (var i = 0; i < many; i++) {
            var p = new double[] { centre + 90 * places.nextDouble() - 45, centre + 90 * places.nextDouble() - 45,
                                   centre + 90 * places.nextDouble() - 45 };
            var count = 0;
            for (var face : faces) {
                count += Math.abs(crossesAlongX(face, p));
            }
            var truth = count % 2 == 1;
            if (truth) {
                held++;
            }
            if (solids.inside(new Point3d(p[0], p[1], p[2])) != truth) {
                wrong++;
            }
        }
        return new int[] { held, wrong };
    }

    private static TriangleMeshData ball(int which, double factor, float centre, int stacks, int slices) {
        var at = new ArrayList<Point3f>();
        at.add(new Point3f(0, 0, 50));
        at.add(new Point3f(0, 0, -50));
        for (var j = 1; j < stacks; j++) {
            var down = Math.PI * j / stacks;
            for (var i = 0; i < slices; i++) {
                var round = 2 * Math.PI * i / slices;
                at.add(new Point3f((float) (50 * Math.sin(down) * Math.cos(round)),
                                   (float) (50 * Math.sin(down) * Math.sin(round)), (float) (50 * Math.cos(down))));
            }
        }
        var faces = new ArrayList<int[]>();
        for (var i = 0; i < slices; i++) {
            var next = (i + 1) % slices;
            faces.add(new int[] { 0, 2 + i, 2 + next });
            faces.add(new int[] { 1, 2 + (stacks - 2) * slices + next, 2 + (stacks - 2) * slices + i });
            for (var j = 0; j < stacks - 2; j++) {
                int a = 2 + j * slices + i, b = 2 + j * slices + next;
                faces.add(new int[] { a, a + slices, b + slices });
                faces.add(new int[] { a, b + slices, b });
            }
        }
        return mesh(at, faces, which, factor, centre);
    }

    private static TriangleMeshData cube(int which, double factor) {
        var at = new ArrayList<Point3f>();
        for (var i = 0; i < 8; i++) {
            at.add(new Point3f((i & 1) == 0 ? -40 : 40, (i & 2) == 0 ? -40 : 40, (i & 4) == 0 ? -40 : 40));
        }
        var faces = new ArrayList<int[]>();
        for (var q : new int[][] { { 0, 2, 3, 1 }, { 4, 5, 7, 6 }, { 0, 1, 5, 4 }, { 2, 6, 7, 3 }, { 0, 4, 6, 2 },
                                   { 1, 3, 7, 5 } }) {
            faces.add(new int[] { q[0], q[1], q[2] });
            faces.add(new int[] { q[0], q[2], q[3] });
        }
        return mesh(at, faces, which, factor, 0);
    }

    /** The mesh about {@code centre}, its corner {@code which} first pulled out by {@code factor}. */
    private static TriangleMeshData mesh(List<Point3f> at, List<int[]> faces, int which, double factor, float centre) {
        at.get(which).scale((float) factor);
        var data = new TriangleMeshData();
        for (var p : at) {
            data.addVertex(new Point3f(p.x + centre, p.y + centre, p.z + centre));
        }
        faces.forEach(f -> data.addTriangle(f[0], f[1], f[2]));
        return data;
    }

    /**
     * A sphere as a generator makes it has a corner of its own at each pole for every slice, and the pole it reaches
     * through sin(pi) is a ring of corners some 1e-16 of the radius across. Resting on the origin, those are far closer
     * to one another than the last places of anything else there. It is closed and solid.
     */
    @Test
    void aRestingSphereWithUnmergedPoleCornersIsSolid() {
        for (var radius : new double[] { .5, 1, 20 }) {
            for (var slices : new int[] { 8, 24 }) {
                var solids = MeshSolids.of(restingSphere(radius, slices));
                var as = "radius " + radius + ", " + slices + " slices";
                assertThat(solids.fallback()).as(as).isEqualTo(MeshSolids.Fallback.NONE);
                assertThat(solids.solids()).as(as).isEqualTo(1);
                assertThat(solids.inside(new Point3d(0, radius, 0))).as(as).isTrue();
                assertThat(solids.inside(new Point3d(0, 2.5 * radius, 0))).as(as).isFalse();
            }
        }
    }

    private static TriangleMeshData restingSphere(double radius, int slices) {
        var stacks = Math.max(4, slices / 2);
        var data = new TriangleMeshData();
        var id = new int[stacks + 1][slices + 1];
        for (var i = 0; i <= stacks; i++) {
            var down = Math.PI * i / stacks;
            for (var j = 0; j <= slices; j++) {
                var round = 2 * Math.PI * j / slices;
                id[i][j] = data.addVertex(new Point3f((float) (radius * Math.sin(down) * Math.cos(round)),
                                                      (float) (radius * Math.cos(down) + radius),
                                                      (float) (radius * Math.sin(down) * Math.sin(round))));
            }
        }
        for (var i = 0; i < stacks; i++) {
            for (var j = 0; j < slices; j++) {
                data.addTriangle(id[i][j], id[i + 1][j], id[i + 1][j + 1]);
                data.addTriangle(id[i][j], id[i + 1][j + 1], id[i][j + 1]);
            }
        }
        return data;
    }

    /**
     * A closed beam, one long edge through the origin, split there twice by both faces that share it, each face working
     * its points out in float from its own end. The two do not land on the same floats: they are some rounding steps of
     * the beam's length apart, which near the origin is far more than the last places of the corners themselves. They are
     * to be matched.
     */
    @Test
    void aBeamSplitBesideTheOriginByEachFaceForItselfIsSolid() {
        var length = 10f;
        var across = 1f;
        var lost = new ArrayList<Integer>();
        for (var seed = 0; seed < 40; seed++) {
            var random = new Random(seed * 131L + 7);
            var u = direction(random);
            var v = direction(random);
            var dot = u[0] * v[0] + u[1] * v[1] + u[2] * v[2];
            for (var k = 0; k < 3; k++) {
                v[k] -= dot * u[k];
            }
            var long2 = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
            for (var k = 0; k < 3; k++) {
                v[k] /= long2;
            }
            var q = new double[] { u[1] * v[2] - u[2] * v[1], u[2] * v[0] - u[0] * v[2], u[0] * v[1] - u[1] * v[0] };
            var where = .2 + .6 * random.nextDouble();
            var ends = new float[4][2][3];
            for (var e = 0; e < 4; e++) {
                for (var end = 0; end < 2; end++) {
                    for (var k = 0; k < 3; k++) {
                        ends[e][end][k] = (float) (u[k] * length * (end - where)
                                                   + v[k] * (e == 1 || e == 2 ? across : 0)
                                                   + q[k] * (e >= 2 ? across : 0));
                    }
                }
            }
            var first = (float) where;
            var second = (float) (where + 1e-4 * (1 + random.nextDouble()));
            var data = new TriangleMeshData();
            var ids = new HashMap<List<Float>, Integer>();
            Function<float[], Integer> id = p -> ids.computeIfAbsent(List.of(p[0], p[1], p[2]),
                                                                     x -> data.addVertex(new Point3f(p)));
            var c = new int[4][2];
            for (var e = 0; e < 4; e++) {
                for (var end = 0; end < 2; end++) {
                    c[e][end] = id.apply(ends[e][end]);
                }
            }
            var back = new float[][] { ends[0][1], ends[0][0] };
            int a0 = id.apply(between(ends[0], first)), a1 = id.apply(between(ends[0], second));
            int b0 = id.apply(between(back, 1 - first)), b1 = id.apply(between(back, 1 - second));
            var faces = new ArrayList<int[]>(List.of(
            new int[] { c[0][0], a0, c[1][1] }, new int[] { a0, a1, c[1][1] }, new int[] { a1, c[0][1], c[1][1] },
            new int[] { c[0][0], c[1][1], c[1][0] }, new int[] { b0, c[0][0], c[3][1] },
            new int[] { b1, b0, c[3][1] }, new int[] { c[0][1], b1, c[3][1] }, new int[] { c[3][1], c[0][0], c[3][0] },
            new int[] { c[0][0], c[2][0], c[1][0] }, new int[] { c[0][0], c[3][0], c[2][0] },
            new int[] { c[0][1], c[1][1], c[2][1] }, new int[] { c[0][1], c[2][1], c[3][1] }));
            for (var f = 1; f < 3; f++) {
                faces.add(new int[] { c[f][0], c[f][1], c[f + 1][1] });
                faces.add(new int[] { c[f][0], c[f + 1][1], c[f + 1][0] });
            }
            faces.forEach(f -> data.addTriangle(f[0], f[1], f[2]));

            var solids = MeshSolids.of(data);
            var along = length * (.5 - where);
            var middle = new Point3d(u[0] * along + (v[0] + q[0]) * across / 2,
                                     u[1] * along + (v[1] + q[1]) * across / 2,
                                     u[2] * along + (v[2] + q[2]) * across / 2);
            if (solids.fallback() != MeshSolids.Fallback.NONE || !solids.inside(middle)) {
                lost.add(seed);
            }
        }
        assertThat(lost).as("seeds of 40 whose beam does not read solid").isEmpty();
    }

    private static double[] direction(Random random) {
        var d = new double[] { random.nextGaussian(), random.nextGaussian(), random.nextGaussian() };
        var length = Math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]);
        return new double[] { d[0] / length, d[1] / length, d[2] / length };
    }

    private static float[] between(float[][] ends, float t) {
        var p = new float[3];
        for (var k = 0; k < 3; k++) {
            p[k] = ends[0][k] + (ends[1][k] - ends[0][k]) * t;
        }
        return p;
    }

    /**
     * A thin closed slab with a rim corner of each face drawn far off in its own plane. The sides at the far corner are
     * flat to within their rounding, and the hole they leave is closed only by matching corners of the top rim with those
     * of the bottom one, the thickness apart: up to about 0.3 of the rim's spacing here.
     */
    @Test
    void aSlabWithARimCornerFarOffKeepsItsInside() {
        slabKeepsItsInside(8, 100_000, 1e18f);
        slabKeepsItsInside(8, 4_000_000, 1e20f);
        slabKeepsItsInside(32, 100_000, 1e16f);
        slabKeepsItsInside(32, 4_000_000, 1e16f);
    }

    private static void slabKeepsItsInside(int n, int steps, float far) {
        var below = 2f;
        var above = below;
        for (var i = 0; i < steps; i++) {
            above = Math.nextUp(above);
        }
        var data = new TriangleMeshData();
        var id = new int[2][n + 1][n + 1];
        for (var s = 0; s < 2; s++) {
            for (var i = 0; i <= n; i++) {
                for (var j = 0; j <= n; j++) {
                    var x = i == n && j == n / 2 ? 100 * far : 100f * i / n;
                    id[s][i][j] = data.addVertex(new Point3f(x, s == 0 ? below : above, 100f * j / n));
                }
            }
        }
        for (var s = 0; s < 2; s++) {
            for (var i = 0; i < n; i++) {
                for (var j = 0; j < n; j++) {
                    int p = id[s][i][j], q = id[s][i + 1][j], e = id[s][i + 1][j + 1], f = id[s][i][j + 1];
                    data.addTriangle(p, s == 1 ? e : q, s == 1 ? q : e);
                    data.addTriangle(p, s == 1 ? f : e, s == 1 ? e : f);
                }
            }
        }
        for (var i = 0; i < n; i++) {
            for (var side : new int[][] { { i, 0, i + 1, 0 }, { i + 1, n, i, n }, { n, i, n, i + 1 },
                                          { 0, i + 1, 0, i } }) {
                int p = id[0][side[0]][side[1]], q = id[0][side[2]][side[3]];
                int e = id[1][side[2]][side[3]], f = id[1][side[0]][side[1]];
                data.addTriangle(p, f, e);
                data.addTriangle(p, e, q);
            }
        }
        var solids = MeshSolids.of(data);
        var as = n + " squares a side, " + steps + " steps thick, far " + far;
        var thick = (double) above - below;
        var random = new Random(2);
        var within = 0;
        var beside = 0;
        for (var k = 0; k < 100; k++) {
            double x = 5 + 40 * random.nextDouble(), z = 5 + 90 * random.nextDouble();
            if (solids.inside(new Point3d(x, below + thick / 2, z))) {
                within++;
            }
            if (solids.inside(new Point3d(x, below - 2 * thick, z)) || solids.inside(new Point3d(x, above + 2 * thick, z))) {
                beside++;
            }
        }
        assertThat(solids.fallback()).as(as).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(within).as("places of 100 inside, %s", as).isEqualTo(100);
        assertThat(beside).as("places beside that read inside, %s", as).isZero();
    }

    /**
     * A tetrahedron short of a face, one corner pulled out to 1e7 times as far off. The hole is filled: the corners near
     * the origin are 50 apart, and are not taken for one by a share of the size of the surface about them.
     */
    @Test
    void aTetrahedronShortOfAFaceWithOneCornerFarOffIsFilled() {
        float[][] at = { { -2e8f, -2e8f, -2e8f }, { 30, 0, 0 }, { 0, 30, 0 }, { 1, 1, 1 } };
        var data = new TriangleMeshData();
        for (var c : at) {
            data.addVertex(new Point3f(c));
        }
        data.addTriangle(0, 1, 3);
        data.addTriangle(1, 2, 3);
        data.addTriangle(2, 0, 3);
        var solids = MeshSolids.of(data);
        assertThat(solids.fallback()).isEqualTo(MeshSolids.Fallback.NONE);
        assertThat(solids.solids()).isEqualTo(1);
    }

    private static double[] turned(double[] t, int i) {
        var order = new int[][] { { 0, 1, 2 }, { 1, 2, 0 }, { 2, 0, 1 }, { 0, 2, 1 }, { 2, 1, 0 }, { 1, 0, 2 } }[i % 6];
        var turned = new double[9];
        for (var corner = 0; corner < 3; corner++) {
            System.arraycopy(t, 3 * order[corner], turned, 3 * corner, 3);
        }
        return turned;
    }

    private static BigDecimal[] decimals(Point3f p) {
        return new BigDecimal[] { new BigDecimal(p.x), new BigDecimal(p.y), new BigDecimal(p.z) };
    }

    private static BigDecimal[][] decimals(double[] t) {
        var corners = new ArrayList<BigDecimal[]>(3);
        for (var c = 0; c < 3; c++) {
            corners.add(new BigDecimal[] { new BigDecimal(t[3 * c]), new BigDecimal(t[3 * c + 1]),
                                           new BigDecimal(t[3 * c + 2]) });
        }
        return corners.toArray(BigDecimal[][]::new);
    }

    /**
     * 1 or -1 as the triangle faces along or against +x where the ray from p crosses it, else 0. The places the tests
     * take are on no side's line, seen along x.
     */
    private static int crossesAlongX(BigDecimal[][] t, double[] point) {
        var p = new BigDecimal[] { new BigDecimal(point[0]), new BigDecimal(point[1]), new BigDecimal(point[2]) };
        var sides = new ArrayList<Integer>(3);
        for (var e = 0; e < 3; e++) {
            var a = t[e];
            var b = t[(e + 1) % 3];
            sides.add(a[1].subtract(p[1]).multiply(b[2].subtract(p[2]))
                          .compareTo(a[2].subtract(p[2]).multiply(b[1].subtract(p[1]))));
        }
        var s = Integer.signum(sides.get(0));
        if (s == 0 || Integer.signum(sides.get(1)) != s || Integer.signum(sides.get(2)) != s) {
            return 0;
        }
        var u = new BigDecimal[3];
        var w = new BigDecimal[3];
        var q = new BigDecimal[3];
        for (var k = 0; k < 3; k++) {
            u[k] = t[1][k].subtract(t[0][k]);
            w[k] = t[2][k].subtract(t[0][k]);
            q[k] = p[k].subtract(t[0][k]);
        }
        var nx = u[1].multiply(w[2]).subtract(u[2].multiply(w[1]));
        var ny = u[2].multiply(w[0]).subtract(u[0].multiply(w[2]));
        var nz = u[0].multiply(w[1]).subtract(u[1].multiply(w[0]));
        var off = nx.multiply(q[0]).add(ny.multiply(q[1])).add(nz.multiply(q[2]));
        // the crossing is ahead of p when p is on the side of the plane that the ray leaves
        return off.signum() * nx.signum() < 0 ? s : 0;
    }
}
