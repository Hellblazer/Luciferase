// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Where a shape meets a triangle, a convex hull or a box: the contact point, the way the shape has to move to leave it
 * ({@code normal}, of length one) and how far ({@code depth}). The corners of a triangle may be listed either way.
 * {@code ends} is empty where {@code point} is the whole contact, and holds two points where a capsule rests along a
 * length of itself on a face or an edge: the contacts at the ends of that length.
 *
 * @author hal.hildebrand
 */
record ConvexContact(Point3f point, Vector3f normal, float depth, List<Point3f> ends) {

    ConvexContact(Point3f point, Vector3f normal, float depth) {
        this(point, normal, depth, List.of());
    }

    /** A segment nearer the triangle than this part of the radius is taken to meet it. */
    private static final double MEETING = 1e-6;
    /** Vectors whose cross product is smaller than this part of the product of their lengths are taken as parallel. */
    private static final double PARALLEL = 1e-6;
    /** How far outside a face of a hull still counts as on it, when a triangle or a segment is cut to the hull. */
    private static final double ON_FACE = 1e-5;
    /** Shapes apart by less than this part of the size of the pair are taken to touch. */
    private static final double TOUCHING = 1e-7;
    /** Two contacts nearer each other than this part of the radius, or of the box if that is less, are one. */
    private static final double SEPARATE = 1e-3;

    /**
     * A ball of {@code radius} swept along the segment from {@code a} to {@code b}: a capsule, or a sphere when the two
     * are one point. Where the segment stays clear of the triangle the move is away from the triangle's nearest point,
     * by what the radius reaches past it. Where the segment meets the triangle the move is along the triangle's normal,
     * the shorter of the two ways that takes the whole shape off the triangle's plane; a move off the edge of a
     * triangle can be shorter still and is not taken, since on a mesh that is into the next triangle.
     *
     * @return null when the shape does not reach the triangle
     */
    static ConvexContact ball(Point3f a, Point3f b, float radius, Point3f v0, Point3f v1, Point3f v2) {
        var from = new Point3d(a);
        var to = new Point3d(b);
        var corners = new Point3d[] { new Point3d(v0), new Point3d(v1), new Point3d(v2) };
        var near = nearest(from, to, corners);
        var distance = near[0].distance(near[1]);
        if (distance > radius) {
            return null;
        }
        var point = new Point3f(near[1]);
        if (distance > MEETING * radius) {
            var away = minus(near[0], near[1]);
            away.normalize();
            return new ConvexContact(point, new Vector3f(away), (float) (radius - distance));
        }
        var normal = planeNormal(corners);
        if (normal == null) {
            return new ConvexContact(point, new Vector3f(across(minus(to, from), corners)), radius);
        }
        var atA = minus(from, corners[0]).dot(normal);
        var atB = minus(to, corners[0]).dot(normal);
        var up = radius - Math.min(atA, atB);
        var down = radius + Math.max(atA, atB);
        if (down < up) {
            normal.negate();
        }
        return new ConvexContact(point, new Vector3f(normal), (float) Math.min(up, down));
    }

