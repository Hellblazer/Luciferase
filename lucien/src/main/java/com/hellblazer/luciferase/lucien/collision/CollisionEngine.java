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

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex.CollisionPair;
import com.hellblazer.luciferase.lucien.SpatialIndexCore;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.SpatialNodeImpl;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.internal.ObjectPools;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The collision-detection feature object for a spatial index (RDR-008 P5).
 *
 * <p>Owns the collision cluster — seven public entries
 * ({@link #checkCollision}, {@link #findAllCollisions}, {@link #findCollisions}, {@link #findCollisionsFineGrained},
 * {@link #findCollisionsInRegion}, {@link #getCollisionShape}, {@link #setCollisionShape}) and their private helpers.
 *
 * <p>Which pairs are tried is decided from the entities' boxes and positions, not from the cells they are filed in:
 * entities filed at different levels, or in cells far apart, collide when their boxes overlap. The range query
 * supplies the point entities near one entity or in a region; entities with bounds are looked at one by one, since
 * they are filed by position and their boxes may reach anywhere.
 *
 * <p>The façade-resident range query ({@link CollisionGeometry#spatialRangeQuery}) and the two cached entity accessors
 * ({@link CollisionGeometry#getCachedEntityPosition}, {@link CollisionGeometry#getCachedEntityBounds}) arrive
 * through the callback; the sorted node map, the read-write lock, the entity manager, and the
 * fine-grained locking strategy all arrive through {@link SpatialIndexCore}. RDR-008 P6 relocated the strategy
 * field into the core (discharging the P3 substantive-critic Significant#1), so the prior
 * {@code Supplier<FineGrainedLockingStrategy>} constructor argument is gone; {@code findCollisionsFineGrained}
 * reads the volatile reference at each call via {@link SpatialIndexCore#lockingStrategy()}.
 *
 * @param <Key>     the spatial key type
 * @param <ID>      the entity identifier type
 * @param <Content> the entity content type
 * @author hal.hildebrand
 */
public final class CollisionEngine<Key extends SpatialKey<Key>, ID extends EntityID, Content> {

    private final SpatialIndexCore<Key, ID, Content>  core;
    private final CollisionGeometry<Key, ID, Content> callback;

    // Narrow-phase invocation counter for the last findAllCollisions() pass (Luciferase-ig4yi). AtomicInteger
    // because findAllCollisions runs under a (shared) read lock, so concurrent passes would otherwise race on it.
    // Lets tests assert the sweep-and-prune broad-phase keeps distant bounded pairs out of the narrow phase.
    private final java.util.concurrent.atomic.AtomicInteger lastNarrowPhaseChecks =
        new java.util.concurrent.atomic.AtomicInteger();

    public CollisionEngine(SpatialIndexCore<Key, ID, Content> core, CollisionGeometry<Key, ID, Content> callback) {
        this.core = core;
        this.callback = callback;
    }

    // ===== Public API =====

    /** Check whether two entities collide (verbatim preservation of the pre-extraction behavior). */
    public Optional<CollisionPair<ID, Content>> checkCollision(ID entityId1, ID entityId2) {
        if (entityId1.equals(entityId2)) {
            return Optional.empty();
        }

        core.lock().readLock().lock();
        try {
            var bounds1 = callback.getCachedEntityBounds(entityId1);
            var bounds2 = callback.getCachedEntityBounds(entityId2);

            // Quick early rejection check
            if (bounds1 != null && bounds2 != null) {
                // Both have bounds - quick AABB check
                if (!boundsIntersect(bounds1, bounds2)) {
                    return Optional.empty();
                }
            } else if (bounds1 == null && bounds2 == null) {
                // Both are points - check distance
                var pos1 = callback.getCachedEntityPosition(entityId1);
                var pos2 = callback.getCachedEntityPosition(entityId2);

                if (pos1 == null || pos2 == null) {
                    return Optional.empty();
                }

                var threshold = 0.1f; // Small threshold for point entities
                if (pos1.distance(pos2) > threshold) {
                    return Optional.empty();
                }
            }
            // For mixed types (one bounded, one point), skip early rejection and go to detailed check

            // Perform detailed collision check
            return performDetailedCollisionCheck(entityId1, entityId2);
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /**
     * Find all collisions in the spatial index: every pair of entities that collide, once. The pairs are found from the
     * entities' boxes and positions, whatever cells and levels they are filed at.
     */
    public List<CollisionPair<ID, Content>> findAllCollisions() {
        core.lock().readLock().lock();
        try {
            lastNarrowPhaseChecks.set(0);
            var collisions = new ArrayList<CollisionPair<ID, Content>>();
            sweep(core.entityManager().getAllEntityIds(), collisions);

            // Sort by penetration depth (deepest first)
            Collections.sort(collisions);
            return collisions;
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** Find collisions involving a specific entity. */
    public List<CollisionPair<ID, Content>> findCollisions(ID entityId) {
        // Luciferase-fwfpm: read getEntityLocations INSIDE the read lock (mirroring findCollisionsFineGrained).
        // updateEntity clears then re-inserts the location set under the write lock; reading it before locking
        // could observe the transiently-empty set mid-move and short-circuit to emptyList() — a false-negative
        // collision result for an entity that is in fact colliding.
        core.lock().readLock().lock();
        try {
            var locations = core.entityManager().getEntityLocations(entityId);
            if (locations.isEmpty()) {
                return Collections.emptyList();
            }
            return collisionsOf(entityId);
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /**
     * Find collisions for a single entity using per-node fine-grained locking for the node traversal.
     * <p>Since Luciferase-kvdto this method takes the global read lock as an outer guard (like every other read
     * path), so it is serialized against writes exactly as {@link #findCollisions} is — it does NOT offer extra
     * concurrency with respect to global writes. The fine-grained per-node strategy only reduces contention among
     * the node accesses within the read-locked traversal; choose this over {@link #findCollisions} only for that
     * intra-traversal property, not for global write concurrency.
     */
    public List<CollisionPair<ID, Content>> findCollisionsFineGrained(ID entityId) {
        // Luciferase-kvdto: take the global read lock as an outer guard, like every other read path
        // (findAllCollisions, findCollisions, findCollisionsInRegion, kNN). The per-node fine-grained strategy is
        // independent of core.lock(); all write paths take core.lock().writeLock(), so without this guard a
        // fine-grained collision query could traverse mid-write and observe torn results. The lock is reentrant,
        // so the inner per-node reads are fine.
        core.lock().readLock().lock();
        try {
            var locations = core.entityManager().getEntityLocations(entityId);
            if (locations.isEmpty()) {
                return Collections.emptyList();
            }

            // Use fine-grained locking for each node access — re-read the volatile strategy reference at each call
            // so a concurrent configureFineGrainedLocking is observed (mirrors KnnSearcher's pattern).
            return core.lockingStrategy().executeRead(0L, () -> collisionsOf(entityId));
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** Find all collisions in the given region. */
    public List<CollisionPair<ID, Content>> findCollisionsInRegion(Spatial region) {
        core.lock().readLock().lock();
        try {
            var collisions = new ArrayList<CollisionPair<ID, Content>>();

            // Find all nodes intersecting the region. Uses the static VolumeBounds.from rather than the
            // façade's protected getVolumeBounds wrapper; the wrapper today is a pure pass-through to the
            // same static, but a future subclass that overrides getVolumeBounds to normalize/clamp the
            // bounds would diverge here. Audited as low-risk for P5 (no subclass overrides exist); revisit
            // if such an override is introduced. P5 code-review-expert Important#3.
            var bounds = VolumeBounds.from(region);
            if (bounds == null) {
                return collisions;
            }

            var candidates = candidates(bounds, region);
            candidates.removeIf(id -> !isEntityInRegion(id, region));
            sweep(candidates, collisions);

            Collections.sort(collisions);
            return collisions;
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** Get the entity's collision shape, or {@code null} if unset. */
    public CollisionShape getCollisionShape(ID entityId) {
        core.lock().readLock().lock();
        try {
            return core.entityManager().getEntityCollisionShape(entityId);
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** Set the entity's collision shape, invalidating the cached entity bounds. */
    public void setCollisionShape(ID entityId, CollisionShape shape) {
        core.lock().writeLock().lock();
        try {
            core.entityManager().setEntityCollisionShape(entityId, shape);
            // Invalidate cache as bounds may have changed (verbatim preservation of the pre-extraction
            // façade behavior)
            core.entityCache().remove(entityId);
        } finally {
            core.lock().writeLock().unlock();
        }
    }

    // ===== Collision check helpers (verbatim preservation) =====

    private boolean boundsIntersect(EntityBounds b1, EntityBounds b2) {
        return b1.getMaxX() >= b2.getMinX() && b1.getMinX() <= b2.getMaxX() && b1.getMaxY() >= b2.getMinY()
        && b1.getMinY() <= b2.getMaxY() && b1.getMaxZ() >= b2.getMinZ() && b1.getMinZ() <= b2.getMaxZ();
    }

    private boolean boundsIntersectVolume(EntityBounds bounds, Spatial volume) {
        return switch (volume) {
            case Spatial.Cube cube ->
            bounds.getMaxX() >= cube.originX() && bounds.getMinX() <= cube.originX() + cube.extent()
            && bounds.getMaxY() >= cube.originY() && bounds.getMinY() <= cube.originY() + cube.extent()
            && bounds.getMaxZ() >= cube.originZ() && bounds.getMinZ() <= cube.originZ() + cube.extent();

            case Spatial.Sphere sphere -> {
                // Find closest point on bounds to sphere center
                var closestX = Math.max(bounds.getMinX(), Math.min(sphere.centerX(), bounds.getMaxX()));
                var closestY = Math.max(bounds.getMinY(), Math.min(sphere.centerY(), bounds.getMaxY()));
                var closestZ = Math.max(bounds.getMinZ(), Math.min(sphere.centerZ(), bounds.getMaxZ()));

                var dx = closestX - sphere.centerX();
                var dy = closestY - sphere.centerY();
                var dz = closestZ - sphere.centerZ();
                yield (dx * dx + dy * dy + dz * dz) <= (sphere.radius() * sphere.radius());
            }

            case Spatial.aabb box ->
            bounds.getMaxX() >= box.originX() && bounds.getMinX() <= box.extentX()
            && bounds.getMaxY() >= box.originY() && bounds.getMinY() <= box.extentY()
            && bounds.getMaxZ() >= box.originZ() && bounds.getMinZ() <= box.extentZ();

            default -> true;
        };
    }

    private Vector3f calculateContactNormal(EntityBounds b1, EntityBounds b2) {
        // Find the axis with minimum penetration
        var penetrations = new float[6];
        penetrations[0] = b1.getMaxX() - b2.getMinX(); // +X
        penetrations[1] = b2.getMaxX() - b1.getMinX(); // -X
        penetrations[2] = b1.getMaxY() - b2.getMinY(); // +Y
        penetrations[3] = b2.getMaxY() - b1.getMinY(); // -Y
        penetrations[4] = b1.getMaxZ() - b2.getMinZ(); // +Z
        penetrations[5] = b2.getMaxZ() - b1.getMinZ(); // -Z

        var minAxis = 0;
        var minPenetration = penetrations[0];
        for (int i = 1; i < 6; i++) {
            if (penetrations[i] < minPenetration) {
                minPenetration = penetrations[i];
                minAxis = i;
            }
        }

        // Return normal based on minimum penetration axis
        return switch (minAxis) {
            case 0 -> new Vector3f(1, 0, 0);
            case 1 -> new Vector3f(-1, 0, 0);
            case 2 -> new Vector3f(0, 1, 0);
            case 3 -> new Vector3f(0, -1, 0);
            case 4 -> new Vector3f(0, 0, 1);
            case 5 -> new Vector3f(0, 0, -1);
            default -> new Vector3f(1, 0, 0);
        };
    }

    private Point3f calculateContactPoint(EntityBounds b1, EntityBounds b2) {
        // Use the center of the intersection volume
        var minX = Math.max(b1.getMinX(), b2.getMinX());
        var minY = Math.max(b1.getMinY(), b2.getMinY());
        var minZ = Math.max(b1.getMinZ(), b2.getMinZ());
        var maxX = Math.min(b1.getMaxX(), b2.getMaxX());
        var maxY = Math.min(b1.getMaxY(), b2.getMaxY());
        var maxZ = Math.min(b1.getMaxZ(), b2.getMaxZ());

        return new Point3f((minX + maxX) / 2, (minY + maxY) / 2, (minZ + maxZ) / 2);
    }

    private float calculatePenetrationDepth(EntityBounds b1, EntityBounds b2) {
        var xPenetration = Math.min(b1.getMaxX() - b2.getMinX(), b2.getMaxX() - b1.getMinX());
        var yPenetration = Math.min(b1.getMaxY() - b2.getMinY(), b2.getMaxY() - b1.getMinY());
        var zPenetration = Math.min(b1.getMaxZ() - b2.getMinZ(), b2.getMaxZ() - b1.getMinZ());

        return Math.min(Math.min(xPenetration, yPenetration), zPenetration);
    }

    private Vector3f calculatePointBoundsNormal(Point3f point, EntityBounds bounds) {
        var boundsCenter = new Point3f((bounds.getMinX() + bounds.getMaxX()) / 2,
                                       (bounds.getMinY() + bounds.getMaxY()) / 2,
                                       (bounds.getMinZ() + bounds.getMaxZ()) / 2);

        Vector3f contactNormal = new Vector3f();
        contactNormal.sub(point, boundsCenter);
        if (contactNormal.length() > 0) {
            contactNormal.normalize();
        } else {
            contactNormal.set(1, 0, 0); // Default normal
        }
        return contactNormal;
    }

    private float calculatePointBoundsPenetration(Point3f point, EntityBounds bounds, float threshold) {
        if (bounds.getMinX() == bounds.getMaxX() && bounds.getMinY() == bounds.getMaxY()
        && bounds.getMinZ() == bounds.getMaxZ()) {
            // Zero-size bounds - use distance
            Point3f boundsPoint = new Point3f(bounds.getMinX(), bounds.getMinY(), bounds.getMinZ());
            float distance = point.distance(boundsPoint);
            return (distance == 0) ? 0 : Math.max(0, threshold - distance);
        } else {
            // Regular bounds - distance from point to nearest surface
            return Math.min(Math.min(point.x - bounds.getMinX(), bounds.getMaxX() - point.x),
                            Math.min(Math.min(point.y - bounds.getMinY(), bounds.getMaxY() - point.y),
                                     Math.min(point.z - bounds.getMinZ(), bounds.getMaxZ() - point.z)));
        }
    }

    private Optional<CollisionPair<ID, Content>> checkAABBCollision(ID id1, Content content1, EntityBounds bounds1,
                                                                    ID id2, Content content2, EntityBounds bounds2) {
        if (boundsIntersect(bounds1, bounds2)) {
            var contactPoint = calculateContactPoint(bounds1, bounds2);
            var contactNormal = calculateContactNormal(bounds1, bounds2);
            var penetrationDepth = calculatePenetrationDepth(bounds1, bounds2);

            return Optional.of(
            CollisionPair.create(id1, content1, bounds1, id2, content2, bounds2, contactPoint, contactNormal,
                                 penetrationDepth));
        }
        return Optional.empty();
    }

    /** Narrow-phase invocations during the last {@link #findAllCollisions()} (Luciferase-ig4yi test seam). */
    int lastNarrowPhaseChecks() {
        return lastNarrowPhaseChecks.get();
    }

    private void checkAndAddCollision(ID id1, ID id2, List<CollisionPair<ID, Content>> collisions) {
        if (id1.equals(id2)) {
            return;
        }

        lastNarrowPhaseChecks.incrementAndGet();
        var collision = performDetailedCollisionCheck(id1, id2);
        collision.ifPresent(collisions::add);
    }

    private Optional<CollisionPair<ID, Content>> checkMixedCollision(ID id1, Content content1, EntityBounds bounds1,
                                                                     ID id2, Content content2, EntityBounds bounds2) {
        var bounds = bounds1 != null ? bounds1 : bounds2;
        var pointEntityId = bounds1 != null ? id2 : id1;
        var pointPos = core.entityManager().getEntityPosition(pointEntityId);

        if (pointPos == null) {
            return Optional.empty();
        }

        float threshold = 0.1f;
        if (isPointInBoundsWithThreshold(pointPos, bounds, threshold)) {
            var contactPoint = new Point3f(pointPos);
            var contactNormal = calculatePointBoundsNormal(pointPos, bounds);
            var penetrationDepth = calculatePointBoundsPenetration(pointPos, bounds, threshold);

            return Optional.of(
            CollisionPair.create(id1, content1, bounds1, id2, content2, bounds2, contactPoint, contactNormal,
                                 penetrationDepth));
        }
        return Optional.empty();
    }

    private Optional<CollisionPair<ID, Content>> checkPointCollision(ID id1, Content content1, EntityBounds bounds1,
                                                                     ID id2, Content content2, EntityBounds bounds2) {
        var pos1 = core.entityManager().getEntityPosition(id1);
        var pos2 = core.entityManager().getEntityPosition(id2);

        if (pos1 == null || pos2 == null) {
            return Optional.empty();
        }

        var distance = pos1.distance(pos2);
        var threshold = 0.1f;

        if (distance <= threshold) {
            var contactPoint = new Point3f();
            contactPoint.interpolate(pos1, pos2, 0.5f);

            Vector3f contactNormal = new Vector3f();
            contactNormal.sub(pos2, pos1);
            if (contactNormal.length() > 0) {
                contactNormal.normalize();
            } else {
                contactNormal.set(1, 0, 0); // Default normal for identical positions
            }

            // For identical positions, penetration depth is 0
            // Otherwise it's the overlap amount
            var penetrationDepth = (distance == 0) ? 0 : Math.max(0, threshold - distance);

            return Optional.of(
            CollisionPair.create(id1, content1, bounds1, id2, content2, bounds2, contactPoint, contactNormal,
                                 penetrationDepth));
        }
        return Optional.empty();
    }

    private Optional<CollisionPair<ID, Content>> checkShapeCollision(ID id1, Content content1, EntityBounds bounds1,
                                                                     CollisionShape shape1, ID id2, Content content2,
                                                                     EntityBounds bounds2, CollisionShape shape2) {
        var result = shape1.collidesWith(shape2);
        if (result.collides) {
            // Luciferase-zz8xp: carry the narrow-phase contact manifold through to the CollisionPair instead of
            // dropping it, so an angular resolver can distribute impulse across the contact area.
            return Optional.of(CollisionPair.create(id1, content1, bounds1, id2, content2, bounds2, result.contactPoint,
                                                    result.contactNormal, result.penetrationDepth,
                                                    result.contactManifold));
        }
        return Optional.empty();
    }

    // ===== Candidates =====

    /** The distance within which two points collide, and by which a box reaches a point of zero size. */
    private static final float POINT_THRESHOLD = 0.1f;

    /** An entity's box, grown by the threshold, so that any two entities that collide have boxes that overlap. */
    private record Box<I>(I id, float[] min, float[] max) {
        boolean meets(Box<I> other) {
            for (int axis = 0; axis < 3; axis++) {
                if (max[axis] < other.min[axis] || min[axis] > other.max[axis]) {
                    return false;
                }
            }
            return true;
        }
    }

    /** The entity's box, or {@code null} when it has neither bounds nor a position. */
    private Box<ID> boxOf(ID entityId) {
        var bounds = core.entityManager().getEntityBounds(entityId);
        float[] min;
        float[] max;
        if (bounds != null) {
            min = new float[] { bounds.getMinX(), bounds.getMinY(), bounds.getMinZ() };
            max = new float[] { bounds.getMaxX(), bounds.getMaxY(), bounds.getMaxZ() };
        } else {
            var position = core.entityManager().getEntityPosition(entityId);
            if (position == null) {
                return null;
            }
            min = new float[] { position.x, position.y, position.z };
            max = min.clone();
        }
        for (int axis = 0; axis < 3; axis++) {
            min[axis] -= POINT_THRESHOLD;
            max[axis] += POINT_THRESHOLD;
        }
        return new Box<>(entityId, min, max);
    }

    /**
     * The collisions of one entity with every other. The entity is looked for by its box and not by its own cells, which
     * say nothing about entities filed at other levels, or about one a direct write moved.
     */
    private List<CollisionPair<ID, Content>> collisionsOf(ID entityId) {
        var collisions = new ArrayList<CollisionPair<ID, Content>>();
        var own = boxOf(entityId);
        if (own == null) {
            return collisions;
        }
        // positions are not negative, so neither is the part of the box that cells can meet
        var volume = new VolumeBounds(Math.max(0, own.min[0]), Math.max(0, own.min[1]), Math.max(0, own.min[2]),
                                      Math.max(0, own.max[0]), Math.max(0, own.max[1]), Math.max(0, own.max[2]));
        var region = new Spatial.aabb(volume.minX(), volume.minY(), volume.minZ(), volume.maxX(), volume.maxY(),
                                      volume.maxZ());
        for (var other : candidates(volume, region)) {
            if (other.equals(entityId)) {
                continue;
            }
            var box = boxOf(other);
            if (box != null && own.meets(box)) {
                checkAndAddCollision(entityId, other, collisions);
            }
        }
        Collections.sort(collisions);
        return collisions;
    }

    /**
     * The entities that may be in the volume: those in the cells that meet it, at every level; every entity that has
     * bounds, since it is filed by its position and its box may reach anywhere; and those a direct write moved, whose
     * cells do not say where they are.
     */
    private Set<ID> candidates(VolumeBounds volume, Spatial region) {
        var found = new HashSet<ID>();
        callback.spatialRangeQuery(volume, true).forEach(entry -> found.addAll(entry.getValue().getEntityIds()));
        var entities = core.entityManager();
        if (entities.mayHaveBoundedEntities()) {
            for (var id : entities.getAllEntityIds()) {
                var bounds = entities.getEntityBounds(id);
                if (bounds != null && boundsIntersectVolume(bounds, region)) {
                    found.add(id);
                }
            }
        }
        found.addAll(entities.entitiesAwayFromNodes());
        return found;
    }

    /**
     * Check every pair of the entities whose boxes overlap, once: sweep and prune along the axis the boxes are most
     * spread on (Luciferase-ig4yi), with no regard to the cells the entities are in.
     */
    private void sweep(Collection<ID> ids, List<CollisionPair<ID, Content>> collisions) {
        var boxes = new ArrayList<Box<ID>>(ids.size());
        for (var id : ids) {
            var box = boxOf(id);
            if (box != null) {
                boxes.add(box);
            }
        }
        int axis = widestAxis(boxes);
        boxes.sort(Comparator.comparingDouble(box -> box.min[axis]));

        var active = new ArrayList<Box<ID>>();
        for (var box : boxes) {
            // boxes that end before this one begins cannot overlap it, or any that follows
            active.removeIf(earlier -> earlier.max[axis] < box.min[axis]);
            for (var earlier : active) {
                if (earlier.meets(box)) {
                    checkAndAddCollision(earlier.id, box.id, collisions);
                }
            }
            active.add(box);
        }
    }

    private static <I> int widestAxis(List<Box<I>> boxes) {
        var sum = new double[3];
        var squares = new double[3];
        for (var box : boxes) {
            for (int axis = 0; axis < 3; axis++) {
                sum[axis] += box.min[axis];
                squares[axis] += (double) box.min[axis] * box.min[axis];
            }
        }
        int widest = 0;
        var spread = -1.0;
        for (int axis = 0; axis < 3; axis++) {
            var variance = boxes.isEmpty() ? 0 : squares[axis] / boxes.size() - Math.pow(sum[axis] / boxes.size(), 2);
            if (variance > spread) {
                spread = variance;
                widest = axis;
            }
        }
        return widest;
    }

    // ===== Volume/region helpers =====

    /**
     * Find all nodes intersecting the bounds of a bounded entity. Verbatim port of the pre-extraction protected
     * façade overload — composes over {@link CollisionGeometry#spatialRangeQuery}, NOT the raw subclass
     * {@code findNodesIntersectingBounds(VolumeBounds)} hook, so the precise {@code doesNodeIntersectVolume}
     * filter the range query applies is preserved. A direct call to the {@code VolumeBounds} hook skips that
     * filter and returns false-positive candidate nodes, which silently dropped multi-entity collisions
     * (caught by {@code OctreeCollisionAccuracyTest.testMultipleCollisionAccuracy} on the first P5 verification
     * pass).
     */
    private Set<Key> findNodesIntersectingBounds(EntityBounds bounds) {
        var volumeBounds = new VolumeBounds(bounds.getMinX(), bounds.getMinY(), bounds.getMinZ(), bounds.getMaxX(),
                                            bounds.getMaxY(), bounds.getMaxZ());
        var intersectingNodes = new HashSet<Key>();
        callback.spatialRangeQuery(volumeBounds, true).forEach(entry -> intersectingNodes.add(entry.getKey()));
        return intersectingNodes;
    }

    private boolean isEntityInRegion(ID entityId, Spatial region) {
        var pos = core.entityManager().getEntityPosition(entityId);
        if (pos == null) {
            return false;
        }

        EntityBounds bounds = core.entityManager().getEntityBounds(entityId);
        if (bounds != null) {
            // Check if bounds intersect region
            return boundsIntersectVolume(bounds, region);
        } else {
            // Check if point is in region
            return isPointInVolume(pos, region);
        }
    }

    private boolean isPointInBoundsWithThreshold(Point3f point, EntityBounds bounds, float threshold) {
        var inBounds = point.x >= bounds.getMinX() && point.x <= bounds.getMaxX() && point.y >= bounds.getMinY()
        && point.y <= bounds.getMaxY() && point.z >= bounds.getMinZ() && point.z <= bounds.getMaxZ();

        // For zero-size bounds, check distance to bounds center
        if (!inBounds && bounds.getMinX() == bounds.getMaxX() && bounds.getMinY() == bounds.getMaxY()
        && bounds.getMinZ() == bounds.getMaxZ()) {
            Point3f boundsPoint = new Point3f(bounds.getMinX(), bounds.getMinY(), bounds.getMinZ());
            float distance = point.distance(boundsPoint);
            inBounds = distance <= threshold;
        }

        return inBounds;
    }

    private boolean isPointInVolume(Point3f point, Spatial volume) {
        return switch (volume) {
            case Spatial.Cube cube ->
            point.x >= cube.originX() && point.x <= cube.originX() + cube.extent() && point.y >= cube.originY()
            && point.y <= cube.originY() + cube.extent() && point.z >= cube.originZ()
            && point.z <= cube.originZ() + cube.extent();

            case Spatial.aabb box ->
            point.x >= box.originX() && point.x <= box.extentX() && point.y >= box.originY()
            && point.y <= box.extentY() && point.z >= box.originZ() && point.z <= box.extentZ();

            case Spatial.Sphere sphere -> {
                var dx = point.x - sphere.centerX();
                var dy = point.y - sphere.centerY();
                var dz = point.z - sphere.centerZ();
                yield (dx * dx + dy * dy + dz * dz) <= (sphere.radius() * sphere.radius());
            }

            default -> true; // Conservative for unknown types
        };
    }

    private Optional<CollisionPair<ID, Content>> performDetailedCollisionCheck(ID id1, ID id2) {
        var bounds1 = core.entityManager().getEntityBounds(id1);
        var bounds2 = core.entityManager().getEntityBounds(id2);
        var content1 = core.entityManager().getEntityContent(id1);
        var content2 = core.entityManager().getEntityContent(id2);

        // Check if we have collision shapes for narrow-phase detection
        var shape1 = core.entityManager().getEntityCollisionShape(id1);
        var shape2 = core.entityManager().getEntityCollisionShape(id2);

        if (shape1 != null && shape2 != null) {
            return checkShapeCollision(id1, content1, bounds1, shape1, id2, content2, bounds2, shape2);
        }

        // Fall back to AABB collision detection
        if (bounds1 != null && bounds2 != null) {
            return checkAABBCollision(id1, content1, bounds1, id2, content2, bounds2);
        } else if (bounds1 != null || bounds2 != null) {
            return checkMixedCollision(id1, content1, bounds1, id2, content2, bounds2);
        } else {
            return checkPointCollision(id1, content1, bounds1, id2, content2, bounds2);
        }
    }
}
