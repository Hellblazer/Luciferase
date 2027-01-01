package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.entity.EntityIdentifiers;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.entity.StringEntityIDGenerator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Manages entity lifecycle and spatial indexing via Tetree.
 * Notifies registered EntityChangeListeners on entity changes; they are called with the store's mutation lock held
 * (see {@link EntityChangeListener}).
 * <p>
 * Locking. Every change takes the store's mutation lock ({@link #getMutationLock}), the one a split, merge or
 * migration holds across its steps ({@link MutationLocks}). The spatial index is also behind a read-write lock that a
 * change holds for the length of one index operation (a move takes the entity out of the index and puts it back). The
 * reads that go through the index ({@link #kNearestNeighbors}, {@link #queryRange}, {@link #entityCount}) share that
 * lock with one another and wait only for an index operation in progress, never for a split or migration's whole
 * hold of the mutation lock. {@link #getAllEntityRecords} takes the mutation lock, so it does wait for a split or
 * migration in progress. {@link #hasEntity} and {@link #getEntities} read the id map and never wait.
 * <p>
 * Lazy index. A simulation moves every entity on every tick and may never search this index (the predator/prey grid
 * searches snapshots). So a move writes the entity's data and only notes that its index entry is out of date; the next
 * search ({@link #kNearestNeighbors}, {@link #queryRange}) first files the noted entities where they now are, in the order
 * they last moved. The data, not the index, is what every read of an entity by id returns. An add, a remove, and a move to
 * a position the index may refuse go to the index at once, so a refusal is thrown to the caller that caused it.
 *
 * @author hal.hildebrand
 */
public class BubbleEntityStore {

    private static final Logger log = LoggerFactory.getLogger(BubbleEntityStore.class);

    private final Map<String, StringEntityID> idMapping;  // Forward: String -> StringEntityID
    private final Map<StringEntityID, String> reverseMapping;  // Luciferase-gn3p: Reverse: StringEntityID -> String (O(1) lookup)
    private final Tetree<StringEntityID, BubbleEntityData> spatialIndex;
    /** What the store holds for each entity. The index may lag behind it, by the entities in {@link #moved}. */
    private final Map<StringEntityID, BubbleEntityData> data = new ConcurrentHashMap<>();
    /** The entities whose index entry is where they were before their last move, in the order they last moved. Under indexLock. */
    private final LinkedHashSet<StringEntityID> moved = new LinkedHashSet<>();
    private final byte spatialLevel;
    private final RealTimeController realTimeController;
    private final List<EntityChangeListener> listeners;
    // Serializes the structural mutation paths (add / remove / updatePosition)
    // so the get-remove-insert in updateEntityPosition cannot interleave with a
    // concurrent removeEntity and leave spatialIndex out of sync with the
    // id/reverse maps (the "zombie entity" race — Luciferase-0frcy.81).
    private final ReentrantLock mutationLock = new ReentrantLock();
    // Guards the spatial index and the id maps against readers for the length of one index change (a move takes the
    // entity out of the index and puts it back). Readers (kNearestNeighbors, queryRange, entityCount) share it, so
    // concurrent readers do not wait for one another; only a mutation's index window excludes them. A mutator takes
    // mutationLock first and this one second, a reader takes only this one, and no listener runs while it is held.
    private final ReentrantReadWriteLock indexLock = new ReentrantReadWriteLock();

    /**
     * Create an entity store with spatial indexing.
     *
     * @param spatialLevel       Tetree refinement level
     * @param realTimeController Real-time controller for simulation time
     */
    public BubbleEntityStore(byte spatialLevel, RealTimeController realTimeController) {
        this(spatialLevel, realTimeController, new Tetree<>(new StringEntityIDGenerator(), 10, spatialLevel));
    }

    /**
     * Create an entity store over a given spatial index. For tests that need an index which refuses an insert the
     * real one would take (the restore of an entity after a refused move); the index must be empty and built for
     * {@code spatialLevel}.
     */
    BubbleEntityStore(byte spatialLevel, RealTimeController realTimeController,
                      Tetree<StringEntityID, BubbleEntityData> spatialIndex) {
        this.spatialLevel = spatialLevel;
        this.realTimeController = realTimeController;
        this.idMapping = new ConcurrentHashMap<>();
        this.reverseMapping = new ConcurrentHashMap<>();  // Luciferase-gn3p: Bidirectional mapping
        this.spatialIndex = spatialIndex;
        this.listeners = new CopyOnWriteArrayList<>();
    }

    /**
     * Add an entity change listener.
     *
     * @param listener Listener to register
     */
    public void addEntityChangeListener(EntityChangeListener listener) {  // called with the mutation lock held
        listeners.add(listener);
    }

    /**
     * Add an entity to this store with default motion state: zero velocity, a type taken from the content when it
     * is an {@link EntityType} (otherwise none), and a sensing radius of zero. The entity's time stamp is the
     * simulation time now. Inserts into the spatial index and notifies listeners.
     * <p>
     * Luciferase-gn3p: Maintains bidirectional mapping (forward + reverse) atomically
     * for O(1) reverse lookup in queryRange() and kNearestNeighbors().
     *
     * @param entityId Entity identifier
     * @param position Entity position
     * @param content  Entity content
     * @throws IllegalArgumentException if the id is longer than {@link EntityIdentifiers#MAX_BYTES}, the position has
     *                                  a NaN, infinite or negative coordinate, or the spatial index
     *                                  refuses it; the store is unchanged, and an entity the store already holds under
     *                                  this id stays as it was (Luciferase-bh09s). If the index also refuses to take
     *                                  that held entry back, the entity is dropped, the listeners get
     *                                  {@code onEntityRemoved}, and the refusal is thrown with the restore failure
     *                                  suppressed
     */
    public void addEntity(String entityId, Point3f position, Object content) {
        EntityIdentifiers.requireFits(entityId); // a new entity: one that arrives comes by putRecord
        // Use simulation time instead of wall-clock time for determinism
        insert(new BubbleEntityRecord(entityId, position, content, realTimeController.getSimulationTime(),
                                      new Vector3f(), content instanceof EntityType t ? t : null, 0f));
    }

    /**
     * Put a whole record into this store: position, content, time stamp, velocity, type and sensing radius, as
     * given. This is how an entity arrives from another bubble ({@link #takeRecord} is the other half). Inserts
     * into the spatial index and notifies listeners, exactly as {@link #addEntity} does.
     *
     * @param record the record to store; its position and velocity are copied
     * @throws IllegalStateException if this store already holds an entity with the record's id. Ownership is
     *                               exclusive, so a second record for an id is a bug in the caller; it is
     *                               refused before anything is changed. ({@link #addEntity} does not check.)
     * @throws IllegalArgumentException if the record's position has a NaN, infinite or negative coordinate, or the
     *                                  spatial index refuses it; the store is unchanged
     */
    public void putRecord(BubbleEntityRecord record) {
        mutationLock.lock();
        try {
            if (idMapping.containsKey(record.id())) {
                throw new IllegalStateException("Entity " + record.id() + " is already in this store; a record cannot be put twice");
            }
            insert(record);
        } finally {
            mutationLock.unlock();
        }
    }

    private void insert(BubbleEntityRecord record) {
        mutationLock.lock();
        try {
            // Refuse a position the index would refuse (or, for NaN, would take) before any map is touched.
            requireIndexablePosition(record.position());
            var entityId = record.id();
            var internalId = new StringEntityID(entityId);

            var entityData = new BubbleEntityData(record.position(), record.content(), record.addedBucket(),
                                                  record.velocity(), record.type(), record.sensingRadius(),
                                                  record.memory());
            // The index goes first: if it refuses the position, the id maps are not written for a new id. Luciferase-bh09s.
            // addEntity does not check for a held id, so the entity this id already names is put back after a refusal.
            // If that restore fails as well, the index no longer holds the id, so the maps drop it and the listeners
            // are told it is gone: the store never holds an id the index lacks, at the price of losing that entity.
            RuntimeException failure = null;
            var dropped = false;
            indexLock.writeLock().lock();
            try {
                var prior = data.get(internalId);
                try {
                    spatialIndex.insert(internalId, record.position(), spatialLevel, entityData);
                } catch (RuntimeException refused) {
                    discardFromIndex(internalId, refused);
                    if (prior != null) {
                        try {
                            spatialIndex.insert(internalId, prior.position, spatialLevel, prior);
                        } catch (RuntimeException restoreFailed) {
                            refused.addSuppressed(restoreFailed);
                            dropAfterFailedRestore(entityId, internalId, refused);
                            dropped = true;
                        }
                    }
                    failure = refused;
                }
                // Whatever the index now holds under this id, it was filed just now
                moved.remove(internalId);
                if (failure == null) {
                    // Luciferase-gn3p: Maintain both forward and reverse mappings atomically
                    data.put(internalId, entityData);
                    idMapping.put(entityId, internalId);
                    reverseMapping.put(internalId, entityId);
                }
            } finally {
                indexLock.writeLock().unlock();
            }
            if (failure != null) {
                if (dropped) {
                    notifyDropped(entityId, failure);
                }
                throw failure;
            }

            // Notify listeners
            for (var listener : listeners) {
                listener.onEntityAdded(entityId, record.position());
            }
        } finally {
            mutationLock.unlock();
        }
    }

    /**
     * Refuse a position that cannot be indexed: a coordinate that is NaN, infinite or negative. The Tetree itself
     * refuses a negative coordinate but takes NaN, which would then reach the bounds tracker and every distance
     * computed from the entity (Luciferase-bh09s).
     */
    private static void requireIndexablePosition(Point3f position) {
        if (!Float.isFinite(position.x) || !Float.isFinite(position.y) || !Float.isFinite(position.z)) {
            throw new IllegalArgumentException("Entity position must be finite, got: " + position);
        }
        if (position.x < 0f || position.y < 0f || position.z < 0f) {
            throw new IllegalArgumentException("Entity position must not be negative, got: " + position);
        }
    }

    /**
     * The index refused an entity's new position and then refused to take the old entry back: it no longer holds
     * the id. Drop the id from both maps and tell the listeners, so the maps, the index, the bounds and the
     * listeners agree that the entity is gone. The caller still throws the original refusal, with the restore
     * failure suppressed on it.
     * <p>
     * If the index also refuses to take the id out, it keeps a record for an id the maps no longer hold: that is
     * logged at ERROR, once per drop, and the removal failure is suppressed on the thrown refusal.
     */
    private void dropAfterFailedRestore(String entityId, StringEntityID internalId, RuntimeException refused) {
        log.error("Entity {} was lost: the spatial index refused its new position and then its old one",
                  boundedId(entityId), refused);
        // The failed restore may itself have left a record behind in the index
        if (!discardFromIndex(internalId, refused)) {
            log.error("Entity {}: the spatial index could not remove its record, so it keeps a record the maps no longer hold",
                      boundedId(entityId));
        }
        idMapping.remove(entityId);
        reverseMapping.remove(internalId);
        data.remove(internalId);
        moved.remove(internalId);
    }

    /** Tell the listeners an entity was dropped by {@link #dropAfterFailedRestore}; called with no index lock held. */
    private void notifyDropped(String entityId, RuntimeException refused) {
        for (var listener : listeners) {
            try {
                listener.onEntityRemoved(entityId);
            } catch (RuntimeException listenerFailed) {
                refused.addSuppressed(listenerFailed);
            }
        }
    }

    /**
     * Take an entity the index may have half-registered out of the index after the index refused it. The index
     * records the entity before it places it, so a refused position can leave a record behind.
     */
    private boolean discardFromIndex(StringEntityID internalId, RuntimeException refusal) {
        try {
            spatialIndex.removeEntity(internalId);
            return true;
        } catch (RuntimeException cleanupFailure) {
            refusal.addSuppressed(cleanupFailure);
            return false;
        }
    }

    /** An id as a log line shows it: at most 64 characters, so a long id cannot flood the log. */
    private static String boundedId(String entityId) {
        return entityId.length() <= 64 ? entityId : entityId.substring(0, 64) + "...";
    }

    /**
     * Remove an entity and return its whole record, or {@code null} if this store does not hold it. The removal
     * is {@link #removeEntity}'s: from the spatial index first, then both maps, then listeners.
     *
     * @param entityId the entity to take
     * @return the record as it was stored, or {@code null}
     */
    public BubbleEntityRecord takeRecord(String entityId) {
        mutationLock.lock();
        try {
            var internalId = idMapping.get(entityId);
            if (internalId == null) {
                return null;
            }
            var held = data.get(internalId);
            var record = held == null ? null : toRecord(entityId, held);
            removeEntity(entityId);
            return record;
        } finally {
            mutationLock.unlock();
        }
    }

    /**
     * Remove an entity from this store.
     * Removes from spatial index and notifies listeners.
     * <p>
     * THREAD-SAFETY: Removes from spatial index BEFORE maps to ensure
     * getAllEntityRecords() never sees inconsistent state during concurrent access.
     * <p>
     * Luciferase-gn3p: Maintains bidirectional mapping by removing from both maps.
     *
     * @param entityId Entity to remove
     */
    public void removeEntity(String entityId) {
        mutationLock.lock();
        try {
            var internalId = idMapping.get(entityId);
            if (internalId != null) {
                // CRITICAL: Remove from spatial index FIRST
                // This ensures getAllEntityRecords() won't return partial/inconsistent results
                // if queried concurrently during removal
                indexLock.writeLock().lock();
                try {
                    spatialIndex.removeEntity(internalId);

                    // Luciferase-gn3p: Remove from both mappings atomically (forward + reverse)
                    idMapping.remove(entityId);
                    reverseMapping.remove(internalId);
                    data.remove(internalId);
                    moved.remove(internalId);
                } finally {
                    indexLock.writeLock().unlock();
                }

                // Notify listeners
                for (var listener : listeners) {
                    listener.onEntityRemoved(entityId);
                }
            }
        } finally {
            mutationLock.unlock();
        }
    }

    /**
     * Update an entity's position and keep its velocity, type and sensing radius, and notify listeners. The spatial index
     * follows at the next search (see the class comment).
     *
     * @param entityId    Entity to update
     * @param newPosition New position
     */
    public void updateEntityPosition(String entityId, Point3f newPosition) {
        updateEntityPosition(entityId, newPosition, null);
    }

    /**
     * Update an entity's position and velocity and keep its type and sensing radius. The index work is the same
     * as for the position alone.
     *
     * @param entityId    Entity to update
     * @param newPosition New position
     * @param newVelocity New velocity, or {@code null} to keep the current one
     * @throws IllegalArgumentException if the new position has a NaN, infinite or negative coordinate, or the spatial
     *                                  index refuses it. The entity stays at its old position with its old velocity
     *                                  and no listener is told (Luciferase-bh09s). If the index also refuses to take the old entry
     *                                  back, the entity is dropped, the listeners get {@code onEntityRemoved}, and the
     *                                  refusal is thrown with the restore failure suppressed.
     */
    public void updateEntityPosition(String entityId, Point3f newPosition, Vector3f newVelocity) {
        updateEntityPosition(entityId, newPosition, newVelocity, null);
    }

    /**
     * As {@link #updateEntityPosition(String, Point3f, Vector3f)}, replacing what the entity remembers in the same
     * write.
     *
     * @param newMemory what the entity remembers from now, or {@code null} to keep what it has
     */
    public void updateEntityPosition(String entityId, Point3f newPosition, Vector3f newVelocity,
                                     BehaviourMemory newMemory) {
        mutationLock.lock();
        try {
            var internalId = idMapping.get(entityId);
            if (internalId == null) {
                return;
            }
            // Get existing entity data
            var oldData = data.get(internalId);
            if (oldData != null) {
                var oldPosition = oldData.position;

                // Validate before the old entry is removed: a refused move must leave the entity where it was.
                requireIndexablePosition(newPosition);

                // BubbleEntityData is an immutable record, so the new data is a new record
                var newData = new BubbleEntityData(newPosition, oldData.content, oldData.addedBucket,
                                                   newVelocity != null ? newVelocity : oldData.velocity,
                                                   oldData.type, oldData.sensingRadius,
                                                   newMemory != null ? newMemory : oldData.memory);

                if (indexTakes(newPosition)) {
                    indexLock.writeLock().lock();
                    try {
                        data.put(internalId, newData);
                        if (!newData.position.equals(oldPosition)) {
                            // Last in the order, whether or not it was noted before
                            moved.remove(internalId);
                            moved.add(internalId);
                        }
                    } finally {
                        indexLock.writeLock().unlock();
                    }
                    notifyMoved(entityId, oldPosition, newPosition);
                    return;
                }

                // Remove old entity and re-add it; if the index refuses the new position for a reason the check above
                // does not know (a coordinate beyond its range), put the old entry back before rethrowing
                RuntimeException failure = null;
                var dropped = false;
                indexLock.writeLock().lock();
                try {
                    moved.remove(internalId);
                    spatialIndex.removeEntity(internalId);
                    try {
                        spatialIndex.insert(internalId, newPosition, spatialLevel, newData);
                        data.put(internalId, newData);
                    } catch (RuntimeException refused) {
                        discardFromIndex(internalId, refused);
                        try {
                            spatialIndex.insert(internalId, oldData.position, spatialLevel, oldData);
                        } catch (RuntimeException restoreFailed) {
                            refused.addSuppressed(restoreFailed);
                            dropAfterFailedRestore(entityId, internalId, refused);
                            dropped = true;
                        }
                        failure = refused;
                    }
                } finally {
                    indexLock.writeLock().unlock();
                }
                if (failure != null) {
                    if (dropped) {
                        notifyDropped(entityId, failure);
                    }
                    throw failure;
                }

                notifyMoved(entityId, oldPosition, newPosition);
            }
        } finally {
            mutationLock.unlock();
        }
    }

    private void notifyMoved(String entityId, Point3f oldPosition, Point3f newPosition) {
        for (var listener : listeners) {
            listener.onEntityMoved(entityId, oldPosition, newPosition);
        }
    }

    /** Whether {@code position}, which is finite and not negative, is in the index's domain, so that filing it can wait. */
    private static boolean indexTakes(Point3f position) {
        return position.x <= Constants.MAX_COORD && position.y <= Constants.MAX_COORD && position.z <= Constants.MAX_COORD;
    }

    /**
     * Files the entities that moved since the last search where they now are. Called with the write lock held. An entity
     * leaves {@link #moved} only once the index holds it where it is, so one the index refuses, which {@link #indexTakes}
     * rules out, is refused again by the next search and never silently missing from an answer.
     */
    private void fileMoved() {
        for (var it = moved.iterator(); it.hasNext(); ) {
            var internalId = it.next();
            var held = data.get(internalId);
            spatialIndex.removeEntity(internalId);
            spatialIndex.insert(internalId, held.position, spatialLevel, held);
            it.remove();
        }
    }

    /** Takes the read lock with the index up to date: no entity is noted as moved while the caller holds it. */
    private void lockForSearch() {
        indexLock.readLock().lock();
        if (moved.isEmpty()) {
            return;
        }
        // A read lock cannot be upgraded. Take the write lock, file, and step down to the read lock without letting go.
        indexLock.readLock().unlock();
        indexLock.writeLock().lock();
        try {
            fileMoved();
            indexLock.readLock().lock();
        } finally {
            indexLock.writeLock().unlock();
        }
    }

    /** What {@code entityId} remembers from its last decision, or {@code null} when this store does not hold it. */
    public BehaviourMemory memoryOf(String entityId) {
        mutationLock.lock();
        try {
            var internalId = idMapping.get(entityId);
            var held = internalId == null ? null : data.get(internalId);
            return held == null ? null : held.memory;
        } finally {
            mutationLock.unlock();
        }
    }

    /** Replaces what {@code entityId} remembers, leaving it where it is; nothing when this store does not hold it. */
    public void remember(String entityId, BehaviourMemory memory) {
        mutationLock.lock();
        try {
            var internalId = idMapping.get(entityId);
            var held = internalId == null ? null : data.get(internalId);
            if (held != null) {
                updateEntityPosition(entityId, held.position, null, memory);
            }
        } finally {
            mutationLock.unlock();
        }
    }

    /**
     * Expose the mutation lock for cross-store atomic sequences (e.g. cross-bubble migration).
     * Callers must acquire multiple locks in a consistent order to avoid deadlock.
     *
     * @return the ReentrantLock that serializes add/remove/update on this store
     */
    public ReentrantLock getMutationLock() {
        return mutationLock;
    }

    /**
     * Get the number of entities in this store.
     *
     * @return Entity count
     */
    public int entityCount() {
        indexLock.readLock().lock();
        try {
            return spatialIndex.entityCount();
        } finally {
            indexLock.readLock().unlock();
        }
    }

    /**
     * Whether this store holds {@code entityId}: the answer {@code getEntities().contains(entityId)} gives, without copying the set.
     *
     * @param entityId the entity id
     * @return true when the store holds the id
     */
    public boolean hasEntity(String entityId) {
        return idMapping.containsKey(entityId);
    }

    /**
     * Get all entity IDs in this store.
     *
     * @return Set of entity IDs
     */
    public Set<String> getEntities() {
        return new HashSet<>(idMapping.keySet());
    }

    /**
     * Get all entities with their data (position, content, bucket).
     * Holds the mutation lock so the snapshot is consistent: no entity is
     * concurrently added, removed, or position-updated mid-iteration.
     * Re-entrant: callers that already hold the lock (e.g. migration) do not deadlock.
     *
     * @return List of all entity records
     */
    public List<BubbleEntityRecord> getAllEntityRecords() {
        mutationLock.lock();
        try {
            var results = new ArrayList<BubbleEntityRecord>();
            for (var entry : idMapping.entrySet()) {
                var originalId = entry.getKey();
                var internalId = entry.getValue();
                var held = data.get(internalId);
                if (held != null) {
                    results.add(toRecord(originalId, held));
                }
            }
            return results;
        } finally {
            mutationLock.unlock();
        }
    }

    /**
     * Query entities within a radius of a center point.
     *
     * @param center Center point
     * @param radius Search radius
     * @return List of entities within radius
     */
    public List<BubbleEntityRecord> queryRange(Point3f center, float radius) {
        // Validate radius
        if (radius <= 0) {
            throw new IllegalArgumentException("Radius must be positive: " + radius);
        }
        // Under the index lock (shared with other readers): a refused move takes the entity out of the index and puts
        // it back, and a reader between the two would miss it
        lockForSearch();
        try {
            return queryRangeLocked(center, radius);
        } finally {
            indexLock.readLock().unlock();
        }
    }

    private List<BubbleEntityRecord> queryRangeLocked(Point3f center, float radius) {

        // Create bounding cube for sphere (origin at sphere's min corner, extent = 2*radius)
        // Clamp to positive coordinates since Tetree requires positive coordinate space
        float minX = Math.max(0, center.x - radius);
        float minY = Math.max(0, center.y - radius);
        float minZ = Math.max(0, center.z - radius);

        // Compute extent that covers the query sphere (accounting for clamping)
        float maxX = center.x + radius;
        float maxY = center.y + radius;
        float maxZ = center.z + radius;
        float extent = Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ));

        // Early return if extent is non-positive (query entirely out of bounds)
        if (extent <= 0) {
            return List.of();
        }

        var cube = new Spatial.Cube(minX, minY, minZ, extent);

        var entityIds = spatialIndex.entitiesInRegion(cube);

        // Filter to actual sphere (entitiesInRegion returns cube, we need sphere)
        var results = new ArrayList<BubbleEntityRecord>();
        for (var entityId : entityIds) {
            var held = data.get(entityId);
            if (held != null) {
                // Distance check for sphere
                float dx = held.position.x - center.x;
                float dy = held.position.y - center.y;
                float dz = held.position.z - center.z;
                float distSq = dx * dx + dy * dy + dz * dz;

                if (distSq <= radius * radius) {
                    // Find the original String ID
                    var originalId = findOriginalId(entityId);
                    if (originalId != null) {
                        results.add(toRecord(originalId, held));
                    }
                }
            }
        }

        return results;
    }

    /**
     * Find k nearest neighbors to a query point.
     *
     * @param query Query point
     * @param k     Number of neighbors
     * @return List of k nearest entities
     */
    public List<BubbleEntityRecord> kNearestNeighbors(Point3f query, int k) {
        // Under the index lock, as queryRange is: no read between the take and the restore of a refused move
        lockForSearch();
        try {
            return kNearestNeighborsLocked(query, k);
        } finally {
            indexLock.readLock().unlock();
        }
    }

    private List<BubbleEntityRecord> kNearestNeighborsLocked(Point3f query, int k) {
        // Use unbounded search (maxDistance = Float.MAX_VALUE)
        var entityIds = spatialIndex.kNearestNeighbors(query, k, Float.MAX_VALUE);

        var results = new ArrayList<BubbleEntityRecord>();
        for (var entityId : entityIds) {
            var held = data.get(entityId);
            if (held != null) {
                var originalId = findOriginalId(entityId);
                if (originalId != null) {
                    results.add(toRecord(originalId, held));
                }
            }
        }

        return results;
    }

    /**
     * Find original String ID from internal EntityID (Luciferase-gn3p).
     * <p>
     * Optimized from O(n) linear scan to O(1) HashMap lookup using reverse mapping.
     * This improves queryRange() and kNearestNeighbors() from O(n*k) to O(k) where:
     * - n = total entities in store
     * - k = number of results (radius search or k neighbors)
     * <p>
     * Performance impact (n=10K, k=100):
     * - Before: 10,000 × 100 = 1,000,000 comparisons
     * - After: 100 HashMap lookups
     * - Theoretical improvement: 10,000x fewer comparisons
     * - Measured improvement: ~10-100x (accounting for HashMap overhead, cache effects)
     *
     * @param internalId Internal entity ID to look up
     * @return Original String ID, or null if not found
     */
    private String findOriginalId(StringEntityID internalId) {
        return reverseMapping.get(internalId);  // O(1) HashMap lookup
    }

    private static BubbleEntityRecord toRecord(String id, BubbleEntityData data) {
        return new BubbleEntityRecord(id, data.position, data.content, data.addedBucket, data.velocity, data.type,
                                      data.sensingRadius, data.memory);
    }

    /**
     * Internal entity data storage.
     * <p>
     * Point3f and Vector3f are mutable: the compact constructor defensively copies the caller's
     * position and velocity so later mutation of the originals cannot corrupt stored state
     * (Luciferase-7wzml.189).
     */
    record BubbleEntityData(Point3f position, Object content, long addedBucket, Vector3f velocity,
                                    EntityType type, float sensingRadius, BehaviourMemory memory) {
        BubbleEntityData {
            // Defensive copy on store — prevents caller aliasing/mutation hazard.
            position = new Point3f(position);
            velocity = new Vector3f(velocity);
        }
    }

    /**
     * Entity record: everything the store holds for one entity. It is what a query returns and what moves
     * between bubbles whole ({@link #takeRecord}, {@link #putRecord}).
     * <p>
     * Point3f and Vector3f are mutable: the compact constructor defensively copies the position and velocity
     * so callers who mutate the returned record cannot corrupt the internal BubbleEntityData
     * (Luciferase-7wzml.189).
     *
     * @param id            entity id
     * @param position      position
     * @param content       content (the demo stores the entity's {@link EntityType})
     * @param addedBucket   simulation time the entity was first added, kept when it moves between bubbles
     * @param velocity      velocity; zero for an entity added without one
     * @param type          entity type, or {@code null} when none is known
     * @param sensingRadius the largest distance at which another entity can change this entity's next move; zero
     *                      for an entity that senses its own bubble only
     * @param memory        what the entity's behaviour carries between ticks; {@code null} is
     *                      {@link BehaviourMemory#NONE}
     */
    public record BubbleEntityRecord(String id, Point3f position, Object content, long addedBucket, Vector3f velocity,
                                     EntityType type, float sensingRadius, BehaviourMemory memory) {
        public BubbleEntityRecord {
            if (!(sensingRadius >= 0f)) {
                throw new IllegalArgumentException("sensingRadius must be zero or positive, got " + sensingRadius);
            }
            // Defensive copy on expose — callers mutating the returned position or velocity
            // must not be able to corrupt the stored entity state.
            position = new Point3f(position);
            velocity = velocity == null ? new Vector3f() : new Vector3f(velocity);
            memory = memory == null ? BehaviourMemory.NONE : memory;
        }

        /** A record that remembers nothing. */
        public BubbleEntityRecord(String id, Point3f position, Object content, long addedBucket, Vector3f velocity,
                                  EntityType type, float sensingRadius) {
            this(id, position, content, addedBucket, velocity, type, sensingRadius, BehaviourMemory.NONE);
        }

        /** A record with zero velocity, no type and a sensing radius of zero. */
        public BubbleEntityRecord(String id, Point3f position, Object content, long addedBucket) {
            this(id, position, content, addedBucket, new Vector3f(), content instanceof EntityType t ? t : null, 0f);
        }
    }
}