    /**
     * A capsule against the box from {@code -half} to {@code half}, with the segment given in the box's own frame. Where
     * the segment stays outside the box the move is away from the box's nearest point, by what the radius reaches past
     * it, and the contact is that point. Where the segment meets the box the move is the shortest that takes the segment
     * out, and the radius more; the contact is in both: out along the move from the deepest of the part of the segment
     * inside, to the face of the box or as far as the radius, whichever comes first.
     * <p>
     * Where the segment lies level over the box, or in it level across the move, the point is the contact of the middle
     * of that part and {@code ends} the contacts of its two ends. A segment tilted over a face, or through it, with both
     * ends of the part over the face within reach of it has its {@code ends} there too; the point stays where it was.
     * <p>
     * {@code rounding} is how far off the floats the pair was given in may put one end of the segment against the other
     * where the box stands. Differences no bigger than it are not read as a tilt, so that a capsule lying on a box far
     * from the origin is still met at its middle. It moves the contact only: the move and its depth are worked out
     * without it.
     *
     * @return null when the capsule does not reach the box
     */
    static ConvexContact capsuleInBox(Point3d from, Point3d to, double radius, Vector3d half, double rounding) {
        // most pairs tried are clear of each other by a face of the box: decide those without the search
        if (Math.min(from.x, to.x) - radius > half.x || Math.max(from.x, to.x) + radius < -half.x
            || Math.min(from.y, to.y) - radius > half.y || Math.max(from.y, to.y) + radius < -half.y
            || Math.min(from.z, to.z) - radius > half.z || Math.max(from.z, to.z) + radius < -half.z) {
            return null;
        }
        var part = nearestToBox(from, to, half, rounding);
        var nearest = new Point3d();
        nearest.interpolate(from, to, part[0]);
        var away = minus(nearest, onBox(nearest, half));
        var distance = away.length();
        // a segment farther off than the radius needs no search
        if (distance > radius) {
            return null;
        }
        var first = new Point3d();
        first.interpolate(from, to, part[1]);
        var last = new Point3d();
        last.interpolate(from, to, part[2]);
        var middle = new Point3d();
        middle.interpolate(first, last, 0.5);
        // the places the two come to on the box, which are what a contact halves: far off, the places themselves run
        // past the box both ways, and the box's point for their middle is as coarse as they are
        var low = onBox(first, half);
        var high = onBox(last, half);

        var move = leastMove(from.equals(to) ? new Point3d[] { from } : new Point3d[] { from, to }, Body.box(half));
        if (move == null) {
            // the way out and how far come from the nearest point itself: close to the box, a point a little off it
            // along the segment points a different way
            away.scale(1 / distance);
            // the contact is midway between the box's points for the first and the last of the places tried that are
            // farther off than the nearest by no more than the tolerance of nearestToBox: along a face that is the middle
            // of the part over it, and elsewhere the nearest point or one close to it
            var between = new Point3d();
            between.interpolate(low, high, 0.5);
            var ends = apart(low, high, radius, half);
            if (ends.isEmpty()) {
                ends = onFace(from, to, radius, half, away, rounding);
            }
            return new ConvexContact(new Point3f(between), new Vector3f(away), (float) (radius - distance), ends);
        }

        var out = move.out();
        var deeper = minus(last, first).dot(out);
        var level = Math.max(ON_FACE * Math.max(half.length(), from.distance(to)), rounding);
        var deepest = deeper > level ? first : deeper < -level ? last : middle;
        var ends = deepest == middle ? apart(outOf(first, out, radius, half), outOf(last, out, radius, half), radius,
                                             half) : List.<Point3f>of();
        if (ends.isEmpty()) {
            ends = onFace(from, to, radius, half, out, rounding);
        }
        return new ConvexContact(new Point3f(outOf(deepest, out, radius, half)), new Vector3f(out),
                                 (float) (radius + move.depth()), ends);
    }

    /** The contacts on the face of the box that looks the way {@code out}, if one does: see {@link #endsOn}. */
    private static List<Point3f> onFace(Point3d from, Point3d to, double radius, Vector3d half, Vector3d out,
                                        double rounding) {
        var way = new double[] { out.x, out.y, out.z };
        var h = new double[] { half.x, half.y, half.z };
        for (var axis = 0; axis < 3; axis++) {
            if (Math.abs(way[axis]) < 1 - PARALLEL) {
                continue;
            }
            var corners = new Point3d[4];
            for (var i = 0; i < 4; i++) {
                var at = new double[3];
                at[axis] = Math.copySign(h[axis], way[axis]);
                at[(axis + 1) % 3] = (i == 1 || i == 2 ? 1 : -1) * h[(axis + 1) % 3];
                at[(axis + 2) % 3] = (i >= 2 ? 1 : -1) * h[(axis + 2) % 3];
                corners[i] = new Point3d(at);
            }
            var normal = new Vector3d();
            var facing = new double[3];
            facing[axis] = Math.copySign(1, way[axis]);
            normal.set(facing);
            var tolerance = Math.max(ON_FACE * Math.max(half.length(), from.distance(to)), rounding);
            return endsOn(from, to, radius, normal, h[axis],
                          List.of(new Point3d[] { corners[0], corners[1], corners[2] },
                                  new Point3d[] { corners[0], corners[2], corners[3] }),
                          tolerance, Math.min(radius, half.length()));
        }
        return List.of();
    }

