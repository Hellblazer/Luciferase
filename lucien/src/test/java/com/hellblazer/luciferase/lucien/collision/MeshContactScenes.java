// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import javax.vecmath.Matrix3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Random scenes of a body mesh against an obstacle mesh, each with what {@link MeshContactGrader} needs to judge an
 * answer: the convex pieces the two are made of, and what the maker of the scene knows of where it put the body.
 * <p>
 * Every transcendental goes through {@link StrictMath}, so that a seed makes the same scene on every machine.
 */
final class MeshContactScenes {

    /** The corners and triangles of a mesh. */
    record Model(List<Point3f> corners, List<int[]> faces) {

        static Model of(List<Point3f> corners, int[][] faces) {
            return new Model(corners, Arrays.asList(faces));
        }

        static Model none() {
            return new Model(List.of(), List.of());
        }

        static Model all(List<Model> pieces) {
            var model = none();
            for (var piece : pieces) {
                model = model.and(piece);
            }
            return model;
        }

        Model and(Model other) {
            var allCorners = new ArrayList<>(corners);
            allCorners.addAll(other.corners);
            var allFaces = new ArrayList<>(faces);
            for (var face : other.faces) {
                allFaces.add(new int[] { face[0] + corners.size(), face[1] + corners.size(), face[2] + corners.size() });
            }
            return new Model(allCorners, allFaces);
        }

        Model moved(Vector3f by) {
            return new Model(corners.stream().map(c -> {
                var p = new Point3f(c);
                p.add(by);
                return p;
            }).toList(), faces);
        }

        Model moved(float x, float y, float z) {
            return moved(new Vector3f(x, y, z));
        }

        Model turned(Matrix3d turn) {
            return new Model(corners.stream().map(c -> {
                var p = new Vector3d(c.x, c.y, c.z);
                turn.transform(p);
                return new Point3f(p);
            }).toList(), faces);
        }

        Model scaled(float factor) {
            return new Model(corners.stream().map(c -> new Point3f(c.x * factor, c.y * factor, c.z * factor)).toList(),
                             faces);
        }

        /** Each triangle as a model of its own, the pieces of a sheet. */
        List<Model> triangles() {
            return faces.stream()
                        .map(f -> Model.of(List.of(corners.get(f[0]), corners.get(f[1]), corners.get(f[2])),
                                           new int[][] { { 0, 1, 2 } }))
                        .toList();
        }

        MeshShape mesh() {
            var data = new TriangleMeshData();
            corners.forEach(c -> data.addVertex(new Point3f(c)));
            faces.forEach(f -> data.addTriangle(f[0], f[1], f[2]));
            return new MeshShape(new Point3f(), data);
        }

        float low(int axis) {
            var low = Float.MAX_VALUE;
            for (var c : corners) {
                low = Math.min(low, coordinate(c, axis));
            }
            return low;
        }

        float high(int axis) {
            var high = -Float.MAX_VALUE;
            for (var c : corners) {
                high = Math.max(high, coordinate(c, axis));
            }
            return high;
        }

        float mean(int axis) {
            var sum = 0f;
            for (var c : corners) {
                sum += coordinate(c, axis);
            }
            return sum / corners.size();
        }

        float diagonal() {
            var x = high(0) - low(0);
            var y = high(1) - low(1);
            var z = high(2) - low(2);
            return (float) Math.sqrt(x * x + y * y + z * z);
        }

        private static float coordinate(Point3f p, int axis) {
            return axis == 0 ? p.x : axis == 1 ? p.y : p.z;
        }
    }

    /**
     * A surface the body must not end up across. A {@code sheet} is part of the obstacle itself; one that is not is the
     * middle of a thin solid, there so that a body taken through the solid is told from one only beside it.
     */
    record Barrier(Model surface, boolean sheet) {
    }

    /**
     * A scene. The meshes are {@code body} and {@code obstacle}; the pieces are the convex parts each is made of. The
     * maker knows where it put the body before it pushed it in: {@code way} is the move that takes the body back to a
     * placement clear of the obstacle, {@code side} holds of the centre of a piece of the body that is where the maker
     * put it, and the {@code barriers} are what the body was not put across. None of the three is worked out from where
     * the body is now. Where the maker knows only which way is out, {@code searched} holds and {@code way} is the least
     * clear move that way, found by looking. A body moved farther than {@code reach} has not been answered. Both meshes are moved by
     * {@code offset} after their first test. {@code tolerance} is how far pieces may be in one another and still count
     * as touching, and {@code unit} the length the body is measured in.
     */
    record Scene(String kind, Model body, Model obstacle, List<Model> bodyPieces, List<Model> obstaclePieces,
                 List<Barrier> barriers, Predicate<Vector3d> side, Supplier<Vector3d> way, boolean searched,
                 double reach, double tolerance, double unit, Vector3f offset) {
    }

    /** A rigid placing of a scene in the world, so that faces do not lie along the axes. */
    record Frame(Matrix3d turn, Vector3f shift) {
        static Frame still() {
            var identity = new Matrix3d();
            identity.setIdentity();
            return new Frame(identity, new Vector3f());
        }

        static Frame any(Random random) {
            return new Frame(rotation(random),
                             new Vector3f(range(random, -20, 20), range(random, -20, 20), range(random, -20, 20)));
        }

        Model place(Model model) {
            return model.turned(turn).moved(shift);
        }

        Vector3d back(Vector3d world) {
            var local = new Vector3d(world);
            local.sub(new Vector3d(shift));
            var inverse = new Matrix3d(turn);
            inverse.transpose();
            inverse.transform(local);
            return local;
        }
    }

    /**
     * The move back out, in the frame the scene is made in: the move itself, or where the maker knows only which way it
     * is, a direction along which the least clear move is looked for.
     */
    private record Way(Vector3d local, boolean searched) {
        static Way by(double x, double y, double z) {
            return new Way(new Vector3d(x, y, z), false);
        }

        static Way toward(double x, double y, double z) {
            var direction = new Vector3d(x, y, z);
            direction.normalize();
            return new Way(direction, true);
        }

        Vector3d in(Frame frame, List<Model> body, List<Model> obstacle) {
            var world = new Vector3d(local);
            frame.turn().transform(world);
            if (searched) {
                world.scale(MeshContactOracle.clearance(body, obstacle, world) + CLEAR);
            }
            return world;
        }
    }

    /** A kind of scene: its name, the seed it is made from, how many are made for a seed shift, and its maker. */
    record Kind(String name, int seed, int count, BiFunction<Random, Integer, Scene> maker) {

        /** The seed of the scene at {@code index} for this shift of the seeds. */
        long seed(int shift, int index) {
            return (seed + shift) * 1_000_003L + index;
        }

        Scene scene(int shift, int index) {
            return maker.apply(random(seed(shift, index)), index);
        }
    }

    /**
     * A generator for a seed, the seed mixed first (SplitMix64). The first draws of {@link Random} from seeds that
     * follow one another are nearly the same: unmixed, every scene of a shift had a body of the same shape.
     */
    static Random random(long seed) {
        var z = seed + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return new Random(z ^ (z >>> 31));
    }

    /** What is added to a move back out so that it leaves the pieces apart and not merely touching. */
    private static final double CLEAR = 1e-3;

    private static final int[][] BOX_FACES   = { { 0, 1, 2 }, { 1, 3, 2 }, { 4, 6, 5 }, { 5, 6, 7 }, { 0, 4, 1 },
                                                 { 1, 4, 5 }, { 2, 3, 6 }, { 3, 7, 6 }, { 0, 2, 4 }, { 2, 6, 4 },
                                                 { 1, 5, 3 }, { 3, 5, 7 } };
    private static final int[][] TETRA_FACES = { { 0, 1, 2 }, { 0, 2, 3 }, { 0, 3, 1 }, { 1, 3, 2 } };

    private MeshContactScenes() {
    }

    static float range(Random random, float from, float to) {
        return from + (to - from) * random.nextFloat();
    }

    /** The turn by {@code angle} about an axis, from {@link StrictMath}. */
    private static Matrix3d about(double x, double y, double z, double angle) {
        var length = Math.sqrt(x * x + y * y + z * z);
        x /= length;
        y /= length;
        z /= length;
        var c = StrictMath.cos(angle);
        var s = StrictMath.sin(angle);
        var t = 1 - c;
        return new Matrix3d(t * x * x + c, t * x * y - s * z, t * x * z + s * y, t * x * y + s * z, t * y * y + c,
                            t * y * z - s * x, t * x * z - s * y, t * y * z + s * x, t * z * z + c);
    }

    static Matrix3d rotation(Random random) {
        var x = random.nextGaussian();
        var y = random.nextGaussian();
        var z = random.nextGaussian();
        return about(x, y, z, range(random, 0, (float) (2 * Math.PI)));
    }

    // Shapes

    static Model box(float x0, float y0, float z0, float x1, float y1, float z1) {
        var corners = new ArrayList<Point3f>();
        for (var c = 0; c < 8; c++) {
            corners.add(new Point3f((c >> 2 & 1) == 0 ? x0 : x1, (c >> 1 & 1) == 0 ? y0 : y1, (c & 1) == 0 ? z0 : z1));
        }
        return Model.of(corners, BOX_FACES);
    }

    private static Model cube(Random random, float least, float most) {
        var x = range(random, least, most);
        var y = range(random, least, most);
        var z = range(random, least, most);
        return box(-x, -y, -z, x, y, z);
    }

    private static Model tetrahedron(Random random, float radius) {
        while (true) {
            var corners = new ArrayList<Point3f>();
            for (var i = 0; i < 4; i++) {
                corners.add(new Point3f(range(random, -radius, radius), range(random, -radius, radius),
                                        range(random, -radius, radius)));
            }
            var a = new Vector3f();
            a.sub(corners.get(1), corners.get(0));
            var b = new Vector3f();
            b.sub(corners.get(2), corners.get(0));
            var c = new Vector3f();
            c.sub(corners.get(3), corners.get(0));
            var cross = new Vector3f();
            cross.cross(a, b);
            if (Math.abs(cross.dot(c)) > 1.5f * radius * radius * radius) {
                return Model.of(corners, TETRA_FACES);
            }
        }
    }

