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

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.FrameManager;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.collision.CollisionShape;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Centralized entity management for spatial indices. Handles entity storage, lifecycle, position tracking, and location
 * management. This class consolidates common entity management functionality shared between Octree and Tetree.
 *
 * @param <ID>      The type of EntityID used for entity identification
 * @param <Content> The type of content stored with each entity
 * @author hal.hildebrand
 */
public class EntityManager<Key extends SpatialKey<Key>, ID extends EntityID, Content> {

    private static final Logger log = LoggerFactory.getLogger(EntityManager.class);

    // Entity storage: Entity ID → Entity (content, locations, position, bounds)
    private final Map<ID, Entity<Key, Content>> entities;

    // ID generation strategy
    private final EntityIDGenerator<ID> idGenerator;
    
    // Entity dynamics tracking: Entity ID → EntityDynamics (velocity, acceleration, history)
    private final Map<ID, EntityDynamics> entityDynamics;
    
    // Optional frame manager for consistent time tracking
    private FrameManager frameManager;
    // Told of every id whose entity is created, replaced or removed (the DSOC controller drops a deferred move that
    // belonged to the entity as it was). Called under the index's write lock.
    private volatile java.util.function.Consumer<ID> entityResetListener;

    // Clock for wall-clock timestamps fed to EntityDynamics (which divides by 1000 to get seconds).
    // MUST always be milliseconds — never frame numbers (small ints) — to keep velocity math correct.
    private volatile Clock clock = Clock.system();

    // Flag to enable automatic dynamics updates. volatile: setAutoDynamicsEnabled (via
    // AbstractSpatialIndex.enableDSOC) writes it without holding the index lock, while the read
    // sites (createOrUpdateEntity / updateEntityPosition) run under the write lock — without
    // volatile the JMM permits a stale read across that unsynchronized write (Luciferase-3rvaj).
    private volatile boolean autoDynamicsEnabled = false;

    // Counts the changes to what a search can see: the entities, their positions, bounds and locations. Each mutator
    // counts after its change. Cached query answers carry the count they were computed under.
    private final AtomicLong modifications = new AtomicLong();

    // Told of every counted change, so that whatever caches entity data can drop it whichever way the change came
    private final List<Consumer<ID>> changeListeners = new CopyOnWriteArrayList<>();

    // What listeners have thrown to this thread inside holdingListenerFailures; null outside it
    private final ThreadLocal<List<Throwable>> heldFailures = new ThreadLocal<>();

    // Entities whose position is in none of the cells that hold them: a spanning entity is stored by its bounds. A
    // search of the cells around a point does not reach them, so it has to look at them one by one.
    private final Set<ID> awayFromNodes = ConcurrentHashMap.newKeySet();

    // Holds every position written; null when the storage is the caller's, which may be written behind this manager
    private final PositionExtent positionExtent;

    /**
     * Create an entity manager with thread-safe storage
     */
    public EntityManager(EntityIDGenerator<ID> idGenerator) {
        this.positionExtent = new PositionExtent();
        this.entities = new ConcurrentHashMap<>();
        this.idGenerator = Objects.requireNonNull(idGenerator, "ID generator cannot be null");
        this.entityDynamics = new ConcurrentHashMap<>();
    }

    /**
     * Create an entity manager with custom storage implementation. A direct write of an entity this manager made is
     * recorded and told of as on any other; one of an entity the caller put into the map itself is neither. The caller
     * may write positions into the map behind the manager, so {@link #positionExtent} is all of space.
     */
    public EntityManager(EntityIDGenerator<ID> idGenerator, Map<ID, Entity<Key, Content>> storageMap) {
        this.positionExtent = null;
        this.entities = Objects.requireNonNull(storageMap, "Storage map cannot be null");
        this.idGenerator = Objects.requireNonNull(idGenerator, "ID generator cannot be null");
        this.entityDynamics = new ConcurrentHashMap<>();
    }

    // ===== Entity Creation and Storage =====

    /**
     * Add a spatial location to an entity
     */
    public void addEntityLocation(ID entityId, Key spatialIndex) {
        var entity = entities.get(entityId);
        if (entity != null) {
            entity.addLocation(spatialIndex);
            changed(entityId);
        }
    }