    /**
     * The same contact with {@code ends} where a capsule lies on the faces or edges of these triangles that are square to
     * the way it moves: see {@link #endsOn}. A ball, whose segment is a point, has one contact.
     */
    ConvexContact heldAlong(Point3f a, Point3f b, float radius, List<Point3d[]> triangles) {
        var from = new Point3d(a);
        var to = new Point3d(b);
        var out = new Vector3d(normal);
        out.normalize();
        var at = new Vector3d(point.x, point.y, point.z);
        var size = Math.max(radius, from.distance(to));
        var far = Math.max(Math.abs(at.x), Math.max(Math.abs(at.y), Math.abs(at.z))) + size;
        var tolerance = ON_FACE * size + 4 * Math.ulp((float) far);
        return new ConvexContact(point, normal, depth,
                                 endsOn(from, to, radius, out, at.dot(out), triangles, tolerance, radius));
    }

    /**
     * The contacts at the two ends of the part of a capsule's segment that is over a face or along an edge in the plane
     * {@code normal . x = offset}, where the capsule reaches into that plane at both, or lies level on it. Each contact
     * is out along the normal from its end to the plane, or as far as the radius. Empty where one end is clear of the
     * plane, where the two come to one place, and where no triangle given has a face or an edge there.
     */
    private static List<Point3f> endsOn(Point3d from, Point3d to, double radius, Vector3d normal, double offset,
                                        List<Point3d[]> triangles, double tolerance, double size) {
        var along = minus(to, from);
        var span = new double[] { 1, 0 };
        for (var corners : triangles) {
            var there = new boolean[3];
            var count = 0;
            for (var i = 0; i < 3; i++) {
                there[i] = Math.abs(new Vector3d(corners[i]).dot(normal) - offset) <= tolerance;
                count += there[i] ? 1 : 0;
            }
            if (count == 3) {
                over(from, along, corners, normal, tolerance, span);
            }
            for (var i = 0; i < 3; i++) {
                if (there[i] && there[(i + 1) % 3]) {
                    beside(from, along, corners[i], corners[(i + 1) % 3], normal, tolerance, span);
                }
            }
        }
        if (!(span[0] < span[1])) {
            return List.of();
        }
        var ends = new Point3d[2];
        var reach = new double[2];
        for (var i = 0; i < 2; i++) {
            var end = new Point3d();
            end.scaleAdd(span[i], along, from);
            var above = new Vector3d(end).dot(normal) - offset;
            reach[i] = radius - above;
            ends[i] = new Point3d();
            ends[i].scaleAdd(Math.min(radius, -above), normal, end);
        }
        var least = Math.min(reach[0], reach[1]);
        var held = least > tolerance || Math.abs(reach[0] - reach[1]) <= tolerance && least >= -tolerance;
        return held && ends[0].distance(ends[1]) > SEPARATE * size
               ? List.of(new Point3f(ends[0]), new Point3f(ends[1]))
               : List.of();
    }

    /** Widen {@code span} by the part of the segment that is over the triangle, looking along the normal. */
    private static void over(Point3d from, Vector3d along, Point3d[] corners, Vector3d normal, double tolerance,
                             double[] span) {
        double enter = 0, leave = 1;
        for (var i = 0; i < 3; i++) {
            var across = new Vector3d();
            across.cross(normal, minus(corners[(i + 1) % 3], corners[i]));
            var length = across.length();
            var third = across.dot(minus(corners[(i + 2) % 3], corners[i]));
            if (length == 0 || third == 0) {
                return; // a triangle of no area seen along the normal is over nothing
            }
            across.scale(Math.signum(third) / length);
            var inside = across.dot(minus(from, corners[i])) + tolerance;
            var rate = across.dot(along);
            if (rate > 0) {
                enter = Math.max(enter, -inside / rate);
            } else if (rate < 0) {
                leave = Math.min(leave, -inside / rate);
            } else if (inside < 0) {
                return;
            }
        }
        if (enter < leave) {
            span[0] = Math.min(span[0], enter);
            span[1] = Math.max(span[1], leave);
        }
    }

    /** Widen {@code span} by the part of the segment that runs along the edge, looking along the normal. */
    private static void beside(Point3d from, Vector3d along, Point3d u, Point3d v, Vector3d normal, double tolerance,
                               double[] span) {
        var edge = minus(v, u);
        var length = edge.length();
        if (length == 0) {
            return;
        }
        edge.scale(1 / length);
        var start = minus(from, u).dot(edge);
        var rate = along.dot(edge);
        if (rate == 0) {
            return; // across the edge: it meets it at one place
        }
        var enter = Math.max(0, Math.min(-start / rate, (length - start) / rate));
        var leave = Math.min(1, Math.max(-start / rate, (length - start) / rate));
        if (!(enter < leave)) {
            return;
        }
        var side = new Vector3d();
        side.cross(normal, edge);
        side.normalize();
        for (var t : new double[] { enter, leave }) {
            var at = new Point3d();
            at.scaleAdd(t, along, from);
            if (Math.abs(side.dot(minus(at, u))) > tolerance) {
                return;
            }
        }
        span[0] = Math.min(span[0], enter);
        span[1] = Math.max(span[1], leave);
    }