    /**
     * The convex hull of random points: every triple of them with all the others on one side is a face. The sides are
     * told exactly, so that four corners near to one plane give two faces that share an edge and not faces that lie over
     * one another. Points of which four are exactly in one plane are drawn again.
     */
    private static Model hull(Random random, int count, float radius) {
        while (true) {
            var points = new ArrayList<Point3f>();
            for (var i = 0; i < count; i++) {
                points.add(new Point3f(range(random, -radius, radius), range(random, -radius, radius),
                                       range(random, -radius, radius)));
            }
            var faces = faces(points);
            if (faces != null) {
                return new Model(points, faces);
            }
        }
    }

    /** The faces of the hull, or nothing where four of the points are in one plane. */
    private static List<int[]> faces(List<Point3f> points) {
        var count = points.size();
        var faces = new ArrayList<int[]>();
        for (var i = 0; i < count; i++) {
            for (var j = i + 1; j < count; j++) {
                for (var k = j + 1; k < count; k++) {
                    var above = false;
                    var below = false;
                    for (var l = 0; l < count && !(above && below); l++) {
                        if (l == i || l == j || l == k) {
                            continue;
                        }
                        var side = side(points.get(i), points.get(j), points.get(k), points.get(l));
                        if (side == 0) {
                            return null;
                        }
                        above |= side > 0;
                        below |= side < 0;
                    }
                    if (!(above && below)) {
                        faces.add(new int[] { i, j, k });
                    }
                }
            }
        }
        return faces;
    }

    /** Which side of the plane through {@code a}, {@code b} and {@code c} the point is on, exactly. */
    private static int side(Point3f a, Point3f b, Point3f c, Point3f p) {
        double bx = (double) b.x - a.x, by = (double) b.y - a.y, bz = (double) b.z - a.z;
        double cx = (double) c.x - a.x, cy = (double) c.y - a.y, cz = (double) c.z - a.z;
        double px = (double) p.x - a.x, py = (double) p.y - a.y, pz = (double) p.z - a.z;
        var volume = px * (by * cz - bz * cy) + py * (bz * cx - bx * cz) + pz * (bx * cy - by * cx);
        var size = Math.abs(px) * (Math.abs(by * cz) + Math.abs(bz * cy)) + Math.abs(py) * (Math.abs(bz * cx)
        + Math.abs(bx * cz)) + Math.abs(pz) * (Math.abs(bx * cy) + Math.abs(by * cx));
        if (Math.abs(volume) > 1e-12 * size) { // farther from nothing than double arithmetic can be out
            return volume > 0 ? 1 : -1;
        }
        var u = minus(b, a);
        var v = minus(c, a);
        var w = minus(p, a);
        return w[0].multiply(u[1].multiply(v[2]).subtract(u[2].multiply(v[1])))
                   .add(w[1].multiply(u[2].multiply(v[0]).subtract(u[0].multiply(v[2]))))
                   .add(w[2].multiply(u[0].multiply(v[1]).subtract(u[1].multiply(v[0]))))
                   .signum();
    }

    private static BigDecimal[] minus(Point3f to, Point3f from) {
        return new BigDecimal[] { new BigDecimal(to.x).subtract(new BigDecimal(from.x)),
                                  new BigDecimal(to.y).subtract(new BigDecimal(from.y)),
                                  new BigDecimal(to.z).subtract(new BigDecimal(from.z)) };
    }

    /** A ball as a mesh of {@code 4 * around * around} triangles, those at the poles of no area included. */
    private static Model ball(float radius, int around) {
        var corners = new ArrayList<Point3f>();
        var faces = new ArrayList<int[]>();
        for (var i = 0; i <= around; i++) {
            for (var j = 0; j < 2 * around; j++) {
                var down = Math.PI * i / around;
                var turn = Math.PI * j / around;
                corners.add(new Point3f((float) (radius * StrictMath.sin(down) * StrictMath.cos(turn)),
                                        (float) (radius * StrictMath.cos(down)),
                                        (float) (radius * StrictMath.sin(down) * StrictMath.sin(turn))));
            }
        }
        for (var i = 0; i < around; i++) {
            for (var j = 0; j < 2 * around; j++) {
                var a = i * 2 * around + j;
                var b = i * 2 * around + (j + 1) % (2 * around);
                faces.add(new int[] { a, a + 2 * around, b });
                faces.add(new int[] { b, a + 2 * around, b + 2 * around });
            }
        }
        return new Model(corners, faces);
    }

    /** A convex body about one unit across, turned any way. */
    private static Model body(Random random) {
        var shape = switch (random.nextInt(4)) {
            case 0 -> cube(random, 0.2f, 0.7f);
            case 1 -> tetrahedron(random, 0.6f);
            case 2 -> hull(random, 8, 0.6f);
            default -> ball(range(random, 0.3f, 0.7f), 6);
        };
        return shape.turned(rotation(random));
    }

    /** A flat rectangle from {@code origin} along two sides, cut {@code across} by {@code along}. */
    private static Model panel(Point3f origin, Vector3f side, Vector3f other, int across, int along) {
        var corners = new ArrayList<Point3f>();
        var faces = new ArrayList<int[]>();
        for (var i = 0; i <= across; i++) {
            for (var j = 0; j <= along; j++) {
                var p = new Point3f();
                p.scaleAdd((float) i / across, side, origin);
                p.scaleAdd((float) j / along, other, p);
                corners.add(p);
            }
        }
        for (var i = 0; i < across; i++) {
            for (var j = 0; j < along; j++) {
                var at = i * (along + 1) + j;
                faces.add(new int[] { at, at + along + 1, at + along + 2 });
                faces.add(new int[] { at, at + along + 2, at + 1 });
            }
        }
        return new Model(corners, faces);
    }

    private static Model panel(Point3f origin, Vector3f side, Vector3f other, int across) {
        return panel(origin, side, other, across, across);
    }

    /** A floor at height 5 over 10 by 10, its squares' inner corners shifted about in its plane. */
    private static Model floor(Random random) {
        var across = new int[] { 1, 5, 10 }[random.nextInt(3)];
        var flat = panel(new Point3f(0, 5, 0), new Vector3f(10, 0, 0), new Vector3f(0, 0, 10), across);
        var step = 10f / across;
        return new Model(flat.corners().stream().map(p -> {
            var inner = p.x > 0 && p.x < 10 && p.z > 0 && p.z < 10;
            return inner ? new Point3f(p.x + range(random, -0.3f, 0.3f) * step, p.y,
                                       p.z + range(random, -0.3f, 0.3f) * step) : p;
        }).toList(), flat.faces());
    }

    /** The move that puts the body's middle over {@code (x, z)} and its lowest corner at {@code low}. */
    private static Vector3f toStand(Model body, float x, float low, float z) {
        return new Vector3f(x - body.mean(0), low - body.low(1), z - body.mean(2));
    }

    private static Model standing(Model body, float x, float low, float z) {
        return body.moved(toStand(body, x, low, z));
    }

    /** How far down a body can go and stay mostly over what it goes into. */
    private static float sunk(Random random, Model body) {
        var height = body.high(1) - body.low(1);
        var most = Math.min(0.45f * height, 0.8f * (body.mean(1) - body.low(1)));
        return range(random, 0.004f, Math.max(0.005f, most));
    }

    private static Scene scene(String kind, Model body, List<Model> bodyPieces, Model obstacle,
                               List<Model> obstaclePieces, List<Barrier> barriers, Predicate<Vector3d> side, Way way,
                               double reach, Frame frame) {
        var placedPieces = bodyPieces.stream().map(frame::place).toList();
        var placedStill = obstaclePieces.stream().map(frame::place).toList();
        var placedBarriers = barriers.stream().map(b -> new Barrier(frame.place(b.surface()), b.sheet())).toList();
        return new Scene(kind, frame.place(body), frame.place(obstacle), placedPieces, placedStill, placedBarriers,
                         c -> side.test(frame.back(c)), () -> way.in(frame, placedPieces, placedStill), way.searched(),
                         reach, 1e-4, 1, new Vector3f());
    }

    private static Scene scene(String kind, List<Model> bodies, Model obstacle, List<Model> obstaclePieces,
                               List<Barrier> barriers, Predicate<Vector3d> side, Way way, double reach, Frame frame) {
        return scene(kind, Model.all(bodies), bodies, obstacle, obstaclePieces, barriers, side, way, reach, frame);
    }

    private static Frame frame(Random random) {
        return random.nextBoolean() ? Frame.still() : Frame.any(random);
    }

    private static List<Model> pieces(Model sheet, Model... solids) {
        var pieces = new ArrayList<>(sheet.triangles());
        pieces.addAll(Arrays.asList(solids));
        return pieces;
    }

    private static Barrier sheet(Model surface) {
        return new Barrier(surface, true);
    }

    /** The middle of a thin solid: the rectangle from {@code origin} along two sides. */
    private static Barrier middle(float x, float y, float z, Vector3f side, Vector3f other) {
        return new Barrier(panel(new Point3f(x, y, z), side, other, 1), false);
    }

    /** The middle of a slab lying level at height {@code y}, over {@code x0..x1} by {@code z0..z1}. */
    private static Barrier level(float y, float x0, float z0, float x1, float z1) {
        return middle(x0, y, z0, new Vector3f(x1 - x0, 0, 0), new Vector3f(0, 0, z1 - z0));
    }

    /** The middle of an upright wall at {@code x}, over {@code y0..y1} by {@code z0..z1}. */
    private static Barrier upright(float x, float y0, float z0, float y1, float z1) {
        return middle(x, y0, z0, new Vector3f(0, y1 - y0, 0), new Vector3f(0, 0, z1 - z0));
    }

    // A body resting on or pushed into a floor

