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
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.internal.GatedReadWriteLock;
import com.hellblazer.luciferase.lucien.internal.SettingsComparison;
import com.hellblazer.luciferase.lucien.internal.TimingClocks;
import com.hellblazer.luciferase.lucien.FineGrainedLockingStrategy.LockingConfig;
import com.hellblazer.luciferase.lucien.balancing.DefaultBalancingStrategy;
import com.hellblazer.luciferase.lucien.balancing.TreeBalancer;
import com.hellblazer.luciferase.lucien.balancing.TreeBalancingStrategy;
import com.hellblazer.luciferase.lucien.cache.KnnGeometry;
import com.hellblazer.luciferase.lucien.cache.KnnSearcher;
import com.hellblazer.luciferase.lucien.collision.CollisionShape;
import com.hellblazer.luciferase.lucien.cull.CullGeometry;
import com.hellblazer.luciferase.lucien.cull.Culler;
import com.hellblazer.luciferase.lucien.entity.*;
import com.hellblazer.luciferase.lucien.forest.ghost.*;
import com.hellblazer.luciferase.lucien.internal.DelegatingClock;
import com.hellblazer.luciferase.lucien.internal.EntityCache;
import com.hellblazer.luciferase.lucien.occlusion.*;
import com.hellblazer.luciferase.lucien.internal.ObjectPools;
import com.hellblazer.luciferase.lucien.internal.UnorderedPair;
import com.hellblazer.luciferase.lucien.neighbor.NeighborDetector;
import com.hellblazer.luciferase.lucien.visitor.TraversalContext;
import com.hellblazer.luciferase.lucien.visitor.TraversalStrategy;
import com.hellblazer.luciferase.lucien.visitor.TreeVisitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.function.ToDoubleBiFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import com.hellblazer.luciferase.common.time.Clock;

/**
 * Abstract base class for spatial index implementations. Provides common functionality for entity management,
 * configuration, and basic spatial operations while allowing concrete implementations to specialize the spatial
 * subdivision strategy.
 *
 * <h2>Thread Safety and Locking Strategy</h2>
 * <p>This class uses a {@link ConcurrentNavigableMap} (specifically {@link ConcurrentSkipListMap}) for the spatial
 * index, providing thread-safe concurrent access without explicit locking for most operations. A {@link ReadWriteLock}
 * is still used for complex multi-step operations that require atomicity.</p>
 * <ul>
 *   <li><b>Lock-free operations</b> for single-key access (get, put, remove) via ConcurrentSkipListMap</li>
 *   <li><b>Read locks</b> for complex query operations requiring consistent snapshots</li>
 *   <li><b>Write locks</b> for bulk modifications and tree restructuring operations</li>
 *   <li><b>No concurrent modification exceptions</b> during iteration due to concurrent data structure</li>
 * </ul>
 *
 * <h3>Why Entity Delegation Methods Need Locking</h3>
 * <p>Although methods like {@code containsEntity()}, {@code getEntity()}, and {@code entityCount()} simply
 * delegate to the EntityManager, they must acquire read locks because:</p>
 * <ol>
 *   <li><b>Consistency:</b> Prevents entity state from changing during the operation</li>
 *   <li><b>Atomicity:</b> Ensures batch operations see a consistent snapshot</li>
 *   <li><b>Memory visibility:</b> Guarantees changes made by other threads are visible</li>
 *   <li><b>Race condition prevention:</b> Avoids issues like an entity being removed between
 *       existence check and content retrieval</li>
 * </ol>
 *
 * <p>The overhead of read locks is minimal as they allow multiple concurrent readers, only blocking
 * writers during the operation.</p>
 *
 * <h3>The index of a forest's tree</h3>
 * <p>A forest holds off writes to a tree while it splits, merges or removes it: a write waits, and reads go on. Once no
 * tree of any forest holds the index, its tree having been removed, merged away or split by a manager, every write to it
 * throws {@link IllegalStateException}, which says how the tree left; reads go on, and the index takes writes again once
 * a forest holds it. So does a write to the index of a tree that an adaptive forest has split, until the tree is a leaf
 * again; that closes the index for every forest that shares it. A forest discarded without removing its trees keeps its
 * hold on their indexes, so such an index, used again in another forest, is not retired when removed there.</p>
 * <p>A write made straight to an index from code the library calls in the middle of a write, a split or a traversal (a
 * listener, a visitor, an index factory) can deadlock: it waits, whatever its thread holds.</p>
 *
 * @param <ID>      The type of EntityID used
 * @param <Content> The type of content stored
 * @author hal.hildebrand
 */