    /** From a point in the box out along the move, to the face of the box or as far as the radius. */
    private static Point3d outOf(Point3d inside, Vector3d out, double radius, Vector3d half) {
        var contact = new Point3d();
        contact.scaleAdd(Math.min(radius, toFace(inside, out, half)), out, inside);
        return contact;
    }

    /** The two contacts, or none where they are so close together that they hold no better than one. */
    private static List<Point3f> apart(Point3d first, Point3d second, double radius, Vector3d half) {
        return first.distance(second) > SEPARATE * Math.min(radius, half.length())
               ? List.of(new Point3f(first), new Point3f(second))
               : List.of();
    }

    /** The point of the box nearest {@code p}. */
    private static Point3d onBox(Point3d p, Vector3d half) {
        return new Point3d(Math.max(-half.x, Math.min(half.x, p.x)), Math.max(-half.y, Math.min(half.y, p.y)),
                           Math.max(-half.z, Math.min(half.z, p.z)));
    }

    /**
     * The parameter of the point of the segment nearest the box, then the lowest and highest of the places tried that
     * are as near as that to within a tolerance, {@code PARALLEL} of the box's half diagonal and {@code rounding} more:
     * the ends of the part inside the box when they meet, and of the part over a face when the segment lies along one.
     * The squared distance to a box is convex along the segment and, between the places where the segment crosses the
     * plane of a face, a quadratic, so the places tried are those crossings, the segment's ends, and where each
     * quadratic is least.
     */
    private static double[] nearestToBox(Point3d from, Point3d to, Vector3d half, double rounding) {
        var start = new double[] { from.x, from.y, from.z };
        var along = new double[] { to.x - from.x, to.y - from.y, to.z - from.z };
        var h = new double[] { half.x, half.y, half.z };
        var cuts = new ArrayList<>(List.of(0.0, 1.0));
        for (var i = 0; i < 3; i++) {
            for (var face : new double[] { -h[i], h[i] }) {
                var at = (face - start[i]) / along[i];
                if (at > 0 && at < 1) {
                    cuts.add(at);
                }
            }
        }
        cuts.sort(null);
        var candidates = new ArrayList<Double>();
        for (var k = 0; k + 1 < cuts.size(); k++) {
            double low = cuts.get(k), high = cuts.get(k + 1);
            double slope = 0, curve = 0;
            for (var i = 0; i < 3; i++) {
                var at = start[i] + (low + high) / 2 * along[i];
                if (Math.abs(at) > h[i]) {
                    slope += (start[i] - Math.copySign(h[i], at)) * along[i];
                    curve += along[i] * along[i];
                }
            }
            if (curve == 0) {
                candidates.add(low);
                candidates.add(high);
            } else {
                candidates.add(Math.max(low, Math.min(high, -slope / curve)));
                // along a face the quadratic is flat but for rounding, which puts its least at either end
                candidates.add(low);
                candidates.add(high);
            }
        }
        var distances = candidates.stream().mapToDouble(t -> {
            var sum = 0.0;
            for (var i = 0; i < 3; i++) {
                var past = Math.max(0, Math.abs(start[i] + t * along[i]) - h[i]);
                sum += past * past;
            }
            return Math.sqrt(sum);
        }).toArray();
        var best = 0;
        for (var k = 1; k < distances.length; k++) {
            if (distances[k] < distances[best]) {
                best = k;
            }
        }
        var nearest = distances[best] + PARALLEL * half.length() + rounding;
        double lowest = 1, highest = 0;
        for (var k = 0; k < distances.length; k++) {
            if (distances[k] <= nearest) {
                lowest = Math.min(lowest, candidates.get(k));
                highest = Math.max(highest, candidates.get(k));
            }
        }
        return new double[] { candidates.get(best), lowest, highest };
    }

