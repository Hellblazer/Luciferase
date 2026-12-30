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
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.internal.TimingClocks;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityManager;
import com.hellblazer.luciferase.lucien.internal.DelegatingClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A Forest manages multiple spatial index trees, providing coordinated operations across
 * the collection. It supports spatial partitioning strategies, tree distribution policies,
 * and optimized query routing.
 *
 * <p>The Forest class enables advanced multi-tree spatial indexing scenarios such as:
 * <ul>
 *   <li>Distributed spatial indexing across multiple trees</li>
 *   <li>Level-of-detail (LOD) management with different trees for different detail levels</li>
 *   <li>Spatial partitioning with optional overlapping regions</li>
 *   <li>Load balancing across trees based on entity distribution</li>
 * </ul>
 *
 * <p>Entity IDs: an ID names one entity across a forest. The forests of this package give their trees one ID
 * generator, and {@code ForestEntityManager} refuses an ID the forest holds; a caller that builds the trees itself does
 * the same. A query answers with IDs, each once: an entity that two trees hold, as one may while it is moved between
 * them, is one entity, and two entities under one ID cannot be told apart in an answer.
 *
 * <p>Thread Safety: trees can be added, removed and queried concurrently. A tree's index takes writes and reads from
 * several threads. A split, a merge or the removal of a tree holds off writes to each tree it works on: they wait until
 * it has finished, or are refused where waiting could deadlock, and writes to other trees go on. Reads go on too, with
 * one exception: the entity queries of this class and of {@link ForestSpatialQueries} wait while an
 * {@link AdaptiveForest} hands the entities of a split or a merge over, and on a thread that must not wait are refused
 * with {@link IllegalStateException}. An index that no tree of any forest holds any more takes no more writes: they
 * throw {@link IllegalStateException}, until a forest holds it again. So do writes made straight to the index of a split
 * tree. A read made meanwhile is not a snapshot: it can see an entity in the old tree and in the new one.
 *
 * <p>Moves between trees: every move the library makes, {@link #moveEntity} included, copies the entity whole into the
 * new tree under one hold of that index's write lock, writes a departure note in every forest that holds both trees, and
 * only then takes the entity out of the old tree. A move of the caller's own through the trees' indexes, an insert into
 * one and a removal from another, is noted nowhere. The entity queries of this class, of {@link ForestSpatialQueries} and of {@link HierarchicalForest} read the
 * trees one at a time, then read again each tree a note says an entity they have not seen went to, until none is left.
 * So a filter query (region, distance, frustum, all ray hits) reports once an entity that is in the forest and matches
 * throughout the query, and not one that never matches; any other it may report or not. A ranked answer (nearest
 * neighbours, first hit, sorted order) can mix positions from different moments. This does not cover two writers on one
 * entity, a loop of the caller's over the trees, a move of the caller's own, or an index added to the forest while a move
 * into or out of it is already under way. A query can go on as long as one entity keeps leaving every tree before it is read.
 *
 * @param <Key>     The spatial key type (e.g., MortonKey, TetreeKey)
 * @param <ID>      The entity ID type
 * @param <Content> The content type stored with entities
 * @author hal.hildebrand
 */
public class Forest<Key extends SpatialKey<Key>, ID extends EntityID, Content> {
    
    private static final Logger log = LoggerFactory.getLogger(Forest.class);

    /**
     * Single source of truth for all trees: concurrent map keyed by tree ID.
     * Eliminates the dual-structure (CopyOnWriteArrayList + ConcurrentHashMap) that
     * previously allowed readers to observe a tree in one structure but not the other
     * between addTree/removeTree's two non-atomic mutation steps (Luciferase-7wzml.99).
     */
    private final ConcurrentHashMap<String, TreeNode<Key, ID, Content>> treeMap;

    /** Told when the forest itself moves an entity to another of its trees. */
    private final List<EntityMoveListener<ID>> entityMoveListeners =
    new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<Consumer<String>>       treeRemovalListeners =
    new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Hears of an entity that has moved from one of the forest's trees to another, whatever moved it. */
    @FunctionalInterface
    interface EntityMoveListener<ID> {
        void moved(ID entityId, String fromTreeId, String toTreeId, Point3f position);
    }

    /** The departures of this forest's entities, which its queries read ({@link DepartureLog}). */
    final DepartureLog<ID> departures = new DepartureLog<>();

    /** Where a test looks at, or stops, a move of this forest ({@link MoveProbe}). */
    volatile MoveProbe probe = MoveProbe.NONE;

    /** Where a test looks at a query of this forest ({@link QueryProbe}). */
    volatile QueryProbe queryProbe = QueryProbe.NONE;

    void addEntityMoveListener(EntityMoveListener<ID> listener) {
        entityMoveListeners.add(listener);
    }

    /**
     * An entity has been copied from one index into another and is about to be taken out of the first: note it in every
     * forest that holds both, under that forest's tree ids. A forest that holds only the first has the entity no longer,
     * and has nothing to note. To be called once the copy is complete and its lock let go, and before the removal.
     *
     * @param position where the copy is filed
     * @param box      the entity's box, or null for an entity with none: the bounds of the tree it went to grow in each
     *                 of those forests to hold it, or to hold the position
     */
    @SuppressWarnings("unchecked")
    static <I extends EntityID> void depart(I entityId, SpatialIndex<?, I, ?> from, SpatialIndex<?, I, ?> to,
                                            Point3f position, EntityBounds box) {
        var arriving = TreeGates.holdingsOf(to);
        for (var leaving : TreeGates.holdingsOf(from)) {
            var forest = leaving.forest();
            if (forest == null) {
                continue;
            }
            for (var holding : arriving) {
                if (holding.forest() == forest) {
                    ((Forest<?, I, ?>) forest).departed(entityId, leaving.treeId(), holding.treeId(), position, box);
                }
            }
        }
    }

    /**
     * The bounds first, then the note, then what follows a move in this forest: the records of its entity managers, then
     * the levels of a hierarchy. No index is locked: growing a tree's bounds takes that tree node's monitor and the note
     * the log's, both leaves. The bounds are what {@link #routeQuery} and a hierarchy choose trees by.
     */
    void departed(ID entityId, String fromTreeId, String toTreeId, Point3f position, EntityBounds box) {
        var to = treeMap.get(toTreeId);
        if (to != null) {
            if (box != null) {
                to.expandGlobalBounds(box);
            } else if (position != null) {
                to.expandGlobalBounds(new EntityBounds(position, position));
            }
        }
        departures.add(entityId, fromTreeId, toTreeId);
        try {
            entityMoveListeners.forEach(listener -> listener.moved(entityId, fromTreeId, toTreeId, position));
            levelDeparted(entityId, fromTreeId, toTreeId);
        } catch (Throwable e) {
            moveLog().error("Entity {} is now in tree {}, but recording its move from tree {} failed", entityId,
                            toTreeId, fromTreeId, e);
        }
    }

    /** What a tree made to take the entities of {@code source} takes from it; a plain forest's trees take nothing. */
    void inheritProperties(TreeNode<Key, ID, Content> source, TreeMetadata.Builder metadata) {
    }

    /** The levels of a {@link HierarchicalForest} follow a move; a plain forest has none. */
    void levelDeparted(ID entityId, String fromTreeId, String toTreeId) {
    }

    /** Hear of each tree removed from the forest, with whatever it still held, and of each tree emptied. */
    void addTreeRemovalListener(Consumer<String> listener) {
        treeRemovalListeners.add(listener);
    }

    /**
     * Copy an entity into a tree as it is held in {@code source}: content, position, bounds, level, collision shape and
     * movement history, all read before the tree is locked and written under one hold of its write lock
     * ({@link EntityCopy}).
     * A spanned entity takes the level it was spanned at, so that the target spans it there again once split that far.
     * An entity the source reaches from its root is filed so that the root of the target reaches it too, as
     * {@link AbstractSpatialIndex#insertFromRoot} files it. One the source holds below an unsplit or missing node was not
     * reached there, and is copied at the level it is held. The source keeps it, so that a split or a merge that fails
     * has lost nothing. A copy that throws is taken out of the target before the target is let go.
     *
     * @return the copy made, or null, with nothing written, if the source no longer held the entity once it had been read
     */
    EntityCopy<ID, Content> copyEntity(AbstractSpatialIndex<Key, ID, Content> source, ID entityId, Point3f position,
                                       TreeNode<Key, ID, Content> target) {
        var copy = EntityCopy.of(source, entityId, position);
        if (copy == null) {
            moveLog().warn("Entity {} is not copied into tree {}: it was removed from its tree while it was read",
                           entityId, target.getTreeId());
            return null;
        }
        copy.into(target.getSpatialIndex(), probe);
        probe.copied();
        var bounds = copy.bounds();

        // Forest queries choose trees by their bounds, so these have to reach what the tree holds
        if (bounds != null) {
            target.expandGlobalBounds(bounds);
        } else if (target.getGlobalBounds() == null || distanceSquared(target.getGlobalBounds(), position) > 0) {
            target.expandGlobalBounds(new EntityBounds(position, position));
        }
        entityCopied(target.getTreeId(), entityId, position);
        return copy;
    }

    /**
     * Take out of its old tree an entity that has been copied into another. The copy stands whatever happens here: by
     * now it may be the only one, so a failure is logged and not passed on to undo the split or the merge.
     */
    void release(TreeNode<Key, ID, Content> from, ID entityId, TreeNode<Key, ID, Content> to, Point3f position) {
        var toTreeId = to.getTreeId();
        // The box the copy has now: every forest of both trees grows the destination's bounds to it. Read on its own, so
        // that a tree that cannot say it does not keep the move from being noted
        EntityBounds box = null;
        try {
            box = to.getSpatialIndex().getEntityBounds(entityId);
        } catch (Throwable e) {
            moveLog().error("Entity {} is now in tree {}, but its box there could not be read", entityId, toTreeId, e);
        }
        try {
            depart(entityId, from.getSpatialIndex(), to.getSpatialIndex(), position, box);
        } catch (Throwable e) {
            moveLog().error("Entity {} is now in tree {}, but noting its move failed", entityId, toTreeId, e);
        }
        probe.noted();
        try {
            from.getSpatialIndex().removeEntity(entityId);
        } catch (Throwable e) {
            moveLog().error("Entity {} is now in tree {}, but removing it from tree {} failed", entityId, toTreeId,
                      from.getTreeId(), e);
        }
        probe.removed();
        entityReleased(from.getTreeId(), entityId);
    }

    /**
     * A tree of the forest has been emptied: every entity manager of the forest forgets what it no longer holds, without
     * taking its lock.
     */
    void treeEmptied(String treeId) {
        treeRemovalListeners.forEach(listener -> listener.accept(treeId));
    }

    /**
     * Take out whatever an insert that threw had written. The caller holds the index's listener failures around the
     * insert, so one that threw did not finish its write, however much of it is filed: a spanning write can fail once
     * the entity is in some of its nodes.
     */
    static <K extends SpatialKey<K>, I extends EntityID, C> void takeBack(SpatialIndex<K, I, C> index, I entityId) {
        if (index.containsEntity(entityId)) {
            try {
                index.removeEntity(entityId);
            } catch (RuntimeException | Error e) {
                log.warn("Entity {} could not be taken out of the tree that did not take it", entityId, e);
            }
        }
    }

    /**
     * Why these trees may not be merged into one of them, or null if they may. A {@code DynamicForestManager} asks
     * this before it merges a group, so that a forest with merge rules of its own applies them in one place. A plain
     * forest has none.
     *
     * @param treeIds the trees of the group, the one that is to receive the others first
     */
    String mergeRefusal(Collection<String> treeIds) {
        return null;
    }

    /** The most entities a merge may leave in one tree. A plain forest sets no limit. */
    int mergeCap() {
        return Integer.MAX_VALUE;
    }

    /**
     * Why the target cannot be handed the entities of a tree that a manager is removing, or null if it can. A plain
     * forest refuses nothing.
     */
    String removalRefusal(TreeNode<Key, ID, Content> tree, TreeNode<Key, ID, Content> target) {
        return null;
    }

    /** Where {@link #release} reports what it could not do. */
    Logger moveLog() {
        return log;
    }

    /** Told of each entity put into a tree: by {@link #copyEntity}, or by an entity manager's insert or migration. */
    void entityCopied(String treeId, ID entityId, Point3f position) {
    }

    /** Told of each entity taken out of a tree: by {@link #release}, by taking a copy back, or by an entity manager. */
    void entityReleased(String treeId, ID entityId) {
    }

    /** Told of each entity an entity manager has moved to another position within its tree. */
    void entityRepositioned(String treeId, ID entityId, Point3f position) {
    }

    /**
     * The tree that takes an entity at {@code position} which is meant for {@code treeId}: that tree, unless it has been
     * split. A split tree holds no entities, so below it the child whose bounds contain the position takes it, and
     * failing that the nearest child.
     */
    String leafFor(String treeId, Point3f position) {
        var tree = treeMap.get(treeId);
        while (tree != null && tree.isSubdivided()) {
            TreeNode<Key, ID, Content> best = null;
            var nearest = Float.MAX_VALUE;
            for (var childId : tree.getChildTreeIds()) {
                var child = treeMap.get(childId);
                if (child == null) {
                    continue;
                }
                var bounds = child.getTreeBounds();
                if (bounds != null && bounds.containsPoint(position.x, position.y, position.z)) {
                    best = child;
                    break;
                }
                var box = bounds != null ? bounds.toAABB() : child.getGlobalBounds();
                var distance = box == null ? Float.MAX_VALUE : distanceSquared(box, position);
                if (best == null || distance < nearest) {
                    best = child;
                    nearest = distance;
                }
            }
            if (best == null) {
                break; // being split: the children are not linked yet
            }
            tree = best;
        }
        return tree == null ? treeId : tree.getTreeId();
    }

    /** Zero for a point the bounds contain. */
    static float distanceSquared(EntityBounds bounds, Point3f point) {
        var x = Math.max(0, Math.max(bounds.getMinX() - point.x, point.x - bounds.getMaxX()));
        var y = Math.max(0, Math.max(bounds.getMinY() - point.y, point.y - bounds.getMaxY()));
        var z = Math.max(0, Math.max(bounds.getMinZ() - point.z, point.z - bounds.getMaxZ()));
        return x * x + y * y + z * z;
    }
    
    /** Tree ID generator */
    private final AtomicInteger treeIdGenerator;
    
    /**
     * A query of the forest holds this to read, and {@link AdaptiveForest} holds it to write while it takes the entities
     * of a split or a merge out of their old trees. It is held over the whole hand-over, not one entity at a time. No
     * other move of an entity takes it: queries follow moves by the departure notes ({@link #askTrees}).
     */
    final ReentrantReadWriteLock moves = new ReentrantReadWriteLock();

    /** Forest configuration */
    private final ForestConfig config;
    
    /** Forest-wide metadata */
    private final Map<String, Object> forestMetadata;
    
    /** Total entity count across all trees */
    private final AtomicInteger totalEntityCount;
    
    /** The forest's time source; see {@link #setClock}. */
    private volatile Clock clock = Clock.system();

    /** Whether a clock was injected, in which case the trees' spatial indexes are given it too. */
    private volatile boolean clockInjected;

    /** What the tree nodes and metadata built here read time through, so that setClock reaches them. */
    private final Clock forestClock = new DelegatingClock(() -> clock);

    /** Held while the clock is replaced and while a new tree is published and given it, so neither undoes the other. */
    private final Object clockMonitor = new Object();

    /**
     * Create a new Forest with the specified configuration.
     *
     * @param config the forest configuration
     */
    public Forest(ForestConfig config) {
        this.config = Objects.requireNonNull(config, "Forest config cannot be null");
        this.treeMap = new ConcurrentHashMap<>();
        this.treeIdGenerator = new AtomicInteger(0);
        this.forestMetadata = new ConcurrentHashMap<>();
        this.totalEntityCount = new AtomicInteger(0);
        
        log.info("Created Forest with configuration: {}", config);
    }
    
    /**
     * Create a new Forest with the specified configuration and time source.
     *
     * @param config the forest configuration
     * @param clock  the time source, as if passed to {@link #setClock}
     */
    public Forest(ForestConfig config, Clock clock) {
        this(config);
        setClock(clock);
    }

    /**
     * Inject a clock for deterministic time (Luciferase-mt7hi). It times the forest and its tree nodes, and it is given
     * to the spatial index of every tree in the forest, including trees added later. A forest that was never given a
     * clock leaves each index's clock alone.
     * <p>
     * The trees' indexes time work with {@link Clock#nanoTime()}, so {@link Clock#fixed} is refused. {@code Clock} has
     * a default {@code nanoTime()} that reads the system, so a clock written as a lambda sets the millisecond
     * timestamps only; the durations still run on real time.
     *
     * @param clock the clock to use
     * @throws NullPointerException     if the clock is null
     * @throws IllegalArgumentException if the clock has no {@code nanoTime()}, or is this forest's own
     *                                  {@link #clock()}; nothing changes
     */
    public void setClock(Clock clock) {
        Objects.requireNonNull(clock, "clock cannot be null");
        DelegatingClock.refuseSelf(clock, forestClock);
        TimingClocks.requireTiming(clock);
        synchronized (clockMonitor) {
            this.clock = clock;
            this.clockInjected = true;
            treeMap.values().forEach(tree -> tree.getSpatialIndex().setClock(clock));
        }
    }

    /**
     * @return a clock that reads whatever clock this forest currently holds
     */
    protected Clock clock() {
        return forestClock;
    }

    /**
     * Create a new Forest with default configuration.
     */
    public Forest() {
        this(ForestConfig.defaultConfig());
    }
    
    /**
     * Add a new tree to the forest.
     *
     * @param spatialIndex the spatial index to add
     * @param metadata optional metadata for the tree; if it was built with neither a timestamp nor a clock, no forest
     *                 has stored it, and this forest has been given a clock, the tree stores a copy stamped by the
     *                 forest's clock. Otherwise the tree stores this instance, and its timestamp stands from then on
     * @return the ID assigned to the new tree
     */
    public String addTree(AbstractSpatialIndex<Key, ID, Content> spatialIndex, TreeMetadata metadata) {
        return addTree(spatialIndex, metadata, tree -> {
        });
    }

    /**
     * {@link #addTree(AbstractSpatialIndex, TreeMetadata)}, with what a subclass records of the tree's node before the
     * tree can be seen, as {@link #treePublishing} does for what needs the ID alone.
     */
    String addTree(AbstractSpatialIndex<Key, ID, Content> spatialIndex, TreeMetadata metadata,
                   Consumer<TreeNode<Key, ID, Content>> unpublished) {
        var treeId = generateTreeId(metadata);
        var treeNode = new TreeNode<>(treeId, spatialIndex, forestClock);
        
        // Store metadata in the tree node
        if (metadata != null) {
            var stored = clockInjected && metadata.restampable() ? metadata.stampedBy(forestClock) : metadata;
            stored.recorded();
            treeNode.setMetadata("metadata", stored);
        }
        
        // Single atomic publication via treeMap; no dual-structure inconsistency window.
        synchronized (clockMonitor) {
            // The clock goes to the index first: nothing is published if the index refuses it.
            if (clockInjected) {
                spatialIndex.setClock(clock);
            }
            // An index that left a forest takes writes again once a tree holds it
            TreeGates.hold(spatialIndex, this, treeId);
            treePublishing(treeId, metadata);
            unpublished.accept(treeNode);
            treeMap.put(treeId, treeNode);
        }
        
        // Update statistics
        treeNode.refreshStatistics();
        updateTotalEntityCount();
        
        log.info("Added tree {} to forest (type: {})", treeId, 
                metadata != null ? metadata.getTreeType() : "unknown");
        
        return treeId;
    }
    
    /**
     * A tree is about to be published. What a subclass records about a tree for a move into it or out of it is recorded
     * here, since a mover can take an entity into the tree as soon as it can be seen.
     */
    void treePublishing(String treeId, TreeMetadata metadata) {
    }

    /**
     * Add a tree without metadata.
     *
     * @param spatialIndex the spatial index to add
     * @return the ID assigned to the new tree
     */
    public String addTree(AbstractSpatialIndex<Key, ID, Content> spatialIndex) {
        return addTree(spatialIndex, null);
    }
    
    /**
     * Remove a tree from the forest, with whatever it holds.
     * <p>
     * A tree that has been split is not removed while it has children: they would have no parent to merge back into.
     * The call logs why and returns false. Removing a child is allowed; the set it belonged to is then incomplete, and
     * an {@link AdaptiveForest} does not merge it back.
     * <p>
     * The call waits until no write to the tree, split of it or merge of it is under way. A call that must not wait, made
     * from inside a write to a tree, a split or a merge (a listener), by a thread that holds the lock of one of this
     * forest's trees (a visitor), or from inside an entity manager's write, logs why and returns false where it would have to.
     * <p>
     * The removed tree's index can still be read. Writes to it throw {@link IllegalStateException}, unless a tree of
     * this or another forest still holds it.
     *
     * @param treeId the ID of the tree to remove
     * @return true if the tree was removed, false if not found, if it is split, or if it is in use and cannot be
     *         waited for
     */
    public boolean removeTree(String treeId) {
        var found = treeMap.get(treeId);
        if (found == null) {
            return false;
        }
        // The tree goes only when nothing is writing to it, splitting it or merging it
        try (var gates = TreeGates.exclusive(List.of(found.getSpatialIndex()), !mustNotWait())) {
            if (gates == null) {
                log.warn("Tree {} is not removed: it is in use, and this thread must not wait for it: {}", treeId,
                         TreeGates.WHY_NOT_WAIT);
                return false;
            }
            return retract(treeId);
        }
    }

    /**
     * Move an entity from one of this forest's trees to another, with all it carries: content, position, bounds, level,
     * collision shape and movement history. It is copied whole into the destination under one hold of that index's write
     * lock, the move is noted in every forest that holds both trees, and only then is it taken out of the source, so
     * that a query of the forest made meanwhile finds it once. This is how a caller moves an entity between trees: an
     * insert into one tree's index and a removal from another's is noted nowhere, and a query can miss the entity while
     * they are made.
     * <p>
     * The entity keeps its position; update it afterwards to move it in space. A move DSOC has deferred in the source is
     * applied first. The destination's bounds grow to hold the entity, and the records of the forest's entity managers
     * and the levels of a hierarchy follow it. A destination that does not take all of the entity takes none: the
     * failure, a change listener's included, comes out of this method and the entity stays in the source.
     * <p>
     * The call waits while either tree is being split, merged or removed.
     *
     * @param entityId   the entity to move
     * @param fromTreeId the tree that holds it
     * @param toTreeId   the tree to move it to
     * @return true if it was moved; false, with nothing changed, if the forest does not hold both trees or they are one,
     *         the source does not hold the entity, the destination already holds the ID or takes no writes, as a split
     *         tree does not, or this thread must not wait for a tree: it is inside a write to a tree (a listener), a
     *         split, a merge or an entity manager's write, or holds the lock of one of the forest's indexes. Another
     *         writer may remove the entity from the source while this call runs, and the two are not excluded. If the
     *         removal lands before this call has read the entity, the call returns false after it has applied the source's
     *         deferred moves, and nothing is copied. If it lands later, while the entity is being copied, the removal and
     *         this call both report success, the entity is left in the destination, and a manager that removed it no
     *         longer tracks it
     */
    public boolean moveEntity(ID entityId, String fromTreeId, String toTreeId) {
        Objects.requireNonNull(entityId, "entityId cannot be null");
        var sourceTree = treeMap.get(fromTreeId);
        var targetTree = treeMap.get(toTreeId);
        if (sourceTree == null || targetTree == null || sourceTree == targetTree) {
            log.warn("Entity {} is not moved from tree {} to tree {}: the forest does not hold two such trees",
                     entityId, fromTreeId, toTreeId);
            return false;
        }
        if (mustNotWait()) {
            log.warn("Entity {} is not moved from tree {} to tree {}: this thread must not wait for a tree: {}",
                     entityId, fromTreeId, toTreeId, TreeGates.WHY_NOT_WAIT);
            return false;
        }
        var source = sourceTree.getSpatialIndex();
        var target = targetTree.getSpatialIndex();
        try (var gates = TreeGates.shared(List.of(source, target), true)) {
            // A removal, a merge or a split may have taken a tree of the move from the forest while this waited for it
            if (treeMap.get(fromTreeId) != sourceTree || treeMap.get(toTreeId) != targetTree
            || TreeGates.closedTo(target) != null) {
                log.warn("Entity {} is not moved from tree {} to tree {}: a tree of the move is gone or split",
                         entityId, fromTreeId, toTreeId);
                return false;
            }
            // Every refusal comes before anything is written, the deferred moves included
            if (!source.containsEntity(entityId)) {
                return false;
            }
            if (target.containsEntity(entityId)) {
                log.warn("Entity {} stays in tree {}: tree {} already holds that ID", entityId, fromTreeId, toTreeId);
                return false;
            }
            // A move DSOC has deferred is pending in the source's index, and would be dropped with the entity
            source.applyDeferredMoves();
            var position = source.getEntityPosition(entityId);
            if (position == null || copyEntity(source, entityId, position, targetTree) == null) {
                return false; // removed while the call ran
            }
            release(sourceTree, entityId, targetTree, position);
            return true;
        }
    }

    /**
     * Whether this thread is inside a write to a tree, a split or a merge, of this forest or another, is inside a manager
     * write, or holds the lock of one of this forest's indexes, as a traversal of it does. Such a thread must not wait
     * for a tree: whoever holds it may be waiting for this thread.
     */
    boolean mustNotWait() {
        return TreeGates.mustNotWait(treeMap.values().stream().map(TreeNode::getSpatialIndex).toList());
    }

    /**
     * Drop what a subclass keeps of a tree that has just left the forest. Called before the tree's gate is let go, so
     * that whoever waited for the gate finds none of it.
     */
    void retracted(TreeNode<Key, ID, Content> tree) {
    }

    /** Say why the index of a tree that has just been removed takes no writes. The caller still holds its gate. */
    void retired(TreeNode<Key, ID, Content> tree, String reason) {
        if (!treeMap.containsKey(tree.getTreeId())) {
            TreeGates.retire(tree.getSpatialIndex(), "its tree " + tree.getTreeId() + " " + reason);
        }
    }

    /** Remove the tree. The caller holds its gate. */
    private boolean retract(String treeId) {
        var current = treeMap.get(treeId);
        if (current != null && current.isSubdivided()) {
            log.warn("Tree {} is not removed: it is split, and its {} children belong to it", treeId,
                     current.getChildTreeIds().size());
            return false;
        }
        var treeNode = treeMap.remove(treeId);
        if (treeNode != null) {
            // treeMap.remove is the single atomic retraction; no dual-structure step needed.
            // Writes to the index are refused once no tree of any forest holds it
            TreeGates.release(treeNode.getSpatialIndex(), this, treeId,
                              "its tree " + treeId + " has been removed from the forest");
            retracted(treeNode);

            // Update neighbor relationships
            for (var neighbor : treeNode.getNeighbors()) {
                var neighborNode = treeMap.get(neighbor);
                if (neighborNode != null) {
                    neighborNode.removeNeighbor(treeId);
                }
            }
            
            updateTotalEntityCount();
            treeRemovalListeners.forEach(listener -> listener.accept(treeId));
            log.info("Removed tree {} from forest", treeId);
            return true;
        }
        return false;
    }
    
    /**
     * Get a tree by its ID.
     *
     * @param treeId the tree ID
     * @return the tree node, or null if not found
     */
    public TreeNode<Key, ID, Content> getTree(String treeId) {
        return treeMap.get(treeId);
    }
    
    /**
     * Get all trees in the forest.
     *
     * @return unmodifiable list of all trees
     */
    public List<TreeNode<Key, ID, Content>> getAllTrees() {
        return treeMap.values().stream()
                      .sorted(Comparator.comparing(TreeNode::getTreeId))
                      .collect(Collectors.toUnmodifiableList());
    }
    
    /**
     * Get the number of trees in the forest.
     *
     * @return the tree count
     */
    public int getTreeCount() {
        return treeMap.size();
    }
    
    /**
     * Get the total entity count across all trees.
     *
     * @return the total entity count
     */
    public int getTotalEntityCount() {
        return totalEntityCount.get();
    }
    
    /**
     * Find all entities in the given spatial region, aggregated across all trees in
     * this forest: an entity with bounds whose box meets the region, as its tree's
     * index answers, and an entity without whose position lies inside it.
     * <p>
     * Uses {@link com.hellblazer.luciferase.lucien.SpatialIndex#bounding(Spatial)}
     * for the node-level prune (cube, sphere, AABB, parallelepiped, tetrahedron
     * all dispatched correctly via {@code doesNodeIntersectVolume}), then
     * post-filters each candidate entity by its box, or with none its position,
     * against the region's geometry. The previous implementation silently coerced every
     * non-cube region to {@code new Spatial.Cube(0, 0, 0, 1)} and returned
     * entities only from the unit cube at the origin regardless of the
     * caller's actual query (Luciferase-lgs).
     * <p>
     * A tree that has never held a box is skipped when the region does not reach the extent of the positions written
     * to its index ({@code EntityManager.positionExtent}), which follows every write, as the tree's global bounds need
     * not. A tree that has held one is always asked, as a box can reach past its entity's position. An entity a direct
     * write of a tree's entity manager moved is not in the nodes around its position, so such entities
     * of each tree asked are tested too.
     * <p>
     * An entity that is moving between trees is followed (see the class comment).
     * <p>
     * Results are deduplicated across trees by entity ID. Currently supports
     * {@link Spatial.Cube}, {@link Spatial.Sphere}, {@link Spatial.aabb},
     * {@link Spatial.Parallelepiped}, and any {@link Spatial.aabt}; other
     * shapes fall back to AABB-of-region containment.
     *
     * @param region the spatial region to search
     * @return distinct entity IDs in {@code region}
     */
    public List<ID> findEntitiesInRegion(Spatial region) {
        return betweenMoves(() -> {
            var box = VolumeBounds.from(region);
            var reach = box == null ? null : reach(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(),
                                                   box.maxZ());
            // The extent is of positions written; a box can reach the region from a position outside it, so a tree that
            // has held a box is asked too
            var seen = new HashSet<ID>(); // the answer so far: the trees are read one after another, on this thread
            return askTrees(treeMap::values, treeId -> true,
                            tree -> reach == null || mayHoldIn(tree, reach)
                            || tree.getSpatialIndex().getEntityManager().mayHaveBoundedEntities(),
                            sofar -> (tree, searched) -> inRegion(tree, region, seen, searched),
                            Function.identity(), trees -> null);
        });
    }

    /** One tree's part of a region query: what it holds in the region and no tree read before it did. */
    private List<ID> inRegion(TreeNode<Key, ID, Content> tree, Spatial region, Set<ID> seen, Runnable searched) {
        var spatialIndex = tree.getSpatialIndex();
        var results = new ArrayList<ID>();
        // Seen once it is in the answer: a tree that holds the id outside the region does not hide it from one that holds
        // it inside
        Consumer<ID> test = id -> {
            if (isInRegion(spatialIndex, id, region) && seen.add(id)) {
                results.add(id);
            }
        };

        spatialIndex.getEntityManager().entitiesAwayFromNodes().forEach(test);
        spatialIndex.bounding(region).forEach(node -> node.entityIds().forEach(test));
        searched.run();
        return results;
    }

    /** Whether the entity's box meets the region, or with no box its position is in it. */
    private boolean isInRegion(AbstractSpatialIndex<Key, ID, Content> index, ID id, Spatial region) {
        var box = index.getEntityBounds(id);
        if (box != null) {
            return Spatial.meetsBox(region, box);
        }
        var position = index.getEntityPosition(id);
        return position != null && regionContainsPoint(region, position);
    }

    /**
     * Test whether a {@link Spatial} region contains a point. Dispatches per
     * Spatial subclass; falls back to AABB-of-region containment for unknown
     * shapes (e.g. {@link Spatial.Tetrahedron}, whose true point-in-tet test
     * is not implemented here).
     */
    private static boolean regionContainsPoint(Spatial region, Point3f p) {
        return switch (region) {
            case Spatial.Cube cube ->
                p.x >= cube.originX() && p.x <= cube.originX() + cube.extent()
                && p.y >= cube.originY() && p.y <= cube.originY() + cube.extent()
                && p.z >= cube.originZ() && p.z <= cube.originZ() + cube.extent();
            case Spatial.Sphere sphere -> {
                var dx = p.x - sphere.centerX();
                var dy = p.y - sphere.centerY();
                var dz = p.z - sphere.centerZ();
                yield (dx * dx + dy * dy + dz * dz) <= (sphere.radius() * sphere.radius());
            }
            case Spatial.aabb box ->
                p.x >= box.originX() && p.x <= box.extentX()
                && p.y >= box.originY() && p.y <= box.extentY()
                && p.z >= box.originZ() && p.z <= box.extentZ();
            case Spatial.Parallelepiped para ->
                p.x >= para.originX() && p.x <= para.originX() + para.extentX()
                && p.y >= para.originY() && p.y <= para.originY() + para.extentY()
                && p.z >= para.originZ() && p.z <= para.originZ() + para.extentZ();
            default -> {
                // Fallback: AABB-of-region containment. Conservative — over-includes
                // for shapes whose AABB is strictly larger than the volume itself
                // (e.g. Tetrahedron). Better than the previous "silently return origin
                // cube" behaviour.
                var vb = VolumeBounds.from(region);
                yield vb != null
                    && p.x >= vb.minX() && p.x <= vb.maxX()
                    && p.y >= vb.minY() && p.y <= vb.maxY()
                    && p.z >= vb.minZ() && p.z <= vb.maxZ();
            }
        };
    }
    
    /**
     * Run a query with no hand-over of a split or a merge running (see {@link #moves}). It waits while an
     * {@link AdaptiveForest} takes entities out of their old trees, unless this thread {@link #mustNotWait must not
     * wait}: the split or merge may then be waiting for it.
     *
     * @throws IllegalStateException if it would have to wait and must not
     */
    <T> T betweenMoves(Supplier<T> query) {
        var read = moves.readLock();
        if (mustNotWait()) {
            // tryLock goes ahead of a hand-over that is only queued, so this fails only while one is running
            if (!read.tryLock()) {
                throw new IllegalStateException("a split or a merge is taking entities out of their old trees, and this "
                                                + "thread's query must not wait for it: " + TreeGates.WHY_NOT_WAIT);
            }
        } else {
            read.lock();
        }
        try {
            return query.get();
        } finally {
            read.unlock();
        }
    }

    /**
     * Find K nearest neighbors to a point across all trees. The search is position-based, as an index's
     * k-nearest-neighbour search is: an entity with bounds is measured to its position, not to its box. An entity that is
     * moving between trees is followed, and the answer can mix positions from different moments (see the class comment).
     * With no distance limit, every tree is read, under its read lock.
     *
     * @param point the query point
     * @param k the number of neighbors to find
     * @return list of K nearest entity IDs
     */
    public List<ID> findKNearestNeighbors(Point3f point, int k) {
        return betweenMoves(() -> {
            var found = this.<Neighbor<ID>>askTrees(treeMap::values, treeId -> true, tree -> true, sofar -> {
                var bound = searchBound(sofar, k, Float.MAX_VALUE);
                return (tree, searched) -> neighborsIn(tree, point, k, bound, Float.MAX_VALUE, searched);
            }, Neighbor::entityId, trees -> null);
            return nearest(found, k);
        });
    }

    /** An entity one tree answered a distance query with, and how far its position is. */
    record Neighbor<ID>(ID entityId, double distance) {
    }

    /**
     * One tree's part of a k-nearest-neighbour search.
     *
     * @param within   how far the tree is searched
     * @param limit    how far an entity may be and be in the answer
     * @param searched run when the tree has been searched, before the positions are read
     */
    static <I extends EntityID> List<Neighbor<I>> neighborsIn(TreeNode<?, I, ?> tree, Point3f point, int k,
                                                              float within, float limit, Runnable searched) {
        var spatialIndex = tree.getSpatialIndex();
        var found = new ArrayList<Neighbor<I>>();
        var nearby = spatialIndex.kNearestNeighbors(point, k, within);
        searched.run();
        for (var entityId : nearby) {
            var position = spatialIndex.getEntityPosition(entityId);
            if (position != null) {
                var distance = point.distance(position);
                if (distance <= limit) {
                    found.add(new Neighbor<>(entityId, distance));
                }
            }
        }
        return found;
    }

    /**
     * How far a tree read again need be searched: once k entities are found, nothing farther than the k-th nearest of
     * them can enter the answer.
     */
    static <I> float searchBound(List<Neighbor<I>> found, int k, float limit) {
        if (k <= 0 || found.size() < k) {
            return limit;
        }
        var nearest = nearest(found, k);
        if (nearest.size() < k) {
            return limit;
        }
        var kth = nearest.getLast();
        var distance = found.stream()
                            .filter(neighbor -> neighbor.entityId().equals(kth))
                            .mapToDouble(Neighbor::distance)
                            .min()
                            .orElseThrow();
        return Math.min(limit, Math.nextUp((float) distance));
    }

    /**
     * The k nearest of what the trees answered, each entity once: two trees can answer with one entity while it moves.
     */
    static <I> List<I> nearest(List<Neighbor<I>> found, int k) {
        return found.stream()
                    .sorted(Comparator.comparingDouble(Neighbor<I>::distance))
                    .map(Neighbor<I>::entityId)
                    .distinct()
                    .limit(k)
                    .collect(Collectors.toList());
    }

    /** The notes written when a read of a tree began and when it had ended. */
    private record Read(long start, long end) {
    }

    /** What one read of a tree found: its part of the answer, and which of the ids looked for the tree holds. */
    private record Answer<T, I>(String treeId, List<T> part, List<I> held, Read read) {
    }

    /**
     * Ask the trees of this forest, one at a time or several at once, and ask again those that an entity not yet seen may
     * have moved to while the query ran. A mover copies an entity into its destination, writes a departure note
     * ({@link DepartureLog}), and only then takes it out of its source, so an entity that a read of its source no longer
     * finds has a note naming where it went. An entity is seen once a read that held a tree's read lock found the tree
     * holding it: that tree's search has judged it, whether the answer has it or not. A tree {@code mayAnswer} rules
     * out is not locked, and judges what it holds without saying which ({@link #readTree}). Each further round is for
     * entities no read has seen, so different entities moving steadily cannot prolong a query; one that leaves every
     * tree before it is read can.
     *
     * @param list    the trees, listed once, after the notes are marked
     * @param inScope   whether a tree a note names is one this query reads
     * @param mayAnswer whether a tree may hold an answer now, judged without its lock and afresh at each read; see
     *                  {@link #readTree}
     * @param asking  how to ask a tree, given what has been found so far; it runs what it is handed once it has searched
     *                the tree
     * @param idOf    the entity of one hit
     * @param pool    where to make the first reads for this many trees, or null for this thread
     * @return the hits of every read; an entity can be in them more than once
     * @throws RuntimeException if a tree's query fails: it is thrown as the tree threw it, with no partial answer
     */
    <T> List<T> askTrees(Supplier<? extends Collection<TreeNode<Key, ID, Content>>> list, Predicate<String> inScope,
                         Predicate<TreeNode<Key, ID, Content>> mayAnswer,
                         Function<List<T>, BiFunction<TreeNode<Key, ID, Content>, Runnable, List<T>>> asking,
                         Function<T, ID> idOf,
                         IntFunction<Executor> pool) {
        var probes = queryProbe;
        var cursor = departures.tail(); // before the trees are listed
        var trees = List.copyOf(list.get());
        probes.listed();

        var reads = new HashMap<String, Read>();
        var found = new ArrayList<T>();
        // The ids some read has seen under its lock: those found, gathered once there is a note to hold them against,
        // and those a tree read again was found to hold
        var seen = new HashSet<ID>();
        Consumer<Answer<T, ID>> take = answer -> {
            reads.put(answer.treeId(), answer.read());
            found.addAll(answer.part());
            seen.addAll(answer.held());
        };
        var gathered = 0; // of the hits found, those whose ids are in seen

        var ask = asking.apply(List.of());
        var executor = pool.apply(trees.size());
        if (executor == null) {
            trees.forEach(tree -> take.accept(readTree(tree, mayAnswer, ask, Set.of(), probes)));
        } else {
            var futures = trees.stream()
                               .map(tree -> CompletableFuture.supplyAsync(
                               () -> readTree(tree, mayAnswer, ask, Set.of(), probes), executor))
                               .toList();
            futures.forEach(future -> take.accept(joined(future)));
        }

        Set<ID> open = null; // any entity
        for (var round = 1;; round++) {
            var noted = new LinkedHashMap<ID, List<DepartureLog.Note<ID>>>();
            var first = cursor.next;
            for (; first != null && gathered < found.size(); gathered++) {
                seen.add(idOf.apply(found.get(gathered)));
            }
            for (var note = first; note != null; note = note.next) {
                cursor = note;
                if (!seen.contains(note.id) && (open == null || open.contains(note.id))) {
                    noted.computeIfAbsent(note.id, id -> new ArrayList<>(1)).add(note);
                }
            }
            probes.walked(round);

            open = new LinkedHashSet<>();
            var again = new LinkedHashSet<String>();
            for (var departed : noted.entrySet()) {
                // Settled: every tree it left was read to the end before it was noted to be leaving
                if (departed.getValue().stream().allMatch(note -> {
                    var read = reads.get(note.from);
                    return read != null && read.end() < note.seq;
                })) {
                    continue;
                }
                open.add(departed.getKey());
                for (var note : departed.getValue()) {
                    var read = reads.get(note.to);
                    if (inScope.test(note.to) && (read == null || read.start() < note.seq)) {
                        again.add(note.to);
                    }
                }
            }
            probes.scanned(round);
            if (again.isEmpty()) {
                return found;
            }

            var next = asking.apply(Collections.unmodifiableList(found));
            for (var treeId : again) {
                var tree = treeMap.get(treeId);
                if (tree == null) {
                    // gone from the forest: counted as read, and what left it has a note
                    var start = departures.tail().seq;
                    reads.put(treeId, new Read(start, departures.tail().seq));
                    continue;
                }
                take.accept(readTree(tree, mayAnswer, next, open, probes));
            }
        }
    }

    /**
     * One read of one tree, under its index's read lock from the search to the last look at what it found, so that
     * nothing it lists is taken away in between.
     * <p>
     * A tree {@code mayAnswer} rules out is neither locked nor searched: the query waits for no write to it. The region,
     * within-distance, ray and frustum queries, a k-nearest-neighbour search with a distance limit and the hierarchical
     * queries rule trees out; {@link #findKNearestNeighbors} and a search with no limit read every tree.
     * {@code mayAnswer} reads only what is read without a lock, the extent of the positions written to the tree's index
     * and whether it has ever held a box, and both cover a write before the write can be seen. The
     * read's start is marked before the tree is judged, which makes this as sound as a read under the lock. An entity
     * in the tree from that mark to the end mark is judged by it, its position or its box being covered already. One
     * that arrives later has its copy written here, which grows the extent, before the note of its move is written, so
     * that note falls inside this read's window and the tree is judged again, afresh and never by what was decided
     * before. One that leaves did so after its note, which the walk of the notes follows. A tree not locked is not asked
     * which of the entities looked for it holds, so one of them moving on is settled by the read's end mark as any other
     * entity is.
     */
    private <T> Answer<T, ID> readTree(TreeNode<Key, ID, Content> tree,
                                       Predicate<TreeNode<Key, ID, Content>> mayAnswer,
                                       BiFunction<TreeNode<Key, ID, Content>, Runnable, List<T>> ask, Set<ID> open,
                                       QueryProbe probes) {
        var treeId = tree.getTreeId();
        var index = tree.getSpatialIndex();
        var start = departures.tail().seq; // before the tree is judged
        probes.beforeLock(treeId);
        List<T> part = List.of();
        List<ID> held = List.of();
        var asked = mayAnswer.test(tree);
        probes.judged(treeId);
        if (asked) {
            var lock = TreeGates.lockOf(index).readLock();
            lock.lock();
            try {
                part = ask.apply(tree, () -> probes.searched(treeId));
                held = open.isEmpty() ? List.of() : open.stream().filter(index::containsEntity).toList();
            } finally {
                lock.unlock();
            }
        }
        probes.afterUnlock(treeId);
        return new Answer<>(treeId, part, held, new Read(start, departures.tail().seq));
    }

    /**
     * The answer of one tree's part of a parallel query. A failure is thrown as the tree threw it, so that the query does
     * not answer from the other trees alone. The wait ignores interrupts and leaves the interrupt status set.
     */
    private static <T> T joined(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            switch (e.getCause()) {
                case RuntimeException cause -> throw cause;
                case Error cause -> throw cause;
                default -> throw e;
            }
        }
    }

    /**
     * Route a query to the trees whose global bounds it overlaps, and to those whose entities it may reach: an entity
     * written through a tree's index does not grow the global bounds, but it does grow the extent of the positions
     * written to the index.
     *
     * @param queryBounds the spatial bounds of the query
     * @return stream of trees that potentially contain relevant data
     */
    public Stream<TreeNode<Key, ID, Content>> routeQuery(EntityBounds queryBounds) {
        return treeMap.values().stream()
            .filter(tree -> {
                var treeBounds = tree.getGlobalBounds();
                return (treeBounds != null && boundsOverlap(queryBounds, treeBounds))
                || mayHoldIn(tree, queryBounds);
            });
    }
    
    /**
     * Establish a neighbor relationship between two trees.
     *
     * @param treeId1 first tree ID
     * @param treeId2 second tree ID
     * @return true if the relationship was established
     */
    public boolean addNeighborRelationship(String treeId1, String treeId2) {
        var tree1 = treeMap.get(treeId1);
        var tree2 = treeMap.get(treeId2);
        
        if (tree1 != null && tree2 != null && !treeId1.equals(treeId2)) {
            tree1.addNeighbor(treeId2);
            tree2.addNeighbor(treeId1);
            return true;
        }
        return false;
    }
    
    /**
     * Remove a neighbor relationship between two trees.
     *
     * @param treeId1 first tree ID
     * @param treeId2 second tree ID
     * @return true if the relationship was removed
     */
    public boolean removeNeighborRelationship(String treeId1, String treeId2) {
        var tree1 = treeMap.get(treeId1);
        var tree2 = treeMap.get(treeId2);
        
        if (tree1 != null && tree2 != null) {
            tree1.removeNeighbor(treeId2);
            tree2.removeNeighbor(treeId1);
            return true;
        }
        return false;
    }
    
    /**
     * Refine (subdivide) all elements at the specified spatial key across all trees.
     *
     * <p>This method is used during cross-partition 2:1 balance refinement when a spatial element
     * at the given key needs to be subdivided into smaller child elements to satisfy balance
     * constraints. The refinement operation marks trees containing the key for refinement.
     *
     * <p>The refinement operation:
     * <ul>
     *   <li>Searches all trees in the forest for the spatial key</li>
     *   <li>Marks trees containing the key for refinement via metadata</li>
     *   <li>Logs refinement operations for debugging</li>
     *   <li>Updates forest statistics after refinement</li>
     * </ul>
     *
     * <p>Note: The actual subdivision of spatial elements is handled by the spatial index
     * implementation (Octree, Tetree, etc.) during subsequent balance operations. This method
     * prepares the forest state for refinement by marking affected trees.
     *
     * <p>Thread Safety: This method is thread-safe. It iterates over trees via treeMap.values(), which is always consistent with the map.
     *
     * @param key the spatial key to refine - trees containing this key will be marked
     * @return true if refinement was applied (key found in at least one tree), false otherwise
     *
     * @throws NullPointerException if key is null
     */
    public boolean refine(Key key) {
        Objects.requireNonNull(key, "Refinement key cannot be null");

        var refined = false;

        // Search all trees for the specified spatial key
        for (var tree : treeMap.values()) {
            var spatialIndex = tree.getSpatialIndex();

            // Check if this tree's spatial index contains the key
            if (spatialIndex.containsSpatialKey(key)) {
                refined = true;

                // Mark this tree as having undergone refinement
                tree.setMetadata("refined_at_key_" + key, true);

                log.debug("Refined spatial key {} in tree {}", key, tree.getTreeId());
            }
        }

        if (refined) {
            // Update statistics after marking trees for refinement
            refreshAllStatistics();
            log.info("Forest refinement applied for key {}: {} tree(s) updated",
                    key, treeMap.size());
        }

        return refined;
    }

    /**
     * Refresh statistics for all trees.
     */
    public void refreshAllStatistics() {
        for (var tree : treeMap.values()) {
            tree.refreshStatistics();
        }
        updateTotalEntityCount();
    }
    
    /**
     * Get forest-wide statistics.
     *
     * @return map of statistic names to values
     */
    public Map<String, Object> getForestStatistics() {
        var stats = new HashMap<String, Object>();
        stats.put("treeCount", treeMap.size());
        stats.put("totalEntityCount", totalEntityCount.get());
        stats.put("configuration", config.toString());
        
        // Aggregate tree statistics
        var totalNodes = 0L;
        var maxDepth = 0;
        
        for (var tree : treeMap.values()) {
            totalNodes += tree.getNodeCount();
            maxDepth = Math.max(maxDepth, tree.getMaxDepth());
        }
        
        stats.put("totalNodeCount", totalNodes);
        stats.put("maxTreeDepth", maxDepth);
        stats.put("averageEntitiesPerTree", treeMap.isEmpty() ? 0 : 
            totalEntityCount.get() / (double) treeMap.size());
        
        return stats;
    }
    
    /**
     * Set forest-wide metadata.
     *
     * @param key the metadata key
     * @param value the metadata value
     * @return the previous value, if any
     */
    public Object setForestMetadata(String key, Object value) {
        return forestMetadata.put(key, value);
    }
    
    /**
     * Get forest-wide metadata.
     *
     * @param key the metadata key
     * @return the metadata value, or null if not set
     */
    public Object getForestMetadata(String key) {
        return forestMetadata.get(key);
    }
    
    /**
     * Get all forest metadata.
     *
     * @return unmodifiable view of forest metadata
     */
    public Map<String, Object> getAllForestMetadata() {
        return Collections.unmodifiableMap(forestMetadata);
    }
    
    /**
     * Get the forest configuration.
     *
     * @return the forest configuration
     */
    public ForestConfig getConfig() {
        return config;
    }
    
    // Helper methods
    
    /**
     * Generate a deterministic tree ID from metadata and a per-forest monotone counter.
     *
     * <p><strong>Scope:</strong> IDs are unique <em>within a single Forest instance</em>. Two
     * independently constructed Forest instances both start their counter at zero, so a tree added
     * first to Forest A and first to Forest B will receive the same ID string. Callers that cross
     * Forest boundaries — distributed ghost layers, shared registries, gRPC balance clients — must
     * namespace the returned ID with a Forest-level identifier (e.g. a UUID assigned to the Forest
     * at construction) before using it as a global key (Luciferase-7wzml.100).
     */
    private String generateTreeId(TreeMetadata metadata) {
        var id = treeIdGenerator.getAndIncrement();

        // Simple, readable, deterministic ID. The per-forest counter guarantees within-forest
        // uniqueness. SHA-256 hashing was removed (Luciferase-7wzml.100): it added no
        // uniqueness beyond the counter and silently swallowed NoSuchAlgorithmException.
        if (metadata != null && metadata.getName() != null) {
            return metadata.getName() + "_" + id;
        }
        return "tree_" + id;
    }
    
    private void updateTotalEntityCount() {
        var count = treeMap.values().stream()
            .mapToInt(TreeNode::getEntityCount)
            .sum();
        totalEntityCount.set(count);
    }
    

    /** Whether {@code tree} may hold an entity whose position is in {@code box}. */
    static boolean mayHoldIn(TreeNode<?, ?, ?> tree, EntityBounds box) {
        var extent = tree.getSpatialIndex().getEntityManager().positionExtent();
        return extent != null && boundsOverlap(box, extent);
    }

    /**
     * The box of a query, widened by the rounding a test of a position against the query may allow, so that no tree
     * with a position the query accepts is skipped.
     */
    static EntityBounds reach(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        var x = 4 * Math.ulp(Math.max(Math.abs(minX), Math.abs(maxX)));
        var y = 4 * Math.ulp(Math.max(Math.abs(minY), Math.abs(maxY)));
        var z = 4 * Math.ulp(Math.max(Math.abs(minZ), Math.abs(maxZ)));
        return new EntityBounds(new Point3f(minX - x, minY - y, minZ - z), new Point3f(maxX + x, maxY + y, maxZ + z));
    }

    /** {@link #reach} of the box around a sphere. */
    static EntityBounds reach(Point3f center, float radius) {
        return reach(center.x - radius, center.y - radius, center.z - radius, center.x + radius, center.y + radius,
                     center.z + radius);
    }

    private static boolean boundsOverlap(EntityBounds bounds1, EntityBounds bounds2) {
        var min1 = bounds1.getMin();
        var max1 = bounds1.getMax();
        var min2 = bounds2.getMin();
        var max2 = bounds2.getMax();
        
        return min1.x <= max2.x && max1.x >= min2.x &&
               min1.y <= max2.y && max1.y >= min2.y &&
               min1.z <= max2.z && max1.z >= min2.z;
    }
    
    @Override
    public String toString() {
        return String.format("Forest[trees=%d, entities=%d, config=%s]",
                           treeMap.size(), totalEntityCount.get(), config);
    }
    
    /**
     * Helper class for entity distance tracking during k-NN queries.
     */
    private record EntityDistance<T extends EntityID>(T entityId, double distance) {
    }
}