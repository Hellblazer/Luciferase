/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
import com.hellblazer.luciferase.lucien.entity.EntityBounds;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;

/**
 * Capsule collision shape for narrow-phase collision detection. A capsule is a cylinder with hemispherical caps on both
 * ends.
 *
 * @author hal.hildebrand
 */
public final class CapsuleShape extends CollisionShape {

    private final Point3f endpoint1;
    private final Point3f endpoint2;
    private final float   radius;
    private final float   height;

    /**
     * Create a capsule from two endpoints and a radius
     *
     * @throws IllegalArgumentException if an endpoint or the radius is not finite
     */
    public CapsuleShape(Point3f endpoint1, Point3f endpoint2, float radius) {
        super(calculateCenter(endpoint1, endpoint2));
        requireFinite(endpoint1, endpoint2, radius);
        this.endpoint1 = new Point3f(endpoint1);
        this.endpoint2 = new Point3f(endpoint2);
        this.radius = radius;
        this.height = endpoint1.distance(endpoint2);
    }

    /**
     * Create a vertical capsule centered at position
     *
     * @throws IllegalArgumentException if the centre, the height or the radius is not finite, or an end is not
     */
    public CapsuleShape(Point3f center, float height, float radius) {
        super(center);
        this.radius = radius;
        this.height = height;

        // Create vertical endpoints
        float halfHeight = height / 2;
        this.endpoint1 = new Point3f(center.x, center.y - halfHeight, center.z);
        this.endpoint2 = new Point3f(center.x, center.y + halfHeight, center.z);
        // a centre or a height that is not finite leaves an end that is not
        requireFinite(endpoint1, endpoint2, radius);
    }

