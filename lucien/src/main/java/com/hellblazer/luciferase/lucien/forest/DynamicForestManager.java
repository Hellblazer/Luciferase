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

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Manages dynamic forest operations including tree addition/removal, splitting of overloaded trees,
 * and merging of underutilized trees. This class provides thread-safe operations for maintaining
 * an efficient forest structure as entity distributions change over time.
 *
 * <p>The DynamicForestManager monitors tree utilization and automatically splits trees that
 * exceed their capacity or merges trees that are underutilized. It handles entity migration
 * during these operations to maintain data consistency.
 *
 * <p>Key features:
 * <ul>
 *   <li>Dynamic tree addition and removal at runtime</li>
 *   <li>Automatic tree splitting based on configurable strategies</li>
 *   <li>Tree merging for underutilized trees</li>
 *   <li>A tree without entities is not removed by itself, but it can be merged away: {@link UnderutilizedMergeStrategy}
 *       merges an underutilized tree into an underutilized neighbour or nearby tree, and an empty tree counts as
 *       underutilized;
 *       {@link #removeEmptyTrees()} releases empty trees on request</li>
 *   <li>Entity migration during split/merge operations</li>
 *   <li>Thread-safe concurrent operations</li>
 *   <li>Pluggable split/merge strategies</li>
 *   <li>Performance monitoring and statistics</li>
 * </ul>
 *
 * @param <Key>     The spatial key type (e.g., MortonKey, TetreeKey)
 * @param <ID>      The entity ID type
 * @param <Content> The content type stored with entities
 * @author hal.hildebrand
 */
public class DynamicForestManager<Key extends SpatialKey<Key>, ID extends EntityID, Content> {
    
    private static final Logger log = LoggerFactory.getLogger(DynamicForestManager.class);
    
    /**
     * Interface for tree splitting strategies.
     */
    public interface SplitStrategy<Key extends SpatialKey<Key>, ID extends EntityID, Content> {
        /**
         * Determine if a tree should be split.
         *
         * @param tree the tree to evaluate
         * @return true if the tree should be split
         */
        boolean shouldSplit(TreeNode<Key, ID, Content> tree);
        
        /**
         * Create split specifications for a tree.
         *
         * @param tree the tree to split
         * @return list of split specifications
         */
        List<SplitSpecification> createSplits(TreeNode<Key, ID, Content> tree);
    }
    
    /**
     * Interface for tree merging strategies.
     */
    public interface MergeStrategy<Key extends SpatialKey<Key>, ID extends EntityID, Content> {
        /**
         * Find trees that should be merged.
         *
         * @param trees all trees in the forest
         * @return groups of trees to merge
         */
        List<MergeGroup> findMergeCandidates(List<TreeNode<Key, ID, Content>> trees);
    }
    
    /**
     * Specification for how to split a tree.
     */
    public static class SplitSpecification {
        private final String name;
        private final EntityBounds bounds;
        private final Map<String, Object> metadata;
        
        public SplitSpecification(String name, EntityBounds bounds) {
            this(name, bounds, new HashMap<>());
        }
        
        public SplitSpecification(String name, EntityBounds bounds, Map<String, Object> metadata) {
            this.name = Objects.requireNonNull(name);
            this.bounds = Objects.requireNonNull(bounds);
            this.metadata = new HashMap<>(metadata);
        }
        
        public String getName() {
            return name;
        }
        
        public EntityBounds getBounds() {
            return bounds;
        }
        
        public Map<String, Object> getMetadata() {
            return Collections.unmodifiableMap(metadata);
        }
    }
    
    /**
     * Group of trees to be merged.
     */
    public static class MergeGroup {
        private final List<String> treeIds;
        private final String targetTreeId;
        
        public MergeGroup(List<String> treeIds, String targetTreeId) {
            this.treeIds = new ArrayList<>(treeIds);
            this.targetTreeId = targetTreeId;
        }
        
        public List<String> getTreeIds() {
            return Collections.unmodifiableList(treeIds);
        }
        
        public String getTargetTreeId() {
            return targetTreeId;
        }
    }
    
    /** The entity count above which the default split strategy splits a tree. */
    public static final int DEFAULT_SPLIT_THRESHOLD = 10000;

    /** The entity count under which the default merge strategy treats a tree as underutilized. */
    public static final int DEFAULT_MIN_ENTITIES = 100;

    /**
     * Basic entity count-based split strategy.
     */
    public static class EntityCountSplitStrategy<Key extends SpatialKey<Key>, ID extends EntityID, Content> 
            implements SplitStrategy<Key, ID, Content> {
        
        private final int maxEntitiesPerTree;
        
        public EntityCountSplitStrategy(int maxEntitiesPerTree) {
            if (maxEntitiesPerTree <= 0) {
                throw new IllegalArgumentException("Max entities must be positive");
            }
            this.maxEntitiesPerTree = maxEntitiesPerTree;
        }
        
        @Override
        public boolean shouldSplit(TreeNode<Key, ID, Content> tree) {
            return tree.getEntityCount() > maxEntitiesPerTree;
        }
        
        @Override
        public List<SplitSpecification> createSplits(TreeNode<Key, ID, Content> tree) {
            var bounds = tree.getGlobalBounds();
            if (bounds == null) {
                // No entity bounds yet -> no spatial extent to partition. globalBounds is expanded
                // eagerly on every ForestEntityManager.insert, while entityCount is a lazily-refreshed
                // cached stat; so in normal operation any tree reaching shouldSplit has already had
                // entities inserted (which set globalBounds) and this branch is not hit. Retained as a
                // null-safety barrier for direct/custom strategy callers (Luciferase-drc6r).
                return List.of();
            }
            var min = bounds.getMin();
            var max = bounds.getMax();
            
            // Split into 8 octants
            var midX = (min.x + max.x) / 2.0f;
            var midY = (min.y + max.y) / 2.0f;
            var midZ = (min.z + max.z) / 2.0f;
            
            var splits = new ArrayList<SplitSpecification>();
            
            // Create 8 octant splits
            for (int i = 0; i < 8; i++) {
                var octantMin = new Point3f(
                    (i & 1) == 0 ? min.x : midX,
                    (i & 2) == 0 ? min.y : midY,
                    (i & 4) == 0 ? min.z : midZ
                );
                var octantMax = new Point3f(
                    (i & 1) == 0 ? midX : max.x,
                    (i & 2) == 0 ? midY : max.y,
                    (i & 4) == 0 ? midZ : max.z
                );
                
                var octantBounds = new EntityBounds(octantMin, octantMax);
                var name = tree.getTreeId() + "_octant_" + i;
                splits.add(new SplitSpecification(name, octantBounds));
            }
            
            return splits;
        }
    }
    
    /**
     * Basic underutilization merge strategy. A group is merged only while its total stays within
     * {@code maxMergedTreeEntities}. Keep that cap no greater than the split strategy's threshold, or a merge can
     * create a tree that the next pass splits again.
     */
    public static class UnderutilizedMergeStrategy<Key extends SpatialKey<Key>, ID extends EntityID, Content> 
            implements MergeStrategy<Key, ID, Content> {
        
        private final int minEntitiesPerTree;
        private final double maxMergedTreeEntities;
        
        public UnderutilizedMergeStrategy(int minEntitiesPerTree, double maxMergedTreeEntities) {
            this.minEntitiesPerTree = minEntitiesPerTree;
            this.maxMergedTreeEntities = maxMergedTreeEntities;
        }
        
        @Override
        public List<MergeGroup> findMergeCandidates(List<TreeNode<Key, ID, Content>> trees) {
            var mergeGroups = new ArrayList<MergeGroup>();
            var underutilized = trees.stream()
                .filter(tree -> tree.getEntityCount() < minEntitiesPerTree)
                .collect(Collectors.toList());
            
            if (underutilized.size() < 2) {
                return mergeGroups;
            }
            
            // Simple greedy merging based on spatial proximity
            var processed = new HashSet<String>();
            
            for (var tree1 : underutilized) {
                if (processed.contains(tree1.getTreeId())) {
                    continue;
                }
                
                var group = new ArrayList<String>();
                group.add(tree1.getTreeId());
                var totalEntities = tree1.getEntityCount();
                
                for (var tree2 : underutilized) {
                    if (tree1 == tree2 || processed.contains(tree2.getTreeId())) {
                        continue;
                    }
                    
                    // Check if trees are neighbors or spatially close
                    if (tree1.hasNeighbor(tree2.getTreeId()) || 
                        areSpatiallyClose(tree1, tree2)) {
                        
                        var newTotal = totalEntities + tree2.getEntityCount();
                        if (newTotal <= maxMergedTreeEntities) {
                            group.add(tree2.getTreeId());
                            totalEntities = newTotal;
                        }
                    }
                }
                
                if (group.size() > 1) {
                    processed.addAll(group);
                    // Choose the tree with most entities as target
                    var targetId = group.stream()
                        .max(Comparator.comparingInt(id -> 
                            trees.stream()
                                .filter(t -> t.getTreeId().equals(id))
                                .findFirst()
                                .map(TreeNode::getEntityCount)
                                .orElse(0)))
                        .orElse(group.get(0));
                    
                    mergeGroups.add(new MergeGroup(group, targetId));
                }
            }
            
            return mergeGroups;
        }
        
        private boolean areSpatiallyClose(TreeNode<Key, ID, Content> tree1, 
                                        TreeNode<Key, ID, Content> tree2) {
            var bounds1 = tree1.getGlobalBounds();
            var bounds2 = tree2.getGlobalBounds();

            // An empty tree (no entities) has null globalBounds and thus no spatial extent — it
            // cannot be "spatially close" to anything. Underutilized selection (entityCount < min)
            // includes such empty trees, so this is reachable; without the guard getMin() NPEs and
            // the exception propagates out of checkAndMergeTrees (Luciferase-drc6r).
            if (bounds1 == null || bounds2 == null) {
                return false;
            }

            // Check if bounds overlap or are adjacent
            var min1 = bounds1.getMin();
            var max1 = bounds1.getMax();
            var min2 = bounds2.getMin();
            var max2 = bounds2.getMax();
            
            // Allow small gap for "close" determination
            var gap = 0.1f;
            
            return min1.x <= max2.x + gap && max1.x + gap >= min2.x &&
                   min1.y <= max2.y + gap && max1.y + gap >= min2.y &&
                   min1.z <= max2.z + gap && max1.z + gap >= min2.z;
        }
    }
    
    // Core components
    private final Forest<Key, ID, Content> forest;
    private final ForestEntityManager<Key, ID, Content> entityManager;
    private final Supplier<AbstractSpatialIndex<Key, ID, Content>> treeFactory;
    
    // Strategies
    private volatile SplitStrategy<Key, ID, Content> splitStrategy;
    private volatile MergeStrategy<Key, ID, Content> mergeStrategy;
    private final Clock clock;
    
    // Monitoring and control
    private final ScheduledExecutorService scheduler;
    private final List<LostEntity<ID, Content>> lostEntities = new CopyOnWriteArrayList<>();
    private volatile boolean autoManagementEnabled;
    private volatile long checkIntervalMs;
    
    // Statistics
    private final Map<String, TreeOperationStats> operationStats;
    private final ReadWriteLock statsLock;
    
    /**
     * Statistics for tree operations.
     */
    public static class TreeOperationStats {
        private int splitCount;
        private int mergeCount;
        private long lastSplitTime;
        private long lastMergeTime;
        private int entitiesMigrated;
        private final Clock clock;

        public TreeOperationStats() {
            this(Clock.system());
        }

        /**
         * @param clock time source for the last split and merge times
         */
        public TreeOperationStats(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock cannot be null");
        }
        
        public synchronized void recordSplit(int entitiesMigrated) {
            this.splitCount++;
            this.lastSplitTime = clock.currentTimeMillis();
            this.entitiesMigrated += entitiesMigrated;
        }
        
        public synchronized void recordMerge(int entitiesMigrated) {
            this.mergeCount++;
            this.lastMergeTime = clock.currentTimeMillis();
            this.entitiesMigrated += entitiesMigrated;
        }
        
        public synchronized Map<String, Object> toMap() {
            var map = new HashMap<String, Object>();
            map.put("splitCount", splitCount);
            map.put("mergeCount", mergeCount);
            map.put("lastSplitTime", lastSplitTime);
            map.put("lastMergeTime", lastMergeTime);
            map.put("entitiesMigrated", entitiesMigrated);
            return map;
        }
    }
    
    /**
     * Create a dynamic forest manager.
     *
     * @param forest        the forest to manage
     * @param entityManager the entity manager
     * @param treeFactory   factory for creating new trees
     */
    public DynamicForestManager(Forest<Key, ID, Content> forest,
                               ForestEntityManager<Key, ID, Content> entityManager,
                               Supplier<AbstractSpatialIndex<Key, ID, Content>> treeFactory) {
        this(forest, entityManager, treeFactory, Objects.requireNonNull(forest).clock());
    }

    /**
     * Create a dynamic forest manager with its own time source. The three-argument constructor uses the forest's clock.
     *
     * @param forest        the forest to manage
     * @param entityManager the entity manager
     * @param treeFactory   factory for creating new trees
     * @param clock         time source for tree creation and operation statistics
     */
    public DynamicForestManager(Forest<Key, ID, Content> forest,
                               ForestEntityManager<Key, ID, Content> entityManager,
                               Supplier<AbstractSpatialIndex<Key, ID, Content>> treeFactory, Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
        this.forest = Objects.requireNonNull(forest);
        this.entityManager = Objects.requireNonNull(entityManager);
        this.treeFactory = Objects.requireNonNull(treeFactory);
        
        // Default strategies
        this.splitStrategy = new EntityCountSplitStrategy<>(DEFAULT_SPLIT_THRESHOLD);
        // The merge cap is the split threshold: a merged tree is never one the split strategy would split again. The
        // default cap used to be 15000 against a split threshold of 10000, so a merge of many small trees could
        // produce a tree that the next pass split.
        this.mergeStrategy = new UnderutilizedMergeStrategy<>(DEFAULT_MIN_ENTITIES, DEFAULT_SPLIT_THRESHOLD);
        
        // Monitoring setup
        this.scheduler = new ScheduledThreadPoolExecutor(1);
        this.autoManagementEnabled = false;
        this.checkIntervalMs = 60000; // 1 minute default
        
        // Statistics
        this.operationStats = new ConcurrentHashMap<>();
        this.statsLock = new ReentrantReadWriteLock();
        
        log.info("Created DynamicForestManager for forest with {} trees", forest.getTreeCount());
    }
    
    /**
     * Add a new tree to the forest at runtime.
     *
     * <p><b>Factory caveat (RDR-010 §4c / Luciferase-7poh):</b> the concrete index is produced by the
     * injected {@code treeFactory}, which is homogeneous — {@code treeType} is recorded as metadata and
     * checked against the produced type (a mismatch logs a warning), but it does NOT itself construct a
     * {@code PyramidIndex}. To create a pyramid tree (so it emits {@link RegionShape#PYRAMID}), inject a
     * factory that produces {@code PyramidIndex}, or add it directly via
     * {@code forest.addTree(new PyramidIndex<>(...), metadata)}.
     *
     * @param treeType the type of tree to add
     * @param name     optional name for the tree
     * @param bounds   optional initial bounds, which the tree is added with as its {@link CubicBounds}
     * @return the ID of the newly added tree
     * @throws IllegalArgumentException if the forest is an {@link AdaptiveForest} with the TETRAHEDRAL strategy and the
     *                                  bounds are not a Tetree grid cell; the tree is not added
     */
    public String addTree(TreeMetadata.TreeType treeType, String name, EntityBounds bounds) {
        return addTree(treeType, name, bounds, bounds == null ? null : new CubicBounds(bounds));
    }

    /**
     * The bounds to add a piece of a split tree with: its box, or none if the forest could not make tetrahedra of that
     * box and so would refuse the tree. The box an entity reaches need not be a Tetree grid cell.
     */
    private CubicBounds pieceBounds(String name, EntityBounds bounds) {
        if (bounds == null) {
            return null;
        }
        var cubic = new CubicBounds(bounds);
        return forest instanceof AdaptiveForest<?, ?, ?> adaptive && adaptive.tetSplitRefusal(name, cubic) != null ? null
                                                                                                             : cubic;
    }

    private String addTree(TreeMetadata.TreeType treeType, String name, EntityBounds bounds, CubicBounds treeBounds) {
        var tree = createTree(treeType);
        
        var metadata = TreeMetadata.builder()
            .name(name != null ? name : "dynamic_tree")
            .treeType(treeType)
            .clock(clock)
            .property("dynamic", true)
            .property("initialBounds", treeBounds)
            .build();
        
        var treeId = forest.addTree(tree, metadata);
        
        if (bounds != null) {
            var treeNode = forest.getTree(treeId);
            treeNode.expandGlobalBounds(bounds);
        }
        
        log.info("Added new {} tree '{}' to forest", treeType, treeId);
        return treeId;
    }
    
    /**
     * Remove a tree from the forest, migrating its entities. An entity the target tree does not take goes back into
     * this tree, and a tree that still holds an entity is kept (the method returns false); see
     * {@link #mergeTrees} for the entity that cannot go back either.
     *
     * @param treeId            the ID of the tree to remove
     * @param targetTreeId      optional target tree for entity migration
     * @return true if the tree was removed
     */
    public boolean removeTree(String treeId, String targetTreeId) {
        var tree = forest.getTree(treeId);
        if (tree == null) {
            log.warn("Tree {} not found for removal", treeId);
            return false;
        }
        
        // Migrate entities if any exist
        var entities = entityManager.getEntitiesInTree(treeId);
        if (!entities.isEmpty()) {
            if (targetTreeId == null) {
                // Select a target tree automatically
                var otherTrees = forest.getAllTrees().stream()
                    .filter(t -> !t.getTreeId().equals(treeId))
                    .collect(Collectors.toList());
                
                if (otherTrees.isEmpty()) {
                    log.error("Cannot remove last tree with entities");
                    return false;
                }
                
                // Choose tree with fewest entities
                targetTreeId = otherTrees.stream()
                    .min(Comparator.comparingInt(TreeNode::getEntityCount))
                    .map(TreeNode::getTreeId)
                    .orElse(null);
            }
            
            log.info("Migrating {} entities from tree {} to {}", 
                    entities.size(), treeId, targetTreeId);
            
            migrateEntities(entities, treeId, targetTreeId);
            
            var stillThere = entityManager.getEntitiesInTree(treeId).size();
            if (stillThere > 0) {
                log.error("Tree {} still holds {} entities after migration into {}; it is kept", treeId, stillThere,
                          targetTreeId);
                return false;
            }
        }
        
        // Remove the tree
        var removed = forest.removeTree(treeId);
        if (removed) {
            log.info("Removed tree {} from forest", treeId);
        }
        
        return removed;
    }
    
    /**
     * Remove every tree that holds no entities, keeping at least one tree.
     *
     * <p>Auto-management does not remove an empty tree as such, but it can merge one away. An empty tree is
     * underutilized, and {@link UnderutilizedMergeStrategy} merges an underutilized tree into another underutilized
     * tree that is its neighbour ({@code hasNeighbor}) or whose global bounds are close to its own. A tree created by
     * {@link #addTree} with bounds has those bounds as its global bounds, so it is close to an underutilized tree
     * whose bounds touch them, and the next pass merges it away. A tree created without bounds has no extent, so
     * only a neighbour link can pair it. An empty tree with no such partner among the other underutilized trees
     * stays. A caller that creates many of those calls this method to release them (Luciferase-61exm).
     *
     * @return the number of trees removed
     */
    public int removeEmptyTrees() {
        var trees = forest.getAllTrees();
        var removed = 0;
        var remaining = trees.size();
        for (var tree : trees) {
            if (remaining <= 1) {
                break;
            }
            var treeId = tree.getTreeId();
            if (tree.getEntityCount() == 0 && entityManager.getEntitiesInTree(treeId).isEmpty()
            && removeTree(treeId, null)) {
                removed++;
                remaining--;
            }
        }
        return removed;
    }

    /**
     * Check for and execute tree splits based on the current strategy.
     *
     * @return number of trees split
     */
    public int checkAndSplitTrees() {
        var splitCount = 0;
        var treesToSplit = forest.getAllTrees().stream()
            .filter(splitStrategy::shouldSplit)
            .collect(Collectors.toList());
        
        for (var tree : treesToSplit) {
            if (splitTree(tree)) {
                splitCount++;
            }
        }
        
        return splitCount;
    }
    
    /**
     * Check for and execute tree merges based on the current strategy.
     *
     * @return number of merge operations performed
     */
    public int checkAndMergeTrees() {
        // A tree's entity count is a cached statistic. The trees a split just created still read 0 until it is
        // refreshed, which makes every one of them underutilized, so the pass that split a tree merged its pieces
        // straight back and the next pass split it again.
        forest.refreshAllStatistics();
        var mergeGroups = mergeStrategy.findMergeCandidates(forest.getAllTrees());
        var mergeCount = 0;
        
        for (var group : mergeGroups) {
            if (mergeTrees(group)) {
                mergeCount++;
            }
        }
        
        return mergeCount;
    }
    
    /**
     * Split a tree into multiple trees.
     *
     * <p>Each entity is removed from the tree being split and inserted into the new tree that fits its position. When
     * that insert returns null or throws, the entity is put back into the tree being split. Only if that also fails is
     * the entity declared lost: it is logged at ERROR with its content, position and bounds, and added to
     * {@link #getLostEntities()}.
     *
     * <p>State after a failure: the tree being split is removed only when it holds no entity any more. When some
     * entity could not move (it stays in the tree being split), the method returns false, keeps the tree being split,
     * and keeps the new trees with the entities already moved into them. Every entity is then in exactly one tree, and
     * the next pass may split the tree again. When an entity was lost and nothing else is left in the tree being
     * split, that tree is removed with the new trees kept, and the method returns false. The statistics count only the
     * entities that moved.
     *
     * @param tree the tree to split
     * @return true if every entity moved into a new tree and the original tree was removed; false otherwise
     */
    public boolean splitTree(TreeNode<Key, ID, Content> tree) {
        var treeId = tree.getTreeId();
        log.info("Splitting tree {} with {} entities", treeId, tree.getEntityCount());
        
        try {
            // Create split specifications
            var splits = splitStrategy.createSplits(tree);
            if (splits.isEmpty()) {
                log.warn("No splits created for tree {}", treeId);
                return false;
            }
            
            // Create new trees
            var newTreeIds = new ArrayList<String>();
            for (var split : splits) {
                var metadata = tree.getMetadata("metadata");
                var treeType = TreeMetadata.TreeType.OCTREE;
                if (metadata instanceof TreeMetadata) {
                    treeType = ((TreeMetadata) metadata).getTreeType();
                }
                
                var newTreeId = addTree(treeType, split.getName(), split.getBounds(),
                                        pieceBounds(split.getName(), split.getBounds()));
                newTreeIds.add(newTreeId);
                
                // Set up neighbor relationships
                forest.addNeighborRelationship(treeId, newTreeId);
                for (var otherId : newTreeIds) {
                    if (!otherId.equals(newTreeId)) {
                        forest.addNeighborRelationship(newTreeId, otherId);
                    }
                }
            }
            
            // Migrate entities to appropriate new trees
            var entities = entityManager.getEntitiesInTree(treeId);
            var migratedCount = 0;
            var lostCount = 0;
            
            for (var entityId : entities) {
                try {
                    var position = entityManager.getEntityPosition(entityId);
                    if (position != null) {
                        // Find best matching split
                        var bestTree = findBestTreeForPosition(position, newTreeIds);
                        if (bestTree != null) {
                            // Read content and bounds BEFORE removing the entity: remove() deletes the
                            // entity from the source spatial index, after which getEntity/getEntityBounds
                            // return null and the entity would be re-inserted with null content (silent loss).
                            var content = tree.getSpatialIndex().getEntity(entityId);
                            var bounds = tree.getSpatialIndex().getEntityBounds(entityId);
                            switch (moveEntity(entityId, treeId, bestTree, content, position, bounds)) {
                                case MOVED -> migratedCount++;
                                case LOST -> lostCount++;
                                case KEPT -> { }
                            }
                        }
                    }
                } catch (Exception e) {
                    log.error("Failed to move entity {} out of tree {}", entityId, treeId, e);
                }
            }
            
            // The original tree goes only when nothing is left in it
            var remaining = entityManager.getEntitiesInTree(treeId).size();
            if (remaining > 0) {
                log.error("Split of tree {} incomplete: {} entities stay in it, {} moved into {} new trees; "
                          + "the original tree and the new trees are kept", treeId, remaining, migratedCount,
                          newTreeIds.size());
                return false;
            }
            removeTree(treeId, null);
            
            // Record statistics
            getOrCreateStats(treeId).recordSplit(migratedCount);
            
            if (lostCount > 0) {
                log.error("Split of tree {} lost {} entities (see getLostEntities); the original tree is removed, "
                          + "{} entities moved into {} new trees", treeId, lostCount, migratedCount,
                          newTreeIds.size());
                return false;
            }
            log.info("Successfully split tree {} into {} new trees, migrated {} entities",
                    treeId, newTreeIds.size(), migratedCount);
            
            return true;
            
        } catch (Exception e) {
            log.error("Failed to split tree {}", treeId, e);
            return false;
        }
    }
    
    /**
     * Merge multiple trees into one.
     *
     * <p>Each entity is removed from its source tree and inserted into the target tree. When that insert returns null
     * or throws, the entity is put back into its source tree. Only if that also fails is the entity declared lost: it
     * is logged at ERROR with its content, position and bounds, and added to {@link #getLostEntities()}.
     *
     * <p>State after a failure: a source tree is removed only when it holds no entity any more. A source tree that
     * still holds an entity stays in the forest with that entity, the entities already moved stay in the target, and
     * the method returns false. The statistics of a source tree count the entities that moved out of it. A lost entity
     * is in no tree, and the method returns false too.
     *
     * @param mergeGroup the group of trees to merge
     * @return true if every source tree was emptied into the target and removed, with no entity lost
     */
    public boolean mergeTrees(MergeGroup mergeGroup) {
        var targetId = mergeGroup.getTargetTreeId();
        var sourceIds = mergeGroup.getTreeIds().stream()
            .filter(id -> !id.equals(targetId))
            .collect(Collectors.toList());
        
        log.info("Merging {} trees into tree {}", sourceIds.size(), targetId);
        
        try {
            var migratedCount = 0;
            var complete = true;
            
            for (var sourceId : sourceIds) {
                var outcome = migrateEntities(entityManager.getEntitiesInTree(sourceId), sourceId, targetId);
                migratedCount += outcome.moved();
                
                var stillThere = entityManager.getEntitiesInTree(sourceId).size();
                if (outcome.lost() > 0 || stillThere > 0) {
                    complete = false;
                }
                if (stillThere > 0) {
                    log.error("Source tree {} still holds {} entities after migration into {}; it is kept",
                              sourceId, stillThere, targetId);
                    continue;
                }
                
                // Remove source tree. This merges into a PRE-EXISTING targetId (entities migrated above),
                // so — unlike AdaptiveForest.mergeTrees which creates a NEW merged tree — the correct event
                // is TreeRemoved per source (emitted by AdaptiveForest.removeTree, RDR-010 Luciferase-juts),
                // NOT TreesMerged. The target keeps its own server assignment; the gone sources are cleared.
                // Do NOT "fix" this to emit TreesMerged: handleTreesMerged would reassign the live target to
                // a new server, corrupting its assignment.
                forest.removeTree(sourceId);

                // Record statistics
                getOrCreateStats(sourceId).recordMerge(outcome.moved());
            }
            
            // Update target tree statistics
            getOrCreateStats(targetId).recordMerge(migratedCount);
            
            if (!complete) {
                log.error("Merge into {} incomplete: {} entities moved; source trees that still hold entities are kept",
                          targetId, migratedCount);
                return false;
            }
            log.info("Successfully merged {} trees into {}, migrated {} entities",
                    sourceIds.size(), targetId, migratedCount);
            
            return true;
            
        } catch (Exception e) {
            log.error("Failed to merge trees into {}", targetId, e);
            return false;
        }
    }
    
    /**
     * Set the split strategy.
     *
     * @param strategy the new split strategy
     */
    public void setSplitStrategy(SplitStrategy<Key, ID, Content> strategy) {
        this.splitStrategy = Objects.requireNonNull(strategy);
        log.info("Updated split strategy to {}", strategy.getClass().getSimpleName());
    }
    
    /**
     * Set the merge strategy.
     *
     * @param strategy the new merge strategy
     */
    public void setMergeStrategy(MergeStrategy<Key, ID, Content> strategy) {
        this.mergeStrategy = Objects.requireNonNull(strategy);
        log.info("Updated merge strategy to {}", strategy.getClass().getSimpleName());
    }
    
    /**
     * Enable automatic forest management.
     *
     * @param intervalMs check interval in milliseconds
     */
    public void enableAutoManagement(long intervalMs) {
        if (intervalMs <= 0) {
            throw new IllegalArgumentException("Interval must be positive");
        }
        
        this.checkIntervalMs = intervalMs;
        this.autoManagementEnabled = true;
        
        scheduler.scheduleAtFixedRate(this::performAutoManagement, 
            intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        
        log.info("Enabled auto-management with {}ms interval", intervalMs);
    }
    
    /**
     * Disable automatic forest management.
     */
    public void disableAutoManagement() {
        this.autoManagementEnabled = false;
        scheduler.shutdown();
        log.info("Disabled auto-management");
    }
    
    /**
     * Get operation statistics for all trees.
     *
     * @return map of tree ID to statistics
     */
    public Map<String, Map<String, Object>> getOperationStatistics() {
        statsLock.readLock().lock();
        try {
            var result = new HashMap<String, Map<String, Object>>();
            for (var entry : operationStats.entrySet()) {
                result.put(entry.getKey(), entry.getValue().toMap());
            }
            return result;
        } finally {
            statsLock.readLock().unlock();
        }
    }
    
    /**
     * Shutdown the manager and release resources.
     */
    public void shutdown() {
        disableAutoManagement();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("Dynamic forest manager shutdown complete");
    }
    
    // Helper methods
    
    private AbstractSpatialIndex<Key, ID, Content> createTree(TreeMetadata.TreeType type) {
        var tree = treeFactory.get();
        if (type == TreeMetadata.TreeType.OCTREE && !(tree instanceof Octree)) {
            log.warn("Tree factory produced non-Octree for OCTREE type");
        } else if (type == TreeMetadata.TreeType.TETREE && !(tree instanceof Tetree)) {
            log.warn("Tree factory produced non-Tetree for TETREE type");
        } else if (type == TreeMetadata.TreeType.PYRAMID
                   && !(tree instanceof PyramidIndex)) {
            log.warn("Tree factory produced non-PyramidIndex for PYRAMID type");
        }
        return tree;
    }
    
    private Migration migrateEntities(List<ID> entities, String sourceTreeId, String targetTreeId) {
        var sourceTree = forest.getTree(sourceTreeId);
        var targetTree = forest.getTree(targetTreeId);
        
        if (sourceTree == null || targetTree == null) {
            log.error("Cannot migrate: source or target tree not found");
            return new Migration(0, 0, 0);
        }
        
        var moved = 0;
        var kept = 0;
        var lost = 0;
        var sourceIndex = sourceTree.getSpatialIndex();
        
        for (var entityId : entities) {
            try {
                var position = entityManager.getEntityPosition(entityId);
                var content = sourceIndex.getEntity(entityId);
                var bounds = sourceIndex.getEntityBounds(entityId);
                
                if (position != null) {
                    // Into the target: insert() would hand the entity to the assignment strategy, which spreads it
                    // over the whole forest, including the source trees this merge removes next
                    switch (moveEntity(entityId, sourceTreeId, targetTreeId, content, position, bounds)) {
                        case MOVED -> moved++;
                        case KEPT -> kept++;
                        case LOST -> lost++;
                    }
                }
            } catch (Exception e) {
                log.error("Failed to migrate entity {}", entityId, e);
            }
        }
        
        return new Migration(moved, kept, lost);
    }
    
    /** What became of the entities of one migration: moved to the target, put back in the source, or declared lost. */
    private record Migration(int moved, int kept, int lost) {
    }
    
    private enum Move {
        MOVED, KEPT, LOST
    }
    
    /**
     * Move one entity from a source tree to a target tree. When the target will not take it, the entity goes back into
     * the source tree. When the source will not take it either, the entity is declared lost: logged at ERROR in full
     * and kept in {@link #getLostEntities()}.
     */
    private Move moveEntity(ID entityId, String sourceTreeId, String targetTreeId, Content content, Point3f position,
                            EntityBounds bounds) {
        entityManager.remove(entityId);
        if (tryInsertInto(targetTreeId, entityId, content, position, bounds)) {
            return Move.MOVED;
        }
        if (tryInsertInto(sourceTreeId, entityId, content, position, bounds)) {
            log.warn("Tree {} did not take entity {}; it is back in tree {}", targetTreeId, entityId, sourceTreeId);
            return Move.KEPT;
        }
        log.error("Entity {} declared lost: neither tree {} nor its source tree {} took it. content={} position={} "
                  + "bounds={}", entityId, targetTreeId, sourceTreeId, content, position, bounds);
        lostEntities.add(new LostEntity<>(sourceTreeId, entityId, content, position, bounds));
        return Move.LOST;
    }
    
    private boolean tryInsertInto(String treeId, ID entityId, Content content, Point3f position, EntityBounds bounds) {
        try {
            return entityManager.insertInto(treeId, entityId, content, position, bounds) != null;
        } catch (Exception e) {
            log.warn("Insert of entity {} into tree {} failed", entityId, treeId, e);
            return false;
        }
    }
    
    /**
     * Entities that a split or merge removed from their tree and could not insert anywhere, neither into the target
     * nor back into the source. Each is also logged at ERROR with its content, position and bounds. Such an entity is in
     * no tree, and the caller decides what to do with it.
     *
     * @return a snapshot of the lost entities, oldest first
     */
    public List<LostEntity<ID, Content>> getLostEntities() {
        return List.copyOf(lostEntities);
    }
    
    /**
     * An entity a split or merge lost.
     *
     * @param sourceTreeId the tree the entity was in before the operation
     */
    public record LostEntity<ID, Content>(String sourceTreeId, ID entityId, Content content, Point3f position,
                                          EntityBounds bounds) {
    }
    
    private String findBestTreeForPosition(Point3f position, List<String> treeIds) {
        var bestTree = (String) null;
        var bestScore = Double.MAX_VALUE;
        
        for (var treeId : treeIds) {
            var tree = forest.getTree(treeId);
            if (tree != null) {
                var bounds = tree.getGlobalBounds();
                // Defensive null guard for consistency with the merge/split paths (Luciferase-drc6r).
                // Not currently reachable — the sole caller (splitTree) passes octant trees whose
                // bounds come from SplitSpecification (non-null by construction) — but a future caller
                // passing a null-bounds tree would otherwise NPE inside containsPoint.
                if (bounds != null && containsPoint(bounds, position)) {
                    // Prefer trees that tightly contain the position
                    var score = calculateContainmentScore(bounds, position);
                    if (score < bestScore) {
                        bestScore = score;
                        bestTree = treeId;
                    }
                }
            }
        }
        
        // If no tree contains the position, choose closest
        if (bestTree == null && !treeIds.isEmpty()) {
            bestTree = treeIds.get(0);
        }
        
        return bestTree;
    }
    
    private boolean containsPoint(EntityBounds bounds, Point3f point) {
        var min = bounds.getMin();
        var max = bounds.getMax();
        return point.x >= min.x && point.x <= max.x &&
               point.y >= min.y && point.y <= max.y &&
               point.z >= min.z && point.z <= max.z;
    }
    
    private double calculateContainmentScore(EntityBounds bounds, Point3f point) {
        var min = bounds.getMin();
        var max = bounds.getMax();
        var volume = (max.x - min.x) * (max.y - min.y) * (max.z - min.z);
        return volume;
    }
    
    private TreeOperationStats getOrCreateStats(String treeId) {
        statsLock.writeLock().lock();
        try {
            return operationStats.computeIfAbsent(treeId, k -> new TreeOperationStats(clock));
        } finally {
            statsLock.writeLock().unlock();
        }
    }
    
    private void performAutoManagement() {
        if (!autoManagementEnabled) {
            return;
        }
        
        try {
            log.debug("Performing automatic forest management check");
            
            // Refresh statistics
            forest.refreshAllStatistics();
            
            // Check for splits
            var splitCount = checkAndSplitTrees();
            if (splitCount > 0) {
                log.info("Auto-management split {} trees", splitCount);
            }
            
            // Check for merges
            var mergeCount = checkAndMergeTrees();
            if (mergeCount > 0) {
                log.info("Auto-management merged {} tree groups", mergeCount);
            }
            
        } catch (Exception e) {
            log.error("Error during auto-management", e);
        }
    }
}