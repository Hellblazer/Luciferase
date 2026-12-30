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
package com.hellblazer.luciferase.lucien.entity;

import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.collision.CollisionShape;

import javax.vecmath.Point3f;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;

/**
 * Entity container that holds all entity-related data. Consolidates content, locations, position, and bounds into a
 * single object.
 *
 * @param <Content> The type of content stored
 * @author hal.hildebrand
 */
public class Entity<Key extends SpatialKey<Key>, Content> {
    @SuppressWarnings("rawtypes")
    private static final AtomicLongFieldUpdater<Entity> POSITION_VERSION =
    AtomicLongFieldUpdater.newUpdater(Entity.class, "positionVersion");

    private final    Content        content;
    private final    Set<Key>       locations;
    // EntityManager.entities is a ConcurrentHashMap, so two threads can reach
    // the same Entity and call setPosition / setBounds / setCollisionShape /
    // setDynamics concurrently with getters. Without volatile the writes
    // are not guaranteed to publish to other threads, producing
    // stale-read races even though there is no torn-write risk (these are
    // reference assignments, atomic by JLS §17.7). Marking volatile gives
    // each setter happens-before semantics relative to the corresponding
    // getter without paying for a full Lock. (locations was the harder case
    // and is covered by ConcurrentHashMap.newKeySet above.)
    private volatile Point3f        position;
    private volatile long           positionVersion;
    private volatile EntityBounds   bounds;
    private volatile CollisionShape collisionShape;
    private volatile EntityBounds   shapeBox; // the box the shape gave, to know it from one given since
    private volatile EntityDynamics dynamics; // Optional dynamics tracking
    private volatile PositionOwner<Key> owner; // written under this
    private          boolean        managed;  // guarded by this: the write in progress is the owner's

    /**
     * Create an entity with content and position
     */
    public Entity(Content content, Point3f position) {
        this.content = content;
        this.position = new Point3f(position);
        // ConcurrentHashMap.newKeySet so addLocation/removeLocation from
        // concurrent EntityManager paths (entities is itself ConcurrentHashMap,
        // so multi-thread access to the same Entity is reachable) is safe and
        // iteration via getLocations() does not throw CME. Plain HashSet was
        // racy under any concurrent insert/move sequence.
        this.locations = ConcurrentHashMap.newKeySet();
        this.bounds = null;
    }

    /**
     * Create an entity with content, position, and bounds
     */
    public Entity(Content content, Point3f position, EntityBounds bounds) {
        this.content = content;
        this.position = new Point3f(position);
        // ConcurrentHashMap.newKeySet so addLocation/removeLocation from
        // concurrent EntityManager paths (entities is itself ConcurrentHashMap,
        // so multi-thread access to the same Entity is reachable) is safe and
        // iteration via getLocations() does not throw CME. Plain HashSet was
        // racy under any concurrent insert/move sequence.
        this.locations = ConcurrentHashMap.newKeySet();
        this.bounds = bounds;
    }

    /**
     * Add a location (Morton code) where this entity exists
     */
    public void addLocation(Key sfcIndex) {
        if (locations.add(sfcIndex)) {
            var holder = owner;
            if (holder != null) {
                holder.recorded(sfcIndex);
            }
        }
    }

    /**
     * Clear all locations
     */
    public void clearLocations() {
        var holder = owner;
        if (holder == null) {
            locations.clear();
            return;
        }
        for (var location : locations) {
            if (locations.remove(location)) {
                holder.forgot(location);
            }
        }
    }

    /**
     * The owner's own clear, for an entity it has already taken out of every node that lists it: there is no node left
     * to tell.
     */
    void leftNodes() {
        locations.clear();
    }

    /**
     * Get the entity's bounds (may be null)
     */
    public EntityBounds getBounds() {
        return bounds;
    }

    /**
     * Get the collision shape for this entity
     */
    public CollisionShape getCollisionShape() {
        return collisionShape;
    }

    /**
     * Get the entity's content
     */
    public Content getContent() {
        return content;
    }

    /**
     * Get the set of Morton codes where this entity is located: a view that follows the entity and cannot be written.
     * Locations are changed through {@link #addLocation}, {@link #removeLocation} and {@link #clearLocations}, which tell
     * the manager that holds the entity.
     */
    public Set<Key> getLocations() {
        return Collections.unmodifiableSet(locations);
    }

    /**
     * Get the entity's position
     */
    public Point3f getPosition() {
        return new Point3f(position);
    }

    /**
     * Get the number of nodes this entity spans
     */
    public int getSpanCount() {
        return locations.size();
    }

    /**
     * Check if entity has bounds
     */
    public boolean hasBounds() {
        return bounds != null;
    }

    /**
     * Check if entity has a collision shape
     */
    public boolean hasCollisionShape() {
        return collisionShape != null;
    }