    static Scene floor(Random random, int index) {
        var floor = floor(random);
        var shape = body(random);
        var down = index % 5 == 0 ? 0 : sunk(random, shape);
        var body = standing(shape, range(random, 3, 7), 5 - down, range(random, 3, 7));
        return scene(down == 0 ? "resting" : "sunk", List.of(body), floor, floor.triangles(), List.of(sheet(floor)),
                     c -> c.y > 5, Way.by(0, down + CLEAR, 0), body.diagonal(), frame(random));
    }

    // A floor and closed pieces in one mesh

    static Scene floorAndSolids(Random random, int index) {
        var frame = frame(random);
        var floor = floor(random);
        var gap = new float[] { 0, 0.01f, -0.05f }[random.nextInt(3)];
        var x = range(random, 3, 6);
        var z = range(random, 3, 6);
        var down = range(random, 0.01f, 0.1f);
        var half = range(random, 0.3f, 0.6f);
        var tall = range(random, 0.3f, 0.8f);
        // half the bodies that go into a crate's side and the floor at once are boxes, half any convex shape
        var shape = random.nextBoolean() ? box(-half, -tall, -half, half, tall, half) : body(random);
        Predicate<Vector3d> over = c -> c.y > 5;
        var lift = down + CLEAR;
        return switch (index % 7) {
            // a low crate standing on the floor pokes into the body from below
            case 0 -> {
                var high = range(random, 0.08f, 0.3f);
                var crate = box(x - 0.15f, 5 + gap, z - 0.15f, x + 0.15f, 5 + gap + high, z + 0.15f);
                var body = box(x - half, 5 - down, z - half, x + half, 5 - down + 2 * tall, z + half);
                yield scene("crate under", List.of(body), floor.and(crate), pieces(floor, crate), List.of(sheet(floor)),
                            over, Way.by(0, down + gap + high + CLEAR, 0), body.diagonal(), frame);
            }
            // the body is in the side of a crate and in the floor
            case 1 -> {
                var crate = box(x - 1, 5 + gap, z - 0.5f, x, 6 + gap, z + 0.5f);
                var in = range(random, 0.02f, 0.2f);
                var body = leaning(shape, x - in, 5 - down, z);
                var right = x - 0.5f;
                yield scene("crate beside", List.of(body), floor.and(crate), pieces(floor, crate),
                            List.of(sheet(floor)), c -> c.y > 5 && c.x > right, Way.by(in + CLEAR, lift, 0),
                            body.diagonal(), frame);
            }
            // the body is in the top of a crate and clear of the floor
            case 2 -> {
                var top = 5.2f + 0.4f * random.nextFloat();
                var crate = box(x - 0.8f, 5 + gap, z - 0.8f, x + 0.8f, top, z + 0.8f);
                var any = body(random);
                var in = sunk(random, any);
                var body = standing(any, x, top - in, z);
                yield scene("on a crate", List.of(body), floor.and(crate), pieces(floor, crate), List.of(sheet(floor)),
                            c -> c.y > top, Way.by(0, in + CLEAR, 0), body.diagonal(), frame);
            }
            // a closed slab for a floor with a crate on it
            case 3 -> {
                var slab = box(0, 4, 0, 10, 5, 10);
                var crate = box(x - 1, 5 + Math.max(0, gap), z - 0.5f, x, 6, z + 0.5f);
                var in = range(random, 0.02f, 0.2f);
                var body = leaning(shape, x - in, 5 - down, z);
                var right = x - 0.5f;
                yield scene("slab and crate", List.of(body), slab.and(crate), List.of(slab, crate),
                            List.of(level(4.5f, 0, 0, 10, 10)), c -> c.y > 5 && c.x > right,
                            Way.by(in + CLEAR, lift, 0), body.diagonal(), frame);
            }
            // a thin solid wall standing on the floor
            case 4 -> {
                var wall = box(x - 0.1f, 5 + gap, z - 2, x, 8, z + 2);
                var in = range(random, 0.01f, 0.04f);
                var body = leaning(shape, x - in, 5 - down, z);
                var right = x - 0.05f;
                yield scene("thin wall", List.of(body), floor.and(wall), pieces(floor, wall),
                            List.of(sheet(floor), upright(right, 5, z - 2, 8, z + 2)),
                            c -> c.y > 5 && c.x > right, Way.by(in + CLEAR, lift, 0), body.diagonal(), frame);
            }
            // a crate whose bottom corners are corners of the floor under it
            case 5 -> {
                var welded = panel(new Point3f(0, 5, 0), new Vector3f(10, 0, 0), new Vector3f(0, 0, 10), 10);
                var at = 3 + random.nextInt(3);
                var crate = box(at - 1, 5, at, at, 6, at + 1);
                var in = range(random, 0.02f, 0.2f);
                var body = leaning(shape, at - in, 5 - down, at + 0.5f);
                var right = at - 0.5f;
                yield scene("welded crate", List.of(body), welded.and(crate), pieces(welded, crate),
                            List.of(sheet(welded)), c -> c.y > 5 && c.x > right, Way.by(in + CLEAR, lift, 0),
                            body.diagonal(), frame);
            }
            // a closed room with walls of a thickness, a crate standing in it
            default -> {
                var shell = box(-1, 3, -1, 11, 11, 11).and(box(0, 5, 0, 10, 10, 10));
                var walls = List.of(box(-1, 3, -1, 11, 5, 11), box(-1, 10, -1, 11, 11, 11), box(-1, 5, -1, 0, 10, 11),
                                    box(10, 5, -1, 11, 10, 11), box(0, 5, -1, 10, 10, 0), box(0, 5, 10, 10, 10, 11));
                var crate = box(x - 1, 5 + Math.max(0.01f, gap), z - 0.5f, x, 6, z + 0.5f);
                var in = range(random, 0.02f, 0.2f);
                var body = leaning(shape, x - in, 5 - down, z);
                var right = x - 0.5f;
                var solids = new ArrayList<>(walls);
                solids.add(crate);
                yield scene("crate in a closed room", List.of(body), shell.and(crate), solids,
                            List.of(level(4, -1, -1, 11, 11)), c -> c.y > 5 && c.x > right,
                            Way.by(in + CLEAR, lift, 0), body.diagonal(), frame);
            }
        };
    }

    /** The body moved so that its least x, its least y and its middle in z are these. */
    private static Model leaning(Model body, float left, float low, float z) {
        return body.moved(left - body.low(0), low - body.low(1), z - body.mean(2));
    }

    // Open meshes with a body inside

    static Scene openMesh(Random random, int index) {
        return switch (index % 3) {
            case 0 -> room(random);
            case 1 -> bowl(random);
            default -> terrain(random);
        };
    }

    /** The floor and four walls of a room 4 by 4 of this height, open at the top, each cut as {@code fine} says. */
    private static List<Model> walls(float height, int fine) {
        var up = new Vector3f(0, height, 0);
        var along = new Vector3f(0, 0, 4);
        var across = new Vector3f(4, 0, 0);
        return List.of(panel(new Point3f(-2, 0, -2), across, along, 1), panel(new Point3f(-2, 0, -2), up, along, 1),
                       panel(new Point3f(2, 0, -2), up, along, 1), panel(new Point3f(-2, 0, -2), across, up, fine),
                       panel(new Point3f(-2, 0, 2), across, up, fine));
    }

    private static Scene room(Random random) {
        var height = random.nextBoolean() ? 2f : 4f;
        var panels = walls(height, random.nextBoolean() ? 1 : 4);
        var room = Model.all(panels);
        var shape = body(random);
        var down = sunk(random, shape);
        var body = standing(shape, range(random, -0.8f, 0.8f), -down, range(random, -0.8f, 0.8f));
        var walls = random.nextInt(3); // none, one wall or two
        var back = new Vector3d(0, down + CLEAR, 0);
        if (walls > 0) {
            var in = range(random, 0.01f, 0.12f);
            body = body.moved(2 - body.high(0) + in, 0, 0);
            back.x = -(in + CLEAR);
        }
        if (walls > 1) {
            var in = range(random, 0.01f, 0.12f);
            body = body.moved(0, 0, 2 - body.high(2) + in);
            back.z = -(in + CLEAR);
        }
        return scene("room, " + walls + " walls", List.of(body), room, room.triangles(),
                     panels.stream().map(MeshContactScenes::sheet).toList(),
                     c -> Math.abs(c.x) < 2 && Math.abs(c.z) < 2 && c.y > 0, Way.by(back.x, back.y, back.z),
                     body.diagonal(), frame(random));
    }

    /** The lower half of a sphere of radius 5 about the origin, open at the top, with the body in its side. */
    private static Scene bowl(Random random) {
        var sphere = ball(5, 16);
        var bowl = new Model(sphere.corners(), sphere.faces()
                                                     .stream()
                                                     .filter(f -> Arrays.stream(f)
                                                                        .allMatch(
                                                                        i -> sphere.corners().get(i).y < 1e-3f))
                                                     .toList());
        var shape = body(random);
        var tilt = range(random, 0, 1);
        var turn = range(random, 0, (float) (2 * Math.PI));
        var way = new Vector3f((float) (StrictMath.sin(tilt) * StrictMath.cos(turn)), (float) -StrictMath.cos(tilt),
                               (float) (StrictMath.sin(tilt) * StrictMath.sin(turn)));
        var out = 5 + range(random, 0.02f, 0.15f);
        var centred = shape.moved(-shape.mean(0), -shape.mean(1), -shape.mean(2));
        var near = 0f;
        var far = 5.5f;
        for (var i = 0; i < 30; i++) {
            var middle = (near + far) / 2;
            var reach = 0f;
            for (var c : centred.corners()) {
                var p = new Point3f(way);
                p.scale(middle);
                p.add(c);
                reach = Math.max(reach, p.distance(new Point3f()));
            }
            if (reach > out) {
                far = middle;
            } else {
                near = middle;
            }
        }
        var at = new Vector3f(way);
        at.scale(near);
        var body = centred.moved(at);
        return scene("bowl", List.of(body), bowl, bowl.triangles(), List.of(sheet(bowl)),
                     c -> c.length() < 5 && c.y < 0.5, Way.toward(-way.x, -way.y, -way.z), body.diagonal(),
                     frame(random));
    }

