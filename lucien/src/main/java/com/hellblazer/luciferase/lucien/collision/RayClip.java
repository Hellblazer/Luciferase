/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.Ray3D;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;

/**
 * Where a ray's line runs through the pieces the shapes are made of, in distances along the ray that may lie behind its
 * origin or past its end. Worked out in double: the float ray is taken as it is, and what a shape loses to rounding on
 * top of that it loses where the ray is parallel to something, or grazes it.
 *
 * @author hal.hildebrand
 */
final class RayClip {

    /** How far outside a triangle, in its barycentric coordinates, still counts as its edge. */
    static final double EDGE = 1e-5;

    /** The sine below which a ray lies in a triangle's plane rather than crossing it. */
    private static final double COPLANAR = 1e-9;

    private RayClip() {
    }

    /**
     * The stretch of the ray's line inside an axis aligned box, faces included, or null if it never is. A ray that runs
     * along a face has no crossing of that face's plane to divide for: it is inside that slab throughout or not at all.
     */
    static double[] box(Ray3D ray, Point3f min, Point3f max) {
        var stretch = new double[] { Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY };
        var origin = ray.origin();
        var direction = ray.direction();
        var through = slab(stretch, origin.x, direction.x, min.x, max.x)
                      && slab(stretch, origin.y, direction.y, min.y, max.y)
                      && slab(stretch, origin.z, direction.z, min.z, max.z);
        return through ? stretch : null;
    }

    private static boolean slab(double[] stretch, double origin, double direction, double min, double max) {
        if (direction == 0) {
            return origin >= min && origin <= max;
        }
        var first = (min - origin) / direction;
        var second = (max - origin) / direction;
        stretch[0] = Math.max(stretch[0], Math.min(first, second));
        stretch[1] = Math.min(stretch[1], Math.max(first, second));
        return stretch[0] <= stretch[1];
    }

    /** The stretch of the ray's line inside a ball, or null if it never is. */
    static double[] ball(Ray3D ray, Point3f center, float radius) {
        var fromCenter = new Vector3d(ray.origin());
        fromCenter.sub(new Vector3d(center));
        var direction = new Vector3d(ray.direction());
        var a = direction.lengthSquared();
        var across = new Vector3d();
        across.cross(fromCenter, direction);
        var squared = (double) radius * radius;
        return roots(a, fromCenter.dot(direction), fromCenter.lengthSquared() - squared,
                     a * squared - across.lengthSquared());
    }

    /**
     * The roots, lesser first, of {@code a t^2 + 2 half t + c}, given the quarter discriminant, or null if it is
     * negative. The root nearer zero is taken from the product of the two, so that a small {@code a} does not cost it
     * its digits.
     */
    static double[] roots(double a, double half, double c, double quarterDiscriminant) {
        if (quarterDiscriminant < 0) {
            return null;
        }
        var q = -(half + Math.copySign(Math.sqrt(quarterDiscriminant), half));
        if (q == 0) {
            return new double[] { 0, 0 };
        }
        var first = q / a;
        var second = c / q;
        return new double[] { Math.min(first, second), Math.max(first, second) };
    }

    /**
     * Where the ray's line crosses a triangle, edges included: the distance and the two barycentric coordinates, or null
     * if it does not cross it. A line in the triangle's own plane does not cross it.
     */
    static double[] triangle(Point3f origin, Vector3f direction, Point3f v0, Point3f v1, Point3f v2) {
        var edge1 = new Vector3d(v1);
        edge1.sub(new Vector3d(v0));
        var edge2 = new Vector3d(v2);
        edge2.sub(new Vector3d(v0));
        var along = new Vector3d(direction);
        var h = new Vector3d();
        h.cross(along, edge2);
        var determinant = edge1.dot(h);
        var normal = new Vector3d();
        normal.cross(edge1, edge2);
        // the determinant grows with the triangle, so it is judged against the triangle's own size
        if (Math.abs(determinant) <= COPLANAR * normal.length() * along.length()) {
            return null;
        }
        var s = new Vector3d(origin);
        s.sub(new Vector3d(v0));
        var u = s.dot(h) / determinant;
        var q = new Vector3d();
        q.cross(s, edge1);
        var v = along.dot(q) / determinant;
        if (u < -EDGE || v < -EDGE || u + v > 1 + EDGE) {
            return null;
        }
        return new double[] { edge2.dot(q) / determinant, u, v };
    }
}
