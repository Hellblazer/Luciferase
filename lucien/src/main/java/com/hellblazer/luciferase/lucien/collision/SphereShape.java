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
import javax.vecmath.Vector3f;

/**
 * Sphere collision shape for narrow-phase collision detection.
 *
 * @author hal.hildebrand
 */
public final class SphereShape extends CollisionShape {

    private final float radius;

    /**
     * @throws IllegalArgumentException if the centre or the radius is not finite, or the radius is not positive
     */
    public SphereShape(Point3f center, float radius) {
        super(center);
        // a part that is not finite gives contacts that are no number, or infinitely deep
        if (!Float.isFinite(center.x) || !Float.isFinite(center.y) || !Float.isFinite(center.z)
            || !Float.isFinite(radius)) {
            throw new IllegalArgumentException(
            "A sphere's centre and radius must be finite: " + center + " radius " + radius);
        }
        if (radius <= 0) {
            throw new IllegalArgumentException("Radius must be positive");
        }
        this.radius = radius;
    }

    /** Every field as it is: a sphere moved to where nothing is finite still has a copy. */
    private SphereShape(SphereShape original) {
        super(original.position);
        this.radius = original.radius;
    }

    @Override
    public CollisionResult collidesWith(CollisionShape other) {
        return CollisionDetector.detectCollision(this, other);
    }

    @Override
    public EntityBounds getAABB() {
        return new EntityBounds(position, radius);
    }

    public float getRadius() {
        return radius;
    }

    @Override
    public Point3f getSupport(Vector3f direction) {
        var normalizedDir = new Vector3f(direction);
        normalizedDir.normalize();

        var support = new Point3f(normalizedDir);
        support.scale(radius);
        support.add(position);

        return support;
    }

    @Override
    public RayIntersectionResult intersectRay(Ray3D ray) {
        var inside = RayClip.ball(ray, position, radius);
        if (inside == null) {
            return RayIntersectionResult.noIntersection();
        }
        // where the ray enters, or where it leaves if it starts inside
        var t = (float) (inside[0] >= 0 ? inside[0] : inside[1]);
        if (t < 0 || t > ray.maxDistance()) {
            return RayIntersectionResult.noIntersection();
        }

        var intersectionPoint = ray.pointAt(t);
        var normal = new Vector3f();
        normal.sub(intersectionPoint, position);
        normal.normalize();

        return RayIntersectionResult.intersection(t, intersectionPoint, normal);
    }

    @Override
    public void translate(Vector3f delta) {
        position.add(delta);
    }

    @Override
    public SphereShape copy() {
        return new SphereShape(this);
    }
}