    private static Scene terrain(Random random) {
        var across = 16;
        var step = 8f / across;
        var heights = new float[across + 1][across + 1];
        var a = range(random, 0.5f, 1.5f);
        var b = range(random, 0.5f, 1.5f);
        var p = range(random, 0, 6);
        var q = range(random, 0, 6);
        for (var i = 0; i <= across; i++) {
            for (var j = 0; j <= across; j++) {
                heights[i][j] = (float) (0.3 * StrictMath.sin(a * (i * step - 4) + p)
                                         + 0.3 * StrictMath.sin(b * (j * step - 4) + q));
            }
        }
        var flat = panel(new Point3f(-4, 0, -4), new Vector3f(8, 0, 0), new Vector3f(0, 0, 8), across);
        var corners = new ArrayList<Point3f>();
        for (var i = 0; i <= across; i++) {
            for (var j = 0; j <= across; j++) {
                corners.add(new Point3f(i * step - 4, heights[i][j], j * step - 4));
            }
        }
        var land = new Model(corners, flat.faces());
        var shape = body(random);
        var body = standing(shape, range(random, -2, 2), 0, range(random, -2, 2));
        var deepest = -Float.MAX_VALUE;
        for (var c : body.corners()) {
            deepest = Math.max(deepest, (float) height(heights, step, c.x, c.z) - c.y);
        }
        body = body.moved(0, deepest - Math.min(range(random, 0.01f, 0.2f), sunk(random, shape)), 0);
        return scene("terrain", List.of(body), land, land.triangles(), List.of(sheet(land)),
                     c -> c.y > height(heights, step, c.x, c.z), Way.toward(0, 1, 0), body.diagonal(), frame(random));
    }

    /** The height of the terrain under a place: the panel's squares are cut from (i, j) to (i + 1, j + 1). */
    private static double height(float[][] heights, float step, double x, double z) {
        var u = (x + 4) / step;
        var v = (z + 4) / step;
        var i = (int) Math.max(0, Math.min(heights.length - 2, Math.floor(u)));
        var j = (int) Math.max(0, Math.min(heights.length - 2, Math.floor(v)));
        var s = u - i;
        var t = v - j;
        return s >= t ? heights[i][j] + s * (heights[i + 1][j] - heights[i][j]) + t * (heights[i + 1][j + 1]
        - heights[i + 1][j]) : heights[i][j] + t * (heights[i][j + 1] - heights[i][j]) + s * (heights[i + 1][j + 1]
        - heights[i][j + 1]);
    }

    // Closed solids against closed solids

    /** An outline in the x, y plane drawn out along z, with the triangles that fill the outline. */
    private static Model prism(float[][] outline, int[][] caps, float depth) {
        var corners = new ArrayList<Point3f>();
        for (var z : new float[] { 0, depth }) {
            for (var p : outline) {
                corners.add(new Point3f(p[0], p[1], z));
            }
        }
        var faces = new ArrayList<int[]>();
        var around = outline.length;
        for (var cap : caps) {
            faces.add(cap);
            faces.add(new int[] { cap[0] + around, cap[1] + around, cap[2] + around });
        }
        for (var i = 0; i < around; i++) {
            var next = (i + 1) % around;
            faces.add(new int[] { i, next, next + around });
            faces.add(new int[] { i, next + around, i + around });
        }
        return new Model(corners, faces);
    }

    /** An L-shaped prism: a base 4 long and 1 high with an upright 1 wide on its left, 2 deep. */
    static Model ell() {
        return prism(new float[][] { { 0, 0 }, { 4, 0 }, { 4, 1 }, { 1, 1 }, { 1, 3 }, { 0, 3 } },
                     new int[][] { { 0, 1, 2 }, { 0, 2, 3 }, { 0, 3, 4 }, { 0, 4, 5 } }, 2);
    }

    private static List<Model> ellPieces() {
        return List.of(box(0, 0, 0, 4, 1, 2), box(0, 1, 0, 1, 3, 2));
    }

    /** A U-shaped prism: a base 1.2 long and 0.3 high with an upright 0.3 wide at each end, 0.5 deep. */
    static Model you() {
        return prism(new float[][] { { 0, 0 }, { 1.2f, 0 }, { 1.2f, 1 }, { 0.9f, 1 }, { 0.9f, 0.3f },
                                     { 0.3f, 0.3f }, { 0.3f, 1 }, { 0, 1 } },
                     new int[][] { { 0, 1, 4 }, { 0, 4, 5 }, { 1, 2, 3 }, { 1, 3, 4 }, { 0, 5, 6 }, { 0, 6, 7 } },
                     0.5f);
    }

    private static List<Model> youPieces() {
        return List.of(box(0, 0, 0, 1.2f, 0.3f, 0.5f), box(0, 0.3f, 0, 0.3f, 1, 0.5f),
                       box(0.9f, 0.3f, 0, 1.2f, 1, 0.5f));
    }

    private static Model solid(Random random) {
        var shape = switch (random.nextInt(4)) {
            case 0 -> cube(random, 0.8f, 2);
            case 1 -> tetrahedron(random, 2);
            case 2 -> hull(random, 10, 1.8f);
            default -> ball(range(random, 1, 2), 6);
        };
        return shape.turned(rotation(random));
    }

    /** A face of a solid, its middle and its way out. */
    private record Face(int index, Point3f on, Vector3f out) {
    }

    private static Face aFace(Random random, Model solid) {
        var centre = new Point3f(solid.mean(0), solid.mean(1), solid.mean(2));
        while (true) {
            var index = random.nextInt(solid.faces().size());
            var face = solid.faces().get(index);
            var a = solid.corners().get(face[0]);
            var first = new Vector3f();
            first.sub(solid.corners().get(face[1]), a);
            var second = new Vector3f();
            second.sub(solid.corners().get(face[2]), a);
            var out = new Vector3f();
            out.cross(first, second);
            if (out.length() < 0.05f) {
                continue;
            }
            out.normalize();
            var on = new Point3f(a);
            on.add(solid.corners().get(face[1]));
            on.add(solid.corners().get(face[2]));
            on.scale(1f / 3);
            var from = new Vector3f();
            from.sub(on, centre);
            if (from.dot(out) < 0) {
                out.negate();
            }
            return new Face(index, on, out);
        }
    }

    private static Way along(Vector3f out, double far) {
        return Way.by(out.x * far, out.y * far, out.z * far);
    }

    /** A body pushed a little way into one face of a solid. */
    static Scene solidShallow(Random random, int index) {
        var down = range(random, 0.01f, 0.12f);
        var shape = body(random);
        if (index % 3 == 2) {
            var places = new float[][] { { 2.5f, 1, 1, 0, 1, 0 }, { 1, 2, 1, 1, 0, 0 }, { 2, 0, 1, 0, -1, 0 },
                                         { 0, 1.5f, 1, -1, 0, 0 }, { 2, 0.5f, 2, 0, 0, 1 } };
            var which = random.nextInt(places.length + 1);
            if (which == places.length) { // into the inner corner, both faces at once
                var body = standing(shape, 0, 1 - down, 1);
                body = body.moved(1 - down - body.low(0), 0, 0);
                return scene("into the corner of an L", List.of(body), ell(), ellPieces(), List.of(),
                             c -> c.y > 1 && c.x > 1, Way.by(down + CLEAR, down + CLEAR, 0), body.diagonal(),
                             frame(random));
            }
            var f = places[which];
            var on = new Point3f(f[0], f[1], f[2]);
            var out = new Vector3f(f[3], f[4], f[5]);
            var body = pushed(shape, on, out, down);
            while (meetsTheL(body, out, down + CLEAR)) { // a big body reaches the other arm: the face's way is not its
                body = pushed(body(random), on, out, down);
            }
            return scene("into an L", List.of(body), ell(), ellPieces(), List.of(), beyond(on, out),
                         along(out, down + CLEAR), body.diagonal(), frame(random));
        }
        var solid = solid(random);
        var face = aFace(random, solid);
        var body = pushed(shape, face.on(), face.out(), down);
        return scene("into a convex solid", List.of(body), solid, List.of(solid), List.of(),
                     beyond(face.on(), face.out()), along(face.out(), down + CLEAR), body.diagonal(), frame(random));
    }

    private static boolean meetsTheL(Model body, Vector3f out, double far) {
        var f = (float) far;
        var placed = body.moved(out.x * f, out.y * f, out.z * f);
        return MeshContactOracle.overlap(MeshContactGrader.parts(List.of(placed), new Vector3f()),
                                         MeshContactGrader.parts(ellPieces(), new Vector3f()), 1e-4);
    }

    /** The body with its middle out from {@code on} along {@code out} and its nearest corner {@code down} under it. */
    private static Model pushed(Model shape, Point3f on, Vector3f out, float down) {
        var centred = shape.moved(-shape.mean(0), -shape.mean(1), -shape.mean(2));
        var lowest = Float.MAX_VALUE;
        for (var c : centred.corners()) {
            lowest = Math.min(lowest, c.x * out.x + c.y * out.y + c.z * out.z);
        }
        var at = new Vector3f(out);
        at.scale(-lowest - down);
        at.add(new Vector3f(on));
        return centred.moved(at);
    }

    private static Predicate<Vector3d> beyond(Point3f on, Vector3f out) {
        return c -> (c.x - on.x) * out.x + (c.y - on.y) * out.y + (c.z - on.z) * out.z > 0;
    }

