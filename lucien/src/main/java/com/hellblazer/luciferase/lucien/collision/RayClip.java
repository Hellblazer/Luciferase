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

    private static final Point3f ZERO = new Point3f();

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
     * Where a ray's line meets a triangle.
     *
     * @param t      the distance along the ray: 0 exactly when the origin is on the triangle
     * @param u      the barycentric coordinate of the triangle's second corner
     * @param v      that of its third
     * @param onEdge the line runs through an edge or a corner
     */
    record Crossing(double t, double u, double v, boolean onEdge) {
    }

    /**
     * Where the ray's line crosses a triangle, edges and corners included and nothing outside them, or null if it does
     * not. A line in the triangle's own plane does not cross it. Decided from the three determinants of the direction and
     * two corners seen from the origin, whose signs are exact: two triangles that share an edge agree on which side of it
     * a line passes, so no line slips between them.
     */
    static Crossing triangle(Point3f origin, Vector3f direction, Point3f v0, Point3f v1, Point3f v2) {
        var e0 = Determinant.of(direction, ZERO, v1, origin, v2, origin);
        var e1 = Determinant.of(direction, ZERO, v2, origin, v0, origin);
        var e2 = Determinant.of(direction, ZERO, v0, origin, v1, origin);
        var sum = e0 + e1 + e2;
        var oneSide = e0 >= 0 && e1 >= 0 && e2 >= 0 || e0 <= 0 && e1 <= 0 && e2 <= 0;
        if (!oneSide || sum == 0) {
            return null;
        }
        var above = Determinant.of(v1, v0, v2, v0, origin, v0);
        var t = above == 0 ? 0 : -above / sum; // never a negative nothing
        return new Crossing(t, e1 / sum, e2 / sum, e0 == 0 || e1 == 0 || e2 == 0);
    }
}