    /** How far from a point of the box its face is, the way {@code way}; zero for a point past that face. */
    private static double toFace(Point3d inside, Vector3d way, Vector3d half) {
        var point = new double[] { inside.x, inside.y, inside.z };
        var direction = new double[] { way.x, way.y, way.z };
        var h = new double[] { half.x, half.y, half.z };
        var least = Double.MAX_VALUE;
        for (var i = 0; i < 3; i++) {
            if (Math.abs(direction[i]) > PARALLEL) {
                least = Math.min(least, (Math.copySign(h[i], direction[i]) - point[i]) / direction[i]);
            }
        }
        return Math.max(0, least);
    }

    /**
     * A convex hull, or one triangle taken as a flat hull, with what a search for a separating line needs of it: the
     * outward normal of each face and each edge once.
     */
    record Body(List<Point3d> vertices, List<int[]> faces, List<Vector3d> normals, List<Vector3d> edges) {
        static Body of(ConvexHullShape hull) {
            var vertices = hull.getVertices().stream().map(Point3d::new).toList();
            var faces = new ArrayList<int[]>();
            var normals = new ArrayList<Vector3d>();
            for (var face : hull.getFaces()) {
                var corners = new int[] { face.v0, face.v1, face.v2 };
                var normal = planeNormal(new Point3d[] { vertices.get(face.v0), vertices.get(face.v1),
                                                         vertices.get(face.v2) });
                if (normal == null) {
                    normal = new Vector3d(face.normal);
                } else if (normal.dot(new Vector3d(face.normal)) < 0) {
                    normal.negate();
                }
                faces.add(corners);
                normals.add(normal);
            }
            return new Body(vertices, faces, normals, edges(vertices, faces));
        }

        /**
         * The box from {@code -half} to {@code half} as the search needs it: its corners, the three ways its faces look
         * and the three ways its edges run. It lists no faces, which only hulls and triangles are asked for.
         */
        static Body box(Vector3d half) {
            var vertices = new ArrayList<Point3d>(8);
            for (var i = 0; i < 8; i++) {
                vertices.add(new Point3d((i & 1) == 0 ? -half.x : half.x, (i & 2) == 0 ? -half.y : half.y,
                                         (i & 4) == 0 ? -half.z : half.z));
            }
            var axes = List.of(new Vector3d(1, 0, 0), new Vector3d(0, 1, 0), new Vector3d(0, 0, 1));
            return new Body(vertices, List.of(), axes, axes);
        }

        static Body of(Point3d[] triangle) {
            var vertices = List.of(triangle);
            var faces = List.of(new int[] { 0, 1, 2 });
            var normal = planeNormal(triangle);
            return new Body(vertices, faces, normal == null ? List.of() : List.of(normal), edges(vertices, faces));
        }

        private static List<Vector3d> edges(List<Point3d> vertices, List<int[]> faces) {
            var seen = new HashSet<Long>();
            var edges = new ArrayList<Vector3d>();
            for (var face : faces) {
                for (var i = 0; i < 3; i++) {
                    var from = face[i];
                    var to = face[(i + 1) % 3];
                    if (seen.add((long) Math.min(from, to) << 32 | Math.max(from, to))) {
                        edges.add(minus(vertices.get(to), vertices.get(from)));
                    }
                }
            }
            return edges;
        }

        /** A single triangle: it has no inside, and two flat things in one plane are apart only across an edge. */
        boolean flat() {
            return faces.size() == 1;
        }
    }

    /**
     * The shortest move that takes a triangle out of a convex hull.
     *
     * @return null when the two are apart
     */
    static ConvexContact outOfHull(Point3f v0, Point3f v1, Point3f v2, Body hull) {
        var corners = new Point3d[] { new Point3d(v0), new Point3d(v1), new Point3d(v2) };
        var move = leastMove(corners, hull);
        if (move == null) {
            return null;
        }
        return new ConvexContact(deepest(corners, hull, move.out()), new Vector3f(move.out()), (float) move.depth());
    }

    /**
     * The shortest move that takes a capsule whose segment meets a hull clear of it: what takes the segment out, and
     * the radius. The contact is on the hull, out along the move from the deepest of the part of the segment inside,
     * or from the middle of that part when both its ends are as deep.
     *
     * @return null when the segment stays outside the hull
     */
    static ConvexContact capsuleInHull(Point3f a, Point3f b, float radius, Body hull) {
        var from = new Point3d(a);
        var to = new Point3d(b);
        var move = leastMove(from.equals(to) ? new Point3d[] { from } : new Point3d[] { from, to }, hull);
        if (move == null) {
            return null;
        }
        Point3d contact;
        if (hull.flat()) {
            var face = hull.faces().getFirst();
            contact = nearest(from, to, new Point3d[] { hull.vertices().get(face[0]), hull.vertices().get(face[1]),
                                                        hull.vertices().get(face[2]) })[1];
        } else {
            contact = onSurface(deepestInside(from, to, hull, move.out()), hull, move.out());
        }
        return new ConvexContact(new Point3f(contact), new Vector3f(move.out()), (float) (radius + move.depth()));
    }

