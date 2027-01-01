// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import javax.vecmath.Matrix3d;
import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Quat4d;
import javax.vecmath.Quat4f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Predicate;

/**
 * Meshes for {@link MeshSolids}, each with what it encloses known from how it was built, never from the code under test.
 * Every one is made from a seeded {@link Random}.
 */
final class SolidFixtures {

    private SolidFixtures() {
    }

    /**
     * A mesh, what is solid in it, and places to ask about.
     *
     * @param clear how far from every triangle a place must be to be asked about
     */
    record Case(String name, TriangleMeshData mesh, Predicate<Point3d> solid, List<Point3d> ask, double clear) {
    }

    private static final int[][] QUAD = { { 0, 4, 7, 3 }, { 1, 2, 6, 5 }, { 0, 1, 5, 4 }, { 3, 7, 6, 2 },
                                          { 0, 3, 2, 1 }, { 4, 5, 6, 7 } };

    /** Triangles over shared corners. */
    /**
     * A welded ball of {@code 2 n (n - 1)} triangles at the origin, and about it a closed tube of 256, of radius 3 and
     * half length 5, its axis along (1, 1, 1).
     */
    static Mesh ballInATiltedTube(int n, double radius) {
        var mesh = new Mesh();
        int top = mesh.corner(0, 0, radius), bottom = mesh.corner(0, 0, -radius);
        var ring = new int[n - 1][n];
        for (var j = 0; j < n - 1; j++) {
            for (var i = 0; i < n; i++) {
                double down = Math.PI * (j + 1) / n, round = 2 * Math.PI * i / n;
                ring[j][i] = mesh.corner(radius * Math.sin(down) * Math.cos(round),
                                         radius * Math.sin(down) * Math.sin(round), radius * Math.cos(down));
            }
        }
        for (var i = 0; i < n; i++) {
            var k = (i + 1) % n;
            mesh.triangle(top, ring[0][i], ring[0][k]).triangle(bottom, ring[n - 2][k], ring[n - 2][i]);
            for (var j = 0; j + 2 < n; j++) {
                mesh.triangle(ring[j][i], ring[j + 1][i], ring[j + 1][k])
                    .triangle(ring[j][i], ring[j + 1][k], ring[j][k]);
            }
        }
        var axis = new Vector3d(1, 1, 1);
        axis.normalize();
        var u = new Vector3d(1, -1, 0);
        u.normalize();
        var v = new Vector3d();
        v.cross(axis, u);
        var side = new int[2][64];
        var end = new int[2];
        for (var s = 0; s < 2; s++) {
            var h = s == 0 ? -5 : 5;
            end[s] = mesh.corner(axis.x * h, axis.y * h, axis.z * h);
            for (var i = 0; i < 64; i++) {
                double c = 3 * Math.cos(Math.PI * i / 32), d = 3 * Math.sin(Math.PI * i / 32);
                side[s][i] = mesh.corner(axis.x * h + u.x * c + v.x * d, axis.y * h + u.y * c + v.y * d,
                                         axis.z * h + u.z * c + v.z * d);
            }
        }
        for (var i = 0; i < 64; i++) {
            var k = (i + 1) % 64;
            mesh.triangle(side[0][i], side[0][k], side[1][k]).triangle(side[0][i], side[1][k], side[1][i]);
            mesh.triangle(end[0], side[0][k], side[0][i]).triangle(end[1], side[1][i], side[1][k]);
        }
        return mesh;
    }

    /** {@code count} triangles of their own, of side 1 and ten apart in a plane: every corner is on an open side. */
    static Mesh loose(Mesh mesh, int count, double at) {
        for (var i = 0; i < count; i++) {
            double x = at + 10 * (i % 160), y = at + 10 * (i / 160);
            mesh.triangle(mesh.corner(x, y, at), mesh.corner(x + 1, y, at), mesh.corner(x, y + 1, at));
        }
        return mesh;
    }

    /** A triangle of its own with a corner at (x, y, z), large enough that a float tells its corners apart. */
    static Mesh stray(Mesh mesh, double x, double y, double z) {
        var side = 1 + 1e-6 * (Math.abs(x) + Math.abs(y) + Math.abs(z));
        return mesh.triangle(mesh.corner(x, y, z), mesh.corner(x + side, y, z), mesh.corner(x, y + side, z));
    }

    static final class Mesh {
        final List<Point3f>                 corners   = new ArrayList<>();
        final List<int[]>                   triangles = new ArrayList<>();
        private final Map<List<Float>, Integer> ids   = new HashMap<>();

        int corner(double x, double y, double z) {
            return ids.computeIfAbsent(List.of((float) x, (float) y, (float) z), k -> {
                corners.add(new Point3f((float) x, (float) y, (float) z));
                return corners.size() - 1;
            });
        }

        int apart(Point3f p) {
            corners.add(new Point3f(p));
            return corners.size() - 1;
        }

        Mesh triangle(int a, int b, int c) {
            if (a != b && b != c && a != c) {
                triangles.add(new int[] { a, b, c });
            }
            return this;
        }

        Mesh quad(int a, int b, int c, int d, boolean other) {
            return other ? triangle(a, b, d).triangle(b, c, d) : triangle(a, b, c).triangle(a, c, d);
        }

        /** A hexahedron by its eight corners: x0y0z0, x1y0z0, x1y1z0, x0y1z0, then the same at z1. */
        Mesh hex(double[][] p, Random r) {
            var id = new int[8];
            for (var i = 0; i < 8; i++) {
                id[i] = corner(p[i][0], p[i][1], p[i][2]);
            }
            for (var q : QUAD) {
                quad(id[q[0]], id[q[1]], id[q[2]], id[q[3]], r.nextBoolean());
            }
            return this;
        }

        Mesh box(double x0, double y0, double z0, double x1, double y1, double z1) {
            var id = new int[8];
            var p = boxCorners(x0, y0, z0, x1, y1, z1);
            for (var i = 0; i < 8; i++) {
                id[i] = corner(p[i][0], p[i][1], p[i][2]);
            }
            for (var q : QUAD) {
                quad(id[q[0]], id[q[1]], id[q[2]], id[q[3]], false);
            }
            return this;
        }