    /** A ring about the y axis and the convex prisms, from one cross section to the next, that it is made of. */
    static Model ring(int along, int round) {
        var corners = new ArrayList<Point3f>();
        var faces = new ArrayList<int[]>();
        for (var i = 0; i < along; i++) {
            for (var j = 0; j < round; j++) {
                var u = 2 * Math.PI * i / along;
                var v = 2 * Math.PI * j / round;
                var out = 1.5 + 0.4 * StrictMath.cos(v);
                corners.add(new Point3f((float) (out * StrictMath.cos(u)), (float) (0.4 * StrictMath.sin(v)),
                                        (float) (out * StrictMath.sin(u))));
            }
        }
        for (var i = 0; i < along; i++) {
            for (var j = 0; j < round; j++) {
                var a = i * round + j;
                var b = (i + 1) % along * round + j;
                var c = i * round + (j + 1) % round;
                var d = (i + 1) % along * round + (j + 1) % round;
                faces.add(new int[] { a, b, c });
                faces.add(new int[] { c, b, d });
            }
        }
        return new Model(corners, faces);
    }

    private static List<Model> ringPieces(Model ring, int along, int round) {
        var pieces = new ArrayList<Model>();
        for (var i = 0; i < along; i++) {
            var corners = new ArrayList<Point3f>();
            var faces = new ArrayList<int[]>();
            for (var side = 0; side < 2; side++) {
                for (var j = 0; j < round; j++) {
                    corners.add(ring.corners().get((i + side) % along * round + j));
                }
            }
            for (var j = 0; j < round; j++) {
                var next = (j + 1) % round;
                faces.add(new int[] { j, round + j, next });
                faces.add(new int[] { next, round + j, round + next });
            }
            for (var j = 1; j < round - 1; j++) {
                faces.add(new int[] { 0, j, j + 1 });
                faces.add(new int[] { round, round + j, round + j + 1 });
            }
            pieces.add(new Model(corners, faces));
        }
        return pieces;
    }

    /** A body pushed a little way into a face of a ring, whose surface curves and which is not convex. */
    static Scene ringShallow(Random random, int index) {
        var along = 16;
        var round = 8;
        var ring = ring(along, round);
        var down = range(random, 0.02f, 0.12f);
        var shape = index % 2 == 0 ? body(random) : ball(range(random, 0.3f, 0.7f), 6).turned(rotation(random));
        var i = random.nextInt(along);
        var j = random.nextInt(round);
        var on = new Point3f();
        for (var side = 0; side < 2; side++) {
            on.add(ring.corners().get((i + side) % along * round + j));
            on.add(ring.corners().get((i + side) % along * round + (j + 1) % round));
        }
        on.scale(0.25f);
        var u = 2 * Math.PI * (i + 0.5) / along;
        var v = 2 * Math.PI * (j + 0.5) / round;
        var out = new Vector3f((float) (StrictMath.cos(v) * StrictMath.cos(u)), (float) StrictMath.sin(v),
                               (float) (StrictMath.cos(v) * StrictMath.sin(u)));
        out.normalize();
        var body = pushed(shape, on, out, down);
        return scene("into a ring", List.of(body), ring, ringPieces(ring, along, round), List.of(), beyond(on, out),
                     Way.toward(out.x, out.y, out.z), body.diagonal(), frame(random));
    }

    /** Two solids far into one another: any move that takes them apart is right, so no side is the maker's. */
    static Scene solidDeep(Random random, int index) {
        var frame = frame(random);
        switch (index % 4) {
            case 0 -> { // boxes along the axes, as a resolver's broad phase meets them
                var first = randomBox(random);
                var second = randomBox(random);
                return deep("two boxes", first, second, List.of(second), Frame.still());
            }
            case 1 -> {
                var first = body(random);
                var second = solid(random);
                var shift = new Vector3f((float) random.nextGaussian(), (float) random.nextGaussian(),
                                         (float) random.nextGaussian());
                shift.normalize();
                shift.scale(range(random, 0.3f, 1.6f));
                first = first.moved(shift);
                return deep("two convex solids", first, second, List.of(second), frame);
            }
            case 2 -> {
                var radius = random.nextBoolean() ? 1f : range(random, 0.4f, 1f);
                var shift = new Vector3f((float) random.nextGaussian(), (float) random.nextGaussian(),
                                         (float) random.nextGaussian());
                shift.normalize();
                shift.scale(range(random, 1 - radius + 0.2f, 1 + radius - 0.05f));
                var first = ball(radius, 6).turned(rotation(random)).moved(shift);
                var second = ball(1, 8);
                return deep("two balls", first, second, List.of(second), frame);
            }
            default -> {
                var first = body(random).moved(range(random, 0, 3), range(random, 0, 2), range(random, 0.3f, 1.7f));
                return deep("in an L", first, ell(), ellPieces(), frame);
            }
        }
    }

    private static Scene deep(String kind, Model first, Model second, List<Model> secondPieces, Frame frame) {
        var reach = first.diagonal() + second.diagonal();
        var apart = new Vector3d(first.mean(0) - second.mean(0), first.mean(1) - second.mean(1),
                                 first.mean(2) - second.mean(2));
        if (apart.lengthSquared() < 1e-6) {
            apart.set(0, 1, 0);
        }
        apart.normalize();
        apart.scale(0.75 * reach); // far enough to clear both, and short enough to be an answer
        return scene(kind, List.of(first), second, secondPieces, List.of(), c -> true,
                     Way.by(apart.x, apart.y, apart.z), reach, frame);
    }

    private static Model randomBox(Random random) {
        var x = 2 * random.nextFloat();
        var y = 2 * random.nextFloat();
        var z = 2 * random.nextFloat();
        return box(x, y, z, x + range(random, 0.5f, 2.5f), y + range(random, 0.5f, 2.5f), z + range(random, 0.5f, 2.5f));
    }

    // Flat meshes

    /** A flat convex polygon of 3 to 6 corners in the x, y plane, about one unit across. */
    private static Model plate(Random random) {
        var count = 3 + random.nextInt(4);
        var corners = new ArrayList<Point3f>();
        var faces = new ArrayList<int[]>();
        for (var i = 0; i < count; i++) {
            var turn = 2 * Math.PI * i / count;
            var radius = 0.7;
            corners.add(new Point3f((float) (radius * StrictMath.cos(turn)), (float) (radius * StrictMath.sin(turn)),
                                    0));
        }
        for (var i = 1; i < count - 1; i++) {
            faces.add(new int[] { 0, i, i + 1 });
        }
        return new Model(corners, faces);
    }

    /** A plate stood up, spun in its plane, leant and turned: never within 30 degrees of lying down. */
    private static Model stood(Random random) {
        return plate(random).turned(about(0, 0, 1, range(random, 0, 6.3f)))
                            .turned(about(1, 0, 0, range(random, -1, 1)))
                            .turned(about(0, 1, 0, range(random, 0, 6.3f)));
    }

    static Scene flat(Random random, int index) {
        var frame = frame(random);
        switch (index % 5) {
            case 0 -> { // a plate standing in a floor
                var floor = floor(random);
                var shape = stood(random);
                var x = range(random, 3, 7);
                var down = sunk(random, shape);
                var body = standing(shape, x, 5 - down, range(random, 3, 7));
                return scene("plate in floor", List.of(body), floor, floor.triangles(), List.of(sheet(floor)),
                             c -> c.y > 5, Way.by(0, down + CLEAR, 0), body.diagonal(), frame);
            }
            case 1 -> { // a plate standing in a solid
                var shape = stood(random);
                var solid = box(-2, -1, -2, 2, 0, 2);
                var x = range(random, -0.5f, 0.5f);
                var down = range(random, 0.01f, 0.12f);
                var body = standing(shape, x, -down, range(random, -0.5f, 0.5f));
                return scene("plate in solid", List.of(body), solid, List.of(solid),
                             List.of(level(-0.5f, -2, -2, 2, 2)), c -> c.y > 0, Way.by(0, down + CLEAR, 0),
                             body.diagonal(), frame);
            }
            case 2 -> { // a box in a flat square
                var square = panel(new Point3f(-2, 0, -2), new Vector3f(4, 0, 0), new Vector3f(0, 0, 4),
                                   1 + random.nextInt(3));
                var shape = body(random);
                var x = range(random, -0.8f, 0.8f);
                var down = sunk(random, shape);
                var body = standing(shape, x, -down, range(random, -0.8f, 0.8f));
                return scene("solid in flat", List.of(body), square, square.triangles(), List.of(sheet(square)),
                             c -> c.y > 0, Way.by(0, down + CLEAR, 0), body.diagonal(), frame);
            }
            case 3 -> { // a plate standing in a flat square
                var square = panel(new Point3f(-2, 0, -2), new Vector3f(4, 0, 0), new Vector3f(0, 0, 4), 1);
                var shape = stood(random);
                var x = range(random, -0.8f, 0.8f);
                var down = sunk(random, shape);
                var body = standing(shape, x, -down, range(random, -0.8f, 0.8f));
                return scene("plate in flat", List.of(body), square, square.triangles(), List.of(sheet(square)),
                             c -> c.y > 0, Way.by(0, down + CLEAR, 0), body.diagonal(), frame);
            }
            default -> { // an L-shaped flat mesh stood in the top of a solid
                var solid = box(-2, -1, -2, 2, 0, 2);
                var foot = panel(new Point3f(0, 0, 0), new Vector3f(1, 0, 0), new Vector3f(0, 0.4f, 0), 1);
                var leg = panel(new Point3f(0, 0.4f, 0), new Vector3f(0.4f, 0, 0), new Vector3f(0, 0.8f, 0), 1);
                var down = range(random, 0.01f, 0.12f);
                var turn = about(0, 1, 0, range(random, 0, 6.3f));
                var placedFoot = foot.turned(turn).moved(0, -down, 0);
                var placedLeg = leg.turned(turn).moved(0, -down, 0);
                return scene("L plate in solid", List.of(placedFoot, placedLeg), solid, List.of(solid),
                             List.of(level(-0.5f, -2, -2, 2, 2)), c -> c.y > 0, Way.by(0, down + CLEAR, 0), 1.5, frame);
            }
        }
    }