    /**
     * The shortest move that takes the first triangle off the second, with the middle of where their edges cross as the
     * contact.
     *
     * @return null when the two are apart
     */
    static ConvexContact triangles(Point3f a0, Point3f a1, Point3f a2, Point3f b0, Point3f b1, Point3f b2) {
        var first = new Point3d[] { new Point3d(a0), new Point3d(a1), new Point3d(a2) };
        var second = new Point3d[] { new Point3d(b0), new Point3d(b1), new Point3d(b2) };
        var move = leastMove(first, Body.of(second));
        if (move == null) {
            return null;
        }
        var middle = new Point3d();
        var crossings = 0;
        for (var pair : new Point3d[][][] { { first, second }, { second, first } }) {
            for (var i = 0; i < 3; i++) {
                var near = nearest(pair[0][i], pair[0][(i + 1) % 3], pair[1]);
                if (near[0].distance(near[1]) <= ON_FACE) {
                    middle.add(near[1]);
                    crossings++;
                }
            }
        }
        if (crossings == 0) {
            for (var i = 0; i < 3; i++) {
                middle.add(first[i]);
                middle.add(second[i]);
            }
            crossings = 6;
        }
        middle.scale(1.0 / crossings);
        return new ConvexContact(new Point3f(middle), new Vector3f(move.out()), (float) move.depth());
    }

    /** A move: a unit direction and how far along it. */
    private record Move(Vector3d out, double depth) {
    }

    /**
     * The shortest move of a segment, a point or a triangle that takes it off a convex body. Both are convex, so they
     * are apart once they are apart along one of: the normal of a face of either, or a line across an edge of each
     * (and, when both are flat and in one plane, a line across an edge of one in that plane). The move is along
     * whichever of these needs the least.
     *
     * @return null when one of these lines already has them apart
     */
    private static Move leastMove(Point3d[] moving, Body body) {
        var movingEdges = new ArrayList<Vector3d>();
        for (var i = 0; i < (moving.length == 3 ? 3 : moving.length - 1); i++) {
            movingEdges.add(minus(moving[(i + 1) % moving.length], moving[i]));
        }
        var movingNormal = moving.length == 3 ? planeNormal(moving) : null;

        var size = 0.0;
        for (var p : moving) {
            size = Math.max(size, p.distance(moving[0]));
        }
        for (var p : body.vertices()) {
            size = Math.max(size, p.distance(moving[0]));
        }
        var search = new Search(moving, body.vertices(), TOUCHING * size);

        for (var normal : body.normals()) {
            search.along(normal);
        }
        search.along(movingNormal);
        for (var edge : body.edges()) {
            for (var movingEdge : movingEdges) {
                search.along(cross(edge, movingEdge));
            }
        }
        if (body.flat()) {
            var edges = new ArrayList<>(body.edges());
            edges.addAll(movingEdges);
            for (var edge : edges) {
                if (!body.normals().isEmpty()) {
                    search.along(cross(body.normals().getFirst(), edge));
                }
                if (movingNormal != null) {
                    search.along(cross(movingNormal, edge));
                }
            }
        }
        return search.apart ? null : new Move(search.out, Math.max(0, search.depth));
    }

    /** The least overlap of two sets of points over the lines tried. */
    private static final class Search {
        private final Point3d[]     moving;
        private final List<Point3d> body;
        private final double        touching;
        private final Vector3d      out   = new Vector3d(0, 1, 0);
        private double              depth = Double.MAX_VALUE;
        private boolean             apart;

        Search(Point3d[] moving, List<Point3d> body, double touching) {
            this.moving = moving;
            this.body = body;
            this.touching = touching;
        }

