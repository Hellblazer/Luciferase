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
import java.util.function.BiConsumer;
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
    private final List<Consumer<ID>> boundsListeners = new CopyOnWriteArrayList<>();
    // Told of each location forgotten, after which the node there may list an entity that records no such location
    private final List<BiConsumer<ID, Key>> forgottenLocationListeners = new CopyOnWriteArrayList<>();
    private final List<BiConsumer<ID, Key>> recordedLocationListeners  = new CopyOnWriteArrayList<>();

    // Holds a change listener's failure back while this thread's write to the index completes
    private final ThreadLocal<Hold> holds = ThreadLocal.withInitial(Hold::new);

    // Entities whose position is in none of the cells that hold them: a spanning entity is stored by its bounds. A
    // search of the cells around a point does not reach them, so it has to look at them one by one.
    private final Set<ID> awayFromNodes = ConcurrentHashMap.newKeySet();
    // The boxes of markFoundByBounds and markCoarsened, so that a lookup looks at no other entity, and by
    // where they are so that it looks at the ones near its point
    private final BoxGrid<ID> foundByBounds = new BoxGrid<>();
    // The level each spanned entity was spanned at (getSpanLevel); goes with the entity's record
    private final Map<ID, Byte> spanLevels = new ConcurrentHashMap<>();
    // The level each entity was last filed at by request, and whether it is filed from the root (getInsertLevel); goes
    // with the entity's record
    private final Map<ID, Asked> asked = new ConcurrentHashMap<>();

    /** Refuses a position that the index this manager belongs to cannot hold; none for a manager on its own. */
    private final Consumer<Point3f> positionValidator;

    // Holds every position written; null when the storage is the caller's, which may be written behind this manager
    private final PositionExtent positionExtent;

    /**
     * Create an entity manager with thread-safe storage
     */
    public EntityManager(EntityIDGenerator<ID> idGenerator) {
        this(idGenerator, new ConcurrentHashMap<>(), position -> { }, new PositionExtent());
    }

    /**
     * Create an entity manager with custom storage implementation. A direct write of an entity this manager made is
     * recorded and told of as on any other; one of an entity the caller put into the map itself is neither. The caller
     * may write positions into the map behind the manager, so {@link #positionExtent} is all of space.
     */
    public EntityManager(EntityIDGenerator<ID> idGenerator, Map<ID, Entity<Key, Content>> storageMap) {
        this(idGenerator, storageMap, position -> { });
    }

    /**
     * Create an entity manager for an index that cannot hold every position. {@code positionValidator} refuses such a
     * position, with what it throws and before anything is written, from the direct writes of one
     * ({@link #createOrUpdateEntity} and {@link #updateEntityPosition}): a node subdivision reads the position of every
     * entity of the node, and would fail on it. The storage is the caller's, as for
     * {@link #EntityManager(EntityIDGenerator, Map)}.
     */
    public EntityManager(EntityIDGenerator<ID> idGenerator, Map<ID, Entity<Key, Content>> storageMap,
                         Consumer<Point3f> positionValidator) {
        this(idGenerator, storageMap, positionValidator, null);
    }

    /**
     * An entity manager for an index that cannot hold every position, with storage of its own: nothing else writes it,
     * so its {@link #positionExtent} follows what it holds. {@code positionValidator} is that of
     * {@link #EntityManager(EntityIDGenerator, Map, Consumer)}.
     */
    public static <Key extends SpatialKey<Key>, ID extends EntityID, Content> EntityManager<Key, ID, Content> withOwnStorage(
    EntityIDGenerator<ID> idGenerator, Consumer<Point3f> positionValidator) {
        return new EntityManager<>(idGenerator, new ConcurrentHashMap<>(), positionValidator, new PositionExtent());
    }

    private EntityManager(EntityIDGenerator<ID> idGenerator, Map<ID, Entity<Key, Content>> storageMap,
                          Consumer<Point3f> positionValidator, PositionExtent positionExtent) {
        this.positionValidator = Objects.requireNonNull(positionValidator, "validator cannot be null");
        this.positionExtent = positionExtent;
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
            counted(entityId, () -> entity.addLocation(spatialIndex));
        }
    }

    /**
     * Set once any entity has been given bounds or a collision shape, and never cleared: false means every entity
     * this manager has held is a point, so a caller that looks for boxes need not look at the entities.
     */
    private volatile boolean anyBounds;

    // Every entity given bounds or a collision shape, until it is removed. One whose shape was taken away stays.
    private final Set<ID> givenBounds = ConcurrentHashMap.newKeySet();

    /** Whether any entity may have bounds: false only when none ever was given bounds or a collision shape. */
    public boolean mayHaveBoundedEntities() {
        return anyBounds;
    }

    /**
     * Every entity that has bounds, and possibly some that no longer do; a live, unmodifiable view. A caller that
     * looks for boxes looks at these and need not look at the rest.
     */
    public Set<ID> entitiesGivenBounds() {
        return Collections.unmodifiableSet(givenBounds);
    }

    /**
     * Clear all entities
     */
    public void clear() {
        counted(null, () -> {
            try {
                if (!forgottenLocationListeners.isEmpty()) {
                    entities.forEach((entityId, entity) -> forgot(entityId, entity.getLocations()));
                }
            } finally {
                // Whatever a listener throws: an index has dropped its nodes by now
                if (positionExtent == null) {
                    empty();
                } else {
                    positionExtent.emptying(this::empty);
                }
                entityDynamics.clear();
            }
        });
    }

    private void empty() {
        synchronized (awayFromNodes) {
            entities.clear();
            awayFromNodes.clear();
            givenBounds.clear();
            foundByBounds.clear();
            spanLevels.clear();
            asked.clear();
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

    /**
     * {@link #markAwayFromNodes} for a box filed at {@code level} of which some part has no cell, so that a point of it
     * is looked up by its bounds too ({@link #foundByBoundsHolding}). The index filing the entity again or moving it
     * ends this, and so does its removal.
     */
    void markFoundByBounds(ID entityId, byte level) {
        recordBox(entityId, level);
        markAwayFromNodes(entityId);
    }

    /**
     * Look up a box filed coarser than {@code level} by its bounds too: its cells cover it, so queries reach it
     * through them and it is not away from the nodes, but a lookup at {@code level} or finer may name none of them.
     * Ends as {@link #markFoundByBounds} does.
     */
    void markCoarsened(ID entityId, byte level) {
        recordBox(entityId, level);
        changed(entityId);
    }

    private void recordBox(ID entityId, byte level) {
        synchronized (awayFromNodes) {
            var entity = entities.get(entityId);
            if (entity != null) {
                foundByBounds.put(entityId, level, entity.getBounds());
            }
        }
    }

    /** Whether any box is recorded with {@link #markFoundByBounds} or {@link #markCoarsened}. */
    boolean hasBoxesFoundByBounds() {
        return !foundByBounds.isEmpty();
    }

    /** The entities of {@link #markFoundByBounds}; a live, unmodifiable view. */
    Set<ID> recordedFoundByBounds() {
        return foundByBounds.ids();
    }

    /** The boxes of {@link #markFoundByBounds} that hold {@code point}, each with the level it was filed at. */
    List<BoxGrid.Box<ID>> foundByBoundsHolding(Point3f point) {
        return foundByBounds.holding(point);
    }

    /** Whether the spanning policy has taken up any entity. */
    boolean hasSpanned() {
        return !spanLevels.isEmpty();
    }

    /** Each entity the spanning policy took up, with the level it was spanned at. */
    void forEachSpanned(BiConsumer<? super ID, ? super Byte> action) {
        spanLevels.forEach(action);
    }

    /** Bring the record of boxes up to date with the entity's bounds, after they have been written. */
    private void rebox(ID entityId) {
        synchronized (awayFromNodes) {
            var entity = entities.get(entityId);
            if (entity != null) {
                foundByBounds.rebound(entityId, entity.getBounds());
            }
        }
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
    private final class Held implements Entity.PositionOwner<Key> {
        private final ID                   entityId;
        private final Entity<Key, Content> record;

        private Held(ID entityId, Entity<Key, Content> record) {
            this.entityId = entityId;
            this.record = record;
        }

        @Override
        public void recorded(Key location) {
            tell(recordedLocationListeners, location);
        }

        @Override
        public void forgot(Key location) {
            tell(forgottenLocationListeners, location);
        }

        /** Nothing is told of a record the manager has since dropped: its id may be another entity's by now. */
        private void tell(List<BiConsumer<ID, Key>> listeners, Key location) {
            if (!listeners.isEmpty() && entities.get(entityId) == record) {
                for (var listener : listeners) {
                    listener.accept(entityId, location);
                }
            }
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
     * Hear of each location this manager forgets while its node may still list the entity: by
     * {@link #removeEntityLocation}, {@link #clearEntityLocations}, {@link Entity#removeLocation},
     * {@link Entity#clearLocations}, a removal or {@link #clear}. Not told of those the index forgets after taking the
     * entity out of the nodes itself. The index keeps its nodes' lists itself: a node that still lists the entity after
     * this cannot be found by it again, to be told of a change of its bounds.
     */
    public void addForgottenLocationListener(BiConsumer<ID, Key> listener) {
        forgottenLocationListeners.add(Objects.requireNonNull(listener, "listener cannot be null"));
    }

    /** Hear of each location this manager records of an entity it holds, after it is recorded. */
    public void addRecordedLocationListener(BiConsumer<ID, Key> listener) {
        recordedLocationListeners.add(Objects.requireNonNull(listener, "listener cannot be null"));
    }

    /**
     * The index has taken the entity out of every node that lists it: forget its locations, with no node left to tell.
     */
    void leftNodes(ID entityId) {
        var entity = entities.get(entityId);
        if (entity != null) {
            entity.leftNodes();
            changed(entityId);
        }
    }

    private void forgot(ID entityId, Set<Key> locations) {
        for (var listener : forgottenLocationListeners) {
            for (var location : locations) {
                listener.accept(entityId, location);
            }
        }
    }

    /**
     * Call {@code listener} after every change to an entity, its position, bounds, collision shape or locations, with
     * the id of the entity, or {@code null} when all of them were cleared. It is called on the writing thread and must
     * not write to this manager. A listener that throws during one of the index's writes (insert, update, removal,
     * batch store, bulk-load finalisation, rebalance, tree build, {@code clear()} or {@code subdivide(Key)}) does not
     * stop that write: the failure reaches the caller once the write is complete, and the listeners after it are told
     * as usual. An {@code insertBatch} or {@code insertBatchWithSpanning} that fails this way is then taken
     * out again. During a write made directly through this manager it propagates at once.
     */
    public void addChangeListener(Consumer<ID> listener) {
        changeListeners.add(Objects.requireNonNull(listener, "listener cannot be null"));
    }

    /**
     * Call {@code listener} after a change to the bounds or the collision shape of an entity that is already held, with
     * the id of the entity. The index uses it to forget what its nodes hold of the old bounds. It is called on the
     * writing thread and must not write to this manager.
     */
    public void addBoundsListener(Consumer<ID> listener) {
        boundsListeners.add(Objects.requireNonNull(listener, "listener cannot be null"));
    }

    private void boundsChanged(ID entityId) {
        for (var listener : boundsListeners) {
            listener.accept(entityId);
        }
    }

    /** The bounds of a held entity have been written: tell of it. */
    private void boundsWritten(ID entityId) {
        counted(entityId, () -> {
            rebox(entityId);
            boundsChanged(entityId);
        });
    }

    /**
     * Make a write of an entity that tells listeners as it goes. The write stands whatever they throw, so it is counted
     * and the change listeners are told of it whatever they throw. The first failure is the one thrown; what a change
     * listener throws after it is suppressed in it.
     */
    private <T> T countedReturning(ID entityId, Supplier<T> write) {
        T result;
        try {
            result = write.get();
        } catch (RuntimeException | Error thrown) {
            try {
                changed(entityId);
            } catch (RuntimeException | Error later) {
                if (later != thrown) {
                    thrown.addSuppressed(later);
                }
            }
            throw thrown;
        }
        changed(entityId);
        return result;
    }

    /** {@link #countedReturning} for a write that answers nothing. */
    private void counted(ID entityId, Runnable write) {
        countedReturning(entityId, () -> {
            write.run();
            return null;
        });
    }

    /**
     * Hold back what change listeners throw on this thread until the returned hold is closed, which then throws the
     * first {@code Error} among the failures, or failing that the first failure, with the others suppressed in it. For a write that changes the entities and the nodes of an
     * index in several steps, each of which tells the listeners: a failure between two of them would leave the nodes
     * holding ids the entities do not record, or the other way round. Holds nest; the outermost one throws.
     */
    public ListenerFailureHold holdListenerFailures() {
        var hold = holds.get();
        hold.depth++;
        return hold;
    }

    private void changed(ID entityId) {
        modifications.incrementAndGet();
        for (var listener : changeListeners) {
            try {
                listener.accept(entityId);
            } catch (RuntimeException | Error e) {
                var hold = holds.get();
                if (hold.depth == 0) {
                    throw e;
                }
                hold.add(e);
            }
        }
    }

    /** See {@link #holdListenerFailures()}; to be closed by the thread that opened it. */
    public interface ListenerFailureHold extends AutoCloseable {
        @Override
        void close();

        /**
         * Close at the end of a block that threw {@code thrown}, or nothing for null: a failure held is added to it as
         * suppressed, unless it is that very one, which try-with-resources refuses to suppress; with nothing thrown it
         * is thrown.
         */
        default void closeAfter(Throwable thrown) {
            try {
                close();
            } catch (RuntimeException | Error held) {
                if (thrown == null) {
                    throw held;
                }
                if (held != thrown) {
                    thrown.addSuppressed(held);
                }
            }
        }
    }

    private static final class Hold implements ListenerFailureHold {
        private final List<Throwable> failures = new ArrayList<>();
        private       int             depth;

        /** A listener that throws one instance again and again is recorded once. */
        private void add(Throwable thrown) {
            if (failures.stream().noneMatch(failure -> failure == thrown)) {
                failures.add(thrown);
            }
        }

        @Override
        public void close() {
            if (--depth > 0 || failures.isEmpty()) {
                return;
            }
            var thrown = failures.stream().filter(Error.class::isInstance).findFirst().orElse(failures.get(0));
            failures.stream().filter(other -> other != thrown).forEach(thrown::addSuppressed);
            failures.clear();
            if (thrown instanceof Error error) {
                throw error;
            }
            throw (RuntimeException) thrown;
        }
    }

    // ===== Entity Retrieval =====

    /**
     * Clear all locations for an entity
     */
    public void clearEntityLocations(ID entityId) {
        var entity = entities.get(entityId);
        if (entity != null) {
            counted(entityId, entity::clearLocations);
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
        if (!filed && position != null) {
            positionValidator.accept(position);
        }
        if (bounds != null) {
            anyBounds = true;
            givenBounds.add(entityId);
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
                created.heldBy(new Held(entityId, created));
                entities.put(entityId, created);
            };
            if (positionExtent == null) {
                publish.run();
            } else {
                positionExtent.holding(publish);
            }
            // An insert of this id can have come between the look above and here, and recorded the box it gave
            rebox(entityId);
        } else {
            // The record and the position change together, under the monitor every writer of a position takes: an
            // index move comes before both or after both. A rewrite that finds the position it gives already there
            // leaves the record as it is; any other has not filed the entity where it puts it.
            synchronized (entity) {
                if (filed) {
                    awayFromNodes.remove(entityId);
                    foundByBounds.remove(entityId);
                } else if (!entity.getPosition().equals(position)) {
                    recordAway(entityId);
                }
                entity.writeManaged(position);
                if (bounds != null) {
                    entity.setBounds(bounds); // with the position: the two are one write to a reader of the monitor
                }
            }
        }
        if (!isNew && bounds != null) {
            boundsWritten(entityId);
        } else {
            changed(entityId);
        }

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
     * The content, position and bounds of an entity, or empty for an ID that is not held. They are read under the
     * entity's monitor, which every write of a position, bounds or shape takes, so no one write is seen half done,
     * and a caller that holds the monitor over several writes is not seen between them. Writes made one after another
     * without it, as a direct {@link #updateEntityPosition} and then {@link #setEntityBounds}, are separate states,
     * and the view can be of the one between them. An index's {@code getEntityView} also holds its read lock, which
     * keeps it out of the index's own moves.
     */
    public Optional<EntityView<Content>> getEntityView(ID entityId) {
        var entity = entities.get(entityId);
        if (entity == null) {
            return Optional.empty();
        }
        synchronized (entity) {
            return Optional.of(new EntityView<>(entity.getContent(), entity.getPosition(), entity.getBounds()));
        }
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

    /**
     * What a move of an entity with a collision shape keeps of its box, within an index or to another: a box given after
     * the shape, or none for one whose box was set to null. {@link KeptBox#SHAPES} for one that has no shape.
     */
    public KeptBox getKeptBox(ID entityId) {
        var entity = entities.get(entityId);
        return entity != null ? entity.keptBox() : KeptBox.SHAPES;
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
        // Refused before anything is counted: a change told of a null id says that every entity was cleared
        Objects.requireNonNull(entityId, "entityId cannot be null");
        return countedReturning(entityId, () -> {
            var removed = drop(entityId);
            var listener = entityResetListener;
            if (listener != null) {
                listener.accept(entityId);
            }
            return removed;
        });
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
        try {
            drop(entityId);
        } catch (Throwable t) { // a forgotten-location listener: the entity is out of the records by now
            log.warn("A listener failed while {} of a failed batch was removed: {}", entityId, t.toString());
        }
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
            givenBounds.remove(entityId);
            foundByBounds.remove(entityId);
            spanLevels.remove(entityId);
            asked.remove(entityId);
        }
        if (removed != null) {
            try {
                forgot(entityId, removed.getLocations());
            } finally {
                if (positionExtent != null) {
                    positionExtent.left(removed.getPosition());
                }
            }
        }
        return removed;
    }

    /**
     * What this manager records of a held entity besides its content: position, bounds, the nodes it is in, whether it
     * is away from them, the level it was spanned at and the level it is found by its bounds at, -1 for neither.
     */
    record Records<K>(Point3f position, EntityBounds bounds, Set<K> locations, boolean away, byte spanLevel,
                      byte boundsLevel, Asked asked) {
    }

    /** The level an index was asked to file an entity at, and whether it files the entity from the root. */
    record Asked(byte level, boolean fromRoot) {
    }

    /** The {@link Records} of an entity as they stand, or null for an id it does not hold. */
    Records<Key> recordsOf(ID entityId) {
        synchronized (awayFromNodes) {
            var entity = entities.get(entityId);
            return entity == null ? null : new Records<>(entity.getPosition(), entity.getBounds(),
                                                         Set.copyOf(entity.getLocations()),
                                                         awayFromNodes.contains(entityId), getSpanLevel(entityId),
                                                         foundByBounds.level(entityId), asked.get(entityId));
        }
    }

    /**
     * Put a held entity's records back as they were before a failed batch wrote it again; the index relists it in the
     * nodes of {@code records}. The listeners are told as for a discard: what one throws is logged.
     */
    void restoreEntity(ID entityId, Records<Key> records) {
        var entity = entities.get(entityId);
        if (entity == null) {
            return;
        }
        synchronized (entity) {
            entity.writeManaged(records.position());
            entity.setBounds(records.bounds());
        }
        // Quietly: the index has listed the entity in the nodes of records.locations() and no others, so no node is left
        // to hear of a location forgotten
        entity.leftNodes();
        for (var location : records.locations()) {
            try {
                entity.addLocation(location);
            } catch (Throwable t) { // a recorded-location listener: the location is recorded by now
                log.warn("A listener failed while {} of a failed batch was restored: {}", entityId, t.toString());
            }
        }
        synchronized (awayFromNodes) {
            if (entities.containsKey(entityId)) {
                if (records.away()) {
                    awayFromNodes.add(entityId);
                } else {
                    awayFromNodes.remove(entityId);
                }
                if (records.boundsLevel() < 0) {
                    foundByBounds.remove(entityId);
                } else {
                    foundByBounds.put(entityId, records.boundsLevel(), records.bounds());
                }
                setSpanLevel(entityId, records.spanLevel());
                if (records.asked() == null) {
                    asked.remove(entityId);
                } else {
                    asked.put(entityId, records.asked());
                }
            }
        }
        modifications.incrementAndGet();
        // The bounds were written back above without going through setEntityBounds
        for (var listener : boundsListeners) {
            tellDiscarded(listener, entityId);
        }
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
            counted(entityId, () -> entity.removeLocation(spatialIndex));
        }
    }

    /**
     * The level the entity was spanned at, or -1 for one that was not. A tree that is not split that deep around it
     * holds it coarser; a split spans it again, and a move to another tree takes the level along
     * ({@link #getFilingLevel}).
     */
    public byte getSpanLevel(ID entityId) {
        var level = spanLevels.get(entityId);
        return level != null ? level : -1;
    }

    /** Record the level the entity was spanned at; -1 for one the spanning policy did not take up. */
    void setSpanLevel(ID entityId, byte level) {
        // Under the lock a removal takes, so that no id without an entity is left here
        synchronized (awayFromNodes) {
            if (level < 0) {
                spanLevels.remove(entityId);
            } else if (entities.containsKey(entityId)) {
                spanLevels.put(entityId, level);
            }
        }
    }

    /**
     * The level the entity was last inserted or moved at by request, whatever cells hold it now: a box may be filed
     * coarser, and a split passes an entity down. An entity filed again for a change of its box is filed for this level.
     * One that no index filed by request answers with {@link #getFilingLevel}.
     */
    public byte getInsertLevel(ID entityId) {
        var record = asked.get(entityId);
        return record != null ? record.level() : getFilingLevel(entityId);
    }

    /**
     * Give an entity stored here by other than this index's own insert the level it was asked for: one moved here from
     * another index, or one a tree build stored.
     */
    public void adoptInsertLevel(ID entityId, byte level) {
        recordAsked(entityId, level, isFiledFromRoot(entityId));
    }

    /** Whether the entity is filed by the walk from the root ({@code AbstractSpatialIndex#insertFromRoot}). */
    boolean isFiledFromRoot(ID entityId) {
        var record = asked.get(entityId);
        return record != null && record.fromRoot();
    }

    /** See {@link #getInsertLevel}. Nothing is recorded for an id this manager does not hold. */
    void recordAsked(ID entityId, byte level, boolean fromRoot) {
        synchronized (awayFromNodes) {
            if (entities.containsKey(entityId)) {
                asked.put(entityId, new Asked(level, fromRoot));
            }
        }
    }

    /**
     * The deepest level to file the entity at when it moves: the one it was spanned at, else the coarsest it is held
     * at, or the root for an entity in no node.
     */
    public byte getFilingLevel(ID entityId) {
        var spanned = getSpanLevel(entityId);
        if (spanned >= 0) {
            return spanned;
        }
        return (byte) getEntityLocations(entityId).stream().mapToInt(SpatialKey::getLevel).min().orElse(0);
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
            if (bounds != null) {
                givenBounds.add(entityId);
            }
            entity.setBounds(bounds);
            boundsWritten(entityId);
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
            if (shape != null) {
                givenBounds.add(entityId);
            }
            entity.setCollisionShape(shape);
            boundsWritten(entityId);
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
     * The index is about to take the entity out of its nodes and file it again where it stands: the records of where it
     * was filed go, and filing it makes those that still apply.
     */
    void filingAgain(ID entityId) {
        synchronized (awayFromNodes) {
            awayFromNodes.remove(entityId);
            foundByBounds.remove(entityId);
        }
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
        if (away) {
            positionValidator.accept(newPosition);
        }
        synchronized (entity) {
            if (away) {
                recordAway(entityId);
            } else {
                awayFromNodes.remove(entityId);
                foundByBounds.remove(entityId);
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

    /** Give an entity the movement history it built up elsewhere. Nothing happens when there is no such entity. */
    public void adoptDynamics(ID entityId, EntityDynamics dynamics) {
        var entity = entities.get(entityId);
        if (entity != null) {
            entityDynamics.put(entityId, dynamics);
            entity.setDynamics(dynamics);
        }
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