    /** A part that is not finite gives contacts that are no number, or infinitely deep. */
    private static void requireFinite(Point3f first, Point3f second, float radius) {
        for (var value : new float[] { first.x, first.y, first.z, second.x, second.y, second.z, radius }) {
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException(
                "A capsule's ends and radius must be finite: " + first + " " + second + " radius " + radius);
            }
        }
    }

    /** Every field as it is: working the centre or the height out from the endpoints again would round differently. */
    private CapsuleShape(CapsuleShape original) {
        super(original.position);
        this.endpoint1 = new Point3f(original.endpoint1);
        this.endpoint2 = new Point3f(original.endpoint2);
        this.radius = original.radius;
        this.height = original.height;
    }

    private static Point3f calculateCenter(Point3f p1, Point3f p2) {
        Point3f center = new Point3f();
        center.interpolate(p1, p2, 0.5f);
        return center;
    }

    @Override
    public CollisionResult collidesWith(CollisionShape other) {
        return CollisionDetector.detectCollision(this, other);
    }

    @Override
    public EntityBounds getAABB() {
        float minX = Math.min(endpoint1.x, endpoint2.x) - radius;
        float minY = Math.min(endpoint1.y, endpoint2.y) - radius;
        float minZ = Math.min(endpoint1.z, endpoint2.z) - radius;
        float maxX = Math.max(endpoint1.x, endpoint2.x) + radius;
        float maxY = Math.max(endpoint1.y, endpoint2.y) + radius;
        float maxZ = Math.max(endpoint1.z, endpoint2.z) + radius;

        Point3f min = new Point3f(minX, minY, minZ);
        Point3f max = new Point3f(maxX, maxY, maxZ);
        return new EntityBounds(min, max);
    }

    /**
     * Get the closest point on the capsule's line segment to a given point
     */
    public Point3f getClosestPointOnSegment(Point3f point) {
        Vector3f v = new Vector3f();
        v.sub(endpoint2, endpoint1);

        // only a segment of no length is a point: any other, however short, has a nearest point of its own
        if (v.lengthSquared() == 0) {
            return new Point3f(endpoint1);
        }

        Vector3f w = new Vector3f();
        w.sub(point, endpoint1);

        float t = w.dot(v) / v.dot(v);
        t = Math.max(0, Math.min(1, t));

        Point3f result = new Point3f();
        result.scaleAdd(t, v, endpoint1);

        return result;
    }

    public Point3f getEndpoint1() {
        return new Point3f(endpoint1);
    }

    public Point3f getEndpoint2() {
        return new Point3f(endpoint2);
    }

    public float getHeight() {
        return height;
    }
    
    public float getHalfHeight() {
        return height / 2;
    }

    /**
     * Get a perpendicular direction to the capsule axis; along x for a capsule of no length, which has no axis
     */
    public Vector3f getPerpendicularDirection() {
        Vector3f axis = new Vector3f();
        axis.sub(endpoint2, endpoint1);
        if (axis.lengthSquared() == 0) {
            return new Vector3f(1, 0, 0);
        }
        axis.normalize();

        // Find a perpendicular vector
        Vector3f perpendicular = new Vector3f();
        if (Math.abs(axis.x) < 0.9) {
            perpendicular.set(1, 0, 0);
        } else {
            perpendicular.set(0, 1, 0);
        }

        Vector3f result = new Vector3f();
        result.cross(axis, perpendicular);
        result.normalize();

        return result;
    }

    public float getRadius() {
        return radius;
    }

    @Override
    public Point3f getSupport(Vector3f direction) {
        // Project endpoints onto direction
        float dot1 = endpoint1.x * direction.x + endpoint1.y * direction.y + endpoint1.z * direction.z;
        float dot2 = endpoint2.x * direction.x + endpoint2.y * direction.y + endpoint2.z * direction.z;

        // Choose endpoint with larger projection
        Point3f basePoint = (dot1 > dot2) ? endpoint1 : endpoint2;

        // Add radius along direction
        Vector3f normalizedDir = new Vector3f(direction);
        normalizedDir.normalize();

        Point3f support = new Point3f(basePoint);
        support.x += normalizedDir.x * radius;
        support.y += normalizedDir.y * radius;
        support.z += normalizedDir.z * radius;

        return support;
    }

    /**
     * A capsule is convex, so a ray's line is inside it for one stretch: the stretches inside the two end balls and
     * inside the side between them, joined. A ray along the axis has no side to meet, and the balls give its stretch.
     */
    @Override
    public RayIntersectionResult intersectRay(Ray3D ray) {
        var inside = new double[] { Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY };
        join(inside, RayClip.ball(ray, endpoint1, radius));
        join(inside, RayClip.ball(ray, endpoint2, radius));
        join(inside, side(ray));

        if (inside[0] > inside[1]) {
            return RayIntersectionResult.noIntersection();
        }
        // where the ray enters, or where it leaves if it starts inside
        var t = (float) (inside[0] >= 0 ? inside[0] : inside[1]);
        if (t < 0 || t > ray.maxDistance()) {
            return RayIntersectionResult.noIntersection();
        }

        Point3f intersectionPoint = ray.pointAt(t);
        Point3f closestOnSegment = getClosestPointOnSegment(intersectionPoint);
        Vector3f normal = new Vector3f();
        normal.sub(intersectionPoint, closestOnSegment);
        normal.normalize();

        return RayIntersectionResult.intersection(t, intersectionPoint, normal);
    }

    private static void join(double[] inside, double[] stretch) {
        if (stretch != null) {
            inside[0] = Math.min(inside[0], stretch[0]);
            inside[1] = Math.max(inside[1], stretch[1]);
        }
    }

    /**
     * The stretch of the ray's line inside the cylinder between the two ends, or null. The terms come from cross
     * products with the axis, which keep their digits as the ray lines up with it, where the difference of two nearly
     * equal squares does not.
     */
    private double[] side(Ray3D ray) {
        var axis = new Vector3d(endpoint2);
        axis.sub(new Vector3d(endpoint1));
        var length = axis.lengthSquared();
        if (length == 0) {
            return null;
        }
        var direction = new Vector3d(ray.direction());
        var from = new Vector3d(ray.origin());
        from.sub(new Vector3d(endpoint1));
        var across = new Vector3d();
        across.cross(direction, axis);
        var a = across.lengthSquared() / length;
        if (a == 0) {
            return null;
        }
        var off = new Vector3d();
        off.cross(from, axis);
        var squared = (double) radius * radius;
        var skew = from.dot(across);
        var stretch = RayClip.roots(a, off.dot(across) / length, off.lengthSquared() / length - squared,
                                    a * squared - skew * skew / length);
        if (stretch == null) {
            return null;
        }
        // and between the planes through the ends
        var along = from.dot(axis);
        var rate = direction.dot(axis);
        if (rate == 0) {
            return along >= 0 && along <= length ? stretch : null;
        }
        var first = -along / rate;
        var second = (length - along) / rate;
        stretch[0] = Math.max(stretch[0], Math.min(first, second));
        stretch[1] = Math.min(stretch[1], Math.max(first, second));
        return stretch[0] <= stretch[1] ? stretch : null;
    }

    @Override
    public void translate(Vector3f delta) {
        position.add(delta);
        endpoint1.add(delta);
        endpoint2.add(delta);
    }

    @Override
    public Runnable savePlacement() {
        var placed = super.savePlacement();
        var first = new Point3f(endpoint1);
        var second = new Point3f(endpoint2);
        return () -> {
            placed.run();
            endpoint1.set(first);
            endpoint2.set(second);
        };
    }

    @Override
    public CapsuleShape copy() {
        return new CapsuleShape(this);
    }
}