        TriangleMeshData data() {
            var data = new TriangleMeshData();
            corners.forEach(data::addVertex);
            triangles.forEach(t -> data.addTriangle(t[0], t[1], t[2]));
            return data;
        }

        /** The mesh with its triangles in another order, each turned or not. */
        TriangleMeshData scrambled(Random r) {
            var order = new ArrayList<>(triangles);
            Collections.shuffle(order, r);
            var data = new TriangleMeshData();
            corners.forEach(data::addVertex);
            for (var t : order) {
                var k = r.nextInt(3);
                if (r.nextBoolean()) {
                    data.addTriangle(t[k], t[(k + 1) % 3], t[(k + 2) % 3]);
                } else {
                    data.addTriangle(t[k], t[(k + 2) % 3], t[(k + 1) % 3]);
                }
            }
            return data;
        }
    }

    static double[][] boxCorners(double x0, double y0, double z0, double x1, double y1, double z1) {
        return new double[][] { { x0, y0, z0 }, { x1, y0, z0 }, { x1, y1, z0 }, { x0, y1, z0 }, { x0, y0, z1 },
                                { x1, y0, z1 }, { x1, y1, z1 }, { x0, y1, z1 } };
    }

    static boolean in(Point3d p, double[] box) {
        return p.x > box[0] && p.x < box[3] && p.y > box[1] && p.y < box[4] && p.z > box[2] && p.z < box[5];
    }

    static Predicate<Point3d> anyOf(List<double[]> boxes) {
        return p -> boxes.stream().anyMatch(b -> in(p, b));
    }

    static List<Point3d> places(Random r, int count, double[] low, double[] high) {
        var out = new ArrayList<Point3d>(count);
        for (var i = 0; i < count; i++) {
            out.add(new Point3d(low[0] + r.nextDouble() * (high[0] - low[0]),
                                low[1] + r.nextDouble() * (high[1] - low[1]),
                                low[2] + r.nextDouble() * (high[2] - low[2])));
        }
        return out;
    }

    private static List<Point3d> places(Random r, int count, double low, double high) {
        return places(r, count, new double[] { low, low, low }, new double[] { high, high, high });
    }

    // ---- named shapes

    /** A case of boxes, solid where any is, and hollow where any of {@code holes} is. */
    static Case boxes(String name, List<double[]> solids, List<double[]> holes, long seed) {
        var r = new Random(seed);
        var mesh = new Mesh();
        var all = new ArrayList<>(solids);
        all.addAll(holes);
        for (var b : all) {
            mesh.box(b[0], b[1], b[2], b[3], b[4], b[5]);
        }
        var low = new double[] { 1e300, 1e300, 1e300 };
        var high = new double[] { -1e300, -1e300, -1e300 };
        for (var b : all) {
            for (var k = 0; k < 3; k++) {
                low[k] = Math.min(low[k], b[k] - 1);
                high[k] = Math.max(high[k], b[k + 3] + 1);
            }
        }
        var inSolid = anyOf(solids);
        var inHole = anyOf(holes);
        return new Case(name, mesh.data(), p -> inSolid.test(p) && !inHole.test(p), places(r, 600, low, high), 1e-5);
    }

    static double[] b(double x0, double y0, double z0, double x1, double y1, double z1) {
        return new double[] { x0, y0, z0, x1, y1, z1 };
    }

    static List<Case> named() {
        var out = new ArrayList<Case>();
        out.add(boxes("a box", List.of(b(0, 0, 0, 2, 2, 2)), List.of(), 1));
        out.add(boxes("a slab on two blocks", List.of(b(0, 0, 0, 1, 1, 1), b(3, 0, 0, 4, 1, 1), b(0, 1, 0, 4, 2, 1)),
                      List.of(), 2));
        out.add(boxes("touching blocks", List.of(b(0, 0, 0, 1, 1, 1), b(1, 0, 0, 2, 1, 1)), List.of(), 3));
        out.add(boxes("overlapping boxes", List.of(b(0, 0, 0, 3, 3, 3), b(2, 1, 1, 5, 4, 4)), List.of(), 4));
        out.add(boxes("a box given twice", List.of(b(0, 0, 0, 2, 2, 2), b(0, 0, 0, 2, 2, 2)), List.of(), 5));
        out.add(boxes("a hollow box", List.of(b(0, 0, 0, 6, 6, 6)), List.of(b(1, 1, 1, 5, 5, 5)), 6));
        var nest = boxes("a solid in a hollow", List.of(b(0, 0, 0, 8, 8, 8)), List.of(b(1, 1, 1, 7, 7, 7)), 7);
        var mesh = new Mesh();
        mesh.box(0, 0, 0, 8, 8, 8).box(1, 1, 1, 7, 7, 7).box(3, 3, 3, 5, 5, 5);
        var core = b(3, 3, 3, 5, 5, 5);
        out.add(new Case("a solid in a hollow", mesh.data(), p -> nest.solid().test(p) || in(p, core), nest.ask(), 1e-5));
        for (var offset : new double[] { 1e5, 2e6 }) {
            var at = offset;
            out.add(boxes("boxes at " + offset,
                          List.of(b(at, at, at, at + 8, at + 8, at + 8), b(at + 6, at, at, at + 12, at + 4, at + 4)),
                          List.of(), 8));
        }
        out.add(welded("a crate, unwelded", 9, false));
        out.add(welded("a crate, welded", 9, true));
        out.add(cubesAtAJunction(10));
        out.add(needled(11));
        out.add(ball(12, 12, 16));
        return out;
    }

    /** A cube whose triangles each have corners of their own, or share them. */
    private static Case welded(String name, long seed, boolean weld) {
        var mesh = new Mesh();
        mesh.box(0, 0, 0, 2, 2, 2);
        if (!weld) {
            var apart = new Mesh();
            for (var t : mesh.triangles) {
                apart.triangle(apart.apart(mesh.corners.get(t[0])), apart.apart(mesh.corners.get(t[1])),
                               apart.apart(mesh.corners.get(t[2])));
            }
            mesh = apart;
        }
        var box = b(0, 0, 0, 2, 2, 2);
        return new Case(name, mesh.data(), p -> in(p, box), places(new Random(seed), 600, -1.0, 3.0), 1e-5);
    }

