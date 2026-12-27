// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Matrix3f;
import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A capsule against a box and against an oriented box, held to what can be worked out from the corners of the box and the
 * ends of the capsule's segment alone. A move {@code t} of the capsule leaves the two overlapping while {@code t} lies in
 * the box less the segment, grown by the radius; the shortest move is the way out of that convex body from where the
 * capsule is now.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class CapsuleBoxContactTest {

    private static final Vector3d[] DIRECTIONS = sphereOfDirections(200);

    /** A box, axis aligned or turned, and a capsule, with the arithmetic done in doubles here. */
    private record Case(Point3f centre, Vector3f half, Matrix3f turn, Point3f a, Point3f b, float radius) {
        CollisionShape box() {
            return turn == null ? new BoxShape(centre, half) : new OrientedBoxShape(centre, half, turn);
        }

        CapsuleShape capsule(Vector3d moved) {
            var from = new Point3f((float) (a.x + moved.x), (float) (a.y + moved.y), (float) (a.z + moved.z));
            var to = new Point3f((float) (b.x + moved.x), (float) (b.y + moved.y), (float) (b.z + moved.z));
            return new CapsuleShape(from, to, radius);
        }

        /** The point in the box's own frame. */
        double[] local(double x, double y, double z) {
            var dx = x - centre.x;
            var dy = y - centre.y;
            var dz = z - centre.z;
            if (turn == null) {
                return new double[] { dx, dy, dz };
            }
            return new double[] { turn.m00 * dx + turn.m10 * dy + turn.m20 * dz,
                                  turn.m01 * dx + turn.m11 * dy + turn.m21 * dz,
                                  turn.m02 * dx + turn.m12 * dy + turn.m22 * dz };
        }

        /** A point given in the box's own frame, in the world. */
        Point3d world(double x, double y, double z) {
            if (turn == null) {
                return new Point3d(centre.x + x, centre.y + y, centre.z + z);
            }
            return new Point3d(centre.x + turn.m00 * x + turn.m01 * y + turn.m02 * z,
                               centre.y + turn.m10 * x + turn.m11 * y + turn.m12 * z,
                               centre.z + turn.m20 * x + turn.m21 * y + turn.m22 * z);
        }

        /** How far the segment, moved, is from the box: convex along the segment, so searched by thirds. */
        double distance(Vector3d moved) {
            var from = local(a.x + moved.x, a.y + moved.y, a.z + moved.z);
            var to = local(b.x + moved.x, b.y + moved.y, b.z + moved.z);
            double low = 0, high = 1;
            for (var i = 0; i < 90; i++) {
                var first = low + (high - low) / 3;
                var second = high - (high - low) / 3;
                if (past(from, to, first) <= past(from, to, second)) {
                    high = second;
                } else {
                    low = first;
                }
            }
            return Math.min(past(from, to, low), Math.min(past(from, to, 0), past(from, to, 1)));
        }

        private double past(double[] from, double[] to, double at) {
            var h = new double[] { half.x, half.y, half.z };
            var sum = 0.0;
            for (var i = 0; i < 3; i++) {
                var over = Math.max(0, Math.abs(from[i] + at * (to[i] - from[i])) - h[i]);
                sum += over * over;
            }
            return Math.sqrt(sum);
        }

        /**
         * The least move that takes the capsule clear, from the faces of the convex hull of each corner less each end of
         * the segment: with the origin inside that body, the radius more than the nearest face; outside it, what the
         * radius reaches past it.
         */
        double shortestMove() {
            var points = new ArrayList<Vector3d>(16);
            var size = 0.0;
            for (var i = 0; i < 8; i++) {
                var corner = world((i & 1) == 0 ? -half.x : half.x, (i & 2) == 0 ? -half.y : half.y,
                                   (i & 4) == 0 ? -half.z : half.z);
                for (var end : new Point3f[] { a, b }) {
                    var point = new Vector3d(corner.x - end.x, corner.y - end.y, corner.z - end.z);
                    points.add(point);
                    size = Math.max(size, point.length());
                }
            }
            var inside = true;
            var nearestPlane = Double.MAX_VALUE;
            var nearestFace = Double.MAX_VALUE;
            for (var i = 0; i < points.size(); i++) {
                for (var j = i + 1; j < points.size(); j++) {
                    for (var k = j + 1; k < points.size(); k++) {
                        var normal = new Vector3d();
                        normal.cross(minus(points.get(j), points.get(i)), minus(points.get(k), points.get(i)));
                        if (normal.length() <= 1e-7 * size * size) {
                            continue;
                        }
                        normal.normalize();
                        var low = 0.0;
                        var high = 0.0;
                        for (var point : points) {
                            var at = normal.dot(minus(point, points.get(i)));
                            low = Math.min(low, at);
                            high = Math.max(high, at);
                        }
                        if (high > 1e-6 * size && low < -1e-6 * size) {
                            continue; // the points lie both sides of it: not a face
                        }
                        if (high > 1e-6 * size) {
                            normal.negate();
                        }
                        var offset = normal.dot(points.get(i));
                        inside &= offset >= 0;
                        nearestPlane = Math.min(nearestPlane, offset);
                        nearestFace = Math.min(nearestFace,
                                               distanceToTriangle(points.get(i), points.get(j), points.get(k), normal));
                    }
                }
            }
            return inside ? radius + nearestPlane : radius - nearestFace;
        }

        @Override
        public String toString() {
            return "box " + centre + " half " + half + (turn == null ? "" : " turned " + turn) + " capsule " + a + " " + b
                   + " radius " + radius;
        }
    }

    private static Vector3d minus(Vector3d to, Vector3d from) {
        var difference = new Vector3d();
        difference.sub(to, from);
        return difference;
    }

    /** How far the origin is from the triangle, whose plane has the unit normal given. */
    private static double distanceToTriangle(Vector3d a, Vector3d b, Vector3d c, Vector3d normal) {
        var foot = new Vector3d(normal);
        foot.scale(normal.dot(a));
        var corners = new Vector3d[] { a, b, c };
        var turns = new double[3];
        var nearestEdge = Double.MAX_VALUE;
        for (var i = 0; i < 3; i++) {
            var edge = minus(corners[(i + 1) % 3], corners[i]);
            var across = new Vector3d();
            across.cross(edge, minus(foot, corners[i]));
            turns[i] = across.dot(normal);
            var along = Math.max(0, Math.min(1, -corners[i].dot(edge) / edge.lengthSquared()));
            var near = new Vector3d();
            near.scaleAdd(along, edge, corners[i]);
            nearestEdge = Math.min(nearestEdge, near.length());
        }
        var over = turns[0] >= 0 && turns[1] >= 0 && turns[2] >= 0 || turns[0] <= 0 && turns[1] <= 0 && turns[2] <= 0;
        return over ? foot.length() : nearestEdge;
    }

    /** What a run saw, so that a run which met nothing of a kind fails. */
    private static final class Tally {
        private int through, beside, apart;
    }

    private static Vector3d[] sphereOfDirections(int count) {
        var directions = new Vector3d[count];
        for (var i = 0; i < count; i++) {
            var y = 1 - (2.0 * i + 1) / count;
            var around = Math.sqrt(1 - y * y);
            var angle = i * Math.PI * (3 - Math.sqrt(5));
            directions[i] = new Vector3d(around * Math.cos(angle), y, around * Math.sin(angle));
        }
        return directions;
    }

    private static float tolerance(float scale, float offset) {
        return 1e-4f * scale + 8 * Math.ulp(offset + 10 * scale);
    }

    private static float between(Random random, float low, float high) {
        return low + (high - low) * random.nextFloat();
    }

    private static Point3f within(Random random, Vector3f half, float reach) {
        return new Point3f(between(random, -reach, reach) * half.x, between(random, -reach, reach) * half.y,
                           between(random, -reach, reach) * half.z);
    }

    /**
     * A box of side 1 to 4 times {@code scale} about {@code offset}, and a capsule of one of five kinds: anywhere about
     * it, with a short segment, with a segment along one of the box's axes, with a segment through the box, or with a
     * segment that all but touches a face, an edge or a corner, a hair outside it or a hair inside.
     */
    private static Case random(Random random, boolean turned, float scale, float offset, int kind) {
        var centre = new Point3f(offset + between(random, -1, 1) * scale, offset + between(random, -1, 1) * scale,
                                 offset + between(random, -1, 1) * scale);
        var half = new Vector3f(between(random, 0.5f, 2) * scale, between(random, 0.5f, 2) * scale,
                                between(random, 0.5f, 2) * scale);
        Matrix3f turn = null;
        if (turned) {
            turn = new Matrix3f();
            turn.rotX(between(random, -3.14f, 3.14f));
            var about = new Matrix3f();
            about.rotY(between(random, -3.14f, 3.14f));
            turn.mul(about);
            about.rotZ(between(random, -3.14f, 3.14f));
            turn.mul(about);
        }
        var radius = between(random, 0.25f, 1.5f) * scale;
        var from = within(random, half, 2.5f);
        var to = within(random, half, 2.5f);
        if (kind == 1) {
            to = new Point3f(from);
            to.x += between(random, -0.1f, 0.1f) * scale;
            to.y += between(random, -0.1f, 0.1f) * scale;
        } else if (kind == 2) {
            var axis = random.nextInt(3);
            to = new Point3f(from);
            var along = between(random, -5, 5) * scale;
            to.x += axis == 0 ? along : 0;
            to.y += axis == 1 ? along : 0;
            to.z += axis == 2 ? along : 0;
        } else if (kind == 3) {
            var inside = within(random, half, 0.9f);
            to = new Point3f(2 * inside.x - from.x, 2 * inside.y - from.y, 2 * inside.z - from.z);
        } else if (kind == 4) {
            var grazing = grazing(random, half, scale);
            from = grazing[0];
            to = grazing[1];
        }
        var frame = new Case(centre, half, turn, from, to, radius);
        return new Case(centre, half, turn, new Point3f(frame.world(from.x, from.y, from.z)),
                        new Point3f(frame.world(to.x, to.y, to.z)), radius);
    }

    /**
     * A segment in the box's own frame, a hair off one of its faces, edges or corners: in a plane across a direction that
     * points out of the box there, so that a segment outside has its nearest point at that place.
     */
    private static Point3f[] grazing(Random random, Vector3f half, float scale) {
        var h = new float[] { half.x, half.y, half.z };
        var at = new float[3];
        var out = new float[3];
        var held = 1 + random.nextInt(3);
        var first = random.nextInt(3);
        for (var k = 0; k < 3; k++) {
            var i = (first + k) % 3;
            var side = random.nextBoolean() ? 1 : -1;
            at[i] = k < held ? side * h[i] : between(random, -0.8f, 0.8f) * h[i];
            out[i] = k < held ? side * between(random, 0.2f, 1) : 0;
        }
        var outward = new Vector3f(out);
        outward.normalize();
        var along = new Vector3f(between(random, -1, 1), between(random, -1, 1), between(random, -1, 1));
        var off = new Vector3f(outward);
        off.scale(along.dot(outward));
        along.sub(off);
        along.normalize();
        var gap = (float) Math.pow(10, between(random, -6, -3)) * scale * (random.nextInt(4) == 0 ? -1 : 1);
        var near = new Point3f(at);
        near.scaleAdd(gap, outward, near);
        var from = new Point3f();
        from.scaleAdd(-between(random, 0.5f, 4) * scale, along, near);
        var to = new Point3f();
        to.scaleAdd(between(random, 0.5f, 4) * scale, along, near);
        return new Point3f[] { from, to };
    }

    /** What is wrong with the answer for a case, or nothing. */
    private static List<String> faults(Case c, CollisionShape other, float tolerance, Tally tally) {
        var faults = new ArrayList<String>();
        var box = c.box();
        var still = new Vector3d();
        var distance = c.distance(still);
        if (Math.abs(distance - c.radius()) < tolerance) {
            return faults; // too near to touching to call
        }
        var first = box.collidesWith(other);
        var second = other.collidesWith(box);
        var hit = distance < c.radius();
        if (first.collides != hit || second.collides != hit) {
            faults.add("hit " + first.collides + " and " + second.collides + " at distance " + distance);
            return faults;
        }
        if (!hit) {
            tally.apart++;
            return faults;
        }
        if (distance < tolerance) {
            tally.through++;
        } else {
            tally.beside++;
        }

        var out = first.normalFromFirst();
        var back = second.normalFromFirst();
        back.negate();
        // the pair with a capsule gives its normal from the first shape to the second, the one with a sphere the other way
        var given = new Vector3f(first.contactNormal);
        if (other instanceof SphereShape) {
            given.negate();
        }
        if (Math.abs(out.length() - 1) > 1e-4f || !out.epsilonEquals(back, 1e-4f) || !out.epsilonEquals(given, 1e-6f)
            || Math.abs(first.penetrationDepth - second.penetrationDepth) > tolerance) {
            faults.add("the two orders differ, or the normal is not of length one: " + out + " " + back);
        }

        var depth = first.penetrationDepth;
        var shortest = c.shortestMove();
        if (Math.abs(shortest - depth) > tolerance) {
            faults.add("depth " + depth + ", shortest move " + shortest);
        }
        var enough = new Vector3d(out);
        enough.scale(depth + tolerance);
        if (c.distance(enough) < c.radius()) {
            faults.add("still " + (c.radius() - c.distance(enough)) + " deep after moving by the depth " + depth);
        }

        if (depth > 2 * tolerance) {
            for (var direction : DIRECTIONS) {
                var less = new Vector3d(direction);
                less.scale(depth - tolerance);
                if (c.distance(less) > c.radius()) {
                    faults.add("clear after a shorter move than " + depth + ", toward " + direction);
                    break;
                }
            }
        }

        var point = first.contactPoint;
        var local = c.local(point.x, point.y, point.z);
        if (Math.abs(local[0]) > c.half().x + tolerance || Math.abs(local[1]) > c.half().y + tolerance
            || Math.abs(local[2]) > c.half().z + tolerance) {
            faults.add("contact " + point + " is off the box");
        }
        var segment = new Vector3d(c.b().x - c.a().x, c.b().y - c.a().y, c.b().z - c.a().z);
        var to = new Vector3d(point.x - c.a().x, point.y - c.a().y, point.z - c.a().z);
        var at = segment.lengthSquared() == 0 ? 0 : Math.max(0, Math.min(1, to.dot(segment) / segment.lengthSquared()));
        to.scaleAdd(-at, segment, to);
        if (to.length() > c.radius() + tolerance) {
            faults.add("contact " + point + " is " + (to.length() - c.radius()) + " outside the capsule");
        }
        if (!second.contactPoint.epsilonEquals(point, tolerance)) {
            faults.add("contacts differ between the orders");
        }
        return faults;
    }

    private static void run(boolean turned) {
        var random = new Random(turned ? 73 : 37);
        var wrong = new ArrayList<String>();
        var tally = new Tally();
        var cases = 0;
        for (var placement : new float[][] { { 1, 0 }, { 0.01f, 0 }, { 100, 0 }, { 1, 1000 }, { 0.01f, 5 } }) {
            for (var i = 0; i < 300; i++) {
                var c = random(random, turned, placement[0], placement[1], i % 5);
                cases++;
                var faults = faults(c, c.capsule(new Vector3d()), tolerance(placement[0], placement[1]), tally);
                if (!faults.isEmpty()) {
                    wrong.add("scale " + placement[0] + " offset " + placement[1] + ": " + faults + " for " + c);
                }
            }
        }
        System.out.println("capsule against " + (turned ? "oriented box" : "box") + ": cases=" + cases + " through="
                           + tally.through + " beside=" + tally.beside + " apart=" + tally.apart + " wrong="
                           + wrong.size());
        assertEquals(0, wrong.size(), () -> String.join("\n", wrong.subList(0, Math.min(5, wrong.size()))));
        assertTrue(tally.through > 300 && tally.beside > 150 && tally.apart > 150,
                   "through " + tally.through + " beside " + tally.beside + " apart " + tally.apart);
    }

    @Test
    void aCapsuleAgainstABoxIsMovedClearByTheShortestMove() {
        run(false);
    }

    @Test
    void aCapsuleAgainstAnOrientedBoxIsMovedClearByTheShortestMove() {
        run(true);
    }

    /**
     * A capsule whose segment has no length is a ball: its answer passes the same checks as any other capsule's, and it
     * collides, how deep and which way, as a sphere does. With its centre outside the box the two meet the box at one
     * point; with its centre inside, the sphere reports its centre and the capsule a point out toward the face.
     */
    @Test
    void aCapsuleOfNoLengthIsABall() {
        var random = new Random(11);
        var wrong = new ArrayList<String>();
        var tally = new Tally();
        var compared = 0;
        var comparedInside = 0;
        for (var placement : new float[][] { { 1, 0 }, { 0.01f, 0 }, { 100, 0 }, { 1, 1000 } }) {
            var tolerance = tolerance(placement[0], placement[1]);
            for (var i = 0; i < 200; i++) {
                var drawn = random(random, i % 2 == 1, placement[0], placement[1], 0);
                var c = new Case(drawn.centre(), drawn.half(), drawn.turn(), drawn.a(), drawn.a(), drawn.radius());
                var faults = faults(c, c.capsule(new Vector3d()), tolerance, tally);
                if (!faults.isEmpty()) {
                    wrong.add(faults + " for " + c);
                }
                var inside = c.distance(new Vector3d()) < tolerance;
                var box = c.box();
                var capsule = c.capsule(new Vector3d());
                var sphere = new SphereShape(c.a(), c.radius());
                for (var pair : new CollisionShape.CollisionResult[][] {
                { capsule.collidesWith(box), sphere.collidesWith(box) },
                { box.collidesWith(capsule), box.collidesWith(sphere) } }) {
                    if (Math.abs(c.distance(new Vector3d()) - c.radius()) < tolerance) {
                        continue;
                    }
                    if (pair[0].collides != pair[1].collides) {
                        wrong.add("capsule " + pair[0].collides + ", sphere " + pair[1].collides + " for " + c);
                    } else if (pair[0].collides) {
                        compared++;
                        comparedInside += inside ? 1 : 0;
                        if (Math.abs(pair[0].penetrationDepth - pair[1].penetrationDepth) > tolerance
                            || !pair[0].normalFromFirst().epsilonEquals(pair[1].normalFromFirst(), 1e-3f)
                            || !inside && !pair[0].contactPoint.epsilonEquals(pair[1].contactPoint, tolerance)) {
                            wrong.add("capsule and sphere differ for " + c);
                        }
                    }
                }
            }
        }
        assertEquals(0, wrong.size(), () -> String.join("\n", wrong.subList(0, Math.min(5, wrong.size()))));
        assertTrue(compared > 100 && comparedInside > 60 && tally.through > 30 && tally.apart > 100,
                   "compared " + compared + " of them inside " + comparedInside + " through " + tally.through + " apart "
                   + tally.apart);
    }

    /** A sphere with its centre in a box is out by the nearest face, and its radius more. */
    @Test
    void aSphereCentredInABoxIsMovedClearByTheShortestMove() {
        var random = new Random(29);
        var wrong = new ArrayList<String>();
        var tally = new Tally();
        var cases = 0;
        for (var placement : new float[][] { { 1, 0 }, { 0.01f, 0 }, { 100, 0 }, { 1, 1000 }, { 0.01f, 5 } }) {
            for (var turned : new boolean[] { false, true }) {
                for (var i = 0; i < 100; i++) {
                    var drawn = random(random, turned, placement[0], placement[1], 0);
                    var at = within(random, drawn.half(), 0.95f);
                    var centre = new Point3f(drawn.world(at.x, at.y, at.z));
                    var c = new Case(drawn.centre(), drawn.half(), drawn.turn(), centre, centre, drawn.radius());
                    cases++;
                    var faults = faults(c, new SphereShape(centre, c.radius()), tolerance(placement[0], placement[1]),
                                        tally);
                    if (!faults.isEmpty()) {
                        wrong.add((turned ? "oriented " : "") + "scale " + placement[0] + " offset " + placement[1] + ": "
                                  + faults + " for " + c);
                    }
                }
            }
        }
        assertEquals(0, wrong.size(), () -> wrong.size() + "\n" + String.join("\n", wrong.subList(0, Math.min(5, wrong.size()))));
        assertEquals(cases, tally.through);
    }

    /**
     * Boxes of the half sides given: a level one and seven turned ones near the origin, eight turned ones at each of
     * three distances from it, where a float says less exactly where a thing is, and eight a hundredth the size. A
     * case's radius here is the unit its figures are in.
     */
    private static List<Case> turns(Vector3f half) {
        var random = new Random(3);
        var boxes = new ArrayList<Case>();
        for (var placement : new float[][] { { 1, 0 }, { 1, 100 }, { 1, 1000 }, { 1, 100_000 }, { 0.01f, 10 } }) {
            var unit = placement[0];
            var centre = new Point3f(placement[1] + 3, placement[1] - 2, placement[1] + 5);
            var sides = new Vector3f(half);
            sides.scale(unit);
            for (var i = 0; i < 8; i++) {
                var level = placement[1] == 0 && i == 0;
                var turn = level ? null : random(random, true, 1, 0, 0).turn();
                boxes.add(new Case(centre, sides, turn, centre, centre, unit));
            }
        }
        return boxes;
    }

    /**
     * A capsule against the box, both given in the box's frame and in its unit, is met at the point given, that deep,
     * the box's top face's way out.
     */
    private static void assertMet(Case box, Point3f from, Point3f to, float radius, float depth, Point3f contact) {
        var unit = box.radius();
        var centre = box.centre();
        var tolerance = 1e-4f * unit + 8 * Math.ulp(Math.max(Math.abs(centre.x),
                                                            Math.max(Math.abs(centre.y), Math.abs(centre.z))));
        var capsule = new CapsuleShape(new Point3f(box.world(from.x * unit, from.y * unit, from.z * unit)),
                                       new Point3f(box.world(to.x * unit, to.y * unit, to.z * unit)), radius * unit);
        var result = box.box().collidesWith(capsule);
        var at = "from " + from + " to " + to + " radius " + radius + " in units of " + unit + " about " + centre
                 + (box.turn() == null ? "" : " turned " + box.turn());
        assertTrue(result.collides, at);
        assertEquals(depth * unit, result.penetrationDepth, tolerance, at);
        var up = new Vector3f(0, 1, 0);
        if (box.turn() != null) {
            box.turn().transform(up);
        }
        // the ends are only as exact as floats are out here, which tilts the segment and so the way out by that much
        assertTrue(result.normalFromFirst().epsilonEquals(up, tolerance / unit), at + ": " + result.normalFromFirst());
        var expected = new Point3f(box.world(contact.x * unit, contact.y * unit, contact.z * unit));
        assertTrue(result.contactPoint.epsilonEquals(expected, tolerance),
                   at + ": " + result.contactPoint + " not " + expected);
    }

    @Test
    void aCapsuleLyingOnAFaceIsMetAtTheMiddleOfThePartOverIt() {
        for (var box : turns(new Vector3f(2, 1, 1.5f))) {
            // all of it over the top face, half a unit into it
            assertMet(box, new Point3f(-1.5f, 1.5f, 0.5f), new Point3f(0.5f, 1.5f, 0.5f), 1, 0.5f,
                      new Point3f(-0.5f, 1, 0.5f));
            // past one edge of the face: the part over the box runs from -1 to 2
            assertMet(box, new Point3f(-1, 1.5f, 0), new Point3f(5, 1.5f, 0), 1, 0.5f, new Point3f(0.5f, 1, 0));
            // sunk until its axis is just under the face
            assertMet(box, new Point3f(-1.5f, 0.95f, 0.5f), new Point3f(0.5f, 0.95f, 0.5f), 0.25f, 0.3f,
                      new Point3f(-0.5f, 1, 0.5f));
        }
    }

    /**
     * The contact of a capsule through a box is out along the move from the deep end of the part inside, no further than
     * the radius and no further than the face.
     */
    @Test
    void aTiltedCapsuleThroughABoxIsMetAtItsDeepEnd() {
        var deep = new Point3f(0, 1, 0);
        var out = new Point3f(0.5f, 5, 0);
        for (var box : turns(new Vector3f(2, 2, 2))) {
            for (var ends : new Point3f[][] { { deep, out }, { out, deep } }) {
                assertMet(box, ends[0], ends[1], 0.25f, 1.25f, new Point3f(0, 1.25f, 0));
                assertMet(box, ends[0], ends[1], 2, 3, new Point3f(0, 2, 0));
            }
        }
    }

    /**
     * A capsule whose radius is far more than the box is wide has its segment that far off, where floats are coarse
     * beside the box. Lying level it is met at the middle of the part over the face all the same.
     */
    @Test
    void aCapsuleMuchWiderThanTheBoxIsMetAtTheMiddleWhenItLiesOnIt() {
        for (var box : turns(new Vector3f(0.5f, 0.5f, 0.5f))) {
            assertMet(box, new Point3f(-0.3f, 100, 0.1f), new Point3f(0.2f, 100, 0.1f), 100, 0.5f,
                      new Point3f(-0.05f, 0.5f, 0.1f));
        }
    }

    /**
     * A radius some twenty thousand times the box's half side. The places along the segment as near as the nearest run
     * far past the box both ways, so it is what the first and the last come to on the box that is halved, not the places
     * themselves.
     */
    @Test
    void aCapsuleFarWiderThanASmallBoxIsMetAtTheMiddleOfIt() {
        var half = new Vector3f(0.05f, 0.05f, 0.05f);
        var radius = 1000f;
        var y = half.y + radius - 1; // one unit into the radius
        var missed = new ArrayList<String>();
        for (var offset : new float[] { 0, 100, 1000 }) {
            var random = new Random(11);
            var off = 0;
            for (var i = 0; i < 1000; i++) {
                var turn = new Matrix3f();
                turn.rotX(between(random, 0, 6.28f));
                var about = new Matrix3f();
                about.rotZ(between(random, 0, 6.28f));
                turn.mul(about);
                var centre = new Point3f(offset + random.nextFloat(), offset + random.nextFloat(),
                                         offset + random.nextFloat());
                var from = new Point3f(-1, y, 0);
                var to = new Point3f(1, y, 0);
                for (var end : new Point3f[] { from, to }) {
                    turn.transform(end);
                    end.add(centre);
                }
                var box = new Case(centre, half, turn, from, to, radius);
                var result = box.box().collidesWith(box.capsule(new Vector3d()));
                assertTrue(result.collides, box.toString());
                var point = result.contactPoint;
                var local = box.local(point.x, point.y, point.z);
                if (Math.abs(local[0]) > 0.2 * half.x || Math.abs(local[2]) > 0.2 * half.z) {
                    off++;
                }
            }
            if (off > 0) {
                missed.add(off + " of 1000 off the middle at " + offset);
            }
        }
        assertEquals(List.of(), missed);
    }

    /** Both orders of the pair carry the contacts given, in the box's frame and unit, and no others. */
    private static void assertHeld(Case box, Point3f from, Point3f to, float radius, Point3f... contacts) {
        var unit = box.radius();
        var centre = box.centre();
        var tolerance = 1e-4f * unit + 8 * Math.ulp(Math.max(Math.abs(centre.x),
                                                            Math.max(Math.abs(centre.y), Math.abs(centre.z))));
        var capsule = new CapsuleShape(new Point3f(box.world(from.x * unit, from.y * unit, from.z * unit)),
                                       new Point3f(box.world(to.x * unit, to.y * unit, to.z * unit)), radius * unit);
        for (var result : List.of(box.box().collidesWith(capsule), capsule.collidesWith(box.box()))) {
            var at = "from " + from + " to " + to + " in units of " + unit + " about " + centre
                     + (box.turn() == null ? "" : " turned " + box.turn()) + ": " + result.contactManifold;
            assertTrue(result.collides, at);
            assertEquals(contacts.length, result.contactManifold.size(), at);
            for (var contact : contacts) {
                var expected = new Point3f(box.world(contact.x * unit, contact.y * unit, contact.z * unit));
                assertTrue(result.contactManifold.stream().anyMatch(p -> p.epsilonEquals(expected, tolerance)),
                           at + " lacks " + expected);
            }
        }
    }

    @Test
    void aCapsuleLyingOnAFaceIsHeldAtBothEndsOfThePartOverIt() {
        for (var box : turns(new Vector3f(2, 1, 1.5f))) {
            assertHeld(box, new Point3f(-1.5f, 1.5f, 0.5f), new Point3f(0.5f, 1.5f, 0.5f), 1,
                       new Point3f(-1.5f, 1, 0.5f), new Point3f(0.5f, 1, 0.5f));
            // past one edge of the face: the part over the box runs from -1 to 2
            assertHeld(box, new Point3f(-1, 1.5f, 0), new Point3f(5, 1.5f, 0), 1, new Point3f(-1, 1, 0),
                       new Point3f(2, 1, 0));
            // sunk until its axis is just under the face
            assertHeld(box, new Point3f(-1.5f, 0.95f, 0.5f), new Point3f(0.5f, 0.95f, 0.5f), 0.25f,
                       new Point3f(-1.5f, 1, 0.5f), new Point3f(0.5f, 1, 0.5f));
            // tilted, it rests on its low end alone
            assertHeld(box, new Point3f(-1.5f, 1.5f, 0.5f), new Point3f(0.5f, 2, 0.5f), 1,
                       new Point3f(-1.5f, 1, 0.5f));
        }
    }

    /**
     * A sphere whose centre is on a face to within float rounding, either side of it, is moved straight off that face:
     * the difference of two such points of the world says nothing of the way out.
     */
    @Test
    void aSphereCentredWithinRoundingOfAFaceIsMovedStraightOffIt() {
        var random = new Random(17);
        var wrong = new ArrayList<String>();
        var outsideByRounding = 0;
        for (var box : turns(new Vector3f(2, 1, 1.5f))) {
            var unit = box.radius();
            var half = box.half();
            var centre = box.centre();
            var step = Math.ulp(Math.max(Math.abs(centre.x), Math.max(Math.abs(centre.y), Math.abs(centre.z)))
                                + 4 * unit);
            var up = new Vector3f(0, 1, 0);
            if (box.turn() != null) {
                box.turn().transform(up);
            }
            for (var i = 0; i < 50; i++) {
                var at = box.world(between(random, -0.8f, 0.8f) * half.x, half.y + (i % 5 - 2) * step,
                                   between(random, -0.8f, 0.8f) * half.z);
                var sphere = new SphereShape(new Point3f(at), unit);
                var shape = box.box();
                if (shape instanceof OrientedBoxShape turned
                    && turned.worldToLocal(sphere.getPosition()).y > turned.getHalfExtents().y) {
                    outsideByRounding++;
                }
                var result = shape.collidesWith(sphere);
                if (!result.collides || !result.normalFromFirst().epsilonEquals(up, 1e-4f)
                    || Math.abs(result.penetrationDepth - unit) > 1e-4f * unit + 8 * step) {
                    wrong.add("centre " + at + " of box about " + centre + ": "
                              + (result.collides ? result.normalFromFirst() + " deep " + result.penetrationDepth
                                                 : "no hit") + ", up is " + up);
                }
            }
        }
        var outside = outsideByRounding;
        assertEquals(0, wrong.size(),
                     () -> wrong.size() + " wrong of which centres outside " + outside + "\n" + String.join("\n",
                                                                                                           wrong.subList(
                                                                                                           0, Math.min(
                                                                                                           5,
                                                                                                           wrong.size()))));
        assertTrue(outsideByRounding > 200, "centres a rounding outside the face: " + outsideByRounding);
    }

    /** A box of half 2 about the origin; the figures can be checked by eye. */
    @Test
    void namedPlacesOfACapsuleAgainstABox() {
        var box = new BoxShape(new Point3f(), new Vector3f(2, 2, 2));

        // lying 0.5 into the top, its middle part over the box: met at the middle of that part
        var lying = box.collidesWith(new CapsuleShape(new Point3f(-5, 2.5f, 0), new Point3f(5, 2.5f, 0), 1));
        assertEquals(0.5f, lying.penetrationDepth, 1e-5f);
        assertTrue(lying.normalFromFirst().epsilonEquals(new Vector3f(0, 1, 0), 1e-5f));
        assertTrue(lying.contactPoint.epsilonEquals(new Point3f(0, 2, 0), 1e-5f), lying.contactPoint.toString());

        // through the box, 0.5 under the top: out by the top, past it by the radius
        var through = box.collidesWith(new CapsuleShape(new Point3f(-5, 1.5f, 0), new Point3f(5, 1.5f, 0), 1));
        assertEquals(1.5f, through.penetrationDepth, 1e-5f);
        assertTrue(through.normalFromFirst().epsilonEquals(new Vector3f(0, 1, 0), 1e-5f));

        // its far end alone inside, the segment's nearest point to the middle of the box clear of it
        var slanting = new CapsuleShape(new Point3f(0, 6, 0), new Point3f(2, 1.5f, 0), 0.25f);
        assertTrue(box.collidesWith(slanting).collides, "slanting into the top by an edge");

        // an end cap off a corner
        var corner = box.collidesWith(new CapsuleShape(new Point3f(3, 3, 3), new Point3f(5, 5, 5), 2));
        assertEquals((float) (2 - Math.sqrt(3)), corner.penetrationDepth, 1e-5f);
        assertTrue(corner.contactPoint.epsilonEquals(new Point3f(2, 2, 2), 1e-5f));

        assertFalse(box.collidesWith(new CapsuleShape(new Point3f(3, 3, 3), new Point3f(5, 5, 5), 1.7f)).collides);
    }
}