    // Meshes with slivers that collapse to no area when moved far from the origin

    private static Model snapped(Model model) {
        return new Model(model.corners()
                              .stream()
                              .map(c -> new Point3f(Math.round(c.x * 64) / 64f, Math.round(c.y * 64) / 64f,
                                                    Math.round(c.z * 64) / 64f))
                              .toList(), model.faces());
    }

    /** A closed mesh with one edge split a thousandth from its end: two of its triangles are slivers. */
    private static Model slivered(Random random, Model model) {
        int from;
        int to;
        do { // not an edge that is itself the short side of an earlier split
            var face = model.faces().get(random.nextInt(model.faces().size()));
            from = face[0];
            to = face[1];
        } while (model.corners().get(from).distance(model.corners().get(to)) < 0.01f);
        var start = from;
        var end = to;
        var corners = new ArrayList<>(model.corners());
        var along = new Vector3f();
        along.sub(corners.get(to), corners.get(from));
        along.normalize();
        along.scale(0.001f);
        var split = new Point3f(corners.get(from));
        split.add(along);
        corners.add(split);
        var added = corners.size() - 1;
        var faces = new ArrayList<int[]>();
        for (var f : model.faces()) {
            var has = false;
            for (var i = 0; i < 3; i++) {
                var a = f[i];
                var b = f[(i + 1) % 3];
                if (a == start && b == end || a == end && b == start) {
                    var c = f[(i + 2) % 3];
                    faces.add(new int[] { a, added, c });
                    faces.add(new int[] { added, b, c });
                    has = true;
                }
            }
            if (!has) {
                faces.add(f);
            }
        }
        return new Model(corners, faces);
    }

    private static float far(Random random) {
        return (random.nextBoolean() ? 1 : -1) * new float[] { 65536, 100000, 131072 }[random.nextInt(3)];
    }

    static Scene collapsing(Random random, int index) {
        var down = random.nextBoolean() ? 0.125f : 0.25f;
        var x = Math.round(range(random, 0.3f, 0.6f) * 64) / 64f;
        var y = Math.round(range(random, 0.3f, 0.6f) * 64) / 64f;
        var z = Math.round(range(random, 0.3f, 0.6f) * 64) / 64f;
        var at = new Vector3f(far(random), far(random), far(random));
        var shape = box(-x, -y, -z, x, y, z);
        var floor = panel(new Point3f(0, 5, 0), new Vector3f(10, 0, 0), new Vector3f(0, 0, 10), 5);
        var inCorner = shape.moved(1 - down + x, 1 - down + y, 1);
        var onBase = shape.moved(2.5f, 1 - down + y, 1);
        var onFloor = shape.moved(5, 5 - down + y, 5);
        Predicate<Vector3d> overBase = c -> c.y > 1;
        Predicate<Vector3d> inside = c -> c.y > 1 && c.x > 1;
        Predicate<Vector3d> overFloor = c -> c.y > 5;
        var up = new Vector3d(0, down, 0);
        var out = new Vector3d(down, down, 0);
        var sheets = List.of(sheet(floor));
        return switch (index % 6) {
            case 0 -> collapsed("sliver body into an L", slivers(random, onBase), ell(), onBase, ellPieces(),
                                List.of(), overBase, up, at);
            case 1 -> collapsed("sliver body into a floor", slivers(random, onFloor), floor, onFloor,
                                floor.triangles(), sheets, overFloor, up, at);
            case 2 -> collapsed("body into a sliver L", onBase, slivers(random, ell()), onBase, ellPieces(), List.of(),
                                overBase, up, at);
            case 3 -> collapsed("sliver body into the corner of an L", slivers(random, inCorner), ell(), inCorner,
                                ellPieces(), List.of(), inside, out, at);
            case 4 -> collapsed("body into the corner of a sliver L", inCorner, slivers(random, ell()), inCorner,
                                ellPieces(), List.of(), inside, out, at);
            default -> collapsed("body into a sliver floor", onFloor, slivers(random, floor), onFloor,
                                 floor.triangles(), sheets, overFloor, up, at);
        };
    }

    private static Model slivers(Random random, Model model) {
        for (var i = 0; i < 4; i++) {
            model = slivered(random, model);
        }
        return model;
    }

    private static Scene collapsed(String kind, Model mesh, Model obstacle, Model body, List<Model> obstaclePieces,
                                   List<Barrier> barriers, Predicate<Vector3d> side, Vector3d back, Vector3f offset) {
        // 0.03 is two steps of the last place at 131072, where these are met: of a push of 0.125 as much as 0.029 may
        // be left and count as clear
        return new Scene(kind, mesh, obstacle, List.of(body), obstaclePieces, barriers, side, () -> back, false,
                         body.diagonal(), 0.03, 1, offset);
    }

    // Meshes of several pieces

    static Scene multiPiece(Random random, int index) {
        var frame = frame(random);
        switch (index % 4) {
            case 0 -> { // two bodies in one mesh over a floor
                var floor = floor(random);
                var first = body(random);
                var second = body(random);
                var firstDown = sunk(random, first);
                first = standing(first, 3, 5 - firstDown, range(random, 3, 7));
                var above = random.nextInt(4) == 0;
                var secondDown = above ? 0 : sunk(random, second);
                second = standing(second, 7, above ? 5.2f : 5 - secondDown, range(random, 3, 7));
                return scene("two pieces over a floor", List.of(first, second), floor, floor.triangles(),
                             List.of(sheet(floor)), c -> c.y > 5,
                             Way.by(0, Math.max(firstDown, secondDown) + CLEAR, 0),
                             Math.max(first.diagonal(), second.diagonal()), frame);
            }
            case 1 -> { // one body in two solids
                var left = box(-2, -1, -1, 0, 1, 1);
                var floor = box(-2, -2, -1, 4, -1.2f, 1);
                var in = range(random, 0.02f, 0.15f);
                var down = range(random, 0.02f, 0.15f);
                var half = range(random, 0.3f, 0.6f);
                var body = box(-in, -1.2f - down, -half, 2 * half - in, -1.2f - down + 2 * half, half);
                return scene("in two solids", List.of(body), left.and(floor), List.of(left, floor),
                             List.of(upright(-1, -1, -1, 1, 1), level(-1.6f, -2, -1, 4, 1)),
                             c -> c.x > 0 && c.y > -1.2f, Way.by(in + CLEAR, down + CLEAR, 0), body.diagonal(), frame);
            }
            case 2 -> { // a floor and a wall, both sheets
                var floor = floor(random);
                var wall = panel(new Point3f(2, 5, 0), new Vector3f(0, 4, 0), new Vector3f(0, 0, 10),
                                 1 + random.nextInt(4));
                var shape = body(random);
                var down = sunk(random, shape);
                var body = standing(shape, 0, 5 - down, range(random, 3, 7));
                var in = range(random, 0.01f, 0.12f);
                body = body.moved(2 - body.low(0) - in, 0, 0);
                var sheets = floor.and(wall);
                return scene("floor and wall", List.of(body), sheets, sheets.triangles(),
                             List.of(sheet(floor), sheet(wall)), c -> c.y > 5 && c.x > 2,
                             Way.by(in + CLEAR, down + CLEAR, 0), body.diagonal(), frame);
            }
            default -> { // a body lying across separate blocks of one height
                var blocks = new ArrayList<Model>();
                for (var i = 0; i < 3; i++) {
                    var x = i * 1.2f;
                    blocks.add(box(x, -1, -1, x + 0.8f, 0, 1));
                }
                var down = range(random, 0.02f, 0.15f);
                var half = range(random, 0.3f, 0.5f);
                var body = box(range(random, 0, 0.6f), -down, -half, range(random, 2.4f, 3.2f), 2 * half - down, half);
                return scene("across blocks", List.of(body), Model.all(blocks), blocks,
                             List.of(level(-0.5f, 0, -1, 3.2f, 1)), c -> c.y > 0, Way.by(0, down + CLEAR, 0),
                             body.diagonal(), frame);
            }
        }
    }

    // Meshes that touch or only just miss

    static Scene touching(Random random, int index) {
        var gap = new float[] { 0, 0, 0.001f, 0.01f, 0.1f }[random.nextInt(5)];
        var x = range(random, 0.2f, 0.7f);
        var y = range(random, 0.2f, 0.7f);
        var z = range(random, 0.2f, 0.7f);
        var square = index % 2 == 0 ? Frame.still() : Frame.any(random);
        var up = Way.by(0, CLEAR, 0);
        switch (index % 4) {
            case 0 -> {
                var floor = floor(random);
                var body = box(4 - x, 5 + gap, 4 - z, 4 + x, 5 + gap + 2 * y, 4 + z);
                return scene("on a floor, gap " + gap, List.of(body), floor, floor.triangles(), List.of(sheet(floor)),
                             c -> c.y > 5, up, 0.05, square);
            }
            case 1 -> {
                var block = box(-1, -1, -1, 1, 0, 1);
                var aside = range(random, -0.8f, 0.8f);
                var body = box(aside - x, gap, -z, aside + x, gap + 2 * y, z);
                return scene("on a block, gap " + gap, List.of(body), block, List.of(block),
                             List.of(level(-0.5f, -1, -1, 1, 1)), c -> c.y > 0, up, 0.05, square);
            }
            case 2 -> {
                var solid = solid(random);
                var top = solid.high(1);
                var shape = body(random);
                var apart = Math.max(gap, 0.001f);
                var body = standing(shape, solid.mean(0), top + apart, solid.mean(2));
                return scene("near a solid, gap " + apart, List.of(body), solid, List.of(solid), List.of(),
                             c -> c.y > top, up, 0.05, square);
            }
            default -> {
                var floor = floor(random);
                var crate = box(3, 5, 3, 5, 5.5f, 5);
                var body = box(4 - x, 5.5f + gap, 4 - z, 4 + x, 5.5f + gap + 2 * y, 4 + z);
                return scene("on a crate on a floor, gap " + gap, List.of(body), floor.and(crate), pieces(floor, crate),
                             List.of(sheet(floor)), c -> c.y > 5.5f, up, 0.05, square);
            }
        }
    }