    /** Two cubes whose faces meet with their corners partway along one another's sides. */
    private static Case cubesAtAJunction(long seed) {
        var solids = List.of(b(0, 0, 0, 4, 4, 4), b(4, 1, 1, 6, 3, 3));
        return boxes("cubes at a T junction", solids, List.of(), seed);
    }

    /** A cube with every face split into needles. */
    private static Case needled(long seed) {
        var mesh = new Mesh();
        mesh.box(0, 0, 0, 2, 2, 2);
        var split = new Mesh();
        for (var p : mesh.corners) {
            split.corner(p.x, p.y, p.z);
        }
        for (var t : mesh.triangles) {
            var a = mesh.corners.get(t[0]);
            var b = mesh.corners.get(t[1]);
            var m = split.corner(a.x + (b.x - a.x) / 1024, a.y + (b.y - a.y) / 1024, a.z + (b.z - a.z) / 1024);
            split.triangle(t[0], m, t[2]).triangle(m, t[1], t[2]);
        }
        var box = b(0, 0, 0, 2, 2, 2);
        return new Case("a cube of needles", split.data(), p -> in(p, box), places(new Random(seed), 600, -1.0, 3.0),
                        1e-5);
    }

    private static Case ball(long seed, int stacks, int slices) {
        var mesh = new Mesh();
        for (var i = 0; i < stacks; i++) {
            for (var j = 0; j < slices; j++) {
                var id = new int[4];
                var k = 0;
                for (var at : new int[][] { { i, j }, { i + 1, j }, { i + 1, j + 1 }, { i, j + 1 } }) {
                    var polar = Math.PI * at[0] / stacks;
                    var round = 2 * Math.PI * (at[1] % slices) / slices;
                    var ring = at[0] == 0 || at[0] == stacks ? 0 : Math.sin(polar);
                    id[k++] = mesh.corner(2 * ring * Math.cos(round), 2 * Math.cos(polar), 2 * ring * Math.sin(round));
                }
                mesh.quad(id[0], id[1], id[2], id[3], false);
            }
        }
        // inside the faceted ball by more than its faces fall short of the sphere
        var flat = 2 * (1 - Math.cos(Math.PI / stacks) * Math.cos(Math.PI / slices));
        return new Case("a ball", mesh.data(), p -> p.distance(new Point3d()) < 2 - flat / 2,
                        places(new Random(seed), 900, -2.5, 2.5).stream().filter(p -> {
                            var d = p.distance(new Point3d());
                            return d < 2 - 1.2 * flat || d > 2.001;
                        }).toList(), 1e-5);
    }

    // ---- kinds, by seed

    /** Boxes on a grid of ten, as they fall: overlapping, touching, one in another. Every face is drawn once a box. */
    static Case randomBoxes(long seed) {
        var r = new Random(seed);
        var boxes = new ArrayList<double[]>();
        var n = 2 + r.nextInt(4);
        for (var i = 0; i < n; i++) {
            int x = r.nextInt(7), y = r.nextInt(7), z = r.nextInt(7);
            boxes.add(b(x, y, z, x + 1 + r.nextInt(4), y + 1 + r.nextInt(4), z + 1 + r.nextInt(4)));
        }
        return grid("boxes " + seed, apartFromTheNested(boxes), r);
    }

    /** Boxes with none wholly within another, which would make the inner one a hollow or not by how it is read. */
    private static List<double[]> apartFromTheNested(List<double[]> boxes) {
        var out = new ArrayList<double[]>();
        for (var i = 0; i < boxes.size(); i++) {
            var nested = false;
            for (var j = 0; j < boxes.size(); j++) {
                var within = true;
                for (var k = 0; k < 3; k++) {
                    within &= boxes.get(i)[k] >= boxes.get(j)[k] && boxes.get(i)[k + 3] <= boxes.get(j)[k + 3];
                }
                nested |= i != j && within && !(Arrays.equals(boxes.get(i), boxes.get(j)) && i < j);
            }
            if (!nested) {
                out.add(boxes.get(i));
            }
        }
        return out;
    }

    /** The boxes as a mesh, asked at places off their grid. */
    private static Case grid(String name, List<double[]> boxes, Random r) {
        var mesh = new Mesh();
        for (var box : boxes) {
            mesh.hex(boxCorners(box[0], box[1], box[2], box[3], box[4], box[5]), r);
        }
        var low = new int[] { 99, 99, 99 };
        var high = new int[] { -99, -99, -99 };
        for (var box : boxes) {
            for (var k = 0; k < 3; k++) {
                low[k] = Math.min(low[k], (int) box[k]);
                high[k] = Math.max(high[k], (int) box[k + 3]);
            }
        }
        var ask = new ArrayList<Point3d>();
        for (var i = 0; i < 400; i++) {
            var p = new double[3];
            for (var k = 0; k < 3; k++) {
                p[k] = low[k] - 1 + r.nextInt(high[k] - low[k] + 2) + .07 + .86 * r.nextDouble();
            }
            ask.add(new Point3d(p));
        }
        return new Case(name, mesh.scrambled(r), anyOf(boxes), ask, 1e-5);
    }

