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

import com.hellblazer.luciferase.lucien.internal.TimingClocks;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.BulkOperationProcessor;
import com.hellblazer.luciferase.lucien.LevelSelector;
import com.hellblazer.luciferase.lucien.ParallelBulkOperations;
import com.hellblazer.luciferase.lucien.SpatialIndexCore;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.SpatialNodeImpl;
import com.hellblazer.luciferase.lucien.internal.ObjectPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The entity-lifecycle feature object for a spatial index (RDR-008 P6 — the final phase).
 *
 * <p>Owns the broadest cluster — insertions (single and bulk, with and without spanning, sequential and parallel),
 * removals (single and parallel), updates (single and parallel; carries the P1 DSOC seam), the entity-introspection
 * accessors (contains/count/get/position/bounds/span-count/clear/lookup), and the spanning policy dispatch. Of all
 * six clusters this one touches the most nucleus fields (spatialIndex, lock, spatialVersion, entityManager,
 * entityCache) and a great deal of facade-internal infrastructure (bulk config/processor/builder, parallel
 * operations, node pool, deferred-subdivision manager, the DSOC controller, the auto-balance + ghost-update
 * hooks) — so it is the only feature object that takes both an {@link EntityLifecycleGeometry} callback (the
 * subclass-overridden geometry/topology hooks) and an {@link EntityLifecycleHost} interface (the facade-internal
 * infrastructure). The host interface is the principled middle ground (RDR-008 P3 refinement applied broadly):
 * narrower than handing this object the concrete {@code AbstractSpatialIndex} as GhostCoordinator did in P2, and
 * still keeps the facade implementation hidden behind a named seam.
 *
 * <h2>Invariants preserved verbatim from the pre-extraction facade</h2>
 *
 * <ul>
 *     <li><b>spatialVersion bump under the write-lock.</b> {@link #insert}, {@link #removeEntity} and
 *     {@link #updateEntity} increment {@link SpatialIndexCore#spatialVersion()} <em>inside</em> the write-lock
 *     try/finally. The k-NN cache does not read it: it goes by
 *     {@link com.hellblazer.luciferase.lucien.entity.EntityManager#modificationCount()}, which every write to an entity
 *     advances, batch operations, rebuild and clear included.</li>
 *     <li><b>P1 DSOC seam in {@link #updateEntity}.</b> The two callbacks
 *     ({@code dsoc.tryDeferUpdate(entityId, newPosition, level)} early-return and {@code dsoc.markVisibleOnUpdate(entityId)}
 *     post-update) survive verbatim — the DSOC controller is read from {@link EntityLifecycleHost#dsocController()}
 *     at call time so a concurrent {@code enableDSOC} is observed via the host's volatile field.</li>
 *     <li><b>Tetree.insertBatch is unaffected.</b> {@link #insertBatch} keeps the public entry point structure;
 *     the Tetree subclass's {@code insertBatch} override toggles its private flag then calls {@code super.insertBatch}
 *     — that {@code super} resolves to the facade's delegator into this method, identical to the pre-extraction
 *     dispatch.</li>
 *     <li><b>Region/range queries and stream accessors stay in the facade.</b> RDR-008 §Decision item 1 locks
 *     {@code entitiesInRegion}, {@code spatialRangeQuery}, {@code getSpatialIndexRange}, {@code leafStream},
 *     {@code levelStream}, {@code nodeStream}, and {@code nodes()} as facade-resident; this feature object does
 *     NOT carry them.</li>
 * </ul>
 *
 * @param <Key>     the spatial key type
 * @param <ID>      the entity identifier type
 * @param <Content> the entity content type
 * @author hal.hildebrand
 */
public final class EntityLifecycleManager<Key extends SpatialKey<Key>, ID extends EntityID, Content> {

    private static final Logger log = LoggerFactory.getLogger(EntityLifecycleManager.class);

    private final SpatialIndexCore<Key, ID, Content>          core;
    private final EntityLifecycleGeometry<Key, ID, Content>   callback;
    private final EntityLifecycleHost<Key, ID, Content>       host;
    private final Clock                                       clock;

    /**
     * Construct the entity-lifecycle manager. References are stored only — the constructor does not invoke any
     * method on {@code core}, {@code callback}, or {@code host}, so it is safe to construct from inside the
     * facade ctor before the facade is fully initialized (the this-escape invariant documented on
     * {@code AbstractSpatialIndex}).
     */
    public EntityLifecycleManager(SpatialIndexCore<Key, ID, Content> core,
                                  EntityLifecycleGeometry<Key, ID, Content> callback,
                                  EntityLifecycleHost<Key, ID, Content> host) {
        this(core, callback, host, Clock.system());
    }

    /**
     * As {@link #EntityLifecycleManager(SpatialIndexCore, EntityLifecycleGeometry, EntityLifecycleHost)}, with the time
     * source for the bulk-insert rates the manager logs.
     */
    public EntityLifecycleManager(SpatialIndexCore<Key, ID, Content> core,
                                  EntityLifecycleGeometry<Key, ID, Content> callback,
                                  EntityLifecycleHost<Key, ID, Content> host, Clock clock) {
        this.clock = TimingClocks.requireTiming(clock);
        this.core = core;
        this.callback = callback;
        this.host = host;
    }

    // ===== Read-only entity accessors =====

    /** Whether the entity is currently in the index. Read-locked for consistency with concurrent mutations. */
    public boolean containsEntity(ID entityId) {
        core.lock().readLock().lock();
        try {
            return core.entityManager().containsEntity(entityId);
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** Total entity count. Read-locked for a coherent snapshot across concurrent mutations. */
    public int entityCount() {
        core.lock().readLock().lock();
        try {
            return core.entityManager().getEntityCount();
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** Batch content retrieval — read-locked so all retrievals share one snapshot. */
    public List<Content> getEntities(List<ID> entityIds) {
        core.lock().readLock().lock();
        try {
            return core.entityManager().getEntitiesContent(entityIds);
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** Snapshot of every entity's current position, read-locked. */
    public Map<ID, Point3f> getEntitiesWithPositions() {
        core.lock().readLock().lock();
        try {
            return core.entityManager().getEntitiesWithPositions();
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** Read-locked content lookup by ID. */
    public Content getEntity(ID entityId) {
        core.lock().readLock().lock();
        try {
            return core.entityManager().getEntityContent(entityId);
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** Cached + read-locked bounds lookup; populates the entity cache on a miss. */
    public EntityBounds getEntityBounds(ID entityId) {
        core.lock().readLock().lock();
        try {
            // Check cache first
            var cachedBounds = core.entityCache().getBounds(entityId);
            if (cachedBounds != null) {
                return cachedBounds;
            }

            // Cache miss - get from entity manager
            var readAt = core.entityManager().modificationCount();
            var bounds = core.entityManager().getEntityBounds(entityId);
            if (bounds != null) {
                // Update cache
                var position = core.entityManager().getEntityPosition(entityId);
                core.entityCache().putUnlessChanged(entityId, position, bounds,
                                                    core.entityManager()::modificationCount, readAt);
            }
            return bounds;
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /**
     * Cached + read-locked position lookup; populates the entity cache on a miss. The point returned is the caller's
     * own copy.
     */
    public Point3f getEntityPosition(ID entityId) {
        core.lock().readLock().lock();
        try {
            // Check cache first
            var cachedPosition = core.entityCache().getPosition(entityId);
            if (cachedPosition != null) {
                return new Point3f(cachedPosition);
            }

            // Cache miss - get from entity manager
            var readAt = core.entityManager().modificationCount();
            var position = core.entityManager().getEntityPosition(entityId);
            if (position != null) {
                // Update cache
                var bounds = core.entityManager().getEntityBounds(entityId);
                core.entityCache().putUnlessChanged(entityId, position, bounds,
                                                    core.entityManager()::modificationCount, readAt);
            }
            return position == null ? null : new Point3f(position);
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /** Number of nodes the entity spans (one for point entities, possibly many for spanning entities). */
    public int getEntitySpanCount(ID entityId) {
        core.lock().readLock().lock();
        try {
            return core.entityManager().getEntitySpanCount(entityId);
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /**
     * Point-precise + level-precise entity lookup. Recurses to deeper levels when the addressed node has been
     * subdivided (matches the pre-extraction facade behavior — uses the subclass-overridden
     * {@link EntityLifecycleGeometry#hasChildren} to decide).
     */
    public List<ID> lookup(Point3f position, byte level) {
        callback.validateSpatialConstraints(position);

        core.lock().readLock().lock();
        try {
            var spatialIndex = callback.calculateSpatialIndex(position, level);
            var node = core.spatialIndex().get(spatialIndex);

            if (node == null) {
                return Collections.emptyList();
            }

            // If the node has been subdivided, look in child nodes
            if (callback.hasChildren(spatialIndex) || node.isEmpty()) {
                var childLevel = (byte) (level + 1);
                if (childLevel <= host.maxDepth()) {
                    return lookup(position, childLevel);
                }
            }

            return new ArrayList<>(node.getEntityIds());
        } finally {
            core.lock().readLock().unlock();
        }
    }

    // ===== Insertion =====

    /** Auto-id insert at the given level + content (no bounds). */
    public ID insert(Point3f position, byte level, Content content) {
        core.lock().writeLock().lock();
        try {
            var entityId = core.entityManager().generateEntityId();
            insert(entityId, position, level, content);
            return entityId;
        } finally {
            core.lock().writeLock().unlock();
        }
    }

    /** Explicit-id insert at the given level + content (no bounds). */
    public void insert(ID entityId, Point3f position, byte level, Content content) {
        core.lock().writeLock().lock();
        try {
            insert(entityId, position, level, content, null);
        } finally {
            core.lock().writeLock().unlock();
        }
    }

    /**
     * Explicit-id insert with optional bounds — dispatches to spanning when both bounds and the spanning policy
     * are present, otherwise single-node insertion. Increments {@link SpatialIndexCore#spatialVersion()} under
     * the write lock.
     */
    public void insert(ID entityId, Point3f position, byte level, Content content, EntityBounds bounds) {
        core.lock().writeLock().lock();
        try {
            // Validate spatial constraints
            callback.validateSpatialConstraints(position);

            var before = core.entityManager().containsEntity(entityId) ? prior(entityId) : null;
            var filed = false;
            try {
                // What a change listener throws is thrown once the entity is filed
                core.entityManager().holdingListenerFailures(() -> file(entityId, position, level, content, bounds));
                filed = true;
            } finally {
                // Whatever threw, a listener or a box the index rejects, the index is as it was: a new id is gone,
                // and one it held is where it was, with its velocity history and any deferred move
                if (!filed && core.entityManager().containsEntity(entityId)) {
                    undoBatch(List.of(entityId), before == null ? Map.of() : Map.of(entityId, before));
                }
            }
        } finally {
            core.lock().writeLock().unlock();
        }
    }

    private void file(ID entityId, Point3f position, byte level, Content content, EntityBounds bounds) {
        // Create or update entity
        core.entityManager().fileEntity(entityId, content, position, bounds);

        // If spanning is enabled and entity has bounds, check for spanning
        if (host.spanningPolicy().isSpanningEnabled() && bounds != null) {
            // Use advanced spanning logic
            if (shouldSpanEntity(bounds, level)) {
                insertWithAdvancedSpanning(entityId, bounds, level);
                recordIfAwayFromNodes(entityId, position);
            } else {
                // Standard single-node insertion even with bounds
                insertAtPosition(entityId, position, level);
            }
        } else {
            // Standard single-node insertion
            insertAtPosition(entityId, position, level);
        }

        core.spatialVersion().incrementAndGet();
    }

    /**
     * Bulk insert with full {@link EntityData} records (handles both bounded and unbounded). Routes through
     * single-insert for small batches; for batches at/above {@link com.hellblazer.luciferase.lucien.BulkOperationConfig#getBatchSize()}
     * it flips bulk-loading on, drives the inserts, and flushes via {@code finalizeBulkLoading}. It does not roll back
     * the list: on a throw the entries before the failing one stay stored, and the failing one is not stored, or keeps
     * what it was before. Inserting the same list again completes it.
     */
    public void insertAll(List<EntityData<ID, Content>> entities) {
        if (entities == null || entities.isEmpty()) {
            return;
        }

        // Use bulk mode if enough entities
        if (entities.size() >= host.bulkConfig().getBatchSize()) {
            host.enableBulkLoading();
            try {
                for (var data : entities) {
                    if (data.bounds() != null) {
                        insert(data.id(), data.position(), data.level(), data.content(), data.bounds());
                    } else {
                        insert(data.id(), data.position(), data.level(), data.content());
                    }
                }
            } finally {
                host.finalizeBulkLoading();
            }
        } else {
            // Insert individually for small batches
            for (var data : entities) {
                if (data.bounds() != null) {
                    insert(data.id(), data.position(), data.level(), data.content(), data.bounds());
                } else {
                    insert(data.id(), data.position(), data.level(), data.content());
                }
            }
        }
    }

    /**
     * Bulk position+content batch insert. Uses the stack-based tree builder for sufficiently large batches,
     * otherwise the bulk-processor's group/direct strategy. Triggers ghost updates on completion. A batch that throws,
     * in the storing or in the ghost update after it, stores nothing: what it had stored is taken out again.
     */
    public List<ID> insertBatch(List<Point3f> positions, List<Content> contents, byte level) {
        validateBatchInputs(positions, contents);
        if (positions.isEmpty()) {
            return Collections.emptyList();
        }

        var effectiveLevel = determineBatchInsertionLevel(positions, level);
        var startTime = clock.nanoTime();
        var insertedIds = ObjectPools.<ID>borrowArrayList(positions.size()); // every id the batch may have stored
        try {
            var stackBuilt = new ArrayList<ID>();
            var stack = new boolean[1];
            storeAllOrNothing(() -> {
                // Check if we should use stack-based builder for this bulk operation
                if (shouldUseStackBasedBuilder(positions.size())) {
                    stack[0] = true;
                    stackBuilt.addAll(performStackBasedBulkInsert(positions, contents, effectiveLevel,
                                                                  insertedIds::add));
                    return;
                }
                inBulkMode(() -> {
                    // Preprocess entities with spatial optimization
                    var mortonEntities = preprocessBatchEntities(positions, contents, effectiveLevel);

                    // Insert entities using appropriate strategy
                    if (positions.size() > host.bulkConfig().getBatchSize()) {
                        insertGroupedEntities(mortonEntities, effectiveLevel, insertedIds);
                    } else {
                        insertDirectEntities(mortonEntities, level, insertedIds);
                    }
                });
            }, () -> removeFailedBatch(insertedIds));

            if (stack[0]) {
                return stackBuilt;
            }
            logBatchPerformance(positions.size(), startTime);

            // Return a copy to avoid returning pooled object
            return new ArrayList<>(insertedIds);
        } finally {
            ObjectPools.returnArrayList(insertedIds);
        }
    }

    /**
     * Run {@code store} under the write lock, then the ghost update for what it stored. When either throws, {@code undo}
     * takes out what was stored: a throw from {@code store} under the same hold of the lock, so that no reader of the
     * lock sees a part of the batch.
     * <p>
     * A batch that is a region of a parallel insert is kept only once its ghost update is done, so that the caller of
     * the insert can give it up while either waits for a lock that the caller holds.
     */
    private void storeAllOrNothing(Runnable store, Runnable undo) {
        AtomicBoolean region = null;
        core.lock().writeLock().lock();
        try {
            // Taken, so that a batch a change listener inserts from inside this one does not settle the region
            region = host.takeRegion();
            var stored = false;
            try {
                store.run();
                stored = true;
            } finally {
                if (!stored) {
                    undo.run();
                }
            }
        } finally {
            core.lock().writeLock().unlock();
        }

        var kept = false;
        try {
            if (region != null && region.get()) {
                throw givenUp();
            }
            host.triggerGhostUpdateAfterBulkInsert();
            if (region != null && !region.compareAndSet(false, true)) {
                throw givenUp();
            }
            kept = true;
        } finally {
            if (!kept) {
                undo.run();
            }
        }
    }

    private static IllegalStateException givenUp() {
        return new IllegalStateException("The parallel insert gave this region up");
    }

    /** Run {@code store} with bulk loading on, if subdivision is configured to be deferred, and restore the mode. */
    private void inBulkMode(Runnable store) {
        var enabledHere = host.bulkConfig().isDeferSubdivision() && !host.bulkLoadingMode();
        if (enabledHere) {
            host.enableBulkLoading();
        }
        try {
            store.run();
        } finally {
            // Restore bulk mode state, also when the batch fails
            if (enabledHere) {
                host.finalizeBulkLoading();
            }
        }
    }

    /**
     * Insert every entity under the id it gives, as {@link #insert(EntityID, Point3f, byte, Object, EntityBounds)} does,
     * or none: when it throws, the ids the index did not hold are gone, and those it held have their position, bounds,
     * nodes, velocity history and deferred move as before.
     */
    public List<ID> insertAllOrNothing(List<EntityData<ID, Content>> batch) {
        var ids = new ArrayList<ID>(batch.size());
        var held = new HashMap<ID, Prior<Key>>();
        storeAllOrNothing(() -> {
            for (var data : batch) {
                if (core.entityManager().containsEntity(data.id())) {
                    held.computeIfAbsent(data.id(), this::prior);
                }
            }
            inBulkMode(() -> {
                for (var data : batch) {
                    ids.add(data.id());
                    insert(data.id(), data.position(), data.level(), data.content(), data.bounds());
                }
            });
        }, () -> undoBatch(ids, held));
        return ids;
    }

    /**
     * What an entity the index holds is before a write of it. {@code sample} puts its velocity history back and
     * {@code deferral} what DSOC holds for it, its deferred move included.
     */
    private record Prior<K>(Set<K> locations, Point3f position, EntityBounds bounds, boolean away, Runnable sample,
                            Runnable deferral) {
    }

    private Prior<Key> prior(ID entityId) {
        var manager = core.entityManager();
        var dynamics = manager.getDynamics(entityId);
        var dsoc = host.dsocController();
        Runnable nothing = () -> {
        };
        return new Prior<>(manager.getEntityLocations(entityId), manager.getEntityPosition(entityId),
                           manager.getEntityBounds(entityId), manager.entitiesAwayFromNodes().contains(entityId),
                           dynamics == null ? nothing : dynamics.snapshot(),
                           dsoc == null ? nothing : dsoc.snapshot(entityId));
    }

    /**
     * Takes out whatever a failed batch stored. The nodes are searched rather than the entities' locations, since the
     * failure may have come between the two records of one of them; and a listener that failed the batch may throw
     * again here, which does not stop the removal.
     */
    private void removeFailedBatch(List<ID> ids) {
        undoBatch(ids, Map.of());
    }

    /** {@link #removeFailedBatch}, putting back the entities of {@code held}, which the index had before the batch. */
    private void undoBatch(List<ID> ids, Map<ID, Prior<Key>> held) {
        if (ids.isEmpty()) {
            return;
        }
        var batch = new HashSet<>(ids);
        core.lock().writeLock().lock();
        try {
            for (var entry : core.spatialIndex().entrySet()) {
                var node = entry.getValue();
                var listed = node.getEntityIds().stream().filter(batch::contains).toList();
                if (!listed.isEmpty()) {
                    listed.forEach(node::removeEntity);
                    callback.cleanupEmptyNode(entry.getKey(), node);
                }
            }
            for (var id : batch) {
                core.entityCache().remove(id);
                var prior = held.get(id);
                if (prior == null) {
                    core.entityManager().discardEntity(id);
                } else {
                    for (var key : prior.locations()) {
                        core.spatialIndex().computeIfAbsent(key, _ -> host.nodePool().acquire()).addEntity(id);
                    }
                    core.entityManager()
                        .restoreEntity(id, prior.position(), prior.bounds(), prior.locations(), prior.away());
                    prior.sample().run();
                    prior.deferral().run(); // after the position is back
                }
            }
            core.spatialVersion().incrementAndGet();
        } finally {
            core.lock().writeLock().unlock();
        }
    }

    /** Parallel bulk insert via the {@link ParallelBulkOperations} executor. */
    public ParallelBulkOperations.ParallelOperationResult<ID> insertBatchParallel(List<Point3f> positions,
                                                                                  List<Content> contents, byte level)
    throws InterruptedException {
        return host.parallelOperations().insertBatchParallel(positions, contents, level);
    }

    /**
     * Bulk insert with explicit bounds per entity — uses the spanning policy to decide single-node vs.
     * spanning placement. Drives the bulk-loading mode flag via the host like {@link #insertBatch}, and like it stores
     * nothing when it throws.
     */
    public List<ID> insertBatchWithSpanning(List<EntityBounds> bounds, List<Content> contents, byte level) {
        if (bounds == null || contents == null) {
            throw new IllegalArgumentException("Bounds and contents cannot be null");
        }
        if (bounds.size() != contents.size()) {
            throw new IllegalArgumentException("Bounds and contents must have the same size");
        }
        if (bounds.isEmpty()) {
            return Collections.emptyList();
        }

        var startTime = clock.nanoTime();
        List<ID> insertedIds = new ArrayList<>(bounds.size());

        storeAllOrNothing(() -> inBulkMode(() -> {
            // Process each entity with bounds
            for (int i = 0; i < bounds.size(); i++) {
                var entityBounds = bounds.get(i);
                var content = contents.get(i);

                // Calculate center position
                var center = new Point3f((entityBounds.getMinX() + entityBounds.getMaxX()) / 2,
                                         (entityBounds.getMinY() + entityBounds.getMaxY()) / 2,
                                         (entityBounds.getMinZ() + entityBounds.getMaxZ()) / 2);

                // Generate ID and store entity
                var entityId = core.entityManager().generateEntityId();
                insertedIds.add(entityId);
                core.entityManager().fileEntity(entityId, content, center, entityBounds);

                // Handle spanning if configured
                var entitySize = Math.max(entityBounds.getMaxX() - entityBounds.getMinX(),
                                          Math.max(entityBounds.getMaxY() - entityBounds.getMinY(),
                                                   entityBounds.getMaxZ() - entityBounds.getMinZ()));
                var nodeSize = callback.getCellSizeAtLevel(level);
                if (host.spanningPolicy().shouldSpan(entitySize, nodeSize)) {
                    callback.insertWithSpanning(entityId, entityBounds, level);
                    recordIfAwayFromNodes(entityId, center);
                } else {
                    insertAtPosition(entityId, center, level);
                }
            }
        }), () -> removeFailedBatch(insertedIds));

        var elapsedTime = clock.nanoTime() - startTime;

        // Log performance if significant batch
        if (bounds.size() > 1000) {
            double rate = bounds.size() * 1_000_000_000.0 / elapsedTime;
            log.debug("Bulk inserted {} entities with spanning in {}ms ({} entities/sec)", bounds.size(),
                      String.format("%.2f", elapsedTime / 1_000_000.0), String.format("%.0f", rate));
        }

        return insertedIds;
    }

    // ===== Removal =====

    /**
     * Remove an entity by ID. Cleans the entity from every spatial node it occupies, releases empty nodes back
     * to the pool, runs the auto-balance check and bumps {@link SpatialIndexCore#spatialVersion()}.
     */
    public boolean removeEntity(ID entityId) {
        core.lock().writeLock().lock();
        try {
            if (!core.entityManager().holdingListenerFailures(() -> unfile(entityId))) {
                return false;
            }

            // Check for auto-balancing after removal
            host.checkAutoBalance();

            return true;
        } finally {
            core.lock().writeLock().unlock();
        }
    }

    private boolean unfile(ID entityId) {
        // Out of its nodes first, so that whatever a listener throws, no node lists an entity that is gone
        for (var spatialIndex : core.entityManager().getEntityLocations(entityId)) {
            var node = core.spatialIndex().get(spatialIndex);
            if (node != null) {
                node.removeEntity(entityId);

                // Remove empty nodes
                callback.cleanupEmptyNode(spatialIndex, node);
            }
        }
        core.entityCache().remove(entityId);
        if (core.entityManager().containsEntity(entityId)) {
            core.spatialVersion().incrementAndGet();
        }
        return core.entityManager().removeEntity(entityId) != null;
    }

    /** Parallel batch removal via the {@link ParallelBulkOperations} executor. */
    public CompletableFuture<Integer> removeBatchParallel(List<ID> entityIds) {
        return host.parallelOperations().removeBatchParallel(entityIds);
    }

    // ===== Update =====

    /**
     * Update an entity's position to {@code newPosition} at {@code level}. Carries the P1 DSOC seam: when DSOC is
     * enabled, {@code dsoc.tryDeferUpdate} may short-circuit this call (deferred update behind a still-valid
     * temporal bounding volume) and {@code dsoc.markVisibleOnUpdate} is invoked on the post-update path.
     * <p>
     * <b>Deferral contract.</b> With DSOC enabled, a move of an entity that is hidden behind a valid temporal bounding
     * volume may return without being applied. Until it is applied, {@code getEntityPosition}, k-NN, range, ray and
     * collision queries see the entity at its previous position; only the DSOC cull (which tests it at the new
     * position) knows. The move is applied, under this index's write lock, as soon as the deferral ends: when the
     * entity is found visible at the new position, when its TBV expires (at {@code nextFrame()} or in the cull), when
     * DSOC is auto-disabled, replaced or skipped for a cull, and on the entity's next update. A pending move is
     * dropped when the entity is removed, inserted again or the index is cleared. The one case where it stays pending
     * is a call made from a thread that holds the index's read lock, which cannot take the write lock: it is applied
     * by the next call that is not.
     * Increments {@link SpatialIndexCore#spatialVersion()} under the write lock.
     */
    public void updateEntity(ID entityId, Point3f newPosition, byte level) {
        updateEntity(entityId, newPosition, level, true);
    }

    /**
     * Apply a move that {@code DsocController.tryDeferUpdate} deferred. The entity's dynamics took the position at the
     * time of the update (see {@code tryDeferUpdate}), so this applies the move to the index and does not give the
     * dynamics a second sample at the time of the application, which would make the move one step over the whole
     * deferral. Not deferrable again.
     */
    public void applyDeferredUpdate(ID entityId, Point3f newPosition, byte level) {
        updateEntity(entityId, newPosition, level, false);
    }

    private void updateEntity(ID entityId, Point3f newPosition, byte level, boolean fresh) {
        core.lock().writeLock().lock();
        try {
            callback.validateSpatialConstraints(newPosition);

            // RDR-008 P1: DSOC may defer this move behind a still-valid temporal bounding volume. Read the
            // controller via the host at each call so a concurrent enableDSOC publication is observed.
            var dsoc = host.dsocController();
            if (fresh && dsoc != null && dsoc.tryDeferUpdate(entityId, newPosition, level)) {
                return; // Skip normal update
            }

            // What a change listener throws is thrown once the move is made, and leaves the entity moved
            core.entityManager().holdingListenerFailures(() -> {
                move(entityId, newPosition, level, fresh);
                // Update visibility state if DSOC is enabled (RDR-008 P1).
                if (dsoc != null) {
                    dsoc.markVisibleOnUpdate(entityId);
                }
            });
        } finally {
            core.lock().writeLock().unlock();
        }
    }

    private void move(ID entityId, Point3f newPosition, byte level, boolean fresh) {
        // Get the old position to calculate movement delta
        var oldPosition = core.entityManager().getEntityPosition(entityId);
        if (oldPosition == null) {
            throw new IllegalArgumentException("Entity not found: " + entityId);
        }

        // Calculate movement delta
        var delta = new Vector3f();
        delta.sub(newPosition, oldPosition);

        // Update entity position
        core.entityManager().moveWithNodes(entityId, newPosition, fresh);

        // Invalidate cache
        core.entityCache().remove(entityId);

        // Update collision shape position if present
        var shape = core.entityManager().getEntityCollisionShape(entityId);
        if (shape != null) {
            shape.translate(delta);
            // Update bounds from the translated collision shape
            core.entityManager().setEntityCollisionShape(entityId, shape);
        } else {
            // Update entity bounds if no collision shape
            var oldBounds = core.entityManager().getEntityBounds(entityId);
            if (oldBounds != null) {
                // Translate the bounds
                var newMin = new Point3f(oldBounds.getMinX() + delta.x, oldBounds.getMinY() + delta.y,
                                         oldBounds.getMinZ() + delta.z);
                var newMax = new Point3f(oldBounds.getMaxX() + delta.x, oldBounds.getMaxY() + delta.y,
                                         oldBounds.getMaxZ() + delta.z);
                var newBounds = new EntityBounds(newMin, newMax);
                core.entityManager().setEntityBounds(entityId, newBounds);
            }
        }

        // Remove from all current locations
        var oldLocations = core.entityManager().getEntityLocations(entityId);
        for (var spatialIndex : oldLocations) {
            var node = core.spatialIndex().get(spatialIndex);
            if (node != null) {
                node.removeEntity(entityId);

                // Remove empty nodes
                callback.cleanupEmptyNode(spatialIndex, node);
            }
        }
        core.entityManager().clearEntityLocations(entityId);

        // Re-insert at new position
        insertAtPosition(entityId, newPosition, level);

        core.spatialVersion().incrementAndGet();
    }

    /** Parallel batch update via the {@link ParallelBulkOperations} executor. */
    public CompletableFuture<List<ID>> updateBatchParallel(List<ID> entityIds, List<Point3f> newPositions, byte level) {
        return host.parallelOperations().updateBatchParallel(entityIds, newPositions, level);
    }

    // ===== Clear =====

    /** Empty the entire index — drops every node and every entity under the write lock. */
    public void clear() {
        core.lock().writeLock().lock();
        try {
            var dsoc = host.dsocController();
            if (dsoc != null) {
                dsoc.forgetAllDeferred();
            }
            core.spatialIndex().clear();
            core.entityManager().clear();
            core.entityCache().clear();
            var subdivisionManager = host.subdivisionManager();
            if (subdivisionManager != null) {
                subdivisionManager.clear();
            }
        } finally {
            core.lock().writeLock().unlock();
        }
    }

    // ===== Internal helpers (verbatim port from the pre-extraction facade) =====

    /** After a spanning insert: record an entity whose position is in none of the cells it was stored in. */
    private void recordIfAwayFromNodes(ID entityId, Point3f position) {
        for (var key : core.entityManager().getEntityLocations(entityId)) {
            if (key.equals(callback.calculateSpatialIndex(position, key.getLevel()))) {
                return;
            }
        }
        core.entityManager().markAwayFromNodes(entityId);
    }

    /**
     * Spanning predicate — verbatim port of the pre-extraction facade's protected {@code shouldSpanEntity}. Reads
     * spanning policy + current sizes through the host; pure logic, no subclass involvement (no subclass
     * overrode {@code shouldSpanEntity}).
     */
    private boolean shouldSpanEntity(EntityBounds bounds, byte level) {
        if (bounds == null || !host.spanningPolicy().isSpanningEnabled()) {
            return false;
        }

        // Calculate entity size
        var entitySize = Math.max(Math.max(bounds.getMaxX() - bounds.getMinX(), bounds.getMaxY() - bounds.getMinY()),
                                  bounds.getMaxZ() - bounds.getMinZ());

        // Get node size at this level
        var nodeSize = callback.getCellSizeAtLevel(level);

        // Use advanced spanning logic
        return host.spanningPolicy().shouldSpanAdvanced(entitySize, nodeSize, core.spatialIndex().size(),
                                                       core.entityManager().getEntityCount(), level);
    }


    /**
     * Insert at a single position (no spanning). Drives into deeper levels when the addressed node has been
     * subdivided; under bulk-loading mode the subdivision is deferred to {@code finalizeBulkLoading}. Runs the
     * auto-balance check after insertion.
     *
     * <p>Package-public on purpose: the facade's default {@code insertWithSpanning} fallback (the body for the
     * case where a subclass does not override spanning) needs to delegate here. The five concrete spatial
     * indices (Octree/Tetree/Prism/PyramidIndex/SFCArrayIndex) all override {@code insertWithSpanning} so the fallback is
     * dead-code under normal use; the call remains so a future subclass that omits the override behaves like the
     * pre-extraction facade.
     */
    public void insertAtPosition(ID entityId, Point3f position, byte level) {
        var spatialIndex = callback.calculateSpatialIndex(position, level);

        // Get or create node directly - no need for ancestor nodes in SFC-based implementation. Verbatim
        // port of the pre-extraction insertAtPosition: go through nodePool.acquire() so pool-warmed nodes are
        // reused (SpatialNodePoolIntegrationTest pins this). The pool's factory in turn calls the facade's
        // createNode() which is DSOC-aware.
        var node = core.spatialIndex().computeIfAbsent(spatialIndex, k -> {
            // spatialIndex key is already in the ConcurrentSkipListMap
            return host.nodePool().acquire();
        });

        // If the node has been subdivided, we need to insert into the appropriate child
        if (callback.hasChildren(spatialIndex) && !node.isEmpty()) {
            var childLevel = (byte) (level + 1);
            if (childLevel <= host.maxDepth()) {
                insertAtPosition(entityId, position, childLevel);
                return;
            }
        }

        // Add entity to node
        var shouldSplit = node.addEntityKeepingSplitRecord(entityId);

        // Track entity location
        core.entityManager().addEntityLocation(entityId, spatialIndex);

        // Handle subdivision if needed
        if (shouldSplit && level < host.maxDepth() && !callback.hasChildren(spatialIndex)) {
            if (host.bulkLoadingMode()) {
                // Defer subdivision during bulk loading
                host.deferSubdivision(spatialIndex, node, node.getEntityCount(), level);
            } else {
                // Immediate subdivision, unless a split already declined here makes another try pointless for now. What a
                // change listener throws is thrown once the split is made, so no entity is left in two nodes of it
                core.entityManager().holdingListenerFailures(() -> trySplit(spatialIndex, level, node, position));
            }
        }

        // Check for auto-balancing after insertion
        host.checkAutoBalance();
    }

    /**
     * Try to split an over-full node, but not on every insert once a split has been declined. A split is declined when
     * every entity maps to the same child cell (the index's load-balancing rule: it would only move them all down a
     * level). Each try rebuilds the redistribution map from all the node's entities, so retrying on every insert into
     * such a node made n inserts cost O(n^2). The subdivision records the one child it found when it declines; the
     * next try is when the entity count has doubled, or once when an entity for another child arrives (the entity just
     * inserted is the one that can make a second child), so n inserts cost O(log n) tries. Removal rules are in
     * {@link SpatialNodeImpl#removeEntity}; an entity added by any path but this insert clears the record
     * ({@link SpatialNodeImpl#addEntity}).
     *
     * <p>An index with no node hierarchy has no subdivision to decline, so it keeps no record and pays nothing here.
     */
    private void trySplit(Key spatialIndex, byte level, SpatialNodeImpl<ID> node, Point3f position) {
        if (!callback.hasNodeHierarchy()) {
            callback.handleNodeSubdivision(spatialIndex, level, node);
            return;
        }
        if (node.hasDeclinedSplit() && level < host.maxDepth()) {
            // The entity's child cell as the subdivision would assign it, not as locate would: they can differ on a
            // shared face
            var child = callback.subdivisionChildOf(spatialIndex, level, position);
            if (!node.shouldRetrySplit(child)) {
                return;
            }
        }
        callback.handleNodeSubdivision(spatialIndex, level, node);
        if (callback.hasChildren(spatialIndex)) {
            node.clearDeclinedSplit();
        }
    }

    /** Adaptive spanning dispatch — picks among memory/performance/balanced strategies based on system load. */
    void insertWithAdaptiveSpanning(ID entityId, EntityBounds bounds, byte level, int maxSpanNodes) {
        // Adapt spanning strategy based on current system state
        var currentNodeCount = core.spatialIndex().size();
        var entityCount = core.entityManager().getEntityCount();

        if (entityCount > 0) {
            var avgNodesPerEntity = (float) currentNodeCount / entityCount;

            if (avgNodesPerEntity > 100) {
                // High memory usage - use conservative spanning
                insertWithMemoryEfficientSpanning(entityId, bounds, level, maxSpanNodes / 2);
            } else if (avgNodesPerEntity < 10) {
                // Low memory usage - use aggressive spanning
                insertWithPerformanceOptimizedSpanning(entityId, bounds, level, maxSpanNodes);
            } else {
                // Balanced spanning
                insertWithBalancedSpanning(entityId, bounds, level, maxSpanNodes);
            }
        } else {
            // First entity - use balanced approach
            insertWithBalancedSpanning(entityId, bounds, level, maxSpanNodes);
        }
    }

    /**
     * Top-level spanning dispatcher driven by the spanning policy's optimization flag. Routes to one of the four
     * variants below, which all bottom out in {@code callback.insertWithSpanning(...)} (subclass extension point).
     */
    void insertWithAdvancedSpanning(ID entityId, EntityBounds bounds, byte level) {
        // Calculate entity size for policy decisions
        var entitySize = Math.max(Math.max(bounds.getMaxX() - bounds.getMinX(), bounds.getMaxY() - bounds.getMinY()),
                                  bounds.getMaxZ() - bounds.getMinZ());
        var nodeSize = callback.getCellSizeAtLevel(level);

        // Calculate maximum span nodes based on policy
        var maxSpanNodes = host.spanningPolicy().calculateMaxSpanNodes(entitySize, nodeSize, core.spatialIndex().size());

        // Apply spanning optimization strategy
        switch (host.spanningPolicy().getOptimization()) {
            case MEMORY_EFFICIENT -> insertWithMemoryEfficientSpanning(entityId, bounds, level, maxSpanNodes);
            case PERFORMANCE_FOCUSED -> insertWithPerformanceOptimizedSpanning(entityId, bounds, level, maxSpanNodes);
            case ADAPTIVE -> insertWithAdaptiveSpanning(entityId, bounds, level, maxSpanNodes);
            default -> insertWithBalancedSpanning(entityId, bounds, level, maxSpanNodes);
        }
    }

    /** Balanced spanning — bottoms out in the subclass spanning hook via the callback. */
    void insertWithBalancedSpanning(ID entityId, EntityBounds bounds, byte level, int maxSpanNodes) {
        // Use standard spanning implementation
        callback.insertWithSpanning(entityId, bounds, level);
    }

    /** Memory-efficient spanning — single-node insertion at center, spanning only for very large entities. */
    void insertWithMemoryEfficientSpanning(ID entityId, EntityBounds bounds, byte level, int maxSpanNodes) {
        // Use conservative spanning to minimize memory usage
        var center = bounds.getCenter();

        // Start with center node
        insertAtPosition(entityId, center, level);

        // Only span to immediately adjacent nodes if entity is very large
        var entitySize = Math.max(Math.max(bounds.getMaxX() - bounds.getMinX(), bounds.getMaxY() - bounds.getMinY()),
                                  bounds.getMaxZ() - bounds.getMinZ());
        var nodeSize = callback.getCellSizeAtLevel(level);

        if (entitySize > nodeSize * 2.0f && maxSpanNodes > 1) {
            // Delegate to subclass for specific spanning implementation
            callback.insertWithSpanning(entityId, bounds, level);
        }
    }

    /** Performance-optimized spanning — aggressive spanning via the subclass hook. */
    void insertWithPerformanceOptimizedSpanning(ID entityId, EntityBounds bounds, byte level, int maxSpanNodes) {
        // Use aggressive spanning for better query performance
        callback.insertWithSpanning(entityId, bounds, level);
    }

    // ===== Private bulk helpers =====

    private byte determineBatchInsertionLevel(List<Point3f> positions, byte level) {
        if (!host.bulkConfig().isUseDynamicLevelSelection()) {
            return level;
        }

        var optimalLevel = LevelSelector.selectOptimalLevel(positions, host.maxEntitiesPerNode(),
                                                      callback.getCellSizeAtLevel((byte) 0));
        if (optimalLevel != level) {
            log.debug("Dynamic level selection: changing from level {} to {} for {} entities", level, optimalLevel,
                      positions.size());
        }
        return optimalLevel;
    }

    private boolean determineMortonSortStrategy(List<Point3f> positions, byte level) {
        // Snapshot the volatile config reference once (Luciferase-3vwqb): both flags belong to the SAME decision,
        // so reading host.bulkConfig() twice could otherwise mix two configs if a reconfigure interleaves.
        var cfg = host.bulkConfig();
        var shouldUseMortonSort = cfg.isPreSortByMorton();
        if (cfg.isUseDynamicLevelSelection()) {
            shouldUseMortonSort = shouldUseMortonSort && LevelSelector.shouldUseMortonSort(positions, level);
        }
        return shouldUseMortonSort;
    }

    private void insertDirectEntities(List<BulkOperationProcessor.SfcEntity<Key, Content>> mortonEntities, byte level,
                                      List<ID> insertedIds) {
        // Ids follow the order of the input, whatever order the entities are stored in
        var ids = core.entityManager().generateEntityIds(mortonEntities.size());
        insertedIds.addAll(ids);
        for (var entity : mortonEntities) {
            var entityId = ids.get(entity.originalIndex);
            core.entityManager().fileEntity(entityId, entity.content, entity.position, null);
            insertAtPosition(entityId, entity.position, level);
        }
    }

    private void insertGroupedEntities(List<BulkOperationProcessor.SfcEntity<Key, Content>> mortonEntities, byte level,
                                       List<ID> insertedIds) {
        var grouped = host.bulkProcessor().groupByNode(mortonEntities, level);

        // Ids follow the order of the input, whatever order the entities are stored in
        var ids = core.entityManager().generateEntityIds(mortonEntities.size());
        insertedIds.addAll(ids);
        for (var entry : grouped.getGroups().entrySet()) {
            for (var entity : entry.getValue()) {
                var entityId = ids.get(entity.originalIndex);
                core.entityManager().fileEntity(entityId, entity.content, entity.position, null);
                insertAtPosition(entityId, entity.position, level);
            }
        }
    }

    private void logBatchPerformance(int batchSize, long startTime) {
        if (batchSize > 1000) {
            var elapsedTime = clock.nanoTime() - startTime;
            var rate = batchSize * 1_000_000_000.0 / elapsedTime;
            log.debug("Bulk inserted {} entities in {}ms ({} entities/sec)", batchSize,
                      String.format("%.2f", elapsedTime / 1_000_000.0), String.format("%.0f", rate));
        }
    }

    /**
     * Stack-based bulk insert. Used when the batch size crosses the stack-builder threshold. Requires a facade
     * reference for the {@code buildTree} call — the host's {@code treeBuilder()} returns the current builder
     * (read-each-call to pick up any {@code configureTreeBuilder} swap).
     */
    private List<ID> performStackBasedBulkInsert(List<Point3f> positions, List<Content> contents, byte level,
                                                 Consumer<ID> onNewId) {
        host.configureTreeBuilder(host.bulkConfig().getStackBuilderConfig());

        // RDR-008 P6 follow-up (Luciferase-ts8): the builder now takes a {@link
        // com.hellblazer.luciferase.lucien.StackBuilderHost} (narrow named seam) instead of the concrete
        // {@code AbstractSpatialIndex}. Resolving the builder reference and the target through the host re-reads
        // the current values, picking up any configureTreeBuilder swap that just happened above.
        var buildResult = host.treeBuilder().buildTree(stackBasedBuilderTarget(), positions, contents, level,
                                                       onNewId);

        log.debug("Stack-based bulk insertion completed: {} entities in {}ms, {} nodes created",
                  buildResult.entitiesProcessed, buildResult.timeTaken, buildResult.nodesCreated);

        if (buildResult.insertedIds.isEmpty() && buildResult.entitiesProcessed > 0) {
            log.warn("StackBasedTreeBuilder was configured not to track IDs but caller expects ID list. "
                     + "This can cause memory issues for large datasets. Consider using entityCount() instead of tracking individual IDs.");
            return Collections.emptyList();
        }
        return new ArrayList<>(buildResult.insertedIds);
    }

    /**
     * Resolves the {@link com.hellblazer.luciferase.lucien.StackBuilderHost} target the stack-based builder
     * needs. RDR-008 P6 follow-up (bead Luciferase-ts8) narrowed the builder's signature from the concrete
     * {@code AbstractSpatialIndex<Key,ID,Content>} to this named seam, removing the {@code AbstractSpatialIndex}
     * import from the {@code lucien.entity} package.
     */
    private com.hellblazer.luciferase.lucien.StackBuilderHost<Key, ID, Content> stackBasedBuilderTarget() {
        return host.stackBuilderTarget();
    }

    private List<BulkOperationProcessor.SfcEntity<Key, Content>> preprocessBatchEntities(List<Point3f> positions,
                                                                                         List<Content> contents,
                                                                                         byte level) {

        var useParallel = host.bulkConfig().isEnableParallel() && positions.size() >= host.bulkConfig().getParallelThreshold();
        var shouldUseMortonSort = determineMortonSortStrategy(positions, level);

        if (useParallel) {
            return host.bulkProcessor().preprocessBatchParallel(positions, contents, level, shouldUseMortonSort,
                                                                host.bulkConfig().getParallelThreshold());
        } else {
            return host.bulkProcessor().preprocessBatch(positions, contents, level, shouldUseMortonSort);
        }
    }

    private boolean shouldUseStackBasedBuilder(int batchSize) {
        return host.bulkConfig().isUseStackBasedBuilder() && batchSize >= host.bulkConfig().getStackBuilderThreshold();
    }

    private void validateBatchInputs(List<Point3f> positions, List<Content> contents) {
        if (positions == null || contents == null) {
            throw new IllegalArgumentException("Positions and contents cannot be null");
        }
        if (positions.size() != contents.size()) {
            throw new IllegalArgumentException("Positions and contents must have the same size");
        }
    }
}