    /**
     * Set once any entity has been given bounds or a collision shape, and never cleared: false means every entity
     * this manager has held is a point, so a caller that looks for boxes need not look at the entities.
     */
    private volatile boolean anyBounds;

    /** Whether any entity may have bounds: false only when none ever was given bounds or a collision shape. */
    public boolean mayHaveBoundedEntities() {
        return anyBounds;
    }

    /**
     * Clear all entities
     */
    public void clear() {
        if (positionExtent == null) {
            empty();
        } else {
            positionExtent.emptying(this::empty);
        }
        entityDynamics.clear();
        changed(null);
    }

    private void empty() {
        synchronized (awayFromNodes) {
            entities.clear();
            awayFromNodes.clear();
        }
    }

    /**
     * Record that the cells holding the entity may not contain its position, so queries that go by cells test it
     * directly. The record lasts until the index files the entity again or moves it, or it is removed. An id no entity
     * has is not recorded.
     */
    public void markAwayFromNodes(ID entityId) {
        recordAway(entityId);
        changed(entityId);
    }

    /** Adds the record under the lock a removal takes, so a write that races one leaves no id without an entity. */
    private void recordAway(ID entityId) {
        synchronized (awayFromNodes) {
            if (entities.containsKey(entityId)) {
                awayFromNodes.add(entityId);
            }
        }
    }

    /** The entities recorded by {@link #markAwayFromNodes}; a live, unmodifiable view. */
    public Set<ID> entitiesAwayFromNodes() {
        return Collections.unmodifiableSet(awayFromNodes);
    }

    /**
     * A box that holds the position of every entity this manager holds. Every write of a position covers it first, so a
     * query that finds no overlap may skip this manager. A removal or a move of an entity on a face of the box leaves it
     * larger than need be; it is worked out again from the entities here, once it has been asked for or written to as
     * many times as there are entities since. {@link #clear} empties it. Null when it holds nothing. A manager over a
     * caller's storage map cannot know what is written to the map, and answers with all of space.
     */
    public EntityBounds positionExtent() {
        if (positionExtent == null) {
            var infinity = Float.POSITIVE_INFINITY;
            return new EntityBounds(new Point3f(-infinity, -infinity, -infinity),
                                    new Point3f(infinity, infinity, infinity));
        }
        return positionExtent.bounds(entities);
    }

    /** One entity's tie to this manager. */
    private final class Held implements Entity.PositionOwner {
        private final ID entityId;

        private Held(ID entityId) {
            this.entityId = entityId;
        }

        @Override
        public void writing(Point3f from, Point3f to, boolean unfiled) {
            if (positionExtent != null) {
                positionExtent.writing(from, to);
            }
            if (unfiled) {
                recordAway(entityId);
            }
        }

        @Override
        public void wrote() {
            if (positionExtent != null) {
                positionExtent.wrote();
            }
        }

        @Override
        public void written() {
            changed(entityId);
        }
    }

    /**
     * How many changes have been made to the entities, their positions and their locations through this manager. It
     * only grows: an answer computed under one count is current while the count is the same.
     */
    public long modificationCount() {
        return modifications.get();
    }

    /**
     * Call {@code listener} after every change to an entity, its position, bounds, collision shape or locations, with
     * the id of the entity, or {@code null} when all of them were cleared. It is called on the writing thread and must
     * not write to this manager.
     */
    public void addChangeListener(Consumer<ID> listener) {
        changeListeners.add(Objects.requireNonNull(listener, "listener cannot be null"));
    }

    /**
     * Run a change of several records that must not be left half made, a node split or a move. The change listeners are
     * told of each record as it changes, but what one throws is held until the whole change is made, and the first
     * failure is then thrown, the others suppressed in it. A call inside one of these is part of it. For the index, which
     * holds its write lock.
     */
    public <T> T holdingListenerFailures(Supplier<T> change) {
        if (heldFailures.get() != null) {
            return change.get();
        }
        var failures = new ArrayList<Throwable>();
        T result = null;
        Throwable failed = null;
        heldFailures.set(failures);
        try {
            result = change.get();
        } catch (Throwable t) {
            failed = t;
        }
        heldFailures.remove();
        for (var failure : failures) {
            if (failed == null) {
                failed = failure;
            } else if (failed != failure) {
                failed.addSuppressed(failure);
            }
        }
        if (failed != null) {
            sneakyThrow(failed);
        }
        return result;
    }

