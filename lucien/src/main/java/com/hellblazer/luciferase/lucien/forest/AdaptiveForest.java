/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.common.concurrent.FailureLog;
import com.hellblazer.luciferase.common.concurrent.PeriodicTask;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.BeySubdivision;

import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import javax.vecmath.Vector3f;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * An adaptive forest that automatically adjusts its tree structure based on entity density
 * and access patterns. This forest type dynamically creates, splits, and merges trees
 * to maintain optimal performance.
 * 
 * Key features:
 * - Advanced entity density tracking and analysis
 * - Automatic tree subdivision when density thresholds are exceeded
 * - Tree merging when density falls below minimum thresholds: the children of a split merge only as a complete set,
 *   back into the tree they were split from; two trees that are not children of a split may merge with each other
 * - Adaptive partitioning based on spatial distribution patterns
 * - Background adaptation with minimal impact on queries
 *
 * A split or a merge holds off writes to its trees from before it
 * reads them until the entities have moved and, for a merge, the old trees are gone: a write to one of them waits, and
 * reads go on. A write made straight to the index of a tree that has been merged away then throws
 * {@link IllegalStateException}, and so does one made to the index of a split tree, until it is a leaf again. A
 * listener told of an event while writes are held off ({@code TreeAdded} in a split,
 * {@code TreesMerged}, {@code TreeRemoved}) must not wait for another thread that writes to those trees.
 * 
 * The indexes of the trees a split or a merge creates come from the forest's {@link ForestIndexFactory}; give one to
 * the constructor for trees whose index is a class of your own.
 * 
 * @param <Key> The spatial key type
 * @param <ID> The entity ID type
 * @param <Content> The entity content type
 */
public class AdaptiveForest<Key extends SpatialKey<Key>, ID extends EntityID, Content> extends Forest<Key, ID, Content> {
    private static final Logger log = LoggerFactory.getLogger(AdaptiveForest.class);
    
    // Adaptation configuration
    public static class AdaptationConfig {
        private final int maxEntitiesPerTree;
        private final int minEntitiesPerTree;
        private final float densityThreshold;
        private final float minTreeVolume;
        private final float maxTreeVolume;
        private final int densityCheckInterval;
        private final boolean enableAutoSubdivision;
        private final boolean enableAutoMerging;
        private final SubdivisionStrategy subdivisionStrategy;
        
        public enum SubdivisionStrategy {
            OCTANT,      // Split into 8 equal octants
            BINARY_X,    // Binary split along X axis
            BINARY_Y,    // Binary split along Y axis
            BINARY_Z,    // Binary split along Z axis
            ADAPTIVE,    // Choose split axis based on entity distribution
            K_MEANS,     // Use k-means clustering for subdivision
            TETRAHEDRAL  // Dual-path tetrahedral subdivision (Phase 1: cubic→6 S0-S5 tets, tet→8 Bey children)
        }
        
        private AdaptationConfig(Builder builder) {
            this.maxEntitiesPerTree = builder.maxEntitiesPerTree;
            this.minEntitiesPerTree = builder.minEntitiesPerTree;
            this.densityThreshold = builder.densityThreshold;
            this.minTreeVolume = builder.minTreeVolume;
            this.maxTreeVolume = builder.maxTreeVolume;
            this.densityCheckInterval = builder.densityCheckInterval;
            this.enableAutoSubdivision = builder.enableAutoSubdivision;
            this.enableAutoMerging = builder.enableAutoMerging;
            this.subdivisionStrategy = builder.subdivisionStrategy;
        }
        
        public static Builder builder() {
            return new Builder();
        }
        
        public static class Builder {
            private int maxEntitiesPerTree = 10000;
            private int minEntitiesPerTree = 100;
            private float densityThreshold = 100.0f; // entities per unit volume
            private float minTreeVolume = 1.0f;
            private float maxTreeVolume = 1000000.0f;
            private int densityCheckInterval = 1000; // check every N operations
            private boolean enableAutoSubdivision = true;
            private boolean enableAutoMerging = true;
            private SubdivisionStrategy subdivisionStrategy = SubdivisionStrategy.ADAPTIVE;
            
            public Builder maxEntitiesPerTree(int max) {
                this.maxEntitiesPerTree = max;
                return this;
            }
            
            public Builder minEntitiesPerTree(int min) {
                this.minEntitiesPerTree = min;
                return this;
            }
            
            public Builder densityThreshold(float threshold) {
                this.densityThreshold = threshold;
                return this;
            }
            
            public Builder minTreeVolume(float volume) {
                this.minTreeVolume = volume;
                return this;
            }
            
            public Builder maxTreeVolume(float volume) {
                this.maxTreeVolume = volume;
                return this;
            }
            
            public Builder densityCheckInterval(int interval) {
                this.densityCheckInterval = interval;
                return this;
            }
            
            public Builder enableAutoSubdivision(boolean enable) {
                this.enableAutoSubdivision = enable;
                return this;
            }
            
            public Builder enableAutoMerging(boolean enable) {
                this.enableAutoMerging = enable;
                return this;
            }
            
            public Builder subdivisionStrategy(SubdivisionStrategy strategy) {
                this.subdivisionStrategy = strategy;
                return this;
            }
            
            public AdaptationConfig build() {
                return new AdaptationConfig(this);
            }
        }
        
        // Getters
        public int getMaxEntitiesPerTree() { return maxEntitiesPerTree; }
        public int getMinEntitiesPerTree() { return minEntitiesPerTree; }
        public float getDensityThreshold() { return densityThreshold; }
        public float getMinTreeVolume() { return minTreeVolume; }
        public float getMaxTreeVolume() { return maxTreeVolume; }
        public int getDensityCheckInterval() { return densityCheckInterval; }
        public boolean isAutoSubdivisionEnabled() { return enableAutoSubdivision; }
        public boolean isAutoMergingEnabled() { return enableAutoMerging; }
        public SubdivisionStrategy getSubdivisionStrategy() { return subdivisionStrategy; }
    }
    
    // Density tracking data structure
    private static class DensityRegion<ID extends EntityID> {
        final String treeId;
        final EntityBounds bounds;
        /** The volume density is over: the box's, or a tetrahedron's own. */
        final float volume;
        /** Whether the bounds were given to the tree, rather than the default cube a tree without them gets. */
        final boolean declared;
        /** The children the split of this tree made, which merge back into it only all together; null unless split. */
        volatile List<String> splitChildren;
        final AtomicInteger entityCount = new AtomicInteger(0);
        final AtomicReference<Float> density = new AtomicReference<>(0.0f);
        final ConcurrentHashMap<ID, Point3f> entityPositions = new ConcurrentHashMap<>();
        volatile long lastUpdateTime;

        DensityRegion(String treeId, Extent extent, boolean declared, Clock clock) {
            this.treeId = treeId;
            this.bounds = extent.box();
            this.volume = extent.volume();
            this.declared = declared;
            this.lastUpdateTime = clock.currentTimeMillis();
        }

        void updateDensity() {
            if (volume > 0) {
                density.set(entityCount.get() / volume);
            }
        }

        float getDensity() {
            return density.get();
        }
    }

    /** The space density tracking gives a tree: its box and the volume it holds. */
    private record Extent(EntityBounds box, float volume) {
    }

    /** What a merge of two roots makes of their space. */
    private record MergePlan(Extent extent, boolean cubeBounds) {
    }

    /** The children a split made and filled, and the strategy that made them. */
    private record Split<Key extends SpatialKey<Key>, ID extends EntityID, Content>(
    List<TreeNode<Key, ID, Content>> children, AdaptationConfig.SubdivisionStrategy strategy) {
    }
    
    // Instance fields
    private final AdaptationConfig adaptationConfig;
    private final EntityIDGenerator<ID> idGenerator;
    private final ConcurrentHashMap<String, DensityRegion<ID>> densityRegions;
    private final ScheduledExecutorService adaptationExecutor;
    private final AtomicInteger operationCounter;
    private final AtomicInteger subdivisionCount;
    private final AtomicInteger mergeCount;
    private volatile boolean adaptationEnabled = true;

    /**
     * For tests: told of each entity a split or a merge has just taken out of its old tree, while queries of the forest
     * are held off.
     */
    Consumer<ID> duringHandOver = id -> {
    };

    // Adaptation work not yet finished: checks and analyses running, and subdivisions queued or running
    private final Object quiescenceLock = new Object();
    private int adaptationsInFlight;             // guarded by quiescenceLock
    private CompletableFuture<Void> quiescence;  // guarded by quiescenceLock; non-null while someone waits

    /** The k-means seed of a forest that is not given one. */
    private static final long DEFAULT_KMEANS_SEED = 42L;

    private final long                 kMeansSeed;
    /** Makes the index of every tree a split or a merge creates. */
    private final ForestIndexFactory<ID, Content> indexFactory;
    /** The split refusal last logged for each tree, so that one is logged when it appears or changes. */
    private final Map<String, String>  reportedSplitRefusals = new ConcurrentHashMap<>();
    // The reasons whose throwable a merge refusal asked for from outside has been logged with
    private final Set<String>          reportedMergeThrows   = ConcurrentHashMap.newKeySet();
    /** The pairs of trees whose refused merge has been logged. */
    private final Set<Set<String>>     reportedMergeRefusals = ConcurrentHashMap.newKeySet();

    // Phase 3: Event system
    private final String forestId;
    private final CopyOnWriteArrayList<ForestEventListener> eventListeners;
    
    /**
     * Create an adaptive forest with specified configuration
     */
    public AdaptiveForest(ForestConfig forestConfig, AdaptationConfig adaptationConfig,
                         EntityIDGenerator<ID> idGenerator) {
        this(forestConfig, adaptationConfig, idGenerator, java.util.UUID.randomUUID().toString());
    }

    /**
     * Create an adaptive forest with specified configuration and forest ID
     */
    public AdaptiveForest(ForestConfig forestConfig, AdaptationConfig adaptationConfig,
                         EntityIDGenerator<ID> idGenerator, String forestId) {
        this(forestConfig, adaptationConfig, idGenerator, forestId, DEFAULT_KMEANS_SEED);
    }

    /**
     * Create an adaptive forest with specified configuration, forest ID and k-means seed. The K_MEANS strategy
     * starts from centres drawn with this seed, so the same positions are always divided the same way.
     */
    public AdaptiveForest(ForestConfig forestConfig, AdaptationConfig adaptationConfig,
                         EntityIDGenerator<ID> idGenerator, String forestId, long kMeansSeed) {
        this(forestConfig, adaptationConfig, idGenerator, forestId, kMeansSeed,
             ForestIndexFactory.stock(idGenerator));
    }

    /**
     * Create an adaptive forest whose splits and merges get their indexes from {@code indexFactory}, for trees whose
     * index is a class of the caller's own.
     */
    public AdaptiveForest(ForestConfig forestConfig, AdaptationConfig adaptationConfig,
                         EntityIDGenerator<ID> idGenerator, ForestIndexFactory<ID, Content> indexFactory) {
        this(forestConfig, adaptationConfig, idGenerator, java.util.UUID.randomUUID().toString(), DEFAULT_KMEANS_SEED,
             indexFactory);
    }

    /**
     * Create an adaptive forest with specified configuration, forest ID, k-means seed and index factory.
     */
    public AdaptiveForest(ForestConfig forestConfig, AdaptationConfig adaptationConfig,
                         EntityIDGenerator<ID> idGenerator, String forestId, long kMeansSeed,
                         ForestIndexFactory<ID, Content> indexFactory) {
        this(forestConfig, adaptationConfig, idGenerator, forestId, newAdaptationExecutor(), kMeansSeed, indexFactory);
    }

    /**
     * Create an adaptive forest that runs its adaptations on {@code adaptationExecutor}, which
     * {@link #shutdown} shuts down. Tests use this to fix the order of an adaptation check and its subdivisions.
     */
    AdaptiveForest(ForestConfig forestConfig, AdaptationConfig adaptationConfig, EntityIDGenerator<ID> idGenerator,
                   String forestId, ScheduledExecutorService adaptationExecutor) {
        this(forestConfig, adaptationConfig, idGenerator, forestId, adaptationExecutor, DEFAULT_KMEANS_SEED,
             ForestIndexFactory.stock(idGenerator));
    }

    private AdaptiveForest(ForestConfig forestConfig, AdaptationConfig adaptationConfig,
                           EntityIDGenerator<ID> idGenerator, String forestId,
                           ScheduledExecutorService adaptationExecutor, long kMeansSeed,
                           ForestIndexFactory<ID, Content> indexFactory) {
        super(forestConfig);
        this.kMeansSeed = kMeansSeed;
        this.indexFactory = Objects.requireNonNull(indexFactory, "indexFactory cannot be null");
        this.adaptationConfig = Objects.requireNonNull(adaptationConfig);
        this.idGenerator = Objects.requireNonNull(idGenerator);
        this.forestId = Objects.requireNonNull(forestId);
        this.adaptationFailures = FailureLog.oncePerInterval("Adaptation", log,
                                                             () -> clock().currentTimeMillis());
        this.densityRegions = new ConcurrentHashMap<>();
        this.operationCounter = new AtomicInteger(0);
        this.subdivisionCount = new AtomicInteger(0);
        this.mergeCount = new AtomicInteger(0);
        this.eventListeners = new CopyOnWriteArrayList<>();

        this.adaptationExecutor = Objects.requireNonNull(adaptationExecutor);

        // Schedule periodic density analysis
        adaptationExecutor.scheduleWithFixedDelay(
            new PeriodicTask("Density analysis", log, () -> clock().currentTimeMillis(), this::performDensityAnalysis),
            10, 10, TimeUnit.SECONDS
        );

        log.info("Created AdaptiveForest [{}] with adaptation config: max={}, min={}, density={}",
                forestId,
                adaptationConfig.maxEntitiesPerTree,
                adaptationConfig.minEntitiesPerTree,
                adaptationConfig.densityThreshold);
    }

