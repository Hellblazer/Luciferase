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
 * Abstract base class for collision shapes used in narrow-phase collision detection.
 *
 * @author hal.hildebrand
 */
public abstract sealed class CollisionShape 
    permits SphereShape, BoxShape, OrientedBoxShape, CapsuleShape, MeshShape, ConvexHullShape, HeightmapShape {

    protected final Point3f position;

    protected CollisionShape(Point3f position) {
        this.position = new Point3f(position);
    }

    /**
     * Test collision with another shape using pattern matching
     */
    public abstract CollisionResult collidesWith(CollisionShape other);

    /**
     * Get the axis-aligned bounding box for this shape
     */
    public abstract EntityBounds getAABB();

    /**
     * Get the position of this shape
     */
    public Point3f getPosition() {
        return new Point3f(position);
    }

    /**
     * Get the support point in a given direction (for GJK algorithm)
     */
    public abstract Point3f getSupport(Vector3f direction);

    /**
     * Test ray intersection with this shape
     */
    public abstract RayIntersectionResult intersectRay(Ray3D ray);

    /**
     * Translate this shape by the given delta
     *
     * @param delta the translation vector
     */
    public abstract void translate(Vector3f delta);

    /**
     * Not API. Saves what {@link #translate} writes, so that it can be put back exactly: translating back by the negated
     * delta does not give every float its old value. A forest move uses it to leave the caller's shape as it was when the
     * move fails. A subclass whose {@code translate} writes more than {@link #position} overrides this.
     *
     * @return puts this shape back where it is now
     */
    public Runnable savePlacement() {
        var at = new Point3f(position);
        return () -> position.set(at);
    }

    /**
     * Return an independent deep copy of this shape (Luciferase-v2na8). The copy shares no mutable state with this
     * instance, so {@link #translate} (and other mutators) on the copy must not be observable through the original.
     * Used by continuous collision detection to test shapes at interpolated positions without corrupting the live
     * geometry owned by the simulation.
     *
     * @return an independent copy positioned identically to this shape
     */
    public abstract CollisionShape copy();

    /**
     * Result of a collision test between two shapes
     */
    public static class CollisionResult {
        public final boolean  collides;
        public final Point3f  contactPoint;
        /**
         * Unit length, along the line that separates the shapes. Which way it points depends on the pair: box, oriented
         * box, oriented box and capsule against one another, box, oriented box and hull against one another, and a box
         * or an oriented box against a mesh, give it from shape1 (A) toward shape2 (B); a sphere with anything, a
         * capsule against a hull or a mesh, a mesh against a hull or a mesh, and anything against a heightmap give it
         * from B toward A. {@link #normalFromFirst} gives it from A toward B for all of those.
         */
        public final Vector3f contactNormal;
        public final float    penetrationDepth;
        /**
         * Contact manifold (Luciferase-nm9dj): the set of contact points for this collision. Face-face / face-edge
         * contacts produce a polygon of 2-4 points; a capsule resting along a length of itself on a box, a hull, a mesh,
         * a heightmap or another capsule produces the two ends of that length; point contacts (sphere, edge-edge) produce a single point. Never
         * null — empty for no-collision, otherwise at least the {@link #contactPoint}. Resolvers needing correct
         * angular-impulse arms should distribute the impulse across these points rather than the single representative.
         */
        public final java.util.List<Point3f> contactManifold;

        public CollisionResult(boolean collides, Point3f contactPoint, Vector3f contactNormal, float penetrationDepth) {
            this(collides, contactPoint, contactNormal, penetrationDepth,
                 contactPoint != null ? java.util.List.of(new Point3f(contactPoint)) : java.util.List.of());
        }

        /** Whether the pair that made this gives the normal from the second shape toward the first. */
        private final boolean normalTowardFirst;

        public CollisionResult(boolean collides, Point3f contactPoint, Vector3f contactNormal, float penetrationDepth,
                               java.util.List<Point3f> contactManifold) {
            this(collides, contactPoint, contactNormal, penetrationDepth, contactManifold, false);
        }

        private CollisionResult(boolean collides, Point3f contactPoint, Vector3f contactNormal, float penetrationDepth,
                                java.util.List<Point3f> contactManifold, boolean normalTowardFirst) {
            this.normalTowardFirst = normalTowardFirst;
            this.collides = collides;
            this.contactPoint = contactPoint;
            this.contactNormal = contactNormal;
            this.penetrationDepth = penetrationDepth;
            this.contactManifold = contactManifold != null ? java.util.List.copyOf(contactManifold) : java.util.List.of();
        }

        public static CollisionResult collision(Point3f contactPoint, Vector3f contactNormal, float penetrationDepth) {
            return new CollisionResult(true, contactPoint, contactNormal, penetrationDepth);
        }

        /** Collision with an explicit contact manifold (Luciferase-nm9dj); {@code contactPoint} is the representative. */
        public static CollisionResult collision(Point3f contactPoint, Vector3f contactNormal, float penetrationDepth,
                                                java.util.List<Point3f> contactManifold) {
            return new CollisionResult(true, contactPoint, contactNormal, penetrationDepth, contactManifold);
        }

        /** A collision whose normal is from the second shape toward the first. */
        static CollisionResult collisionTowardFirst(Point3f contactPoint, Vector3f contactNormal,
                                                    float penetrationDepth) {
            return new CollisionResult(true, contactPoint, contactNormal, penetrationDepth,
                                       java.util.List.of(new Point3f(contactPoint)), true);
        }

        /** The same, with a contact manifold; {@code contactPoint} is the representative. */
        static CollisionResult collisionTowardFirst(Point3f contactPoint, Vector3f contactNormal,
                                                    float penetrationDepth, java.util.List<Point3f> contactManifold) {
            return new CollisionResult(true, contactPoint, contactNormal, penetrationDepth, contactManifold, true);
        }

        /**
         * The contact normal turned, where the pair gives it the other way, to point from shape1 toward shape2: what
         * moves the two apart is shape1 against it and shape2 along it. A new vector; null if nothing collides.
         */
        public Vector3f normalFromFirst() {
            if (contactNormal == null) {
                return null;
            }
            var normal = new Vector3f(contactNormal);
            if (normalTowardFirst) {
                normal.negate();
            }
            return normal;
        }

        /** The same collision with the shapes named the other way round: the normal is turned. */
        CollisionResult swapped() {
            var turned = new Vector3f(contactNormal);
            turned.negate();
            return new CollisionResult(true, contactPoint, turned, penetrationDepth, contactManifold,
                                       normalTowardFirst);
        }

        public static CollisionResult noCollision() {
            return new CollisionResult(false, null, null, 0);
        }
    }

    /**
     * Result of a ray intersection test
     */
    public static class RayIntersectionResult {
        public final boolean  intersects;
        public final float    distance;
        public final Point3f  intersectionPoint;
        public final Vector3f normal;

        public RayIntersectionResult(boolean intersects, float distance, Point3f intersectionPoint, Vector3f normal) {
            this.intersects = intersects;
            this.distance = distance;
            this.intersectionPoint = intersectionPoint;
            this.normal = normal;
        }

        public static RayIntersectionResult intersection(float distance, Point3f intersectionPoint, Vector3f normal) {
            return new RayIntersectionResult(true, distance, intersectionPoint, normal);
        }

        public static RayIntersectionResult noIntersection() {
            return new RayIntersectionResult(false, Float.MAX_VALUE, null, null);
        }
    }
    
    /**
     * Helper method to check if two bounds intersect
     */
    protected static boolean boundsIntersect(EntityBounds b1, EntityBounds b2) {
        return !(b1.getMaxX() < b2.getMinX() || b1.getMinX() > b2.getMaxX() ||
                b1.getMaxY() < b2.getMinY() || b1.getMinY() > b2.getMaxY() ||
                b1.getMaxZ() < b2.getMinZ() || b1.getMinZ() > b2.getMaxZ());
    }
}