    /**
     * A house as a modelling tool may hand it over (the critic's probe B5): every room a floor, a roof and four walls of
     * their own, the walls running past the corners, every triangle with corners of its own, and every coordinate moved
     * by at most {@code ulps} places of the float that holds it. {@code holes} triangles are left out; the opening each
     * leaves is filled, so what is solid is still the union of the boxes.
     */
    static Case noisyHouse(int rooms, long seed, int ulps, int holes) {
        var r = new Random(1000 + seed);
        var boxes = new ArrayList<double[]>();
        var span = (int) Math.ceil(Math.sqrt(rooms) * 3);
        for (var i = 0; i < rooms; i++) {
            int x = r.nextInt(span + 2), z = r.nextInt(span + 2);
            int w = 2 + r.nextInt(4), d = 2 + r.nextInt(4), h = 2 + r.nextInt(2);
            boxes.add(b(x, 0, z, x + w + 2, 1, z + d + 2));
            boxes.add(b(x, h, z, x + w + 2, h + 1, z + d + 2));
            boxes.add(b(x - r.nextInt(2), 0, z, x + w + 2 + r.nextInt(2), h + 1, z + 1));
            boxes.add(b(x - r.nextInt(2), 0, z + d + 1, x + w + 2 + r.nextInt(2), h + 1, z + d + 2));
            boxes.add(b(x, 0, z - r.nextInt(2), x + 1, h + 1, z + d + 2 + r.nextInt(2)));
            boxes.add(b(x + w + 1, 0, z - r.nextInt(2), x + w + 2, h + 1, z + d + 2 + r.nextInt(2)));
        }
        var welded = new Mesh();
        for (var box : boxes) {
            welded.box(box[0], box[1], box[2], box[3], box[4], box[5]);
        }
        var mesh = new Mesh();
        for (var t : welded.triangles) {
            var id = new int[3];
            for (var i = 0; i < 3; i++) {
                var from = welded.corners.get(t[i]);
                var to = new float[] { from.x, from.y, from.z };
                for (var k = 0; k < 3; k++) {
                    var n = r.nextInt(2 * ulps + 1) - ulps;
                    for (; n > 0; n--) {
                        to[k] = Math.nextUp(to[k]);
                    }
                    for (; n < 0; n++) {
                        to[k] = Math.nextDown(to[k]);
                    }
                }
                id[i] = mesh.apart(new Point3f(to));
            }
            mesh.triangle(id[0], id[1], id[2]);
        }
        var out = new Random(seed);
        for (var i = 0; i < holes; i++) {
            mesh.triangles.remove(out.nextInt(mesh.triangles.size()));
        }
        var ask = new ArrayList<Point3d>();
        for (var i = 0; i < 600; i++) {
            var box = boxes.get(r.nextInt(boxes.size()));
            var p = new double[3];
            for (var k = 0; k < 3; k++) {
                p[k] = box[k] + (box[k + 3] - box[k]) * (1.6 * r.nextDouble() - .3);
            }
            ask.add(new Point3d(p));
        }
        return new Case("noisy house " + rooms + "/" + seed + ", " + holes + " out", mesh.data(), anyOf(boxes), ask,
                        1e-3);
    }

    /**
     * One to three boxes on a grid of two, and among their triangles some split at the middle of a side, with or without
     * the flat triangle that closes the split, some with a flat triangle added on a side, and a few left out.
     */
    static Case tJunctions(long seed) {
        var r = new Random(seed);
        var mesh = new Mesh();
        var n = 1 + r.nextInt(3);
        var boxes = new ArrayList<double[]>();
        for (var i = 0; i < n; i++) {
            int x = r.nextInt(4) * 2, y = r.nextInt(4) * 2, z = r.nextInt(4) * 2;
            var box = b(x, y, z, x + 2 + 2 * r.nextInt(2), y + 2 + 2 * r.nextInt(2), z + 2 + 2 * r.nextInt(2));
            boxes.add(box);
            mesh.box(box[0], box[1], box[2], box[3], box[4], box[5]);
        }
        var triangles = new ArrayList<>(mesh.triangles);
        mesh.triangles.clear();
        for (var t : triangles) {
            var k = r.nextInt(3);
            int a = t[k], b = t[(k + 1) % 3], c = t[(k + 2) % 3];
            var what = r.nextInt(8);
            var p = mesh.corners.get(a);
            var q = mesh.corners.get(b);
            if (what == 0) {
                var m = mesh.corner((p.x + q.x) / 2, (p.y + q.y) / 2, (p.z + q.z) / 2);
                mesh.triangle(a, m, c).triangle(m, b, c);
                if (r.nextBoolean()) {
                    mesh.triangle(a, b, m);
                }
            } else if (what == 1) {
                var m = mesh.corner((p.x + q.x) / 2, (p.y + q.y) / 2, (p.z + q.z) / 2);
                mesh.triangle(a, b, c).triangle(a, b, m);
            } else if (!(what == 2 && r.nextBoolean())) {
                mesh.triangle(a, b, c);
            }
        }
        var ask = places(new Random(seed), 600, -1.0, 11.0);
        return new Case("T junctions " + seed, mesh.data(), anyOf(boxes), ask, 1e-3);
    }

    /**
     * A box of side 16 far along x with one or two hollows in it, every triangle with corners of its own, and the corners
     * of all the triangles, of the box's or of the hollows' moved by as much as a float step of the far coordinate: on y
     * and z that is a step of that size where the floats are fine.
     */
    static Case farHollow(long seed) {
        var r = new Random(seed);
        var far = new float[] { 1_000_000, 2_000_000, 1e5f, 16_777_216f }[r.nextInt(4)];
        var step = Math.ulp(far);
        var welded = new Mesh();
        welded.box(far, 0, 0, far + 16, 16, 16);
        var hollows = new ArrayList<double[]>();
        var inner = 1 + r.nextInt(2);
        for (var i = 0; i < inner; i++) {
            var x = far + 2 + 7 * i;
            var box = b(x, 2, 2, x + 2 + 2 * r.nextInt(2), 2 + 2 + r.nextInt(8), 2 + 2 + r.nextInt(8));
            hollows.add(box);
            welded.box(box[0], box[1], box[2], box[3], box[4], box[5]);
        }
        var out = new Mesh();
        var which = r.nextInt(3);
        var triangle = 0;
        for (var t : welded.triangles) {
            var noisy = which == 0 || (which == 1) == (triangle++ >= 12);
            var id = new int[3];
            for (var k = 0; k < 3; k++) {
                var p = new Point3f(welded.corners.get(t[k]));
                if (noisy) {
                    p.x += step * (r.nextInt(3) - 1);
                    p.y += (float) (step * (r.nextInt(3) - 1) * r.nextDouble());
                    p.z += (float) (step * (r.nextInt(3) - 1) * r.nextDouble());
                }
                id[k] = out.apart(p);
            }
            out.triangle(id[0], id[1], id[2]);
        }
        var outer = b(far, 0, 0, far + 16, 16, 16);
        Predicate<Point3d> solid = p -> in(p, outer) && hollows.stream().noneMatch(h -> in(p, h));
        var ask = places(new Random(seed), 600, new double[] { far - 1, -1, -1 }, new double[] { far + 17, 17, 17 });
        return new Case("far hollow " + seed, out.data(), solid, ask, 1e-3);
    }