    /** One daemon thread, so adaptations run one at a time and in the order they were queued. */
    private static ScheduledExecutorService newAdaptationExecutor() {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            var thread = new Thread(r, "AdaptiveForest-Adaptation");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Add an event listener to receive forest lifecycle notifications.
     *
     * @param listener the listener to add
     */
    public void addEventListener(ForestEventListener listener) {
        if (listener != null) {
            eventListeners.add(listener);
            log.debug("Added event listener: {}", listener.getClass().getSimpleName());
        }
    }

    /**
     * Remove an event listener.
     *
     * @param listener the listener to remove
     */
    public void removeEventListener(ForestEventListener listener) {
        if (listener != null) {
            eventListeners.remove(listener);
            log.debug("Removed event listener: {}", listener.getClass().getSimpleName());
        }
    }

    /**
     * Emit an event to all registered listeners.
     *
     * Listeners are invoked synchronously but exceptions are caught and logged
     * to ensure one failing listener doesn't impact others.
     *
     * @param event the event to emit
     */
    private void emitEvent(ForestEvent event) {
        for (var listener : eventListeners) {
            try {
                listener.onEvent(event);
            } catch (Exception e) {
                log.warn("Event listener {} threw exception for event {}: {}",
                        listener.getClass().getSimpleName(),
                        event.getClass().getSimpleName(),
                        e.getMessage(), e);
            }
        }
    }
    
    /**
     * Create adaptive forest with default adaptation configuration
     */
    public AdaptiveForest(EntityIDGenerator<ID> idGenerator) {
        this(ForestConfig.defaultConfig(), 
             AdaptationConfig.builder().build(), 
             idGenerator);
    }
    
    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if this forest splits with the TETRAHEDRAL strategy and the metadata's
     *                                  {@code initialBounds} are a {@link CubicBounds} that is not a Tetree grid cell
     *                                  (see {@link #checkAndAdapt}); the tree is not added
     */
    @Override
    public String addTree(AbstractSpatialIndex<Key, ID, Content> spatialIndex, TreeMetadata metadata) {
        if (metadata != null && metadata.getProperty("initialBounds", TreeBounds.class) instanceof CubicBounds cubic) {
            var refusal = tetSplitRefusal(metadata.getName(), cubic);
            if (refusal != null) {
                throw new IllegalArgumentException(refusal);
            }
        }
        var treeId = addTreeInternal(spatialIndex, metadata);

        // Emit a root TreeAdded so listeners (e.g. ForestToTumblerBridge, shape-aware partitioners) see
        // externally-added trees — RDR-010 §4c (Luciferase-7poh): the event carries the tree's true shape
        // (RegionShape.of) so a PyramidIndex root reports PYRAMID rather than being invisible. (Internal
        // subdivision/merge paths use addTreeInternal and emit their own parented events, avoiding a
        // double emit.)
        var node = getTree(treeId);
        TreeBounds eventBounds = node != null ? node.getTreeBounds() : null;
        if (eventBounds == null && node != null && node.getGlobalBounds() != null) {
            eventBounds = new CubicBounds(node.getGlobalBounds());
        }
        emitEvent(new ForestEvent.TreeAdded(clock().currentTimeMillis(), forestId, treeId, eventBounds,
                                            RegionShape.of(spatialIndex), null));
        return treeId;
    }

    /**
     * Add a tree without emitting a {@link ForestEvent.TreeAdded} event. Used by the internal
     * subdivision/merge paths, which emit their own parented events (so a child/merged tree is not
     * double-announced). The public {@link #addTree} wraps this and emits the root-level event.
     */
    private String addTreeInternal(AbstractSpatialIndex<Key, ID, Content> spatialIndex, TreeMetadata metadata) {
        return addTreeInternal(spatialIndex, metadata, null);
    }

    /**
     * @param merged the space of a merged tree that gets no tree bounds, or null for any other tree
     */
    private String addTreeInternal(AbstractSpatialIndex<Key, ID, Content> spatialIndex, TreeMetadata metadata,
                                   Extent merged) {
        var treeId = super.addTree(spatialIndex, metadata);

        // Initialize density tracking for the new tree
        var treeNode = getTree(treeId);
        if (treeNode != null) {
            Extent extent = merged;
            var declared = merged != null;

            // Check if bounds were provided in metadata
            if (metadata != null) {
                var treeBounds = metadata.getProperty("initialBounds", TreeBounds.class);
                if (treeBounds != null) {
                    var box = treeBounds.toAABB();
                    treeNode.expandGlobalBounds(box);
                    treeNode.setTreeBounds(treeBounds);
                    extent = new Extent(box, treeBounds.volume());
                    declared = true;
                    log.debug("Tree {} initialized with metadata bounds: {}", treeId, box);
                }
            }
            if (merged != null) {
                treeNode.expandGlobalBounds(merged.box());
            }

            // Fall back to getting existing bounds or creating default
            if (extent == null) {
                var box = treeNode.getGlobalBounds();
                if (box == null) {
                    // Initialize with a default bounds
                    box = new EntityBounds(
                        new Point3f(0, 0, 0),
                        new Point3f(100, 100, 100)
                    );
                    // Initialize bounds by expanding from empty
                    treeNode.expandGlobalBounds(box);
                }
                extent = new Extent(box, calculateVolume(box));
            }

            var region = new DensityRegion<ID>(treeId, extent, declared, clock());
            densityRegions.put(treeId, region);
        }

        return treeId;
    }

    @Override
    public boolean removeTree(String treeId) {
        var removed = removeTreeInternal(treeId);
        if (removed) {
            // Announce the standalone removal (RDR-010 Luciferase-juts): listeners (ForestToTumblerBridge)
            // clear the tree's server assignment on TreeRemoved — without this emission handleTreeRemoved
            // is dead code and a standalone removeTree leaks the assignment. mergeTrees deliberately uses
            // removeTreeInternal (no emit) so a merge announces source removal exactly once via TreesMerged.
            emitEvent(new ForestEvent.TreeRemoved(clock().currentTimeMillis(), forestId, treeId));
        }
        return removed;
    }

    /**
     * Remove a tree without emitting {@link ForestEvent.TreeRemoved}. Used by {@link #mergeTrees} so the
     * merge's source removal is announced exactly once (via {@link ForestEvent.TreesMerged}) rather than
     * once via {@code TreesMerged} plus twice via {@code TreeRemoved}. Public {@link #removeTree} wraps
     * this and emits.
     */
    private boolean removeTreeInternal(String treeId) {
        return super.removeTree(treeId); // not there, or split: what is tracked of it stays
    }

    @Override
    void retracted(TreeNode<Key, ID, Content> tree) {
        var treeId = tree.getTreeId();
        densityRegions.remove(treeId);
        reportedSplitRefusals.remove(treeId);
        reportedMergeRefusals.removeIf(pair -> pair.contains(treeId));
        leaveParent(tree);
    }

    /** Take a removed tree off its parent's list. A parent left with no children is a leaf again. */
    private void leaveParent(TreeNode<Key, ID, Content> tree) {
        var parentId = tree.getParentTreeId();
        var parent = parentId == null ? null : getTree(parentId);
        if (parent == null) {
            return;
        }
        parent.removeChildTreeId(tree.getTreeId());
        if (parent.getChildTreeIds().isEmpty()) {
            parent.clearSubdivided();
        }
    }

    /**
     * Track entity insertion for density analysis
     */
    public void trackEntityInsertion(String treeId, ID entityId, Point3f position) {
        if (recordEntity(treeId, entityId, position)
        && operationCounter.incrementAndGet() % adaptationConfig.densityCheckInterval == 0) {
            // The insertion stands: a tree that cannot be split is reported, not thrown back at the caller
            checkAdaptationTriggers().forEach(this::reportSplitRefusal);
        }
    }

    /**
     * Count an entity against a tree, without the check an insertion makes: a split and a merge count their copies
     * with this, so that neither queues another split while it runs.
     *
     * @return false for a tree density tracking does not know
     */
    private boolean recordEntity(String treeId, ID entityId, Point3f position) {
        var region = densityRegions.get(treeId);
        if (region == null) {
            return false;
        }
        if (region.entityPositions.put(entityId, position) == null) {
            region.entityCount.incrementAndGet();
        }
        region.updateDensity();
        return true;
    }
    
    @Override
    Logger moveLog() {
        return log;
    }

    @Override
    void entityCopied(String treeId, ID entityId, Point3f position) {
        recordEntity(treeId, entityId, position);
    }

    @Override
    void entityReleased(String treeId, ID entityId) {
        trackEntityRemoval(treeId, entityId);
    }

    /** A move within a tree changes where a counted entity is, not the count: one that is not counted stays so. */
    @Override
    void entityRepositioned(String treeId, ID entityId, Point3f position) {
        var region = densityRegions.get(treeId);
        if (region != null) {
            region.entityPositions.computeIfPresent(entityId, (id, old) -> position);
        }
    }

    /** Where density tracking has the entity in the tree, or null if it does not count it there. */
    Point3f trackedPosition(String treeId, ID entityId) {
        var region = densityRegions.get(treeId);
        return region == null ? null : region.entityPositions.get(entityId);
    }

    /** How many entities density tracking counts against the tree, or zero for a tree it does not know. */
    int trackedEntityCount(String treeId) {
        var region = densityRegions.get(treeId);
        return region == null ? 0 : region.entityCount.get();
    }

    /** The density tracking computes for the tree, or zero for a tree it does not know. */
    float trackedDensity(String treeId) {
        var region = densityRegions.get(treeId);
        return region == null ? 0 : region.getDensity();
    }

    /**
     * Track entity removal for density analysis
     */
    public void trackEntityRemoval(String treeId, ID entityId) {
        var region = densityRegions.get(treeId);
        if (region != null) {
            if (region.entityPositions.remove(entityId) != null) {
                region.entityCount.decrementAndGet();
            }
            region.updateDensity();
            if (region.entityCount.get() <= adaptationConfig.maxEntitiesPerTree
            && region.getDensity() <= adaptationConfig.densityThreshold) {
                // No longer crowded: if it becomes so again and still cannot be split, say so again
                reportedSplitRefusals.remove(treeId);
            }
        }
    }
    
    /**
     * Track entity movement for density analysis
     */
    public void trackEntityMovement(String oldTreeId, String newTreeId, ID entityId, Point3f newPosition) {
        if (!oldTreeId.equals(newTreeId)) {
            trackEntityRemoval(oldTreeId, entityId);
            trackEntityInsertion(newTreeId, entityId, newPosition);
        } else {
            var region = densityRegions.get(oldTreeId);
            if (region != null) {
                region.entityPositions.put(entityId, newPosition);
            }
        }
    }
    
    /** What a density analysis that fails puts in the log. */
    private final FailureLog analysisFailures = FailureLog.oncePerInterval("Density analysis", log,
                                                                           () -> clock().currentTimeMillis());

    /** What an adaptation of one tree that fails puts in the log, and how many have failed. */
    private final FailureLog adaptationFailures;
    private final AtomicLong adaptationFailureCount = new AtomicLong();

    private void adaptationFailed(String tree, Throwable e) {
        adaptationFailureCount.incrementAndGet();
        adaptationFailures.failed(e, " in forest [" + forestId + "] for " + tree);
    }

    /**
     * Perform comprehensive density analysis across all trees. Runs on the adaptation thread every ten seconds.
     */
    void performDensityAnalysis() {
        if (!adaptationEnabled) {
            return;
        }

        beginAdaptation();

        try {
            log.debug("Performing density analysis on {} trees", getTreeCount());
            
            // Analyze each tree's density
            var highDensityTrees = new ArrayList<String>();
            var lowDensityTrees = new ArrayList<String>();
            
            for (var entry : densityRegions.entrySet()) {
                var treeId = entry.getKey();
                var region = entry.getValue();
                if (isSplit(treeId)) {
                    // A node of the hierarchy, emptied by its split: neither crowded nor underused
                    continue;
                }
                var density = region.getDensity();
                var entityCount = region.entityCount.get();
                
                // Check for high density requiring subdivision
                if (adaptationConfig.enableAutoSubdivision &&
                    (entityCount > adaptationConfig.maxEntitiesPerTree || 
                     density > adaptationConfig.densityThreshold)) {
                    highDensityTrees.add(treeId);
                }
                
                // Check for low density that might benefit from merging
                if (adaptationConfig.enableAutoMerging &&
                    entityCount < adaptationConfig.minEntitiesPerTree &&
                    density < adaptationConfig.densityThreshold * 0.1f) {
                    lowDensityTrees.add(treeId);
                }
            }
            
            var failuresBefore = adaptationFailureCount.get();
            // Process high density trees
            for (var treeId : highDensityTrees) {
                try {
                    var tree = getTree(treeId);
                    var refusal = tree == null ? null : splitRefusal(tree);
                    if (refusal != null) {
                        reportSplitRefusal(treeId, refusal);
                        continue;
                    }
                    considerSubdivision(treeId);
                } catch (Throwable e) {
                    adaptationFailed("tree " + treeId, e);
                }
            }
            
            if (adaptationConfig.enableAutoMerging) {
                mergeSiblingSets();
            }

            // Process low density trees for potential merging
            if (!lowDensityTrees.isEmpty()) {
                considerMerging(lowDensityTrees);
            }
            
            if (adaptationFailureCount.get() == failuresBefore) {
                adaptationFailures.succeeded();
            }
            analysisFailures.succeeded();
        } catch (Throwable e) {
            // An Error that left this method would end the periodic analysis without a word
            analysisFailures.failed(e);
        } finally {
            endAdaptation();
        }
    }
    
    /**
     * Calculate volume of bounds
     */
    private float calculateVolume(EntityBounds bounds) {
        float width = bounds.getMaxX() - bounds.getMinX();
        float height = bounds.getMaxY() - bounds.getMinY();
        float depth = bounds.getMaxZ() - bounds.getMinZ();
        return width * height * depth;
    }
    
    /**
     * Queue the subdivision of each tree over the threshold that can be split.
     *
     * @return for each of the others, by tree ID, why it cannot be; empty if all can
     */
    private Map<String, Refusal> checkAdaptationTriggers() {
        beginAdaptation();
        try {
            // Choose the trees before queueing any of them. A subdivision adds regions for its children while this
            // runs, and an iteration of the live map still in progress reaches some of them or none, by timing. A
            // child that is over the threshold is split by the next check.
            var due = densityRegions.values()
                                    .stream()
                                    .filter(region -> region.entityCount.get()
                                    > adaptationConfig.maxEntitiesPerTree * 1.5)
                                    .map(region -> region.treeId)
                                    .filter(treeId -> !isSplit(treeId))
                                    .toList();
            var refused = new LinkedHashMap<String, Refusal>();
            for (var treeId : due) {
                var tree = getTree(treeId);
                if (tree == null) {
                    continue;
                }
                var refusal = splitRefusal(tree);
                if (refusal == null) {
                    submitAdaptation("tree " + treeId, () -> considerSubdivision(treeId));
                } else {
                    refused.put(treeId, refusal);
                }
            }
            return refused;
        } finally {
            endAdaptation();
        }
    }

    /**
     * Why a tree is not split or merged, and what was thrown to make it so, if anything was. The reason names the class
     * of what was thrown and not its message, so that it reads the same at every attempt and is logged once.
     */
    private record Refusal(String reason, Throwable thrown) {
    }

    /** Log why a tree is not split, once until it is split or its reason changes. */
    private void reportSplitRefusal(String treeId, Refusal refusal) {
        if (!refusal.reason().equals(reportedSplitRefusals.put(treeId, refusal.reason()))) {
            log.error(refusal.reason(), refusal.thrown());
        }
    }

    /** Why the tree cannot be split by this forest's strategy, or null if it can. */
    private Refusal splitRefusal(TreeNode<Key, ID, Content> tree) {
        var prefix = "Tree " + tree.getTreeId() + " cannot be split: ";
        var unsupported = supportRefusal("the forest cannot make child trees", tree.getSpatialIndex());
        if (unsupported != null) {
            return new Refusal(prefix + unsupported.reason(), unsupported.thrown());
        }
        var tetrahedra = tetSplitRefusal(tree.getTreeId(), tree.getTreeBounds());
        return tetrahedra == null ? null : new Refusal(tetrahedra, null);
    }

    private boolean isSplit(String treeId) {
        var tree = getTree(treeId);
        return tree != null && tree.isSubdivided();
    }

    /**
     * Why the tree cannot be split into tetrahedra, or null if it can, or if this forest does not make tetrahedra.
     * A tetrahedron splits into its Bey children. A cube splits into the six tetrahedra of types 0 to 5 at its own
     * level, which exist only if the cube is a Tetree grid cell.
     */
    String tetSplitRefusal(String tree, TreeBounds bounds) {
        if (adaptationConfig.subdivisionStrategy != AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL
        || bounds instanceof TetrahedralBounds) {
            return null;
        }
        var prefix = "Tree " + tree + " cannot be split into tetrahedra: ";
        if (!(bounds instanceof CubicBounds cubic)) {
            return prefix + "it has no cube bounds. Add it with initialBounds set to a Tetree grid cell.";
        }
        var reason = cubic.whyNotGridCell();
        if (reason == null) {
            return null;
        }
        return prefix + "its bounds " + cubic.bounds().getMin() + " to " + cubic.bounds().getMax() + " " + reason
        + ". Snap the bounds to a grid cell: an edge that is a power of two no larger than 2^20, and an anchor "
        + "whose coordinates are non-negative multiples of the edge.";
    }

    private void submitAdaptation(String tree, Runnable adaptation) {
        beginAdaptation();
        try {
            adaptationExecutor.execute(() -> {
                try {
                    adaptation.run();
                } catch (Throwable e) {
                    adaptationFailed(tree, e);
                } finally {
                    endAdaptation();
                }
            });
        } catch (RejectedExecutionException e) {
            endAdaptation();
            throw e;
        }
    }

    private void beginAdaptation() {
        synchronized (quiescenceLock) {
            adaptationsInFlight++;
        }
    }

    private void endAdaptation() {
        CompletableFuture<Void> reached = null;
        synchronized (quiescenceLock) {
            if (--adaptationsInFlight == 0) {
                reached = quiescence;
                quiescence = null;
            }
        }
        if (reached != null) {
            reached.complete(null);
        }
    }

    /**
     * A future that completes when no adaptation is queued or running: the checks that {@link #checkAndAdapt} and
     * {@link #trackEntityInsertion} make, the subdivisions they queue, and the periodic density analysis. A thread
     * that has waited for it sees the trees those adaptations made. It says nothing about adaptations asked for
     * later, and a forest that is asked without pause may not reach it. Actions chained on the future may run on the
     * adaptation thread. A {@link #shutdown} that gives up on queued adaptations discards them, and the future then
     * completes once the running one ends.
     *
     * @return a future, already complete if the forest is quiescent now
     */
    public CompletableFuture<Void> whenAdaptationQuiescent() {
        synchronized (quiescenceLock) {
            if (adaptationsInFlight == 0) {
                return CompletableFuture.completedFuture(null);
            }
            if (quiescence == null) {
                quiescence = new CompletableFuture<>();
            }
            return quiescence.copy();
        }
    }
    
    /**
     * The box a split divides: the tree's own bounds, else the box the region was given, else the default cube the tree
     * got when it was added while that holds every entity, else the cube at the low corner of its entities that holds
     * them all. A tree added without bounds has no box of its own, and its entities may be nowhere near the default.
     */
    private EntityBounds splitBox(TreeNode<Key, ID, Content> tree, DensityRegion<ID> region) {
        var treeBounds = tree.getTreeBounds();
        if (treeBounds != null) {
            return treeBounds.toAABB();
        }
        if (region.declared) {
            return region.bounds;
        }
        var held = tree.getSpatialIndex().getEntitiesWithPositions().values();
        // the default cube is the region while it holds every entity
        if (held.stream().allMatch(position -> containsPoint(region.bounds, position))) {
            return region.bounds;
        }
        var positions = held.iterator();
        var min = new Point3f(positions.next());
        var max = new Point3f(min);
        while (positions.hasNext()) {
            var position = positions.next();
            min.set(Math.min(min.x, position.x), Math.min(min.y, position.y), Math.min(min.z, position.z));
            max.set(Math.max(max.x, position.x), Math.max(max.y, position.y), Math.max(max.z, position.z));
        }
        // a cube: entities in a plane or on a line have a box of no volume, which would never split
        var side = Math.max(max.x - min.x, Math.max(max.y - min.y, max.z - min.z));
        return new EntityBounds(min, new Point3f(Math.max(max.x, min.x + side), Math.max(max.y, min.y + side),
                                                 Math.max(max.z, min.z + side)));
    }

    /**
     * Consider subdividing a high-density tree
     */
    private void considerSubdivision(String treeId) {
        var treeNode = getTree(treeId);
        var region = densityRegions.get(treeId);
        
        if (treeNode == null || region == null || treeNode.isSubdivided()) {
            return;
        }

        var bounds = splitBox(treeNode, region);
        var volume = calculateVolume(bounds);

        // Check if tree is too small to subdivide
        if (volume <= adaptationConfig.minTreeVolume * 8) {
            log.debug("Tree {} too small to subdivide (volume: {})", treeId, volume);
            return;
        }

        // A tetrahedron of the finest level has no children
        if (adaptationConfig.subdivisionStrategy == AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL
        && treeNode.getTreeBounds() instanceof TetrahedralBounds tetrahedron
        && tetrahedron.tet().l() >= MortonCurve.MAX_REFINEMENT_LEVEL) {
            return;
        }

        // No other thread writes to the tree, or to the trees made from it, until the split is over
        try (var gates = TreeGates.exclusive(List.of(treeNode.getSpatialIndex()), !mustNotWait())) {
            // This thread is writing to the tree, or the tree went while this waited: the next analysis looks again
            if (gates == null || getTree(treeId) != treeNode) {
                return;
            }

            // Atomic guard: a tree is split once
            if (!treeNode.tryMarkSubdivided()) {
                return;
            }

            // Everything that can fail comes before the announcement is built; a failure until then undoes the split
            List<TreeNode<Key, ID, Content>> children = null;
            ForestEvent.TreeSubdivided subdivided = null;
            try {
                log.info("Subdividing tree {} with {} entities (density: {})",
                        treeId, region.entityCount.get(), region.getDensity());

                // A move DSOC has deferred is not yet in the index: the children are filled from the index
                treeNode.getSpatialIndex().applyDeferredMoves();

                // Determine subdivision strategy
                var strategy = adaptationConfig.subdivisionStrategy;
                if (strategy == AdaptationConfig.SubdivisionStrategy.ADAPTIVE) {
                    strategy = determineOptimalSubdivisionStrategy(region);
                }

                // Perform subdivision based on strategy
                var split = switch (strategy) {
                    case OCTANT, ADAPTIVE -> splitIntoOctants(treeNode, region, gates);
                    case BINARY_X -> subdivideBinary(treeNode, region, 0, strategy, gates);
                    case BINARY_Y -> subdivideBinary(treeNode, region, 1, strategy, gates);
                    case BINARY_Z -> subdivideBinary(treeNode, region, 2, strategy, gates);
                    case K_MEANS -> subdivideKMeans(treeNode, region, gates);
                    case TETRAHEDRAL -> subdivideTetrahedral(treeNode, gates);
                };
                children = split.children();
                establishHierarchy(treeNode, children);
                subdivided = new ForestEvent.TreeSubdivided(clock().currentTimeMillis(), forestId, treeId,
                                                            children.stream().map(TreeNode::getTreeId).toList(),
                                                            split.strategy(), determineChildShape(children));
            } catch (IndexFailure e) {
                reportSplitRefusal(treeId, new Refusal("Tree " + treeId + " is not split: " + e.getMessage(),
                                                       e.getCause()));
                return;
            } finally {
                if (subdivided == null) {
                    undoSplit(treeNode);
                }
            }

            commitSplit(treeNode, children, subdivided, gates);
        }
    }
    
    /**
     * The children hold a copy of everything: from here the split is not undone, whatever fails, since a child's copy
     * may be the only one once the parent has given its own up. The split is announced last.
     */
    private void commitSplit(TreeNode<Key, ID, Content> parent, List<TreeNode<Key, ID, Content>> children,
                             ForestEvent.TreeSubdivided subdivided, TreeGates gates) {
        var region = densityRegions.get(parent.getTreeId());
        if (region != null) {
            region.splitChildren = subdivided.childIds();
        }
        handingOver(() -> handOver(parent, children));
        reportedSplitRefusals.remove(parent.getTreeId());
        subdivisionCount.incrementAndGet();

        // Trigger ghost updates for all affected trees after subdivision. They write to every tree, some of which
        // another split or merge may hold, so this one lets go of its own first
        gates.close();
        triggerGhostUpdatesAfterSubdivision(parent.getTreeId());

        log.debug("Established hierarchy: parent {} has {} {} children at level {}", parent.getTreeId(),
                  children.size(), subdivided.childShape(), parent.getHierarchyLevel() + 1);
        emitEvent(subdivided);
    }
    
    /**
     * Determine optimal subdivision strategy based on entity distribution
     */
    private AdaptationConfig.SubdivisionStrategy determineOptimalSubdivisionStrategy(DensityRegion region) {
        // Analyze entity distribution along each axis
        var positions = new ArrayList<>(region.entityPositions.values());
        if (positions.isEmpty()) {
            return AdaptationConfig.SubdivisionStrategy.OCTANT;
        }
        
        // Calculate variance along each axis
        var varianceX = calculateVariance(positions, 0);
        var varianceY = calculateVariance(positions, 1);
        var varianceZ = calculateVariance(positions, 2);
        
        // Choose strategy based on variance
        var maxVariance = Math.max(varianceX, Math.max(varianceY, varianceZ));
        
        if (maxVariance == varianceX) {
            return AdaptationConfig.SubdivisionStrategy.BINARY_X;
        } else if (maxVariance == varianceY) {
            return AdaptationConfig.SubdivisionStrategy.BINARY_Y;
        } else if (maxVariance == varianceZ) {
            return AdaptationConfig.SubdivisionStrategy.BINARY_Z;
        } else {
            // Similar variance on all axes, use octant subdivision
            return AdaptationConfig.SubdivisionStrategy.OCTANT;
        }
    }
    
    /**
     * Calculate variance of positions along a specific axis
     */
    private float calculateVariance(List<Point3f> positions, int axis) {
        if (positions.isEmpty()) {
            return 0;
        }
        
        // Calculate mean
        float sum = 0;
        for (var pos : positions) {
            sum += getAxisValue(pos, axis);
        }
        float mean = sum / positions.size();
        
        // Calculate variance
        float variance = 0;
        for (var pos : positions) {
            float diff = getAxisValue(pos, axis) - mean;
            variance += diff * diff;
        }
        
        return variance / positions.size();
    }
    
    private float getAxisValue(Point3f point, int axis) {
        switch (axis) {
            case 0: return point.x;
            case 1: return point.y;
            case 2: return point.z;
            default: throw new IllegalArgumentException("Invalid axis: " + axis);
        }
    }
    
    /**
     * Merge each complete set of children that is underused back into its parent. The deepest sets go first, so that
     * one analysis can collapse a tree that was split more than once.
     */
    private void mergeSiblingSets() {
        var parents = getAllTrees().stream()
                                   .filter(TreeNode::isSubdivided)
                                   .sorted(Comparator.<TreeNode<Key, ID, Content>>comparingInt(
                                   TreeNode::getHierarchyLevel).reversed())
                                   .toList();
        for (var parent : parents) {
            try {
                var children = siblingSet(parent);
                if (children != null && isUnderused(parent, children)) {
                    var indexes = new ArrayList<AbstractSpatialIndex<Key, ID, Content>>(children.size() + 1);
                    indexes.add(parent.getSpatialIndex());
                    children.forEach(child -> indexes.add(child.getSpatialIndex()));
                    try (var gates = TreeGates.exclusive(indexes, !mustNotWait())) {
                        // What was seen may have changed while this waited for the trees
                        if (gates != null && getTree(parent.getTreeId()) == parent
                        && children.equals(siblingSet(parent)) && isUnderused(parent, children)) {
                            mergeIntoParent(parent, children, gates);
                        }
                    }
                }
            } catch (Throwable e) {
                adaptationFailed("the children of tree " + parent.getTreeId(), e);
            }
        }
    }

    /**
     * The children the split of {@code parent} made, if every one of them is still in the forest and is a leaf;
     * otherwise null. A set that has lost a child is never complete again (tree ids are not reused), and a child that
     * has split holds its entities in its own children until they have merged back.
     */
    private List<TreeNode<Key, ID, Content>> siblingSet(TreeNode<Key, ID, Content> parent) {
        var region = densityRegions.get(parent.getTreeId());
        var made = region == null ? null : region.splitChildren;
        if (made == null) {
            return null;
        }
        var children = new ArrayList<TreeNode<Key, ID, Content>>(made.size());
        for (var childId : made) {
            var child = getTree(childId);
            if (child == null || child.isSubdivided()) {
                return null;
            }
            children.add(child);
        }
        return children;
    }

    /**
     * Whether the parent of this set would be underused: what the set holds is under the merge threshold and, over the
     * parent's volume, under a tenth of the density threshold, as a single tree has to be to merge; and no more than
     * half the split threshold, so that the parent is not split again by the next few insertions.
     */
    private boolean isUnderused(TreeNode<Key, ID, Content> parent, List<TreeNode<Key, ID, Content>> children) {
        var region = densityRegions.get(parent.getTreeId());
        var held = heldBy(parent) + children.stream().mapToInt(this::heldBy).sum();
        return held < adaptationConfig.minEntitiesPerTree && held <= adaptationConfig.maxEntitiesPerTree / 2
        && held / region.volume < adaptationConfig.densityThreshold * 0.1f;
    }

    /** The entities of a tree, whether or not all of them have been reported to density tracking. */
    private int heldBy(TreeNode<Key, ID, Content> tree) {
        var region = densityRegions.get(tree.getTreeId());
        return Math.max(region == null ? 0 : region.entityCount.get(), tree.getSpatialIndex().entityCount());
    }

    /**
     * Move every entity of the children into their parent, remove the children and make the parent a leaf again. A
     * failure before every entity has been copied leaves the children as they were and the parent split.
     */
    private void mergeIntoParent(TreeNode<Key, ID, Content> parent, List<TreeNode<Key, ID, Content>> children,
                                 TreeGates gates) {
        var parentId = parent.getTreeId();
        var childIds = children.stream().map(TreeNode::getTreeId).toList();
        // A move DSOC has deferred is not yet in the index: the parent is filled from the indexes
        children.forEach(child -> child.getSpatialIndex().applyDeferredMoves());

        var seen = new HashSet<>(parent.getSpatialIndex().getEntitiesWithPositions().keySet());
        for (var child : children) {
            for (var entityId : child.getSpatialIndex().getEntitiesWithPositions().keySet()) {
                if (!seen.add(entityId)) {
                    if (reportedMergeRefusals.add(Set.copyOf(childIds))) {
                        log.error("The children of tree {} are not merged: two of the set hold entity {}", parentId,
                                  entityId);
                    }
                    return;
                }
            }
        }
        log.info("Merging the {} children of tree {} back into it", children.size(), parentId);

        var arrived = new ArrayList<ID>();
        ForestEvent.TreesMerged merged = null;
        try {
            for (var child : children) {
                var index = child.getSpatialIndex();
                index.getEntitiesWithPositions().forEach((entityId, position) -> {
                    arrived.add(entityId);
                    copyEntity(index, entityId, position, parent);
                });
            }
            merged = new ForestEvent.TreesMerged(clock().currentTimeMillis(), forestId, childIds, parentId);
        } finally {
            if (merged == null) {
                takeBack(parent, arrived);
            }
        }

        // The merge is committed: from here it is not undone, whatever fails
        childIds.forEach(parent::removeChildTreeId);
        parent.clearSubdivided();
        densityRegions.get(parentId).splitChildren = null;
        handingOver(() -> {
            for (var child : children) {
                for (var entityId : child.getSpatialIndex().getEntitiesWithPositions().keySet()) {
                    release(child, entityId, parentId);
                    duringHandOver.accept(entityId);
                }
            }
        });
        mergeCount.incrementAndGet();

        try {
            emitEvent(merged);
        } finally {
            childIds.forEach(this::removeTreeInternal);
            children.forEach(child -> retired(child, "was merged back into tree " + parentId));
            gates.close();
            triggerGhostUpdatesAfterRepartitioning(parent.getSpatialIndex());
        }
    }

    /** Take out of a split parent what a merge that did not finish had copied into it. */
    private void takeBack(TreeNode<Key, ID, Content> parent, List<ID> arrived) {
        for (var entityId : arrived) {
            try {
                parent.getSpatialIndex().removeEntity(entityId);
            } catch (Throwable e) {
                log.warn("A listener failed while entity {} of a failed merge was removed from tree {}", entityId,
                         parent.getTreeId(), e);
            }
            trackEntityRemoval(parent.getTreeId(), entityId);
        }
    }

    /**
     * Establish bidirectional hierarchy links between parent and children.
     * Sets parent→children and child→parent relationships, propagates hierarchy level.
     *
     * @param parent the parent tree node
     * @param children the list of child tree nodes
     */
    private void establishHierarchy(TreeNode<Key, ID, Content> parent,
                                     List<TreeNode<Key, ID, Content>> children) {
        for (var child : children) {
            // Set parent link (atomic)
            child.setParentTreeId(parent.getTreeId());

            // Set level (volatile write)
            child.setHierarchyLevel(parent.getHierarchyLevel() + 1);
        }

        // Add to parent's child list in one step, so no reader sees some of the children
        parent.addChildTreeIds(children.stream().map(TreeNode::getTreeId).toList());
    }

    /**
     * Determine child region shape based on their TreeBounds.
     *
     * <p>TODO(RDR-010 uzyd): this still infers shape from {@code TreeBounds} (a pyramid/prism child has
     * an AABB bounds and would resolve to {@code CUBIC} here). It is benign today — pyramid/prism trees
     * never flow through the Bey/octant subdivision path that calls this — but if a future phase routes
     * pyramid subdivision through {@code establishHierarchy}, switch to
     * {@code RegionShape.of(children.get(0).getSpatialIndex())} (index-driven, as the TreeAdded emit
     * site now does).
     */
    private RegionShape determineChildShape(List<TreeNode<Key, ID, Content>> children) {
        if (children.isEmpty()) {
            return RegionShape.CUBIC;
        }

        var firstChildBounds = children.get(0).getTreeBounds();
        return firstChildBounds instanceof TetrahedralBounds
            ? RegionShape.TETRAHEDRAL
            : RegionShape.CUBIC;
    }

    /**
     * Remove what an unfinished split made. The parent gave nothing up: it does so after the split is committed.
     */
    private void undoSplit(TreeNode<Key, ID, Content> parent) {
        var removed = new ArrayList<String>();
        try {
            for (var tree : getAllTrees()) {
                if (tree.getMetadata("metadata") instanceof TreeMetadata metadata
                && parent.getTreeId().equals(metadata.getProperty("parentId", String.class))
                && removeTreeInternal(tree.getTreeId())) {
                    removed.add(tree.getTreeId());
                }
            }
        } finally {
            parent.clearSubdivided();
        }
        // Announced once all are gone, so that a listener that fails leaves none behind
        removed.forEach(id -> emitEvent(new ForestEvent.TreeRemoved(clock().currentTimeMillis(), forestId, id)));
    }

    /**
     * Run the last step of a split or a merge, which takes out of their old trees the entities that have been copied on,
     * with no query of the forest running. A query that began before the new trees were filled could otherwise have
     * passed them by and then find the old ones empty.
     */
    private void handingOver(Runnable release) {
        moves.writeLock().lock();
        try {
            release.run();
        } finally {
            moves.writeLock().unlock();
        }
    }

    /**
     * Take out of the parent the entities its children now hold. This is the last step of a split.
     */
    private void handOver(TreeNode<Key, ID, Content> parent, List<TreeNode<Key, ID, Content>> children) {
        for (var entityId : parent.getSpatialIndex().getEntitiesWithPositions().keySet()) {
            for (var child : children) {
                if (child.getSpatialIndex().containsEntity(entityId)) {
                    release(parent, entityId, child.getTreeId());
                    duringHandOver.accept(entityId);
                    break;
                }
            }
        }
    }

    /**
     * Subdivide tree into 8 octants
     */
    private Split<Key, ID, Content> splitIntoOctants(TreeNode<Key, ID, Content> parentTree, DensityRegion region,
                                                     TreeGates gates) {
        var bounds = splitBox(parentTree, region);

        // Create 8 child trees
        var childTrees = new ArrayList<TreeNode<Key, ID, Content>>(8);
        var indexes = newIndexes(parentTree, ForestIndexFactory.Kind.SAME_AS_SOURCE, 8, gates);

        for (int i = 0; i < 8; i++) {
            var childBounds = createOctantBounds(bounds, i);
            var childTree = createChildTree(parentTree, childBounds, i, indexes.get(i));
            childTrees.add(childTree);
        }

        // Redistribute entities to child trees
        redistributeEntities(parentTree, childTrees, region);

        return new Split<>(childTrees, AdaptationConfig.SubdivisionStrategy.OCTANT);
    }
    
    /**
     * Create bounds for an octant
     */
    private EntityBounds createOctantBounds(EntityBounds parentBounds, int octant) {
        var min = parentBounds.getMin();
        var max = parentBounds.getMax();
        var center = parentBounds.getCenter();
        
        // Determine min/max for each octant
        float minX = (octant & 1) == 0 ? min.x : center.x;
        float maxX = (octant & 1) == 0 ? center.x : max.x;
        float minY = (octant & 2) == 0 ? min.y : center.y;
        float maxY = (octant & 2) == 0 ? center.y : max.y;
        float minZ = (octant & 4) == 0 ? min.z : center.z;
        float maxZ = (octant & 4) == 0 ? center.z : max.z;
        
        return new EntityBounds(
            new Point3f(minX, minY, minZ),
            new Point3f(maxX, maxY, maxZ)
        );
    }
    
    /**
     * Binary subdivision along a specific axis
     */
    private Split<Key, ID, Content> subdivideBinary(TreeNode<Key, ID, Content> parentTree, DensityRegion region,
                                                    int axis, AdaptationConfig.SubdivisionStrategy strategy,
                                                    TreeGates gates) {
        var bounds = splitBox(parentTree, region);

        // Create two child trees split along the specified axis
        var bounds1 = createBinarySplitBounds(bounds, axis, false);
        var bounds2 = createBinarySplitBounds(bounds, axis, true);

        var indexes = newIndexes(parentTree, ForestIndexFactory.Kind.SAME_AS_SOURCE, 2, gates);
        var child1 = createChildTree(parentTree, bounds1, 0, indexes.get(0));
        var child2 = createChildTree(parentTree, bounds2, 1, indexes.get(1));

        var childTrees = Arrays.asList(child1, child2);

        // Redistribute entities
        redistributeEntities(parentTree, childTrees, region);

        return new Split<>(childTrees, strategy);
    }
    
    /**
     * Create bounds for binary split
     */
    private EntityBounds createBinarySplitBounds(EntityBounds parentBounds, int axis, boolean upperHalf) {
        var min = new Point3f(parentBounds.getMin());
        var max = new Point3f(parentBounds.getMax());
        var center = parentBounds.getCenter();
        
        if (axis == 0) { // X axis
            if (upperHalf) {
                min.x = center.x;
            } else {
                max.x = center.x;
            }
        } else if (axis == 1) { // Y axis
            if (upperHalf) {
                min.y = center.y;
            } else {
                max.y = center.y;
            }
        } else { // Z axis
            if (upperHalf) {
                min.z = center.z;
            } else {
                max.z = center.z;
            }
        }
        
        return new EntityBounds(min, max);
    }
    
    /**
     * K-means based subdivision
     */
    private Split<Key, ID, Content> subdivideKMeans(TreeNode<Key, ID, Content> parentTree, DensityRegion region,
                                                    TreeGates gates) {
        var positions = new ArrayList<Point3f>(parentTree.getSpatialIndex().getEntitiesWithPositions().values());
        if (positions.size() < 8) {
            // Fall back to octant subdivision for small entity counts
            return splitIntoOctants(parentTree, region, gates);
        }
        
        // Perform k-means clustering with k=8. A centre that attracts no point gets no child, so the children are
        // numbered by the clusters that have points
        var clusters = performKMeansClustering(positions, 8).stream().filter(c -> !c.isEmpty()).toList();

        // Create child trees based on clusters
        var childTrees = new ArrayList<TreeNode<Key, ID, Content>>();

        var indexes = newIndexes(parentTree, ForestIndexFactory.Kind.SAME_AS_SOURCE, clusters.size(), gates);
        for (int i = 0; i < clusters.size(); i++) {
            childTrees.add(createChildTree(parentTree, calculateClusterBounds(clusters.get(i)), i, indexes.get(i)));
        }
        
        // Redistribute entities based on clustering
        redistributeEntitiesByClusters(parentTree, childTrees, clusters);

        return new Split<>(childTrees, AdaptationConfig.SubdivisionStrategy.K_MEANS);
    }

    /**
     * Subdivide tree using dual-path tetrahedral strategy (Phase 1).
     *
     * Dispatches based on parent TreeBounds type:
     * - CubicBounds parent → 6 S0-S5 characteristic tetrahedra (Case A)
     * - TetrahedralBounds parent → 8 Bey subdivision children (Case B)
     *
     * CRITICAL: Uses pattern matching on TreeBounds sealed interface to ensure
     * type-safe dispatch to correct subdivision algorithm.
     *
     * @param parentTree the tree to subdivide
     */
    private Split<Key, ID, Content> subdivideTetrahedral(TreeNode<Key, ID, Content> parentTree, TreeGates gates) {
        var bounds = parentTree.getTreeBounds();
        var refusal = tetSplitRefusal(parentTree.getTreeId(), bounds);
        if (refusal != null) {
            throw new IllegalStateException(refusal);
        }

        // Pattern matching dispatch on TreeBounds type
        var children = switch (bounds) {
            case CubicBounds cubic -> subdivideCubicToTets(parentTree, cubic, gates);
            case TetrahedralBounds tet -> subdivideTetToSubTets(parentTree, tet, gates);
        };
        return new Split<>(children, AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL);
    }

    /**
     * Case A: split a cube that is a Tetree grid cell into its six tetrahedra, types 0 to 5.
     *
     * All six children share the cube's anchor and are at the cube's own level, so they tile exactly the cube. The
     * caller has refused every other cube ({@link #tetSplitRefusal}).
     *
     * @param parentTree the parent tree with cubic bounds
     * @param cubicBounds the cubic bounds to subdivide
     */
    private List<TreeNode<Key, ID, Content>> subdivideCubicToTets(TreeNode<Key, ID, Content> parentTree,
                                                                  CubicBounds cubicBounds, TreeGates gates) {
        // The cube is a grid cell (checked by tetSplitRefusal): the six tets share its anchor and its level
        var aabb = cubicBounds.bounds();
        var edge = (int) (aabb.getMaxX() - aabb.getMinX());
        byte tetLevel = (byte) (MortonCurve.MAX_REFINEMENT_LEVEL - Integer.numberOfTrailingZeros(edge));
        int anchorX = (int) aabb.getMinX();
        int anchorY = (int) aabb.getMinY();
        int anchorZ = (int) aabb.getMinZ();

        // Create 6 child trees (one per type)
        var childTrees = new ArrayList<TreeNode<Key, ID, Content>>(6);
        var childBounds = new ArrayList<TetrahedralBounds>(6);
        var indexes = newIndexes(parentTree, tetKind(parentTree), 6, gates);

        for (byte type = 0; type < 6; type++) {
            var tet = new Tet(anchorX, anchorY, anchorZ, tetLevel, type);
            var tetBounds = new TetrahedralBounds(tet);
            var childTree = createChildTreeWithBounds(parentTree, tetBounds, type, indexes.get(type));
            childTrees.add(childTree);
            childBounds.add(tetBounds);
        }

        // Redistribute entities using containsPoint, first-match-wins
        redistributeEntitiesTetrahedral(parentTree, childTrees, childBounds);

        return childTrees;
    }

    /**
     * Case B: Subdivide tetrahedral bounds into 8 Bey subdivision children.
     *
     * Uses Bey subdivision to create 8 smaller tetrahedra from the parent tet.
     *
     * @param parentTree the parent tree with tetrahedral bounds
     * @param tetBounds the tetrahedral bounds to subdivide
     */
    private List<TreeNode<Key, ID, Content>> subdivideTetToSubTets(TreeNode<Key, ID, Content> parentTree,
                                                                   TetrahedralBounds tetBounds, TreeGates gates) {
        var parentTet = tetBounds.tet();

        // 1. Bey subdivision: 8 children
        Tet[] beyChildren = BeySubdivision.subdivide(parentTet);

        // 2. Create 8 child trees
        var childTrees = new ArrayList<TreeNode<Key, ID, Content>>(8);
        var childBounds = new ArrayList<TetrahedralBounds>(8);
        var indexes = newIndexes(parentTree, tetKind(parentTree), 8, gates);

        for (int i = 0; i < 8; i++) {
            var childTet = beyChildren[i];
            var childTetBounds = new TetrahedralBounds(childTet);
            var childTree = createChildTreeWithBounds(parentTree, childTetBounds, i, indexes.get(i));
            childTrees.add(childTree);
            childBounds.add(childTetBounds);
        }

        // 3. Redistribute entities, first-match-wins
        redistributeEntitiesTetrahedral(parentTree, childTrees, childBounds);

        return childTrees;
    }

    /**
     * Create a child tree with specified bounds (cubic or tetrahedral).
     *
     * Sets TreeBounds and hierarchy level in the child.
     *
     * @param parentTree the parent tree
     * @param bounds the bounds for the child (CubicBounds or TetrahedralBounds)
     * @param childIndex the index of this child
     * @param childSpatialIndex the child's index, from {@link #newIndexes}
     * @return the new child tree
     */
    private TreeNode<Key, ID, Content> createChildTreeWithBounds(
            TreeNode<Key, ID, Content> parentTree,
            TreeBounds bounds,
            int childIndex,
            AbstractSpatialIndex<Key, ID, Content> childSpatialIndex) {

        // Create metadata for child
        var parentMetadata = parentTree.getMetadata("metadata");
        var childMetadata = TreeMetadata.builder()
            .name("SubTree")
            .clock(clock())
            .treeType(bounds instanceof TetrahedralBounds ?
                     TreeMetadata.TreeType.TETREE : TreeMetadata.TreeType.OCTREE)
            .property("parentId", parentTree.getTreeId())
            .property("childIndex", childIndex)
            .property("subdivisionTime", clock().currentTimeMillis())
            // Sets the child's bounds: a tree added without them gets the default cube, and bounds only grow
            .property("initialBounds", bounds)
            .build();

        // Add to forest
        var childId = addTreeInternal(childSpatialIndex, childMetadata);
        var childTree = getTree(childId);

        // Set hierarchy level
        childTree.setHierarchyLevel(parentTree.getHierarchyLevel() + 1);

        // Emit TreeAdded event
        emitEvent(new ForestEvent.TreeAdded(
            clock().currentTimeMillis(),
            forestId,
            childId,
            bounds,
            RegionShape.of(childSpatialIndex), // index-driven shape (RDR-010 uzyd): pyramid/prism aware
            parentTree.getTreeId()
        ));

        return childTree;
    }

    /**
     * Copy every entity the parent's index holds into a tetrahedral child, first match wins.
     *
     * Entities on boundaries are assigned to the first child that contains them.
     * Orphaned entities (not contained by any child) are assigned to nearest centroid.
     *
     * @param parentTree the parent tree
     * @param childTrees the child trees
     * @param childBounds the bounds for each child
     */
    private void redistributeEntitiesTetrahedral(
            TreeNode<Key, ID, Content> parentTree,
            List<TreeNode<Key, ID, Content>> childTrees,
            List<TetrahedralBounds> childBounds) {

        var orphanCount = new AtomicInteger(0);
        var parentIndex = parentTree.getSpatialIndex();

        parentIndex.getEntitiesWithPositions().forEach((entityId, position) -> {
            // First-match-wins: iterate children in index order
            for (int i = 0; i < childBounds.size(); i++) {
                if (childBounds.get(i).containsPoint(position.x, position.y, position.z)) {
                    copyEntity(parentIndex, entityId, position, childTrees.get(i));
                    return;
                }
            }

            // Fallback: nearest centroid for boundary edge cases
            orphanCount.incrementAndGet();
            copyEntity(parentIndex, entityId, position, childTrees.get(findNearestTetCentroid(position, childBounds)));
        });

        if (orphanCount.get() > 0) {
            log.debug("Assigned {} boundary entities to nearest centroid", orphanCount.get());
        }
    }

    /**
     * Find the index of the tetrahedral bounds with nearest centroid to the point.
     *
     * @param point the point to measure from
     * @param childBounds the list of tetrahedral bounds
     * @return the index of the nearest child
     */
    private int findNearestTetCentroid(Point3f point, List<TetrahedralBounds> childBounds) {
        int nearestIdx = 0;
        float minDistSq = Float.MAX_VALUE;

        for (int i = 0; i < childBounds.size(); i++) {
            var centroid = childBounds.get(i).centroid();
            float dx = point.x - centroid.x;
            float dy = point.y - centroid.y;
            float dz = point.z - centroid.z;
            float distSq = dx*dx + dy*dy + dz*dz;

            if (distSq < minDistSq) {
                minDistSq = distSq;
                nearestIdx = i;
            }
        }

        return nearestIdx;
    }

    /**
     * Simple k-means clustering implementation
     */
    private List<List<Point3f>> performKMeansClustering(List<Point3f> points, int k) {
        // The starting centres are drawn by index, so fix the order: the positions come from a hash map keyed by ID
        var ordered = new ArrayList<>(points);
        ordered.sort(Comparator.<Point3f>comparingDouble(p -> p.x)
                               .thenComparingDouble(p -> p.y)
                               .thenComparingDouble(p -> p.z));
        var centers = new ArrayList<Point3f>(k);
        var random = new Random(kMeansSeed);
        
        for (int i = 0; i < k; i++) {
            centers.add(new Point3f(ordered.get(random.nextInt(ordered.size()))));
        }
        
        // Iterative k-means
        var clusters = new ArrayList<List<Point3f>>(k);
        var changed = true;
        var iterations = 0;
        
        while (changed && iterations < 20) { // Max 20 iterations
            // Clear clusters
            clusters.clear();
            for (int i = 0; i < k; i++) {
                clusters.add(new ArrayList<>());
            }
            
            // Assign points to nearest center
            for (var point : ordered) {
                int nearestCluster = 0;
                float minDist = Float.MAX_VALUE;
                
                for (int i = 0; i < k; i++) {
                    float dist = point.distance(centers.get(i));
                    if (dist < minDist) {
                        minDist = dist;
                        nearestCluster = i;
                    }
                }
                
                clusters.get(nearestCluster).add(point);
            }
            
            // Update centers
            changed = false;
            for (int i = 0; i < k; i++) {
                var cluster = clusters.get(i);
                if (!cluster.isEmpty()) {
                    var newCenter = calculateCentroid(cluster);
                    if (newCenter.distance(centers.get(i)) > 0.01f) {
                        changed = true;
                    }
                    centers.set(i, newCenter);
                }
            }
            
            iterations++;
        }
        
        return clusters;
    }
    
    /**
     * Calculate centroid of a set of points
     */
    private Point3f calculateCentroid(List<Point3f> points) {
        var centroid = new Point3f(0, 0, 0);
        for (var point : points) {
            centroid.add(point);
        }
        centroid.scale(1.0f / points.size());
        return centroid;
    }
    
    /**
     * Calculate bounds for a cluster of points
     */
    private EntityBounds calculateClusterBounds(List<Point3f> cluster) {
        var min = new Point3f(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE);
        var max = new Point3f(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE);
        
        for (var point : cluster) {
            min.x = Math.min(min.x, point.x);
            min.y = Math.min(min.y, point.y);
            min.z = Math.min(min.z, point.z);
            max.x = Math.max(max.x, point.x);
            max.y = Math.max(max.y, point.y);
            max.z = Math.max(max.z, point.z);
        }
        
        // Add small padding
        var padding = new Vector3f(1, 1, 1);
        min.sub(padding);
        max.add(padding);
        
        return new EntityBounds(min, max);
    }
    
    /**
     * Consider merging low-density trees
     */
    private void considerMerging(List<String> lowDensityTrees) {
        if (lowDensityTrees.size() < 2) {
            return;
        }
        
        log.debug("Considering merge of {} low-density trees", lowDensityTrees.size());
        
        // Find adjacent trees that can be merged
        var merged = new HashSet<String>();
        
        for (int i = 0; i < lowDensityTrees.size(); i++) {
            if (merged.contains(lowDensityTrees.get(i))) {
                continue;
            }
            
            var tree1Id = lowDensityTrees.get(i);
            var tree1 = getTree(tree1Id);
            // A child of a split merges with its whole set or not at all
            if (tree1 == null || tree1.getParentTreeId() != null) continue;
            
            // Find a suitable merge partner
            for (int j = i + 1; j < lowDensityTrees.size(); j++) {
                if (merged.contains(lowDensityTrees.get(j))) {
                    continue;
                }
                
                var tree2Id = lowDensityTrees.get(j);
                var tree2 = getTree(tree2Id);
                if (tree2 == null || tree2.getParentTreeId() != null) continue;
                
                // Check if trees are adjacent or overlapping
                var pair = List.of(tree1, tree2);
                if (areConnected(pair)) {
                    var refusal = indexRefusal(pair);
                    if (refusal != null) {
                        if (reportedMergeRefusals.add(Set.of(tree1Id, tree2Id))) {
                            log.error("Trees {} and {} are not merged: {}", tree1Id, tree2Id, refusal.reason(),
                                      refusal.thrown());
                        }
                        continue;
                    }
                    if (!mergeTrees(tree1, tree2)) {
                        continue;
                    }
                    merged.add(tree1Id);
                    merged.add(tree2Id);
                    break;
                }
            }
        }
    }
    
    /**
     * Create a child tree
     */
    private TreeNode<Key, ID, Content> createChildTree(TreeNode<Key, ID, Content> parentTree,
                                                      EntityBounds bounds, int childIndex,
                                                      AbstractSpatialIndex<Key, ID, Content> childSpatialIndex) {
        // Create metadata for child
        var parentMetadata = parentTree.getMetadata("metadata");
        var cubicBounds = new CubicBounds(bounds);
        // Use simple naming - the hash-based ID will ensure uniqueness
        var childMetadata = TreeMetadata.builder()
            .name("SubTree")
            .clock(clock())
            .treeType(parentMetadata instanceof TreeMetadata ? 
                     ((TreeMetadata)parentMetadata).getTreeType() : TreeMetadata.TreeType.OCTREE)
            .property("parentId", parentTree.getTreeId())
            .property("childIndex", childIndex)
            .property("subdivisionTime", clock().currentTimeMillis())
            // The child's share of the parent. Without it the child gets the default cube, which covers a parent no
            // larger than that: every entity goes to the first child, whose share never shrinks
            .property("initialBounds", cubicBounds)
            .build();
        
        // Add to forest
        var childId = addTreeInternal(childSpatialIndex, childMetadata);
        var childTree = getTree(childId);

        // Set hierarchy level
        childTree.setHierarchyLevel(parentTree.getHierarchyLevel() + 1);

        // Emit TreeAdded event
        emitEvent(new ForestEvent.TreeAdded(
            clock().currentTimeMillis(),
            forestId,
            childId,
            cubicBounds,
            RegionShape.of(childSpatialIndex), // index-driven (RDR-010 uzyd/7poh): was hardcoded CUBIC,
                                               // mislabelling a Tetree child created via this split path
            parentTree.getTreeId()
        ));

        return childTree;
    }
    
    /**
     * Copy every entity the parent's index holds into the child whose bounds contain it, or else the nearest child.
     */
    private void redistributeEntities(TreeNode<Key, ID, Content> parentTree,
                                    List<TreeNode<Key, ID, Content>> childTrees,
                                    DensityRegion<ID> parentRegion) {
        // Taken before the copying, which widens a child that receives an entity reaching out of it
        var regions = childTrees.stream().map(TreeNode::getGlobalBounds).toList();
        var parentIndex = parentTree.getSpatialIndex();
        var entities = parentIndex.getEntitiesWithPositions();

        entities.forEach((entityId, position) -> {
            var target = 0;
            var nearest = Float.MAX_VALUE;
            for (int i = 0; i < regions.size() && nearest > 0; i++) {
                var distance = distanceSquared(regions.get(i), position);
                if (distance < nearest) {
                    nearest = distance;
                    target = i;
                }
            }
            copyEntity(parentIndex, entityId, position, childTrees.get(target));
        });

        log.info("Redistributed {} entities from parent {} to children", entities.size(), parentTree.getTreeId());
    }

    /**
     * Redistribute entities based on k-means clusters
     */
    private void redistributeEntitiesByClusters(TreeNode<Key, ID, Content> parentTree,
                                              List<TreeNode<Key, ID, Content>> childTrees,
                                              List<List<Point3f>> clusters) {
        // Map each position to its cluster
        var positionToCluster = new HashMap<Point3f, Integer>();
        for (int i = 0; i < clusters.size(); i++) {
            for (var pos : clusters.get(i)) {
                positionToCluster.put(pos, i);
            }
        }
        
        var parentIndex = parentTree.getSpatialIndex();
        parentIndex.getEntitiesWithPositions()
                   .forEach((entityId, position) -> copyEntity(parentIndex, entityId, position,
                                                               childTrees.get(positionToCluster.get(position))));
    }
    
    /**
     * Check if two trees are adjacent
     */
    private boolean areTreesAdjacent(TreeNode<Key, ID, Content> tree1, TreeNode<Key, ID, Content> tree2) {
        var bounds1 = tree1.getGlobalBounds();
        var bounds2 = tree2.getGlobalBounds();
        
        if (bounds1 == null || bounds2 == null) {
            return false;
        }
        
        // Check if bounds are touching or overlapping
        var gap = 1.0f; // Allow small gap
        
        return !(bounds1.getMaxX() + gap < bounds2.getMinX() || 
                bounds2.getMaxX() + gap < bounds1.getMinX() ||
                bounds1.getMaxY() + gap < bounds2.getMinY() || 
                bounds2.getMaxY() + gap < bounds1.getMinY() ||
                bounds1.getMaxZ() + gap < bounds2.getMinZ() || 
                bounds2.getMaxZ() + gap < bounds1.getMinZ());
    }
    
    /**
     * The forest's merge rules, for a group of trees to be merged into the first of them: the rules its own pairwise
     * merge applies, stated for the group as a whole. Every tree is in the forest and none is split, a child of a split
     * or a tetrahedron; the trees form one region, each reached from the first through trees that overlap or touch;
     * their indexes can be merged ({@link #indexRefusal}); together they hold no more than half the split threshold;
     * and the box around all of them holds no space of a tree outside the group ({@link #spaceRefusal}). For two trees
     * these are the rules of the pairwise merge.
     */
    @Override
    String mergeRefusal(Collection<String> treeIds) {
        var trees = new ArrayList<TreeNode<Key, ID, Content>>(treeIds.size());
        for (var treeId : treeIds) {
            var tree = getTree(treeId);
            if (tree == null) {
                return "tree " + treeId + " is not in the forest";
            }
            trees.add(tree);
        }
        if (trees.size() < 2) {
            return null; // nothing is put together
        }
        var shape = shapeRefusal(trees);
        if (shape != null) {
            return shape;
        }
        if (!areConnected(trees)) {
            return "their regions neither overlap nor touch";
        }
        var index = indexRefusal(trees);
        if (index != null && index.thrown() != null && reportedMergeThrows.add(index.reason())) {
            // The caller gets the reason alone, so what was thrown is logged here
            log.warn(index.reason(), index.thrown());
        }
        var refusal = index == null ? null : index.reason();
        if (refusal == null) {
            refusal = sizeRefusal(trees);
        }
        return refusal != null ? refusal : spaceRefusal(trees);
    }

    /** Whether each tree is reached from the first through trees of the group that overlap or touch. */
    private boolean areConnected(List<TreeNode<Key, ID, Content>> trees) {
        var reached = new ArrayList<>(List.of(trees.get(0)));
        var waiting = new ArrayList<>(trees.subList(1, trees.size()));
        for (var i = 0; i < reached.size(); i++) {
            var from = reached.get(i);
            waiting.removeIf(tree -> areTreesAdjacent(from, tree) && reached.add(tree));
        }
        return waiting.isEmpty();
    }

    /**
     * Why the indexes of these trees cannot be merged, or null if they can. The merged index takes its settings from
     * them, so they have to agree: there is no ground for preferring any. No two may hold the same entity. Whether
     * their space can be merged is {@link #spaceRefusal}'s to say.
     */
    private Refusal indexRefusal(List<TreeNode<Key, ID, Content>> trees) {
        var first = trees.get(0).getSpatialIndex();
        for (var tree : trees.subList(1, trees.size())) {
            var refusal = mergeSettingsRefusal(first, tree.getSpatialIndex());
            if (refusal != null) {
                return refusal;
            }
        }
        return sharedEntityRefusal(trees);
    }

    /** The refusal of trees of which two hold the same entity, or null: a merge would keep only one of the two. */
    private Refusal sharedEntityRefusal(List<TreeNode<Key, ID, Content>> trees) {
        var held = new HashSet<ID>();
        for (var tree : trees) {
            var ids = tree.getSpatialIndex().getEntitiesWithPositions().keySet();
            var shared = ids.stream().filter(held::contains).findFirst();
            if (shared.isPresent()) {
                var both = trees.size() == 2 ? "both hold entity " : "more than one of them holds entity ";
                return new Refusal(both + shared.get(), null);
            }
            held.addAll(ids);
        }
        return null;
    }

    /** As {@link #settingsRefusal}, and a merge builds a new index, which the factory has to support. */
    private Refusal mergeSettingsRefusal(AbstractSpatialIndex<Key, ID, Content> first,
                                        AbstractSpatialIndex<Key, ID, Content> second) {
        if (first.getClass() == second.getClass()) {
            var unsupported = supportRefusal("a merged tree cannot be built", first);
            if (unsupported != null) {
                return unsupported;
            }
        }
        var settings = settingsRefusal(first, second);
        return settings == null ? null : new Refusal(settings, null);
    }

    /**
     * Why the factory is not to be asked for an index like this one, or null if it says it supports it. Callers that
     * insert reach this, so a throw from {@code supports} stays here.
     */
    private Refusal supportRefusal(String cannot, AbstractSpatialIndex<Key, ID, Content> index) {
        var refused = cannot + " with an index of kind " + index.getClass().getName() + ": ";
        try {
            return indexFactory.supports(index) ? null : new Refusal(
            refused + "give the AdaptiveForest a ForestIndexFactory that supports it", null);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable e) {
            return new Refusal(refused + "the ForestIndexFactory failed when asked whether it supports it, it threw "
                               + e.getClass().getName(), e);
        }
    }

    /** How the kind or settings of these two indexes differ, or null if they do not. */
    private String settingsRefusal(AbstractSpatialIndex<Key, ID, Content> first,
                                   AbstractSpatialIndex<Key, ID, Content> second) {
        if (first.getClass() != second.getClass()) {
            return "their indexes are of different kinds, " + first.getClass().getName() + " and "
            + second.getClass().getName();
        }
        var built = constructionRefusal(first, second);
        if (built != null) {
            return built;
        }
        if (!first.getSubdivisionStrategy().hasSameSettings(second.getSubdivisionStrategy())) {
            return "their indexes differ in subdivision strategy";
        }
        var setting = first.differingSetting(second);
        return setting == null ? null : "their indexes differ in " + setting;
    }

    /** How these two indexes differ in what an index is given when it is built, or null if they do not. */
    private static String constructionRefusal(AbstractSpatialIndex<?, ?, ?> first,
                                              AbstractSpatialIndex<?, ?, ?> second) {
        if (first instanceof Prism<?, ?> prism && second instanceof Prism<?, ?> other
        && prism.getWorldSize() != other.getWorldSize()) {
            return "their Prism indexes differ in world size";
        }
        if (first.getMaxEntitiesPerNode() != second.getMaxEntitiesPerNode()) {
            return "their indexes differ in node capacity, " + first.getMaxEntitiesPerNode() + " and "
            + second.getMaxEntitiesPerNode();
        }
        if (first.getMaxDepth() != second.getMaxDepth()) {
            return "their indexes differ in maximum depth, " + first.getMaxDepth() + " and " + second.getMaxDepth();
        }
        if (!first.getSpanningPolicy().equals(second.getSpanningPolicy())) {
            return "their indexes differ in spanning policy";
        }
        return null;
    }

    /** The cap a set merge has: no merge makes a tree the next few insertions would split again. */
    @Override
    int mergeCap() {
        return adaptationConfig.maxEntitiesPerTree / 2;
    }

    /** The count the trees hold is left out, so that a refusal reads the same while it grows. */
    private String sizeRefusal(List<TreeNode<Key, ID, Content>> trees) {
        return trees.stream().mapToInt(this::heldBy).sum() <= mergeCap() ? null
        : "together they hold more than " + mergeCap() + " entities, half the split threshold";
    }

    /**
     * A cube's tetrahedra go into Tetrees, with the settings of the cube's index, all but its subdivision strategy,
     * which is for another kind of key.
     */
    private static ForestIndexFactory.Kind tetKind(TreeNode<?, ?, ?> parent) {
        return parent.getSpatialIndex() instanceof Tetree ? ForestIndexFactory.Kind.SAME_AS_SOURCE
                                                          : ForestIndexFactory.Kind.TETREE;
    }

    /**
     * The indexes of a split, all made and checked before the first child is added: a failure changes nothing. Their
     * gates are taken with the split's, before any of them is in the forest.
     */
    private List<AbstractSpatialIndex<Key, ID, Content>> newIndexes(TreeNode<Key, ID, Content> parent,
                                                                    ForestIndexFactory.Kind kind, int count,
                                                                    TreeGates gates) {
        var made = new ArrayList<AbstractSpatialIndex<Key, ID, Content>>(count);
        for (int i = 0; i < count; i++) {
            made.add(newIndex(parent.getSpatialIndex(), kind, made));
        }
        made.forEach(gates::add);
        return made;
    }

    /**
     * A new index from the forest's factory for a child or a merge of {@code source}'s tree, given its settings.
     *
     * @param made the indexes already made for the same split
     * @throws IndexFailure if the factory throws, or what it returns cannot take the source's entities with its
     *                      settings
     */
    @SuppressWarnings("unchecked")
    private AbstractSpatialIndex<Key, ID, Content> newIndex(AbstractSpatialIndex<Key, ID, Content> source,
                                                           ForestIndexFactory.Kind kind,
                                                           List<AbstractSpatialIndex<Key, ID, Content>> made) {
        var refused = "the ForestIndexFactory made no usable index for one of kind " + source.getClass().getName()
        + ": ";
        AbstractSpatialIndex<Key, ID, Content> index;
        String fault;
        try {
            index = (AbstractSpatialIndex<Key, ID, Content>) indexFactory.create(source, kind);
            fault = prepare(this, source, index, kind, made);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable e) {
            throw new IndexFailure(refused + "making it threw " + e.getClass().getName(), e);
        }
        if (fault != null) {
            throw new IndexFailure(refused + fault, null);
        }
        return index;
    }

    /**
     * Give {@code source}'s settings to an index made to take some of its entities.
     *
     * @param forest the forest the index is to go in
     * @param made   the indexes already made for the same split
     * @return why the index cannot be used, or null if it can. An index that is refused before the settings are given
     *         to it is left as it was, since it may be one in use.
     */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content> String prepare(
    Forest<Key, ID, Content> forest, AbstractSpatialIndex<Key, ID, Content> source,
    AbstractSpatialIndex<Key, ID, Content> index, ForestIndexFactory.Kind kind,
    List<AbstractSpatialIndex<Key, ID, Content>> made) {
        if (index == null) {
            return "it returned null";
        }
        if (index.entityCount() != 0) {
            return "the index it returned holds entities";
        }
        if (made.stream().anyMatch(other -> other == index)) {
            return "it returned one index more than once";
        }
        if (forest.getAllTrees().stream().anyMatch(tree -> tree.getSpatialIndex() == index)) {
            return "the index it returned is already in the forest";
        }
        var tetree = kind == ForestIndexFactory.Kind.TETREE;
        var wanted = tetree ? Tetree.class : source.getClass();
        if (tetree ? !wanted.isInstance(index) : index.getClass() != wanted) {
            return "the index it returned, a " + index.getClass().getName() + ", is not a " + wanted.getName();
        }
        var built = constructionRefusal(source, index);
        if (built != null) {
            return built;
        }
        index.adoptSettings(source);
        // A Tetree made for a cube is of another class: the cube's index has nothing of its own to compare it in
        var setting = tetree ? source.differingBaseSetting(index) : source.differingSetting(index);
        if ("DSOC".equals(setting)) {
            // The source's DSOC has just been given to it, so this is one the source does not have
            return "the index it returned has DSOC enabled and the source has not, and the forest does not turn it off";
        }
        return setting == null ? null : "their indexes differ in " + setting;
    }

    /** No index for a split or a merge: the factory threw, or returned one that cannot be used. */
    private static final class IndexFailure extends RuntimeException {
        private IndexFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static TreeMetadata.TreeType treeTypeOf(AbstractSpatialIndex<?, ?, ?> index) {
        if (index instanceof Tetree) {
            return TreeMetadata.TreeType.TETREE;
        }
        if (index instanceof PyramidIndex) {
            return TreeMetadata.TreeType.PYRAMID;
        }
        if (index instanceof Prism) {
            return TreeMetadata.TreeType.PRISM;
        }
        return TreeMetadata.TreeType.OCTREE; // Octree and SFCArrayIndex, both keyed by Morton code
    }

    /**
     * What a merge of two trees that are not children of a split makes of their space, or null if they cannot be
     * merged. The children of a split merge only as a set ({@link #mergeSiblingSets}); this is the forest's one pairwise
     * merge. The merged tree has the box around the two, which becomes its bounds only if both trees had
     * {@link CubicBounds}. A {@code DynamicForestManager} merges trees too: it asks {@link #mergeRefusal}, which holds
     * its groups to the same rules.
     */
    private MergePlan planMerge(TreeNode<Key, ID, Content> tree1, TreeNode<Key, ID, Content> tree2) {
        var pair = List.of(tree1, tree2);
        if (shapeRefusal(pair) != null || spaceRefusal(pair) != null) {
            return null;
        }
        var box = boxAround(pair);
        var cubes = tree1.getTreeBounds() instanceof CubicBounds && tree2.getTreeBounds() instanceof CubicBounds;
        return new MergePlan(new Extent(box, calculateVolume(box)), cubes);
    }

    /**
     * Why one of these trees is of a shape no pairwise merge takes, or null if none is: a split tree or a child of one,
     * or a tetrahedron, since the box around a tetrahedron holds space of other tetrahedra.
     */
    private String shapeRefusal(List<TreeNode<Key, ID, Content>> trees) {
        for (var tree : trees) {
            if (!densityRegions.containsKey(tree.getTreeId()) || tree.getParentTreeId() != null || tree.isSubdivided()) {
                return "tree " + tree.getTreeId() + " is split or is a child of a split";
            }
            var tetrahedron = tetrahedronRefusal(tree);
            if (tetrahedron != null) {
                return tetrahedron;
            }
        }
        return null;
    }

    private String tetrahedronRefusal(TreeNode<Key, ID, Content> tree) {
        return tree.getTreeBounds() instanceof TetrahedralBounds ? "tree " + tree.getTreeId() + " has tetrahedral bounds"
                                                                 : null;
    }

    /** Two of the merge rules also hold a removal: no tetrahedral target, and indexes of one kind and settings. */
    @Override
    String removalRefusal(TreeNode<Key, ID, Content> tree, TreeNode<Key, ID, Content> target) {
        var tetrahedron = tetrahedronRefusal(target);
        return tetrahedron != null ? tetrahedron
                                   : settingsRefusal(target.getSpatialIndex(), tree.getSpatialIndex());
    }

    /**
     * Why the box around these trees cannot be theirs, or null if it can: it holds space of a tree outside the group
     * that none of the group holds, so the leaves of the forest would overlap.
     */
    private String spaceRefusal(List<TreeNode<Key, ID, Content>> trees) {
        var other = treeWhoseSpaceIsIn(boxAround(trees), trees);
        return other == null ? null : "the box around them holds space of tree " + other + ", which is not one of them";
    }

    private EntityBounds boxAround(List<TreeNode<Key, ID, Content>> trees) {
        var min = new Point3f(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE);
        var max = new Point3f(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE);
        for (var tree : trees) {
            var box = boxOf(tree, densityRegions.get(tree.getTreeId()));
            min.set(Math.min(min.x, box.getMinX()), Math.min(min.y, box.getMinY()), Math.min(min.z, box.getMinZ()));
            max.set(Math.max(max.x, box.getMaxX()), Math.max(max.y, box.getMaxY()), Math.max(max.z, box.getMaxZ()));
        }
        return new EntityBounds(min, max);
    }

    /** The box a tree holds: its cube, or the bounds it was given, or else what its entities have reached. */
    private EntityBounds boxOf(TreeNode<Key, ID, Content> tree, DensityRegion<ID> region) {
        if (tree.getTreeBounds() instanceof CubicBounds cubic) {
            return cubic.bounds();
        }
        return region.declared ? region.bounds : tree.getGlobalBounds();
    }

    /**
     * A leaf outside the group that holds space of the box which no tree of the group holds, or null if there is none.
     * A tree that was never given bounds claims no space.
     */
    private String treeWhoseSpaceIsIn(EntityBounds box, List<TreeNode<Key, ID, Content>> group) {
        for (var other : getAllTrees()) {
            var region = densityRegions.get(other.getTreeId());
            if (group.contains(other) || other.isSubdivided() || region == null || !region.declared) {
                continue;
            }
            var shared = intersection(box, boxOf(other, region));
            if (shared == null) {
                continue;
            }
            var left = List.of(shared);
            for (var tree : group) {
                left = subtract(left, boxOf(tree, densityRegions.get(tree.getTreeId())));
            }
            if (!left.isEmpty()) {
                return other.getTreeId();
            }
        }
        return null;
    }

    /** The box both hold, or null if they share no volume. */
    private static EntityBounds intersection(EntityBounds a, EntityBounds b) {
        var min = new Point3f(Math.max(a.getMinX(), b.getMinX()), Math.max(a.getMinY(), b.getMinY()),
                              Math.max(a.getMinZ(), b.getMinZ()));
        var max = new Point3f(Math.min(a.getMaxX(), b.getMaxX()), Math.min(a.getMaxY(), b.getMaxY()),
                              Math.min(a.getMaxZ(), b.getMaxZ()));
        return min.x < max.x && min.y < max.y && min.z < max.z ? new EntityBounds(min, max) : null;
    }

    /** What is left of the boxes once {@code taken} is cut out of them, as boxes with volume. */
    private static List<EntityBounds> subtract(List<EntityBounds> boxes, EntityBounds taken) {
        var left = new ArrayList<EntityBounds>();
        for (var box : boxes) {
            var cut = intersection(box, taken);
            if (cut == null) {
                left.add(box);
                continue;
            }
            var min = box.getMin();
            var max = box.getMax();
            var low = cut.getMin();
            var high = cut.getMax();
            // Two slabs across x, then two across y and two across z of what remains between them
            if (min.x < low.x) {
                left.add(new EntityBounds(min, new Point3f(low.x, max.y, max.z)));
            }
            if (high.x < max.x) {
                left.add(new EntityBounds(new Point3f(high.x, min.y, min.z), max));
            }
            if (min.y < low.y) {
                left.add(new EntityBounds(new Point3f(low.x, min.y, min.z), new Point3f(high.x, low.y, max.z)));
            }
            if (high.y < max.y) {
                left.add(new EntityBounds(new Point3f(low.x, high.y, min.z), new Point3f(high.x, max.y, max.z)));
            }
            if (min.z < low.z) {
                left.add(new EntityBounds(new Point3f(low.x, low.y, min.z), new Point3f(high.x, high.y, low.z)));
            }
            if (high.z < max.z) {
                left.add(new EntityBounds(new Point3f(low.x, low.y, high.z), new Point3f(high.x, high.y, max.z)));
            }
        }
        return left;
    }

    /**
     * Merge two trees that are not children of a split into one
     *
     * @return false if the two hold more than half the split threshold between them, their space cannot be merged
     *         ({@link #planMerge}), the index factory made no usable index, or an entity could not be copied; either way
     *         both trees are as they were
     */
    @SuppressWarnings("unchecked")
    private boolean mergeTrees(TreeNode<Key, ID, Content> tree1, TreeNode<Key, ID, Content> tree2) {
        try (var gates = TreeGates.exclusive(List.of(tree1.getSpatialIndex(), tree2.getSpatialIndex()),
                                             !mustNotWait())) {
            if (gates == null) {
                return false;
            }
            // Either may have gone, been split or taken entities while this waited for them: the plan of the merge
            // refuses a tree that has gone or been split, its size is taken as the two hold it now, and whether they
            // share an entity is asked here, as settings do not change but what the two hold can have
            var shared = sharedEntityRefusal(List.of(tree1, tree2));
            if (shared != null) {
                if (reportedMergeRefusals.add(Set.of(tree1.getTreeId(), tree2.getTreeId()))) {
                    log.error("Trees {} and {} are not merged: {}", tree1.getTreeId(), tree2.getTreeId(),
                              shared.reason());
                }
                return false;
            }
            return mergeHeld(tree1, tree2, gates);
        }
    }

    /** Merge two trees whose gates the caller holds. */
    private boolean mergeHeld(TreeNode<Key, ID, Content> tree1, TreeNode<Key, ID, Content> tree2, TreeGates gates) {
        if (sizeRefusal(List.of(tree1, tree2)) != null) {
            return false;
        }
        var plan = planMerge(tree1, tree2);
        if (plan == null) {
            log.debug("Trees {} and {} are not merged: their space cannot be merged", tree1.getTreeId(),
                      tree2.getTreeId());
            return false;
        }
        log.info("Merging trees {} and {}", tree1.getTreeId(), tree2.getTreeId());

        var sources = List.of(tree1, tree2);
        // A move DSOC has deferred is not yet in the index: the merged tree is filled from the indexes
        sources.forEach(source -> source.getSpatialIndex().applyDeferredMoves());

        // Create new merged tree, with the kind of index the two have
        AbstractSpatialIndex<Key, ID, Content> mergedIndex;
        try {
            mergedIndex = newIndex(tree1.getSpatialIndex(), ForestIndexFactory.Kind.SAME_AS_SOURCE, List.of());
        } catch (IndexFailure e) {
            if (reportedMergeRefusals.add(Set.of(tree1.getTreeId(), tree2.getTreeId()))) {
                log.error("Trees {} and {} are not merged: {}", tree1.getTreeId(), tree2.getTreeId(), e.getMessage(),
                          e.getCause());
            }
            return false;
        }

        // Use simple naming - the hash-based ID will ensure uniqueness
        var metadata = TreeMetadata.builder()
            .name("MergedTree")
            .clock(clock())
            .treeType(treeTypeOf(mergedIndex))
            .property("mergedFrom", Arrays.asList(tree1.getTreeId(), tree2.getTreeId()))
            .property("mergeTime", clock().currentTimeMillis());
        if (plan.cubeBounds()) {
            metadata.property("initialBounds", new CubicBounds(plan.extent().box()));
        }

        // Held before it is in the forest, so nothing writes to it until the merge is over
        gates.add(mergedIndex);
        var mergedId = addTreeInternal(mergedIndex, metadata.build(), plan.cubeBounds() ? null : plan.extent());
        var mergedTree = getTree(mergedId);

        // Copy every entity both indexes hold, and only then take them out of the sources
        var copied = false;
        try {
            for (var source : sources) {
                var index = source.getSpatialIndex();
                index.getEntitiesWithPositions()
                     .forEach((entityId, position) -> copyEntity(index, entityId, position, mergedTree));
            }
            copied = true;
        } catch (RuntimeException e) {
            if (reportedMergeRefusals.add(Set.of(tree1.getTreeId(), tree2.getTreeId()))) {
                log.error("Trees {} and {} are not merged: an entity could not be copied", tree1.getTreeId(),
                          tree2.getTreeId(), e);
            }
            return false;
        } finally {
            if (!copied) {
                removeTreeInternal(mergedId);
            }
        }
        // The merge is committed: from here it is not undone, whatever fails
        handingOver(() -> {
            for (var source : sources) {
                for (var entityId : source.getSpatialIndex().getEntitiesWithPositions().keySet()) {
                    release(source, entityId, mergedId);
                    duringHandOver.accept(entityId);
                }
            }
        });
        mergeCount.incrementAndGet();

        // Announce the merge (RDR-010 Luciferase-l4p0): the merged tree was created via addTreeInternal
        // (no root TreeAdded), so TreesMerged is the only event that announces it. Listeners
        // (ForestToTumblerBridge) clear the source assignments and assign the merged tree on this event —
        // without it, handleTreesMerged is dead code and source server assignments leak. Emitted BEFORE
        // removeTree so the source trees are still reachable (getTree) for any listener that inspects them.
        try {
            emitEvent(new ForestEvent.TreesMerged(clock().currentTimeMillis(), forestId,
                                                  Arrays.asList(tree1.getTreeId(), tree2.getTreeId()), mergedId));
        } finally {
            // Remove original trees WITHOUT emitting TreeRemoved — the TreesMerged event above is the single
            // announcement of the sources' removal (RDR-010 Luciferase-juts). Emitting TreeRemoved here too
            // would double-announce (TreesMerged + 2x TreeRemoved) and confuse removal-tracking listeners.
            removeTreeInternal(tree1.getTreeId());
            removeTreeInternal(tree2.getTreeId());
            sources.forEach(source -> retired(source, "was merged into tree " + mergedId));

            // Trigger ghost updates after forest repartitioning, with this merge's own trees let go
            gates.close();
            triggerGhostUpdatesAfterRepartitioning(mergedTree.getSpatialIndex());
        }
        return true;
    }
    
    /**
     * Get adaptation statistics
     */
    public Map<String, Object> getAdaptationStatistics() {
        var stats = new HashMap<String, Object>();
        stats.put("subdivisionCount", subdivisionCount.get());
        stats.put("mergeCount", mergeCount.get());
        stats.put("densityRegions", densityRegions.size());
        stats.put("adaptationEnabled", adaptationEnabled);
        
        // Calculate average density
        double totalDensity = 0;
        int regionCount = 0;
        for (var region : densityRegions.values()) {
            totalDensity += region.getDensity();
            regionCount++;
        }
        stats.put("averageDensity", regionCount > 0 ? totalDensity / regionCount : 0);
        
        return stats;
    }
    
    /**
     * Enable or disable automatic adaptation
     */
    public void setAdaptationEnabled(boolean enabled) {
        this.adaptationEnabled = enabled;
        log.info("Adaptation {} for forest", enabled ? "enabled" : "disabled");
    }

    /**
     * Shutdown the adaptive forest
     */
    public void shutdown() {
        adaptationExecutor.shutdown();
        try {
            if (!adaptationExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                discardQueuedAdaptations();
            }
        } catch (InterruptedException e) {
            discardQueuedAdaptations();
            Thread.currentThread().interrupt();
        }
    }

    private void discardQueuedAdaptations() {
        // shutdown() has already removed the periodic analysis, so what shutdownNow() returns are queued adaptations
        adaptationExecutor.shutdownNow().forEach(discarded -> endAdaptation());
    }
    
    /**
     * Queue the subdivision of every tree that holds more than one and a half times
     * {@link AdaptationConfig#getMaxEntitiesPerTree} now. The subdivisions run on the adaptation thread, so this
     * returns before they are done: wait on {@link #whenAdaptationQuiescent} to see the result. A child that one of
     * them creates is left for the next check, however many entities it holds.
     * <p>
     * A tree is not split, by any strategy, if the forest's {@link ForestIndexFactory} does not support its index. The
     * default supports an Octree, Tetree, SFCArrayIndex, PyramidIndex or Prism itself, not a subclass of one, since it
     * cannot make child trees of another kind.
     * <p>
     * With the TETRAHEDRAL strategy a cube is split into the six tetrahedra of types 0 to 5 at its own level, so it
     * must be a Tetree grid cell: its edge a power of two no larger than 2^20, and each coordinate of its anchor a
     * non-negative multiple of the edge. No other cube is split, by these or any other means. A caller that wants
     * tetrahedra over an arbitrary box snaps its bounds to such a cell before adding the tree. Checks made by
     * {@link #trackEntityInsertion} and the periodic analysis log a tree that cannot be split: once, then again only
     * if the reason changes, or if the tree stops being crowded and becomes so again.
     *
     * @throws IllegalStateException if a tree over the threshold cannot be split; the message names each such tree and
     *                               why. The others are queued all the same
     */
    public void checkAndAdapt() {
        var refused = checkAdaptationTriggers();
        if (!refused.isEmpty()) {
            var thrown = refused.values().stream().map(Refusal::thrown).filter(Objects::nonNull).findFirst();
            throw new IllegalStateException(
            refused.values().stream().map(Refusal::reason).collect(Collectors.joining("\n")), thrown.orElse(null));
        }
    }
    
    /**
     * Check if bounds contains a point
     */
    private boolean containsPoint(EntityBounds bounds, Point3f point) {
        return point.x >= bounds.getMinX() && point.x <= bounds.getMaxX() &&
               point.y >= bounds.getMinY() && point.y <= bounds.getMaxY() &&
               point.z >= bounds.getMinZ() && point.z <= bounds.getMaxZ();
    }
    
    // ========================================
    // Hierarchy Navigation Methods (Phase 2.3)
    // ========================================

    /**
     * Get all ancestors from node to root.
     * Traces the parent chain from the given node up to the root.
     *
     * @param treeId the tree ID to start from
     * @return list of ancestor trees, ordered from immediate parent to root
     */
    public List<TreeNode<Key, ID, Content>> getAncestors(String treeId) {
        var result = new ArrayList<TreeNode<Key, ID, Content>>();
        var current = getTree(treeId);

        while (current != null && current.getParentTreeId() != null) {
            var parentId = current.getParentTreeId();
            var parent = getTree(parentId);
            if (parent != null) {
                result.add(parent);
            }
            current = parent;
        }

        return result;
    }

    /**
     * Get all descendants of a node (recursive).
     * Returns all children, grandchildren, etc.
     *
     * @param treeId the root tree ID
     * @return list of all descendant trees
     */
    public List<TreeNode<Key, ID, Content>> getDescendants(String treeId) {
        var result = new ArrayList<TreeNode<Key, ID, Content>>();
        var root = getTree(treeId);
        if (root == null) return result;

        collectDescendants(root, result);
        return result;
    }

    /**
     * Helper method to recursively collect descendants.
     *
     * @param node the current node
     * @param accumulator the list to accumulate results
     */
    private void collectDescendants(TreeNode<Key, ID, Content> node,
                                     List<TreeNode<Key, ID, Content>> accumulator) {
        for (var childId : node.getChildTreeIds()) {
            var child = getTree(childId);
            if (child != null) {
                accumulator.add(child);
                collectDescendants(child, accumulator); // Recursive
            }
        }
    }

    /**
     * Get entire subtree (node + all descendants).
     * Includes the root node itself plus all descendants.
     *
     * @param treeId the root tree ID
     * @return list containing root and all descendants
     */
    public List<TreeNode<Key, ID, Content>> getSubtree(String treeId) {
        var result = new ArrayList<TreeNode<Key, ID, Content>>();
        var root = getTree(treeId);
        if (root != null) {
            result.add(root);
            result.addAll(getDescendants(treeId));
        }
        return result;
    }

    /**
     * Get all leaf nodes in the forest.
     * A leaf node has no children.
     *
     * @return list of all leaf trees
     */
    public List<TreeNode<Key, ID, Content>> getLeaves() {
        return getAllTrees().stream()
            .filter(TreeNode::isLeaf)
            .collect(Collectors.toList());
    }

    // ========================================
    // Query Methods with isLeaf() Filtering (Phase 2.4)
    // ========================================

    /**
     * Query hierarchy with custom predicate (defaults to leaves only).
     * This prevents duplicate results from parent+children spatial overlap.
     *
     * @param predicate the filter predicate
     * @return list of matching leaf trees
     */
    public List<TreeNode<Key, ID, Content>> queryHierarchy(
            java.util.function.Predicate<TreeNode<Key, ID, Content>> predicate) {
        return getAllTrees().stream()
            .filter(TreeNode::isLeaf)  // Default: only query leaves
            .filter(predicate)
            .collect(Collectors.toList());
    }

    /**
     * Find leaves under specific node.
     * Returns only leaf descendants of the given node.
     *
     * @param rootId the root node ID
     * @return list of leaf descendants
     */
    public List<TreeNode<Key, ID, Content>> findLeavesUnder(String rootId) {
        return getDescendants(rootId).stream()
            .filter(TreeNode::isLeaf)
            .collect(Collectors.toList());
    }

    /**
     * Get trees at specific hierarchy level.
     * Filters entire forest by exact level match.
     *
     * @param level the hierarchy level
     * @return list of trees at the specified level
     */
    public List<TreeNode<Key, ID, Content>> getTreesAtLevel(int level) {
        return getAllTrees().stream()
            .filter(t -> t.getHierarchyLevel() == level)
            .collect(Collectors.toList());
    }

    // Getters
    public AdaptationConfig getAdaptationConfig() {
        return adaptationConfig;
    }

    public int getSubdivisionCount() {
        return subdivisionCount.get();
    }

    public int getMergeCount() {
        return mergeCount.get();
    }
    
    // ========================================
    // Ghost Layer Integration
    // ========================================
    
    /**
     * Triggers ghost updates for all spatial indices after forest repartitioning.
     * Called after tree merging operations.
     * 
     * @param affectedIndex the spatial index that was affected by repartitioning
     */
    private void triggerGhostUpdatesAfterRepartitioning(AbstractSpatialIndex<Key, ID, Content> affectedIndex) {
        if (affectedIndex.getGhostType() != GhostType.NONE) {
            log.debug("Triggering ghost updates after forest repartitioning");
            try {
                affectedIndex.updateGhostLayer();
            } catch (Exception e) {
                log.warn("Failed to update ghost layer after repartitioning", e);
            }
        }
        
        // Also update ghosts for other trees that might be affected by the repartitioning
        triggerGhostUpdatesForAllTrees();
    }
    
    /**
     * Triggers ghost updates for affected trees after subdivision.
     * Called after tree subdivision operations.
     * 
     * @param originalTreeId the ID of the tree that was subdivided (may no longer exist)
     */
    private void triggerGhostUpdatesAfterSubdivision(String originalTreeId) {
        log.debug("Triggering ghost updates after tree subdivision for tree: {}", originalTreeId);
        
        // Update ghosts for all trees since subdivision may have created new boundary relationships
        triggerGhostUpdatesForAllTrees();
    }
    
    /**
     * Triggers ghost updates for all trees in the forest.
     * This is a comprehensive approach used when the forest structure changes significantly.
     */
    private void triggerGhostUpdatesForAllTrees() {
        for (var tree : getAllTrees()) {
            var spatialIndex = tree.getSpatialIndex();
            if (spatialIndex.getGhostType() != GhostType.NONE) {
                try {
                    spatialIndex.updateGhostLayer();
                } catch (Exception e) {
                    log.warn("Failed to update ghost layer for tree {}", tree.getTreeId(), e);
                }
            }
        }
    }
    
    /**
     * Sets the ghost type for all trees in the forest.
     * 
     * @param ghostType the ghost type to set for all spatial indices
     */
    public void setForestGhostType(GhostType ghostType) {
        log.info("Setting ghost type {} for all trees in forest", ghostType);
        for (var tree : getAllTrees()) {
            tree.getSpatialIndex().setGhostType(ghostType);
        }
    }
    
    /**
     * Creates ghost layers for all trees in the forest.
     */
    public void createForestGhostLayers() {
        log.info("Creating ghost layers for all trees in forest");
        for (var tree : getAllTrees()) {
            var spatialIndex = tree.getSpatialIndex();
            if (spatialIndex.getGhostType() != GhostType.NONE) {
                try {
                    spatialIndex.createGhostLayer();
                } catch (Exception e) {
                    log.warn("Failed to create ghost layer for tree {}", tree.getTreeId(), e);
                }
            }
        }
    }
    
}