    /** {@link #holdingListenerFailures(Supplier)} for a change with no result. */
    public void holdingListenerFailures(Runnable change) {
        holdingListenerFailures(() -> {
            change.run();
            return null;
        });
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrow(Throwable failure) throws E {
        throw (E) failure;
    }

    private void changed(ID entityId) {
        modifications.incrementAndGet();
        var failures = heldFailures.get();
        for (var listener : changeListeners) {
            if (failures == null) {
                listener.accept(entityId);
                continue;
            }
            try {
                listener.accept(entityId);
            } catch (Throwable t) {
                failures.add(t);
            }
        }
    }

    // ===== Entity Retrieval =====

    /**
     * Clear all locations for an entity
     */
    public void clearEntityLocations(ID entityId) {
        var entity = entities.get(entityId);
        if (entity != null) {
            entity.clearLocations();
            changed(entityId);
        }
    }

    /**
     * Check if an entity exists
     */
    public boolean containsEntity(ID entityId) {
        return entities.containsKey(entityId);
    }

    /**
     * Create or update an entity. This writes the manager only: an entity an index holds is not moved between its
     * nodes, so one whose position changes is recorded as away from them, from before the new position is written. The
     * record of an entity that is away already is kept.
     *
     * @param entityId the entity ID
     * @param content  the content of a new entity; an entity already held keeps the content it has
     * @param position the entity position
     * @param bounds   optional entity bounds
     * @return the created or updated entity
     */
    public Entity<Key, Content> createOrUpdateEntity(ID entityId, Content content, Point3f position,
                                                     EntityBounds bounds) {
        return writeEntity(entityId, content, position, bounds, false);
    }

    /** {@link #createOrUpdateEntity} for the index, which files the entity in the nodes of the position it gives. */
    Entity<Key, Content> fileEntity(ID entityId, Content content, Point3f position, EntityBounds bounds) {
        return writeEntity(entityId, content, position, bounds, true);
    }

    /**
     * The write of {@link #createOrUpdateEntity} and {@link #fileEntity}; {@code filed} says that the caller files the
     * entity in the nodes of {@code position}, which alone ends the record that it is away from them.
     */
    private Entity<Key, Content> writeEntity(ID entityId, Content content, Point3f position, EntityBounds bounds,
                                             boolean filed) {
        if (bounds != null) {
            anyBounds = true;
        }
        var listener = entityResetListener;
        if (listener != null) {
            listener.accept(entityId);
        }
        var entity = entities.get(entityId);
        boolean isNew = (entity == null);

        if (isNew) {
            if (filed) {
                awayFromNodes.remove(entityId);
            }
            entity = bounds != null ? new Entity<>(content, position, bounds) : new Entity<>(content, position);
            var created = entity;
            Runnable publish = () -> {
                created.heldBy(new Held(entityId));
                entities.put(entityId, created);
            };
            if (positionExtent == null) {
                publish.run();
            } else {
                positionExtent.holding(publish);
            }
        } else {
            // The record and the position change together, under the monitor every writer of a position takes: an
            // index move comes before both or after both. A rewrite that finds the position it gives already there
            // leaves the record as it is; any other has not filed the entity where it puts it.
            synchronized (entity) {
                if (filed) {
                    awayFromNodes.remove(entityId);
                } else if (!entity.getPosition().equals(position)) {
                    recordAway(entityId);
                }
                entity.writeManaged(position);
            }
            if (bounds != null) {
                entity.setBounds(bounds);
            }
        }
        changed(entityId);

        // Update dynamics if they exist (for existing entities) and auto-dynamics is enabled.
        // Always use wall-clock ms: EntityDynamics.calculateVelocity divides deltaTime by 1000 to
        // get seconds, so it requires milliseconds. Frame numbers (small ints) must NOT be used here.
        if (!isNew && autoDynamicsEnabled) {
            var dynamics = entityDynamics.get(entityId);
            if (dynamics != null) {
                dynamics.updatePosition(position, clock.currentTimeMillis());
            }
        }
        
        return entity;
    }

    /**
     * Find entities within a bounding box region Note: This is a simple implementation - spatial indices may override
     * with more efficient versions
     */
    public List<ID> findEntitiesInRegion(float minX, float maxX, float minY, float maxY, float minZ, float maxZ) {
        var result = new ArrayList<ID>();
        for (var entry : entities.entrySet()) {
            var pos = entry.getValue().getPosition();
            if (pos.x >= minX && pos.x <= maxX && pos.y >= minY && pos.y <= maxY && pos.z >= minZ && pos.z <= maxZ) {
                result.add(entry.getKey());
            }
        }
        return result;
    }

    /**
     * The next id of the generator that no entity of this manager has: an entity inserted under an id of the caller's
     * choosing is not replaced by a later insert that asks for a new one.
     *
     * @throws IllegalStateException if the generator yields no free id in one try more than there are ids taken
     */
    public ID generateEntityId() {
        return freeId(Set.of());
    }

    /**
     * {@code count} distinct ids that no entity of this manager has, in the order the generator gave them: for a batch,
     * which numbers its entities before it stores any.
     *
     * @throws IllegalStateException as {@link #generateEntityId}
     */
    List<ID> generateEntityIds(int count) {
        var ids = new LinkedHashSet<ID>();
        while (ids.size() < count) {
            ids.add(freeId(ids));
        }
        return new ArrayList<>(ids);
    }

    private ID freeId(Set<ID> reserved) {
        var taken = (long) entities.size() + reserved.size();
        for (var attempt = 0L; attempt <= taken; attempt++) {
            var id = idGenerator.generateID();
            if (!entities.containsKey(id) && !reserved.contains(id)) {
                return id;
            }
        }
        throw new IllegalStateException(
        "The id generator repeats ids that are taken: no free id in " + (taken + 1) + " tries");
    }

    /**
     * Get all entity IDs
     */
    public Set<ID> getAllEntityIds() {
        return new HashSet<>(entities.keySet());
    }

    // ===== Entity Location Management =====

    /**
     * Get content for multiple entities
     */
    public List<Content> getEntitiesContent(List<ID> entityIds) {
        return entityIds.stream().map(entities::get).filter(Objects::nonNull).map(Entity::getContent).collect(
        Collectors.toList());
    }

    /**
     * Get all entities with their positions
     */
    public Map<ID, Point3f> getEntitiesWithPositions() {
        var result = new HashMap<ID, Point3f>();
        for (var entry : entities.entrySet()) {
            result.put(entry.getKey(), entry.getValue().getPosition());
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * Get an entity by ID
     */
    public Entity<Key, Content> getEntity(ID entityId) {
        return entities.get(entityId);
    }

    /**
     * Get entity bounds by ID
     */
    public EntityBounds getEntityBounds(ID entityId) {
        var entity = entities.get(entityId);
        return entity != null ? entity.getBounds() : null;
    }

    /**
     * Get collision shape for an entity
     */
    public CollisionShape getEntityCollisionShape(ID entityId) {
        var entity = entities.get(entityId);
        return entity != null ? entity.getCollisionShape() : null;
    }

    // ===== Entity Lifecycle =====

    /**
     * Get entity content by ID
     */
    public Content getEntityContent(ID entityId) {
        var entity = entities.get(entityId);
        return entity != null ? entity.getContent() : null;
    }

    /**
     * Get the total number of entities
     */
    public int getEntityCount() {
        return entities.size();
    }

    /**
     * Get all spatial locations for an entity
     */
    public Set<Key> getEntityLocations(ID entityId) {
        var entity = entities.get(entityId);
        return entity != null ? new HashSet<>(entity.getLocations()) : Collections.emptySet();
    }

    // ===== Statistics and Queries =====

    /**
     * Get entity position by ID
     */
    public Point3f getEntityPosition(ID entityId) {
        var entity = entities.get(entityId);
        return entity != null ? entity.getPosition() : null;
    }

    /**
     * Get the span count (number of nodes) for an entity
     */
    public int getEntitySpanCount(ID entityId) {
        var entity = entities.get(entityId);
        return entity != null ? entity.getSpanCount() : 0;
    }

    /**
     * Check if the manager is empty
     */
    public boolean isEmpty() {
        return entities.isEmpty();
    }

    /**
     * Remove an entity completely. It is removed before any listener is told, so one that throws leaves it removed.
     *
     * @return the removed entity, or null if not found
     */
    public Entity<Key, Content> removeEntity(ID entityId) {
        var removed = drop(entityId);
        try {
            var listener = entityResetListener;
            if (listener != null) {
                listener.accept(entityId);
            }
        } finally {
            changed(entityId);
        }
        return removed;
    }

    /**
     * {@link #removeEntity} for an entity of a batch that failed: it removes the entity whatever the listeners do. The
     * listener that failed the batch may throw again here, so each is called on its own, and one that throws keeps
     * neither the removal from happening nor another listener from hearing of it.
     */
    void discardEntity(ID entityId) {
        var reset = entityResetListener;
        if (reset != null) {
            tellDiscarded(reset, entityId);
        }
        drop(entityId);
        modifications.incrementAndGet();
        for (var listener : changeListeners) {
            tellDiscarded(listener, entityId);
        }
    }

    private Entity<Key, Content> drop(ID entityId) {
        entityDynamics.remove(entityId);
        Entity<Key, Content> removed;
        synchronized (awayFromNodes) {
            removed = entities.remove(entityId);
            awayFromNodes.remove(entityId);
        }
        if (positionExtent != null && removed != null) {
            positionExtent.left(removed.getPosition());
        }
        return removed;
    }

    /**
     * Put a held entity's records back as they were before a failed batch wrote it again; the index relists it in the
     * nodes of {@code locations}. The listeners are told as for a discard: what one throws is logged.
     */
    void restoreEntity(ID entityId, Point3f position, EntityBounds bounds, Set<Key> locations, boolean away) {
        var entity = entities.get(entityId);
        if (entity == null) {
            return;
        }
        synchronized (entity) {
            entity.writeManaged(position);
            if (away) {
                recordAway(entityId);
            } else {
                awayFromNodes.remove(entityId);
            }
        }
        entity.setBounds(bounds);
        entity.clearLocations();
        locations.forEach(entity::addLocation);
        modifications.incrementAndGet();
        for (var listener : changeListeners) {
            tellDiscarded(listener, entityId);
        }
    }

    private void tellDiscarded(Consumer<ID> listener, ID entityId) {
        try {
            listener.accept(entityId);
        } catch (Throwable t) { // whatever it throws, the rest of the batch still has to be removed
            log.warn("A listener failed while {} of a failed batch was removed: {}", entityId, t.toString());
        }
    }

    // ===== Spatial Region Queries =====

    /**
     * Remove a spatial location from an entity
     */
    public void removeEntityLocation(ID entityId, Key spatialIndex) {
        var entity = entities.get(entityId);
        if (entity != null) {
            entity.removeLocation(spatialIndex);
            changed(entityId);
        }
    }

    /**
     * Set entity bounds
     */
    public void setEntityBounds(ID entityId, EntityBounds bounds) {
        if (bounds != null) {
            anyBounds = true;
        }
        var entity = entities.get(entityId);
        if (entity != null) {
            entity.setBounds(bounds);
            changed(entityId);
        }
    }

    /**
     * Set collision shape for an entity
     */
    public void setEntityCollisionShape(ID entityId, CollisionShape shape) {
        if (shape != null) {
            anyBounds = true; // a collision shape gives the entity the bounds of its AABB
        }
        var entity = entities.get(entityId);
        if (entity != null) {
            entity.setCollisionShape(shape);
            changed(entityId);
        }
    }

    /**
     * Update an entity's position. This writes the manager only: the nodes of an index still hold the entity at its old
     * place, so it is recorded as away from them ({@link #entitiesAwayFromNodes}) until the index moves or re-inserts
     * it. Bounds and collision shape are not moved with it.
     */
    public void updateEntityPosition(ID entityId, Point3f newPosition) {
        updateEntityPosition(entityId, newPosition, true);
    }

    /**
     * As {@link #updateEntityPosition(ID, Point3f)}; {@code recordDynamics} says whether the update is also a sample for
     * the entity's dynamics. It is not when the dynamics have the sample already: the move was deferred, and
     * {@link #recordDynamicsSample} took it at the time of the update.
     */
    public void updateEntityPosition(ID entityId, Point3f newPosition, boolean recordDynamics) {
        setPosition(entityId, newPosition, recordDynamics, true);
    }

    /**
     * The position write of a move the index makes, which takes the entity out of its old nodes and files it in new
     * ones: nothing is away.
     */
    void moveWithNodes(ID entityId, Point3f newPosition, boolean recordDynamics) {
        setPosition(entityId, newPosition, recordDynamics, false);
    }

    private void setPosition(ID entityId, Point3f newPosition, boolean recordDynamics, boolean away) {
        var entity = entities.get(entityId);
        if (entity == null) {
            throw new IllegalArgumentException("Entity not found: " + entityId);
        }
        // As in writeEntity: the record and the position change together, so that a direct write and an index move
        // cannot come between each other's two steps
        synchronized (entity) {
            if (away) {
                recordAway(entityId);
            } else {
                awayFromNodes.remove(entityId);
            }
            entity.writeManaged(newPosition);
        }
        changed(entityId);

        if (recordDynamics) {
            recordDynamicsSample(entityId, newPosition);
        }
    }

    /**
     * Give the entity's dynamics a position sample at the clock's current time, if auto-dynamics is enabled and the
     * entity has dynamics. Always wall-clock ms — see comment in createOrUpdateEntity.
     */
    public void recordDynamicsSample(ID entityId, Point3f position) {
        if (autoDynamicsEnabled) {
            var dynamics = entityDynamics.get(entityId);
            if (dynamics != null) {
                dynamics.updatePosition(position, clock.currentTimeMillis());
            }
        }
    }

    // ===== Entity Dynamics Management =====

    /**
     * Get or create entity dynamics for tracking velocity and acceleration
     */
    public EntityDynamics getOrCreateDynamics(ID entityId) {
        var dynamics = entityDynamics.computeIfAbsent(entityId, k -> new EntityDynamics());
        var entity = entities.get(entityId);
        if (entity != null && entity.getDynamics() == null) {
            entity.setDynamics(dynamics);
        }
        return dynamics;
    }

    /**
     * Get entity dynamics if available
     */
    public EntityDynamics getDynamics(ID entityId) {
        return entityDynamics.get(entityId);
    }

    /**
     * Remove entity dynamics when entity is removed
     */
    public void removeDynamics(ID entityId) {
        entityDynamics.remove(entityId);
    }

    /**
     * Clear all dynamics data
     */
    public void clearDynamics() {
        entityDynamics.clear();
    }

    /**
     * Get the number of entities with dynamics tracking
     */
    public int getDynamicsCount() {
        return entityDynamics.size();
    }

    /**
     * Check if an entity has dynamics tracking
     */
    public boolean hasDynamics(ID entityId) {
        return entityDynamics.containsKey(entityId);
    }

    /**
     * Set the frame manager for consistent time tracking
     */
    public void setEntityResetListener(java.util.function.Consumer<ID> listener) {
        this.entityResetListener = listener;
    }

    public void setFrameManager(FrameManager frameManager) {
        this.frameManager = frameManager;
    }

    /**
     * Inject a clock for wall-clock timestamps used by auto-dynamics.
     * The default is {@link Clock#system()}. Override in tests with a deterministic
     * {@code TestClock} to assert velocity without real-time dependencies.
     */
    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "Clock cannot be null");
    }

    /**
     * Enable or disable automatic dynamics updates during position changes
     */
    public void setAutoDynamicsEnabled(boolean enabled) {
        this.autoDynamicsEnabled = enabled;
    }

    /**
     * Check if automatic dynamics updates are enabled
     */
    public boolean isAutoDynamicsEnabled() {
        return autoDynamicsEnabled;
    }
}
