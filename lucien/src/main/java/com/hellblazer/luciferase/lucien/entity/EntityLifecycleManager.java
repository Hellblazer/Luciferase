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
import com.hellblazer.luciferase.lucien.internal.GatedReadWriteLock;
import com.hellblazer.luciferase.lucien.internal.ObjectPools;
import com.hellblazer.luciferase.lucien.internal.StandingBatch;
import com.hellblazer.luciferase.lucien.internal.WriteRefusedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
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
    // The entity whose next insert is of one spanned elsewhere, and at what level (see arrivingSpan); guarded by the
    // write lock
    private ID                                                arriving;
    private byte                                              arrivingLevel;
    // The entity whose next insert brings a box apart from the one it is filed by (see arrivingBox); guarded by the
    // write lock
    private ID                                                boxed;
    private EntityBounds                                      arrivingBox;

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

    /** Content, position and bounds of an entity, read together under the read lock; empty when it is not held. */
    public Optional<EntityView<Content>> getEntityView(ID entityId) {
        core.lock().readLock().lock();
        try {
            return core.entityManager().getEntityView(entityId);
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
            var key = callback.calculateSpatialIndex(position, level);
            var found = lookupAt(key, position, level);
            var above = callback.heldAbove(key);
            var here = callback.atPositionFromRoot(position);
            var boxes = boxesAt(key, position, level);
            if (above.isEmpty() && boxes.isEmpty() && found.containsAll(here)) {
                return found;
            }
            var all = new LinkedHashSet<ID>(found);
            all.addAll(above);
            all.addAll(here);
            all.addAll(boxes);
            return new ArrayList<>(all);
        } finally {
            core.lock().readLock().unlock();
        }
    }

    /**
     * The entities of the node at {@code key}, or, below a node that is split or empty, those of the child that holds
     * {@code position} together with the spanning entities the node itself holds.
     */
    private List<ID> lookupAt(Key key, Point3f position, byte level) {
        var node = core.spatialIndex().get(key);
        if (node == null) {
            return new ArrayList<>();
        }
        if (level >= host.maxDepth() || !(callback.hasChildren(key) || node.isEmpty())) {
            return new ArrayList<>(node.getEntityIds());
        }
        var below = lookupAt(callback.subdivisionChildOf(key, level, position), position, (byte) (level + 1));
        if (node.isEmpty()) {
            return below;
        }
        var found = new LinkedHashSet<ID>(node.getEntityIds());
        found.addAll(below);
        return new ArrayList<>(found);
    }

    /**
     * The boxes that hold {@code position} and are found by their bounds. Those recorded with
     * {@link #markFoundByBounds}, one with more cells than the limit or a PyramidIndex box that reaches between the two
     * roots, answer at the levels a box in cells does: a level whose key at the point is the key of the level it was
     * filed at, and, where nodes have parents, finer levels and a coarser one from which the lookup goes down to it.
     * Where the location of the point stopped short of the level asked for, at a cell that no box is filed under, every
     * spanned box is looked at so. Of the recorded boxes, only those near the point are read ({@link BoxGrid}). The
     * caller holds the lock.
     */
    private List<ID> boxesAt(Key key, Point3f position, byte level) {
        var manager = core.entityManager();
        List<BoxGrid.Box<ID>> recorded = manager.hasBoxesFoundByBounds() ? manager.foundByBoundsHolding(position)
                                                                         : List.of();
        var stoppedShort = callback.stoppedShort(key, position, level) && manager.hasSpanned();
        if (recorded.isEmpty() && !stoppedShort) {
            return List.of();
        }
        var found = new ArrayList<ID>();
        if (!recorded.isEmpty()) {
            var hierarchy = callback.hasNodeHierarchy();
            var reached = hierarchy ? reachedLevel(key, position, level) : level;
            for (var box : recorded) {
                if (hierarchy ? reached >= box.level() : key.equals(
                callback.calculateSpatialIndex(position, box.level()))) {
                    found.add(box.id());
                }
            }
        }
        if (stoppedShort) {
            manager.forEachSpanned((entityId, spanned) -> {
                var bounds = manager.getEntityBounds(entityId);
                if (bounds != null && bounds.intersectsCube(position.x, position.y, position.z, 0) && key.equals(
                callback.calculateSpatialIndex(position, spanned))) {
                    found.add(entityId);
                }
            });
        }
        return found;
    }

    /**
     * Have the box of the entity, filed at {@code level}, looked up by its bounds as well as in its cells: some part of
     * it has no cell. For the index that files it.
     */
    public void markFoundByBounds(ID entityId, byte level) {
        core.entityManager().markFoundByBounds(entityId, level);
    }

    /**
     * Have the box of the entity, filed coarser than {@code level}, looked up by its bounds as well as in its cells.
     * The cells cover it. For the index that files it.
     */
    public void markCoarsened(ID entityId, byte level) {
        core.entityManager().markCoarsened(entityId, level);
    }

    /** The level of the node that {@link #lookupAt} ends at. */
    private byte reachedLevel(Key key, Point3f position, byte level) {
        var node = core.spatialIndex().get(key);
        while (node != null && level < host.maxDepth() && (callback.hasChildren(key) || node.isEmpty())) {
            key = callback.subdivisionChildOf(key, level, position);
            level++;
            node = core.spatialIndex().get(key);
        }
        return level;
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
            try (var held = core.entityManager().holdListenerFailures()) {
                // Whatever can refuse the input runs before anything is written
                callback.validateEntityPosition(position);
                var key = callback.calculateSpatialIndex(position, level);

                var before = core.entityManager().containsEntity(entityId) ? prior(entityId) : null;
                var filed = false;
                try {
                    file(entityId, position, key, level, content, bounds);
                    filed = true;
                } finally {
                    // Whatever threw, a box the index rejects or a listener the manager does not hold back, the index
                    // is as it was: a new id is gone, and one it held is where it was, with its velocity history and
                    // any deferred move. What a change listener throws is held until the entity is filed, and leaves
                    // it filed
                    if (!filed && core.entityManager().containsEntity(entityId)) {
                        undoBatch(List.of(entityId), before == null ? Map.of() : Map.of(entityId, before));
                    }
                }
            }
        } finally {
            core.lock().writeLock().unlock();
        }
    }

    /** The writes of an insert whose input has been accepted; {@code key} is that of {@code position} at {@code level}. */
    private void file(ID entityId, Point3f position, Key key, byte level, Content content, EntityBounds bounds) {
        // Create or update entity, with the box it brings: recorded before any node lists the entity, so that a node
        // takes its union with it
        var box = entityId.equals(boxed) ? arrivingBox : bounds;
        if (entityId.equals(boxed)) {
            boxed = null;
        }
        core.entityManager().fileEntity(entityId, content, position, box);
        // An insert forgets the level an entity under this ID was spanned at before; one that arrives spanned
        // brings its own
        var arrived = entityId.equals(arriving);
        core.entityManager().setSpanLevel(entityId, arrived ? arrivingLevel : (byte) -1);
        core.entityManager().recordAsked(entityId, level, false);
        if (arrived) {
            arriving = null;
        }

        place(entityId, key, position, bounds, level);

        core.spatialVersion().incrementAndGet();
    }

    /**
     * Bulk insert with full {@link EntityData} records (handles both bounded and unbounded). Routes through
     * single-insert for small batches; for batches at/above {@link com.hellblazer.luciferase.lucien.BulkOperationConfig#getBatchSize()}
     * it flips bulk-loading on, drives the inserts, and flushes via {@code finalizeBulkLoading}. It does not roll back
     * the list: on a throw the entries before the failing one stay stored and those after it are not tried. An entry the
     * index refuses is not stored, or keeps what it was before; one at which a change listener throws is stored, since a
     * listener does not stop a write. Inserting the same list again files the stored entries again, where they are, and
     * fails at the same entry unless what refused it has changed; an entry that has moved in between would then be held
     * at both positions (use {@code updateEntity} to move one). The ghost update of a large list, outside a caller's bulk
     * load, follows the inserts, also those before a failing entry. When it fails, as when a rank does not answer within
     * the ghost sync timeout, and no entry had failed, this throws with every entry stored, and inserting the same list
     * again stores nothing new and runs the update again. When an entry had failed, the entry's failure is thrown, with
     * the update's suppressed in it.
     */
    public void insertAll(List<EntityData<ID, Content>> entities) {
        if (entities == null || entities.isEmpty()) {
            return;
        }

        // A large batch is one change to the tree for the ghost layer, and defers its splits when asked to
        var large = entities.size() >= host.bulkConfig().getBatchSize() && !host.bulkLoadingMode();
        var deferHere = large && host.bulkConfig().isDeferSubdivision();
        if (deferHere) {
            host.enableBulkLoading();
        }
        Throwable entryFailure = null;
        try {
            for (var data : entities) {
                if (data.bounds() != null) {
                    insert(data.id(), data.position(), data.level(), data.content(), data.bounds());
                } else {
                    insert(data.id(), data.position(), data.level(), data.content());
                }
            }
        } catch (Throwable thrown) {
            entryFailure = thrown;
            throw thrown;
        } finally {
            // What is done for the entries already stored must not take the place of what stopped the list
            try {
                if (deferHere) {
                    host.finalizeBulkLoading();
                } else if (large) {
                    host.triggerGhostUpdateAfterAdaptation();
                }
            } catch (Throwable after) {
                if (entryFailure == null) {
                    throw after;
                }
                if (after != entryFailure) {
                    entryFailure.addSuppressed(after);
                }
            }
        }
    }

    /**
     * Bulk position+content batch insert. Uses the stack-based tree builder for sufficiently large batches when one is
     * configured, otherwise stores each entity at the key computed for it in preprocessing. With the default
     * configuration (no pre-sorting, no deferred subdivision) the index built is the one that inserting the entities
     * one by one in the order given would build. Triggers ghost updates on completion. A batch that throws, in the
     * storing or in the ghost update after it, stores nothing: what it had stored is taken out again. The exception is a
     * batch whose tree left its forest or was split between the two, which stands: see
     * {@link com.hellblazer.luciferase.lucien.SpatialIndex#insertBatch}.
     */
    public List<ID> insertBatch(List<Point3f> positions, List<Content> contents, byte level) {
        validateBatchInputs(positions, contents);
        if (positions.isEmpty()) {
            return Collections.emptyList();
        }
        positions.forEach(callback::validateEntityPosition); // a refused position stores nothing of the batch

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
                    try (var held = core.entityManager().holdListenerFailures()) {
                        stackBuilt.addAll(performStackBasedBulkInsert(positions, contents, effectiveLevel,
                                                                      insertedIds::add));
                    }
                    return Ghosts.BULK;
                }
                var mode = inBulkMode(() -> {
                    // A batch no larger than the configured batch size is stored at the level asked for, whatever
                    // level dynamic selection names
                    var storeLevel = positions.size() > host.bulkConfig().getBatchSize() ? effectiveLevel : level;
                    insertPreprocessed(preprocessBatchEntities(positions, contents, storeLevel), storeLevel,
                                       insertedIds);
                });
                return mode == BulkMode.NONE ? Ghosts.ADAPTATION_AND_BULK : Ghosts.BULK;
            }, () -> removeFailedBatch(insertedIds), () -> standing(stack[0] ? stackBuilt : insertedIds, insertedIds));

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

    /** The ghost updates a stored batch still has to make, outside the write lock. */
    private enum Ghosts {
        /** the tree changed, and the caller of a bulk insert has not been told */
        ADAPTATION_AND_BULK,
        /** the tree changed */
        ADAPTATION,
        /** the local boundary set is still to be rebuilt for the batch */
        BULK,
        /** finalizeBulkLoading told it, as part of the store */
        TOLD
    }

    /**
     * Run {@code store} under the write lock, then the ghost updates it answers with. When either throws, {@code undo}
     * takes out what was stored: a throw from {@code store} under the same hold of the lock, so that no reader of the
     * lock sees a part of the batch. A synchronization may have published the batch before it failed, so after either
     * undo the distributed ghosts are published again, without it.
     * <p>
     * A batch that is a region of a parallel insert is kept only once its ghost updates are done, so that the caller of
     * the insert can give it up while either waits for a lock that the caller holds.
     * <p>
     * The ghost updates {@code store} answers with run after this method lets the write lock go. A caller that holds the
     * lock itself, as a region of a parallel insert does, keeps it through them. A batch that defers subdivision has
     * synchronized in {@code finalizeBulkLoading}, under the lock, inside {@code store}; {@code insertBatch} then still
     * rebuilds the local boundary set after the lock. Where an update runs without the lock, the tree of the index can
     * leave its forest, or be split, in between. The index then takes no more writes, and what was stored
     * cannot be taken back: the batch stands. When the update failed only because the index refused it, the failure is
     * logged and the call returns. Any other failure is thrown, with the {@link StandingBatch} that {@code standing}
     * gives suppressed in it.
     */
    private void storeAllOrNothing(Supplier<Ghosts> store, Runnable undo, Supplier<StandingBatch> standing) {
        Runnable takeBack = () -> {
            try {
                undo.run();
            } finally {
                republishAfterUndo();
            }
        };
        AtomicBoolean region = null;
        var ghosts = Ghosts.TOLD;
        core.lock().writeLock().lock();
        try {
            // Taken, so that a batch a change listener inserts from inside this one does not settle the region
            region = host.takeRegion();
            var done = false;
            try {
                ghosts = store.get();
                done = true;
            } finally {
                if (!done) {
                    takeBack.run();
                }
            }
        } finally {
            core.lock().writeLock().unlock();
        }

        try {
            if (region != null && region.get()) {
                throw givenUp();
            }
            if (ghosts == Ghosts.ADAPTATION_AND_BULK || ghosts == Ghosts.ADAPTATION) {
                host.triggerGhostUpdateAfterAdaptation();
            }
            if (ghosts == Ghosts.ADAPTATION_AND_BULK || ghosts == Ghosts.BULK) {
                host.triggerGhostUpdateAfterBulkInsert();
            }
            if (region != null && !region.compareAndSet(false, true)) {
                throw givenUp();
            }
        } catch (Throwable thrown) {
            if (!undoWhileWritable(takeBack)) {
                if (thrown instanceof WriteRefusedException refused && refused.isFrom(core.lock())) {
                    log.warn("The tree of this index left its forest or was split after a batch was stored in it, so the "
                             + "batch stands, without its ghost update", thrown);
                    return;
                }
                thrown.addSuppressed(standing.get());
            }
            throw thrown;
        }
    }

    /** Its failure is logged, so that it does not take the place of what failed the batch. */
    private void republishAfterUndo() {
        try {
            host.republishGhosts();
        } catch (Throwable e) {
            log.warn("The boundary could not be published again after a failed batch was taken out: other ranks see the "
                     + "batch until the next publication", e);
        }
    }

    /** Run {@code undo} under the write lock; false, having done nothing, when the index takes no more writes. */
    private boolean undoWhileWritable(Runnable undo) {
        var lock = core.lock();
        if (lock instanceof GatedReadWriteLock gated) {
            if (!gated.lockWriteUnlessRefused()) {
                return false;
            }
        } else {
            lock.writeLock().lock();
        }
        try {
            undo.run();
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** What stands of a batch: the ids its caller would have had, of the {@code stored} the index now holds. */
    private StandingBatch standing(List<ID> returned, List<ID> stored) {
        return new StandingBatch(returned, stored.size(), core.lock());
    }

    private static IllegalStateException givenUp() {
        return new IllegalStateException("The parallel insert gave this region up");
    }

    /** How a batch was stored, as far as its ghost update goes. */
    private enum BulkMode {
        /** no bulk loading: the tree changed as the batch was stored */
        NONE,
        /** this batch turned bulk loading on, and its finalizeBulkLoading has run the ghost update, under the lock */
        DEFERRED,
        /** inside the caller's bulk loading */
        CALLERS
    }

    /** Run {@code store} with bulk loading on, if subdivision is configured to be deferred, and restore the mode. */
    private BulkMode inBulkMode(Runnable store) {
        var callers = host.bulkLoadingMode();
        var enabledHere = host.bulkConfig().isDeferSubdivision() && !callers;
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
        return enabledHere ? BulkMode.DEFERRED : callers ? BulkMode.CALLERS : BulkMode.NONE;
    }

    /**
     * Insert every entity under the id it gives, as {@link #insert(EntityID, Point3f, byte, Object, EntityBounds)} does,
     * or none: when it throws, the ids the index did not hold are gone, and those it held have their position, bounds,
     * nodes, velocity history and deferred move as before. The exception is a batch whose tree left its forest or was
     * split before its ghost update, which stands: see
     * {@link com.hellblazer.luciferase.lucien.SpatialIndex#insertBatch}.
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
            // Each split is made as its entity arrives, so the tree is the one insert builds; the bulk insert's ghost
            // update tells the ghost layer of it
            for (var data : batch) {
                ids.add(data.id());
                insert(data.id(), data.position(), data.level(), data.content(), data.bounds());
            }
            return Ghosts.BULK;
        }, () -> undoBatch(ids, held), () -> standing(ids, ids));
        return ids;
    }

    /**
     * What an entity the index holds is before a write of it: the manager's records, the nodes that hold it for its box
     * ({@code spanning}) and those that were split already. {@code sample} puts its velocity history back and
     * {@code deferral} what DSOC holds for it, its deferred move included.
     */
    private record Prior<K>(EntityManager.Records<K> records, Set<K> spanning, Set<K> split, Runnable sample,
                            Runnable deferral) {
    }

    private Prior<Key> prior(ID entityId) {
        var manager = core.entityManager();
        var records = manager.recordsOf(entityId);
        var spanning = new HashSet<Key>();
        var split = new HashSet<Key>();
        for (var key : records.locations()) {
            var node = core.spatialIndex().get(key);
            if (node != null && node.isSpanning(entityId)) {
                spanning.add(key);
            }
            if (callback.hasChildren(key)) {
                split.add(key);
            }
        }
        var dynamics = manager.getDynamics(entityId);
        var dsoc = host.dsocController();
        Runnable nothing = () -> {
        };
        return new Prior<>(records, spanning, split, dynamics == null ? nothing : dynamics.snapshot(),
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
                    relist(id, prior);
                    prior.sample().run();
                    prior.deferral().run(); // after the position is back
                }
            }
            core.spatialVersion().incrementAndGet();
        } finally {
            core.lock().writeLock().unlock();
        }
    }

    /**
     * List a held entity in the nodes it was in, and give the manager back its records of it. A node the failed write
     * split, which keeps its split, passes the entity down as the split would have.
     */
    private void relist(ID entityId, Prior<Key> prior) {
        var records = prior.records();
        var locations = new HashSet<Key>();
        for (var held : records.locations()) {
            var key = held;
            var level = held.getLevel();
            var spanning = prior.spanning().contains(held);
            while (!spanning && !prior.split().contains(held) && level < host.maxDepth() && callback.hasChildren(key)) {
                key = callback.subdivisionChildOf(key, level, records.position());
                level++;
            }
            var node = core.spatialIndex().computeIfAbsent(key, _ -> host.nodePool().acquire());
            if (spanning) {
                node.addSpanningEntity(entityId);
            } else {
                node.addEntity(entityId);
            }
            locations.add(key);
        }
        core.entityManager()
            .restoreEntity(entityId, new EntityManager.Records<>(records.position(), records.bounds(), locations,
                                                                 records.away(), records.spanLevel(),
                                                                 records.boundsLevel(), records.asked()));
        // and a spanned one goes on into the children of a node split meanwhile. A listener that throws here does not
        // stop the rest of the undo
        try (var held = core.entityManager().holdListenerFailures()) {
            spanIntoSplitNodes(entityId);
        } catch (RuntimeException | Error e) {
            log.warn("A listener failed while {} of a failed batch was put back: {}", entityId, e.toString());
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
     * nothing when it throws: what it had stored is taken out again. So too the exception: a batch whose tree left its
     * forest or was split before its ghost update stands, and a refused update is logged, not thrown.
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
        List<ID> insertedIds = new ArrayList<>(bounds.size()); // every id the batch may have stored

        storeAllOrNothing(() -> {
            var mode = inBulkMode(() -> {
                // Process each entity with bounds
                for (int i = 0; i < bounds.size(); i++) {
                    var entityBounds = bounds.get(i);
                    var content = contents.get(i);

                    // The entity's position is the centre of its box, or where that has no cell the nearest point that has
                    // one
                    var center = callback.nearestPositionWithCell(entityBounds.getCenter());

                    try (var held = core.entityManager().holdListenerFailures()) {
                        // Generate ID and store entity
                        var entityId = core.entityManager().generateEntityId();
                        insertedIds.add(entityId);
                        core.entityManager().fileEntity(entityId, content, center, entityBounds);
                        core.entityManager().recordAsked(entityId, level, false);

                        // Handle spanning if configured
                        var entitySize = Math.max(entityBounds.getMaxX() - entityBounds.getMinX(),
                                                  Math.max(entityBounds.getMaxY() - entityBounds.getMinY(),
                                                           entityBounds.getMaxZ() - entityBounds.getMinZ()));
                        var nodeSize = callback.getCellSizeAtLevel(level);
                        if (host.spanningPolicy().shouldSpan(entitySize, nodeSize)) {
                            callback.insertWithSpanning(entityId, entityBounds, level);
                            core.entityManager().setSpanLevel(entityId, level);
                            holdAtPosition(entityId, callback.calculateSpatialIndex(center, level), center);
                            spanIntoSplitNodes(entityId);
                        } else {
                            insertAtPosition(entityId, center, level);
                        }
                    }
                }
            });
            // One update for the batch, whichever way it was stored: a tree that changed is told as an adaptation
            return switch (mode) {
                case NONE -> Ghosts.ADAPTATION;
                case DEFERRED -> Ghosts.TOLD;
                case CALLERS -> Ghosts.BULK;
            };
        }, () -> removeFailedBatch(insertedIds), () -> standing(insertedIds, insertedIds));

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
            try (var held = core.entityManager().holdListenerFailures()) {
                if (!unfile(entityId)) {
                    return false;
                }

                // Check for auto-balancing after removal
                host.checkAutoBalance();

                return true;
            }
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
        core.entityManager().leftNodes(entityId);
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
        updateEntity(entityId, newPosition, level, true, false);
    }

    /** Update, filing the entity in the cell the walk from the root leads to at its new position. */
    public void updateEntityFromRoot(ID entityId, Point3f newPosition, byte deepest) {
        updateEntity(entityId, newPosition, deepest, true, true);
    }

    /**
     * Apply a move that {@code DsocController.tryDeferUpdate} deferred. The entity's dynamics took the position at the
     * time of the update (see {@code tryDeferUpdate}), so this applies the move to the index and does not give the
     * dynamics a second sample at the time of the application, which would make the move one step over the whole
     * deferral. Not deferrable again.
     */
    public void applyDeferredUpdate(ID entityId, Point3f newPosition, byte level) {
        updateEntity(entityId, newPosition, level, false, false);
    }

    private void updateEntity(ID entityId, Point3f newPosition, byte level, boolean fresh, boolean fromRoot) {
        core.lock().writeLock().lock();
        try {
            try (var held = core.entityManager().holdListenerFailures()) {
                callback.validateEntityPosition(newPosition);

                // The walk from the root is a matter of an index with nodes that split: elsewhere a move from the root
                // is a move at the level given
                var walks = fromRoot && callback.hasNodeHierarchy();

                // RDR-008 P1: DSOC may defer this move behind a still-valid temporal bounding volume. Read the
                // controller via the host at each call so a concurrent enableDSOC publication is observed.
                var dsoc = host.dsocController();
                if (fresh && dsoc != null && dsoc.tryDeferUpdate(entityId, newPosition, walks ? (byte) 0 : level)) {
                    recordMove(entityId, level, fromRoot);
                    return; // Skip normal update
                }

                // Get the old position to calculate movement delta
                var oldPosition = core.entityManager().getEntityPosition(entityId);
                if (oldPosition == null) {
                    throw new IllegalArgumentException("Entity not found: " + entityId);
                }

                // Before anything is written, so that a refused update leaves the entity where it was
                var key = callback.calculateSpatialIndex(newPosition, level);
                // Read before the entity leaves its nodes, which an entity with no record yet answers by
                if (fresh) {
                    recordMove(entityId, level, fromRoot);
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
                    var kept = core.entityManager().getKeptBox(entityId);
                    shape.translate(delta);
                    // Update bounds from the translated collision shape
                    core.entityManager().setEntityCollisionShape(entityId, shape);
                    // A box written after the shape is not the shape's: it moves as any box does, and none stays none
                    if (kept.replacesTheShapes()) {
                        core.entityManager()
                            .setEntityBounds(entityId, kept.movedWith(oldPosition, newPosition).given());
                    }
                } else {
                    // Update entity bounds if no collision shape
                    var oldBounds = core.entityManager().getEntityBounds(entityId);
                    if (oldBounds != null) {
                        core.entityManager()
                            .setEntityBounds(entityId, oldBounds.movedWith(oldPosition, newPosition));
                    }
                }

                // A move to a level the caller chose spans at that level or not at all: the level spanned at before
                // is kept only by a move that files from the root, and by a deferred move now applied
                if (fresh && !fromRoot) {
                    core.entityManager().setSpanLevel(entityId, (byte) -1);
                }

                // Remove from all current locations
                leaveNodes(entityId);

                // Re-insert at the new position, spanning as an insert does. The way from the root is read here, with
                // the entity out of the tree: taking it out may have removed the split nodes above it
                if (walks) {
                    key = callback.keyFromRoot(newPosition, level);
                }
                // At the level asked for: a PyramidIndex key for it can be a tet of a shallower level
                place(entityId, key, newPosition, core.entityManager().getEntityBounds(entityId),
                      walks ? key.getLevel() : level);

                core.spatialVersion().incrementAndGet();

                // Update visibility state if DSOC is enabled (RDR-008 P1).
                if (dsoc != null) {
                    dsoc.markVisibleOnUpdate(entityId);
                }
            }
        } finally {
            core.lock().writeLock().unlock();
        }
    }

    /**
     * File again, where it stands, an entity whose box has changed: out of its nodes, then in as a move there would file
     * it, for the level it was asked for ({@code EntityManager#getInsertLevel}), from the root if it was filed from the
     * root. Where it sits now does not come into it. One in no node is left so. The caller holds the write lock and the
     * manager's listener failures.
     */
    public void refile(ID entityId) {
        var manager = core.entityManager();
        var position = manager.getEntityPosition(entityId);
        if (position == null || manager.getEntityLocations(entityId).isEmpty()) {
            return;
        }
        // Read, and kept, before the entity leaves its nodes: an entity no index filed by request answers by its cells
        var level = (byte) Math.min(manager.getInsertLevel(entityId), host.maxDepth());
        var fromRoot = manager.isFiledFromRoot(entityId);
        manager.recordAsked(entityId, level, fromRoot);
        var walks = fromRoot && callback.hasNodeHierarchy();
        var key = callback.calculateSpatialIndex(position, level);
        var bounds = manager.getEntityBounds(entityId);
        core.entityCache().remove(entityId);
        manager.filingAgain(entityId);
        leaveNodes(entityId);
        if (bounds == null) {
            manager.setSpanLevel(entityId, (byte) -1);
        }
        if (walks) {
            key = callback.keyFromRoot(position, level);
        }
        place(entityId, key, position, bounds, walks ? key.getLevel() : level);
        core.spatialVersion().incrementAndGet();
    }

    /**
     * Record a move at {@code level}. A move that walks from the root keeps the level asked for before: {@code level} is
     * then only the deepest the walk may go. With no nodes that split there is no walk, and a move from the root is a
     * move at {@code level}.
     */
    private void recordMove(ID entityId, byte level, boolean fromRoot) {
        var manager = core.entityManager();
        var walks = fromRoot && callback.hasNodeHierarchy();
        manager.recordAsked(entityId, walks ? manager.getInsertLevel(entityId) : level, fromRoot);
    }

    /**
     * Record the level an entity was asked for, and whether it is filed from the root, for a caller that inserted it at
     * another: {@code AbstractSpatialIndex#insertFromRoot} and {@code insertAsHeld}.
     */
    public void recordFiling(ID entityId, byte level, boolean fromRoot) {
        core.entityManager().recordAsked(entityId, level, fromRoot);
    }

    /** Take a held entity out of every node that lists it. */
    private void leaveNodes(ID entityId) {
        for (var spatialIndex : core.entityManager().getEntityLocations(entityId)) {
            var node = core.spatialIndex().get(spatialIndex);
            if (node != null) {
                node.removeEntity(entityId);

                // Remove empty nodes
                callback.cleanupEmptyNode(spatialIndex, node);
            }
        }
        core.entityManager().leftNodes(entityId);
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
            try (var held = core.entityManager().holdListenerFailures()) {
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
            }
        } finally {
            core.lock().writeLock().unlock();
        }
    }

    // ===== Internal helpers (verbatim port from the pre-extraction facade) =====

    /**
     * File a recorded entity: in the cells of its bounds when the spanning policy says so or it was spanned before,
     * else at {@code key}, the key of its position.
     */
    private void place(ID entityId, Key key, Point3f position, EntityBounds bounds, byte level) {
        var spanned = bounds == null ? -1 : core.entityManager().getSpanLevel(entityId);
        var spans = shouldSpanEntity(bounds, level);
        if (spanned > level || (spanned == level && !spans)) {
            // Filed coarser than it was spanned, or spanned under another policy: every cell of this level the box
            // meets holds it as a spanning entity, so that no split passes it down by its position
            callback.insertWithSpanning(entityId, bounds, level);
        } else if (spans) {
            insertWithAdvancedSpanning(entityId, bounds, level);
            core.entityManager().setSpanLevel(entityId, level);
        } else {
            insertAtKey(entityId, key, position, level);
            return;
        }
        holdAtPosition(entityId, key, position);
        spanIntoSplitNodes(entityId);
    }

    /**
     * After a spanning insert: an entity is always found at its position. {@code key} is the cell that locating the
     * position names; on a face two cells share, the way from the root can lead to another, and it is held there as
     * well.
     */
    private void holdAtPosition(ID entityId, Key key, Point3f position) {
        var walked = callback.keyFromRoot(position, key.getLevel());
        if (!heldOver(entityId, key)) {
            hold(entityId, key);
        }
        if (walked.getLevel() == key.getLevel() && !walked.equals(key) && !heldOver(entityId, walked)) {
            hold(entityId, walked);
        }
    }

    /** Whether the cell at {@code key}, or one over it, holds the entity: a box filed coarser is held there. */
    private boolean heldOver(ID entityId, Key key) {
        var locations = core.entityManager().getEntityLocations(entityId);
        for (var cell = key; cell != null; cell = cell.parent()) {
            if (locations.contains(cell)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Store the entity in the node at {@code key} too, unless its box already put it there. Its box need not hold the
     * position, the memory-efficient strategy files at the box's centre, and a box over the cap is in one node: the
     * cells that hold such an entity may not be all its box covers, so the queries that go by boxes look at it directly.
     */
    private void hold(ID entityId, Key key) {
        var node = core.spatialIndex().computeIfAbsent(key, k -> host.nodePool().acquire());
        if (core.entityManager().getEntityLocations(entityId).contains(key)) {
            return;
        }
        node.addSpanningEntity(entityId);
        core.entityManager().addEntityLocation(entityId, key);
        core.entityManager().markAwayFromNodes(entityId);
    }

    /** A node on the way that is already split, and no deeper than the entity was spanned at, passes it on. */
    private void spanIntoSplitNodes(ID entityId) {
        var spanned = core.entityManager().getSpanLevel(entityId);
        for (var location : core.entityManager().getEntityLocations(entityId)) {
            if (location.getLevel() < spanned && callback.hasChildren(location)) {
                callback.spanIntoChildren(location);
            }
        }
    }

    /**
     * The next insert of {@code entityId} is of an entity spanned at {@code level} elsewhere. To be called under the
     * write lock, and cleared by {@link #clearArrivingSpan} before it is released.
     */
    public void arrivingSpan(ID entityId, byte level) {
        arriving = entityId;
        arrivingLevel = level;
    }

    /** See {@link #arrivingSpan}. */
    public void clearArrivingSpan() {
        arriving = null;
    }

    /**
     * The next insert of {@code entityId} brings {@code box}, which is recorded with the entity. What the entity is filed
     * by is still the box the insert is given. To be called under the write lock, and cleared by
     * {@link #clearArrivingBox} before it is released.
     */
    public void arrivingBox(ID entityId, EntityBounds box) {
        boxed = entityId;
        arrivingBox = box;
    }

    /** See {@link #arrivingBox}. */
    public void clearArrivingBox() {
        boxed = null;
        arrivingBox = null;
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
     * <p>Public so that the facade's default {@code insertWithSpanning}, for an index that does not override it, can
     * come here. Octree, SFCArrayIndex, Tetree, PyramidIndex and Prism override it; a prism comes here by way of that
     * default for a box wholly outside its world.
     */
    public void insertAtPosition(ID entityId, Point3f position, byte level) {
        insertAtKey(entityId, callback.calculateSpatialIndex(position, level), position, level);
    }

    /** {@link #insertAtPosition} for a caller that already holds the key of {@code position} at {@code level}. */
    public void insertAtKey(ID entityId, Key spatialIndex, Point3f position, byte level) {
        // Get or create node directly - no need for ancestor nodes in SFC-based implementation. Verbatim
        // port of the pre-extraction insertAtPosition: go through nodePool.acquire() so pool-warmed nodes are
        // reused (SpatialNodePoolIntegrationTest pins this). The pool's factory in turn calls the facade's
        // createNode() which is DSOC-aware.
        var node = core.spatialIndex().computeIfAbsent(spatialIndex, k -> {
            // spatialIndex key is already in the ConcurrentSkipListMap
            return host.nodePool().acquire();
        });

        // A split node passes the entity down, to the child its subdivision would have moved it to
        if (callback.hasChildren(spatialIndex) && level < host.maxDepth()) {
            insertAtKey(entityId, callback.subdivisionChildOf(spatialIndex, level, position), position,
                        (byte) (level + 1));
            return;
        }

        // Add entity to node
        var shouldSplit = node.addEntityKeepingSplitRecord(entityId);

        // Track entity location
        core.entityManager().addEntityLocation(entityId, spatialIndex);

        // Handle subdivision if needed
        if (shouldSplit && node.getEntityCount() > host.splitThreshold(level) && level < host.maxDepth()
        && !callback.hasChildren(spatialIndex)) {
            if (host.bulkLoadingMode()) {
                // Defer subdivision during bulk loading
                host.deferSubdivision(spatialIndex, node, node.getEntityCount(), level);
            } else {
                // Immediate subdivision, unless a split already declined here makes another try pointless for now. What a
                // change listener throws is thrown once the split is made, so no entity is left in two nodes of it
                try (var held = core.entityManager().holdListenerFailures()) {
                    trySplit(spatialIndex, level, node, position);
                }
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
        if (callback.nearestPositionWithCell(center) != center) {
            // The centre has no cell: file the cells of the box that exist, as the other strategies do
            callback.insertWithSpanning(entityId, bounds, level);
            return;
        }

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

    private void insertPreprocessed(List<BulkOperationProcessor.SfcEntity<Key, Content>> entities, byte level,
                                    List<ID> insertedIds) {
        // Ids follow the order of the input, whatever order the entities are stored in
        var ids = core.entityManager().generateEntityIds(entities.size());
        insertedIds.addAll(ids);
        for (var entity : entities) {
            try (var held = core.entityManager().holdListenerFailures()) {
                var entityId = ids.get(entity.originalIndex);
                core.entityManager().fileEntity(entityId, entity.content, entity.position, null);
                core.entityManager().recordAsked(entityId, level, false);
                insertAtKey(entityId, entity.sfcIndex, entity.position, level);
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