    /** The critic's buildings (probe K4): houses, thick walls, tall walls, beams and tables. */
    static Case building(String kind, long seed) {
        var r = new Random(seed);
        var boxes = new ArrayList<double[]>();
        switch (kind) {
            case "house" -> {
                var rooms = 2 + r.nextInt(3);
                for (var i = 0; i < rooms; i++) {
                    int x = r.nextInt(5), z = r.nextInt(5), w = 2 + r.nextInt(4), d = 2 + r.nextInt(4);
                    var h = 2 + r.nextInt(2);
                    boxes.add(b(x, 0, z, x + w + 2, 1, z + d + 2));
                    boxes.add(b(x, h, z, x + w + 2, h + 1, z + d + 2));
                    boxes.add(b(x - r.nextInt(2), 0, z, x + w + 2 + r.nextInt(2), h + 1, z + 1));
                    boxes.add(b(x - r.nextInt(2), 0, z + d + 1, x + w + 2 + r.nextInt(2), h + 1, z + d + 2));
                    boxes.add(b(x, 0, z - r.nextInt(2), x + 1, h + 1, z + d + 2 + r.nextInt(2)));
                    boxes.add(b(x + w + 1, 0, z - r.nextInt(2), x + w + 2, h + 1, z + d + 2 + r.nextInt(2)));
                }
            }
            case "thick" -> {
                for (var i = 0; i < 7; i++) {
                    var along = r.nextBoolean();
                    int t = 1 + r.nextInt(3), l = 2 + r.nextInt(7), x = r.nextInt(8), z = r.nextInt(8);
                    var h = 2 + r.nextInt(2);
                    boxes.add(along ? b(x, 0, z, x + l, h, z + t) : b(x, 0, z, x + t, h, z + l));
                }
            }
            case "tall" -> {
                boxes.add(b(0, 0, 0, 10, 1, 10));
                for (var i = 0; i < 8; i++) {
                    var along = r.nextBoolean();
                    int l = 3 + r.nextInt(7), x = r.nextInt(along ? 11 - l : 10), z = r.nextInt(along ? 10 : 11 - l);
                    var h = 2 + r.nextInt(3);
                    boxes.add(along ? b(x, 0, z, x + l, h, z + 1) : b(x, 0, z, x + 1, h, z + l));
                }
            }
            case "beams" -> {
                for (var i = 0; i < 12; i++) {
                    var axis = r.nextInt(3);
                    var box = new double[6];
                    var t = 1 + r.nextInt(2);
                    for (var k = 0; k < 3; k++) {
                        var l = k == axis ? 3 + r.nextInt(5) : t;
                        box[k] = 2 * r.nextInt(4);
                        box[k + 3] = box[k] + l;
                    }
                    boxes.add(box);
                }
            }
            case "tables" -> {
                for (var i = 0; i < 4; i++) {
                    int x = r.nextInt(5), z = r.nextInt(5), y = r.nextInt(2), w = 2 + r.nextInt(3);
                    var h = 2 + r.nextInt(2);
                    boxes.add(b(x, y + h, z, x + w + 1, y + h + 1, z + w + 1));
                    for (var cx = 0; cx < 2; cx++) {
                        for (var cz = 0; cz < 2; cz++) {
                            boxes.add(b(x + cx * w, y, z + cz * w, x + cx * w + 1, y + h + r.nextInt(2),
                                        z + cz * w + 1));
                        }
                    }
                }
            }
            default -> throw new IllegalArgumentException(kind);
        }
        return grid(kind + " " + seed, apartFromTheNested(boxes), r);
    }

    /**
     * The critic's further kinds (probe K1): solids of cells with a face between two given once, boxes sharing an edge,
     * round solids end to end or sunk in one another, cells filled with tetrahedra, crossing walls turned and set far off,
     * and corners that differ in the sign of a zero.
     */
    static Case further(String kind, long seed) {
        var r = new Random(seed);
        if (kind.startsWith("once")) {
            return once(kind, r);
        }
        if (kind.equals("hinge") || kind.startsWith("fins")) {
            return fins(kind, r);
        }
        if (kind.startsWith("prism")) {
            return prisms(kind, r);
        }
        if (kind.startsWith("tets")) {
            return tets(kind, r);
        }
        if (kind.startsWith("walls")) {
            return walls(kind, r);
        }
        if (kind.equals("minus-zero")) {
            return minusZero(kind, r);
        }
        throw new IllegalArgumentException(kind);
    }

    private static Predicate<Point3d> cells(java.util.Set<List<Integer>> cells) {
        return p -> cells.contains(List.of((int) Math.floor(p.x), (int) Math.floor(p.y), (int) Math.floor(p.z)));
    }

    private static List<Point3d> offGrid(Random r, int count, int[] low, int[] span) {
        var out = new ArrayList<Point3d>();
        for (var i = 0; i < count; i++) {
            var p = new double[3];
            for (var k = 0; k < 3; k++) {
                p[k] = low[k] + r.nextInt(span[k]) + .0713 + .86 * r.nextDouble();
            }
            out.add(new Point3d(p));
        }
        return out;
    }

    private static Case once(String kind, Random r) {
        var n = kind.equals("once-row") ? 1 : kind.equals("once-3") ? 3 : kind.equals("once-4") ? 4 : 5;
        var cells = new java.util.LinkedHashSet<List<Integer>>();
        if (kind.equals("once-row")) {
            var length = 2 + r.nextInt(5);
            for (var i = 0; i < length; i++) {
                cells.add(List.of(i, 0, 0));
            }
        } else {
            for (var x = 0; x < n; x++) {
                for (var y = 0; y < n; y++) {
                    for (var z = 0; z < n; z++) {
                        if (!kind.equals("once-blob") || r.nextInt(3) > 0) {
                            cells.add(List.of(x, y, z));
                        }
                    }
                }
            }
        }
        var mesh = new Mesh();
        var seen = new HashSet<List<Integer>>();
        for (var c : cells) {
            var p = boxCorners(c.get(0), c.get(1), c.get(2), c.get(0) + 1, c.get(1) + 1, c.get(2) + 1);
            var id = new int[8];
            for (var i = 0; i < 8; i++) {
                id[i] = mesh.corner(p[i][0], p[i][1], p[i][2]);
            }
            for (var q : QUAD) {
                var key = new ArrayList<>(List.of(id[q[0]], id[q[1]], id[q[2]], id[q[3]]));
                Collections.sort(key);
                if (seen.add(key)) {
                    mesh.quad(id[q[0]], id[q[1]], id[q[2]], id[q[3]], r.nextBoolean());
                }
            }
        }
        var ask = n == 1 ? offGrid(r, 500, new int[] { -1, -1, -1 }, new int[] { 8, 3, 3 })
                         : offGrid(r, 500, new int[] { -1, -1, -1 }, new int[] { n + 2, n + 2, n + 2 });
        return new Case(kind, mesh.scrambled(r), cells(cells), ask, 1e-5);
    }