        /** Try the line along {@code axis}, a unit vector or null for none. */
        void along(Vector3d axis) {
            if (apart || axis == null) {
                return;
            }
            var low = Double.MAX_VALUE;
            var high = -Double.MAX_VALUE;
            for (var p : moving) {
                var at = minus(p, moving[0]).dot(axis);
                low = Math.min(low, at);
                high = Math.max(high, at);
            }
            var bottom = Double.MAX_VALUE;
            var top = -Double.MAX_VALUE;
            for (var vertex : body) {
                var at = minus(vertex, moving[0]).dot(axis);
                bottom = Math.min(bottom, at);
                top = Math.max(top, at);
            }
            var forward = top - low; // puts the lowest of the moving points at the top of the body
            var backward = high - bottom;
            var least = Math.min(forward, backward);
            if (least < -touching) {
                apart = true;
            } else if (least < depth) {
                depth = least;
                out.set(axis);
                if (backward < forward) {
                    out.negate();
                }
            }
        }
    }

    /**
     * The point of the triangle that is furthest into the hull, against the way out: the middle of those points when a
     * whole edge or the whole of it is as far in. For a flat hull, the point of the triangle nearest the hull's middle.
     */
    private static Point3f deepest(Point3d[] corners, Body hull, Vector3d out) {
        var polygon = new ArrayList<>(List.of(corners));
        for (var f = 0; f < hull.faces().size(); f++) {
            var normal = hull.normals().get(f);
            var on = hull.vertices().get(hull.faces().get(f)[0]);
            var kept = new ArrayList<Point3d>();
            for (var i = 0; i < polygon.size(); i++) {
                var p = polygon.get(i);
                var q = polygon.get((i + 1) % polygon.size());
                var atP = minus(p, on).dot(normal) - ON_FACE;
                var atQ = minus(q, on).dot(normal) - ON_FACE;
                if (atP <= 0) {
                    kept.add(p);
                }
                if ((atP < 0 && atQ > 0) || (atP > 0 && atQ < 0)) {
                    var cut = new Point3d();
                    cut.interpolate(p, q, atP / (atP - atQ));
                    kept.add(cut);
                }
            }
            polygon = kept;
        }
        var middle = new Point3d();
        if (!hull.flat() && !polygon.isEmpty()) {
            var lowest = polygon.stream().mapToDouble(p -> minus(p, corners[0]).dot(out)).min().orElseThrow();
            var far = polygon.stream().filter(p -> minus(p, corners[0]).dot(out) <= lowest + 10 * ON_FACE).toList();
            far.forEach(middle::add);
            middle.scale(1.0 / far.size());
            return new Point3f(middle);
        }
        hull.vertices().forEach(middle::add);
        middle.scale(1.0 / hull.vertices().size());
        return new Point3f(nearest(middle, middle, corners)[1]);
    }

    /**
     * Of the part of the segment inside the hull, the end furthest in against the way out, or the middle of the part
     * when both ends are as far in.
     */
    private static Point3d deepestInside(Point3d a, Point3d b, Body hull, Vector3d out) {
        var enter = 0.0;
        var leave = 1.0;
        for (var f = 0; f < hull.faces().size(); f++) {
            var on = hull.vertices().get(hull.faces().get(f)[0]);
            var atA = minus(a, on).dot(hull.normals().get(f)) - ON_FACE;
            var atB = minus(b, on).dot(hull.normals().get(f)) - ON_FACE;
            if (atA > 0 && atB <= 0) {
                enter = Math.max(enter, atA / (atA - atB));
            } else if (atB > 0 && atA <= 0) {
                leave = Math.min(leave, atA / (atA - atB));
            }
        }
        var first = new Point3d();
        first.interpolate(a, b, enter);
        var last = new Point3d();
        last.interpolate(a, b, Math.max(enter, leave));
        var deeper = minus(last, first).dot(out);
        if (deeper > 10 * ON_FACE) {
            return first;
        }
        if (deeper < -10 * ON_FACE) {
            return last;
        }
        first.interpolate(last, 0.5);
        return first;
    }

    /** Where the ray from a point inside the hull along {@code way} leaves it. */
    private static Point3d onSurface(Point3d inside, Body hull, Vector3d way) {
        var leaves = Double.MAX_VALUE;
        for (var f = 0; f < hull.faces().size(); f++) {
            var normal = hull.normals().get(f);
            var toward = normal.dot(way);
            if (toward > PARALLEL) {
                var on = hull.vertices().get(hull.faces().get(f)[0]);
                leaves = Math.min(leaves, Math.max(0, minus(on, inside).dot(normal)) / toward);
            }
        }
        var point = new Point3d();
        point.scaleAdd(leaves == Double.MAX_VALUE ? 0 : leaves, way, inside);
        return point;
    }