public abstract class AbstractSpatialIndex<Key extends SpatialKey<Key>, ID extends EntityID, Content>
implements SpatialIndex<Key, ID, Content>,
           com.hellblazer.luciferase.lucien.balancing.ShapeWeightProvider, AutoCloseable {

    /**
     * Record representing a neighbor search result with distance information.
     */
    public record NeighborResult<ID extends EntityID, Content>(ID entityId, Content content, float distance) {}

    /** The answer of {@link #nearestEntity}: the entity and the distance the caller's function gave for it. */
    public record NearestEntity<ID extends EntityID, Content>(ID entityId, Content content, double distance) {}

    private static final Logger log = LoggerFactory.getLogger(AbstractSpatialIndex.class);

    // Common fields
    protected final EntityManager<Key, ID, Content>                  entityManager;
    protected final int                                              maxEntitiesPerNode;
    protected final byte                                             maxDepth;
    protected final EntitySpanningPolicy                             spanningPolicy;
    // Spatial index: Key -> Node containing entity IDs, sorted for efficient range queries
    protected final ConcurrentNavigableMap<Key, SpatialNodeImpl<ID>> spatialIndex;
    // Read-write lock for thread safety (still needed for complex operations)
    protected final ReadWriteLock                                    lock;
    private final   TreeBalancer<Key, ID>                            treeBalancer;
    // Entity data cache for performance. RDR-008: protected so all four structural-nucleus fields
    // (spatialIndex, lock, entityManager, entityCache) share uniform visibility; reached by feature objects via core.
    protected final EntityCache<ID>                                  entityCache;
    // RDR-008 P6: the fine-grained locking strategy used to live here as a volatile field; it now lives inside
    // SpatialIndexCore (the only nucleus field that is mutable), reachable via core.lockingStrategy() /
    // core.setLockingStrategy(...). The migration discharged the P3 substantive-critic Significant#1; KnnSearcher
    // and CollisionEngine no longer take a Supplier<FineGrainedLockingStrategy> ctor arg.
    // Bulk operation support
    // volatile (Luciferase-3vwqb): reconfigured at runtime via configureBulkOperations while readers (bulk ops)
    // may run without holding the write lock; volatile gives atomic publication + visibility of the swapped ref.
    protected volatile BulkOperationConfig                           bulkConfig               = new BulkOperationConfig();
    protected       boolean                                          bulkLoadingMode          = false;
    protected       BulkOperationProcessor<Key, ID, Content>         bulkProcessor;
    protected       DeferredSubdivisionManager<Key, ID>              subdivisionManager;
    protected       SpatialNodePool<ID>                              nodePool;

    // volatile (Luciferase-3vwqb): swapped at runtime via configureParallelOperations; volatile publishes the
    // fully-constructed ParallelBulkOperations atomically to readers that don't hold the write lock.
    protected volatile ParallelBulkOperations<Key, ID, Content>      parallelOperations;
    // Of the region of a parallel insert that is storing, else null. Written and read under the write lock, which that
    // region holds throughout: set by whoever keeps the region's batch, or by the caller that gives the region up.
    AtomicBoolean                                                    regionSettled;

    protected       SubdivisionStrategy<Key, ID, Content>            subdivisionStrategy;
    protected       StackBasedTreeBuilder<Key, ID, Content>          treeBuilder;
    
    // k-NN answers by exact query, emptied by every change the entity manager counts
    private final   java.util.concurrent.atomic.AtomicLong           spatialVersion = new java.util.concurrent.atomic.AtomicLong(0);
    private final   com.hellblazer.luciferase.lucien.cache.KNNCache<Key, ID> knnCache;
    // RDR-008: shared storage+concurrency nucleus handed to feature-object collaborators. Additive view over the six
    // nucleus fields (spatialIndex, lock, spatialVersion, knnCache, entityManager, entityCache), which remain the
    // authoritative declarations on this façade; constructed once below after those fields are initialized.
    protected final SpatialIndexCore<Key, ID, Content>                       core;
    // RDR-008 P1: Dynamic Scene Occlusion Culling cluster, encapsulated in DsocController (null until enableDSOC).
    // volatile: enableDSOC may run concurrently with frustumCullVisible/isDSOCEnabled; publish the reference safely.
    private volatile DsocController<Key, ID, Content>                        dsoc;
    // The tree over the entities' boxes that nearestEntity and visitEntitiesIn search: null until one of them asks, and
    // again after any change to the entities.
    private volatile EntityBoxTree<ID, Content>                              boxTree;
    private final   Object                                                   boxTreeBuild             = new Object();
    // RDR-008 P2: distributed-ghost cluster, encapsulated in GhostCoordinator (always present; eager init in ctor).
    protected final GhostCoordinator<Key, ID, Content>                       ghost;
    // RDR-008 P3: k-NN cluster, encapsulated in KnnSearcher (always present; eager init in ctor). KnnSearcher
    // implements KnnProvider — the façade's public k-NN API now delegates to it, and other feature objects that
    // consume k-NN (e.g. GhostCoordinator) take this directly as their KnnProvider.
    protected final KnnSearcher<Key, ID, Content>                            knn;
    // RDR-008 P4: bundled frustum/plane/ray cull cluster, encapsulated in Culler (always present; eager init in
    // ctor). Culler implements FrustumCullProvider — DsocController takes it as the standard-cull fallback so the
    // FrustumGeometry consumer surface stays narrow.
    protected final Culler<Key, ID, Content>                                 culler;
    // RDR-008 P5: collision-detection cluster, encapsulated in CollisionEngine (always present; eager init in
    // ctor). RDR-008 P6 relocated the fine-grained locking strategy into SpatialIndexCore, so the prior
    // Supplier<FineGrainedLockingStrategy> ctor arg is gone — findCollisionsFineGrained reads core.lockingStrategy()
    // directly at call time, picking up any configureFineGrainedLocking replacement via the volatile field.
    protected final com.hellblazer.luciferase.lucien.collision.CollisionEngine<Key, ID, Content> collisions;
    // RDR-008 P6: entity-lifecycle cluster, encapsulated in EntityLifecycleManager (always present; eager init in
    // ctor). The broadest cluster in the decomposition — takes both an EntityLifecycleGeometry callback (subclass-
    // overridden hooks + cached entity accessors) and an EntityLifecycleHost interface (facade-internal
    // infrastructure: bulk config/processor/builder, parallel ops, node pool, deferred-subdivision manager,
    // spanning policy, the DSOC controller for the P1 updateEntity seam, the ghost-update hook, the auto-balance
    // hook). The host interface is the principled middle ground after P3 refinement; it's narrower than the
    // concrete-facade back-reference GhostCoordinator carries from P2 (see GhostCoordinator's P2-concession note).
    protected final com.hellblazer.luciferase.lucien.entity.EntityLifecycleManager<Key, ID, Content> entityLifecycle;
    // RDR-008 P6 follow-up (Luciferase-ts8) review cleanup: cache the stack-builder host as a final field instead
    // of allocating a fresh StackBuilderHostImpl at every call site (bulk-insert paths + EntityLifecycleHostImpl.
    // stackBuilderTarget()). The wrapper is stateless and identity-stable, so a single instance suffices.
    private final   StackBuilderHostImpl                                     stackBuilderHost         = new StackBuilderHostImpl();
    // Tree balancing support
    private         TreeBalancingStrategy<ID>                        balancingStrategy;
    private         boolean                                          autoBalancingEnabled     = false;
    private final   java.util.concurrent.atomic.AtomicLong          lastBalancingTime        = new java.util.concurrent.atomic.AtomicLong(0);
    // Luciferase-7wzml.125: volatile for safe publication when setClock() swaps the implementation.
    private volatile Clock                                           clock                    = Clock.system();
    // Whether this index listens for locations recorded: from the first node told to stop keeping its union
    // (SpatialNodeImpl#stopKeepingUnionFor). Guarded by this
    private boolean                                                  hearingOfRecordedLocations;
    // What the parts this index builds read time through, so that setClock reaches them (Luciferase-mt7hi).
    private final   Clock                                            indexClock               = new DelegatingClock(
    () -> clock);
    // Held while the clock is replaced and while enableDSOC builds a controller from it, so that a controller is never
    // published with a clock the index has just replaced.
    private final   Object                                           clockMonitor             = new Object();

    /**
     * Constructor with common parameters
     */
    protected AbstractSpatialIndex(EntityIDGenerator<ID> idGenerator, int maxEntitiesPerNode, byte maxDepth,
                                   EntitySpanningPolicy spanningPolicy) {
        this.entityManager = EntityManager.withOwnStorage(idGenerator, this::validateEntityPosition);
        this.entityManager.setClock(indexClock);
        this.maxEntitiesPerNode = maxEntitiesPerNode;
        this.maxDepth = maxDepth;
        this.spanningPolicy = Objects.requireNonNull(spanningPolicy);
        this.spatialIndex = createSpatialIndexMap();
        this.lock = new GatedReadWriteLock();
        this.balancingStrategy = new DefaultBalancingStrategy<>(0.25, 0.9, 0.3, 60000, maxEntitiesPerNode);
        this.treeBalancer = createTreeBalancer();
        this.bulkProcessor = new BulkOperationProcessor<>(this);
        this.subdivisionManager = new DeferredSubdivisionManager<>(indexClock);
        this.nodePool = new SpatialNodePool<>(this::createNode);
        this.parallelOperations = new ParallelBulkOperations<>(this, bulkProcessor,
                                                               ParallelBulkOperations.defaultConfig());
        this.parallelOperations.setClock(indexClock);
        this.subdivisionStrategy = createDefaultSubdivisionStrategy();
        this.treeBuilder = new StackBasedTreeBuilder<>(StackBasedTreeBuilder.defaultConfig(), indexClock);
        this.entityCache = new EntityCache<>(10000); // Cache up to 10k entities
        this.knnCache = new com.hellblazer.luciferase.lucien.cache.KNNCache<>(
        point -> calculateSpatialIndex(point, (byte) 15)); // k-NN result caching
        // Whichever way an entity changes, directly through getEntityManager() included, what is cached of it goes
        var positions = this.entityCache;
        var answers = this.knnCache;
        this.entityManager.addChangeListener(id -> {
            if (id == null) {
                positions.clear();
            } else {
                positions.remove(id);
            }
            answers.invalidateAll();
            boxTree = null;
        });
        // A node keeps the union of the bounds of its entities: forget it where an entity's bounds change in place
        this.entityManager.addBoundsListener(id -> {
            for (var key : this.entityManager.getEntityLocations(id)) {
                var node = this.spatialIndex.get(key);
                if (node != null) {
                    node.invalidateBoundsUnion();
                }
            }
        });
        // A node listing an entity that no longer records it as a location is not told of the entity's bounds again
        this.entityManager.addForgottenLocationListener((id, key) -> {
            var node = this.spatialIndex.get(key);
            if (node != null && node.containsEntity(id)) {
                // Listened for before the node is told to stop, so that no record made after that goes unheard
                hearOfRecordedLocations();
                node.stopKeepingUnionFor(id);
            }
        });
        // RDR-008 P0+P6: wrap the now-initialized seven-field nucleus (six immutable + the mutable
        // lockingStrategy) in a single shared view for feature-object collaborators. The initial locking strategy
        // is constructed inline; configureFineGrainedLocking later mutates the volatile field inside core.
        var initialLockingStrategy = new FineGrainedLockingStrategy<ID, Content>(this,
                                                                                 FineGrainedLockingStrategy.defaultConfig(),
                                                                                 indexClock);
        this.core = new SpatialIndexCore<>(spatialIndex, lock, spatialVersion, knnCache, entityManager, entityCache,
                                           initialLockingStrategy);

        // RDR-008 P3: k-NN cluster lives in KnnSearcher (implements KnnProvider). Constructed before
        // GhostCoordinator so the latter can take it directly as its KnnProvider. The mutable fine-grained
        // locking strategy is read from core at call time, so no Supplier ctor arg is needed (P6 migration).
        this.knn = new KnnSearcher<>(core, new KnnGeometryImpl());

        // RDR-008 P4: bundled frustum/plane/ray cull cluster lives in Culler (implements FrustumCullProvider).
        // Constructed before the ghost coordinator so DSOC's lazy construction (enableDSOC) can take it as the
        // standard-cull fallback. The CullGeometryImpl callback stores `this` but the ctor doesn't dispatch through
        // it (storage-only).
        this.culler = new Culler<>(core, new CullGeometryImpl());

        // RDR-008 P5: collision-detection cluster lives in CollisionEngine. The CollisionGeometryImpl callback
        // stores `this` but the ctor doesn't dispatch through it (storage-only). The fine-grained locking
        // strategy is read from core at call time (P6 migration replaced the prior Supplier ctor arg).
        this.collisions = new com.hellblazer.luciferase.lucien.collision.CollisionEngine<>(core,
                                                                                            new CollisionGeometryImpl());

        // RDR-008 P6: entity-lifecycle cluster lives in EntityLifecycleManager. The EntityLifecycleGeometryImpl
        // callback and EntityLifecycleHostImpl host both store `this` but the ctor doesn't dispatch through them
        // (storage-only) — the this-escape invariant.
        this.entityLifecycle = new com.hellblazer.luciferase.lucien.entity.EntityLifecycleManager<>(core,
                                                                                                    new EntityLifecycleGeometryImpl(),
                                                                                                    new EntityLifecycleHostImpl(),
                                                                                                    indexClock);

        // RDR-008 P2: distributed-ghost cluster lives in GhostCoordinator; constructed eagerly so subclasses can
        // call setNeighborDetector during their own initialization.
        // INVARIANT for future phases: GhostCoordinator's ctor (and the ctors of any other feature object created
        // here — including KnnSearcher, Culler, CollisionEngine, and EntityLifecycleManager above) MUST NOT invoke
        // any method on the supplied FrustumGeometryImpl / KnnGeometryImpl / CullGeometryImpl /
        // CollisionGeometryImpl / EntityLifecycleGeometryImpl / EntityLifecycleHostImpl, on the KnnProvider /
        // FrustumCullProvider, or on `this` directly — `this` is still partially constructed at this point, and
        // any virtual dispatch into a not-yet-initialized subclass is a classic this-escape hazard. Storing the
        // references is fine; calling through them is not.  (KnnSearcher's, Culler's, CollisionEngine's, and
        // EntityLifecycleManager's ctors store only; P6 removed the lockingStrategy supplier that previously
        // captured `this`.)
        // The `knn` argument below satisfies KnnProvider<Key,ID> (P3-main moved this role off the façade); the
        // second `this` is the façade back-reference the ghost subsystem (GhostBoundaryDetector +
        // DistributedGhostManager) needs in their ctors.
        this.ghost = new GhostCoordinator<>(core, knn, this, indexClock);
    }

    /**
     * Listen for locations recorded, so that a node told to stop keeping its union keeps it again once the location is
     * back. Every insert records locations and few indexes ever lose one from under a node, so none is listened for
     * before that.
     */
    private synchronized void hearOfRecordedLocations() {
        if (hearingOfRecordedLocations) {
            return;
        }
        hearingOfRecordedLocations = true;
        entityManager.addRecordedLocationListener((id, key) -> {
            var node = spatialIndex.get(key);
            if (node != null) {
                node.keepUnionFor(id);
            }
        });
    }

    @Override
    public Stream<SpatialIndex.SpatialNode<Key, ID>> boundedBy(Spatial volume) {
        validateSpatialConstraints(volume);

        var bounds = getVolumeBounds(volume);
        if (bounds == null) {
            return Stream.empty();
        }

        lock.readLock().lock();
        try {
            // Must collect results inside lock to avoid concurrent modification
            var contained = spatialRangeQuery(bounds, false).filter(
            entry -> isNodeContainedInVolume(entry.getKey(), volume));
            if (entityManager.mayHaveBoundedEntities()) {
                // a box inside the volume may be filed in a cell that reaches out of it: take such a node when
                // everything it lists is inside
                var nodes = new TreeMap<Key, SpatialNodeImpl<ID>>();
                contained.forEach(entry -> nodes.put(entry.getKey(), entry.getValue()));
                // the union of a node's boxes may reach out of a volume that holds each of them, so it is only asked
                // to meet the volume; what is inside is decided entity by entity
                forEachNodeReaching(box -> Spatial.meetsBox(volume, box), (key, node) -> {
                    if (node.getEntityIds().stream().allMatch(id -> isEntityInside(id, volume))) {
                        nodes.put(key, node);
                    }
                });
                contained = nodes.entrySet().stream();
            }
            var results = contained.map(
            entry -> new SpatialIndex.SpatialNode<Key, ID>(entry.getKey(),
                                                           new HashSet<>(entry.getValue().getEntityIds()))).toList();
            return results.stream();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * A forest query calls this with the index's read lock held: see {@link #kNearestNeighbors} for what an override
     * must not do.
     */
    @Override
    public Stream<SpatialIndex.SpatialNode<Key, ID>> bounding(Spatial volume) {
        validateSpatialConstraints(volume);

        var bounds = getVolumeBounds(volume);
        if (bounds == null) {
            return Stream.empty();
        }

        lock.readLock().lock();
        try {
            // Must collect results inside lock to avoid concurrent modification
            var meeting = boundingCandidates(bounds).filter(
            entry -> isInBounding(entry.getKey(), entry.getValue(), volume, bounds));
            if (entityManager.mayHaveBoundedEntities()) {
                // and the nodes that list a box which meets the volume, whether or not the cell does
                var nodes = new TreeMap<Key, SpatialNodeImpl<ID>>();
                meeting.forEach(entry -> nodes.put(entry.getKey(), entry.getValue()));
                forEachNodeReaching(box -> Spatial.meetsBox(volume, box), nodes::putIfAbsent);
                meeting = nodes.entrySet().stream();
            }
            var results = meeting.map(
            entry -> new SpatialIndex.SpatialNode<Key, ID>(entry.getKey(),
                                                           new HashSet<>(entry.getValue().getEntityIds()))).toList();
            return results.stream();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Build tree using stack-based approach for better cache locality
     */
    public StackBasedTreeBuilder.BuildResult buildTreeStackBased(List<Point3f> positions, List<Content> contents,
                                                                 byte startLevel) {
        if (positions.size() != contents.size()) {
            throw new IllegalArgumentException("Positions and contents must have the same size");
        }

        // Every position first: a refusal part way through the build would follow the clear and leave a half built tree
        positions.forEach(this::validateEntityPosition);

        lock.writeLock().lock();
        try (var held = entityManager.holdListenerFailures()) {
            // Clear existing tree if needed
            if (!spatialIndex.isEmpty()) {
                spatialIndex.clear();
                // spatialIndex.clear() is handled above
                entityManager.clear();
                entityCache.clear();
            }

            // Build tree (RDR-008 P6 follow-up Luciferase-ts8: builder takes StackBuilderHost, not the concrete
            // facade — protect against the god-class type leak; cached stackBuilderHost field, not a per-call
            // allocation, per the review-cleanup pass)
            return treeBuilder.buildTree(stackBuilderHost, positions, contents, startLevel);
        } finally {
            lock.writeLock().unlock();
        }
    }

    // ===== Common Entity Management Methods =====

    @Override
    public Optional<CollisionPair<ID, Content>> checkCollision(ID entityId1, ID entityId2) {
        return collisions.checkCollision(entityId1, entityId2);
    }

    /**
     * Clear the entity cache (useful for benchmarking or memory pressure)
     */
    public void clearCache() {
        lock.writeLock().lock();
        try {
            entityCache.clear();
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public void configureBulkOperations(BulkOperationConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("Bulk operation config cannot be null");
        }
        this.bulkConfig = config;
        if (config.isUseAdaptiveSubdivision() && config.getStackBuilderConfig() != null) {
            config.getStackBuilderConfig().withAdaptiveSubdivision(true); // the builder's own setting stays on too
        }
    }

    /**
     * Configure fine-grained locking strategy. RDR-008 P6: the strategy now lives inside {@link SpatialIndexCore}
     * (the only mutable nucleus field), so the replacement goes through {@link SpatialIndexCore#setLockingStrategy};
     * the surrounding write-lock acquisition is preserved to sequence the swap against pending mutations.
     */
    public void configureFineGrainedLocking(LockingConfig config) {
        lock.writeLock().lock();
        try {
            core.setLockingStrategy(new FineGrainedLockingStrategy<>(this, config, indexClock));
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Configure parallel bulk operations. Shuts down the OLD pool before the volatile swap to avoid leaking the
     * replaced pool (Luciferase-7wzml.60).
     */
    public void configureParallelOperations(ParallelBulkOperations.ParallelConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("Parallel config cannot be null");
        }
        var old = this.parallelOperations;
        this.parallelOperations = new ParallelBulkOperations<>(this, bulkProcessor, config);
        this.parallelOperations.setClock(indexClock);
        if (old != null) {
            old.close(); // shutdown + awaitTermination; safe to call after the swap
        }
    }

    /**
     * Configure subdivision strategy
     */
    public void configureSubdivisionStrategy(SubdivisionStrategy<Key, ID, Content> strategy) {
        if (strategy == null) {
            throw new IllegalArgumentException("Subdivision strategy cannot be null");
        }
        this.subdivisionStrategy = strategy;
    }

    /**
     * Configure stack-based tree builder
     */
    public void configureTreeBuilder(StackBasedTreeBuilder.BuildConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("Tree builder config cannot be null");
        }
        this.treeBuilder = new StackBasedTreeBuilder<>(config, indexClock);
    }

    /**
     * Give this index the settings of {@code source}: the subdivision strategy, bulk operation, locking, parallel and
     * tree builder configurations (copies), the balancing strategy (the same object, {@link TreeBalancingStrategy} has
     * no copy) and whether balancing is automatic, ghost type and ghost creation algorithm, DSOC configuration and
     * buffer size, and the clock. The subdivision strategy is typed by the key of the index, so it is taken only from
     * an index of this class.
     * <p>
     * What an index holds or is wired to is not a setting and stays behind: entities, ghost elements, the distributed
     * ghost manager and element owners (bound to a channel, a tree ID and keys of the source), change listeners, a
     * bulk load in progress, and the camera, frames, statistics and deferred moves of DSOC.
     *
     * @param source the index to take the settings from
     */
    @SuppressWarnings("unchecked")
    public void adoptSettings(AbstractSpatialIndex<?, ID, Content> source) {
        if (source.getClass() == getClass()) {
            configureSubdivisionStrategy((SubdivisionStrategy<Key, ID, Content>) source.subdivisionStrategy.copy());
        }
        configureBulkOperations(source.bulkConfig.copy());
        configureFineGrainedLocking(source.core.lockingStrategy().getConfig().copy());
        configureParallelOperations(source.parallelOperations.getConfig().copy());
        configureTreeBuilder(source.treeBuilder.getConfig().copy());
        setBalancingStrategy(source.getBalancingStrategy());
        setAutoBalancingEnabled(source.autoBalancingEnabled);
        setGhostType(source.getGhostType());
        setGhostCreationAlgorithm(source.getGhostCreationAlgorithm());
        var occlusion = source.dsoc;
        if (occlusion != null) {
            enableDSOC(occlusion.getConfig().copy(), occlusion.getBufferWidth(), occlusion.getBufferHeight());
        }
        setClock(source.clock);
    }

    /**
     * The first setting in which this index and {@code other} differ, or null if they agree on all of them. A forest
     * asks it before it merges two trees, and of each index it builds for a split or a merge. A subclass with settings
     * of its own overrides it, to report them, and otherwise returns this method's result, which is
     * {@link #differingBaseSetting}.
     * <p>
     * {@code other} can be of another class than this one. An override that reads its own settings checks the type of
     * {@code other} first.
     */
    public String differingSetting(AbstractSpatialIndex<?, ID, Content> other) {
        return differingBaseSetting(other);
    }

    /**
     * The first setting {@link #adoptSettings} copies, other than the subdivision strategy and the clock, in which
     * this index and {@code other} differ, or null if they agree on all of them. A forest compares an index of another
     * class, the {@code Tetree} of a cube's tetrahedron, with this.
     */
    public final String differingBaseSetting(AbstractSpatialIndex<?, ID, Content> other) {
        if (!SettingsComparison.same(bulkConfig, other.bulkConfig)) {
            return "bulk operation configuration";
        }
        if (!SettingsComparison.same(core.lockingStrategy().getConfig(), other.core.lockingStrategy().getConfig())) {
            return "locking configuration";
        }
        if (!SettingsComparison.same(parallelOperations.getConfig(), other.parallelOperations.getConfig())) {
            return "parallel operation configuration";
        }
        if (!SettingsComparison.same(treeBuilder.getConfig(), other.treeBuilder.getConfig())) {
            return "tree builder configuration";
        }
        if (!SettingsComparison.same(getBalancingStrategy(), other.getBalancingStrategy())) {
            return "balancing strategy";
        }
        if (autoBalancingEnabled != other.autoBalancingEnabled) {
            return "automatic balancing";
        }
        if (getGhostType() != other.getGhostType()) {
            return "ghost type";
        }
        if (getGhostCreationAlgorithm() != other.getGhostCreationAlgorithm()) {
            return "ghost creation algorithm";
        }
        var mine = dsoc;
        var theirs = other.dsoc;
        if (mine == null || theirs == null) {
            return mine == theirs ? null : "DSOC";
        }
        return mine.getBufferWidth() == theirs.getBufferWidth() && mine.getBufferHeight() == theirs.getBufferHeight()
        && SettingsComparison.same(mine.getConfig(), theirs.getConfig()) ? null : "DSOC";
    }

    /**
     * Apply every entity move that DSOC has deferred, so that the index holds each entity where it was last put. A
     * thread that holds the index's read lock applies none.
     */
    public void applyDeferredMoves() {
        var controller = dsoc;
        if (controller != null) {
            controller.applyAllDeferred();
        }
    }

    /**
     * Check if an entity exists in the spatial index. RDR-008 P6: delegates to
     * {@link com.hellblazer.luciferase.lucien.entity.EntityLifecycleManager}.
     * <p>
     * A forest query calls this with the index's read lock held: see {@link #kNearestNeighbors} for what an override
     * must not do.
     */
    @Override
    public boolean containsEntity(ID entityId) {
        return entityLifecycle.containsEntity(entityId);
    }

    /**
     * Disable optimistic concurrency and use conservative locking Better for write-heavy workloads or when consistency
     * is critical
     */
    public void disableOptimisticConcurrency() {
        configureFineGrainedLocking(FineGrainedLockingStrategy.conservativeConfig());
    }

    @Override
    public void enableBulkLoading() {
        lock.writeLock().lock();
        try {
            this.bulkLoadingMode = true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Enable optimistic concurrency for batch read operations Reduces contention for read-heavy workloads
     */
    public void enableOptimisticConcurrency() {
        configureFineGrainedLocking(FineGrainedLockingStrategy.highConcurrencyConfig());
    }

    /**
     * Get all entities within a spatial region.
     *
     * This implementation: 1. Finds all nodes that intersect the region 2. Collects all entities from those nodes 3.
     * Optionally filters by exact position (if precise is true)
     *
     * @param region the spatial region to query
     * @return list of entity IDs in the region
     */
    @Override
    public List<ID> entitiesInRegion(Spatial.Cube region) {
        // Validate region based on implementation constraints
        validateSpatialConstraints(new Point3f(region.originX(), region.originY(), region.originZ()));

        var uniqueEntities = new HashSet<ID>();

        lock.readLock().lock();
        try {
            // Convert to volume bounds
            var bounds = new VolumeBounds(region.originX(), region.originY(), region.originZ(),
                                          region.originX() + region.extent(), region.originY() + region.extent(),
                                          region.originZ() + region.extent());

            // Use spatial range query to find all intersecting nodes
            var nodeList = spatialRangeQuery(bounds, true).collect(java.util.stream.Collectors.toList());

            // Collect all entities from intersecting nodes
            nodeList.forEach(entry -> {
                if (!entry.getValue().isEmpty()) {
                    uniqueEntities.addAll(entry.getValue().getEntityIds());
                }
            });

            // An entity a direct write moved is not in the nodes around its position; the filter below reads where it is
            uniqueEntities.addAll(entityManager.entitiesAwayFromNodes());

            // A box may reach the region from a node whose cell does not
            forEachNodeReaching(box -> box.intersectsCube(region.originX(), region.originY(), region.originZ(),
                                                          region.extent()),
                                (key, node) -> uniqueEntities.addAll(node.getEntityIds()));

            // Filter by exact intersection - check entity bounds vs query region
            return uniqueEntities.stream().filter(entityId -> {
                // Check if entity bounds intersect with query region
                var entityBounds = entityManager.getEntityBounds(entityId);
                if (entityBounds != null) {
                    // Entity has bounds - check bounds intersection
                    return entityBounds.intersectsCube(region.originX(), region.originY(), region.originZ(),
                                                       region.extent());
                } else {
                    // Entity is a point - check position intersection
                    var pos = entityManager.getEntityPosition(entityId);
                    if (pos == null) {
                        return false;
                    }
                    return pos.x >= region.originX() && pos.x <= region.originX() + region.extent()
                    && pos.y >= region.originY() && pos.y <= region.originY() + region.extent()
                    && pos.z >= region.originZ() && pos.z <= region.originZ() + region.extent();
                }
            }).collect(Collectors.toList());
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get the total number of entities in the spatial index. RDR-008 P6: delegates to
     * {@link com.hellblazer.luciferase.lucien.entity.EntityLifecycleManager}.
     */
    @Override
    public int entityCount() {
        return entityLifecycle.entityCount();
    }

    /** Empty the entire index. RDR-008 P6: delegates to {@code EntityLifecycleManager}. */
    @Override
    public void clear() {
        entityLifecycle.clear();
    }

    @Override
    public void finalizeBulkLoading() {
        lock.writeLock().lock();
        try (var held = entityManager.holdListenerFailures()) {
            this.bulkLoadingMode = false;

            // Process whatever was deferred while loading, whatever the configuration says now: a split not made here
            // is never made
            var result = processDeferredSubdivisions();

            // Log deferred subdivision results
            if (result.nodesProcessed > 0) {
                log.debug("Deferred subdivisions: {} processed, {} subdivided, {} new nodes in {}ms",
                          result.nodesProcessed, result.nodesSubdivided, result.newNodesCreated,
                          result.getProcessingTimeMs());
            }

            // Trigger ghost updates after tree adaptation
            triggerGhostUpdateAfterAdaptation();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** See {@link StackBuilderHost#connectToTree}. */
    private int connectToTree(Collection<Key> storedAt, byte startLevel) {
        if (!hasNodeHierarchy()) {
            return 0;
        }
        var split = new TreeSet<Key>(Comparator.<Key>comparingInt(k -> k.getLevel())
                                               .thenComparing(Comparator.<Key>naturalOrder()));
        var created = 0;
        for (var key : storedAt) {
            if (hasChildren(key)) {
                split.add(key);
            }
            for (var parent = key.parent(); parent != null && parent.getLevel() >= startLevel;
                 parent = parent.parent()) {
                var node = spatialIndex.get(parent);
                if (node == null) {
                    node = nodePool.acquire();
                    spatialIndex.put(parent, node);
                    created++;
                }
                node.setHasChildren(true);
                split.add(parent);
            }
        }
        // Coarsest first, so that an entity passed down is passed on by the split nodes below
        for (var key : split) {
            passDown(key, key.getLevel());
        }
        return created;
    }

    /** Move the entities a split node holds, the spanning ones apart, into its children. */
    private void passDown(Key key, byte level) {
        var node = spatialIndex.get(key);
        if (node == null || level >= maxDepth) {
            return;
        }
        for (var entityId : List.copyOf(node.getEntityIds())) {
            var position = node.isSpanning(entityId) ? null : entityManager.getEntityPosition(entityId);
            if (position != null) {
                fillChild(subdivisionChildOf(key, level, position), (byte) (level + 1), List.of(entityId));
                node.removeEntity(entityId);
                entityManager.removeEntityLocation(entityId, key);
            }
        }
        spanIntoChildren(key, level, node);
    }

    /** Split every node whose subdivision was deferred and that is still over capacity. */
    private DeferredSubdivisionManager.SubdivisionResult processDeferredSubdivisions() {
        return subdivisionManager.processAll((nodeIndex, node, level) -> {
            var initialCount = spatialIndex.size();
            var entityCount = node.getEntityCount();

            // Only subdivide if still over threshold, and if the node is still the one at its key
            if (entityCount > splitThreshold(level) && level < maxDepth && spatialIndex.get(nodeIndex) == node) {
                handleNodeSubdivision(nodeIndex, level, node);
                var newNodes = spatialIndex.size() - initialCount;
                return new DeferredSubdivisionManager.SubdivisionProcessor.Result(true, newNodes, entityCount);
            }
            return new DeferredSubdivisionManager.SubdivisionProcessor.Result(false, 0, 0);
        });
    }

    @Override
    public List<CollisionPair<ID, Content>> findAllCollisions() {
        return collisions.findAllCollisions();
    }

    @Override
    public List<CollisionPair<ID, Content>> findCollisions(ID entityId) {
        return collisions.findCollisions(entityId);
    }

    // ===== Common Insert Operations =====

    /**
     * Find collisions using fine-grained locking for better concurrency. Alternative to {@link #findCollisions}
     * when high read concurrency is needed.
     */
    public List<CollisionPair<ID, Content>> findCollisionsFineGrained(ID entityId) {
        return collisions.findCollisionsFineGrained(entityId);
    }

    @Override
    public List<CollisionPair<ID, Content>> findCollisionsInRegion(Spatial region) {
        return collisions.findCollisionsInRegion(region);
    }

    /**
     * Find all entities completely inside the frustum. Composes on top of {@link #frustumCullVisible} so the result
     * inherits the DSOC routing (when enabled) — calling {@link Culler} directly would silently bypass DSOC. Threading and
     * camera: as {@link #frustumCullVisible(Frustum3D, Point3f)}.
     */
    public List<FrustumIntersection<ID, Content>> frustumCullInside(Frustum3D frustum, Point3f cameraPosition) {
        return frustumCullVisible(frustum, cameraPosition).stream()
                                                          .filter(FrustumIntersection::isCompletelyInside)
                                                          .collect(Collectors.toList());
    }

    /**
     * Find all entities intersecting the frustum boundary. Composes on top of {@link #frustumCullVisible} so the
     * result inherits the DSOC routing (when enabled). Threading and camera: as
     * {@link #frustumCullVisible(Frustum3D, Point3f)}.
     */
    public List<FrustumIntersection<ID, Content>> frustumCullIntersecting(Frustum3D frustum, Point3f cameraPosition) {
        return frustumCullVisible(frustum, cameraPosition).stream()
                                                          .filter(FrustumIntersection::isPartiallyVisible)
                                                          .collect(Collectors.toList());
    }

    /**
     * Find all entities visible in the frustum. Preserves the P1 DSOC seam: when a {@link DsocController} is present
     * the cull goes through DSOC (auto-disable, occlusion, perf measurement); otherwise it runs the standard cull
     * directly via {@link Culler}. The composed entries below ({@link #frustumCullInside},
     * {@link #frustumCullIntersecting}, {@link #frustumCullWithinDistance}) flow through this method, never through
     * the {@code Culler} delegators, so they all inherit the DSOC routing decision.
     * <p>
     * Threading: any number of threads may cull at once, each under the index's read lock. An occlusion cull works
     * in a Z-buffer frame of its own (at most {@code HierarchicalOcclusionCuller.DEFAULT_MAX_FRAMES} frames at once,
     * more culls wait for one), so culls do not disturb each other's buffer. The camera, though, is one per index when
     * set by {@link #updateCamera}: threads that cull different cameras at once use
     * {@link #frustumCullVisible(Frustum3D, Point3f, float[], float[])}. A thread that holds the index's read or write
     * lock may cull.
     */
    public List<FrustumIntersection<ID, Content>> frustumCullVisible(Frustum3D frustum, Point3f cameraPosition) {
        if (frustum == null) {
            throw new NullPointerException("Frustum cannot be null");
        }
        if (dsoc != null) {
            return dsoc.frustumCullVisible(frustum, cameraPosition);
        }
        return culler.frustumCullVisibleStandard(frustum, cameraPosition);
    }

    /**
     * {@link #frustumCullVisible(Frustum3D, Point3f)} for the camera given here: {@code viewMatrix} and
     * {@code projectionMatrix} (row-major, as {@link #updateCamera}) describe the camera {@code frustum} was made from.
     * The camera of the index is not read or changed, so threads that cull different cameras at once do not
     * overtake one another's {@link #updateCamera}. Without DSOC (not enabled, or switched off) the matrices are not
     * read. Threading: see {@link #frustumCullVisible(Frustum3D, Point3f)}.
     */
    public List<FrustumIntersection<ID, Content>> frustumCullVisible(Frustum3D frustum, Point3f cameraPosition,
                                                                     float[] viewMatrix, float[] projectionMatrix) {
        if (frustum == null) {
            throw new NullPointerException("Frustum cannot be null");
        }
        if (dsoc != null) {
            return dsoc.frustumCullVisible(frustum, cameraPosition, viewMatrix, projectionMatrix);
        }
        return culler.frustumCullVisibleStandard(frustum, cameraPosition);
    }

    /**
     * Simple ID-only frustum visibility query. <strong>Intentionally bypasses DSOC</strong>: the pre-extraction
     * single-arg form was always non-DSOC, and DSOC culling requires a camera position and {@code Content} retrieval
     * that the ID-only contract deliberately excludes. For DSOC-aware culling use
     * {@link #frustumCullVisible(Frustum3D, Point3f)}.
     * <p>
     * A forest query calls this with the index's read lock held: see {@link #kNearestNeighbors} for what an override
     * must not do.
     */
    @Override
    public List<ID> frustumCullVisible(Frustum3D frustum) {
        return culler.frustumCullVisibleIds(frustum);
    }

    /**
     * Find all entities within {@code maxDistance} of the camera visible in the frustum. Composes on top of
     * {@link #frustumCullVisible} so the result inherits the DSOC routing (when enabled).
     */
    public List<FrustumIntersection<ID, Content>> frustumCullWithinDistance(Frustum3D frustum, Point3f cameraPosition,
                                                                            float maxDistance) {
        return frustumCullVisible(frustum, cameraPosition).stream()
                                                          .filter(i -> i.distanceFromCamera() <= maxDistance)
                                                          .collect(Collectors.toList());
    }

    // ===== Common Remove Operations =====

    /**
     * Get balancing statistics for the tree.
     */
    public TreeBalancingStrategy.TreeBalancingStats getBalancingStats() {
        lock.readLock().lock();
        try {
            var totalNodes = 0;
            var underpopulatedNodes = 0;
            var overpopulatedNodes = 0;
            var emptyNodes = 0;
            var maxDepth = 0;
            var totalEntities = 0L;

            // SFC-optimized balancing stats: Process nodes in spatial order for better cache locality
            // This improves memory access patterns during statistics calculation
            for (var nodeIndex : spatialIndex.keySet()) {
                var node = spatialIndex.get(nodeIndex);
                if (node == null) {
                    continue;
                }

                var level = nodeIndex.getLevel();
                maxDepth = Math.max(maxDepth, level);

                if (node.isEmpty()) {
                    // A split node holds nothing by design: it is not an empty node to clean up or merge
                    if (!node.hasChildren()) {
                        emptyNodes++;
                    }
                    totalNodes++;
                } else {
                    totalNodes++;
                    var entityCount = node.getEntityCount();
                    totalEntities += entityCount;

                    var mergeThreshold = balancingStrategy.getMergeThreshold(level, maxEntitiesPerNode);
                    var splitThreshold = balancingStrategy.getSplitThreshold(level, maxEntitiesPerNode);

                    if (entityCount < mergeThreshold) {
                        underpopulatedNodes++;
                    } else if (entityCount > splitThreshold) {
                        overpopulatedNodes++;
                    }
                }
            }

            var averageLoad = totalNodes > 0 ? (double) totalEntities / totalNodes : 0;

            // Calculate variance using SFC ordering for improved cache performance
            var variance = 0.0;
            if (totalNodes > 0) {
                for (var nodeIndex : spatialIndex.keySet()) {
                    var node = spatialIndex.get(nodeIndex);
                    if (node != null) {
                        var diff = node.getEntityCount() - averageLoad;
                        variance += diff * diff;
                    }
                }
                variance /= totalNodes;
            }

            return new TreeBalancingStrategy.TreeBalancingStats(totalNodes, underpopulatedNodes, overpopulatedNodes,
                                                                emptyNodes, maxDepth, averageLoad, variance);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get cache statistics for monitoring
     */
    public EntityCache.CacheStats getCacheStats() {
        return entityCache.getStats();
    }

    /** Get k-NN performance metrics. RDR-008 P3: delegates to {@link KnnSearcher}. */
    public KnnSearcher.KNNPerformanceMetrics getKNNPerformanceMetrics() {
        return knn.getKNNPerformanceMetrics();
    }

    @Override
    public CollisionShape getCollisionShape(ID entityId) {
        return collisions.getCollisionShape(entityId);
    }

    /** Batch content retrieval. RDR-008 P6: delegates to {@code EntityLifecycleManager}. */
    @Override
    public List<Content> getEntities(List<ID> entityIds) {
        return entityLifecycle.getEntities(entityIds);
    }

    // ===== Common Update Operations =====

    /** Snapshot of every entity's current position. RDR-008 P6: delegates to {@code EntityLifecycleManager}. */
    @Override
    public Map<ID, Point3f> getEntitiesWithPositions() {
        return entityLifecycle.getEntitiesWithPositions();
    }

    // ===== Common Query Operations =====

    /** Content lookup by ID. RDR-008 P6: delegates to {@code EntityLifecycleManager}. */
    @Override
    public Content getEntity(ID entityId) {
        return entityLifecycle.getEntity(entityId);
    }

    @Override
    public Optional<EntityView<Content>> getEntityView(ID entityId) {
        return entityLifecycle.getEntityView(entityId);
    }

    /**
     * Cached + read-locked bounds lookup. RDR-008 P6: delegates to {@code EntityLifecycleManager}.
     * <p>
     * A forest query calls this with the index's read lock held: see {@link #kNearestNeighbors} for what an override
     * must not do.
     */
    @Override
    public EntityBounds getEntityBounds(ID entityId) {
        return entityLifecycle.getEntityBounds(entityId);
    }

    /**
     * Cached + read-locked position lookup. RDR-008 P6: delegates to {@code EntityLifecycleManager}.
     * <p>
     * A forest query calls this with the index's read lock held: see {@link #kNearestNeighbors} for what an override
     * must not do.
     */
    @Override
    public Point3f getEntityPosition(ID entityId) {
        return entityLifecycle.getEntityPosition(entityId);
    }

    /** Number of nodes the entity spans. RDR-008 P6: delegates to {@code EntityLifecycleManager}. */
    @Override
    public int getEntitySpanCount(ID entityId) {
        return entityLifecycle.getEntitySpanCount(entityId);
    }

    /**
     * The spatial keys at which an entity is stored (Luciferase-fhc9), delegating to the entity manager. Each
     * key carries the entity's refinement level; used by load balancing to preserve level on migration.
     *
     * <p>Read-lock guarded (Luciferase-1q51y): the sibling accessors all go through the entity-lifecycle read lock,
     * but this one delegated straight to the entity manager. A concurrent {@code updateEntity} (which clears then
     * re-inserts the location set under the write lock) could otherwise be observed mid-move, returning a
     * transiently EMPTY set — which load balancing / ghost range queries would route on. The entity manager already
     * returns a defensive snapshot, so the lock only needs to bracket the read.</p>
     */
    @Override
    public Set<Key> getEntityLocations(ID entityId) {
        lock.readLock().lock();
        try {
            return entityManager.getEntityLocations(entityId);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get memory usage statistics for capacity planning
     */
    public MemoryStats getMemoryStats() {
        lock.readLock().lock();
        try {
            var nodeCount = spatialIndex.size();
            var totalEntities = (long) entityManager.getEntityCount();
            var avgEntitiesPerNode = nodeCount > 0 ? (float) totalEntities / nodeCount : 0;

            var estimatedMemory = NodeEstimator.estimateMemoryUsage(nodeCount, (int) Math.ceil(avgEntitiesPerNode));

            return new MemoryStats(nodeCount, totalEntities, avgEntitiesPerNode, estimatedMemory);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get the total number of nodes in this spatial index.
     *
     * @return the number of nodes
     */
    public int getNodeCount() {
        lock.readLock().lock();
        try {
            return spatialIndex.size();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get parallel operations performance statistics
     */
    public Map<String, Object> getParallelPerformanceStats() {
        return parallelOperations.getPerformanceStatistics();
    }

    @Override
    public EntityStats getStats() {
        lock.readLock().lock();
        try {
            var nodeCount = 0;
            var entityCount = entityManager.getEntityCount();
            var totalEntityReferences = 0;
            var maxDepth = 0;

            for (var entry : getSpatialIndex().entrySet()) {
                if (!entry.getValue().isEmpty()) {
                    nodeCount++;
                }
                totalEntityReferences += entry.getValue().getEntityCount();

                // Calculate depth from spatial index
                maxDepth = Math.max(maxDepth, entry.getKey().getLevel());
            }

            return new EntityStats(nodeCount, entityCount, totalEntityReferences, maxDepth);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get current subdivision strategy
     */
    public SubdivisionStrategy<Key, ID, Content> getSubdivisionStrategy() {
        return subdivisionStrategy;
    }

    @Override
    public boolean hasNode(Key spatialIndex) {
        lock.readLock().lock();
        try {
            var node = getSpatialIndex().get(spatialIndex);
            return node != null && !node.isEmpty();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * O(log N) entity-ID lookup by spatial key (Luciferase-7wzml.2 H1). Backed by a direct
     * {@link java.util.concurrent.ConcurrentSkipListMap#get} — no stream scan needed.
     */
    @Override
    public Set<ID> getEntityIdsAt(Key key) {
        lock.readLock().lock();
        try {
            var node = getSpatialIndex().get(key);
            if (node == null || node.isEmpty()) {
                return java.util.Collections.emptySet();
            }
            return node.getEntityIdsAsSet();
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Auto-id insert (no bounds). RDR-008 P6: delegates to {@code EntityLifecycleManager}. */
    @Override
    public ID insert(Point3f position, byte level, Content content) {
        return entityLifecycle.insert(position, level, content);
    }

    /** Explicit-id insert (no bounds). RDR-008 P6: delegates to {@code EntityLifecycleManager}. */
    @Override
    public void insert(ID entityId, Point3f position, byte level, Content content) {
        entityLifecycle.insert(entityId, position, level, content);
    }

    /**
     * Explicit-id insert with bounds — dispatches to spanning when both bounds and the spanning policy are present.
     * RDR-008 P6: delegates to {@code EntityLifecycleManager}.
     */
    @Override
    public void insert(ID entityId, Point3f position, byte level, Content content, EntityBounds bounds) {
        entityLifecycle.insert(entityId, position, level, content, bounds);
    }

    // ===== Common k-NN Search Implementation =====

    /**
     * Bulk insert with full {@link EntityData} records, under the ids they carry. RDR-008 P6: delegates to
     * {@code EntityLifecycleManager}. The entities are inserted one by one, and not all-or-nothing: on a throw the
     * entries before the failing one stay stored and those after it are not tried. An entry the index refuses is not
     * stored, or keeps what it was before the call; one at which a change listener throws is stored, since a listener
     * does not stop a write. Inserting the same list again files the stored entries again, where they are, and fails at
     * the same entry unless what refused it has changed; an entry that has moved in between would then be held at both
     * positions (use {@link #updateEntity} to move one). The ghost update of a large list, outside a bulk load, follows
     * the inserts, also those before a failing entry. When it fails and no entry had, this throws with every entry
     * stored, and inserting the same list again stores nothing new and runs the update again. When an entry had failed,
     * the entry's failure is thrown, with the update's suppressed in it.
     */
    public void insertAll(List<EntityData<ID, Content>> entities) {
        entityLifecycle.insertAll(entities);
    }

    /**
     * Bulk position+content batch insert. RDR-008 P6: delegates to {@code EntityLifecycleManager}. A batch that throws
     * stores nothing: what it had stored is removed again, which change listeners see. The exception is a batch whose
     * tree left its forest or was split before its ghost update, which stands: see {@link SpatialIndex#insertBatch}.
     */
    @Override
    public List<ID> insertBatch(List<Point3f> positions, List<Content> contents, byte level) {
        return entityLifecycle.insertBatch(positions, contents, level);
    }

    /**
     * Parallel bulk insert. RDR-008 P6: delegates to {@code EntityLifecycleManager}. The result's ids are in the order
     * of the input, with {@code null} for an input that was not inserted; none of those is in the index.
     *
     * <p>A batch of fewer than {@code threadCount * taskThreshold} inputs is stored by one {@link #insertBatch} call,
     * and the lock timeout does not apply to it. In a larger batch a region that has not begun is given up when the
     * call has made no progress for the lock timeout, and one that has begun is waited for. An interrupt gives up the
     * regions not yet begun, waits for the rest and leaves the interrupt status set; {@link InterruptedException} is
     * declared but not thrown. A batch with a refused position stores nothing, whatever its size. A region whose change
     * listener waits for a lock the caller holds is given up too; see
     * {@link ParallelBulkOperations#insertBatchParallel} for that and for the waits it cannot find.
     */
    public ParallelBulkOperations.ParallelOperationResult<ID> insertBatchParallel(List<Point3f> positions,
                                                                                  List<Content> contents, byte level)
    throws InterruptedException {
        return entityLifecycle.insertBatchParallel(positions, contents, level);
    }

    /**
     * Bulk insert with explicit bounds. RDR-008 P6: delegates to {@code EntityLifecycleManager}. A batch that throws
     * stores nothing: what it had stored is removed again, which change listeners see. The exception is a batch whose
     * tree left its forest or was split before its ghost update, which stands: see
     * {@link SpatialIndex#insertBatchWithSpanning}.
     */
    @Override
    public List<ID> insertBatchWithSpanning(List<EntityBounds> bounds, List<Content> contents, byte level) {
        return entityLifecycle.insertBatchWithSpanning(bounds, contents, level);
    }

    /**
     * Check if automatic balancing is enabled.
     */
    public boolean isAutoBalancingEnabled() {
        lock.readLock().lock();
        try {
            return autoBalancingEnabled;
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Find k nearest neighbors to a query point using spatial locality optimization.
     * <p>RDR-008 P3: delegates to {@link KnnSearcher}; the cluster (cache, version check, SFC ranges, nearest cells)
     * lives there.
     * <p>Luciferase-us4zr: held under the global read lock. {@link KnnSearcher} traverses the index via the
     * fine-grained per-node locking strategy, which is independent of this {@code lock}; all write paths (single
     * insert/remove and batch) take {@code lock.writeLock()}, so without this outer read guard a concurrent kNN
     * could observe torn/partial state mid-write. Range queries ({@link #entitiesInRegion}) and collision already
     * take this read lock — kNN was the outlier. The lock is reentrant, so KnnSearcher's nested reads are fine.
     * <p>
     * A forest query calls this while it holds the index's read lock, over its whole read of the tree, and so does it
     * call {@link #bounding}, {@link #rayIntersectAll}, {@link #rayIntersectFirst},
     * {@link #frustumCullVisible(Frustum3D)}, {@link #getEntityBounds}, {@link #getEntityPosition} and
     * {@link #containsEntity}, as it does this one; which of them depends on the query. An override of any of the eight
     * runs under that lock, so this is its contract: a search that writes the index, or waits on a thread that does, is
     * unsupported under a forest query. From the calling thread a write waits for that thread's own read lock. Waiting
     * on another thread that reads or writes this index is unsupported too: a writer queued behind the query holds that
     * thread back. Either way the query does not return. The index's own searches do neither.
     */
    public List<ID> kNearestNeighbors(Point3f queryPoint, int k, float maxDistance) {
        lock.readLock().lock();
        try {
            return knn.kNearestNeighbors(queryPoint, k, maxDistance);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * The entity nearest a point by the caller's own distance, such as the distance to the triangle an entity stands
     * for. Unlike {@link #kNearestNeighbors}, which measures to positions, it prunes by boxes: an entity's box is its
     * bounds, or with none its position, and the distance is asked only of entities whose box is no farther than the
     * nearest found so far.
     * <p>
     * <b>The distance.</b> It must be at least the distance from the query point to the entity's box, short of it by no
     * more than the rounding of float arithmetic at these coordinates; a distance to anything inside the box is. This is
     * not checked: an entity whose distance is farther below may be pruned unasked, and the query then answers with a
     * farther one, or with none, without any error. A negative distance throws; an entity whose distance is no number is
     * passed over. The distance is called holding this index's read lock: it may read the index, and must not write to
     * it (the write would wait for this thread's own read lock, for ever) or wait on a thread that does.
     * <p>
     * A move that DSOC has deferred is not yet written: the query sees the entity's stored position and box, as
     * {@link #entitiesInRegion} does.
     * <p>
     * Of entities at the same distance the one with the least id is the answer ({@link EntityID#compareTo}). An entity
     * whose box has a coordinate that is no number is not searched.
     * <p>
     * <b>Cost.</b> The first call, or first call of {@link #visitEntitiesIn}, after any change to an entity builds a
     * tree over every entity's box, in n log n; the calls that follow search it until the next change. It suits entities
     * that are queried far more often than they are written.
     *
     * @param query       any point with finite coordinates that the index accepts in a query, inside its domain or out
     * @param maxDistance the farthest an answer may be, itself included; infinite for no limit
     * @param distance    the distance from the query point to an entity, given its id and content
     * @return the nearest entity no farther than {@code maxDistance}, or empty when there is none
     * @throws IllegalArgumentException for a point that is not finite, a {@code maxDistance} that is negative or no
     *                                  number, a point the index refuses (a Tetree takes no negative coordinates) or a
     *                                  negative distance
     */
    public Optional<NearestEntity<ID, Content>> nearestEntity(Point3f query, double maxDistance,
                                                             ToDoubleBiFunction<? super ID, ? super Content> distance) {
        Objects.requireNonNull(distance, "distance cannot be null");
        if (!Float.isFinite(query.x) || !Float.isFinite(query.y) || !Float.isFinite(query.z)) {
            throw new IllegalArgumentException("query point is not finite: " + query);
        }
        if (!(maxDistance >= 0)) {
            throw new IllegalArgumentException("maxDistance must be at least zero: " + maxDistance);
        }
        validateSpatialConstraints(query);
        lock.readLock().lock();
        try {
            return Optional.ofNullable(currentBoxTree().nearest(query, maxDistance, distance));
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Call the visitor with every entity whose box meets or touches the region, each once, in no particular order, and
     * without making a list of them. An entity's box is its bounds, or with none its position, as for
     * {@link #entitiesInRegion}; an entity whose box has a coordinate that is no number meets nothing.
     * <p>
     * The visitor is called holding this index's read lock: it may read the index, and must not write to it (the write
     * would wait for this thread's own read lock, for ever) or wait on a thread that does. A move that DSOC has deferred
     * is not yet written: the visitor is called for the entity's stored box, as {@link #entitiesInRegion} finds it. The
     * cost is that of {@link #nearestEntity}.
     *
     * @param region  the closed box to search, its low corner at most its high corner in each axis; its sides may be
     *                infinite
     * @param visitor given the id and content of each entity; answers whether to go on
     * @return false when the visitor stopped the search
     * @throws IllegalArgumentException for a region with a side that is no number or ends before it starts, or one the
     *                                  index refuses (a Tetree takes no negative coordinates)
     */
    public boolean visitEntitiesIn(VolumeBounds region, BiPredicate<? super ID, ? super Content> visitor) {
        Objects.requireNonNull(visitor, "visitor cannot be null");
        if (!(region.minX() <= region.maxX() && region.minY() <= region.maxY() && region.minZ() <= region.maxZ())) {
            throw new IllegalArgumentException("region has no extent: " + region);
        }
        validateSpatialConstraints(new Point3f(region.minX(), region.minY(), region.minZ()));
        lock.readLock().lock();
        try {
            return currentBoxTree().visit(region, visitor);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * The tree over the entities as they now are. The caller holds the read lock, so no other thread changes them through
     * the index meanwhile. A query made by the thread that holds the write lock runs in the middle of a mutation: it
     * builds a tree of its own and keeps none, as for k-NN.
     */
    private EntityBoxTree<ID, Content> currentBoxTree() {
        var count = entityManager.modificationCount();
        if (lock instanceof ReentrantReadWriteLock rw && rw.isWriteLockedByCurrentThread()) {
            return EntityBoxTree.of(entityManager, count);
        }
        var held = boxTree;
        if (held != null && held.version() == count) {
            return held;
        }
        // one thread builds it; the others that found it out of date wait here and take what it built
        synchronized (boxTreeBuild) {
            count = entityManager.modificationCount();
            held = boxTree;
            if (held == null || held.version() != count) {
                held = EntityBoxTree.of(entityManager, count);
                boxTree = held;
            }
            return held;
        }
    }

    /**
     * Get a stream of leaf nodes (nodes with no children).
     *
     * @return Stream of leaf nodes
     */
    public Stream<SpatialIndex.SpatialNode<Key, ID>> leafStream() {
        lock.readLock().lock();
        try {
            // Materialize inside lock to avoid lazy stream evaluating after lock release
            var results = spatialIndex.entrySet()
                                      .stream()
                                      .filter(entry -> !entry.getValue().isEmpty() && !hasChildren(entry.getKey()))
                                      .map(entry -> new SpatialIndex.SpatialNode<>(entry.getKey(),
                                                                                   new HashSet<>(entry.getValue().getEntityIds())))
                                      .collect(Collectors.toList());
            return results.stream();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get a stream of nodes at a specific level.
     *
     * @param level The spatial level
     * @return Stream of nodes at the specified level
     */
    public Stream<SpatialIndex.SpatialNode<Key, ID>> levelStream(byte level) {
        lock.readLock().lock();
        try {
            // Materialize inside lock to avoid lazy stream evaluating after lock release
            var results = spatialIndex.keySet()
                                      .stream()
                                      .filter(index -> index.getLevel() == level)
                                      .map(index -> Map.entry(index, spatialIndex.get(index)))
                                      .filter(entry -> entry.getValue() != null && !entry.getValue().isEmpty())
                                      .map(entry -> new SpatialIndex.SpatialNode<>(entry.getKey(),
                                                                                   new HashSet<>(entry.getValue().getEntityIds())))
                                      .collect(Collectors.toList());
            return results.stream();
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Point-precise + level-precise entity lookup. RDR-008 P6: delegates to {@code EntityLifecycleManager}. */
    @Override
    public List<ID> lookup(Point3f position, byte level) {
        return entityLifecycle.lookup(position, level);
    }

    public int nodeCount() {
        lock.readLock().lock();
        try {
            return (int) getSpatialIndex().values().stream().filter(node -> !node.isEmpty()).count();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get a stream of all non-empty nodes in the spatial index.
     *
     * @return Stream of spatial nodes
     */
    public Stream<SpatialIndex.SpatialNode<Key, ID>> nodeStream() {
        lock.readLock().lock();
        try {
            // Materialize inside lock to avoid lazy stream evaluating after lock release
            var results = spatialIndex.entrySet()
                                      .stream()
                                      .filter(entry -> !entry.getValue().isEmpty())
                                      .map(entry -> new SpatialIndex.SpatialNode<>(entry.getKey(),
                                                                                   new HashSet<>(entry.getValue().getEntityIds())))
                                      .collect(Collectors.toList());
            return results.stream();
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public Stream<SpatialIndex.SpatialNode<Key, ID>> nodes() {
        lock.readLock().lock();
        try {
            // Must collect results inside lock to avoid concurrent modification
            var results = getSpatialIndex().entrySet()
                                           .stream()
                                           .filter(entry -> !entry.getValue().isEmpty())
                                           .map(entry -> new SpatialIndex.SpatialNode<>(entry.getKey(), new HashSet<>(
                                           entry.getValue().getEntityIds())))
                                           .collect(Collectors.toList());
            return results.stream();
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Find all entities intersecting the plane within {@code tolerance}. RDR-008 P4: delegates to {@link Culler}. */
    public List<PlaneIntersection<ID, Content>> planeIntersectAll(Plane3D plane, float tolerance) {
        return culler.planeIntersectAll(plane, tolerance);
    }

    // ===== Common Spatial Query Base =====

    /**
     * Find all entities exactly intersecting the plane: the points on it and the boxes it crosses or touches.
     * RDR-008 P4: delegates to {@link Culler}.
     */
    public List<PlaneIntersection<ID, Content>> planeIntersectAll(Plane3D plane) {
        return culler.planeIntersectAll(plane);
    }

    /** Find all entities on the negative side of the plane. RDR-008 P4: delegates to {@link Culler}. */
    public List<PlaneIntersection<ID, Content>> planeIntersectNegativeSide(Plane3D plane) {
        return culler.planeIntersectNegativeSide(plane);
    }

    /** Find all entities on the positive side of the plane. RDR-008 P4: delegates to {@link Culler}. */
    public List<PlaneIntersection<ID, Content>> planeIntersectPositiveSide(Plane3D plane) {
        return culler.planeIntersectPositiveSide(plane);
    }

    /** Find all entities within {@code maxDistance} of the plane. RDR-008 P4: delegates to {@link Culler}. */
    public List<PlaneIntersection<ID, Content>> planeIntersectWithinDistance(Plane3D plane, float maxDistance) {
        return culler.planeIntersectWithinDistance(plane, maxDistance);
    }

    /**
     * Pre-allocate nodes based on sample positions. Analyzes the sample to predict node distribution for the full
     * dataset.
     *
     * @param samplePositions    Sample positions representing the distribution
     * @param totalExpectedCount Total number of entities expected
     * @param level              The tree level for analysis
     */
    public void preAllocateAdaptive(List<Point3f> samplePositions, int totalExpectedCount, byte level) {
        if (samplePositions.isEmpty()) {
            return;
        }

        lock.writeLock().lock();
        try {
            // Analyze sample distribution
            var uniqueMortonCodes = new HashSet<Key>();
            for (var pos : samplePositions) {
                var morton = calculateSpatialIndex(pos, level);
                uniqueMortonCodes.add(morton);
            }

            // Estimate total nodes needed
            var estimatedNodes = NodeEstimator.estimateFromSamples(totalExpectedCount, samplePositions.size(),
                                                                   uniqueMortonCodes.size(), maxEntitiesPerNode);

            // Pre-allocate the unique nodes found in sample
            var created = 0;
            for (var morton : uniqueMortonCodes) {
                if (!spatialIndex.containsKey(morton)) {
                    var node = createNode();
                    spatialIndex.put(morton, node);
                    // morton is already added to spatialIndex above
                    created++;
                }
            }

            // Note: HashMap pre-sizing would require recreating the map with initial capacity
            // For now, just log the recommendation
            var remainingCapacity = estimatedNodes - created;
            if (remainingCapacity > 0) {
                log.debug("Recommendation: Pre-size HashMap for {} additional nodes", remainingCapacity);
            }

            log.debug("Pre-allocated {} nodes adaptively (sample size: {}, estimated total: {})", created,
                      samplePositions.size(), estimatedNodes);

        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Pre-allocate nodes based on expected entity count and distribution. It is meant to cut allocation overhead during a bulk
     * insertion; the gain has not been measured (a 2026-12-20 probe found bulk insertion about as fast as single
     * inserts).
     *
     * @param expectedEntityCount Expected number of entities to insert
     * @param distribution        Spatial distribution pattern of entities
     */
    public void preAllocateNodes(int expectedEntityCount, NodeEstimator.SpatialDistribution distribution) {
        lock.writeLock().lock();
        try {
            // Estimate required nodes
            var estimatedNodes = NodeEstimator.estimateNodeCount(expectedEntityCount, maxEntitiesPerNode, maxDepth,
                                                                 distribution);

            // Pre-size the HashMap to avoid rehashing
            // Note: We would need to recreate the HashMap with initial capacity since
            // Java's HashMap doesn't have ensureCapacity. For now, we'll just log the recommendation.
            var recommendedCapacity = (int) (estimatedNodes / 0.75f) + 1; // Account for load factor

            // Pre-allocate TreeSet capacity if possible
            // Note: TreeSet doesn't have pre-allocation, but we can optimize by
            // using a more efficient set implementation if needed

            log.debug("Pre-allocated capacity for {} nodes (estimated from {} entities)", estimatedNodes,
                      expectedEntityCount);

        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Pre-allocate nodes for a uniform grid at a specific level. Useful when you know entities will be distributed
     * uniformly.
     *
     * @param level             The tree level to pre-allocate
     * @param nodesPerDimension Number of nodes per dimension (total = n³)
     */
    public void preAllocateUniformGrid(byte level, int nodesPerDimension) {
        if (level > maxDepth) {
            throw new IllegalArgumentException("Level " + level + " exceeds maxDepth " + maxDepth);
        }

        lock.writeLock().lock();
        try {
            var totalNodes = NodeEstimator.estimateUniformGridNodes(level, nodesPerDimension);

            // Pre-create nodes in a grid pattern
            var cellSize = getCellSizeAtLevel(level);
            var created = 0;

            for (int x = 0; x < nodesPerDimension && created < totalNodes; x++) {
                for (int y = 0; y < nodesPerDimension && created < totalNodes; y++) {
                    for (int z = 0; z < nodesPerDimension && created < totalNodes; z++) {
                        var position = new Point3f(x * cellSize + cellSize / 2, y * cellSize + cellSize / 2,
                                                   z * cellSize + cellSize / 2);

                        var mortonIndex = calculateSpatialIndex(position, level);

                        // Only create if doesn't exist
                        if (!spatialIndex.containsKey(mortonIndex)) {
                            var node = createNode();
                            spatialIndex.put(mortonIndex, node);
                            // mortonIndex is already added to spatialIndex above
                            created++;
                        }
                    }
                }
            }

            log.debug("Pre-allocated {} nodes in uniform grid at level {}", created, level);

        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * A forest query calls this with the index's read lock held: see {@link #kNearestNeighbors} for what an override
     * must not do.
     */
    @Override
    public List<RayIntersection<ID, Content>> rayIntersectAll(Ray3D ray) {
        validateSpatialConstraints(ray.origin());
        return culler.rayIntersectAll(ray);
    }

    // ===== Ray Intersection Abstract Methods =====

    /**
     * {@inheritDoc}
     * <p>
     * A forest query calls this with the index's read lock held: see {@link #kNearestNeighbors} for what an override
     * must not do.
     */
    @Override
    public Optional<RayIntersection<ID, Content>> rayIntersectFirst(Ray3D ray) {
        validateSpatialConstraints(ray.origin());
        return culler.rayIntersectFirst(ray);
    }

    @Override
    public List<RayIntersection<ID, Content>> rayIntersectWithin(Ray3D ray, float maxDistance) {
        validateSpatialConstraints(ray.origin());
        return culler.rayIntersectWithin(ray, maxDistance);
    }

    /**
     * Manually trigger tree rebalancing.
     */
    public TreeBalancer.RebalancingResult rebalanceTree() {
        // treeBalancer is never null: structures with no tree to balance (e.g. SFCArrayIndex) supply a
        // NoOpTreeBalancer (Luciferase-7sv7), which returns a benign no-op result here.
        lock.writeLock().lock();
        try (var held = entityManager.holdListenerFailures()) {
            return treeBalancer.rebalanceTree();
        } finally {
            lock.writeLock().unlock();
        }
    }

    // ===== Ray Intersection Implementation =====

    /** Parallel batch removal. RDR-008 P6: delegates to {@code EntityLifecycleManager}. */
    public CompletableFuture<Integer> removeBatchParallel(List<ID> entityIds) {
        return entityLifecycle.removeBatchParallel(entityIds);
    }

    /** Remove an entity by ID. RDR-008 P6: delegates to {@code EntityLifecycleManager}. */
    @Override
    public boolean removeEntity(ID entityId) {
        return entityLifecycle.removeEntity(entityId);
    }

    /**
     * @return the clock this index times itself on now: the one {@link #setClock} last accepted, or the system clock
     */
    public Clock getClock() {
        return clock;
    }

    /**
     * The clock of the parts this index builds: it reads whatever clock {@link #setClock} last set.
     */
    protected Clock indexClock() {
        return indexClock;
    }

    /**
     * Inject a clock for deterministic time control in tests (Luciferase-7wzml.125 / mt7hi).
     * Defaults to {@link Clock#system()} at construction time. It reaches everything the index builds: the entity
     * manager, locking strategy, tree builder, subdivision manager, balancer, bulk operations, entity lifecycle, ghost
     * manager and occlusion culling.
     * <p>
     * The clock must support {@link Clock#nanoTime()}, which times bulk work, rebalancing and culls, so
     * {@link Clock#fixed} is refused. {@code Clock} has a default {@code nanoTime()} that reads the system, so a clock
     * written as a lambda sets the millisecond timestamps only; the durations still run on real time.
     *
     * @param clock the clock to use
     * @throws NullPointerException     if the clock is null
     * @throws IllegalArgumentException if the clock has no {@code nanoTime()}, or is this index's own
     *                                  {@link #indexClock()}; nothing changes
     */
    public void setClock(Clock clock) {
        Objects.requireNonNull(clock, "clock must not be null");
        DelegatingClock.refuseSelf(clock, indexClock);
        TimingClocks.requireTiming(clock);
        synchronized (clockMonitor) {
            this.clock = clock;
            if (dsoc != null) {
                dsoc.setClock(clock);
            }
        }
    }

    /**
     * Enable or disable automatic balancing.
     */
    public void setAutoBalancingEnabled(boolean enabled) {
        lock.writeLock().lock();
        try {
            this.autoBalancingEnabled = enabled;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Set the balancing strategy.
     */
    public void setBalancingStrategy(TreeBalancingStrategy<ID> strategy) {
        lock.writeLock().lock();
        try {
            this.balancingStrategy = Objects.requireNonNull(strategy);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public TreeBalancingStrategy<ID> getBalancingStrategy() {
        lock.readLock().lock();
        try {
            return balancingStrategy;
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public void setCollisionShape(ID entityId, CollisionShape shape) {
        setCollisionShape(entityId, shape, KeptBox.SHAPES);
    }

    /**
     * {@link #setCollisionShape(EntityID, CollisionShape)} for an entity that brings what it keeps of its box from
     * before ({@link com.hellblazer.luciferase.lucien.entity.EntityManager#getKeptBox}): the shape's box, another in its
     * place, or none. When the entity's box changes, the entity is filed again, by what it then has.
     */
    public void setCollisionShape(ID entityId, CollisionShape shape, KeptBox kept) {
        lock.writeLock().lock();
        try {
            try (var held = entityManager.holdListenerFailures()) {
                var before = entityManager.getEntityBounds(entityId);
                collisions.setCollisionShape(entityId, shape);
                if (kept.replacesTheShapes()) {
                    entityManager.setEntityBounds(entityId, kept.given());
                }
                if (!Objects.equals(before, entityManager.getEntityBounds(entityId))) {
                    entityLifecycle.refile(entityId);
                }
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Shutdown parallel operations (cleanup resources)
     */
    public void shutdownParallelOperations() {
        if (parallelOperations != null) {
            parallelOperations.shutdown();
        }
    }

    /**
     * Release all resources held by this index: parallel operation pools and distributed ghost subsystem.
     * Implements {@link AutoCloseable} so try-with-resources works (Luciferase-7wzml.60).
     */
    @Override
    public void close() {
        var ops = parallelOperations;
        if (ops != null) {
            ops.close();
        }
        ghost.shutdownDistributedGhosts();
    }

    // ===== Plane Intersection Abstract Methods =====

    /**
     * Get the number of non-empty nodes in this spatial index.
     *
     * @return the number of non-empty nodes
     */
    public int size() {
        // Read-lock for a consistent count (Luciferase-xiv5u): the class documents consistent reads, but this
        // streamed values() with no lock, so a concurrent mutation could be counted half-applied.
        lock.readLock().lock();
        try {
            return (int) spatialIndex.values().stream().filter(node -> !node.isEmpty()).count();
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public void traverse(TreeVisitor<Key, ID, Content> visitor, TraversalStrategy strategy) {
        lock.readLock().lock();
        try {
            // Count total nodes and entities
            var totalNodes = nodeCount();
            var totalEntities = entityCount();

            visitor.beginTraversal(totalNodes, totalEntities);

            var context = new TraversalContext<Key, ID>();

            // Get root nodes based on implementation
            var rootNodes = getRootNodes();

            if (isBreadthFirst(strategy)) {
                // One queue for all the roots, drained once, so the levels are reported in order across roots
                for (var rootIndex : rootNodes) {
                    context.pushNode(rootIndex, 0, null, 0);
                }
                processBreadthFirstQueue(visitor, strategy, context);
            } else {
                for (var rootIndex : rootNodes) {
                    traverseNode(rootIndex, visitor, strategy, context, null, 0, 0);
                }
            }

            visitor.endTraversal(context.getNodesVisited(), context.getEntitiesVisited());
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public void traverseFrom(TreeVisitor<Key, ID, Content> visitor, TraversalStrategy strategy, Key startNodeIndex) {
        lock.readLock().lock();
        try {
            if (!hasNode(startNodeIndex)) {
                visitor.beginTraversal(0, 0);
                visitor.endTraversal(0, 0);
                return;
            }

            visitor.beginTraversal(-1, -1); // Unknown totals

            var context = new TraversalContext<Key, ID>();
            traverseNode(startNodeIndex, visitor, strategy, context, null, startNodeIndex.getLevel(),
                         startNodeIndex.getLevel());

            visitor.endTraversal(context.getNodesVisited(), context.getEntitiesVisited());
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public void traverseRegion(TreeVisitor<Key, ID, Content> visitor, Spatial region, TraversalStrategy strategy) {
        lock.readLock().lock();
        try {
            validateSpatialConstraints(region);

            var bounds = getVolumeBounds(region);
            if (bounds == null) {
                visitor.beginTraversal(0, 0);
                visitor.endTraversal(0, 0);
                return;
            }

            // Find nodes in region
            var nodesInRegion = new ArrayList<>(
            spatialRangeQuery(bounds, true).map(Map.Entry::getKey).collect(Collectors.toList()));
            if (entityManager.mayHaveBoundedEntities()) {
                var keys = new TreeSet<>(nodesInRegion);
                forEachNodeReaching(box -> Spatial.meetsBox(region, box), (key, node) -> keys.add(key));
                nodesInRegion = new ArrayList<>(keys);
            }

            visitor.beginTraversal(nodesInRegion.size(), -1);

            var context = new TraversalContext<Key, ID>();

            if (isBreadthFirst(strategy)) {
                // One queue for all the region's nodes, shallowest first (the sort is stable), drained once
                nodesInRegion.sort(Comparator.comparingInt(Key::getLevel));
                for (var nodeIndex : nodesInRegion) {
                    context.pushNode(nodeIndex, nodeIndex.getLevel(), null, nodeIndex.getLevel());
                }
                processBreadthFirstQueue(visitor, strategy, context);
            } else {
                for (var nodeIndex : nodesInRegion) {
                    if (!context.isVisited(nodeIndex)) {
                        traverseNode(nodeIndex, visitor, strategy, context, null, nodeIndex.getLevel(),
                                     nodeIndex.getLevel());
                    }
                }
            }

            visitor.endTraversal(context.getNodesVisited(), context.getEntitiesVisited());
        } finally {
            lock.readLock().unlock();
        }
    }

    // ===== Plane Intersection Implementation =====

    /**
     * Clear pre-allocated but empty nodes to free memory. Useful after bulk loading if many pre-allocated nodes weren't
     * used. A split node holds nothing and stays: queries pass through it to the nodes below.
     */
    public void trimEmptyNodes() {
        lock.writeLock().lock();
        try {
            var emptyNodes = new ArrayList<Key>();

            // Find empty nodes
            for (var entry : spatialIndex.entrySet()) {
                if (entry.getValue().isEmpty() && !entry.getValue().hasChildren()) {
                    emptyNodes.add(entry.getKey());
                }
            }

            // Remove empty nodes
            for (var key : emptyNodes) {
                removeIfDead(key);
            }

            if (!emptyNodes.isEmpty()) {
                log.debug("Trimmed {} empty pre-allocated nodes", emptyNodes.size());
            }

        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Parallel batch updates. Not all-or-nothing: a refused update leaves that entity where it was, and the others are
     * applied. RDR-008 P6: delegates to {@code EntityLifecycleManager}.
     */
    public CompletableFuture<List<ID>> updateBatchParallel(List<ID> entityIds, List<Point3f> newPositions, byte level) {
        return entityLifecycle.updateBatchParallel(entityIds, newPositions, level);
    }

    /**
     * Update an entity's position. Preserves the P1 DSOC seam through {@code EntityLifecycleManager} (which reads
     * the {@code dsoc} controller via {@code EntityLifecycleHostImpl} at each call). RDR-008 P6: delegates to
     * {@code EntityLifecycleManager}.
     * <p>
     * <b>Deferral with DSOC.</b> When DSOC is enabled and the entity is hidden behind a valid temporal bounding
     * volume, the move may be deferred: this call returns without applying it, and {@code getEntityPosition}, k-NN,
     * range, ray and collision queries see the entity at its previous position until the deferral ends. It ends, and
     * the move is applied under the write lock, when the DSOC cull finds the entity visible at the new position, when
     * the TBV expires ({@link #nextFrame()} or the cull), when DSOC is auto-disabled, replaced or skipped for a cull,
     * and on the entity's next update. A pending move is dropped when the entity is removed or inserted again or the
     * index is cleared. A thread that holds the index's read lock cannot trigger the application; the next call
     * from another context does. A deferred move does not update the entity's dynamics: they see the late apply as one
     * step spanning the deferral (velocity averaged over it), and only the newest destination is kept. See
     * {@code DSOC_API.md}.
     */
    @Override
    public void updateEntity(ID entityId, Point3f newPosition, byte level) {
        entityLifecycle.updateEntity(entityId, newPosition, level);
    }

    /**
     * The level at which an insert from the root files an entity at {@code position}: that of the first node on the way
     * down that is not split, and no deeper than {@code deepest}. An index with no node hierarchy answers 0, as does a
     * position outside the domain of the index.
     */
    byte levelFromRoot(Point3f position, byte deepest) {
        if (nearestPositionWithCell(position) != position) {
            return 0;
        }
        lock.readLock().lock();
        try {
            return keyFromRoot(position, deepest).getLevel();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * The cell an insert from the root files an entity at {@code position} in, stopping at {@code deepest}. On a face
     * that two cells share it is the one a node subdivision picks, which need not be the one
     * {@code calculateSpatialIndex} names. The caller holds the lock.
     */
    Key keyFromRoot(Point3f position, byte deepest) {
        byte level = 0;
        var key = calculateSpatialIndex(position, level);
        while (level < deepest && level < maxDepth && hasChildren(key)) {
            key = subdivisionChildOf(key, level, position);
            level++;
        }
        return key;
    }

    /**
     * The entities at exactly {@code position} in the nodes on the way from the root to it: an entity is found at its
     * own position even where the way from the root and {@code calculateSpatialIndex} name different cells. The caller
     * holds the lock.
     */
    private List<ID> atPositionFromRoot(Point3f position) {
        var found = new ArrayList<ID>();
        if (!hasNodeHierarchy()) {
            return found;
        }
        var key = calculateSpatialIndex(position, (byte) 0);
        for (byte level = 0; ; level++) {
            var node = spatialIndex.get(key);
            if (node != null) {
                for (var entityId : node.getEntityIds()) {
                    if (position.equals(entityManager.getEntityPosition(entityId))) {
                        found.add(entityId);
                    }
                }
            }
            if (level >= maxDepth || !hasChildren(key)) {
                return found;
            }
            key = subdivisionChildOf(key, level, position);
        }
    }

    /**
     * Whether a node on the way from the root to the entity's position holds it, so that a lookup from the root finds
     * it. False for an entity the index does not hold.
     */
    public boolean isReachedFromRoot(ID entityId) {
        lock.readLock().lock();
        try {
            var position = entityManager.getEntityPosition(entityId);
            if (position == null || nearestPositionWithCell(position) != position) {
                return false;
            }
            var locations = entityManager.getEntityLocations(entityId);
            var key = calculateSpatialIndex(position, (byte) 0);
            for (byte level = 0; ; level++) {
                if (locations.contains(key)) {
                    return true;
                }
                if (level >= maxDepth || !hasChildren(key)) {
                    return false;
                }
                key = subdivisionChildOf(key, level, position);
            }
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Insert so that a lookup from the root finds the entity, under one hold of the write lock. An entity that was
     * spanned at {@code deepest} elsewhere, given its box here, is spanned over the cells of the level the tree is split
     * to around {@code position}, {@code deepest} at most, and spanned again as those split. Anything else, given no
     * box, is inserted at level 0, which goes down through every split node, past {@code deepest} where the tree is
     * split further, into the cell a node subdivision would pick. An index with no node hierarchy has no walk to make,
     * and inserts at {@code deepest}.
     *
     * @param spanned the box of an entity that was spanned at {@code deepest}, or null for one that was not
     */
    public void insertFromRoot(ID entityId, Point3f position, byte deepest, Content content, EntityBounds spanned) {
        insertFromRoot(entityId, position, deepest, content, spanned, spanned);
    }

    /**
     * {@link #insertFromRoot(EntityID, Point3f, byte, Object, EntityBounds)} for an entity that brings a box apart from
     * the one it is filed by: {@code box} is recorded with it, and filing goes by {@code spanned} alone. No bounds
     * listener is told of {@code box}, as for a new entity.
     * <p>
     * <b>Not API.</b> This method is public for the forest, and may change or go in any release.
     */
    public void insertFromRoot(ID entityId, Point3f position, byte deepest, Content content, EntityBounds spanned,
                               EntityBounds box) {
        lock.writeLock().lock();
        try {
            validateEntityPosition(position);
            // With no nodes that split there is no walk to make: the entity is filed at the deepest level itself
            var walks = hasNodeHierarchy();
            var level = !walks ? deepest : spanned == null ? (byte) 0 : keyFromRoot(position, deepest).getLevel();
            insertArriving(entityId, position, level, deepest, content, spanned, box);
            entityLifecycle.recordFiling(entityId, deepest, walks);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Insert at {@code level} an entity held at that level elsewhere. One that was spanned, given its box, stays spanned
     * here, whatever the spanning policy would make of the box: over the cells of {@code level}, recorded as spanned at
     * {@code spannedAt}.
     *
     * An index with no node hierarchy finds a box by the level it is filed for, so there {@code level} is taken as no
     * coarser than {@code spannedAt} for a spanned entity.
     *
     * With {@code level} deeper than {@code spannedAt}, the spanning policy decides at {@code level}: if it spans the
     * box, {@code level} is recorded instead; if not, the entity is held in one node and {@code spannedAt} stays
     * recorded.
     *
     * @param spanned the box of an entity that was spanned, or null for one that was not
     */
    public void insertAsHeld(ID entityId, Point3f position, byte level, byte spannedAt, Content content,
                             EntityBounds spanned) {
        insertAsHeld(entityId, position, level, spannedAt, content, spanned, spanned);
    }

    /**
     * {@link #insertAsHeld(EntityID, Point3f, byte, byte, Object, EntityBounds)} for an entity that brings a box apart
     * from the one it is filed by, as for
     * {@link #insertFromRoot(EntityID, Point3f, byte, Object, EntityBounds, EntityBounds)}.
     * <p>
     * <b>Not API.</b> This method is public for the forest, and may change or go in any release.
     */
    public void insertAsHeld(ID entityId, Point3f position, byte level, byte spannedAt, Content content,
                             EntityBounds spanned, EntityBounds box) {
        lock.writeLock().lock();
        try {
            // With no nodes that split, a box is found by the level it is filed for: the one it was spanned at
            var filed = spanned != null && !hasNodeHierarchy() && level < spannedAt ? spannedAt : level;
            insertArriving(entityId, position, filed, spannedAt, content, spanned, box);
            entityLifecycle.recordFiling(entityId, spanned != null ? (byte) Math.max(level, spannedAt) : level, false);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Insert at {@code level}, as spanned at {@code spannedAt} elsewhere when given a spanned box, and with {@code box}
     * recorded. Holds the write lock.
     */
    private void insertArriving(ID entityId, Point3f position, byte level, byte spannedAt, Content content,
                                EntityBounds spanned, EntityBounds box) {
        var held = entityManager.holdListenerFailures();
        Throwable thrown = null;
        try {
            if (spanned != null) {
                entityLifecycle.arrivingSpan(entityId, spannedAt);
            }
            if (box != spanned) {
                entityLifecycle.arrivingBox(entityId, box);
            }
            // Through insert, so that what a subclass does about an insert it also does about this one
            insert(entityId, position, level, content, spanned);
        } catch (Throwable e) {
            thrown = e;
            throw e;
        } finally {
            entityLifecycle.clearArrivingSpan();
            entityLifecycle.clearArrivingBox();
            held.closeAfter(thrown);
        }
    }

    /**
     * {@link #updateEntity} for a caller that keeps its entities reachable from the root: the entity is filed as
     * {@link #insertFromRoot} files it, once it is out of its old nodes. A move that DSOC defers is applied at level 0,
     * or at {@code deepest} in an index with no node hierarchy.
     */
    public void updateEntityFromRoot(ID entityId, Point3f newPosition, byte deepest) {
        entityLifecycle.updateEntityFromRoot(entityId, newPosition, deepest);
    }

    // Removed ensureAncestorNodes - not needed in pointerless SFC implementation

    /**
     * Add neighboring nodes to the k-NN search queue
     *
     * @param nodeIndex    current node index
     * @param toVisit      queue of nodes to visit
     * @param visitedNodes set of already visited nodes
     */
    protected abstract void addNeighboringNodes(Key nodeIndex, Queue<Key> toVisit, Set<Key> visitedNodes);

    /**
     * Calculate the spatial index for a position at a given level
     */
    protected abstract Key calculateSpatialIndex(Point3f position, byte level);

    /**
     * The key of the whole space at level 0. Every key this index holds can be compared with it, and a key of another
     * kind of index cannot.
     *
     * @return the level-0 key at the origin
     */
    public Key rootKey() {
        return calculateSpatialIndex(new Point3f(0, 0, 0), (byte) 0);
    }

    /**
     * Check and perform automatic balancing if needed.
     *
     * <p>Thread-safe: uses a CAS on {@code lastBalancingTime} so that at most one concurrent caller per interval
     * proceeds to rebalance (Luciferase-7wzml.125). Time is sourced from the injected {@link Clock} (mt7hi).
     */
    protected void checkAutoBalance() {
        if (!autoBalancingEnabled) {
            return;
        }

        var currentTime = clock.currentTimeMillis();
        var prev = lastBalancingTime.get();
        if (currentTime - prev < balancingStrategy.getMinRebalancingInterval()) {
            return;
        }

        // CAS: only the winner proceeds; others see the updated timestamp on their next check.
        if (!lastBalancingTime.compareAndSet(prev, currentTime)) {
            return;
        }

        var stats = getBalancingStats();
        if (!balancingStrategy.shouldRebalanceTree(stats)) {
            // Strategy decided against rebalancing; restore prev so the interval is not consumed.
            lastBalancingTime.compareAndSet(currentTime, prev);
            return;
        }
        try (var held = entityManager.holdListenerFailures()) {
            treeBalancer.rebalanceTree();
        }
    }

    // ===== Frustum Culling Implementation =====

    /**
     * Insert every entity under the id it gives, or none, for a subclass's bulk loaders: see
     * {@link com.hellblazer.luciferase.lucien.entity.EntityLifecycleManager#insertAllOrNothing}.
     */
    protected List<ID> insertAllOrNothing(List<EntityData<ID, Content>> entities) {
        return entityLifecycle.insertAllOrNothing(entities);
    }

    /**
     * Clean up empty nodes from the spatial index
     */
    protected void cleanupEmptyNode(Key spatialIndex, SpatialNodeImpl<ID> node) {
        if (node.isEmpty()) {
            removeIfDead(spatialIndex);
        }
    }

    /**
     * Remove the node at {@code key} if it holds nothing and no node is below it, and then the split nodes above it
     * that this leaves with nothing below them. A split node with nothing below it that still holds an entity becomes a
     * leaf.
     * A node that holds something, or has nodes below it, stays.
     */
    protected void removeIfDead(Key key) {
        var hierarchy = hasNodeHierarchy();
        for (var k = key; k != null; k = hierarchy ? k.parent() : null) {
            var node = spatialIndex.get(k);
            if (node == null) {
                continue; // the level holds no node: look further up
            }
            if (hierarchy && node.hasChildren()) {
                if (hasPresentDescendant(k)) {
                    return;
                }
                node.setHasChildren(false);
            } else if (!k.equals(key)) {
                return; // a leaf above stays, so nothing above it has changed
            }
            if (!node.isEmpty()) {
                return;
            }
            spatialIndex.remove(k);
            onNodeRemoved(k);
            // Return node to pool for reuse
            nodePool.release(node);
        }
    }

    /** Whether any node below {@code key} is present, for the key types of an index with a node hierarchy. */
    private boolean hasPresentDescendant(Key key) {
        if (spatialIndex.isEmpty()) {
            return false;
        }
        var deepest = spatialIndex.lastKey().getLevel(); // keys order by level first
        for (var l = (byte) (key.getLevel() + 1); l <= deepest; l++) {
            var found = spatialIndex.ceilingKey(key.firstDescendantAtLevel(l));
            if (found != null && found.compareTo(key.lastDescendantAtLevel(l)) <= 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Create the default subdivision strategy for this spatial index. Subclasses should override to provide their
     * specific strategy.
     */
    protected abstract SubdivisionStrategy<Key, ID, Content> createDefaultSubdivisionStrategy();

    /**
     * Create a new node instance
     */
    protected SpatialNodeImpl<ID> createNode() {
        if (dsoc != null && dsoc.isEnabled()) {
            return new OcclusionAwareSpatialNode<>(maxEntitiesPerNode);
        }
        return new SpatialNodeImpl<>(maxEntitiesPerNode);
    }

    /**
     * Façade implementation of the {@link FrustumGeometry} seam (RDR-008 P3, sub-interface split): supplies
     * {@code DsocController} the frustum-cluster façade operations it needs (traversal hooks, node bounds, cached
     * entity position). Private inner class preserves the underlying methods' original visibility. P4 re-homed the
     * standard non-DSOC cull fallback into the {@code Culler} feature object, exposed to DSOC through a separate
     * {@code FrustumCullProvider} seam.
     *
     * <p>NOTE: {@link CullGeometryImpl} mirrors three method signatures defined here — {@code getFrustumAdmittedNodes},
     * {@code doesFrustumIntersectNode}, {@code getCachedEntityPosition}; {@link KnnGeometryImpl},
     * {@link CollisionGeometryImpl}, and {@link CullGeometryImpl} additionally share {@code getCachedEntityPosition}.
     * Each cluster's sub-interface is intentionally independent (cluster-scoped) so they cannot share a base type
     * without crossing package boundaries. If any of these signatures changes, every mirroring inner class needs
     * the same change — neither compiler nor IDE will warn of the asymmetry.
     */
    private final class FrustumGeometryImpl implements FrustumGeometry<Key, ID, Content> {
        @Override
        public Stream<SpatialNodeImpl<ID>> getFrustumAdmittedNodes(Frustum3D frustum, Point3f cameraPosition) {
            return AbstractSpatialIndex.this.getFrustumAdmittedNodes(frustum, cameraPosition);
        }

        @Override
        public boolean doesFrustumIntersectNode(Key nodeIndex, Frustum3D frustum) {
            return AbstractSpatialIndex.this.doesFrustumIntersectNode(nodeIndex, frustum);
        }

        @Override
        public EntityBounds computeNodeBounds(Key nodeIndex) {
            return AbstractSpatialIndex.this.computeNodeBounds(nodeIndex);
        }

        @Override
        public Point3f getCachedEntityPosition(ID entityId) {
            return AbstractSpatialIndex.this.getCachedEntityPosition(entityId);
        }
    }

    /**
     * Façade implementation of the {@link CullGeometry} seam (RDR-008 P4): supplies {@code Culler} the cluster's
     * seven subclass-overridden traversal/intersect/distance hooks, the two cached entity accessors, and the
     * spanning-policy flag. Private inner class preserves the underlying methods' original visibility.
     *
     * <p>NOTE: this class duplicates method signatures with sibling inner classes — three with
     * {@link FrustumGeometryImpl} ({@code getFrustumAdmittedNodes}, {@code doesFrustumIntersectNode},
     * {@code getCachedEntityPosition}) and one with {@link CollisionGeometryImpl}
     * ({@code getCachedEntityBounds}). Each cluster's sub-interface is intentionally independent (P3 refinement)
     * and cannot share a base type without crossing package boundaries. Update every mirroring inner class if any
     * of these signatures changes.
     */
    private final class CullGeometryImpl implements CullGeometry<Key, ID, Content> {
        @Override
        public Spatial getCellBox(Key nodeIndex) {
            return AbstractSpatialIndex.this.getKnnCellBounds(nodeIndex);
        }

        @Override
        public Stream<Key> getFrustumTraversalOrder(Frustum3D frustum, Point3f cameraPosition) {
            return AbstractSpatialIndex.this.getFrustumTraversalOrder(frustum, cameraPosition);
        }

        @Override
        public Stream<SpatialNodeImpl<ID>> getFrustumAdmittedNodes(Frustum3D frustum, Point3f cameraPosition) {
            return AbstractSpatialIndex.this.getFrustumAdmittedNodes(frustum, cameraPosition);
        }

        @Override
        public boolean doesFrustumIntersectNode(Key nodeIndex, Frustum3D frustum) {
            return AbstractSpatialIndex.this.doesFrustumIntersectNode(nodeIndex, frustum);
        }

        @Override
        public Stream<Key> getPlaneTraversalOrder(Plane3D plane) {
            return AbstractSpatialIndex.this.getPlaneTraversalOrder(plane);
        }

        @Override
        public boolean doesPlaneIntersectNode(Key nodeIndex, Plane3D plane) {
            return AbstractSpatialIndex.this.doesPlaneIntersectNode(nodeIndex, plane);
        }

        @Override
        public Stream<Key> getRayTraversalOrder(Ray3D ray) {
            return AbstractSpatialIndex.this.getRayTraversalOrder(ray);
        }

        @Override
        public float getRayReachDistance(Key nodeIndex, Ray3D ray) {
            return AbstractSpatialIndex.this.getRayReachDistance(nodeIndex, ray);
        }

        @Override
        public Point3f getCachedEntityPosition(ID entityId) {
            return AbstractSpatialIndex.this.getCachedEntityPosition(entityId);
        }

        @Override
        public EntityBounds getCachedEntityBounds(ID entityId) {
            return AbstractSpatialIndex.this.getCachedEntityBounds(entityId);
        }

        @Override
        public boolean isSpanningEnabled() {
            return AbstractSpatialIndex.this.spanningPolicy.isSpanningEnabled();
        }
    }

    /**
     * Façade implementation of the {@link com.hellblazer.luciferase.lucien.collision.CollisionGeometry} seam
     * (RDR-008 P5): supplies {@code CollisionEngine} the collision-cluster façade operations it needs (two
     * subclass-overridden traversal hooks + the façade-resident range query + the two cached entity accessors).
     * Private inner class preserves the underlying methods' original visibility.
     *
     * <p>NOTE: this class duplicates the cached-entity accessor signatures with {@link FrustumGeometryImpl},
     * {@link CullGeometryImpl}, and {@link KnnGeometryImpl}, and the {@code findNodesIntersectingBounds(VolumeBounds)}
     * and {@code addNeighboringNodes} signatures with {@link KnnGeometryImpl}. Each cluster's sub-interface is
     * intentionally independent (P3 refinement) and cannot share a base type without crossing package boundaries.
     * Update sibling inner classes if any of these duplicated signatures changes — neither compiler nor IDE will
     * warn of the asymmetry.
     */
    private final class CollisionGeometryImpl
    implements com.hellblazer.luciferase.lucien.collision.CollisionGeometry<Key, ID, Content> {

        @Override
        public java.util.Set<Key> findNodesIntersectingBounds(VolumeBounds bounds) {
            return AbstractSpatialIndex.this.findNodesIntersectingBounds(bounds);
        }

        @Override
        public void addNeighboringNodes(Key nodeIndex, java.util.Queue<Key> toVisit, java.util.Set<Key> visitedNodes) {
            AbstractSpatialIndex.this.addNeighboringNodes(nodeIndex, toVisit, visitedNodes);
        }

        @Override
        public java.util.stream.Stream<java.util.Map.Entry<Key, SpatialNodeImpl<ID>>> spatialRangeQuery(
        VolumeBounds bounds, boolean includeIntersecting) {
            return AbstractSpatialIndex.this.spatialRangeQuery(bounds, includeIntersecting);
        }

        @Override
        public java.util.Collection<Key> nodesMeeting(VolumeBounds box) {
            return AbstractSpatialIndex.this.nodesMeeting(box);
        }

        @Override
        public Point3f getCachedEntityPosition(ID entityId) {
            return AbstractSpatialIndex.this.getCachedEntityPosition(entityId);
        }

        @Override
        public EntityBounds getCachedEntityBounds(ID entityId) {
            return AbstractSpatialIndex.this.getCachedEntityBounds(entityId);
        }
    }

    /**
     * Façade implementation of the {@link com.hellblazer.luciferase.lucien.entity.EntityLifecycleGeometry} seam
     * (RDR-008 P6): supplies {@code EntityLifecycleManager} the entity-lifecycle subclass-overridden hooks plus
     * the cached entity accessors. Private inner class preserves the underlying methods' original visibility.
     *
     * <p>NOTE: this class duplicates signatures with sibling inner classes —
     * {@code calculateSpatialIndex}, {@code getCellSizeAtLevel}, and {@code validateSpatialConstraints} are
     * shared with {@link KnnGeometryImpl}. The entity-lifecycle-specific insertion hooks
     * ({@code hasChildren}, {@code handleNodeSubdivision}, {@code onNodeRemoved}, {@code insertWithSpanning},
     * {@code cleanupEmptyNode}) appear only here. Node creation is NOT on the {@link
     * com.hellblazer.luciferase.lucien.entity.EntityLifecycleGeometry} interface — it reaches the facade through
     * the {@link SpatialNodePool} factory captured at construction time ({@code this::createNode}, ctor),
     * preserving the DSOC-aware {@link #createNode()} dispatch through the pool. Each cluster's sub-interface is
     * intentionally independent (P3 refinement) and cannot share a base type without crossing package
     * boundaries. Update sibling inner classes if any of these duplicated signatures changes — neither compiler
     * nor IDE will warn of the asymmetry.
     */
    private final class EntityLifecycleGeometryImpl
    implements com.hellblazer.luciferase.lucien.entity.EntityLifecycleGeometry<Key, ID, Content> {

        @Override
        public Key calculateSpatialIndex(Point3f position, byte level) {
            return AbstractSpatialIndex.this.calculateSpatialIndex(position, level);
        }

        @Override
        public float getCellSizeAtLevel(byte level) {
            return AbstractSpatialIndex.this.getCellSizeAtLevel(level);
        }

        @Override
        public void insertWithSpanning(ID entityId, EntityBounds bounds, byte level) {
            AbstractSpatialIndex.this.insertWithSpanning(entityId, bounds, level);
        }

        @Override
        public void validateSpatialConstraints(Point3f position) {
            AbstractSpatialIndex.this.validateSpatialConstraints(position);
        }

        @Override
        public void validateEntityPosition(Point3f position) {
            AbstractSpatialIndex.this.validateEntityPosition(position);
        }

        @Override
        public Point3f nearestPositionWithCell(Point3f position) {
            return AbstractSpatialIndex.this.nearestPositionWithCell(position);
        }

        @Override
        public boolean hasChildren(Key spatialIndex) {
            return AbstractSpatialIndex.this.hasChildren(spatialIndex);
        }

        @Override
        public void handleNodeSubdivision(Key spatialIndex, byte level, SpatialNodeImpl<ID> node) {
            AbstractSpatialIndex.this.handleNodeSubdivision(spatialIndex, level, node);
        }

        @Override
        public boolean hasNodeHierarchy() {
            return AbstractSpatialIndex.this.hasNodeHierarchy();
        }

        @Override
        public boolean stoppedShort(Key spatialIndex, Point3f position, byte level) {
            return AbstractSpatialIndex.this.stoppedShort(spatialIndex, position, level);
        }

        @Override
        public Key subdivisionChildOf(Key spatialIndex, byte level, Point3f position) {
            return AbstractSpatialIndex.this.subdivisionChildOf(spatialIndex, level, position);
        }

        @Override
        public void onNodeRemoved(Key spatialIndex) {
            AbstractSpatialIndex.this.onNodeRemoved(spatialIndex);
        }

        @Override
        public void cleanupEmptyNode(Key spatialIndex, SpatialNodeImpl<ID> node) {
            AbstractSpatialIndex.this.cleanupEmptyNode(spatialIndex, node);
        }

        @Override
        public Key keyFromRoot(Point3f position, byte deepest) {
            return AbstractSpatialIndex.this.keyFromRoot(position, deepest);
        }

        @Override
        public java.util.List<ID> atPositionFromRoot(Point3f position) {
            return AbstractSpatialIndex.this.atPositionFromRoot(position);
        }

        @Override
        public void spanIntoChildren(Key key) {
            var node = spatialIndex.get(key);
            if (node != null) {
                AbstractSpatialIndex.this.spanIntoChildren(key, key.getLevel(), node);
            }
        }

        @Override
        public java.util.List<ID> heldAbove(Key key) {
            return AbstractSpatialIndex.this.heldAbove(key);
        }
    }

    /**
     * Façade implementation of the {@link com.hellblazer.luciferase.lucien.entity.EntityLifecycleHost} seam
     * (RDR-008 P6): exposes the facade-internal infrastructure {@code EntityLifecycleManager} needs (bulk
     * config/processor/builder, parallel ops, node pool, deferred-subdivision manager, spanning policy, the DSOC
     * controller for the P1 updateEntity seam, the ghost-update hook, the auto-balance hook). Private inner class
     * preserves the underlying fields' original visibility. The accessors all return the latest reference at the
     * time of the call so mutable facade state (bulkConfig, parallelOperations, treeBuilder, the dsoc volatile)
     * is seen in real-time by the feature object.
     */
    private final class EntityLifecycleHostImpl
    implements com.hellblazer.luciferase.lucien.entity.EntityLifecycleHost<Key, ID, Content> {

        @Override
        public int maxEntitiesPerNode() {
            return AbstractSpatialIndex.this.maxEntitiesPerNode;
        }

        @Override
        public byte maxDepth() {
            return AbstractSpatialIndex.this.maxDepth;
        }

        @Override
        public int splitThreshold(byte level) {
            return AbstractSpatialIndex.this.splitThreshold(level);
        }

        @Override
        public BulkOperationConfig bulkConfig() {
            return AbstractSpatialIndex.this.bulkConfig;
        }

        @Override
        public BulkOperationProcessor<Key, ID, Content> bulkProcessor() {
            return AbstractSpatialIndex.this.bulkProcessor;
        }

        @Override
        public DeferredSubdivisionManager<Key, ID> subdivisionManager() {
            return AbstractSpatialIndex.this.subdivisionManager;
        }

        @Override
        public SpatialNodePool<ID> nodePool() {
            return AbstractSpatialIndex.this.nodePool;
        }

        @Override
        public ParallelBulkOperations<Key, ID, Content> parallelOperations() {
            return AbstractSpatialIndex.this.parallelOperations;
        }

        @Override
        public StackBasedTreeBuilder<Key, ID, Content> treeBuilder() {
            return AbstractSpatialIndex.this.treeBuilder;
        }

        @Override
        public EntitySpanningPolicy spanningPolicy() {
            return AbstractSpatialIndex.this.spanningPolicy;
        }

        @Override
        public boolean bulkLoadingMode() {
            return AbstractSpatialIndex.this.bulkLoadingMode;
        }

        @Override
        public void setBulkLoadingMode(boolean value) {
            AbstractSpatialIndex.this.bulkLoadingMode = value;
        }

        @Override
        public void enableBulkLoading() {
            AbstractSpatialIndex.this.enableBulkLoading();
        }

        @Override
        public void finalizeBulkLoading() {
            AbstractSpatialIndex.this.finalizeBulkLoading();
        }

        @Override
        public void configureTreeBuilder(StackBasedTreeBuilder.BuildConfig config) {
            AbstractSpatialIndex.this.configureTreeBuilder(config);
        }

        @Override
        public void triggerGhostUpdateAfterBulkInsert() {
            AbstractSpatialIndex.this.triggerGhostUpdateAfterBulkInsert();
        }

        @Override
        public AtomicBoolean takeRegion() {
            var region = regionSettled;
            regionSettled = null;
            return region;
        }

        @Override
        public void triggerGhostUpdateAfterAdaptation() {
            AbstractSpatialIndex.this.triggerGhostUpdateAfterAdaptation();
        }

        @Override
        public void republishGhosts() {
            AbstractSpatialIndex.this.ghost.republishDistributedGhosts();
        }

        @Override
        public void checkAutoBalance() {
            AbstractSpatialIndex.this.checkAutoBalance();
        }

        @Override
        public DsocController<Key, ID, Content> dsocController() {
            return AbstractSpatialIndex.this.dsoc;
        }

        @Override
        public void deferSubdivision(Key spatialIndex, SpatialNodeImpl<ID> node, int entityCount, byte level) {
            var manager = AbstractSpatialIndex.this.subdivisionManager;
            manager.deferSubdivision(spatialIndex, node, entityCount, level);
            // The candidate set is bounded: split what it holds now, during the load, rather than drop any of it
            if (manager.isFull()) {
                processDeferredSubdivisions();
            }
        }

        @Override
        public com.hellblazer.luciferase.lucien.StackBuilderHost<Key, ID, Content> stackBuilderTarget() {
            return stackBuilderHost;
        }
    }

    /**
     * Façade implementation of the {@link com.hellblazer.luciferase.lucien.StackBuilderHost} seam (RDR-008 P6
     * follow-up, bead {@code Luciferase-ts8}): supplies {@link StackBasedTreeBuilder} the six facade-internal
     * methods it consumes ({@code calculateSpatialIndex}, {@code createNode}, {@code getEntityManager},
     * {@code getSpatialIndex}, {@code getMaxDepth}, {@code getMaxEntitiesPerNode}). Private inner class preserves
     * each underlying method's original visibility.
     */
    private final class StackBuilderHostImpl implements com.hellblazer.luciferase.lucien.StackBuilderHost<Key, ID, Content> {

        @Override
        public Key calculateSpatialIndex(Point3f position, byte level) {
            return AbstractSpatialIndex.this.calculateSpatialIndex(position, level);
        }

        @Override
        public SpatialNodeImpl<ID> createNode() {
            return AbstractSpatialIndex.this.createNode();
        }

        @Override
        public com.hellblazer.luciferase.lucien.entity.EntityManager<Key, ID, Content> getEntityManager() {
            return AbstractSpatialIndex.this.getEntityManager();
        }

        @Override
        public java.util.Map<Key, SpatialNodeImpl<ID>> getSpatialIndex() {
            return AbstractSpatialIndex.this.getSpatialIndex();
        }

        @Override
        public byte getMaxDepth() {
            return AbstractSpatialIndex.this.getMaxDepth();
        }

        @Override
        public int getMaxEntitiesPerNode() {
            return AbstractSpatialIndex.this.getMaxEntitiesPerNode();
        }

        @Override
        public boolean splitsNodes() {
            return AbstractSpatialIndex.this.hasNodeHierarchy();
        }

        @Override
        public int connectToTree(Collection<Key> storedAt, byte startLevel) {
            return AbstractSpatialIndex.this.connectToTree(storedAt, startLevel);
        }
    }

    /**
     * Façade implementation of the {@link KnnGeometry} seam (RDR-008 P3): supplies {@code KnnSearcher} the k-NN-
     * cluster façade operations it needs (subclass geometry hooks + input validation). Private inner class preserves
     * the underlying methods' original visibility.
     */
    private final class KnnGeometryImpl implements KnnGeometry<Key, ID> {
        @Override
        public Key calculateSpatialIndex(Point3f position, byte level) {
            return AbstractSpatialIndex.this.calculateSpatialIndex(position, level);
        }

        @Override
        public float estimateNodeDistance(Key nodeIndex, Point3f queryPoint) {
            return AbstractSpatialIndex.this.estimateNodeDistance(nodeIndex, queryPoint);
        }

        @Override
        public boolean shouldContinueKNNSearch(Key nodeIndex, Point3f queryPoint,
                                               java.util.PriorityQueue<com.hellblazer.luciferase.lucien.entity.EntityDistance<ID>> candidates) {
            return AbstractSpatialIndex.this.shouldContinueKNNSearch(nodeIndex, queryPoint, candidates);
        }

        @Override
        public float getCellSizeAtLevel(byte level) {
            return AbstractSpatialIndex.this.getCellSizeAtLevel(level);
        }

        @Override
        public java.util.Set<Key> findNodesIntersectingBounds(VolumeBounds bounds) {
            return AbstractSpatialIndex.this.findNodesIntersectingBounds(bounds);
        }

        @Override
        public boolean knnRequiresFullDomainSweep() {
            return AbstractSpatialIndex.this.knnRequiresFullDomainSweep();
        }

        @Override
        public void addNeighboringNodes(Key nodeIndex, java.util.Queue<Key> toVisit, java.util.Set<Key> visitedNodes) {
            AbstractSpatialIndex.this.addNeighboringNodes(nodeIndex, toVisit, visitedNodes);
        }

        @Override
        public void validateSpatialConstraints(Point3f position) {
            AbstractSpatialIndex.this.validateSpatialConstraints(position);
        }

        @Override
        public Point3f getCachedEntityPosition(ID entityId) {
            return AbstractSpatialIndex.this.getCachedEntityPosition(entityId);
        }

        @Override
        public byte maxDepth() {
            return AbstractSpatialIndex.this.maxDepth;
        }

        @Override
        public Spatial getKnnCellBounds(Key nodeIndex) {
            return AbstractSpatialIndex.this.getKnnCellBounds(nodeIndex);
        }
    }

    /**
     * Create a spatial volume from bounds for filtering
     *
     * @param bounds the volume bounds
     * @return spatial volume
     */
    protected Spatial createSpatialFromBounds(VolumeBounds bounds) {
        return new Spatial.aabb(bounds.minX(), bounds.minY(), bounds.minZ(), bounds.maxX(), bounds.maxY(),
                                bounds.maxZ());
    }

    /**
     * Create a tree balancer instance. Default implementation provides basic balancing. Subclasses can override to
     * provide specialized balancing.
     */
    protected TreeBalancer<Key, ID> createTreeBalancer() {
        return new DefaultTreeBalancer();
    }

    /**
     * Whether every point of {@code cube} is in {@code volume}: the containment test of the cells that are cubes. Each
     * kind of volume is convex, so a cell is in one when its vertices are ({@link Spatial#containsPoint}).
     */
    protected static boolean isCubeContainedIn(Spatial.Cube cube, Spatial volume) {
        for (var i = 0; i < 8; i++) {
            var x = cube.originX() + ((i & 1) != 0 ? cube.extent() : 0);
            var y = cube.originY() + ((i & 2) != 0 ? cube.extent() : 0);
            var z = cube.originZ() + ((i & 4) != 0 ? cube.extent() : 0);
            if (!Spatial.containsPoint(volume, x, y, z)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Check if a frustum intersects with the given node
     *
     * @param nodeIndex the node's spatial index
     * @param frustum   the frustum to test
     * @return true if the frustum intersects the node
     */
    protected abstract boolean doesFrustumIntersectNode(Key nodeIndex, Frustum3D frustum);

    /**
     * Check if a node's bounds intersect with a volume
     */
    protected abstract boolean doesNodeIntersectVolume(Key nodeIndex, Spatial volume);

    /**
     * Test if a plane intersects with a node
     *
     * @param nodeIndex the node's spatial index
     * @param plane     the plane to test
     * @return true if the plane intersects the node
     */
    protected abstract boolean doesPlaneIntersectNode(Key nodeIndex, Plane3D plane);

    // ===== Collision Detection Implementation =====

    /**
     * Whether the ray meets the node's cell grown by the point-hit radius
     * ({@link CullGeometry#POINT_HIT_RADIUS}).
     *
     * @param nodeIndex the node's spatial index
     * @param ray       the ray to test
     * @return true if the ray comes near the node's cell
     */
    protected abstract boolean doesRayIntersectNode(Key nodeIndex, Ray3D ray);

    /**
     * Estimate the distance from a query point to the center of a spatial node. This is used for k-NN search
     * optimization to find the nearest starting nodes.
     *
     * @param nodeIndex  the spatial node index
     * @param queryPoint the query point
     * @return estimated distance from query point to node center
     */
    protected abstract float estimateNodeDistance(Key nodeIndex, Point3f queryPoint);

    /**
     * Filter nodes in SFC order using the given predicate and collect them into a list. This utility method combines
     * spatial ordering with filtering for better performance.
     *
     * @param nodePredicate predicate to test each node
     * @return list of node indices that match the predicate, in SFC order
     */
    protected List<Key> filterNodesInSFCOrder(java.util.function.BiPredicate<Key, SpatialNodeImpl<ID>> nodePredicate) {
        var filteredNodes = new ArrayList<Key>();
        for (var nodeIndex : spatialIndex.keySet()) {
            SpatialNodeImpl<ID> node = spatialIndex.get(nodeIndex);
            if (node != null && !node.isEmpty() && nodePredicate.test(nodeIndex, node)) {
                filteredNodes.add(nodeIndex);
            }
        }
        return filteredNodes;
    }

    /**
     * The finest level, up to the index's depth, whose cells are at least as wide as the bounds in every axis: no finer
     * cell can hold them. 0 when even the root cell is narrower.
     */
    protected byte findMinimumContainingLevel(VolumeBounds bounds) {
        var maxExtent = bounds.maxExtent();
        for (var level = maxDepth; level > 0; level--) {
            if (getCellSizeAtLevel(level) >= maxExtent) {
                return level;
            }
        }
        return 0;
    }

    /**
     * The finest occupied node whose cell holds the box, for an index whose cells of one level do not overlap: from the
     * finest level that can hold the box up to the root, only a cell at one of the box's {@link #holdingProbes} can.
     *
     * @param box   the bounds to hold
     * @param holds whether the node's cell holds the whole of the box
     * @return the node, or null when the box leaves the domain or no occupied node's cell holds it
     */
    protected SpatialIndex.SpatialNode<Key, ID> finestOccupiedHolding(VolumeBounds box,
                                                                     BiPredicate<Key, VolumeBounds> holds) {
        var size = getCellSizeAtLevel((byte) 0);
        if (box.minX() < 0 || box.minY() < 0 || box.minZ() < 0 || box.maxX() > size || box.maxY() > size
        || box.maxZ() > size) {
            return null;
        }
        // a flat box on the far face of the domain has its centre there, which is in no cell
        var last = Math.nextDown(size);
        var centre = box.innerCentre();
        centre.set(Math.min(centre.x, last), Math.min(centre.y, last), Math.min(centre.z, last));
        var probes = holdingProbes(centre, box);
        for (int level = findMinimumContainingLevel(box); level >= 0; level--) {
            for (var probe : probes) {
                var key = calculateSpatialIndex(probe, (byte) level);
                var node = spatialIndex.get(key);
                if (node != null && !node.isEmpty() && holds.test(key, box)) {
                    return new SpatialIndex.SpatialNode<>(key, new HashSet<>(node.getEntityIds()));
                }
            }
        }
        return null;
    }

    /**
     * The points at which the cells that may hold the box are looked up: its centre, and where the box is flat, the
     * point just below the centre in each flat axis. A flat box on a face between cells is held by the cells on both
     * sides of it, and the centre is filed in the upper one only.
     */
    protected static List<Point3f> holdingProbes(Point3f centre, VolumeBounds box) {
        var probes = new ArrayList<Point3f>(8);
        probes.add(centre);
        var flat = new boolean[] { box.minX() == box.maxX(), box.minY() == box.maxY(), box.minZ() == box.maxZ() };
        for (var axis = 0; axis < 3; axis++) {
            var at = axis == 0 ? centre.x : axis == 1 ? centre.y : centre.z;
            if (!flat[axis] || at <= 0) {
                continue;
            }
            for (var i = probes.size() - 1; i >= 0; i--) {
                var below = new Point3f(probes.get(i));
                switch (axis) {
                    case 0 -> below.x = Math.nextDown(at);
                    case 1 -> below.y = Math.nextDown(at);
                    default -> below.z = Math.nextDown(at);
                }
                probes.add(below);
            }
        }
        return probes;
    }

    /** Whether the cube holds the whole of the box. */
    protected static boolean cubeHolds(Spatial.Cube cube, VolumeBounds box) {
        return box.minX() >= cube.originX() && box.minY() >= cube.originY() && box.minZ() >= cube.originZ()
        && box.maxX() <= cube.originX() + cube.extent() && box.maxY() <= cube.originY() + cube.extent()
        && box.maxZ() <= cube.originZ() + cube.extent();
    }

    /**
     * Find all nodes that intersect with the given entity bounds. This is used for collision detection with bounded
     * entities.
     *
     * @param bounds the entity bounds to check
     * @return set of node indices that intersect with the bounds
     */
    protected Set<Key> findNodesIntersectingBounds(EntityBounds bounds) {
        var intersectingNodes = new HashSet<Key>();

        // Convert EntityBounds to VolumeBounds for spatial query
        var volumeBounds = new VolumeBounds(bounds.getMinX(), bounds.getMinY(), bounds.getMinZ(), bounds.getMaxX(),
                                            bounds.getMaxY(), bounds.getMaxZ());

        // Use spatial range query to find intersecting nodes
        spatialRangeQuery(volumeBounds, true).forEach(entry -> intersectingNodes.add(entry.getKey()));

        return intersectingNodes;
    }

    /**
     * Find all nodes that intersect with the given bounds. This method should be implemented efficiently by subclasses
     * using their specific spatial data structures (e.g., using sorted indices for range queries).
     *
     * @param bounds the volume bounds to check
     * @return set of node keys that intersect with the bounds
     */
    protected abstract Set<Key> findNodesIntersectingBounds(VolumeBounds bounds);

    /**
     * Get the cell size at a given level, in the same (world) coordinate space as entity positions
     * and query distances (to be implemented by subclasses).
     *
     * <p>Returns {@code float} rather than {@code int} so indices using normalized fractional
     * coordinates (e.g. Prism's [0,1) world) report a meaningful sub-unit cell size instead of
     * truncating it to 0. Integer-coordinate indices (Octree, Tetree, SFCArrayIndex) return their
     * integer cell size widened to {@code float} — exact for all levels (cell sizes are powers of
     * two below 2^24). Several distance/extent comparisons (k-NN search radius, level selection,
     * spanning) depend on this being world-space, not a truncated integer.</p>
     */
    protected abstract float getCellSizeAtLevel(byte level);

    /**
     * Not consulted by {@code kNearestNeighbors}: its search covers every node within {@code maxDistance}, from SFC
     * ranges or by scanning every node, so there is no partial search for a sweep to complete.
     */
    protected boolean knnRequiresFullDomainSweep() {
        return false;
    }

    /**
     * The map that holds the nodes, in key order. It is created while the constructor runs, so an override must not
     * use the state of its own class. A test overrides it to count lookups.
     */
    protected ConcurrentNavigableMap<Key, SpatialNodeImpl<ID>> createSpatialIndexMap() {
        return new ConcurrentSkipListMap<>();
    }

    /**
     * Get child nodes of a given node: the nearest nodes below it that are present in the index. Default
     * implementation returns an empty list, for indices that keep no hierarchy between their nodes; those also leave
     * {@link #hasNodeHierarchy()} false, so every node is a root. Hierarchical subclasses return
     * {@link #nearestPresentDescendants(SpatialKey)}.
     */
    protected List<Key> getChildNodes(Key nodeIndex) {
        return Collections.emptyList();
    }

    /**
     * Whether {@link #getChildNodes} links a node to the nodes below it. When true, a root is a node with no ancestor
     * in the index and the tree is walked from the roots down; when false, every node is a root with no children.
     * Octree and Tetree return true.
     */
    protected boolean hasNodeHierarchy() {
        return false;
    }

    /** A range of keys at one level, ends included. */
    private record Span<K>(K lo, K hi) {}

    /**
     * The nearest nodes below {@code node} that are present in the index: a present node whose nearest present
     * ancestor is {@code node}. A child at {@code level + 1} is one; so is a node several levels down when the levels
     * between it and {@code node} hold no node, which is what an index holds when entities are inserted at
     * different levels. The result is in level order, and in key order within a level.
     *
     * <p>The key type must support {@link SpatialKey#firstDescendantAtLevel} and order its keys level first, which
     * MortonKey and TetreeKey do: the descendants of a key at one level are then one subrange of the index, and the
     * deepest level present is the level of its last key.
     *
     * <p><b>Cost.</b> One pass per level below {@code node}, down to the deepest level present, and no walk up a
     * key's {@code parent()} chain. A pass finds its first key with {@code ceilingKey}; when it meets a key under a
     * nearest descendant found at a shallower level it jumps past that descendant's whole range with one
     * {@code higherKey}, so a key below a nearer one is never visited. For a node with {@code c} nearest descendants
     * and {@code D} levels below it, the lookups are at most about {@code c * D} (each pass jumps over each found
     * descendant once, and finds each new one with one lookup), plus {@code D} to start the passes, and sorting the
     * jump ranges costs {@code c log c} per pass. Every node is the nearest descendant of at most one node, so over
     * a full traversal the {@code c} sum to the node count {@code N}: the cost is {@code O(N * D)} lookups with
     * {@code D} at most 21, linear in {@code N}. The earlier version scanned every present key at every deeper level
     * and walked {@code parent()} for each, which is {@code O(N * D^2)} or worse.
     */
    protected List<Key> nearestPresentDescendants(Key node) {
        var result = new ArrayList<Key>();
        if (spatialIndex.isEmpty()) {
            return result;
        }
        var level = node.getLevel();
        byte deepest;
        try {
            deepest = spatialIndex.lastKey().getLevel();
        } catch (NoSuchElementException e) {
            return result; // emptied concurrently
        }
        var foundAbove = 0; // the entries of result found at shallower levels than the one being scanned
        for (var l = (byte) (level + 1); l <= deepest; l++) {
            var hi = node.lastDescendantAtLevel(l);
            // The level-l ranges of the nearest descendants found so far, in key order: the keys in them are not
            // nearest descendants of node.
            var covered = new ArrayList<Span<Key>>(foundAbove);
            for (var i = 0; i < foundAbove; i++) {
                var found = result.get(i);
                covered.add(new Span<>(found.firstDescendantAtLevel(l), found.lastDescendantAtLevel(l)));
            }
            covered.sort((a, b) -> a.lo().compareTo(b.lo()));
            var next = 0;
            var key = spatialIndex.ceilingKey(node.firstDescendantAtLevel(l));
            while (key != null && key.compareTo(hi) <= 0) {
                while (next < covered.size() && covered.get(next).hi().compareTo(key) < 0) {
                    next++;
                }
                if (next < covered.size() && covered.get(next).lo().compareTo(key) <= 0) {
                    key = spatialIndex.higherKey(covered.get(next).hi()); // under a nearer descendant: jump past it
                } else {
                    result.add(key);
                    key = spatialIndex.higherKey(key);
                }
            }
            foundAbove = result.size();
        }
        return result;
    }

    /**
     * Get nodes that should be traversed for frustum culling, ordered by distance from camera
     *
     * @param frustum        the frustum to test
     * @param cameraPosition the camera position for distance sorting
     * @return stream of node indices ordered by distance from camera
     */
    protected abstract Stream<Key> getFrustumTraversalOrder(Frustum3D frustum, Point3f cameraPosition);

    /**
     * The occupied nodes of {@link #getFrustumTraversalOrder} the frustum can reach. An index that has tested them while
     * ordering them overrides this, so that the cull neither looks each one up nor tests it again.
     */
    protected Stream<SpatialNodeImpl<ID>> getFrustumAdmittedNodes(Frustum3D frustum, Point3f cameraPosition) {
        return getFrustumTraversalOrder(frustum, cameraPosition).<SpatialNodeImpl<ID>>mapMulti((key, found) -> {
            var node = spatialIndex.get(key);
            if (node != null && !node.isEmpty() && culler.frustumAdmitsNode(key, node, frustum)) {
                found.accept(node);
            }
        });
    }

    /** The box k-NN may prune the node by, {@code null} for none: see {@code KnnGeometry#getKnnCellBounds}. */
    protected Spatial getKnnCellBounds(Key nodeIndex) {
        return getNodeBounds(nodeIndex);
    }

    /**
     * Get the spatial bounds of a node
     */
    protected abstract Spatial getNodeBounds(Key index);

    /**
     * Get nodes that should be traversed for plane intersection, ordered by distance from plane
     *
     * @param plane the plane to test
     * @return stream of node indices ordered by distance from plane
     */
    protected abstract Stream<Key> getPlaneTraversalOrder(Plane3D plane);

    /**
     * The distance at which the ray enters the node's cell grown by the point-hit radius
     * ({@link CullGeometry#rayEntry}). Every ray query asks this of the nodes it looks at.
     *
     * @param nodeIndex the node's spatial index
     * @param ray       the ray to test
     * @return the entry distance, or Float.MAX_VALUE if the ray does not come near the cell
     */
    protected abstract float getRayNodeIntersectionDistance(Key nodeIndex, Ray3D ray);

    /**
     * The occupied nodes that may hold an entity the ray hits, nearest first, each once, in one pass over the index. A
     * node is one of them when the ray comes near its cell ({@link #getRayNodeIntersectionDistance}) or, for an index
     * that has held a bounded entity, the union of the bounds of its entities: a box is not limited to the cell it is
     * filed in. An index that has never held one reads no node and computes no union.
     *
     * @param ray the ray to test
     * @return stream of node indices ordered by the distance before which the ray hits nothing in them
     */
    protected Stream<Key> getRayTraversalOrder(Ray3D ray) {
        var near = new ArrayList<RayReach<Key>>();
        if (entityManager.mayHaveBoundedEntities()) {
            for (var entry : spatialIndex.entrySet()) {
                addIfNear(near, entry.getKey(), rayReach(entry.getKey(), entry.getValue(), ray), ray);
            }
        } else {
            for (var key : spatialIndex.keySet()) {
                addIfNear(near, key, getRayNodeIntersectionDistance(key, ray), ray);
            }
        }
        return nearestFirst(near);
    }

    /** A node and the distance before which a ray hits none of its entities. */
    protected record RayReach<K>(K key, float distance) {
    }

    /** Add the node to those the ray comes near, when {@code distance} is within the ray's length. */
    protected static <K> void addIfNear(List<RayReach<K>> near, K key, float distance, Ray3D ray) {
        if (distance < Float.MAX_VALUE && distance <= ray.maxDistance()) {
            near.add(new RayReach<>(key, distance));
        }
    }

    /** The keys of the nodes, nearest first. */
    protected static <K> Stream<K> nearestFirst(List<RayReach<K>> near) {
        near.sort((a, b) -> Float.compare(a.distance(), b.distance()));
        return near.stream().map(RayReach::key);
    }

    /** The distance before which the ray hits no entity of the node, or Float.MAX_VALUE if it hits none. */
    protected float getRayReachDistance(Key nodeIndex, Ray3D ray) {
        var node = entityManager.mayHaveBoundedEntities() ? spatialIndex.get(nodeIndex) : null;
        return node == null ? getRayNodeIntersectionDistance(nodeIndex, ray) : rayReach(nodeIndex, node, ray);
    }

    /** The nearer of the ray's entry into the node's cell and into the union of the bounds of the node's entities. */
    private float rayReach(Key nodeIndex, SpatialNodeImpl<ID> node, Ray3D ray) {
        var cell = getRayNodeIntersectionDistance(nodeIndex, ray);
        var union = node.boundsUnion(entityManager::getEntityBounds);
        if (union == null) {
            return cell;
        }
        return Math.min(cell, CullGeometry.rayEntry(ray, union.getMinX(), union.getMinY(), union.getMinZ(),
                                                    union.getMaxX(), union.getMaxY(), union.getMaxZ()));
    }

    /**
     * Get root nodes for traversal: the nodes with no ancestor in the index (found by walking {@code parent()}), in
     * key order. Entities inserted at different levels, or in places far apart, give several roots at different
     * levels, and a node whose parent level holds no node is a root when no higher ancestor is present either. An
     * index without a node hierarchy ({@link #hasNodeHierarchy()} false) has every node as a root.
     *
     * <p><b>Effect on the default {@code rebalanceTree()}.</b> The default balancer rebalances from each root. For
     * Prism and SFCArrayIndex that changes nothing (both use a no-op balancer). Of the
     * indices that keep no hierarchy only PyramidIndex uses the default balancer. Before, its roots were the nodes at
     * the shallowest level present, and now every node is a root, so a rebalance visits every node once instead of
     * those few. The visit is a constant amount of work and changes nothing, because the default {@code splitNode}
     * and {@code findSiblings} do nothing: the cost is linear in the node count, the result is the same.
     */
    protected Set<Key> getRootNodes() {
        var roots = new LinkedHashSet<Key>();
        var hierarchy = hasNodeHierarchy();
        for (Key index : spatialIndex.keySet()) {
            if (!hierarchy || !hasPresentAncestor(index)) {
                roots.add(index);
            }
        }
        return roots;
    }

    private boolean hasPresentAncestor(Key key) {
        for (var p = key.parent(); p != null; p = p.parent()) {
            if (spatialIndex.containsKey(p)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Get the sorted spatial indices for SFC-ordered operations. This provides spatially-ordered access to improve
     * cache locality.
     *
     * @return NavigableSet containing spatial indices in SFC order
     */
    protected NavigableSet<Key> getSortedSpatialIndices() {
        return spatialIndex.navigableKeySet();
    }

    /**
     * Occupied spatial keys in the SFC subrange {@code [fromKey, toKey]} (Luciferase-3uwx). Backed by the
     * navigable {@code spatialIndex} {@link ConcurrentNavigableMap#subMap} view, this is {@code O(log n + k)}
     * for {@code k} keys in range — the pruning primitive for owner-range ghost descent. The returned set is a
     * snapshot copy, so iteration is safe against concurrent index mutation.
     */
    @Override
    public NavigableSet<Key> spatialKeysInRange(Key fromKey, boolean fromInclusive, Key toKey,
                                                boolean toInclusive) {
        return new TreeSet<>(spatialIndex.subMap(fromKey, fromInclusive, toKey, toInclusive).keySet());
    }

    /**
     * Get the spatial index storage map
     */
    protected Map<Key, SpatialNodeImpl<ID>> getSpatialIndex() {
        return spatialIndex;
    }

    /**
     * Get the range of spatial indices that could intersect with the given bounds This method should be overridden by
     * subclasses for specific optimizations
     *
     * @param bounds the volume bounds
     * @return navigable set of spatial indices
     */
    protected NavigableSet<Key> getSpatialIndexRange(VolumeBounds bounds) {
        // Default implementation: return all indices
        // Subclasses should override for better performance
        return new TreeSet<>(spatialIndex.keySet());
    }

    /**
     * 1     * 1 Get volume bounds helper
     */
    protected VolumeBounds getVolumeBounds(Spatial volume) {
        return VolumeBounds.from(volume);
    }

    /**
     * Refine the node at {@code key} by one level on demand (Luciferase-m27q, 2:1 balance B10c).
     *
     * <p>Locates the node and invokes the subclass {@link #handleNodeSubdivision} hook with geometric force under
     * the write lock, independent of the entity-count threshold and the deferred bulk-loading queue. Returns
     * whether the subdivision produced finer nodes (a no-op only when the key is absent or already at
     * {@link #maxDepth}). Unlike the load-balancing path, this FORCES a one-level refine even when every entity
     * maps to a single child octant — the 2:1 constraint is geometric, so the finer child cell must exist
     * (Luciferase-7gnh2). Ghost re-synchronization is the caller's responsibility (the 2:1-balance round triggers
     * it once per round after draining all local refinements).
     */
    @Override
    public boolean subdivide(Key key) {
        lock.writeLock().lock();
        try (var held = entityManager.holdListenerFailures()) {
            var node = spatialIndex.get(key);
            if (node == null) {
                log.debug("subdivide: no node at key {}", key);
                return false;
            }
            var level = key.getLevel();
            if (level >= maxDepth) {
                log.debug("subdivide: node at key {} already at max depth {}", key, maxDepth);
                return false;
            }
            var before = spatialIndex.size();
            // 2:1 balance (Luciferase-7gnh2) needs a GEOMETRIC one-level refine: it must create the finer child
            // cell even when every entity maps to a single child octant (where the load-balancing path declines,
            // since splitting wouldn't redistribute). Otherwise such a cell can never satisfy 2:1 against a finer
            // neighbour and the balance loop spins to maxRounds. Force geometric here; the auto-balance/insert
            // paths still call the unforced 3-arg hook.
            handleNodeSubdivision(key, level, node, true);
            var created = spatialIndex.size() - before;
            log.debug("subdivide: refined node at key {} (level {}); {} child node(s) created", key, level, created);
            return created > 0;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Take out of a split's distribution the entities held by the node because their bounds span its cell: moving one
     * to the child at its position would take it out of the other cells it covers. They still count when the split is
     * decided, since an entity for a second child is what makes a split worth making.
     */
    protected void keepSpanningEntities(Map<Key, List<ID>> childEntities, SpatialNodeImpl<ID> node) {
        childEntities.values().forEach(ids -> ids.removeIf(node::isSpanning));
        childEntities.values().removeIf(List::isEmpty);
    }

    /**
     * Move the spanning entities of a split node that were spanned at a deeper level into the children that hold them:
     * those their box meets, and the one that holds their position. A child that is split passes them on. One spanned at
     * the node's own level or above stays, and so does one whose box is over the cap at the children's level, or one
     * the children would take past the cells the spanning policy lets one entity span. Called for a node that has been
     * split, under the write lock.
     */
    protected void spanIntoChildren(Key key, byte level, SpatialNodeImpl<ID> node) {
        if (level >= maxDepth) {
            return;
        }
        var childLevel = (byte) (level + 1);
        for (var entityId : List.copyOf(node.getEntityIds())) {
            if (!node.isSpanning(entityId) || entityManager.getSpanLevel(entityId) <= level) {
                continue;
            }
            var bounds = entityManager.getEntityBounds(entityId);
            var position = entityManager.getEntityPosition(entityId);
            if (bounds == null || position == null) {
                continue;
            }
            if (exceedsSpanningCap(bounds, childLevel, cellsPerCube())) {
                // It stays in the cells it has; the queries that go by boxes look at it directly
                warnOverCap(entityId, bounds, childLevel);
                entityManager.markAwayFromNodes(entityId);
                continue;
            }
            var cells = new LinkedHashSet<Key>(childrenMeeting(key, level, bounds));
            var here = subdivisionChildOf(key, level, position);
            if (key.equals(here.parent())) {
                cells.add(here);
            }
            if (cells.isEmpty()
            || entityManager.getEntitySpanCount(entityId) - 1 + cells.size() > spanningPolicy.getMaxSpanNodes()) {
                // and one that would span more cells than the policy allows stays in the cell it has
                continue;
            }
            for (var cell : cells) {
                var child = spatialIndex.computeIfAbsent(cell, k -> nodePool.acquire());
                child.addSpanningEntity(entityId);
                entityManager.addEntityLocation(entityId, cell);
            }
            node.removeEntity(entityId);
            entityManager.removeEntityLocation(entityId, key);
            for (var cell : cells) {
                if (hasChildren(cell)) {
                    spanIntoChildren(cell, childLevel, spatialIndex.get(cell));
                }
            }
        }
    }

    /**
     * The children of the cell at {@code key} that {@code bounds} meets, as {@link #insertWithSpanning} would pick them.
     * None for an index with no node hierarchy.
     */
    protected Collection<Key> childrenMeeting(Key key, byte level, EntityBounds bounds) {
        return List.of();
    }

    /** The part of {@code bounds} within the box from {@code min} to {@code max}, or null where they do not meet. */
    protected static EntityBounds within(EntityBounds bounds, Point3f min, Point3f max) {
        var low = new Point3f(Math.max(bounds.getMinX(), min.x), Math.max(bounds.getMinY(), min.y),
                              Math.max(bounds.getMinZ(), min.z));
        var high = new Point3f(Math.min(bounds.getMaxX(), max.x), Math.min(bounds.getMaxY(), max.y),
                               Math.min(bounds.getMaxZ(), max.z));
        return low.x > high.x || low.y > high.y || low.z > high.z ? null : new EntityBounds(low, high);
    }

    /**
     * A forced refinement of a node that holds only spanning entities: nothing moves down, but the finer cell has to
     * exist, so each entity whose position is in a child of the node is also held there.
     */
    protected Map<Key, List<ID>> spanningCopies(Key key, byte level, SpatialNodeImpl<ID> node) {
        var copies = new HashMap<Key, List<ID>>();
        for (var entityId : node.getEntityIds()) {
            var position = entityManager.getEntityPosition(entityId);
            if (position == null) {
                continue;
            }
            var child = subdivisionChildOf(key, level, position);
            if (key.equals(child.parent())) {
                copies.computeIfAbsent(child, k -> new ArrayList<>()).add(entityId);
            }
        }
        return copies;
    }

    /**
     * Move entities of a node being split into its child at {@code childKey}. A child that is itself split passes them
     * further down.
     *
     * @return the child's node
     */
    protected SpatialNodeImpl<ID> fillChild(Key childKey, byte childLevel, List<ID> entityIds) {
        var child = spatialIndex.computeIfAbsent(childKey, k -> nodePool.acquire());
        for (var entityId : entityIds) {
            if (child.hasChildren() && childLevel < maxDepth) {
                entityLifecycle.insertAtKey(entityId, childKey, entityManager.getEntityPosition(entityId), childLevel);
            } else {
                child.addEntity(entityId);
                entityManager.addEntityLocation(entityId, childKey);
            }
        }
        return child;
    }

    /**
     * The entity count a node at {@code level} may hold before it splits. {@link #maxEntitiesPerNode}, unless the
     * configuration set with {@link #configureBulkOperations} asks for adaptive subdivision: then it is
     * {@link LevelSelector#getAdaptiveSubdivisionThreshold}, never below the maximum, for every split the index
     * decides, bulk or not. A balancer splits by its own strategy.
     */
    int splitThreshold(byte level) {
        if (!bulkConfig.isUseAdaptiveSubdivision()) {
            return maxEntitiesPerNode;
        }
        return Math.max(maxEntitiesPerNode,
                        LevelSelector.getAdaptiveSubdivisionThreshold(level, maxEntitiesPerNode));
    }

    /**
     * Split, in turn, each of the children a split filled beyond capacity: a node that had declined to split can hand a
     * child more than it may hold.
     */
    protected void splitOverfullChildren(Collection<Key> childKeys, byte childLevel) {
        if (childLevel >= maxDepth) {
            return;
        }
        for (var childKey : childKeys) {
            var child = spatialIndex.get(childKey);
            if (child != null && child.getEntityCount() > splitThreshold(childLevel) && !child.hasChildren()) {
                handleNodeSubdivision(childKey, childLevel, child);
            }
        }
    }

    /**
     * Hook for subclasses to handle node subdivision
     */
    protected void handleNodeSubdivision(Key spatialIndex, byte level, SpatialNodeImpl<ID> node) {
        // Default: no subdivision. Subclasses can override
    }

    /**
     * The child cell of the node {@code spatialIndex} at {@code level} that {@link #handleNodeSubdivision} assigns an
     * entity at {@code position} to. The default is the cell at the next level that holds the position; an index whose
     * subdivision assigns by another rule (Tetree's containment test) overrides it to use the same rule.
     */
    protected Key subdivisionChildOf(Key spatialIndex, byte level, Point3f position) {
        return calculateSpatialIndex(position, (byte) (level + 1));
    }

    /**
     * Subdivision hook with an explicit geometric-force flag (Luciferase-7gnh2). When {@code forceGeometric} is
     * true (the on-demand 2:1-balance {@link #subdivide(SpatialKey)} path), the node must be refined one level
     * even if every entity maps to a single child octant — so the finer child cell exists to satisfy the 2:1
     * constraint against a finer neighbour. When false (auto-balance / insert), subclasses keep their
     * load-balancing semantics (decline a split that wouldn't redistribute). The default delegates to the
     * unforced 3-arg hook; tree subclasses override to honour the flag.
     */
    protected void handleNodeSubdivision(Key spatialIndex, byte level, SpatialNodeImpl<ID> node,
                                         boolean forceGeometric) {
        handleNodeSubdivision(spatialIndex, level, node);
    }

    /**
     * Check if a node has children (i.e. is an internal, subdivided node). Public per the {@link SpatialIndex}
     * contract (Luciferase-hthxs); subclasses that track subdivision override it.
     */
    @Override
    public boolean hasChildren(Key spatialIndex) {
        return false; // Default: no children tracking
    }

    /**
     * Whether the box has more than {@link Constants#MAX_SPANNING_CELLS} cells of the domain at {@code level}, with
     * {@code cellsPerCube} cells to the cube. Computed from the box's corners: nothing is enumerated.
     */
    protected static boolean exceedsSpanningCap(EntityBounds bounds, byte level, int cellsPerCube) {
        var min = bounds.getMin();
        var max = bounds.getMax();
        var size = Constants.lengthAtLevel(level);
        double cells = cellsPerCube;
        cells *= Math.max(0, Constants.lastCell(max.x, size) - Constants.firstCell(min.x, size) + 1);
        cells *= Math.max(0, Constants.lastCell(max.y, size) - Constants.firstCell(min.y, size) + 1);
        cells *= Math.max(0, Constants.lastCell(max.z, size) - Constants.firstCell(min.z, size) + 1);
        return cells > Constants.MAX_SPANNING_CELLS;
    }

    /** The cells of this index in one cube of its grid. */
    protected int cellsPerCube() {
        return 1;
    }

    private void warnOverCap(ID entityId, EntityBounds bounds, byte level) {
        log.warn("Entity {} is not spanned: its box {} to {} has more than {} cells at level {}", entityId,
                 bounds.getMin(), bounds.getMax(), Constants.MAX_SPANNING_CELLS, level);
    }

    /**
     * File a box with more than {@link Constants#MAX_SPANNING_CELLS} cells in the node of the entity's position alone.
     * One already in a node is left there; the insert or update that asked then adds the cell of its position.
     */
    protected void insertUnspanned(ID entityId, EntityBounds bounds, byte level) {
        warnOverCap(entityId, bounds, level);
        var position = entityManager.getEntityPosition(entityId);
        if (position != null && entityManager.getEntityLocations(entityId).isEmpty()) {
            entityLifecycle.insertAtPosition(entityId, position, level);
        }
        // One node holds a box of any number of cells: the queries that go by boxes look at it directly
        markFoundByBounds(entityId, level);
    }

    /**
     * Have the box of the entity, filed at {@code level}, looked up by its bounds as well as in its cells: some part of
     * it has no cell.
     */
    protected void markFoundByBounds(ID entityId, byte level) {
        entityLifecycle.markFoundByBounds(entityId, level);
    }

    /**
     * Have the box of the entity, filed coarser than {@code level}, looked up by its bounds as well as in its cells.
     * The cells cover it, so queries and the occlusion cull reach it through them.
     */
    protected void markCoarsened(ID entityId, byte level) {
        entityLifecycle.markCoarsened(entityId, level);
    }

    /**
     * Whether {@link #calculateSpatialIndex} gave, for {@code position} and {@code level}, the key of a cell above the
     * level that a spanned box is not filed under; a lookup then looks at every spanned box by its bounds. Overridden
     * by {@code PyramidIndex}.
     */
    protected boolean stoppedShort(Key spatialIndex, Point3f position, byte level) {
        return false;
    }

    /**
     * Hook for subclasses to handle entity spanning. RDR-008 P6: the surrounding spanning-dispatch logic
     * (insertWithAdaptiveSpanning/AdvancedSpanning/BalancedSpanning/MemoryEfficientSpanning/PerformanceOptimizedSpanning)
     * moved into {@code EntityLifecycleManager}; this protected method is kept as the subclass extension point —
     * Octree, Tetree, PyramidIndex, SFCArrayIndex and Prism override it. The default implementation, which Prism calls
     * for a box wholly outside its world, falls back to a single-node insertion via the entity manager's current
     * position; the feature object reaches it through {@code EntityLifecycleGeometryImpl.insertWithSpanning} → virtual
     * dispatch.
     */
    protected void insertWithSpanning(ID entityId, EntityBounds bounds, byte level) {
        // Default: single node insertion. Subclasses can override for spanning
        var position = entityManager.getEntityPosition(entityId);
        if (position != null) {
            entityLifecycle.insertAtPosition(entityId, position, level);
        }
    }

    /**
     * The level at which to file a box in the cube cells it reaches: the level asked for, or the finest coarser one at
     * which those cells, at {@code perCube} index cells to a cube, number no more than the spanning policy lets one
     * entity span ({@link EntitySpanningPolicy#getMaxSpanNodes()}). Only the part of the box inside the coordinates the
     * index covers counts.
     */
    protected byte spanningLevel(EntityBounds bounds, byte level, int perCube) {
        var most = spanningPolicy.getMaxSpanNodes();
        while (level > 0) {
            var size = Constants.lengthAtLevel(level);
            var count = (double) perCube * cubesAlong(bounds.getMinX(), bounds.getMaxX(), size)
            * cubesAlong(bounds.getMinY(), bounds.getMaxY(), size) * cubesAlong(bounds.getMinZ(), bounds.getMaxZ(), size);
            if (count <= most) {
                break;
            }
            level--;
        }
        return level;
    }

    private static int cubesAlong(float min, float max, int size) {
        var first = Math.max(0, (int) Math.floor(min / size));
        var last = Math.min(Constants.MAX_COORD / size, (int) Math.floor(max / size));
        return Math.max(0, last - first + 1);
    }

    /**
     * The cells to file a spanning box in: the cells given, with each split one replaced by the cells below it that the
     * box meets, since a split node's part of space is asked of its children. A split cell whose children would take the
     * entity over the spanning policy's limit holds it itself. Nothing is split for a spanning entity.
     */
    protected Set<Key> belowSplits(Set<Key> cells, java.util.function.Function<Key, List<Key>> childrenMeeting) {
        var most = spanningPolicy.getMaxSpanNodes();
        var filed = new java.util.LinkedHashSet<>(cells);
        var toSee = new java.util.ArrayDeque<>(cells);
        while (!toSee.isEmpty()) {
            var key = toSee.poll();
            var node = spatialIndex.get(key);
            if (node == null || !node.hasChildren()) {
                continue;
            }
            var below = childrenMeeting.apply(key);
            if (below.isEmpty() || filed.size() - 1 + below.size() > most) {
                continue;
            }
            filed.remove(key);
            for (var child : below) {
                if (filed.add(child)) {
                    toSee.add(child);
                }
            }
        }
        return filed;
    }

    /**
     * Check if a node's bounds are contained within a volume
     */
    protected abstract boolean isNodeContainedInVolume(Key nodeIndex, Spatial volume);

    // ===== Tree Traversal Implementation =====

    /**
     * Hook for subclasses when a node is removed
     */
    protected void onNodeRemoved(Key spatialIndex) {
        // spatialIndex key is already removed from the ConcurrentSkipListMap above
    }

    /**
     * Process all entities in SFC order with the given consumer. This utility method provides a convenient way to
     * iterate over all entities in spatial order for improved cache performance.
     *
     * @param entityProcessor function to process each entity ID with its containing node index
     */
    protected void processEntitiesInSFCOrder(java.util.function.BiConsumer<Key, ID> entityProcessor) {
        // Snapshot (key,node) under the read lock (Luciferase-xiv5u) to avoid the keySet()+per-key get() TOCTOU: a
        // concurrent remove would otherwise null the node and silently skip work. Process the snapshot outside the
        // lock so user consumers don't run under it. SFC order is preserved (ConcurrentSkipListMap keySet is sorted).
        for (var entry : snapshotNonEmptyNodesInSFCOrder()) {
            for (ID entityId : entry.getValue().getEntityIds()) {
                entityProcessor.accept(entry.getKey(), entityId);
            }
        }
    }

    /**
     * Process all nodes in SFC order with the given consumer. This utility method provides a convenient way to iterate
     * over all nodes in spatial order for improved cache performance.
     *
     * @param nodeProcessor function to process each non-empty node
     */
    protected void processNodesInSFCOrder(java.util.function.BiConsumer<Key, SpatialNodeImpl<ID>> nodeProcessor) {
        // Consistent snapshot under the read lock (Luciferase-xiv5u) — see processEntitiesInSFCOrder.
        for (var entry : snapshotNonEmptyNodesInSFCOrder()) {
            nodeProcessor.accept(entry.getKey(), entry.getValue());
        }
    }

    /**
     * An SFC-ordered snapshot of the non-empty (key, node) <em>references</em>, taken under the read lock so the
     * key set is consistent against concurrent writers — fixing the keySet()+per-key get() TOCTOU (Luciferase-xiv5u).
     * Returned so callers can process without holding the lock during user-supplied consumers.
     *
     * <p>Scope of the guarantee: only the set of node references is frozen. Entity membership within each node is read
     * later via {@code getEntityIds()} (a CopyOnWriteArrayList view), so it reflects the node's state at iteration
     * time, not at snapshot time — a node emptied or removed by a concurrent writer after the snapshot simply yields
     * zero entities (silently skipped), never a null-node skip or a CME.</p>
     */
    private java.util.List<java.util.Map.Entry<Key, SpatialNodeImpl<ID>>> snapshotNonEmptyNodesInSFCOrder() {
        lock.readLock().lock();
        try {
            var out = new java.util.ArrayList<java.util.Map.Entry<Key, SpatialNodeImpl<ID>>>();
            for (var nodeIndex : spatialIndex.keySet()) {
                SpatialNodeImpl<ID> node = spatialIndex.get(nodeIndex);
                if (node != null && !node.isEmpty()) {
                    out.add(java.util.Map.entry(nodeIndex, node));
                }
            }
            return out;
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Check if k-NN search should continue based on current candidates
     *
     * @param nodeIndex  current node index
     * @param queryPoint the query point
     * @param candidates current candidate entities
     * @return true if search should continue
     */
    protected abstract boolean shouldContinueKNNSearch(Key nodeIndex, Point3f queryPoint,
                                                       PriorityQueue<EntityDistance<ID>> candidates);

    // shouldSpanEntity moved into EntityLifecycleManager (RDR-008 P6). No subclass overrode it.

    /**
     * Perform spatial range query with optimization.
     * <p>
     * With {@code includeIntersecting} the answer is a superset: it may hold nodes that do not meet the bounds at all,
     * since an index may cut the range no closer than whole cells around it. Collision queries rely on that. A caller
     * that needs the nodes of a volume tests them, as {@link #bounding} does through {@link #boundingCandidates}.
     *
     * @param bounds              the volume bounds to query
     * @param includeIntersecting whether to take the nodes that intersect the bounds, not only those inside them
     * @return stream of node entries that match the query
     */
    protected Stream<Map.Entry<Key, SpatialNodeImpl<ID>>> spatialRangeQuery(VolumeBounds bounds,
                                                                            boolean includeIntersecting) {
        // Get range of spatial indices that could contain or intersect the bounds
        var candidateIndices = getSpatialIndexRange(bounds);

        return candidateIndices.stream()
            .map(index -> {
                SpatialNodeImpl<ID> node = getSpatialIndex().get(index);
                return node != null ? Map.entry(index, node) : null;
            })
            .filter(entry -> entry != null && !entry.getValue().isEmpty())
            .filter(entry -> {
                // Final precise filtering
                if (includeIntersecting) {
                    return doesNodeIntersectVolume(entry.getKey(), createSpatialFromBounds(bounds));
                } else {
                    return isNodeContainedInVolume(entry.getKey(), createSpatialFromBounds(bounds));
                }
            });
    }

    /** The most cells of one level that {@link #cellsMeeting} looks up before it asks the range query instead. */
    private static final int MAX_CELLS_ENUMERATED = 512;

    /**
     * The keys of the present nodes that meet the box, at every level the index holds. The default asks the range
     * query; an index whose nodes are the cells of a cubic grid looks the cells up instead, see {@link #cellsMeeting}.
     */
    protected Collection<Key> nodesMeeting(VolumeBounds box) {
        return spatialRangeQuery(box, true).map(Map.Entry::getKey).toList();
    }

    /**
     * {@link #nodesMeeting} for an index whose node at a level is the cell of that level's cubic grid that holds its
     * position: each cell the box meets is looked up, at each level present, so the cost does not grow with the number
     * of nodes.
     */
    protected Collection<Key> cellsMeeting(VolumeBounds box) {
        var found = new ArrayList<Key>();
        if (spatialIndex.isEmpty()) {
            return found;
        }
        var lo = Constants.nearestInDomain(box.minX(), box.minY(), box.minZ());
        var hi = Constants.nearestInDomain(box.maxX(), box.maxY(), box.maxZ());
        var deepest = spatialIndex.lastKey().getLevel(); // keys order by level first
        for (var level = spatialIndex.firstKey().getLevel(); level <= deepest; level++) {
            var size = Constants.lengthAtLevel(level);
            int x0 = (int) (lo.x / size), x1 = (int) (hi.x / size);
            int y0 = (int) (lo.y / size), y1 = (int) (hi.y / size);
            int z0 = (int) (lo.z / size), z1 = (int) (hi.z / size);
            if ((double) (x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1) > MAX_CELLS_ENUMERATED) {
                return spatialRangeQuery(box, true).map(Map.Entry::getKey).toList();
            }
            for (var x = x0; x <= x1; x++) {
                for (var y = y0; y <= y1; y++) {
                    for (var z = z0; z <= z1; z++) {
                        var key = calculateSpatialIndex(new Point3f(x * size, y * size, z * size), level);
                        if (spatialIndex.containsKey(key)) {
                            found.add(key);
                        }
                    }
                }
            }
        }
        return found;
    }

    /**
     * The entities held above the cell {@code key} that belong in it: those whose position is in the cell, and the
     * spanning ones whose bounds meet it. A merge moves entities up a level, and an entity inserted at a coarser level
     * is held there, so a lookup of the cell has to look above it too.
     */
    List<ID> heldAbove(Key key) {
        var found = new ArrayList<ID>();
        if (!hasNodeHierarchy()) {
            return found;
        }
        for (var above = key.parent(); above != null; above = above.parent()) {
            var node = spatialIndex.get(above);
            if (node == null) {
                continue;
            }
            for (var entityId : node.getEntityIds()) {
                var position = entityManager.getEntityPosition(entityId);
                var bounds = node.isSpanning(entityId) ? entityManager.getEntityBounds(entityId) : null;
                if (position != null && calculateSpatialIndex(position, key.getLevel()).equals(key)
                || bounds != null && doesNodeIntersectVolume(key, createSpatialFromBounds(new VolumeBounds(
                bounds.getMinX(), bounds.getMinY(), bounds.getMinZ(), bounds.getMaxX(), bounds.getMaxY(),
                bounds.getMaxZ())))) {
                    found.add(entityId);
                }
            }
        }
        return found;
    }

    /**
     * The nodes {@link #bounding} tests against its volume, given the volume's bounding box. The default is the range
     * query's answer, which may hold nodes well away from the box.
     */
    protected Stream<Map.Entry<Key, SpatialNodeImpl<ID>>> boundingCandidates(VolumeBounds box) {
        return spatialRangeQuery(box, true);
    }

    /** Whether {@link #bounding} reports the node, one of its candidates, for the volume, given the volume's box. */
    protected boolean isInBounding(Key key, SpatialNodeImpl<ID> node, Spatial volume, VolumeBounds box) {
        return doesNodeIntersectVolume(key, volume);
    }

    /** Whether an entity of the node reaches into the closed box: its bounds, or with none its position. */
    protected boolean holdsAnyIn(SpatialNodeImpl<ID> node, VolumeBounds box) {
        for (var id : node.getEntityIds()) {
            if (reachesInto(id, box)) {
                return true;
            }
        }
        return false;
    }

    /** Whether the entity reaches into the closed box: its bounds, or with none its position. */
    protected boolean reachesInto(ID id, VolumeBounds box) {
        var bounds = entityManager.getEntityBounds(id);
        if (bounds != null) {
            return bounds.getMinX() <= box.maxX() && bounds.getMaxX() >= box.minX() && bounds.getMinY() <= box.maxY()
            && bounds.getMaxY() >= box.minY() && bounds.getMinZ() <= box.maxZ() && bounds.getMaxZ() >= box.minZ();
        }
        var p = entityManager.getEntityPosition(id);
        return p != null && p.x >= box.minX() && p.x <= box.maxX() && p.y >= box.minY() && p.y <= box.maxY()
        && p.z >= box.minZ() && p.z <= box.maxZ();
    }

    /** Whether the whole of the entity is in the volume: its bounds, or with none its position. */
    private boolean isEntityInside(ID id, Spatial volume) {
        var bounds = entityManager.getEntityBounds(id);
        if (bounds != null) {
            return Spatial.containsBox(volume, bounds);
        }
        var p = entityManager.getEntityPosition(id);
        return p != null && Spatial.containsPoint(volume, p.x, p.y, p.z);
    }

    /**
     * Call {@code found} with every node that lists an entity whose bounds {@code meets} accepts, wherever its cell is:
     * a box may reach out of the cells it is filed in. A node is read only when {@code meets} accepts the union of its
     * entities' bounds, so {@code meets} must accept a box that holds an accepted box. An index that has never held a
     * bounded entity reads no node.
     */
    protected void forEachNodeReaching(Predicate<EntityBounds> meets, BiConsumer<Key, SpatialNodeImpl<ID>> found) {
        if (!entityManager.mayHaveBoundedEntities()) {
            return;
        }
        for (var entry : spatialIndex.entrySet()) {
            var node = entry.getValue();
            var union = node.boundsUnion(entityManager::getEntityBounds);
            if (union == null || !meets.test(union)) {
                continue;
            }
            for (var id : node.getEntityIds()) {
                var bounds = entityManager.getEntityBounds(id);
                if (bounds != null && meets.test(bounds)) {
                    found.accept(entry.getKey(), node);
                    break;
                }
            }
        }
    }

    /** Whether the cell meets or touches the box. */
    protected static boolean isCubeMeeting(Spatial.Cube cube, VolumeBounds box) {
        return cube.originX() <= box.maxX() && cube.originX() + cube.extent() >= box.minX()
        && cube.originY() <= box.maxY() && cube.originY() + cube.extent() >= box.minY()
        && cube.originZ() <= box.maxZ() && cube.originZ() + cube.extent() >= box.minZ();
    }

    /**
     * Validate spatial constraints (e.g., positive coordinates for Tetree). Default implementation does no validation.
     */
    protected void validateSpatialConstraints(Point3f position) {
        // Default: no spatial constraints
    }

    /**
     * The point with a cell nearest to the one given, and the very object given when that has a cell itself. An index
     * over a bounded domain overrides this; the default says that every point has a cell.
     */
    protected Point3f nearestPositionWithCell(Point3f position) {
        return position;
    }

    /**
     * Refuse a position an entity cannot be stored at. Every insert and update asks this before it writes anything, so
     * that a refused one leaves the index as it was. Queries do not ask it: they may start outside the domain.
     */
    protected void validateEntityPosition(Point3f position) {
        validateSpatialConstraints(position);
        if (nearestPositionWithCell(position) != position) {
            throw new IllegalArgumentException("Position " + position + " is outside the domain of this index");
        }
    }

    /**
     * Validate spatial constraints for volumes. Default implementation does no validation.
     */
    protected void validateSpatialConstraints(Spatial volume) {
        // Default: no spatial constraints
    }

    ID generateId() {
        return entityManager.generateEntityId();
    }

    /**
     * The manager of this index's entities, for sub-packages (e.g. {@code octree.OctreeBalancer}) and tests.
     * <p>
     * A write through it does not move the entity between nodes. After a direct {@code updateEntityPosition} the queries
     * that read positions give answers for the new one, testing each such entity on its own: k-NN, the entity range
     * queries, ray, frustum, plane and collision queries. The queries that answer from node membership still see the
     * old place: {@code lookup}, the node queries ({@code bounding}, {@code boundedBy}), neighbor searches, visitors and
     * the Prism region and layer searches.
     * <p>
     * An entity so moved stays marked until the index files it again ({@code updateEntity} or an insert under its id)
     * or it is removed; writing it where it was does not unmark it. Every marked id is paid for on each query: k-NN
     * measures its distance (once per computed answer), the range, ray, frustum and plane queries each test it,
     * {@code findCollisions} of one entity checks it against it, and {@code findCollisionsInRegion} tests whether it is
     * in the region and pairs those that are; {@code findAllCollisions} goes by positions alone, so a moved entity costs
     * it nothing extra. Move through the index. Writes to an {@code Entity} object are not seen by the queries that go
     * by cells, and a direct
     * {@code removeEntity} leaves the id in its nodes.
     */
    public EntityManager<Key, ID, Content> getEntityManager() {
        return entityManager;
    }

    public byte getMaxDepth() {
        return maxDepth;
    }

    // ===== Common Region Query Implementation =====

    public int getMaxEntitiesPerNode() {
        return maxEntitiesPerNode;
    }

    /** @return how this index places an entity whose bounds cover more than one node */
    public EntitySpanningPolicy getSpanningPolicy() {
        return spanningPolicy;
    }

    // ===== Bulk Operations Implementation =====
    // ===== Parallel Operations API =====
    // RDR-008 P6: determineBatchInsertionLevel + determineMortonSortStrategy moved into EntityLifecycleManager.

    // ===== Memory Pre-allocation Methods =====

    /**
     * Internal method to get entity bounds with caching
     */
    private EntityBounds getCachedEntityBounds(ID entityId) {
        var bounds = entityCache.getBounds(entityId);
        if (bounds == null) {
            var readAt = entityManager.modificationCount();
            bounds = entityManager.getEntityBounds(entityId);
            if (bounds != null) {
                var position = entityManager.getEntityPosition(entityId);
                entityCache.putUnlessChanged(entityId, position, bounds, entityManager::modificationCount, readAt);
            }
        }
        return bounds;
    }

    /**
     * The entity's position, cached. Every query reads it for each entity it tries, so a subclass that counts the calls
     * sees how many entities a query tries.
     */
    protected Point3f getCachedEntityPosition(ID entityId) {
        var position = entityCache.getPosition(entityId);
        if (position == null) {
            var readAt = entityManager.modificationCount();
            position = entityManager.getEntityPosition(entityId);
            if (position != null) {
                var bounds = entityManager.getEntityBounds(entityId);
                entityCache.putUnlessChanged(entityId, position, bounds, entityManager::modificationCount, readAt);
            }
        }
        return position;
    }

    // RDR-008 P6: insertDirectEntities, insertGroupedEntities, logBatchPerformance, performStackBasedBulkInsert,
    // preprocessBatchEntities all moved into EntityLifecycleManager. K-NN search helpers continue below.

    /**
     * Process nodes in breadth-first order
     */
    private static boolean isBreadthFirst(TraversalStrategy strategy) {
        return strategy == TraversalStrategy.BREADTH_FIRST || strategy == TraversalStrategy.LEVEL_ORDER;
    }

    private void processBreadthFirstQueue(TreeVisitor<Key, ID, Content> visitor, TraversalStrategy strategy,
                                          TraversalContext<Key, ID> context) {
        // A drain already running pops the nodes a nested visit queues, in queue order. Starting another one
        // from inside it would visit the queue depth-first and nest one call per node.
        if (context.isDraining()) {
            return;
        }
        context.setDraining(true);
        try {
            Key nodeIndex;
            while ((nodeIndex = context.popNode()) != null) {
                var level = context.getNodeLevel(nodeIndex);
                traverseNode(nodeIndex, visitor, strategy, context, context.getNodeParent(nodeIndex), level,
                             context.getNodeStartLevel(nodeIndex));
            }
        } finally {
            context.setDraining(false);
        }
    }

    // RDR-008 P6: shouldUseStackBasedBuilder moved into EntityLifecycleManager.

    /**
     * Show one entity of a node's list to the visitor. An ID whose entity is gone (removed since the list was read, or
     * directly from the entity manager, which leaves the ID in its nodes) is not shown.
     */
    private void visitEntity(TreeVisitor<Key, ID, Content> visitor, ID entityId, Key nodeIndex, int level,
                             TraversalContext<Key, ID> context) {
        var entity = entityManager.getEntity(entityId);
        if (entity == null) {
            return;
        }
        visitor.visitEntity(entityId, entity.getContent(), nodeIndex, level);
        context.incrementEntitiesVisited();
    }

    /**
     * Traverse a single node and its children recursively.
     *
     * @param level      the level reported to the visitor for this node
     * @param startLevel the level reported for the node the traversal started from; {@code level - startLevel} is the
     *                   depth below the start, which is what {@link TreeVisitor#getMaxDepth()} limits
     */
    private void traverseNode(Key nodeIndex, TreeVisitor<Key, ID, Content> visitor, TraversalStrategy strategy,
                              TraversalContext<Key, ID> context, Key parentIndex, int level, int startLevel) {

        if (context.isVisited(nodeIndex)) {
            return;
        }

        // Check max depth
        if (visitor.getMaxDepth() >= 0 && level - startLevel > visitor.getMaxDepth()) {
            return;
        }

        // Get node. An empty node with NO children is a dead leaf -> skip. But an empty INTERNAL node (its
        // entities were redistributed to children on subdivision — including the forced single-child 2:1 case,
        // Luciferase-7gnh2) must still be descended into, or its children and their entities are silently dropped
        // from visitor-based traversal.
        SpatialNodeImpl<ID> node = spatialIndex.get(nodeIndex);
        if (node == null || (node.isEmpty() && !hasChildren(nodeIndex) && getChildNodes(nodeIndex).isEmpty())) {
            return;
        }

        // Create SpatialNode wrapper
        var spatialNode = new SpatialIndex.SpatialNode<>(nodeIndex, new HashSet<>(node.getEntityIds()));

        // Mark as visited
        context.markVisited(nodeIndex);

        // Post-order: descend first, then visit this node (Luciferase-o9kvx)
        if (strategy == TraversalStrategy.POST_ORDER) {
            var childCount = 0;
            for (Key childIndex : getChildNodes(nodeIndex)) {
                traverseNode(childIndex, visitor, strategy, context, nodeIndex, level + 1, startLevel);
                childCount++;
            }
            // The children are already visited, so visitNode's result cannot prune them; it only gates this
            // node's entity visits and leaveNode.
            if (visitor.visitNode(spatialNode, level, parentIndex)) {
                if (visitor.shouldVisitEntities()) {
                    for (ID entityId : node.getEntityIds()) {
                        visitEntity(visitor, entityId, nodeIndex, level, context);
                    }
                }
                visitor.leaveNode(spatialNode, level, childCount);
            }
            return;
        }

        // Pre-order visit
        var shouldContinue = visitor.visitNode(spatialNode, level, parentIndex);

        // Visit entities if requested
        if (shouldContinue && visitor.shouldVisitEntities()) {
            for (ID entityId : node.getEntityIds()) {
                visitEntity(visitor, entityId, nodeIndex, level, context);
            }
        }

        // Visit children if requested
        if (shouldContinue) {
            var children = getChildNodes(nodeIndex);
            var childCount = 0;

            for (Key childIndex : children) {
                // Apply traversal strategy
                switch (strategy) {
                    case DEPTH_FIRST, PRE_ORDER -> {
                        traverseNode(childIndex, visitor, strategy, context, nodeIndex, level + 1, startLevel);
                        childCount++;
                    }
                    case BREADTH_FIRST, LEVEL_ORDER -> {
                        context.pushNode(childIndex, level + 1, nodeIndex, startLevel);
                        childCount++;
                    }
                    case IN_ORDER -> {
                        // For spatial trees, treat as pre-order
                        traverseNode(childIndex, visitor, strategy, context, nodeIndex, level + 1, startLevel);
                        childCount++;
                    }
                }
            }

            // Leave the node. Under the breadth-first strategies its children are queued, not yet visited.
            visitor.leaveNode(spatialNode, level, childCount);

            // Process breadth-first queue (a no-op when this call is itself inside the drain)
            if (isBreadthFirst(strategy)) {
                processBreadthFirstQueue(visitor, strategy, context);
            }
        }
    }

    // RDR-008 P6: validateBatchInputs moved into EntityLifecycleManager.

    /**
     * Memory usage statistics
     */
    public record MemoryStats(int nodeCount, long entityCount, float avgEntitiesPerNode, long estimatedMemoryBytes) {
        public double estimatedMemoryMB() {
            return estimatedMemoryBytes / (1024.0 * 1024.0);
        }

        public double memoryPerEntity() {
            return entityCount > 0 ? (double) estimatedMemoryBytes / entityCount : 0;
        }
    }

    /**
     * Default tree balancer implementation.
     */
    protected class DefaultTreeBalancer implements TreeBalancer<Key, ID> {

        @Override
        public BalancingAction checkNodeBalance(Key nodeIndex) {
            SpatialNodeImpl<ID> node = spatialIndex.get(nodeIndex);
            if (node == null) {
                return BalancingAction.NONE;
            }

            byte level = nodeIndex.getLevel();
            int entityCount = node.getEntityCount();

            // Check split condition
            if (balancingStrategy.shouldSplit(entityCount, level, maxEntitiesPerNode)) {
                return BalancingAction.SPLIT;
            }

            // Check merge condition
            var siblingCounts = getSiblingEntityCounts(nodeIndex);
            if (balancingStrategy.shouldMerge(entityCount, level, siblingCounts)) {
                return BalancingAction.MERGE;
            }

            return BalancingAction.NONE;
        }

        @Override
        public TreeBalancingStrategy.TreeBalancingStats getBalancingStats() {
            return AbstractSpatialIndex.this.getBalancingStats();
        }

        @Override
        public boolean isAutoBalancingEnabled() {
            return AbstractSpatialIndex.this.isAutoBalancingEnabled();
        }

        @Override
        public boolean mergeNodes(Set<Key> nodeIndices, Key parentIndex) {
            // Default implementation does not support merging
            // Subclasses should override for actual merging logic
            return false;
        }

        @Override
        public int rebalanceSubtree(Key rootNodeIndex) {
            return rebalanceSubtreeImpl(rootNodeIndex, new HashSet<>());
        }

        @Override
        public RebalancingResult rebalanceTree() {
            var startTime = clock.nanoTime();
            var nodesCreated = 0;
            var nodesRemoved = 0;
            var nodesMerged = 0;
            var nodesSplit = 0;
            var entitiesRelocated = 0;

            try {
                // Get root nodes and rebalance each subtree
                var roots = getRootNodes();
                for (var root : roots) {
                    var modifications = rebalanceSubtree(root);
                    // Track modifications (simplified)
                    nodesSplit += modifications;
                }

                long timeTaken = clock.nanoTime() - startTime;
                return new RebalancingResult(nodesCreated, nodesRemoved, nodesMerged, nodesSplit, entitiesRelocated,
                                             timeTaken, true);
            } catch (Exception e) {
                long timeTaken = clock.nanoTime() - startTime;
                return new RebalancingResult(0, 0, 0, 0, 0, timeTaken, false);
            }
        }

        @Override
        public void setAutoBalancingEnabled(boolean enabled) {
            AbstractSpatialIndex.this.setAutoBalancingEnabled(enabled);
        }

        @Override
        public void setBalancingStrategy(TreeBalancingStrategy<ID> strategy) {
            AbstractSpatialIndex.this.setBalancingStrategy(strategy);
        }

        @Override
        public List<Key> splitNode(Key nodeIndex, byte nodeLevel) {
            // Default implementation does not support splitting
            // Subclasses should override for actual splitting logic
            return Collections.emptyList();
        }

        /**
         * Find sibling nodes for the given node.
         */
        protected Set<Key> findSiblings(Key nodeIndex) {
            // Default implementation: no siblings
            // Subclasses should override based on their structure
            return Collections.emptySet();
        }

        /**
         * Get entity counts of sibling nodes.
         */
        protected int[] getSiblingEntityCounts(Key nodeIndex) {
            var siblings = findSiblings(nodeIndex);
            var counts = new int[siblings.size()];
            var i = 0;
            for (var sibling : siblings) {
                SpatialNodeImpl<ID> node = spatialIndex.get(sibling);
                counts[i++] = node != null ? node.getEntityCount() : 0;
            }
            return counts;
        }

        private int rebalanceSubtreeImpl(Key rootNodeIndex, Set<Key> visited) {
            // Prevent infinite recursion
            if (!visited.add(rootNodeIndex)) {
                return 0; // Already processed this node
            }

            int modifications = 0;

            SpatialNodeImpl<ID> node = spatialIndex.get(rootNodeIndex);
            if (node == null) {
                return 0;
            }

            byte level = rootNodeIndex.getLevel();
            int entityCount = node.getEntityCount();

            // Check if node needs balancing
            var action = checkNodeBalance(rootNodeIndex);

            switch (action) {
                case SPLIT -> {
                    if (level < maxDepth) {
                        var children = splitNode(rootNodeIndex, level);
                        modifications += children.size();
                    }
                }
                case MERGE -> {
                    // Find siblings for merging
                    var siblings = findSiblings(rootNodeIndex);
                    if (!siblings.isEmpty()) {
                        var parent = rootNodeIndex.parent();
                        if (mergeNodes(siblings, parent)) {
                            modifications++;
                        }
                    }
                }
                case REDISTRIBUTE -> {
                    // Redistribution not implemented in default balancer
                }
                case NONE -> {
                    // No action needed
                }
            }

            // Recursively balance children
            var children = getChildNodes(rootNodeIndex);
            for (var child : children) {
                modifications += rebalanceSubtreeImpl(child, visited);
            }

            return modifications;
        }
    }
    
    // ========================================
    // Ghost Layer Configuration and Operations
    // ========================================
    // RDR-008 P2: the ghost cluster lives in GhostCoordinator; the methods below are thin delegators that
    // preserve the long-standing public API and the protected setNeighborDetector seam subclasses call.

    /** Sets the ghost type. */
    public void setGhostType(GhostType type) {
        ghost.setGhostType(type);
    }

    /** Gets the current ghost type. */
    public GhostType getGhostType() {
        return ghost.getGhostType();
    }

    /** Gets the ghost layer for this spatial index. */
    public GhostLayer<Key, ID, Content> getGhostLayer() {
        return ghost.getGhostLayer();
    }

    /** Gets the neighbor detector for this spatial index. */
    public NeighborDetector<Key> getNeighborDetector() {
        return ghost.getNeighborDetector();
    }

    /**
     * Per-shape partition weight {@code N_shape(level)} (RDR-010 pi1.6, Knapp Eq 5.1). Default is the
     * 1:8-refinement count {@code 8^level} shared by the hexahedral ({@link com.hellblazer.luciferase.lucien.octree.Octree})
     * and tetrahedral ({@link com.hellblazer.luciferase.lucien.tetree.Tetree}) shapes. {@link com.hellblazer.luciferase.lucien.pyramid.PyramidIndex}
     * overrides this with {@code 2·8^level − 6^level}.
     *
     * @see com.hellblazer.luciferase.lucien.balancing.ShapeWeightProvider
     */
    @Override
    public long elementCount(int level) {
        return com.hellblazer.luciferase.lucien.balancing.ShapeWeightProvider.eightToThe(level);
    }

    /** Subclasses call this during initialization to supply their tree-specific neighbor detector. */
    protected void setNeighborDetector(NeighborDetector<Key> detector) {
        ghost.setNeighborDetector(detector);
    }

    /**
     * Sets the ghost creation algorithm for this spatial index.
     *
     * @param algorithm the ghost creation algorithm to use
     */
    public void setGhostCreationAlgorithm(GhostAlgorithm algorithm) {
        ghost.setGhostCreationAlgorithm(algorithm);
    }
    
    /**
     * Gets the current ghost creation algorithm.
     * 
     * @return the current ghost creation algorithm
     */
    public GhostAlgorithm getGhostCreationAlgorithm() {
        return ghost.getGhostCreationAlgorithm();
    }
    
    /**
     * Creates or updates the ghost layer based on the current ghost type.
     * This method analyzes the local elements and creates ghost elements
     * for neighboring elements owned by other processes.
     */
    public void createGhostLayer() {
        ghost.createGhostLayer();
    }
    
    /**
     * Updates the existing ghost layer, typically called after
     * modifications to the spatial index.
     */
    public void updateGhostLayer() {
        ghost.updateGhostLayer();
    }

    /**
     * Gets all spatial keys currently in the spatial index.
     * Used by ghost layer management to iterate through elements.
     * 
     * @return set of all spatial keys
     */
    public Set<Key> getSpatialKeys() {
        lock.readLock().lock();
        try {
            return new HashSet<>(spatialIndex.keySet());
        } finally {
            lock.readLock().unlock();
        }
    }
    
    /**
     * Checks if a spatial key exists in the index.
     * Used by ghost layer management to test element existence.
     * 
     * @param key the spatial key to check
     * @return true if the key exists in the spatial index
     */
    public boolean containsSpatialKey(Key key) {
        return spatialIndex.containsKey(key);
    }

    /**
     * Finds entities at the given spatial key, including ghost elements.
     * 
     * @param key the spatial key to search
     * @return list of entity IDs including both local and ghost entities
     */
    public List<ID> findEntitiesIncludingGhosts(Key key) {
        return ghost.findEntitiesIncludingGhosts(key);
    }
    
    /**
     * Finds neighbors within the specified distance, including ghost elements.
     * 
     * @param position the center position
     * @param radius the search radius
     * @return list of neighbor results including both local and ghost neighbors
     */
    public List<NeighborResult<ID, Content>> findNeighborsIncludingGhosts(Point3f position, float radius) {
        return ghost.findNeighborsIncludingGhosts(position, radius);
    }
    
    // ========================================
    // Ghost Update Hooks
    // ========================================
    
    /**
     * Called after bulk insertions to trigger ghost updates if enabled. A parallel insert's regions call it holding
     * the index's write lock, so that a failed update rolls its region back unseen: an override must not wait for
     * another thread that takes that lock.
     */
    protected void triggerGhostUpdateAfterBulkInsert() {
        ghost.triggerGhostUpdateAfterBulkInsert();
    }
    
    /**
     * Called after tree adaptation to trigger ghost updates if enabled.
     */
    protected void triggerGhostUpdateAfterAdaptation() {
        ghost.triggerGhostUpdateAfterAdaptation();
    }
    
    // ========================================
    // Distributed Ghost Management
    // ========================================
    
    /**
     * Sets up distributed ghost management with the provided ghost channel.
     *
     * <p>{@code contentSerializer} and {@code entityIdClass} are not read by the current
     * implementation; they are retained for API stability and prospective deserialization
     * wiring when the gRPC clients move to a distributed module (RDR-007 Phase 1).
     *
     * @param ghostChannel the pre-built ghost channel for batched cross-process transmission
     * @param contentSerializer the content serializer (currently unused; see note above)
     * @param entityIdClass the entity ID class for deserialization (currently unused; see note above)
     * @param currentRank the rank of this process
     * @param treeId the tree identifier
     */
    public void setupDistributedGhosts(GhostChannel<Key, ID, Content> ghostChannel,
                                       ContentSerializer<Content> contentSerializer, Class<ID> entityIdClass,
                                       int currentRank, long treeId) {
        ghost.setupDistributedGhosts(ghostChannel, contentSerializer, entityIdClass, currentRank, treeId);
    }

    /**
     * Initialize the distributed ghost layer.
     * This should be called after all processes are ready.
     *
     * @param serviceDiscovery the service discovery to find other processes
     */
    public void initializeDistributedGhosts(ServiceDiscovery serviceDiscovery) {
        ghost.initializeDistributedGhosts(serviceDiscovery);
    }
    
    /**
     * Create or update the distributed ghost layer.
     * This coordinates with other processes to exchange ghost elements.
     */
    public void createDistributedGhostLayer() {
        ghost.createDistributedGhostLayer();
    }
    
    /**
     * Add a known process for distributed ghost communication.
     * 
     * @param rank the process rank to add
     */
    public void addDistributedProcess(int rank) {
        ghost.addDistributedProcess(rank);
    }
    
    /**
     * Remove a process from distributed ghost communication.
     * 
     * @param rank the process rank to remove
     */
    public void removeDistributedProcess(int rank) {
        ghost.removeDistributedProcess(rank);
    }
    
    /**
     * Set element ownership information for distributed ghost detection.
     * 
     * @param key the spatial key
     * @param ownerRank the rank of the process that owns this element
     */
    public void setElementOwner(Key key, int ownerRank) {
        ghost.setElementOwner(key, ownerRank);
    }
    
    /**
     * Synchronize ghost elements with all known processes.
     */
    public void synchronizeDistributedGhosts() {
        ghost.synchronizeDistributedGhosts();
    }

    /**
     * Publish this rank's boundary for the other ranks to fetch, without fetching theirs: what a deployment does on
     * every rank before the first synchronization. Does nothing unless distributed ghosts are set up over a channel
     * that publishes; see {@link com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager#publish}.
     */
    public void publishDistributedGhosts() {
        ghost.publishDistributedGhosts();
    }
    
    /**
     * Enable or disable automatic distributed ghost synchronization, enabled unless set. The setting is kept: one made
     * before {@link #setupDistributedGhosts} applies to what that call sets up, and a later setup keeps it.
     * 
     * @param enabled true to enable auto-sync, false to disable
     */
    public void setDistributedGhostAutoSync(boolean enabled) {
        ghost.setDistributedGhostAutoSync(enabled);
    }
    
    /**
     * Set how long a distributed ghost synchronization waits for the other ranks, 30 seconds unless set. A batch whose
     * ghost update synchronizes and is not complete in that time fails. The value is kept: one set before
     * {@link #setupDistributedGhosts} applies to what that call sets up, and a later setup keeps it.
     *
     * @param timeout the wait, positive
     * @throws NullPointerException     if {@code timeout} is null, whether or not distributed ghosts are set up
     * @throws IllegalArgumentException if {@code timeout} is zero or negative, likewise
     */
    public void setDistributedGhostSyncTimeout(Duration timeout) {
        ghost.setDistributedGhostSyncTimeout(timeout);
    }
    
    /**
     * Get distributed ghost statistics.
     * 
     * @return map of statistics, or empty map if distributed ghosts not enabled
     */
    public Map<String, Object> getDistributedGhostStatistics() {
        return ghost.getDistributedGhostStatistics();
    }
    
    /**
     * Check if distributed ghost management is enabled.
     * 
     * @return true if distributed ghosts are enabled
     */
    public boolean isDistributedGhostsEnabled() {
        return ghost.isDistributedGhostsEnabled();
    }
    
    /**
     * Shutdown distributed ghost management.
     */
    public void shutdownDistributedGhosts() {
        ghost.shutdownDistributedGhosts();
    }
    
    
    /**
     * Compute the bounds for a spatial node.
     * This method should be overridden by subclasses to provide
     * implementation-specific bounds calculation.
     * 
     * @param key the spatial key of the node
     * @return the entity bounds for the node, or null if not computable
     */
    public EntityBounds computeNodeBounds(Key key) {
        // Default implementation returns null
        // Subclasses (Octree, Tetree) should override this
        return null;
    }

    /**
     * Content-authoritative occupied-cell AABB (Luciferase-36lp): the union of {@link #getNodeBounds(Key)} over
     * every occupied key. Independent of any forest-maintained tree bounds, so it is correct regardless of how
     * entities were inserted. Returns {@code null} for an empty index or when no node bounds are resolvable
     * (callers must treat {@code null} as "do not route / do not skip").
     */
    @Override
    public VolumeBounds getOccupiedBounds() {
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        boolean any = false;
        for (var key : spatialIndex.keySet()) {
            var spatial = getNodeBounds(key);
            if (spatial == null) {
                continue;
            }
            var vb = VolumeBounds.from(spatial);
            if (vb == null) {
                continue;
            }
            any = true;
            minX = Math.min(minX, vb.minX());
            minY = Math.min(minY, vb.minY());
            minZ = Math.min(minZ, vb.minZ());
            maxX = Math.max(maxX, vb.maxX());
            maxY = Math.max(maxY, vb.maxY());
            maxZ = Math.max(maxZ, vb.maxZ());
        }
        return any ? new VolumeBounds(minX, minY, minZ, maxX, maxY, maxZ) : null;
    }
    
    /**
     * Enable Dynamic Scene Occlusion Culling (DSOC) for this spatial index.
     * <p>
     * The Z-buffer, once the scene has occluders, is bufferWidth x bufferHeight (each side limited to 128..2048).
     * With DSOC enabled a move of an entity that is hidden behind a valid temporal bounding volume can be deferred;
     * see {@link #updateEntity} for what queries see meanwhile and when the move is applied. Calling this again
     * applies the moves the previous controller deferred and replaces it, all under the index's write lock, so a
     * concurrent update defers into the old controller (and has it applied) or into the new one. A thread that holds
     * the index's read lock cannot take the write lock: the call throws {@link IllegalStateException}.
     * {@link #updateCamera} takes row-major matrices.
     *
     * @param config DSOC configuration
     * @param bufferWidth Z-buffer width
     * @param bufferHeight Z-buffer height
     */
    public void enableDSOC(DSOCConfiguration config, int bufferWidth, int bufferHeight) {
        // The swap is atomic with respect to updates: an update runs under the write lock and reads the controller
        // there, so it sees either the previous controller, whose pending moves are applied before it goes, or the new
        // one, never a controller that is about to be dropped.
        if (lock instanceof ReentrantReadWriteLock rw && rw.getReadHoldCount() > 0) {
            throw new IllegalStateException(
            "enableDSOC needs the index's write lock and the calling thread holds its read lock");
        }
        lock.writeLock().lock();
        try {
            var previous = this.dsoc;
            if (previous != null) {
                previous.applyAllDeferred();
            }
            // RDR-008 P1: the DSOC cluster is encapsulated in DsocController.
            synchronized (clockMonitor) {
                var created = new DsocController<>(core, new FrustumGeometryImpl(), culler, config, bufferWidth,
                                                   bufferHeight, this.clock);
                created.setMoveApplier(
                (id, position, level) -> entityLifecycle.applyDeferredUpdate(id, position, level));
                this.dsoc = created;
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Enable DSOC with default buffer size
     */
    public void enableDSOC(DSOCConfiguration config) {
        enableDSOC(config, 1024, 1024);
    }
    
    /**
     * Check if DSOC is enabled and not auto-disabled
     */
    public boolean isDSOCEnabled() {
        return dsoc != null && dsoc.isEnabled();
    }
    
    /**
     * Update camera matrices for occlusion culling.
     * <p>
     * The matrices are <b>row-major</b> with GL clip conventions: {@code m[row * 4 + col]}, translation in elements
     * 3, 7 and 11, {@code w > 0} in front of the camera, NDC z in [-1, 1]. A column-major matrix (the usual OpenGL
     * memory layout) is read as its transpose. In the test scenes that drops no visible entity and culls nothing
     * (DsocOcclusionCorrectnessTest); that is a property of those scenes, not a guarantee. The frustum given to the
     * cull must describe the same camera: DSOC does not check. Until this has been called DSOC takes the standard
     * path.
     */
    public void updateCamera(float[] viewMatrix, float[] projectionMatrix, Point3f cameraPosition) {
        if (dsoc != null) {
            dsoc.updateCamera(viewMatrix, projectionMatrix, cameraPosition);
        }
    }
    
    /**
     * Advance to next frame (for DSOC)
     */
    public long nextFrame() {
        return dsoc != null ? dsoc.nextFrame() : 0;
    }
    
    /**
     * Get current frame number
     */
    public long getCurrentFrame() {
        return dsoc != null ? dsoc.getCurrentFrame() : 0;
    }
    
    /**
     * Get DSOC statistics
     * 
     * @return Map of statistics
     */
    public Map<String, Object> getDSOCStatistics() {
        if (dsoc != null) {
            return dsoc.getStatistics();
        }
        Map<String, Object> stats = new HashMap<>();
        stats.put("dsocEnabled", false);
        return stats;
    }
    
    /**
     * Get entities that need position updates
     * 
     * @return Set of entity IDs needing updates
     */
    public Set<ID> getEntitiesNeedingUpdate() {
        return dsoc != null ? dsoc.getEntitiesNeedingUpdate() : new HashSet<>();
    }
    
    /**
     * Reset DSOC statistics
     */
    public void resetDSOCStatistics() {
        if (dsoc != null) {
            dsoc.resetStatistics();
        }
    }
    
    /**
     * Force Z-buffer activation for testing
     */
    public void forceZBufferActivation() {
        if (dsoc != null) {
            dsoc.forceZBufferActivation();
        }
    }

}