    private static Case fins(String kind, Random r) {
        var k = kind.equals("hinge") ? 2 : kind.equals("fins-5") ? 5 : kind.equals("fins-12") ? 12 : 30;
        var turn = new double[k];
        var length = new double[k];
        var width = new double[k];
        var mesh = new Mesh();
        for (var i = 0; i < k; i++) {
            turn[i] = kind.equals("hinge") && i == 0 ? 0
                                                     : r.nextInt(3) == 0 ? r.nextInt(8) * Math.PI / 4
                                                                         : 2 * Math.PI * r.nextDouble();
            length[i] = .5 + r.nextInt(3) * .5;
            width[i] = .1 + .1 * r.nextInt(3);
            var p = boxCorners(0, 0, 0, length[i], 1, width[i]);
            for (var c : p) {
                if (c[0] != 0 || c[2] != 0) {
                    double x = c[0], z = c[2];
                    c[0] = Math.cos(turn[i]) * x - Math.sin(turn[i]) * z;
                    c[2] = Math.sin(turn[i]) * x + Math.cos(turn[i]) * z;
                }
            }
            mesh.hex(p, r);
        }
        Predicate<Point3d> solid = p -> {
            for (var i = 0; i < k; i++) {
                var x = Math.cos(turn[i]) * p.x + Math.sin(turn[i]) * p.z;
                var z = -Math.sin(turn[i]) * p.x + Math.cos(turn[i]) * p.z;
                if (x > 0 && x < length[i] && p.y > 0 && p.y < 1 && z > 0 && z < width[i]) {
                    return true;
                }
            }
            return false;
        };
        var ask = places(r, 1500, new double[] { -1.2, 0.01, -1.2 }, new double[] { 1.2, .99, 1.2 });
        return new Case(kind, mesh.data(), solid, ask, 1e-5);
    }

    private static Case prisms(String kind, Random r) {
        int[][] sides = { { 8, 16 }, { 6, 12 }, { 12, 12 }, { 8, 12 }, { 5, 10 }, { 16, 24 } };
        var s = sides[r.nextInt(sides.length)];
        var second = kind.equals("prism-sunk") ? .5 : 1;
        var radius = new double[] { 1, kind.equals("prism-narrow") ? .5 : 1 };
        var heights = new double[][] { { 0, 1 }, { second, second + 1 } };
        var mesh = new Mesh();
        for (var c = 0; c < 2; c++) {
            var n = s[c];
            var low = mesh.corner(0, heights[c][0], 0);
            var high = mesh.corner(0, heights[c][1], 0);
            for (var i = 0; i < n; i++) {
                double a = 2 * Math.PI * ((double) i / n), b = 2 * Math.PI * ((double) ((i + 1) % n) / n);
                var p = mesh.corner(radius[c] * Math.cos(a), heights[c][0], radius[c] * Math.sin(a));
                var q = mesh.corner(radius[c] * Math.cos(b), heights[c][0], radius[c] * Math.sin(b));
                var u = mesh.corner(radius[c] * Math.cos(a), heights[c][1], radius[c] * Math.sin(a));
                var v = mesh.corner(radius[c] * Math.cos(b), heights[c][1], radius[c] * Math.sin(b));
                mesh.triangle(low, q, p).triangle(high, u, v).quad(p, q, v, u, r.nextBoolean());
            }
        }
        Predicate<Point3d> solid = p -> {
            for (var c = 0; c < 2; c++) {
                var angle = Math.atan2(p.z, p.x);
                if (angle < 0) {
                    angle += 2 * Math.PI;
                }
                var half = Math.PI / s[c];
                var off = angle % (2 * half) - half;
                if (p.y > heights[c][0] && p.y < heights[c][1]
                    && Math.hypot(p.x, p.z) * Math.cos(off) < radius[c] * Math.cos(half)) {
                    return true;
                }
            }
            return false;
        };
        var ask = places(r, 500, new double[] { -1.1, -.1, -1.1 }, new double[] { 1.1, second + 1.1, 1.1 });
        return new Case(kind + " " + Arrays.toString(s), mesh.scrambled(r), solid, ask, 1e-4);
    }

    private static Case tets(String kind, Random r) {
        var n = 3;
        var cells = new java.util.LinkedHashSet<List<Integer>>();
        for (var x = 0; x < n; x++) {
            for (var y = 0; y < n; y++) {
                for (var z = 0; z < n; z++) {
                    if (r.nextInt(3) > 0) {
                        cells.add(List.of(x, y, z));
                    }
                }
            }
        }
        int[][] orders = { { 0, 1, 2 }, { 0, 2, 1 }, { 1, 0, 2 }, { 1, 2, 0 }, { 2, 0, 1 }, { 2, 1, 0 } };
        var once = kind.equals("tets-once");
        var seen = new HashSet<List<Integer>>();
        var mesh = new Mesh();
        for (var c : cells) {
            if (kind.equals("tets-mixed") && r.nextBoolean()) {
                mesh.hex(boxCorners(c.get(0), c.get(1), c.get(2), c.get(0) + 1, c.get(1) + 1, c.get(2) + 1), r);
                continue;
            }
            for (var order : orders) {
                var v = new int[4];
                var at = new int[] { c.get(0), c.get(1), c.get(2) };
                v[0] = mesh.corner(at[0], at[1], at[2]);
                for (var i = 0; i < 3; i++) {
                    at[order[i]]++;
                    v[i + 1] = mesh.corner(at[0], at[1], at[2]);
                }
                for (var f : new int[][] { { 0, 1, 2 }, { 0, 1, 3 }, { 0, 2, 3 }, { 1, 2, 3 } }) {
                    var key = new ArrayList<>(List.of(v[f[0]], v[f[1]], v[f[2]]));
                    Collections.sort(key);
                    if (!once || seen.add(key)) {
                        mesh.triangle(v[f[0]], v[f[1]], v[f[2]]);
                    }
                }
            }
        }
        var ask = offGrid(r, 500, new int[] { -1, -1, -1 }, new int[] { n + 2, n + 2, n + 2 });
        return new Case(kind, mesh.scrambled(r), cells(cells), ask, 1e-5);
    }