    // A floor with a wall that leans

    static Scene leaningWall(Random random, int index) {
        var floor = floor(random);
        var x = range(random, 3, 5);
        var z = range(random, 4, 6);
        var lean = StrictMath.toRadians(range(random, 0.1f, 30)) * (index % 2 == 0 ? 1 : -1);
        var turn = about(0, 0, 1, -lean); // a lean above nothing carries the top of the wall out over the body
        var hinge = new Vector3f(x, 5, z);
        var back = new Vector3f(-x, -5, -z);
        var wall = box(x - 1, 4.5f, z - 1.5f, x, 8, z + 1.5f).moved(back).turned(turn).moved(hinge);
        var mid = panel(new Point3f(x - 0.5f, 4.5f, z - 1.5f), new Vector3f(0, 3.5f, 0), new Vector3f(0, 0, 3), 1)
        .moved(back)
        .turned(turn)
        .moved(hinge);
        var half = range(random, 0.3f, 0.6f);
        var tall = range(random, 0.3f, 0.6f);
        var down = range(random, 0.01f, 0.1f);
        var in = range(random, 0.02f, 0.2f);
        var slope = (float) StrictMath.tan(lean);
        var low = 5 - down;
        var high = low + 2 * tall;
        // the face of the wall the body meets is at x + (y - 5) * slope; the body goes in farthest where that is farthest
        var face = Math.max(x + (low - 5) * slope, x + (high - 5) * slope);
        var body = box(face - in, low, z - half, face - in + 2 * half, high, z + half);
        var cos = StrictMath.cos(lean);
        var sin = StrictMath.sin(lean);
        Predicate<Vector3d> side = c -> c.y > 5 && (c.x - x) * cos - (c.y - 5) * sin > -0.5;
        return scene("leaning wall", List.of(body), floor.and(wall), pieces(floor, wall),
                     List.of(sheet(floor), new Barrier(mid, false)), side,
                     Way.by(in + Math.max(0, down * slope) + CLEAR, down + CLEAR, 0), 2 * body.diagonal(),
                     frame(random));
    }

    // A ball on a floor

    static Scene ballOnFloor(Random random, int index) {
        var floor = floor(random);
        var radius = range(random, 0.3f, 1);
        var shape = ball(radius, index % 2 == 0 ? 6 : 8).turned(rotation(random));
        var down = index % 5 == 0 ? 0 : range(random, 0.004f, 0.45f * radius);
        var body = standing(shape, range(random, 3, 7), 5 - down, range(random, 3, 7));
        return scene("ball on a floor", List.of(body), floor, floor.triangles(), List.of(sheet(floor)), c -> c.y > 5,
                     Way.by(0, down + CLEAR, 0), body.diagonal(), frame(random));
    }

    // A moving body that is not convex

    static Scene concaveBody(Random random, int index) {
        var shape = switch (index % 3) {
            case 0 -> ell().scaled(0.25f);
            case 1 -> you();
            default -> ring(16, 8).scaled(0.3f);
        };
        var parts = switch (index % 3) {
            case 0 -> ellPieces().stream().map(p -> p.scaled(0.25f)).toList();
            case 1 -> youPieces();
            default -> ringPieces(ring(16, 8), 16, 8).stream().map(p -> p.scaled(0.3f)).toList();
        };
        var turn = rotation(random);
        var turned = shape.turned(turn);
        var down = range(random, 0.004f, 0.15f);
        var move = toStand(turned, range(random, 3, 7), 5 - down, range(random, 3, 7));
        var body = turned.moved(move);
        var bodyPieces = parts.stream().map(p -> p.turned(turn).moved(move)).toList();
        var block = index % 2 == 1;
        var floor = floor(random);
        var obstacle = block ? box(0, 4, 0, 10, 5, 10) : floor;
        return scene(block ? "concave body on a block" : "concave body on a floor", body, bodyPieces, obstacle,
                     block ? List.of(obstacle) : floor.triangles(),
                     List.of(block ? level(4.5f, 0, 0, 10, 10) : sheet(floor)), c -> c.y > 5,
                     Way.by(0, down + CLEAR, 0), body.diagonal(), frame(random));
    }

    // Obstacles of great extent

    static Scene extent(Random random, int index) {
        var size = (float) StrictMath.pow(10, range(random, 3, 6.3f));
        var half = size / 2;
        var down = range(random, 0.02f, 0.12f);
        var x = range(random, -5, 0);
        var z = range(random, -5, 5);
        var speck = Model.of(List.of(new Point3f(half, 3, half), new Point3f(half + 1, 3, half),
                                     new Point3f(half, 3, half + 1)), new int[][] { { 0, 1, 2 } });
        Predicate<Vector3d> over = c -> c.y > 0;
        var frame = Frame.still();
        switch (index % 3) {
            case 0 -> { // a closed slab, and a speck far off
                var slab = box(-half, -1, -half, half, 0, half);
                var body = box(x, -down, z, x + 1, 1 - down, z + 1);
                return scene("great slab", List.of(body), slab.and(speck), pieces(speck, slab),
                             List.of(level(-0.5f, -10, -10, 10, 10)), over, Way.by(0, down + CLEAR, 0),
                             body.diagonal(), frame);
            }
            case 1 -> { // the slab with a low wall on it, the body in both
                var slab = box(-half, -1, -half, half, 0, half);
                var wall = box(2, 0, -8, 2.1f, 1.5f, 8);
                var in = range(random, 0.02f, 0.12f);
                var body = box(1 + in, -down, z, 2 + in, 1 - down, z + 1);
                return scene("great slab and wall", List.of(body), slab.and(wall), List.of(slab, wall),
                             List.of(level(-0.5f, -10, -10, 10, 10), upright(2.05f, 0, -8, 1.5f, 8)),
                             c -> c.y > 0 && c.x < 2.05, Way.by(-(in + CLEAR), down + CLEAR, 0), body.diagonal(), frame);
            }
            default -> { // a flat floor
                var floor = panel(new Point3f(-half, 0, -half), new Vector3f(size, 0, 0), new Vector3f(0, 0, size), 1);
                var body = box(x, -down, z, x + 1, 1 - down, z + 1);
                return scene("great floor", List.of(body), floor, floor.triangles(), List.of(sheet(floor)), over,
                             Way.by(0, down + CLEAR, 0), body.diagonal(), frame);
            }
        }
    }

    // A floor of long thin triangles

    static Scene longThin(Random random, int index) {
        var strips = 100 + random.nextInt(200);
        Model floor;
        if (index % 2 == 0) {
            floor = panel(new Point3f(0, 5, 0), new Vector3f(10, 0, 0), new Vector3f(0, 0, 10), 1, strips);
        } else { // a fan from a corner: slivers that all meet there
            var corners = new ArrayList<Point3f>();
            corners.add(new Point3f(0, 5, 0));
            var half = strips / 2;
            for (var i = 0; i <= half; i++) {
                corners.add(new Point3f(10, 5, 10f * i / half));
            }
            for (var i = half - 1; i >= 0; i--) {
                corners.add(new Point3f(10f * i / half, 5, 10));
            }
            var faces = new ArrayList<int[]>();
            for (var i = 1; i < corners.size() - 1; i++) {
                faces.add(new int[] { 0, i + 1, i });
            }
            floor = new Model(corners, faces);
        }
        var shape = body(random);
        var down = sunk(random, shape);
        var body = standing(shape, range(random, 3, 7), 5 - down, range(random, 3, 7));
        return scene("long thin triangles", List.of(body), floor, floor.triangles(), List.of(sheet(floor)),
                     c -> c.y > 5, Way.by(0, down + CLEAR, 0), body.diagonal(), frame(random));
    }

    // A floor with a hole, the body over its rim

    static Scene floorWithHole(Random random, int index) {
        var whole = panel(new Point3f(0, 5, 0), new Vector3f(10, 0, 0), new Vector3f(0, 0, 10), 10);
        var faces = new ArrayList<int[]>();
        for (var i = 0; i < 10; i++) {
            for (var j = 0; j < 10; j++) {
                if (i < 4 || i > 5 || j < 4 || j > 5) {
                    faces.add(whole.faces().get((i * 10 + j) * 2));
                    faces.add(whole.faces().get((i * 10 + j) * 2 + 1));
                }
            }
        }
        var floor = new Model(whole.corners(), faces);
        var shape = body(random);
        var down = sunk(random, shape);
        var near = range(random, -0.1f, 0.4f);
        var along = range(random, 4.5f, 5.5f);
        var at = switch (index % 4) {
            case 0 -> new Point3f(4 + near, 0, along);
            case 1 -> new Point3f(6 - near, 0, along);
            case 2 -> new Point3f(along, 0, 4 + near);
            default -> new Point3f(along, 0, 6 - near);
        };
        var body = standing(shape, at.x, 5 - down, at.z);
        return scene("floor with a hole", List.of(body), floor, floor.triangles(), List.of(sheet(floor)), c -> c.y > 5,
                     Way.by(0, down + CLEAR, 0), body.diagonal(), frame(random));
    }

    // Blocks that share faces

    static Scene sharedFaces(Random random, int index) {
        var blocks = new ArrayList<Model>();
        for (var i = 0; i < 3; i++) {
            for (var j = 0; j < 3; j++) {
                blocks.add(box(i, -1, j, i + 1, 0, j + 1));
            }
        }
        var shape = body(random);
        var down = sunk(random, shape);
        var body = standing(shape, range(random, 0.8f, 2.2f), -down, range(random, 0.8f, 2.2f));
        return scene("blocks sharing faces", List.of(body), Model.all(blocks), blocks,
                     List.of(level(-0.5f, 0, 0, 3, 3)), c -> c.y > 0, Way.by(0, down + CLEAR, 0), body.diagonal(),
                     frame(random));
    }

