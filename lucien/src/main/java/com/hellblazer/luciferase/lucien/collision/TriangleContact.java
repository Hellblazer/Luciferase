// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;

/**
 * Where a shape meets one triangle of a mesh: the contact point, the way the shape has to move to leave the triangle
 * ({@code normal}, of length one) and how far ({@code depth}). The corners of the triangle may be listed either way.
 *
 * @author hal.hildebrand
 */
record TriangleContact(Point3f point, Vector3f normal, float depth) {

    /** A segment nearer the triangle than this part of the radius is taken to meet it. */
    private static final double MEETING = 1e-6;
    /** Vectors whose cross product is smaller than this part of the product of their lengths are taken as parallel. */
    private static final double PARALLEL = 1e-6;
    /** How far outside a face of a hull still counts as on it, when a triangle is cut to the hull. */
    private static final double ON_FACE = 1e-5;

    /**
     * A ball of {@code radius} swept along the segment from {@code a} to {@code b}: a capsule, or a sphere when the two
     * are one point. Where the segment stays clear of the triangle the move is away from the triangle's nearest point,
     * by what the radius reaches past it. Where the segment meets the triangle the move is along the triangle's normal,
     * the shorter of the two ways that takes the whole shape off the triangle's plane; a move off the edge of a
     * triangle can be shorter still and is not taken, since on a mesh that is into the next triangle.
     *
     * @return null when the shape does not reach the triangle
     */
    static TriangleContact ball(Point3f a, Point3f b, float radius, Point3f v0, Point3f v1, Point3f v2) {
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
            return new TriangleContact(point, new Vector3f(away), (float) (radius - distance));
        }
        var normal = planeNormal(corners);
        if (normal == null) {
            return new TriangleContact(point, new Vector3f(across(minus(to, from), corners)), radius);
        }
        var atA = minus(from, corners[0]).dot(normal);
        var atB = minus(to, corners[0]).dot(normal);
        var up = radius - Math.min(atA, atB);
        var down = radius + Math.max(atA, atB);
        if (down < up) {
            normal.negate();
        }
        return new TriangleContact(point, new Vector3f(normal), (float) Math.min(up, down));
    }

    /**
     * The shortest move that takes a triangle out of a convex hull it meets. Both are convex, so they are apart once
     * they are apart along one of: the normal of the triangle, the normal of a face of the hull, or a line across an
     * edge of each. The move is along whichever of these needs the least.
     */
    static TriangleContact outOfHull(Point3f v0, Point3f v1, Point3f v2, ConvexHullShape hull) {
        var corners = new Point3d[] { new Point3d(v0), new Point3d(v1), new Point3d(v2) };
        var vertices = hull.getVertices().stream().map(Point3d::new).toList();
        var faces = hull.getFaces();
        var edges = new Vector3d[] { minus(corners[1], corners[0]), minus(corners[2], corners[1]),
                                     minus(corners[0], corners[2]) };

        var axes = new ArrayList<Vector3d>();
        var normal = planeNormal(corners);
        if (normal != null) {
            axes.add(normal);
        }
        for (var face : faces) {
            axes.add(new Vector3d(face.normal));
            var side = new int[] { face.v0, face.v1, face.v2 };
            for (var i = 0; i < 3; i++) {
                var hullEdge = minus(vertices.get(side[(i + 1) % 3]), vertices.get(side[i]));
                for (var edge : edges) {
                    var across = cross(hullEdge, edge);
                    if (across != null) {
                        axes.add(across);
                    }
                }
            }
        }

        var depth = Double.MAX_VALUE;
        var out = new Vector3d(0, 1, 0);
        for (var axis : axes) {
            var low = Double.MAX_VALUE;
            var high = -Double.MAX_VALUE;
            for (var corner : corners) {
                var at = minus(corner, corners[0]).dot(axis);
                low = Math.min(low, at);
                high = Math.max(high, at);
            }
            var bottom = Double.MAX_VALUE;
            var top = -Double.MAX_VALUE;
            for (var vertex : vertices) {
                var at = minus(vertex, corners[0]).dot(axis);
                bottom = Math.min(bottom, at);
                top = Math.max(top, at);
            }
            var forward = top - low; // puts the lowest of the triangle at the top of the hull
            var backward = high - bottom;
            var least = Math.min(forward, backward);
            if (least < depth) {
                depth = least;
                out.set(axis);
                if (backward < forward) {
                    out.negate();
                }
            }
        }
        return new TriangleContact(deepest(corners, vertices, faces, out), new Vector3f(out),
                                   (float) Math.max(0, depth));
    }

    /**
     * The point of the triangle that is furthest into the hull, against the way out: the middle of those points when a
     * whole edge or the whole of it is as far in. For a flat hull, the point of the triangle nearest the hull's middle.
     */
    private static Point3f deepest(Point3d[] corners, List<Point3d> vertices, List<ConvexHullShape.HullFace> faces,
                                   Vector3d out) {
        var polygon = new ArrayList<>(List.of(corners));
        for (var face : faces) {
            var normal = new Vector3d(face.normal);
            var on = vertices.get(face.v0);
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
        if (faces.size() > 1 && !polygon.isEmpty()) {
            var lowest = polygon.stream().mapToDouble(p -> minus(p, corners[0]).dot(out)).min().orElseThrow();
            var far = polygon.stream().filter(p -> minus(p, corners[0]).dot(out) <= lowest + 10 * ON_FACE).toList();
            far.forEach(middle::add);
            middle.scale(1.0 / far.size());
            return new Point3f(middle);
        }
        vertices.forEach(middle::add);
        middle.scale(1.0 / vertices.size());
        return new Point3f(nearest(middle, middle, corners)[1]);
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
