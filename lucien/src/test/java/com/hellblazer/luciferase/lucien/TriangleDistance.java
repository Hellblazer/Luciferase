// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import javax.vecmath.Point3f;

/** The distance from a point to a triangle, in double arithmetic: a caller's distance for the nearest-entity tests. */
final class TriangleDistance {

    private TriangleDistance() {
    }

    static double of(Point3f point, Point3f a, Point3f b, Point3f c) {
        double[] p = { point.x, point.y, point.z };
        double[] u = { a.x, a.y, a.z };
        double[] v = { b.x, b.y, b.z };
        double[] w = { c.x, c.y, c.z };
        var least = Math.min(Math.min(segment(p, u, v), segment(p, v, w)), segment(p, w, u));
        // over the face: the foot of the perpendicular, where it falls inside the three sides
        var side = minus(v, u);
        var other = minus(w, u);
        var normal = cross(side, other);
        var length = dot(normal, normal);
        if (length > 0) {
            var to = minus(p, u);
            var along = dot(cross(to, other), normal) / length;
            var across = dot(cross(side, to), normal) / length;
            if (along >= 0 && across >= 0 && along + across <= 1) {
                least = Math.min(least, Math.abs(dot(to, normal)) / Math.sqrt(length));
            }
        }
        return least;
    }

    private static double segment(double[] p, double[] a, double[] b) {
        var side = minus(b, a);
        var to = minus(p, a);
        var length = dot(side, side);
        var t = length > 0 ? Math.max(0, Math.min(1, dot(to, side) / length)) : 0;
        double[] from = { to[0] - t * side[0], to[1] - t * side[1], to[2] - t * side[2] };
        return Math.sqrt(dot(from, from));
    }

    private static double[] minus(double[] a, double[] b) {
        return new double[] { a[0] - b[0], a[1] - b[1], a[2] - b[2] };
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[] { a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0] };
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }
}