    // A body whose middle has passed the surface it was put on

    static Scene sunkPastMiddle(Random random, int index) {
        var shape = body(random);
        var half = shape.mean(1) - shape.low(1);
        var down = half + range(random, 0.05f, 0.9f) * (shape.high(1) - shape.mean(1));
        var body = standing(shape, range(random, 3, 7), 5 - down, range(random, 3, 7));
        var floor = floor(random);
        var slab = index % 2 == 1;
        var obstacle = slab ? box(0, 2, 0, 10, 5, 10) : floor;
        return scene(slab ? "past its middle into a slab" : "past its middle through a floor", List.of(body), obstacle,
                     slab ? List.of(obstacle) : floor.triangles(),
                     List.of(slab ? level(3.5f, 0, 0, 10, 10) : sheet(floor)), c -> c.y > 5,
                     Way.by(0, down + CLEAR, 0), body.diagonal(), frame(random));
    }

    // Scaled and offset copies of other scenes

    static Scene scaledCopy(Random random, int index) {
        var factor = new float[] { 0.05f, 20, 100 }[index % 3];
        var far = factor * new float[] { 0, 100, 1000 }[random.nextInt(3)];
        var offset = new Vector3f(far * (random.nextBoolean() ? 1 : -1), far * (random.nextBoolean() ? 1 : -1),
                                  far * (random.nextBoolean() ? 1 : -1));
        var original = switch (random.nextInt(3)) {
            case 0 -> floor(random, index);
            case 1 -> floorAndSolids(random, index);
            default -> solidShallow(random, index);
        };
        var largest = 0f;
        for (var model : List.of(original.body(), original.obstacle())) {
            for (var c : model.corners()) {
                largest = Math.max(largest, Math.max(Math.abs(c.x), Math.max(Math.abs(c.y), Math.abs(c.z))));
            }
        }
        var tolerance = Math.max(1e-4 * factor, 2 * Math.ulp(largest * factor + far));
        return new Scene("scaled by " + factor, original.body().scaled(factor), original.obstacle().scaled(factor),
                         original.bodyPieces().stream().map(m -> m.scaled(factor)).toList(),
                         original.obstaclePieces().stream().map(m -> m.scaled(factor)).toList(),
                         original.barriers()
                                 .stream()
                                 .map(b -> new Barrier(b.surface().scaled(factor), b.sheet()))
                                 .toList(), c -> {
            var back = new Vector3d(c);
            back.scale(1.0 / factor);
            return original.side().test(back);
        }, () -> {
            var way = new Vector3d(original.way().get());
            way.scale(factor);
            return way;
        }, original.searched(), original.reach() * factor, tolerance, factor, offset);
    }

    // A thin wall with a body on each side

    static Scene thinWall(Random random, int index) {
        var side = index % 2 == 0 ? 1 : -1;
        var solid = index % 4 >= 2;
        var thick = solid ? 0.05f : 0;
        var wall = solid ? box(5 - thick, 0, 0, 5 + thick, 4, 4)
                         : panel(new Point3f(5, 0, 0), new Vector3f(0, 4, 0), new Vector3f(0, 0, 4),
                                 1 + random.nextInt(4));
        var in = range(random, 0.01f, 0.2f);
        var gap = range(random, 0.5f, 1);
        var first = body(random);
        var second = body(random);
        // the first goes into the face on its side, the second stands off the face on the other
        first = first.moved(side > 0 ? 5 + thick - in - first.low(0) : 5 - thick + in - first.high(0),
                            range(random, 1.5f, 2.5f) - first.mean(1), range(random, 1.5f, 2.5f) - first.mean(2));
        second = second.moved(side > 0 ? 5 - thick - gap - second.high(0) : 5 + thick + gap - second.low(0),
                              range(random, 1.5f, 2.5f) - second.mean(1), range(random, 1.5f, 2.5f) - second.mean(2));
        return scene(solid ? "thin solid wall, bodies both sides" : "sheet wall, bodies both sides",
                     List.of(first, second), wall, solid ? List.of(wall) : wall.triangles(),
                     List.of(solid ? upright(5, 0, 0, 4, 4) : sheet(wall)), c -> true,
                     Way.by(side * (in + CLEAR), 0, 0), Math.max(first.diagonal(), second.diagonal()), frame(random));
    }

    // A room with a body outside it

    static Scene roomOutside(Random random, int index) {
        var height = random.nextBoolean() ? 2f : 4f;
        var panels = walls(height, random.nextBoolean() ? 1 : 4);
        var room = Model.all(panels);
        var out = switch (index % 4) {
            case 0 -> new Vector3f(1, 0, 0);
            case 1 -> new Vector3f(-1, 0, 0);
            case 2 -> new Vector3f(0, 0, 1);
            default -> new Vector3f(0, 0, -1);
        };
        var along = range(random, -0.8f, 0.8f);
        var on = new Point3f(2 * out.x + along * out.z * out.z, range(random, 0.8f, height - 0.8f),
                             2 * out.z + along * out.x * out.x);
        var down = range(random, 0.01f, 0.2f);
        var body = pushed(body(random), on, out, down);
        return scene("outside a room", List.of(body), room, room.triangles(),
                     panels.stream().map(MeshContactScenes::sheet).toList(), beyond(on, out), along(out, down + CLEAR),
                     body.diagonal(), frame(random));
    }

    // Solids that are damaged: the pieces are of the solid as it was

    static Scene damaged(Random random, int index) {
        var down = range(random, 0.01f, 0.12f);
        var shape = body(random);
        var solid = solid(random);
        var face = aFace(random, solid);
        var body = pushed(shape, face.on(), face.out(), down);
        var other = aFace(random, solid);
        while (other.index() == face.index()) {
            other = aFace(random, solid);
        }
        var faces = new ArrayList<>(solid.faces());
        var corners = new ArrayList<>(solid.corners());
        // where the damage is to one triangle, every other round of the five takes the one the body is pushed into
        var contacted = index / 5 % 2 == 1 && index % 5 != 2 && index % 5 != 4;
        var at = contacted ? face.index() : other.index();
        var which = contacted ? "the contacted triangle" : "a triangle";
        var hit = faces.get(at);
        String kind;
        switch (index % 5) {
            case 0 -> {
                kind = which + " gone";
                faces.remove(at);
            }
            case 1 -> {
                kind = which + " twice";
                faces.add(hit);
            }
            case 2 -> {
                kind = "half wound backwards";
                for (var i = 0; i < faces.size(); i += 2) {
                    var f = faces.get(i);
                    faces.set(i, new int[] { f[0], f[2], f[1] });
                }
            }
            case 3 -> {
                kind = "a corner on an edge of " + which; // split on one side of the edge only
                var mid = new Point3f(corners.get(hit[0]));
                mid.interpolate(corners.get(hit[1]), 0.5f);
                corners.add(mid);
                faces.set(at, new int[] { hit[0], corners.size() - 1, hit[2] });
                faces.add(new int[] { corners.size() - 1, hit[1], hit[2] });
            }
            default -> {
                kind = "corners not welded"; // every triangle has its own, a step of the last place apart
                var own = new ArrayList<Point3f>();
                var each = new ArrayList<int[]>();
                for (var f : faces) {
                    var from = own.size();
                    for (var i : f) {
                        var c = new Point3f(corners.get(i));
                        c.x += random.nextInt(3) * Math.ulp(c.x) - Math.ulp(c.x);
                        c.y += random.nextInt(3) * Math.ulp(c.y) - Math.ulp(c.y);
                        c.z += random.nextInt(3) * Math.ulp(c.z) - Math.ulp(c.z);
                        own.add(c);
                    }
                    each.add(new int[] { from, from + 1, from + 2 });
                }
                corners = own;
                faces = each;
            }
        }
        return scene(kind, List.of(body), new Model(corners, faces), List.of(solid), List.of(),
                     beyond(face.on(), face.out()), along(face.out(), down + CLEAR), body.diagonal(), frame(random));
    }

    /** Every kind of scene that is graded. The first ten are those the contact was compared over before. */
    static final List<Kind> KINDS = List.of(new Kind("floor", 101, 300, MeshContactScenes::floor),
                                            new Kind("floor and solids", 102, 420, MeshContactScenes::floorAndSolids),
                                            new Kind("open mesh", 103, 300, MeshContactScenes::openMesh),
                                            new Kind("solids shallow", 104, 300, MeshContactScenes::solidShallow),
                                            new Kind("ring", 110, 300, MeshContactScenes::ringShallow),
                                            new Kind("solids deep", 105, 300, MeshContactScenes::solidDeep),
                                            new Kind("flat", 106, 300, MeshContactScenes::flat),
                                            new Kind("collapsing", 107, 300, MeshContactScenes::collapsing),
                                            new Kind("several pieces", 108, 300, MeshContactScenes::multiPiece),
                                            new Kind("touching", 109, 300, MeshContactScenes::touching),
                                            new Kind("leaning wall", 121, 200, MeshContactScenes::leaningWall),
                                            new Kind("ball on a floor", 122, 200, MeshContactScenes::ballOnFloor),
                                            new Kind("concave body", 123, 200, MeshContactScenes::concaveBody),
                                            new Kind("great extent", 124, 200, MeshContactScenes::extent),
                                            new Kind("long thin", 125, 80, MeshContactScenes::longThin),
                                            new Kind("floor with a hole", 126, 150, MeshContactScenes::floorWithHole),
                                            new Kind("shared faces", 127, 200, MeshContactScenes::sharedFaces),
                                            new Kind("past its middle", 128, 200, MeshContactScenes::sunkPastMiddle),
                                            new Kind("scaled copies", 129, 200, MeshContactScenes::scaledCopy),
                                            new Kind("thin wall", 130, 200, MeshContactScenes::thinWall),
                                            new Kind("room outside", 131, 200, MeshContactScenes::roomOutside),
                                            new Kind("damaged solids", 132, 200, MeshContactScenes::damaged));
}