    /**
     * Check if entity exists in any nodes
     */
    public boolean hasLocations() {
        return !locations.isEmpty();
    }

    /**
     * Remove a location where this entity exists
     */
    public void removeLocation(Key sfcIndex) {
        if (locations.remove(sfcIndex)) {
            var holder = owner;
            if (holder != null) {
                holder.forgot(sfcIndex);
            }
        }
    }

    /**
     * Set the entity's bounds. Not public: bounds are given through {@link EntityManager}, which records that some
     * entity now has them ({@link EntityManager#mayHaveBoundedEntities()}).
     */
    synchronized void setBounds(EntityBounds bounds) {
        this.bounds = bounds;
    }

    /**
     * Set the collision shape for this entity. Not public, for the reason given at {@link #setBounds}. A shape gives the
     * entity its box, in place of any box given before. Taking the shape away takes that box with it, reverting to point
     * collision; a box given after the shape was set is left.
     */
    void setCollisionShape(CollisionShape shape) {
        var box = shape == null ? null : shape.getAABB(); // the shape's own code runs outside the monitor
        synchronized (this) {
            this.collisionShape = shape;
            if (shape != null) {
                this.shapeBox = box;
                this.bounds = box;
            } else {
                if (bounds == shapeBox) {
                    this.bounds = null;
                }
                this.shapeBox = null;
            }
        }
    }

    /** What a move keeps of the box of an entity with a collision shape ({@link KeptBox#SHAPES} with no shape). */
    KeptBox keptBox() {
        var box = bounds;
        if (collisionShape == null || box == shapeBox) {
            return KeptBox.SHAPES;
        }
        return box == null ? KeptBox.NONE : new KeptBox(box, false);
    }

    /**
     * Update the entity's position. The write is made under this entity's monitor: {@code EntityManager} holds that
     * monitor to change the position together with the record of whether the entity is in the nodes of it, and
     * {@code DsocController} holds it while it applies a deferred move, so that a write made during the apply waits for
     * it and is not overwritten by the older move. Lock order: an index's write lock, then this monitor, which is
     * otherwise the innermost but for the manager's away record and the lock of its record of boxes (BoxGrid), in that
     * order.
     * <p>
     * A call from outside the manager moves no nodes, so the manager that holds this entity records it as away from
     * them, as for {@link EntityManager#updateEntityPosition}, and tells its change listeners.
     */
    public void setPosition(Point3f newPosition) {
        Objects.requireNonNull(newPosition, "newPosition cannot be null");
        PositionOwner<Key> told = null;
        synchronized (this) {
            var holder = owner;
            if (holder != null) {
                var direct = !managed;
                holder.writing(position, newPosition, direct && !newPosition.equals(position));
                told = direct ? holder : null;
            }
            try {
                this.position = new Point3f(newPosition);
                POSITION_VERSION.incrementAndGet(this);
            } finally {
                if (holder != null) {
                    holder.wrote();
                }
            }
        }
        if (told != null) {
            told.written(); // outside the monitor: a listener may take an index's lock
        }
    }

    /** The manager's own write, which keeps the away record itself and tells the listeners itself. */
    synchronized void writeManaged(Point3f newPosition) {
        managed = true;
        try {
            setPosition(newPosition);
        } finally {
            managed = false;
        }
    }

    /** Name the manager that holds this entity, before the entity is published by it. */
    synchronized void heldBy(PositionOwner<Key> holder) {
        holder.writing(null, position, false);
        try {
            this.owner = holder;
        } finally {
            holder.wrote();
        }
    }

    /** What the holder of an entity is told of the writes of its position and of its locations. */
    interface PositionOwner<Key> {
        /**
         * Before {@code to} is written over {@code from}, null for a new entity; {@code unfiled} says the entity's nodes
         * are not moved with it. {@link #wrote} follows the write.
         */
        void writing(Point3f from, Point3f to, boolean unfiled);

        /** After the write that {@link #writing} announced, still under the entity's monitor. */
        void wrote();

        /** After a write that did not come from the owner. */
        void written();

        /** After a location is recorded. */
        void recorded(Key location);

        /** After a location is forgotten by anything but {@link Entity#leftNodes}. */
        void forgot(Key location);
    }

    /**
     * How many times the position has been written: a move planned from an earlier read of the position is overtaken
     * when this has changed, whether or not the position has.
     */
    public long positionVersion() {
        return positionVersion;
    }

    /**
     * Get the entity's dynamics (may be null)
     */
    public EntityDynamics getDynamics() {
        return dynamics;
    }

    /**
     * Set the entity's dynamics
     */
    public void setDynamics(EntityDynamics dynamics) {
        this.dynamics = dynamics;
    }

    /**
     * Check if entity has dynamics tracking
     */
    public boolean hasDynamics() {
        return dynamics != null;
    }
}
