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

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import javax.vecmath.Vector3f;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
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
 * - Tree merging when density falls below minimum thresholds
 * - Adaptive partitioning based on spatial distribution patterns
 * - Background adaptation with minimal impact on queries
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
            TETRAHEDRAL  // cubic bounds→6 tetrahedra of the box, tetrahedron→8 Bey children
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
        /** The box the region was given, or null: a tree added without one has the box of what it holds. */
        final EntityBounds bounds;
        final AtomicInteger entityCount = new AtomicInteger(0);
        final ConcurrentHashMap<ID, Point3f> entityPositions = new ConcurrentHashMap<>();
        volatile long lastUpdateTime;

        DensityRegion(String treeId, EntityBounds bounds, Clock clock) {
            this.treeId = treeId;
            this.bounds = bounds;
            this.lastUpdateTime = clock.currentTimeMillis();
        }

        /**
         * The box to split: the tree's own bounds, else the box the region was given, else the cube at the low corner
         * of its entities that holds them all, else, for a tree that holds nothing, its global bounds.
         */
        EntityBounds box(TreeNode<?, ?, ?> tree) {
            var treeBounds = tree.getTreeBounds();
            if (treeBounds != null) {
                return treeBounds.toAABB();
            }
            if (bounds != null) {
                return bounds;
            }
            var positions = entityPositions.values().iterator();
            if (!positions.hasNext()) {
                return tree.getGlobalBounds();
            }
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

        /** Entities per unit volume of the box; zero when there is no box, or it has no volume. */
        float density(TreeNode<?, ?, ?> tree) {
            var box = box(tree);
            if (box == null) {
                return 0;
            }
            var volume = (box.getMaxX() - box.getMinX()) * (box.getMaxY() - box.getMinY())
            * (box.getMaxZ() - box.getMinZ());
            return volume > 0 ? entityCount.get() / volume : 0;
        }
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

    /** For tests: told of an entity a move has taken out of its tree and not yet put in another. */
    Consumer<ID> betweenTakingAndPlacing = id -> {
    };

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
        super(forestConfig);
        this.adaptationConfig = Objects.requireNonNull(adaptationConfig);
        this.idGenerator = Objects.requireNonNull(idGenerator);
        this.forestId = Objects.requireNonNull(forestId);
        this.densityRegions = new ConcurrentHashMap<>();
        this.operationCounter = new AtomicInteger(0);
        this.subdivisionCount = new AtomicInteger(0);
        this.mergeCount = new AtomicInteger(0);
        this.eventListeners = new CopyOnWriteArrayList<>();

        // Create adaptation executor for background processing
        this.adaptationExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            var thread = new Thread(r, "AdaptiveForest-Adaptation");
            thread.setDaemon(true);
            return thread;
        });

        // Schedule periodic density analysis
        adaptationExecutor.scheduleWithFixedDelay(
            this::performDensityAnalysis,
            10, 10, TimeUnit.SECONDS
        );

        log.info("Created AdaptiveForest [{}] with adaptation config: max={}, min={}, density={}",
                forestId,
                adaptationConfig.maxEntitiesPerTree,
                adaptationConfig.minEntitiesPerTree,
                adaptationConfig.densityThreshold);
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
    
    @Override
    public String addTree(AbstractSpatialIndex<Key, ID, Content> spatialIndex, TreeMetadata metadata) {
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
        var treeId = super.addTree(spatialIndex, metadata);

        // Initialize density tracking for the new tree
        var treeNode = getTree(treeId);
        if (treeNode != null) {
            EntityBounds bounds = null;

            // Check if bounds were provided in metadata
            if (metadata != null) {
                var treeBounds = metadata.getProperty("initialBounds", TreeBounds.class);
                if (treeBounds != null) {
                    bounds = treeBounds.toAABB();
                    treeNode.expandGlobalBounds(bounds);
                    treeNode.setTreeBounds(treeBounds);
                    log.debug("Tree {} initialized with metadata bounds: {}", treeId, bounds);
                }
            }

            if (bounds == null && treeNode.getGlobalBounds() == null) {
                // a placeholder, so that routing and merging have a box for a tree that holds nothing yet
                treeNode.expandGlobalBounds(new EntityBounds(new Point3f(0, 0, 0), new Point3f(100, 100, 100)));
            }

            var region = new DensityRegion<ID>(treeId, bounds, clock());
            densityRegions.put(treeId, region);
        }

        return treeId;
    }

    /**
     * Cover a tree's own box with its density region. A tree made by a split or a merge is added before it has a box, so
     * the region it was given then is not its own. Call this before the tree takes entities.
     */
    private void setDensityRegion(String treeId, EntityBounds bounds) {
        densityRegions.put(treeId, new DensityRegion<>(treeId, bounds, clock()));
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
        densityRegions.remove(treeId);
        return super.removeTree(treeId);
    }

    /**
     * Track entity insertion for density analysis
     */
    public void trackEntityInsertion(String treeId, ID entityId, Point3f position) {
        var region = densityRegions.get(treeId);
        if (region != null) {
            region.entityPositions.put(entityId, position);
            region.entityCount.incrementAndGet();
            coverPosition(treeId, position);
            
            // Check if adaptation is needed
            if (operationCounter.incrementAndGet() % adaptationConfig.densityCheckInterval == 0) {
                checkAdaptationTriggers();
            }
        }
    }
    
    /**
     * Track entity removal for density analysis
     */
    public void trackEntityRemoval(String treeId, ID entityId) {
        var region = densityRegions.get(treeId);
        if (region != null) {
            region.entityPositions.remove(entityId);
            region.entityCount.decrementAndGet();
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
                coverPosition(oldTreeId, newPosition);
            }
        }
    }

    /** Grow the tree's global bounds to the position, so that queries over the forest reach the tree for it. */
    private void coverPosition(String treeId, Point3f position) {
        var tree = getTree(treeId);
        if (tree != null) {
            tree.expandGlobalBounds(new EntityBounds(position, position));
        }
    }

    private float densityOf(DensityRegion<ID> region) {
        var tree = getTree(region.treeId);
        return tree == null ? 0 : region.density(tree);
    }
    
    /**
     * Perform comprehensive density analysis across all trees
     */
    private void performDensityAnalysis() {
        if (!adaptationEnabled) {
            return;
        }
        
        try {
            log.debug("Performing density analysis on {} trees", getTreeCount());
            
            // Analyze each tree's density
            var highDensityTrees = new ArrayList<String>();
            var lowDensityTrees = new ArrayList<String>();
            
            for (var entry : densityRegions.entrySet()) {
                var treeId = entry.getKey();
                var region = entry.getValue();
                var density = densityOf(region);
                var entityCount = region.entityCount.get();
                
                // Check for high density requiring subdivision
                if (adaptationConfig.enableAutoSubdivision &&
                    (entityCount > adaptationConfig.maxEntitiesPerTree || 
                     density > adaptationConfig.densityThreshold)) {
                    highDensityTrees.add(treeId);
                }
                
                // Check for low density that might benefit from merging
                var tree = getTree(treeId);
                if (adaptationConfig.enableAutoMerging &&
                    tree != null && !tree.isSubdivided() &&
                    entityCount < adaptationConfig.minEntitiesPerTree &&
                    density < adaptationConfig.densityThreshold * 0.1f) {
                    lowDensityTrees.add(treeId);
                }
            }
            
            // Process high density trees
            for (var treeId : highDensityTrees) {
                considerSubdivision(treeId);
            }
            
            // Process low density trees for potential merging
            if (!lowDensityTrees.isEmpty()) {
                considerMerging(lowDensityTrees);
            }
            
        } catch (Exception e) {
            log.error("Error during density analysis", e);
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
     * Check if immediate adaptation is needed based on triggers. The check runs on the adaptation thread, so it never
     * meets a tree that is half split.
     */
    private void checkAdaptationTriggers() {
        if (!adaptationExecutor.isShutdown()) {
            adaptationExecutor.execute(this::subdivideOverFullTrees);
        }
    }

    /**
     * Split the trees that are over the threshold now. They are all named before the first is split: a split registers
     * its children in {@code densityRegions}, and a child that took most of its parent's entities waits for the next
     * check. Iterating the live map while splitting met such a child or not by the timing of the two.
     */
    private void subdivideOverFullTrees() {
        var overFull = densityRegions.values()
                                     .stream()
                                     .filter(region -> region.entityCount.get()
                                                       > adaptationConfig.maxEntitiesPerTree * 1.5)
                                     .map(region -> region.treeId)
                                     .toList();
        for (var treeId : overFull) {
            try {
                considerSubdivision(treeId);
            } catch (RuntimeException | AssertionError e) {
                // one tree that cannot split must not stop the others
                log.error("Failed to subdivide tree {}", treeId, e);
            }
        }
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
        
        var bounds = region.box(treeNode);
        if (bounds == null) {
            return;
        }
        var volume = calculateVolume(bounds);
        
        // Check if tree is too small to subdivide
        if (volume <= adaptationConfig.minTreeVolume * 8) {
            log.debug("Tree {} too small to subdivide (volume: {})", treeId, volume);
            return;
        }
        
        log.info("Subdividing tree {} with {} entities (density: {})", 
                treeId, region.entityCount.get(), densityOf(region));
        
        // Determine subdivision strategy
        var strategy = adaptationConfig.subdivisionStrategy;
        if (strategy == AdaptationConfig.SubdivisionStrategy.ADAPTIVE) {
            strategy = determineOptimalSubdivisionStrategy(region);
        }
        
        // Perform subdivision based on strategy
        switch (strategy) {
            case OCTANT:
                subdivideOctant(treeNode, region);
                break;
            case BINARY_X:
                subdivideBinary(treeNode, region, 0);
                break;
            case BINARY_Y:
                subdivideBinary(treeNode, region, 1);
                break;
            case BINARY_Z:
                subdivideBinary(treeNode, region, 2);
                break;
            case K_MEANS:
                subdivideKMeans(treeNode, region);
                break;
            case TETRAHEDRAL:
                subdivideTetrahedral(treeNode, region);
                break;
            default:
                subdivideOctant(treeNode, region);
        }
        
        subdivisionCount.incrementAndGet();
        
        // Trigger ghost updates for all affected trees after subdivision
        triggerGhostUpdatesAfterSubdivision(treeId);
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
        var childIds = children.stream()
            .map(TreeNode::getTreeId)
            .collect(Collectors.toList());
        parent.addChildTreeIds(childIds);

        // Determine subdivision strategy and child shape
        var strategy = determineSubdivisionStrategy(children.size());
        var childShape = determineChildShape(children);

        // Emit TreeSubdivided event
        emitEvent(new ForestEvent.TreeSubdivided(
            clock().currentTimeMillis(),
            forestId,
            parent.getTreeId(),
            childIds,
            strategy,
            childShape
        ));

        log.debug("Established hierarchy: parent {} has {} {} children at level {}",
                 parent.getTreeId(), children.size(), childShape, parent.getHierarchyLevel() + 1);
    }

    /**
     * Determine subdivision strategy based on number of children.
     */
    private AdaptationConfig.SubdivisionStrategy determineSubdivisionStrategy(int childCount) {
        if (childCount == 8) {
            return AdaptationConfig.SubdivisionStrategy.OCTANT;
        } else if (childCount == 6 || childCount == 8) {
            return AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL;
        } else if (childCount == 2) {
            // Could be binary split (BINARY_X, BINARY_Y, BINARY_Z)
            return AdaptationConfig.SubdivisionStrategy.ADAPTIVE;
        } else {
            return adaptationConfig.getSubdivisionStrategy();
        }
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
     * Subdivide tree into 8 octants
     */
    private void subdivideOctant(TreeNode<Key, ID, Content> parentTree, DensityRegion region) {
        // Atomic guard: prevent double-subdivision race condition
        if (!parentTree.tryMarkSubdivided()) {
            return; // Another thread is already subdividing this tree
        }
        splitIntoOctants(parentTree, region);
    }

    /**
     * The octant split itself, for a caller that already holds the tree's subdivision mark.
     */
    private void splitIntoOctants(TreeNode<Key, ID, Content> parentTree, DensityRegion region) {
        var bounds = region.box(parentTree);

        // Create 8 child trees
        var childTrees = new ArrayList<TreeNode<Key, ID, Content>>(8);

        for (int i = 0; i < 8; i++) {
            var childBounds = createOctantBounds(bounds, i);
            var childTree = createChildTree(parentTree, childBounds, i);
            childTrees.add(childTree);
        }

        // Redistribute entities to child trees
        redistributeEntities(parentTree, childTrees, region);

        // Establish hierarchy (Phase 2 - preserve parent)
        establishHierarchy(parentTree, childTrees);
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
    private void subdivideBinary(TreeNode<Key, ID, Content> parentTree, DensityRegion region, int axis) {
        // Atomic guard: prevent double-subdivision race condition
        if (!parentTree.tryMarkSubdivided()) {
            return; // Another thread is already subdividing this tree
        }

        var bounds = region.box(parentTree);

        // Create two child trees split along the specified axis
        var bounds1 = createBinarySplitBounds(bounds, axis, false);
        var bounds2 = createBinarySplitBounds(bounds, axis, true);

        var child1 = createChildTree(parentTree, bounds1, 0);
        var child2 = createChildTree(parentTree, bounds2, 1);

        var childTrees = Arrays.asList(child1, child2);

        // Redistribute entities
        redistributeEntities(parentTree, childTrees, region);

        // Establish hierarchy (Phase 2 - preserve parent)
        establishHierarchy(parentTree, childTrees);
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
    private void subdivideKMeans(TreeNode<Key, ID, Content> parentTree, DensityRegion region) {
        var positions = new ArrayList<>(region.entityPositions.values());
        if (positions.size() < 8) {
            // Fall back to octant subdivision for small entity counts
            subdivideOctant(parentTree, region);
            return;
        }

        // Atomic guard: prevent double-subdivision race condition
        if (!parentTree.tryMarkSubdivided()) {
            return; // Another thread is already subdividing this tree
        }
        
        // Perform k-means clustering with k=8
        var clusters = performKMeansClustering(positions, 8);
        
        // Create child trees based on clusters; an empty cluster gets none, so keep which child is whose
        var childTrees = new ArrayList<TreeNode<Key, ID, Content>>();
        var childOfCluster = new HashMap<Integer, TreeNode<Key, ID, Content>>();
        
        for (int i = 0; i < clusters.size(); i++) {
            @SuppressWarnings("unchecked")
            var cluster = (List<Point3f>) clusters.get(i);
            if (!cluster.isEmpty()) {
                var clusterBounds = calculateClusterBounds(cluster);
                var childTree = createChildTree(parentTree, clusterBounds, i);
                childTrees.add(childTree);
                childOfCluster.put(i, childTree);
            }
        }
        
        // Redistribute entities based on clustering
        redistributeEntitiesByClusters(parentTree, childOfCluster, region, clusters);

        // Establish hierarchy (Phase 2 - preserve parent)
        establishHierarchy(parentTree, childTrees);
    }

    /**
     * Subdivide tree using dual-path tetrahedral strategy (Phase 1).
     *
     * Dispatches based on parent TreeBounds type:
     * - CubicBounds parent → 6 Kuhn tetrahedra of the box (Case A)
     * - TetrahedralBounds parent → 8 Bey subdivision children (Case B)
     *
     * CRITICAL: Uses pattern matching on TreeBounds sealed interface to ensure
     * type-safe dispatch to correct subdivision algorithm.
     *
     * @param parentTree the tree to subdivide
     * @param region the density region
     */
    private void subdivideTetrahedral(TreeNode<Key, ID, Content> parentTree, DensityRegion region) {
        // Atomic guard: prevent double-subdivision race condition
        if (!parentTree.tryMarkSubdivided()) {
            return; // Another thread is already subdividing this tree
        }

        var bounds = parentTree.getTreeBounds();

        // Pattern matching dispatch on TreeBounds type
        switch(bounds) {
            case CubicBounds cubic -> subdivideCubicToTets(parentTree, region, cubic);
            case TetrahedralBounds tet -> subdivideTetToSubTets(parentTree, region, tet);
            case null -> {
                // Fallback for trees without TreeBounds (legacy or error state)
                log.warn("TreeBounds null for tree {}, falling back to OCTANT",
                         parentTree.getTreeId());
                splitIntoOctants(parentTree, region);
            }
        }
    }

    /**
     * Case A: Subdivide cubic bounds into the six Kuhn tetrahedra of the box, in the order of the tetrahedron types.
     * They tile any axis-aligned box.
     *
     * @param parentTree the parent tree with cubic bounds
     * @param region the density region
     * @param cubicBounds the cubic bounds to subdivide
     */
    private void subdivideCubicToTets(TreeNode<Key, ID, Content> parentTree,
                                       DensityRegion region,
                                       CubicBounds cubicBounds) {
        subdivideInto(parentTree, region, TetrahedralBounds.ofBox(cubicBounds.bounds()));
    }

    /**
     * Case B: Subdivide tetrahedral bounds into its 8 Bey subdivision children.
     *
     * @param parentTree the parent tree with tetrahedral bounds
     * @param region the density region
     * @param tetBounds the tetrahedral bounds to subdivide
     */
    private void subdivideTetToSubTets(TreeNode<Key, ID, Content> parentTree,
                                        DensityRegion region,
                                        TetrahedralBounds tetBounds) {
        subdivideInto(parentTree, region, tetBounds.subdivide());
    }

    private void subdivideInto(TreeNode<Key, ID, Content> parentTree, DensityRegion region,
                               List<TetrahedralBounds> childBounds) {
        var childTrees = new ArrayList<TreeNode<Key, ID, Content>>(childBounds.size());
        for (int i = 0; i < childBounds.size(); i++) {
            childTrees.add(createChildTreeWithBounds(parentTree, childBounds.get(i), i));
        }

        // Each entity goes to the child that holds its position
        redistributeEntitiesTetrahedral(parentTree, childTrees, childBounds, region);

        establishHierarchy(parentTree, childTrees);
    }

    /**
     * Create a child tree with specified bounds (cubic or tetrahedral).
     *
     * Sets TreeBounds and hierarchy level in the child.
     *
     * @param parentTree the parent tree
     * @param bounds the bounds for the child (CubicBounds or TetrahedralBounds)
     * @param childIndex the index of this child
     * @return the new child tree
     */
    @SuppressWarnings("unchecked")
    private TreeNode<Key, ID, Content> createChildTreeWithBounds(
            TreeNode<Key, ID, Content> parentTree,
            TreeBounds bounds,
            int childIndex) {

        // Determine tree type based on bounds type
        AbstractSpatialIndex<Key, ID, Content> childSpatialIndex;

        if (bounds instanceof TetrahedralBounds) {
            // Tetrahedral bounds -> use Tetree
            childSpatialIndex = (AbstractSpatialIndex<Key, ID, Content>) new Tetree<ID, Content>(idGenerator);
        } else {
            // Cubic bounds -> use Octree
            childSpatialIndex = (AbstractSpatialIndex<Key, ID, Content>) new Octree<ID, Content>(idGenerator);
        }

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
            .build();

        // Add to forest
        var childId = addTreeInternal(childSpatialIndex, childMetadata);
        var childTree = getTree(childId);

        // Expand bounds
        var aabb = bounds.toAABB();
        childTree.expandGlobalBounds(aabb);

        // Set TreeBounds (polymorphic, type-safe)
        childTree.setTreeBounds(bounds);
        setDensityRegion(childId, aabb);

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
     * Redistribute entities from parent to tetrahedral children.
     *
     * Each entity inside the parent region is held by exactly one child, faces included.
     * Entities outside the parent region are assigned to the nearest centroid.
     *
     * @param parentTree the parent tree
     * @param childTrees the child trees
     * @param childBounds the bounds for each child
     * @param parentRegion the parent density region
     */
    private void redistributeEntitiesTetrahedral(
            TreeNode<Key, ID, Content> parentTree,
            List<TreeNode<Key, ID, Content>> childTrees,
            List<TetrahedralBounds> childBounds,
            DensityRegion<ID> parentRegion) {

        var orphanCount = new AtomicInteger(0);

        for (Map.Entry<ID, Point3f> entry : parentRegion.entityPositions.entrySet()) {
            var entityId = entry.getKey();
            var position = entry.getValue();
            boolean assigned = false;

            for (int i = 0; i < childBounds.size(); i++) {
                if (childBounds.get(i).containsPoint(position.x, position.y, position.z)) {
                    assignEntityToChild(parentTree, entityId, childTrees.get(i));
                    assigned = true;
                    break;
                }
            }

            // Fallback for an entity outside the region: nearest centroid
            if (!assigned) {
                orphanCount.incrementAndGet();
                var nearestIdx = findNearestTetCentroid(position, childBounds);
                var child = childTrees.get(nearestIdx);
                assignEntityToChild(parentTree, entityId, child);
                // the child's tetrahedron does not hold it, so queries must find the child by the position itself
                child.expandGlobalBounds(new EntityBounds(position, position));
            }
        }

        if (orphanCount.get() > 0) {
            log.debug("Assigned {} entities outside the region to the nearest centroid", orphanCount.get());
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
     * Assign an entity to a child tree during redistribution.
     *
     * @param parentTree the parent tree
     * @param entityId the entity ID
     * @param childTree the child tree to assign to
     */
    private void assignEntityToChild(TreeNode<Key, ID, Content> parentTree, ID entityId,
                                     TreeNode<Key, ID, Content> childTree) {
        if (moveEntity(parentTree, entityId, childTree)) {
            trackEntityRemoval(parentTree.getTreeId(), entityId);
        }
    }

    /**
     * Move an entity from one tree's index to another's with all that it carries: its content, box, collision shape and
     * movement history. A move that DSOC has put off is applied first, so that it is not lost. The entity goes where the
     * source index holds it, and the target's global bounds grow to cover its box. Queries of the forest wait while the
     * entity is in neither tree.
     *
     * @return false, having done nothing, when the source does not hold the entity
     */
    private boolean moveEntity(TreeNode<Key, ID, Content> source, ID entityId, TreeNode<Key, ID, Content> target) {
        moves.writeLock().lock();
        try {
            return moveEntityAlone(source, entityId, target);
        } finally {
            moves.writeLock().unlock();
        }
    }

    private boolean moveEntityAlone(TreeNode<Key, ID, Content> source, ID entityId,
                                    TreeNode<Key, ID, Content> target) {
        var from = source.getSpatialIndex();
        from.applyDeferredMoves();
        if (!from.containsEntity(entityId)) {
            return false;
        }
        var position = from.getEntityPosition(entityId);
        var content = from.getEntity(entityId);
        var box = from.getEntityBounds(entityId);
        var shape = from.getCollisionShape(entityId);
        var dynamics = from.getEntityManager().getDynamics(entityId);
        from.removeEntity(entityId);
        betweenTakingAndPlacing.accept(entityId);

        var to = target.getSpatialIndex();
        if (box == null) {
            to.insert(entityId, position, (byte) 0, content);
        } else {
            to.insert(entityId, position, (byte) 0, content, box);
        }
        if (shape != null) {
            to.setCollisionShape(entityId, shape);
            // the shape's own box is not the entity's when the entity was given one after it
            to.getEntityManager().setEntityBounds(entityId, box);
        }
        if (dynamics != null) {
            to.getEntityManager().adoptDynamics(entityId, dynamics);
        }
        if (box != null) {
            target.expandGlobalBounds(box);
        }
        trackEntityInsertion(target.getTreeId(), entityId, position);
        return true;
    }


    /**
     * Simple k-means clustering implementation
     */
    private List<List<Point3f>> performKMeansClustering(List<Point3f> points, int k) {
        // Initialize cluster centers from the points, the same way for the same points
        var centers = new ArrayList<Point3f>(k);
        var random = new Random(points.size());
        
        for (int i = 0; i < k; i++) {
            centers.add(new Point3f(points.get(random.nextInt(points.size()))));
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
            for (var point : points) {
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
            if (tree1 == null) continue;
            
            // Find a suitable merge partner
            for (int j = i + 1; j < lowDensityTrees.size(); j++) {
                if (merged.contains(lowDensityTrees.get(j))) {
                    continue;
                }
                
                var tree2Id = lowDensityTrees.get(j);
                var tree2 = getTree(tree2Id);
                if (tree2 == null) continue;
                
                // Check if trees are adjacent or overlapping
                if (areTreesAdjacent(tree1, tree2)) {
                    mergeTrees(tree1, tree2);
                    merged.add(tree1Id);
                    merged.add(tree2Id);
                    mergeCount.incrementAndGet();
                    break;
                }
            }
        }
    }
    
    /**
     * Create a child tree
     */
    @SuppressWarnings("unchecked")
    private TreeNode<Key, ID, Content> createChildTree(TreeNode<Key, ID, Content> parentTree, 
                                                      EntityBounds bounds, int childIndex) {
        // Determine tree type from parent
        var parentIndex = parentTree.getSpatialIndex();
        AbstractSpatialIndex<Key, ID, Content> childSpatialIndex;
        
        if (parentIndex instanceof Octree) {
            childSpatialIndex = (AbstractSpatialIndex<Key, ID, Content>) new Octree<ID, Content>(idGenerator);
        } else if (parentIndex instanceof Tetree) {
            childSpatialIndex = (AbstractSpatialIndex<Key, ID, Content>) new Tetree<ID, Content>(idGenerator);
        } else {
            throw new IllegalStateException("Unknown spatial index type: " + parentIndex.getClass());
        }
        
        // Create metadata for child
        var parentMetadata = parentTree.getMetadata("metadata");
        // Use simple naming - the hash-based ID will ensure uniqueness
        var childMetadata = TreeMetadata.builder()
            .name("SubTree")
            .clock(clock())
            .treeType(parentMetadata instanceof TreeMetadata ? 
                     ((TreeMetadata)parentMetadata).getTreeType() : TreeMetadata.TreeType.OCTREE)
            .property("parentId", parentTree.getTreeId())
            .property("childIndex", childIndex)
            .property("subdivisionTime", clock().currentTimeMillis())
            .build();
        
        // Add to forest
        var childId = addTreeInternal(childSpatialIndex, childMetadata);
        var childTree = getTree(childId);
        childTree.expandGlobalBounds(bounds);

        var cubicBounds = new CubicBounds(bounds);
        childTree.setTreeBounds(cubicBounds);
        setDensityRegion(childId, bounds);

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
     * Redistribute entities from parent to child trees
     */
    private void redistributeEntities(TreeNode<Key, ID, Content> parentTree,
                                    List<TreeNode<Key, ID, Content>> childTrees,
                                    DensityRegion<ID> parentRegion) {
        log.debug("Redistributing {} entities from parent {} to {} children",
                 parentRegion.entityCount.get(), parentTree.getTreeId(), childTrees.size());
        
        // For each entity in parent, determine which child it belongs to
        var redistributed = 0;
        
        for (Map.Entry<ID, Point3f> entry : parentRegion.entityPositions.entrySet()) {
            var entityId = entry.getKey();
            var position = entry.getValue();
            
            // Find appropriate child tree
            TreeNode<Key, ID, Content> targetChild = null;
            for (var child : childTrees) {
                if (containsPoint(child.getGlobalBounds(), position)) {
                    targetChild = child;
                    break;
                }
            }
            
            if (targetChild != null && moveEntity(parentTree, entityId, targetChild)) {
                trackEntityRemoval(parentTree.getTreeId(), entityId);
                redistributed++;
            }
        }
        
        log.info("Redistributed {} entities from parent {} to children", 
                redistributed, parentTree.getTreeId());
    }
    
    /**
     * Redistribute entities based on k-means clusters
     */
    private void redistributeEntitiesByClusters(TreeNode<Key, ID, Content> parentTree,
                                              Map<Integer, TreeNode<Key, ID, Content>> childOfCluster,
                                              DensityRegion<ID> parentRegion,
                                              List<List<Point3f>> clusters) {
        // Map each position to its cluster
        var positionToCluster = new HashMap<Point3f, Integer>();
        for (int i = 0; i < clusters.size(); i++) {
            for (var pos : clusters.get(i)) {
                positionToCluster.put(pos, i);
            }
        }
        
        // Redistribute based on clustering
        for (Map.Entry<ID, Point3f> entry : parentRegion.entityPositions.entrySet()) {
            var entityId = entry.getKey();
            var position = entry.getValue();
            
            var clusterIndex = positionToCluster.get(position);
            if (clusterIndex != null && moveEntity(parentTree, entityId, childOfCluster.get(clusterIndex))) {
                trackEntityRemoval(parentTree.getTreeId(), entityId);
            }
        }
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
     * Merge two trees into one
     */
    @SuppressWarnings("unchecked")
    private void mergeTrees(TreeNode<Key, ID, Content> tree1, TreeNode<Key, ID, Content> tree2) {
        log.info("Merging trees {} and {}", tree1.getTreeId(), tree2.getTreeId());
        
        // Calculate merged bounds
        var bounds1 = tree1.getGlobalBounds();
        var bounds2 = tree2.getGlobalBounds();
        var mergedBounds = new EntityBounds(
            new Point3f(
                Math.min(bounds1.getMinX(), bounds2.getMinX()),
                Math.min(bounds1.getMinY(), bounds2.getMinY()),
                Math.min(bounds1.getMinZ(), bounds2.getMinZ())
            ),
            new Point3f(
                Math.max(bounds1.getMaxX(), bounds2.getMaxX()),
                Math.max(bounds1.getMaxY(), bounds2.getMaxY()),
                Math.max(bounds1.getMaxZ(), bounds2.getMaxZ())
            )
        );
        
        // Create new merged tree
        AbstractSpatialIndex<Key, ID, Content> mergedIndex;
        if (tree1.getSpatialIndex() instanceof Octree) {
            mergedIndex = (AbstractSpatialIndex<Key, ID, Content>) new Octree<ID, Content>(idGenerator);
        } else {
            mergedIndex = (AbstractSpatialIndex<Key, ID, Content>) new Tetree<ID, Content>(idGenerator);
        }
        
        // Use simple naming - the hash-based ID will ensure uniqueness
        var mergedMetadata = TreeMetadata.builder()
            .name("MergedTree")
            .clock(clock())
            .treeType(tree1.getSpatialIndex() instanceof Octree ? 
                     TreeMetadata.TreeType.OCTREE : TreeMetadata.TreeType.TETREE)
            .property("mergedFrom", Arrays.asList(tree1.getTreeId(), tree2.getTreeId()))
            .property("mergeTime", clock().currentTimeMillis())
            .build();
        
        // Boxes the sources were given make the merged tree's box; without any, it has the box of what it holds
        var givenBox = givenBox(tree1, tree2);

        var mergedId = addTreeInternal(mergedIndex, mergedMetadata);
        var mergedTree = getTree(mergedId);
        mergedTree.expandGlobalBounds(mergedBounds);
        if (givenBox != null) {
            setDensityRegion(mergedId, givenBox);
        }
        
        // Transfer entities from both trees
        transferEntities(tree1, mergedTree);
        transferEntities(tree2, mergedTree);
        
        // Announce the merge (RDR-010 Luciferase-l4p0): the merged tree was created via addTreeInternal
        // (no root TreeAdded), so TreesMerged is the only event that announces it. Listeners
        // (ForestToTumblerBridge) clear the source assignments and assign the merged tree on this event —
        // without it, handleTreesMerged is dead code and source server assignments leak. Emitted BEFORE
        // removeTree so the source trees are still reachable (getTree) for any listener that inspects them.
        emitEvent(new ForestEvent.TreesMerged(clock().currentTimeMillis(), forestId,
                                              Arrays.asList(tree1.getTreeId(), tree2.getTreeId()), mergedId));

        // Remove original trees WITHOUT emitting TreeRemoved — the TreesMerged event above is the single
        // announcement of the sources' removal (RDR-010 Luciferase-juts). Emitting TreeRemoved here too
        // would double-announce (TreesMerged + 2x TreeRemoved) and confuse removal-tracking listeners.
        removeTreeInternal(tree1.getTreeId());
        removeTreeInternal(tree2.getTreeId());

        // Trigger ghost updates after forest repartitioning
        triggerGhostUpdatesAfterRepartitioning(mergedTree.getSpatialIndex());
    }
    
    /** The union of the two trees' boxes if either was given one, else null. */
    private EntityBounds givenBox(TreeNode<Key, ID, Content> tree1, TreeNode<Key, ID, Content> tree2) {
        var region1 = densityRegions.get(tree1.getTreeId());
        var region2 = densityRegions.get(tree2.getTreeId());
        if (region1 == null || region2 == null) {
            return null;
        }
        if (tree1.getTreeBounds() == null && region1.bounds == null && tree2.getTreeBounds() == null
        && region2.bounds == null) {
            return null;
        }
        var box1 = region1.box(tree1);
        var box2 = region2.box(tree2);
        return new EntityBounds(new Point3f(Math.min(box1.getMinX(), box2.getMinX()),
                                            Math.min(box1.getMinY(), box2.getMinY()),
                                            Math.min(box1.getMinZ(), box2.getMinZ())),
                                new Point3f(Math.max(box1.getMaxX(), box2.getMaxX()),
                                            Math.max(box1.getMaxY(), box2.getMaxY()),
                                            Math.max(box1.getMaxZ(), box2.getMaxZ())));
    }

    /**
     * Transfer all entities from source to target tree
     */
    private void transferEntities(TreeNode<Key, ID, Content> source, TreeNode<Key, ID, Content> target) {
        var sourceRegion = densityRegions.get(source.getTreeId());
        if (sourceRegion == null) {
            return;
        }
        
        for (var entityId : sourceRegion.entityPositions.keySet()) {
            moveEntity(source, entityId, target);
        }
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
            totalDensity += densityOf(region);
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
                adaptationExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            adaptationExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
    
    /**
     * Force immediate adaptation check
     */
    public void checkAndAdapt() {
        // Force immediate adaptation check
        checkAdaptationTriggers();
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