    private static Case walls(String kind, Random r) {
        var size = 8;
        var walls = new ArrayList<double[]>();
        for (var i = 0; i < 8; i++) {
            var axis = r.nextInt(3);
            var box = new double[6];
            for (var k = 0; k < 3; k++) {
                var l = k == axis ? 1 : 2 + r.nextInt(size - 2);
                box[k] = r.nextInt(size - l + 1);
                box[k + 3] = box[k] + l;
            }
            walls.add(box);
        }
        var q = new Quat4d(r.nextGaussian(), r.nextGaussian(), r.nextGaussian(), r.nextGaussian());
        q.normalize();
        var turn = new Matrix3d();
        turn.set(q);
        var off = kind.equals("walls-turned") ? 0 : kind.equals("walls-turned-1e4") ? 1e4 : 1e5;
        var mesh = new Mesh();
        for (var box : walls) {
            var p = boxCorners(box[0], box[1], box[2], box[3], box[4], box[5]);
            for (var i = 0; i < 8; i++) {
                var u = new Point3d(p[i]);
                turn.transform(u);
                p[i] = new double[] { u.x + off, u.y + off, u.z + off };
            }
            mesh.hex(p, r);
        }
        var back = new Matrix3d(turn);
        back.transpose();
        var inWalls = anyOf(walls);
        Predicate<Point3d> solid = p -> {
            var u = new Point3d(p.x - off, p.y - off, p.z - off);
            back.transform(u);
            return inWalls.test(u);
        };
        var ask = new ArrayList<Point3d>();
        for (var i = 0; i < 500; i++) {
            var u = new Point3d(r.nextInt(size) + .1 + .8 * r.nextDouble(), r.nextInt(size) + .1 + .8 * r.nextDouble(),
                                r.nextInt(size) + .1 + .8 * r.nextDouble());
            turn.transform(u);
            u.add(new Point3d(off, off, off));
            ask.add(u);
        }
        return new Case(kind, mesh.data(), solid, ask, Math.max(1e-5, 4 * Math.ulp((float) off)));
    }

    private static Case minusZero(String kind, Random r) {
        var cells = new ArrayList<double[]>();
        for (var x = -2; x < 2; x++) {
            for (var y = -1; y < 1; y++) {
                for (var z = -1; z < 1; z++) {
                    if (r.nextInt(3) > 0) {
                        cells.add(b(x, y, z, x + 1, y + 1, z + 1));
                    }
                }
            }
        }
        var data = new TriangleMeshData();
        for (var c : cells) {
            var mesh = new Mesh();
            var p = boxCorners(c[0], c[1], c[2], c[3], c[4], c[5]);
            mesh.hex(p, r);
            var base = data.getVertexCount();
            for (var v : mesh.corners) {
                var u = new Point3f(v);
                u.x = u.x == 0 && r.nextBoolean() ? -0.0f : u.x;
                u.y = u.y == 0 && r.nextBoolean() ? -0.0f : u.y;
                u.z = u.z == 0 && r.nextBoolean() ? -0.0f : u.z;
                data.addVertex(u);
            }
            for (var t : mesh.triangles) {
                data.addTriangle(base + t[0], base + t[1], base + t[2]);
            }
        }
        var ask = places(r, 500, new double[] { -2.5, -1.5, -1.5 }, new double[] { 2.5, 1.5, 1.5 });
        return new Case(kind, data, anyOf(cells), ask, 1e-5);
    }

    // ---- garbage (probe M1): joined triangles that nearly or exactly coincide

    private static float ulps(float v, int k) {
        for (; k > 0; k--) {
            v = Math.nextUp(v);
        }
        for (; k < 0; k++) {
            v = Math.nextDown(v);
        }
        return v;
    }

    static final List<String> GARBAGE = List.of("nearplane", "latticeoff", "oneline", "spread", "star", "tiny");