    /** The nearest points of a segment and a triangle, first the segment's. */
    private static Point3d[] nearest(Point3d a, Point3d b, Point3d[] corners) {
        var normal = planeNormal(corners);
        Point3d[] best = null;
        if (normal != null) {
            var atA = minus(a, corners[0]).dot(normal);
            var atB = minus(b, corners[0]).dot(normal);
            if (atA * atB <= 0 && atA != atB) {
                var through = new Point3d();
                through.interpolate(a, b, atA / (atA - atB));
                if (overFace(through, corners, normal)) {
                    return new Point3d[] { through, through };
                }
            }
            // an end of the segment over the face of the triangle is nearest its foot there
            for (var end : new Point3d[] { a, b }) {
                if (overFace(end, corners, normal)) {
                    var foot = new Point3d();
                    foot.scaleAdd(-minus(end, corners[0]).dot(normal), normal, end);
                    best = nearer(best, new Point3d[] { end, foot });
                }
            }
        }
        // otherwise the nearest points have one of them on an edge of the triangle
        for (var i = 0; i < 3; i++) {
            best = nearer(best, between(a, b, corners[i], corners[(i + 1) % 3]));
        }
        return best;
    }

    private static Point3d[] nearer(Point3d[] best, Point3d[] pair) {
        return best == null || pair[0].distanceSquared(pair[1]) < best[0].distanceSquared(best[1]) ? pair : best;
    }

    private static boolean overFace(Point3d p, Point3d[] corners, Vector3d normal) {
        for (var i = 0; i < 3; i++) {
            var across = new Vector3d();
            across.cross(minus(corners[(i + 1) % 3], corners[i]), minus(p, corners[i]));
            if (across.dot(normal) < 0) {
                return false;
            }
        }
        return true;
    }

    /** The nearest points of the segments {@code p1 q1} and {@code p2 q2}, either of which may be a single point. */
    private static Point3d[] between(Point3d p1, Point3d q1, Point3d p2, Point3d q2) {
        var d1 = minus(q1, p1);
        var d2 = minus(q2, p2);
        var r = minus(p1, p2);
        var a = d1.lengthSquared();
        var e = d2.lengthSquared();
        var f = d2.dot(r);
        var s = 0.0;
        var t = 0.0;
        if (a == 0) {
            t = e == 0 ? 0 : clamp(f / e);
        } else {
            var c = d1.dot(r);
            if (e == 0) {
                s = clamp(-c / a);
            } else {
                var b = d1.dot(d2);
                var denominator = a * e - b * b;
                s = denominator > PARALLEL * PARALLEL * a * e ? clamp((b * f - c * e) / denominator) : 0;
                t = (b * s + f) / e;
                if (t < 0) {
                    t = 0;
                    s = clamp(-c / a);
                } else if (t > 1) {
                    t = 1;
                    s = clamp((b - c) / a);
                }
            }
        }
        var first = new Point3d();
        first.scaleAdd(s, d1, p1);
        var second = new Point3d();
        second.scaleAdd(t, d2, p2);
        return new Point3d[] { first, second };
    }

    private static double clamp(double value) {
        return Math.max(0, Math.min(1, value));
    }

    private static Vector3d minus(Point3d to, Point3d from) {
        var difference = new Vector3d();
        difference.sub(to, from);
        return difference;
    }

    /** The unit vector across the two, or null when they are parallel or either has no length. */
    private static Vector3d cross(Vector3d first, Vector3d second) {
        var across = new Vector3d();
        across.cross(first, second);
        var length = across.length();
        if (!(length > PARALLEL * first.length() * second.length())) {
            return null;
        }
        across.scale(1 / length);
        return across;
    }

    private static Vector3d planeNormal(Point3d[] corners) {
        return cross(minus(corners[1], corners[0]), minus(corners[2], corners[0]));
    }

    /** A unit vector across the segment and a triangle that has no area. */
    private static Vector3d across(Vector3d segment, Point3d[] corners) {
        for (var other : new Vector3d[] { minus(corners[1], corners[0]), minus(corners[2], corners[0]),
                                          new Vector3d(0, 1, 0), new Vector3d(1, 0, 0) }) {
            var across = cross(other, segment.lengthSquared() == 0 ? new Vector3d(0, 0, 1) : segment);
            if (across != null) {
                return across;
            }
        }
        return new Vector3d(0, 1, 0);
    }
}
