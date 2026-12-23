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

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialNodeImpl;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.FrustumIntersection;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.PlaneIntersection;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.SpatialIndex.RayIntersection;
import com.hellblazer.luciferase.lucien.SpatialIndexCore;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.internal.ObjectPools;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The frustum/plane/ray cull feature object for a spatial index (RDR-008 P4).
 *
 * <p>Owns the bundled cull cluster — five frustum entries (inside, intersecting, visible, visible-ID, within-distance),
 * five plane entries (all+tolerance, all, negative side, positive side, within-distance), three ray entries (all,
 * first, within), the standard non-DSOC cull fallback {@link #frustumCullVisibleStandard}, and the cluster's twelve
 * private geometry helpers (frustum/plane/ray AABB + point/sphere intersection, entity-intersection calculators, the
 * two AABB-closest-point helpers, the ray-entity distance default, and the {@code getComponent} accessor used by ray-
 * AABB slab). Bundled rather than split per RDR-008 §Decision item 2 (shared traversal hooks, high internal cohesion).
 *
 * <p>The cluster's seven subclass-overridden hooks (frustum / plane / ray traversal + intersect, plus ray-node
 * intersection distance) and the two cached entity accessors and the spanning-policy flag arrive through
 * {@link CullGeometry}; the shared sorted-node map, the read-write lock, and the entity manager arrive through
 * {@link SpatialIndexCore}.
 *
 * <p>{@link FrustumCullProvider} is implemented directly: {@code DsocController} takes a {@code Culler} as its
 * frustum-cull-provider argument and calls {@link #frustumCullVisibleStandard} as the fallback when DSOC's Z-buffer
 * is inactive — preserving the P1-installed DSOC ↔ standard-cull seam.
 *
 * @param <Key>     the spatial key type
 * @param <ID>      the entity identifier type
 * @param <Content> the entity content type
 * @author hal.hildebrand
 */
public final class Culler<Key extends SpatialKey<Key>, ID extends EntityID, Content>
implements FrustumCullProvider<Key, ID, Content> {

    private final SpatialIndexCore<Key, ID, Content> core;
    private final CullGeometry<Key, ID, Content>     callback;

    public Culler(SpatialIndexCore<Key, ID, Content> core, CullGeometry<Key, ID, Content> callback) {
        this.core = core;
        this.callback = callback;
    }

    // ===== Frustum culling =====
    //
    // Note: the public derivatives frustumCullInside / frustumCullIntersecting / frustumCullWithinDistance live on
    // the façade and compose on top of frustumCullVisible(frustum, cameraPosition) so they inherit the DSOC routing
    // decision. The Culler never re-implements them here — doing so would offer a path that silently bypasses DSOC.

    /**
     * Simple ID-only frustum-visibility query (no DSOC integration, no distance sorting, point-containment only).
     * Verbatim preservation of the pre-extraction single-arg variant. Distinct from the camera-position-aware
     * {@link #frustumCullVisibleStandard}: this variant has no DSOC equivalent on the façade because the pre-
     * extraction {@code frustumCullVisible(Frustum3D)} was always non-DSOC.
     */
    public List<ID> frustumCullVisibleIds(Frustum3D frustum) {
        if (frustum == null) {
            throw new NullPointerException("Frustum cannot be null");
        }
        core.lock().readLock().lock();
        try {
            var visibleEntities = new ArrayList<ID>();
            var visitedEntities = new HashSet<ID>();
            java.util.function.Consumer<ID> test = entityId -> {
                if (visitedEntities.add(entityId)) {
                    var entityPos = callback.getCachedEntityPosition(entityId);
                    if (entityPos != null && frustum.containsPoint(entityPos)) {
                        visibleEntities.add(entityId);
                    }
                }
            };
            core.spatialIndex().forEach((nodeIndex, node) -> {
                if (node == null || node.isEmpty()) {
                    return;
                }
                if (!callback.doesFrustumIntersectNode(nodeIndex, frustum)) {
                    return;
                }
                node.getEntityIds().forEach(test);
            });
            core.entityManager().entitiesAwayFromNodes().forEach(test);
            return visibleEntities;
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** Standard (non-DSOC) frustum cull — the P1-introduced fallback. Verbatim preservation. */
    @Override
    public List<FrustumIntersection<ID, Content>> frustumCullVisibleStandard(Frustum3D frustum,
                                                                             Point3f cameraPosition) {
        if (frustum == null) {
            throw new NullPointerException("Frustum cannot be null");
        }
        core.lock().readLock().lock();
        try {
            var intersections = ObjectPools.<FrustumIntersection<ID, Content>>borrowArrayList();
            var visitedEntities = ObjectPools.<ID>borrowHashSet();
            try {
                java.util.function.Consumer<ID> test = entityId -> {
                    if (!visitedEntities.add(entityId)) {
                        return;
                    }
                    var content = core.entityManager().getEntityContent(entityId);
                    if (content == null) {
                        return;
                    }
                    var entityPos = callback.getCachedEntityPosition(entityId);
                    var bounds = callback.getCachedEntityBounds(entityId);
                    var intersection = calculateFrustumEntityIntersection(frustum, cameraPosition, entityId, content,
                                                                          entityPos, bounds);
                    if (intersection != null && intersection.isVisible()) {
                        intersections.add(intersection);
                    }
                };
                callback.getFrustumTraversalOrder(frustum, cameraPosition).forEach(nodeIndex -> {
                    var node = core.spatialIndex().get(nodeIndex);
                    if (node == null || node.isEmpty()) {
                        return;
                    }
                    if (!frustumAdmitsNode(nodeIndex, node.getEntityIds(), frustum)) {
                        return;
                    }
                    node.getEntityIds().forEach(test);
                });
                // Entities a direct write moved are not in the nodes around their positions
                core.entityManager().entitiesAwayFromNodes().forEach(test);
                Collections.sort(intersections);
                return new ArrayList<>(intersections);
            } finally {
                ObjectPools.returnArrayList(intersections);
                ObjectPools.returnHashSet(visitedEntities);
            }
        } finally {
            core.lock().readLock().unlock();
        }
    }

    @Override
    public boolean frustumAdmitsNode(Key nodeIndex, java.util.Collection<ID> entityIds, Frustum3D frustum) {
        if (callback.doesFrustumIntersectNode(nodeIndex, frustum)) {
            return true;
        }
        // The cell is outside the frustum. An entity with a box may still reach in: it is filed under the cell of its
        // position, and its box is not limited to that cell. Test the union of the boxes (one conservative test; each
        // entity gets its exact test afterwards). An entity without a box is a point in the cell, which the cell test
        // has rejected, so an index that has never held a box has nothing to look at.
        if (!core.entityManager().mayHaveBoundedEntities()) {
            return false;
        }
        float loX = Float.MAX_VALUE, loY = Float.MAX_VALUE, loZ = Float.MAX_VALUE;
        float hiX = -Float.MAX_VALUE, hiY = -Float.MAX_VALUE, hiZ = -Float.MAX_VALUE;
        boolean any = false;
        for (var entityId : entityIds) {
            // The entity manager's own bounds, not the entity cache: a node that is rejected has entities the cull
            // never otherwise reads, and filling a bounded cache with them evicts the entities it does read.
            var bounds = core.entityManager().getEntityBounds(entityId);
            if (bounds == null) {
                continue;
            }
            any = true;
            loX = Math.min(loX, bounds.getMinX());
            loY = Math.min(loY, bounds.getMinY());
            loZ = Math.min(loZ, bounds.getMinZ());
            hiX = Math.max(hiX, bounds.getMaxX());
            hiY = Math.max(hiY, bounds.getMaxY());
            hiZ = Math.max(hiZ, bounds.getMaxZ());
        }
        return any && frustum.intersectsBounds(loX, loY, loZ, hiX, hiY, hiZ);
    }

    @Override
    public FrustumIntersection<ID, Content> frustumIntersectionOf(Frustum3D frustum, Point3f cameraPosition,
                                                                  ID entityId, Content content, Point3f position,
                                                                  EntityBounds bounds) {
        return calculateFrustumEntityIntersection(frustum, cameraPosition, entityId, content, position, bounds);
    }

    // ===== Plane intersection =====

    /** Find all entities intersecting the plane within {@code tolerance} of it. */
    public List<PlaneIntersection<ID, Content>> planeIntersectAll(Plane3D plane, float tolerance) {
        core.lock().readLock().lock();
        try {
            var intersections = new ArrayList<PlaneIntersection<ID, Content>>();
            forEachPlaneCandidate(plane, tolerance, intersections::add);
            Collections.sort(intersections);
            return intersections;
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /**
     * Find all entities exactly intersecting the plane (tolerance 0): the points on it and the boxes it crosses or
     * touches.
     */
    public List<PlaneIntersection<ID, Content>> planeIntersectAll(Plane3D plane) {
        return planeIntersectAll(plane, 0.0f);
    }

    /** Find all entities on the negative side of the plane (opposite to normal). */
    public List<PlaneIntersection<ID, Content>> planeIntersectNegativeSide(Plane3D plane) {
        return planeIntersectAll(plane, Float.MAX_VALUE).stream()
                                                        .filter(PlaneIntersection::isOnNegativeSide)
                                                        .collect(Collectors.toList());
    }

    /** Find all entities on the positive side of the plane (in direction of normal). */
    public List<PlaneIntersection<ID, Content>> planeIntersectPositiveSide(Plane3D plane) {
        return planeIntersectAll(plane, Float.MAX_VALUE).stream()
                                                        .filter(PlaneIntersection::isOnPositiveSide)
                                                        .collect(Collectors.toList());
    }

    /** Find all entities within {@code maxDistance} of the plane (on either side). */
    public List<PlaneIntersection<ID, Content>> planeIntersectWithinDistance(Plane3D plane, float maxDistance) {
        return planeIntersectAll(plane, maxDistance).stream()
                                                    .filter(i -> Math.abs(i.distanceFromPlane()) <= maxDistance
                                                    || maxDistance >= 0 && i.actuallyIntersects())
                                                    .collect(Collectors.toList());
    }

    // ===== Ray intersection =====

    /** Find all entities the ray intersects, sorted by ray-distance. */
    public List<RayIntersection<ID, Content>> rayIntersectAll(Ray3D ray) {
        core.lock().readLock().lock();
        try {
            var intersections = new ArrayList<RayIntersection<ID, Content>>();
            var visitedEntities = new HashSet<ID>();
            java.util.function.Consumer<ID> test = entityId -> {
                if (!visitedEntities.add(entityId)) {
                    return;
                }
                var entityPos = callback.getCachedEntityPosition(entityId);
                if (entityPos == null) {
                    return;
                }
                var distance = getRayEntityDistance(ray, entityId, entityPos);
                if (distance >= 0 && ray.isWithinDistance(distance)) {
                    var content = core.entityManager().getEntityContent(entityId);
                    var bounds = callback.getCachedEntityBounds(entityId);
                    var intersectionPoint = ray.pointAt(distance);
                    var normal = normalAt(ray, intersectionPoint);
                    intersections.add(
                    new RayIntersection<>(entityId, content, distance, intersectionPoint, normal, bounds));
                }
            };
            forEachRayCandidate(ray, test);
            Collections.sort(intersections);
            return intersections;
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** Find the closest entity the ray hits (with early termination). */
    public Optional<RayIntersection<ID, Content>> rayIntersectFirst(Ray3D ray) {
        core.lock().readLock().lock();
        try {
            var visitedEntities = new HashSet<ID>();
            RayIntersection<ID, Content> closest = null;
            var closestDistance = Float.MAX_VALUE;
            for (var reached : nodesNear(ray)) {
                if (reached.distance() > closestDistance) {
                    break;
                }
                for (ID entityId : reached.node().getEntityIds()) {
                    closest = nearer(ray, entityId, visitedEntities, closest);
                    closestDistance = closest == null ? Float.MAX_VALUE : closest.distance();
                }
            }
            // Entities the nodes near the ray do not tell of
            for (ID entityId : core.entityManager().entitiesAwayFromNodes()) {
                closest = nearer(ray, entityId, visitedEntities, closest);
            }
            return Optional.ofNullable(closest);
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** The nearer of {@code closest} and the hit of the ray on the entity's position, if it has not been tried yet. */
    private RayIntersection<ID, Content> nearer(Ray3D ray, ID entityId, Set<ID> visitedEntities,
                                                RayIntersection<ID, Content> closest) {
        if (!visitedEntities.add(entityId)) {
            return closest;
        }
        var entityPos = callback.getCachedEntityPosition(entityId);
        if (entityPos == null) {
            return closest;
        }
        var distance = getRayEntityDistance(ray, entityId, entityPos);
        if (distance < 0 || distance >= (closest == null ? Float.MAX_VALUE : closest.distance())
        || !ray.isWithinDistance(distance)) {
            return closest;
        }
        var content = core.entityManager().getEntityContent(entityId);
        var bounds = callback.getCachedEntityBounds(entityId);
        var intersectionPoint = ray.pointAt(distance);
        var normal = normalAt(ray, intersectionPoint);
        return new RayIntersection<>(entityId, content, distance, intersectionPoint, normal, bounds);
    }

    /** Find all entities the ray intersects within {@code maxDistance}, sorted by ray-distance. */
    public List<RayIntersection<ID, Content>> rayIntersectWithin(Ray3D ray, float maxDistance) {
        if (maxDistance <= 0) {
            return Collections.emptyList();
        }
        var boundedRay = ray.withMaxDistance(Math.min(ray.maxDistance(), maxDistance));
        core.lock().readLock().lock();
        try {
            var intersections = new ArrayList<RayIntersection<ID, Content>>();
            var visitedEntities = new HashSet<ID>();
            java.util.function.Consumer<ID> test = entityId -> {
                if (!visitedEntities.add(entityId)) {
                    return;
                }
                var entityPos = callback.getCachedEntityPosition(entityId);
                if (entityPos == null) {
                    return;
                }
                float distance = getRayEntityDistance(boundedRay, entityId, entityPos);
                if (distance >= 0 && distance <= maxDistance) {
                    var content = core.entityManager().getEntityContent(entityId);
                    var bounds = callback.getCachedEntityBounds(entityId);
                    var intersectionPoint = boundedRay.pointAt(distance);
                    var normal = normalAt(boundedRay, intersectionPoint);
                    intersections.add(
                    new RayIntersection<>(entityId, content, distance, intersectionPoint, normal, bounds));
                }
            };
            forEachRayCandidate(boundedRay, test);
            Collections.sort(intersections);
            return intersections;
        } finally {
            core.lock().readLock().unlock();
        }
    }

    // ===== Frustum geometry helpers =====

    private FrustumIntersection<ID, Content> calculateFrustumEntityIntersection(Frustum3D frustum,
                                                                                Point3f cameraPosition, ID entityId,
                                                                                Content content, Point3f entityPos,
                                                                                EntityBounds bounds) {
        if (bounds != null) {
            return frustumAABBIntersection(frustum, cameraPosition, entityId, content, bounds);
        }
        return frustumPointIntersection(frustum, cameraPosition, entityId, content, entityPos);
    }

    private FrustumIntersection<ID, Content> frustumAABBIntersection(Frustum3D frustum, Point3f cameraPosition,
                                                                     ID entityId, Content content,
                                                                     EntityBounds bounds) {
        // The entity-bounds overloads: an entity's extent may cross zero (Luciferase-8znoq.71).
        var completelyInside = frustum.contains(bounds);
        var intersects = frustum.intersects(bounds);
        if (!intersects) {
            return null;
        }
        var visibilityType = completelyInside ? FrustumIntersection.VisibilityType.INSIDE
                                              : FrustumIntersection.VisibilityType.INTERSECTING;
        var entityCenter = bounds.getCenter();
        var distanceFromCamera = cameraPosition.distance(entityCenter);
        var closestPoint = findClosestPointOnAABBToCamera(cameraPosition, bounds);
        return new FrustumIntersection<>(entityId, content, distanceFromCamera, closestPoint, visibilityType, bounds);
    }

    private FrustumIntersection<ID, Content> frustumPointIntersection(Frustum3D frustum, Point3f cameraPosition,
                                                                      ID entityId, Content content, Point3f point) {
        if (!frustum.containsPoint(point)) {
            return null;
        }
        var distanceFromCamera = cameraPosition.distance(point);
        return new FrustumIntersection<>(entityId, content, distanceFromCamera, new Point3f(point),
                                         FrustumIntersection.VisibilityType.INSIDE, null);
    }

    private Point3f findClosestPointOnAABBToCamera(Point3f cameraPosition, EntityBounds bounds) {
        var x = Math.max(bounds.getMinX(), Math.min(cameraPosition.x, bounds.getMaxX()));
        var y = Math.max(bounds.getMinY(), Math.min(cameraPosition.y, bounds.getMaxY()));
        var z = Math.max(bounds.getMinZ(), Math.min(cameraPosition.z, bounds.getMaxZ()));
        return new Point3f(x, y, z);
    }

    // ===== Plane geometry helpers =====

    private PlaneIntersection<ID, Content> calculatePlaneEntityIntersection(Plane3D plane, ID entityId, Content content,
                                                                            Point3f entityPos, EntityBounds bounds,
                                                                            float tolerance) {
        if (bounds != null) {
            return planeAABBIntersection(plane, entityId, content, bounds, tolerance);
        }
        return planePointIntersection(plane, entityId, content, entityPos, tolerance);
    }

    private PlaneIntersection<ID, Content> planeAABBIntersection(Plane3D plane, ID entityId, Content content,
                                                                 EntityBounds bounds, float tolerance) {
        var minX = bounds.getMinX();
        var minY = bounds.getMinY();
        var minZ = bounds.getMinZ();
        var maxX = bounds.getMaxX();
        var maxY = bounds.getMaxY();
        var maxZ = bounds.getMaxZ();
        var corners = new Point3f[] { new Point3f(minX, minY, minZ), new Point3f(maxX, minY, minZ),
                                      new Point3f(minX, maxY, minZ), new Point3f(maxX, maxY, minZ),
                                      new Point3f(minX, minY, maxZ), new Point3f(maxX, minY, maxZ),
                                      new Point3f(minX, maxY, maxZ), new Point3f(maxX, maxY, maxZ) };
        var minDistance = Float.POSITIVE_INFINITY;
        var maxDistance = Float.NEGATIVE_INFINITY;
        var closestPoint = new Point3f();
        for (var corner : corners) {
            var distance = plane.distanceToPoint(corner);
            if (distance < minDistance) {
                minDistance = distance;
                closestPoint.set(corner);
            }
            if (distance > maxDistance) {
                maxDistance = distance;
            }
        }
        PlaneIntersection.IntersectionType intersectionType;
        float resultDistance;
        if (Math.abs(minDistance) <= tolerance && Math.abs(maxDistance) <= tolerance) {
            intersectionType = PlaneIntersection.IntersectionType.ON_PLANE;
            resultDistance = (minDistance + maxDistance) / 2.0f;
        } else if (minDistance * maxDistance <= 0) {
            intersectionType = PlaneIntersection.IntersectionType.INTERSECTING;
            resultDistance = Math.abs(minDistance) < Math.abs(maxDistance) ? minDistance : maxDistance;
        } else if (minDistance > 0) {
            intersectionType = PlaneIntersection.IntersectionType.POSITIVE_SIDE;
            resultDistance = minDistance;
        } else {
            intersectionType = PlaneIntersection.IntersectionType.NEGATIVE_SIDE;
            resultDistance = maxDistance;
        }
        // A box the plane crosses is at no distance from it, however far its nearest corner, which resultDistance tells of
        if (intersectionType != PlaneIntersection.IntersectionType.INTERSECTING
        && Math.abs(resultDistance) > tolerance) {
            return null;
        }
        if (intersectionType == PlaneIntersection.IntersectionType.INTERSECTING) {
            closestPoint = findClosestPointOnAABBToPlane(plane, bounds);
        }
        return new PlaneIntersection<>(entityId, content, resultDistance, closestPoint, intersectionType, bounds);
    }

    private PlaneIntersection<ID, Content> planePointIntersection(Plane3D plane, ID entityId, Content content,
                                                                  Point3f point, float tolerance) {
        var distance = plane.distanceToPoint(point);
        if (Math.abs(distance) > Math.max(tolerance, ON_PLANE)) {
            return null;
        }
        PlaneIntersection.IntersectionType intersectionType;
        if (Math.abs(distance) <= ON_PLANE) {
            intersectionType = PlaneIntersection.IntersectionType.ON_PLANE;
        } else if (distance > 0) {
            intersectionType = PlaneIntersection.IntersectionType.POSITIVE_SIDE;
        } else {
            intersectionType = PlaneIntersection.IntersectionType.NEGATIVE_SIDE;
        }
        return new PlaneIntersection<>(entityId, content, distance, new Point3f(point), intersectionType, null);
    }

    private Point3f findClosestPointOnAABBToPlane(Plane3D plane, EntityBounds bounds) {
        var normal = plane.getNormal();
        var x = (normal.x >= 0) ? bounds.getMinX() : bounds.getMaxX();
        var y = (normal.y >= 0) ? bounds.getMinY() : bounds.getMaxY();
        var z = (normal.z >= 0) ? bounds.getMinZ() : bounds.getMaxZ();
        return new Point3f(x, y, z);
    }

    // ===== Ray geometry helpers =====

    /** The distance a point may be from a plane it is on. */
    private static final float ON_PLANE = 1e-6f;

    /** The distance a point may be from a ray that hits it. */
    private static final float POINT_RADIUS = 0.1f;

    private record NodeReach<N>(N node, float distance) {
    }

    /**
     * Offer every entity the ray may hit, some of them more than once: those of the nodes near the ray, and those a
     * direct write moved, which no node tells of.
     */
    private void forEachRayCandidate(Ray3D ray, java.util.function.Consumer<ID> test) {
        for (var reached : nodesNear(ray)) {
            reached.node().getEntityIds().forEach(test);
        }
        core.entityManager().entitiesAwayFromNodes().forEach(test);
    }

    /**
     * The occupied nodes that may hold an entity the ray hits, nearest first: those of the index's ray traversal, and
     * those its cell test rejects that the ray comes near all the same ({@link #entryDistance}). The distance of a node
     * is one no entity of it is hit before.
     */
    private List<NodeReach<SpatialNodeImpl<ID>>> nodesNear(Ray3D ray) {
        var bounded = core.entityManager().mayHaveBoundedEntities();
        var near = new ArrayList<NodeReach<SpatialNodeImpl<ID>>>();
        var traversed = new HashSet<Key>();
        callback.getRayTraversalOrder(ray).forEach(key -> {
            var node = core.spatialIndex().get(key);
            if (node != null && !node.isEmpty() && traversed.add(key)) {
                var distance = entryDistance(ray, key, node, bounded);
                near.add(new NodeReach<>(node, distance >= 0 ? distance
                                                             : callback.getRayNodeIntersectionDistance(key, ray)));
            }
        });
        for (var entry : core.spatialIndex().entrySet()) {
            var node = entry.getValue();
            if (node == null || node.isEmpty() || traversed.contains(entry.getKey())) {
                continue;
            }
            var distance = entryDistance(ray, entry.getKey(), node, bounded);
            if (distance >= 0 && ray.isWithinDistance(distance)) {
                near.add(new NodeReach<>(node, distance));
            }
        }
        near.sort(java.util.Comparator.comparingDouble(NodeReach::distance));
        return near;
    }

    /**
     * The distance at which the ray comes near the node, or -1 when it never does. It is near the node's cell grown by
     * the point radius, since a point is hit from that far outside its cell, and near the union of the bounds of the
     * node's entities, since a box is not limited to the cell it is filed in. An index that has never held a box skips
     * the union.
     */
    private float entryDistance(Ray3D ray, Key key, SpatialNodeImpl<ID> node, boolean bounded) {
        var cell = distanceNear(ray, node.cellBox(key, callback::getCellBox));
        if (!bounded) {
            return cell;
        }
        var union = node.boundsUnion(core.entityManager()::getEntityBounds);
        if (union == null) {
            return cell;
        }
        var box = distanceNear(ray, union.getMinX(), union.getMinY(), union.getMinZ(), union.getMaxX(), union.getMaxY(),
                               union.getMaxZ());
        if (cell < 0) {
            return box;
        }
        return box < 0 ? cell : Math.min(cell, box);
    }

    /**
     * Report each entity a plane query answers with, once. The candidates are the entities of the nodes of the index's
     * plane traversal that the plane comes near ({@link #comesNear}), and those a direct write moved, which no node
     * tells of.
     */
    private void forEachPlaneCandidate(Plane3D plane, float tolerance,
                                       java.util.function.Consumer<PlaneIntersection<ID, Content>> report) {
        var entities = core.entityManager();
        // Entities a direct write moved are not in the nodes around their positions: they are tested one by one
        var away = entities.entitiesAwayFromNodes();
        var visited = new HashSet<ID>();
        java.util.function.Consumer<ID> test = entityId -> {
            var content = entities.getEntityContent(entityId);
            if (content == null || !visited.add(entityId)) {
                return;
            }
            var intersection = calculatePlaneEntityIntersection(plane, entityId, content,
                                                                callback.getCachedEntityPosition(entityId),
                                                                entities.getEntityBounds(entityId), tolerance);
            if (intersection != null) {
                report.accept(intersection);
            }
        };
        var bounded = entities.mayHaveBoundedEntities();
        var reach = Math.max(tolerance, ON_PLANE);
        callback.getPlaneTraversalOrder(plane).forEach(key -> {
            var node = core.spatialIndex().get(key);
            if (node != null && !node.isEmpty() && comesNear(plane, key, node, reach, bounded)) {
                for (ID entityId : node.getEntityIds()) {
                    if (!away.contains(entityId)) {
                        test.accept(entityId);
                    }
                }
            }
        });
        away.forEach(test);
    }

    /**
     * Whether the node may hold an entity within {@code reach} of the plane: the index's cell test, or the cell's box
     * grown by {@code reach}, or the union of the bounds of the node's entities, since a box is not limited to the cell
     * it is filed in. An index that has never held a box skips the union.
     */
    private boolean comesNear(Plane3D plane, Key key, SpatialNodeImpl<ID> node, float reach, boolean bounded) {
        if (callback.doesPlaneIntersectNode(key, plane)
        || comesWithin(plane, node.cellBox(key, callback::getCellBox), reach)) {
            return true;
        }
        if (!bounded) {
            return false;
        }
        var union = node.boundsUnion(core.entityManager()::getEntityBounds);
        return union != null && comesWithin(plane, union.getMinX(), union.getMinY(), union.getMinZ(), union.getMaxX(),
                                            union.getMaxY(), union.getMaxZ(), reach);
    }

    /** Whether some point of the cell's box is within {@code tolerance} of the plane. A node with no box is. */
    private static boolean comesWithin(Plane3D plane, Spatial cell, float tolerance) {
        return switch (cell) {
            case Spatial.Cube cube -> comesWithin(plane, cube.originX(), cube.originY(), cube.originZ(),
                                                  cube.originX() + cube.extent(), cube.originY() + cube.extent(),
                                                  cube.originZ() + cube.extent(), tolerance);
            case Spatial.aabb box -> comesWithin(plane, box.originX(), box.originY(), box.originZ(), box.extentX(),
                                                 box.extentY(), box.extentZ(), tolerance);
            case null, default -> true;
        };
    }

    private static boolean comesWithin(Plane3D plane, double minX, double minY, double minZ, double maxX, double maxY,
                                       double maxZ, float tolerance) {
        var centre = plane.a() * (minX + maxX) / 2 + plane.b() * (minY + maxY) / 2 + plane.c() * (minZ + maxZ) / 2
        + plane.d();
        var radius = (Math.abs(plane.a()) * (maxX - minX) + Math.abs(plane.b()) * (maxY - minY)
        + Math.abs(plane.c()) * (maxZ - minZ)) / 2;
        // the distance of a position is computed in float
        var slack = 8 * Math.ulp((float) (Math.abs(plane.a() * maxX) + Math.abs(plane.b() * maxY)
        + Math.abs(plane.c() * maxZ) + Math.abs(plane.d())));
        return Math.abs(centre) <= radius + tolerance + slack;
    }

    /**
     * The distance at which the ray comes into the cell's box grown by the point radius, 0 when it starts there, or -1
     * when it never does. A node with no box is at distance 0.
     */
    private static float distanceNear(Ray3D ray, Spatial cell) {
        return switch (cell) {
            case Spatial.Cube cube -> distanceNear(ray, cube.originX(), cube.originY(), cube.originZ(),
                                                   cube.originX() + cube.extent(), cube.originY() + cube.extent(),
                                                   cube.originZ() + cube.extent());
            case Spatial.aabb box -> distanceNear(ray, box.originX(), box.originY(), box.originZ(), box.extentX(),
                                                  box.extentY(), box.extentZ());
            case null, default -> 0;
        };
    }

    private static float distanceNear(Ray3D ray, float minX, float minY, float minZ, float maxX, float maxY,
                                      float maxZ) {
        double[] origin = { ray.origin().x, ray.origin().y, ray.origin().z };
        double[] direction = { ray.direction().x, ray.direction().y, ray.direction().z };
        double[] low = { minX, minY, minZ };
        double[] high = { maxX, maxY, maxZ };
        double enter = 0;
        double leave = Double.POSITIVE_INFINITY;
        for (int i = 0; i < 3; i++) {
            // the point test is float arithmetic, so allow it a few ulps of the coordinates
            var reach = POINT_RADIUS + 4 * Math.ulp((float) high[i]);
            var from = low[i] - reach - origin[i];
            var to = high[i] + reach - origin[i];
            if (direction[i] == 0) {
                if (from > 0 || to < 0) {
                    return -1;
                }
                continue;
            }
            var t1 = from / direction[i];
            var t2 = to / direction[i];
            enter = Math.max(enter, Math.min(t1, t2));
            leave = Math.min(leave, Math.max(t1, t2));
        }
        return enter <= leave ? (float) enter : -1;
    }

    /** Back towards the ray's origin, or against its direction for a hit at the origin. */
    private static Vector3f normalAt(Ray3D ray, Point3f hit) {
        var normal = new Vector3f();
        normal.sub(ray.origin(), hit);
        if (normal.lengthSquared() == 0) {
            normal.negate(ray.direction());
        }
        normal.normalize();
        return normal;
    }

    private float getRayEntityDistance(Ray3D ray, ID entityId, Point3f entityPos) {
        EntityBounds bounds = core.entityManager().getEntityBounds(entityId);
        if (bounds != null) {
            return rayAABBIntersection(ray, bounds);
        }
        return raySphereIntersection(ray, entityPos, POINT_RADIUS);
    }

    private float rayAABBIntersection(Ray3D ray, EntityBounds bounds) {
        var tmin = 0.0f;
        var tmax = ray.maxDistance();
        for (int i = 0; i < 3; i++) {
            var origin = getComponent(ray.origin(), i);
            var direction = getComponent(ray.direction(), i);
            var min = getComponent(bounds, i, true);
            var max = getComponent(bounds, i, false);
            if (Math.abs(direction) < 1e-6f) {
                if (origin < min || origin > max) {
                    return -1;
                }
            } else {
                var t1 = (min - origin) / direction;
                var t2 = (max - origin) / direction;
                if (t1 > t2) {
                    var temp = t1;
                    t1 = t2;
                    t2 = temp;
                }
                tmin = Math.max(tmin, t1);
                tmax = Math.min(tmax, t2);
                if (tmin > tmax) {
                    return -1;
                }
            }
        }
        return tmin;
    }

    private float raySphereIntersection(Ray3D ray, Point3f center, float radius) {
        var distFromOrigin = ray.origin().distance(center);
        if (distFromOrigin <= radius) {
            return 0.0f;
        }
        var toCenter = new Vector3f();
        toCenter.sub(center, ray.origin());
        var t = toCenter.dot(ray.direction());
        if (t < 0) {
            return -1;
        }
        var closestPoint = new Point3f(ray.origin().x + t * ray.direction().x,
                                       ray.origin().y + t * ray.direction().y,
                                       ray.origin().z + t * ray.direction().z);
        var distToCenter = closestPoint.distance(center);
        if (distToCenter > radius) {
            return -1;
        }
        var halfChordLength = (float) Math.sqrt(radius * radius - distToCenter * distToCenter);
        var t1 = t - halfChordLength;
        var t2 = t + halfChordLength;
        if (t1 >= 0 && t1 <= ray.maxDistance()) {
            return t1;
        }
        if (t2 >= 0 && t2 <= ray.maxDistance()) {
            return t2;
        }
        return -1;
    }

    private float getComponent(Point3f point, int axis) {
        return switch (axis) {
            case 0 -> point.x;
            case 1 -> point.y;
            case 2 -> point.z;
            default -> throw new IllegalArgumentException("Invalid axis: " + axis);
        };
    }

    private float getComponent(Vector3f vector, int axis) {
        return switch (axis) {
            case 0 -> vector.x;
            case 1 -> vector.y;
            case 2 -> vector.z;
            default -> throw new IllegalArgumentException("Invalid axis: " + axis);
        };
    }

    private float getComponent(EntityBounds bounds, int axis, boolean min) {
        return switch (axis) {
            case 0 -> min ? bounds.getMinX() : bounds.getMaxX();
            case 1 -> min ? bounds.getMinY() : bounds.getMaxY();
            case 2 -> min ? bounds.getMinZ() : bounds.getMaxZ();
            default -> throw new IllegalArgumentException("Invalid axis: " + axis);
        };
    }
}
