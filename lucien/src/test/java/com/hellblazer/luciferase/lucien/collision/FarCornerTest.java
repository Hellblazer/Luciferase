// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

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
