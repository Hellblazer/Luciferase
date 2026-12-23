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
package com.hellblazer.luciferase.lucien.cull;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.SpatialNodeImpl;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;

import javax.vecmath.Point3f;
import java.util.stream.Stream;

/**
 * Façade operations the frustum/plane/ray {@link Culler} consumes (RDR-008 P4).
 *
 * <p>Following the P3 per-cluster sub-interface refinement (RDR-008 §Decision item 1 P3 refinement), each feature
 * object depends only on the narrow surface it actually uses — for the bundled cull cluster that surface is the seven
 * subclass-overridden traversal/intersect/distance hooks (each cluster's three) plus the two cached entity accessors
 * and the spanning-policy flag. The façade implements this through a private inner class so the underlying methods
 * keep their original visibility.
 *
 * @param <Key>     the spatial key type
 * @param <ID>      the entity identifier type
 * @param <Content> the entity content type
 * @author hal.hildebrand
 */
public interface CullGeometry<Key extends SpatialKey<Key>, ID extends EntityID, Content>
extends com.hellblazer.luciferase.lucien.SpatialIndexGeometry<ID>,
        com.hellblazer.luciferase.lucien.CachedEntityBoundsGeometry<ID> {

    // ===== Frustum subclass hooks =====

    /** Spatial keys of nodes potentially intersecting the frustum, in front-to-back traversal order. */
    Stream<Key> getFrustumTraversalOrder(Frustum3D frustum, Point3f cameraPosition);

    /**
     * The occupied nodes of that order the frustum can reach: those
     * {@link FrustumCullProvider#frustumAdmitsNode} accepts.
     */
    Stream<SpatialNodeImpl<ID>> getFrustumAdmittedNodes(Frustum3D frustum, Point3f cameraPosition);

    /** Whether the frustum intersects the node at the given key (subclass-specific geometry test). */
    boolean doesFrustumIntersectNode(Key nodeIndex, Frustum3D frustum);

    /**
     * A box that holds the node's cell, a {@link com.hellblazer.luciferase.lucien.Spatial.Cube} or
     * {@link com.hellblazer.luciferase.lucien.Spatial.aabb}, or {@code null} when the node's entities may be anywhere.
     * Plane queries choose their nodes by it.
     */
    com.hellblazer.luciferase.lucien.Spatial getCellBox(Key nodeIndex);

    // ===== Plane subclass hooks =====

    /** Spatial keys of nodes potentially intersecting the plane, in traversal order. */
    Stream<Key> getPlaneTraversalOrder(Plane3D plane);

    /** Whether the plane intersects the node at the given key (subclass-specific geometry test). */
    boolean doesPlaneIntersectNode(Key nodeIndex, Plane3D plane);

    // ===== Ray subclass hooks =====

    /** The distance a point may be from a ray that hits it. */
    float POINT_HIT_RADIUS = 0.1f;

    /**
     * The occupied nodes that may hold an entity the ray hits, nearest first, each once: those whose cell grown by
     * {@link #POINT_HIT_RADIUS}, or the union of whose entities' bounds, the ray meets.
     */
    Stream<Key> getRayTraversalOrder(Ray3D ray);

    /** The distance before which the ray hits no entity of the node, or {@code Float.MAX_VALUE} if it hits none. */
    float getRayReachDistance(Key nodeIndex, Ray3D ray);

    /**
     * The distance at which the ray enters the box grown by {@link #POINT_HIT_RADIUS}, 0 when it starts inside, or
     * {@code Float.MAX_VALUE} when it never does. A point is hit from that far outside its cell.
     */
    static float rayEntry(Ray3D ray, float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        return rayEntry(ray, minX, minY, minZ, maxX, maxY, maxZ, null);
    }

    /**
     * As {@link #rayEntry(Ray3D, float, float, float, float, float, float)}, of the part of the box in which the
     * offsets from its lower corner are ordered: for {@code order} {a, b, c}, offset a &ge; offset b &ge; offset c,
     * each grown by the radius as the box is. With the box a cube those are the six tetrahedra of its Kuhn
     * subdivision. A {@code null} order takes the whole box.
     */
    static float rayEntry(Ray3D ray, float minX, float minY, float minZ, float maxX, float maxY, float maxZ,
                          int[] order) {
        return rayEntry(ray, minX, minY, minZ, maxX, maxY, maxZ, order, 1);
    }

    /**
     * As {@link #rayEntry(Ray3D, float, float, float, float, float, float, int[])}, with the ordering planes moved
     * out by {@code orderSlacks} times their usual slack, which is 1.5 times the reach r of the box.
     *
     * <p>A bound over everything inside a tetrahedron A needs more than one slack, because the grown region of a
     * tetrahedron D inside A can poke out of the grown region of A at a sharp corner. Two slacks are enough, at any
     * depth. D lies in A, so D's box lies in A's and only A's two ordering planes can be crossed. For one of them,
     * a &ge; b in A's offsets, let f be offset a minus offset b measured from A's corner, and u the offsets from D's
     * corner, so that f = f(D's corner) + u_a - u_b, and f &ge; 0 on D. If D orders a before b, D's own two planes,
     * each moved out by its slack, give u_a - u_b &ge; -2 slacks, and D's corner, a vertex of D, has f &ge; 0. If D
     * orders b before a, D has a vertex one edge h from its corner along b and not along a, so f(D's corner) &ge; h, and
     * D's grown box gives u_a - u_b &ge; -(h + 2r). Either way f &ge; -2 slacks. D is compared with A directly, so
     * nothing adds up over the levels between them. A bound that takes three keeps one slack for rounding.
     *
     * @throws IllegalArgumentException if {@code orderSlacks} is less than 1
     */
    static float rayEntry(Ray3D ray, float minX, float minY, float minZ, float maxX, float maxY, float maxZ,
                          int[] order, int orderSlacks) {
        if (orderSlacks < 1) {
            throw new IllegalArgumentException("Order slacks must be at least 1, got: " + orderSlacks);
        }
        var origin = ray.origin();
        var direction = ray.direction();
        double enter = 0;
        double leave = Double.POSITIVE_INFINITY;
        // the point test is float arithmetic, so each side allows a few ulps of its coordinate
        double reach = POINT_HIT_RADIUS + 4 * Math.ulp(maxX);
        double from = minX - reach - origin.x;
        double to = maxX + reach - origin.x;
        if (direction.x == 0) {
            if (from > 0 || to < 0) {
                return Float.MAX_VALUE;
            }
        } else {
            var t1 = from / direction.x;
            var t2 = to / direction.x;
            enter = Math.max(enter, Math.min(t1, t2));
            leave = Math.min(leave, Math.max(t1, t2));
        }
        reach = POINT_HIT_RADIUS + 4 * Math.ulp(maxY);
        from = minY - reach - origin.y;
        to = maxY + reach - origin.y;
        if (direction.y == 0) {
            if (from > 0 || to < 0) {
                return Float.MAX_VALUE;
            }
        } else {
            var t1 = from / direction.y;
            var t2 = to / direction.y;
            enter = Math.max(enter, Math.min(t1, t2));
            leave = Math.min(leave, Math.max(t1, t2));
        }
        reach = POINT_HIT_RADIUS + 4 * Math.ulp(maxZ);
        from = minZ - reach - origin.z;
        to = maxZ + reach - origin.z;
        if (direction.z == 0) {
            if (from > 0 || to < 0) {
                return Float.MAX_VALUE;
            }
        } else {
            var t1 = from / direction.z;
            var t2 = to / direction.z;
            enter = Math.max(enter, Math.min(t1, t2));
            leave = Math.min(leave, Math.max(t1, t2));
        }
        if (order != null && enter <= leave) {
            double[] offset = { origin.x - (double) minX, origin.y - (double) minY, origin.z - (double) minZ };
            double[] step = { direction.x, direction.y, direction.z };
            // a point within the radius of the tetrahedron is within sqrt(2) radii of each ordering
            var slack = orderSlacks * 1.5 * (POINT_HIT_RADIUS + 4 * Math.ulp(Math.max(maxX, Math.max(maxY, maxZ))));
            for (int i = 0; i < 2; i++) {
                var value = offset[order[i]] - offset[order[i + 1]] + slack;
                var rate = step[order[i]] - step[order[i + 1]];
                if (rate == 0) {
                    if (value < 0) {
                        return Float.MAX_VALUE;
                    }
                } else if (rate > 0) {
                    enter = Math.max(enter, -value / rate);
                } else {
                    leave = Math.min(leave, -value / rate);
                }
            }
        }
        return enter <= leave ? (float) enter : Float.MAX_VALUE;
    }

    // ===== Cached accessors + spanning =====

    // getCachedEntityPosition is inherited from SpatialIndexGeometry (Luciferase-rk8hv).

    // getCachedEntityBounds is inherited from CachedEntityBoundsGeometry (Luciferase-rk8hv).

    /** Whether the spanning policy is enabled — drives the bounded-entity sweep in ray queries. */
    boolean isSpanningEnabled();
}