    static TriangleMeshData garbage(String kind, long seed) {
        var r = new Random(seed);
        var data = new TriangleMeshData();
        var points = new ArrayList<Point3f>();
        var corners = 4 + r.nextInt(9);
        var triangles = 3 + r.nextInt(18);
        switch (kind) {
            case "nearplane" -> { // corners in one plane, rounded to floats, some moved a few last places
                float a = r.nextFloat() * 2 - 1, b = r.nextFloat() * 2 - 1, c = r.nextFloat();
                var off = r.nextBoolean() ? 0 : r.nextBoolean() ? 1e3f : 1e6f;
                for (var i = 0; i < corners; i++) {
                    float x = r.nextInt(5) * (r.nextBoolean() ? 1 : .3f);
                    float y = r.nextInt(5) * (r.nextBoolean() ? 1 : .7f);
                    var z = a * x + b * y + c;
                    if (r.nextInt(3) == 0) {
                        z = ulps(z, r.nextInt(7) - 3);
                    }
                    points.add(new Point3f(x + off, y + off, z + off));
                }
            }
            case "latticeoff" -> {
                var s = new float[] { .1f, .3f, 1f / 3, 1e-7f, 1e7f }[r.nextInt(5)];
                var off = new float[] { 0, 1, 1e5f, 16777216f }[r.nextInt(4)];
                var g = 2 + r.nextInt(3);
                for (var i = 0; i < corners; i++) {
                    points.add(new Point3f(r.nextInt(g) * s + off, r.nextInt(g) * s + off, r.nextInt(2) * s + off));
                }
            }
            case "oneline" -> { // two corners of every triangle on one line, the third about it, many in one plane
                var dir = new Point3f(r.nextInt(3), r.nextInt(3), 1 + r.nextInt(3));
                var scale = r.nextBoolean() ? 1f : .1f;
                for (var i = 0; i < 5; i++) {
                    points.add(new Point3f(dir.x * i * scale, dir.y * i * scale, dir.z * i * scale));
                }
                for (var i = 0; i < 8; i++) {
                    var angle = r.nextInt(8) * Math.PI / 4 + (r.nextInt(3) == 0 ? 1e-7 * r.nextInt(3) : 0);
                    var length = 1 + r.nextInt(3);
                    points.add(new Point3f((float) (length * Math.cos(angle)) * scale,
                                           (float) (length * Math.sin(angle)) * scale, r.nextInt(5) * scale));
                }
                for (var i = 0; i < triangles; i++) { // as the probe drew them, keeping its stream of numbers
                    r.nextInt(5);
                    r.nextInt(4);
                    r.nextInt(8);
                }
            }
            case "spread" -> {
                var values = new float[] { 0f, -0f, Float.MIN_VALUE, 1e-40f, 1e-20f, 1f, 1.0000001f, 1e20f, 3e38f,
                                           -3e38f, -1f };
                for (var i = 0; i < corners; i++) {
                    points.add(new Point3f(values[r.nextInt(values.length)], values[r.nextInt(values.length)],
                                           r.nextBoolean() ? values[r.nextInt(values.length)] : r.nextInt(3)));
                }
            }
            case "star" -> { // coplanar triangles with sides through shared places, in a plane that floats cannot hold
                var q = new Quat4f((float) r.nextGaussian(), (float) r.nextGaussian(), (float) r.nextGaussian(),
                                   (float) r.nextGaussian());
                q.normalize();
                var turn = new javax.vecmath.Matrix3f();
                turn.set(q);
                var flat = r.nextBoolean();
                for (var i = 0; i < corners; i++) {
                    var p = new Point3f(r.nextInt(7) - 3, r.nextInt(7) - 3, 0);
                    if (!flat) {
                        turn.transform(p);
                    }
                    points.add(p);
                }
            }
            case "tiny" -> { // corners a few last places apart
                for (var i = 0; i < corners; i++) {
                    points.add(new Point3f(ulps(1f, r.nextInt(5)), ulps(1f, r.nextInt(5)), ulps(1f, r.nextInt(5))));
                }
                if (r.nextBoolean()) {
                    points.set(0, new Point3f(0, 0, 0));
                }
            }
            default -> throw new IllegalArgumentException(kind);
        }
        points.forEach(data::addVertex);
        for (var i = 0; i < triangles; i++) {
            if (kind.equals("oneline")) {
                var p = r.nextInt(5);
                var q = (p + 1 + r.nextInt(4)) % 5;
                data.addTriangle(p, q, 5 + r.nextInt(8));
            } else {
                data.addTriangle(r.nextInt(corners), r.nextInt(corners), r.nextInt(corners));
            }
        }
        return data;
    }

    // ---- large meshes (probes H1 and G4)

    /**
     * A box of side 16 at (far, far, far) whose triangles share no corner, each corner moved as much as one float step
     * on each axis; about one triangle in six is split at a place along a side.
     */
    static TriangleMeshData shaken(Random r, float far) {
        var box = new Mesh().box(far, far, far, far + 16, far + 16, far + 16);
        var out = new Mesh();
        for (var t : box.triangles) {
            var a = shake(box.corners.get(t[0]), r);
            var b = shake(box.corners.get(t[1]), r);
            var c = shake(box.corners.get(t[2]), r);
            if (r.nextInt(6) == 0) {
                var s = .25f * (1 + r.nextInt(3));
                var m = new Point3f(a.x + (b.x - a.x) * s, a.y + (b.y - a.y) * s, a.z + (b.z - a.z) * s);
                var k = out.apart(m);
                var l = out.apart(shake(m, r));
                out.triangle(out.apart(a), k, out.apart(c)).triangle(l, out.apart(b), out.apart(shake(c, r)));
            } else {
                out.triangle(out.apart(a), out.apart(b), out.apart(c));
            }
        }
        return out.data();
    }

    /** The point with each coordinate moved as much as one float step either way. */
    private static Point3f shake(Point3f p, Random r) {
        return new Point3f(steps(p.x, r.nextInt(3) - 1), steps(p.y, r.nextInt(3) - 1), steps(p.z, r.nextInt(3) - 1));
    }

    private static float steps(float x, int n) {
        for (; n > 0; n--) {
            x = Math.nextUp(x);
        }
        for (; n < 0; n++) {
            x = Math.nextDown(x);
        }
        return x;
    }

    /** A strip of triangles whose corners are anywhere on an 8x8x8 lattice: it crosses itself all over. */
    static TriangleMeshData latticeStrip(int triangles, long seed) {
        var r = new Random(seed);
        var mesh = new Mesh();
        var id = new int[triangles + 2];
        for (var i = 0; i < triangles + 2; i++) {
            id[i] = mesh.corner(r.nextInt(8), r.nextInt(8), r.nextInt(8));
        }
        for (var i = 0; i < triangles; i++) {
            mesh.triangle(id[i], id[i + 1], id[i + 2]);
        }
        return mesh.data();
    }

    /** A damaged building of n^3 boxes, one triangle gone: unit boxes, boxes apart, or boxes as they fall. */
    static TriangleMeshData damaged(String kind, int n, long seed) {
        var r = new Random(seed);
        var mesh = new Mesh();
        for (var x = 0; x < n; x++) {
            for (var y = 0; y < n; y++) {
                for (var z = 0; z < n; z++) {
                    switch (kind) {
                        case "bricks" -> mesh.box(x, y, z, x + 1, y + 1, z + 1);
                        case "loose" -> mesh.box(3 * x, 3 * y, 3 * z, 3 * x + 1 + r.nextInt(2),
                                                 3 * y + 1 + r.nextInt(2), 3 * z + 1 + r.nextInt(2));
                        case "jumbled" -> {
                            int a = r.nextInt(3 * n), c = r.nextInt(3 * n), d = r.nextInt(3 * n);
                            mesh.box(a, c, d, a + 1 + r.nextInt(3), c + 1 + r.nextInt(3), d + 1 + r.nextInt(3));
                        }
                        default -> throw new IllegalArgumentException(kind);
                    }
                }
            }
        }
        mesh.triangles.remove(mesh.triangles.size() / 2);
        return mesh.data();
    }
}
