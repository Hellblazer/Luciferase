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
 *   <li>The sets a split made are left to the forest: on a forest that splits trees in place, such as an
 *       {@link AdaptiveForest}, this manager does not merge a split tree or a child of one, as a source or as the
 *       target, does not split either, whatever the strategies pick, and does not move another tree's entities into
 *       either. It does not remove a split tree while it has children. {@link #removeTree} still removes a child the
 *       caller names, moving its entities to a tree outside every split set; if the child holds entities and there is
 *       no such tree, it is kept and the method returns false. A removed child's set is not merged back</li>
 *   <li>On an {@link AdaptiveForest} the merge strategy picks the candidates and the forest's own merge rules decide
 *       whether each group may be merged, whole or not at all ({@link #mergeTrees}). A plain {@link Forest} refuses
 *       none. {@link #removeTree}, which moves a tree's entities into another, is not held to them</li>
 *   <li>Entity migration during split, merge and removal: every entity the source tree's index holds is moved, with its
 *       content, position, bounds, level and collision shape, and no tree is removed while it still holds one. That
 *       holds only while nothing else writes to the tree: the operations lock no tree against other writers</li>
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
    private final Supplier<AbstractSpatialIndex<Key, ID, Content>> treeFactory;
    
    // Strategies
    private volatile SplitStrategy<Key, ID, Content> splitStrategy;
    private volatile MergeStrategy<Key, ID, Content> mergeStrategy;
    private final Clock clock;
    
    // Monitoring and control
    private final ScheduledExecutorService scheduler;
    private volatile boolean autoManagementEnabled;
    private volatile long checkIntervalMs;
    
    /** The groups whose refusal by the forest an automatic pass has logged. */
    private final Set<Set<String>> reportedMergeRefusals = ConcurrentHashMap.newKeySet();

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
     * @param entityManager only checked to be non-null: every entity manager of the forest follows the entities this
     *                      manager moves, this one or not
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
     * @param entityManager only checked to be non-null: every entity manager of the forest follows the entities this
     *                      manager moves, this one or not
     * @param treeFactory   factory for creating new trees
     * @param clock         time source for tree creation and operation statistics
     */
    public DynamicForestManager(Forest<Key, ID, Content> forest,
                               ForestEntityManager<Key, ID, Content> entityManager,
                               Supplier<AbstractSpatialIndex<Key, ID, Content>> treeFactory, Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
        this.forest = Objects.requireNonNull(forest);
        Objects.requireNonNull(entityManager);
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
     * Remove a tree from the forest, migrating its entities. An entity the target tree does not take stays in this
     * tree, and a tree that still holds an entity is kept (the method returns false).
     * <p>
     * A split tree is not removed while it has children: the method returns false. To remove one, remove its children
     * first; when the last has gone the tree is a leaf again and can be removed. A child of a split can be removed; its
     * set is then incomplete, and is not merged back.
     * <p>
     * A split tree or a child of one does not receive entities: naming one as the target makes the method return false,
     * whether or not there is anything to move, and none is chosen when no target is named, so a tree that holds
     * entities is kept, and the method returns false, when every other tree is in a split set.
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
        if (tree.isSubdivided()) {
            log.warn("Tree {} is not removed: it is split, and its {} children belong to it", treeId,
                     tree.getChildTreeIds().size());
            return false;
        }
        var named = targetTreeId == null ? null : forest.getTree(targetTreeId);
        if (named != null && inSplitSet(named)) {
            log.warn("Tree {} is not removed: target {} is split or is a child of a split", treeId, targetTreeId);
            return false;
        }
        
        // Migrate entities if any exist
        var held = tree.getSpatialIndex().entityCount();
        if (held > 0) {
            if (targetTreeId == null) {
                // Select a target tree automatically
                var otherTrees = forest.getAllTrees().stream()
                    .filter(t -> !t.getTreeId().equals(treeId) && !inSplitSet(t))
                    .collect(Collectors.toList());
                
                if (otherTrees.isEmpty()) {
                    log.error("Cannot remove tree {} with entities: no other tree outside a split set can take them",
                              treeId);
                    return false;
                }
                
                // Choose tree with fewest entities
                targetTreeId = otherTrees.stream()
                    .min(Comparator.comparingInt(TreeNode::getEntityCount))
                    .map(TreeNode::getTreeId)
                    .orElse(null);
            }
            
            log.info("Migrating {} entities from tree {} to {}", held, treeId, targetTreeId);
            
            migrateEntities(treeId, targetTreeId);
            
            var stillThere = tree.getSpatialIndex().entityCount();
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
     * Remove every tree that holds no entities, keeping at least one tree. A split tree and the children of a split are
     * left, empty or not: the forest's merge of the whole set is what reclaims them.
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
            // The index says what the tree holds: the cached count and the entity manager know only some of it
            if (!inSplitSet(tree) && tree.getSpatialIndex().entityCount() == 0 && removeTree(tree.getTreeId(), null)) {
                removed++;
                remaining--;
            }
        }
        return removed;
    }

    /** Whether a split made the tree a parent or a child: the forest's own merge is what may put such trees together. */
    private static boolean inSplitSet(TreeNode<?, ?, ?> tree) {
        return tree.isSubdivided() || tree.getParentTreeId() != null;
    }

    /**
     * Check for and execute tree splits based on the current strategy. The strategy is not offered a split tree or a
     * child of a split.
     *
     * @return number of trees split
     */
    public int checkAndSplitTrees() {
        var splitCount = 0;
        var treesToSplit = forest.getAllTrees().stream()
            .filter(tree -> !inSplitSet(tree))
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
     * Check for and execute tree merges based on the current strategy. The strategy is not offered a split tree or a
     * child of a split. A group it picks is merged only if the forest allows it, as {@link #mergeTrees} says; a
     * refusal is logged the first time a pass meets that set of trees.
     *
     * @return number of merge operations performed
     */
    public int checkAndMergeTrees() {
        // A tree's entity count is a cached statistic. The trees a split just created still read 0 until it is
        // refreshed, which makes every one of them underutilized, so the pass that split a tree merged its pieces
        // straight back and the next pass split it again.
        forest.refreshAllStatistics();
        var candidates = forest.getAllTrees().stream().filter(tree -> !inSplitSet(tree)).toList();
        var mergeGroups = mergeStrategy.findMergeCandidates(candidates);
        var mergeCount = 0;
        // Tree ids are not reused: what was said of a set that has lost a tree is of no further use
        reportedMergeRefusals.removeIf(set -> set.stream().anyMatch(id -> forest.getTree(id) == null));
        
        for (var group : mergeGroups) {
            if (mergeTrees(group, true)) {
                mergeCount++;
            }
        }
        
        return mergeCount;
    }
    
    /**
     * Split a tree into multiple trees.
     *
     * <p>Each entity the tree's index holds is copied into the new tree that fits its position and then taken out of the
     * tree being split. When the copy fails, the entity stays where it was.
     *
     * <p>State after a failure: the tree being split is removed only when it holds no entity any more. When some
     * entity could not move, the method returns false, keeps the tree being split, and keeps the new trees with the
     * entities already moved into them. Every entity is then in exactly one tree, and the next pass may split the tree
     * again. The statistics count only the entities that moved.
     *
     * <p>Neither a tree that has been split in place nor a child of one is split, and the method returns false: the
     * forest's own split is what subdivides a child.
     *
     * @param tree the tree to split
     * @return true if every entity moved into a new tree and the original tree was removed; false otherwise
     */
    public boolean splitTree(TreeNode<Key, ID, Content> tree) {
        var treeId = tree.getTreeId();
        if (inSplitSet(tree)) {
            log.warn("Tree {} is not split: it is split or is a child of a split, which the forest's own split "
                     + "subdivides", treeId);
            return false;
        }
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
            var source = tree.getSpatialIndex();
            // A move DSOC has deferred is not yet in the index: the new trees are filled from the index
            source.applyDeferredMoves();
            var migratedCount = 0;
            
            for (var entry : source.getEntitiesWithPositions().entrySet()) {
                // Find best matching split
                var bestTree = findBestTreeForPosition(entry.getValue(), newTreeIds);
                if (bestTree != null && moveEntity(entry.getKey(), entry.getValue(), tree, forest.getTree(bestTree))) {
                    migratedCount++;
                }
            }
            
            // The original tree goes only when nothing is left in it
            var remaining = source.entityCount();
            if (remaining > 0) {
                log.error("Split of tree {} incomplete: {} entities stay in it, {} moved into {} new trees; "
                          + "the original tree and the new trees are kept", treeId, remaining, migratedCount,
                          newTreeIds.size());
                return false;
            }
            removeTree(treeId, null);
            
            // Record statistics
            getOrCreateStats(treeId).recordSplit(migratedCount);
            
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
     * <p>Each entity a source tree's index holds is copied into the target tree and then taken out of the source. When
     * the copy fails, the target already holding that entity ID included, the entity stays where it was.
     *
     * <p>State after a failure: a source tree is removed only when it holds no entity any more. A source tree that
     * still holds an entity stays in the forest with that entity, the entities already moved stay in the target, and
     * the method returns false. The statistics of a source tree count the entities that moved out of it.
     *
     * <p>A group that names a split tree or a child of a split, as one of its trees or as its target, is refused as a
     * whole: those merge only as a complete set into their parent, which is the forest's own merge.
     *
     * <p>The forest may refuse the group. A plain {@link Forest} refuses none. An {@link AdaptiveForest} applies the
     * rules of its own pairwise merge to the group as a whole, its target included, and the group is merged entirely or
     * not at all: every tree it names is in the forest; none has {@link TetrahedralBounds}; each is reached from the
     * target through trees of the group whose regions overlap or touch; their indexes are of one kind and settings and
     * no two hold the same entity; together they hold at most half of {@code maxEntitiesPerTree}; and the box around
     * them holds no space of a tree outside the group. A refused group changes nothing, and the reason is logged.
     *
     * @param mergeGroup the group of trees to merge
     * @return true if every source tree was emptied into the target and removed; false if the group was refused
     */
    public boolean mergeTrees(MergeGroup mergeGroup) {
        return mergeTrees(mergeGroup, false);
    }

    /** @param automatic whether a pass makes this merge, which says why a set of trees is refused only once */
    private boolean mergeTrees(MergeGroup mergeGroup, boolean automatic) {
        var targetId = mergeGroup.getTargetTreeId();
        var sourceIds = mergeGroup.getTreeIds().stream()
            .filter(id -> !id.equals(targetId))
            .collect(Collectors.toList());
        
        // A group need not list its target among its trees
        var named = new ArrayList<>(mergeGroup.getTreeIds());
        if (targetId != null) {
            named.add(targetId);
        }
        for (var id : named) {
            var tree = forest.getTree(id);
            if (tree != null && inSplitSet(tree)) {
                log.warn("Trees {} are not merged into {}: tree {} is split or is a child of a split", sourceIds,
                         targetId, id);
                return false;
            }
        }
        // The target first, and each tree once
        var members = new LinkedHashSet<String>();
        if (targetId != null) {
            members.add(targetId);
        }
        members.addAll(sourceIds);
        var refusal = forest.mergeRefusal(members);
        if (refusal != null) {
            if (!automatic || reportedMergeRefusals.add(Set.copyOf(members))) {
                log.warn("Trees {} are not merged into {}: {}", sourceIds, targetId, refusal);
            }
            return false;
        }
        log.info("Merging {} trees into tree {}", sourceIds.size(), targetId);
        
        try {
            var migratedCount = 0;
            var complete = true;
            
            for (var sourceId : sourceIds) {
                var moved = migrateEntities(sourceId, targetId);
                migratedCount += moved;
                
                var source = forest.getTree(sourceId);
                var stillThere = source == null ? 0 : source.getSpatialIndex().entityCount();
                if (stillThere > 0) {
                    complete = false;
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
                getOrCreateStats(sourceId).recordMerge(moved);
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
    
    /** Move every entity the source tree's index holds into the target. @return how many moved */
    private int migrateEntities(String sourceTreeId, String targetTreeId) {
        var sourceTree = forest.getTree(sourceTreeId);
        var targetTree = forest.getTree(targetTreeId);
        
        if (sourceTree == null || targetTree == null) {
            log.error("Cannot migrate: source or target tree not found");
            return 0;
        }
        
        var source = sourceTree.getSpatialIndex();
        // A move DSOC has deferred is not yet in the index: the target is filled from the index
        source.applyDeferredMoves();
        var moved = 0;
        for (var entry : source.getEntitiesWithPositions().entrySet()) {
            if (moveEntity(entry.getKey(), entry.getValue(), sourceTree, targetTree)) {
                moved++;
            }
        }
        return moved;
    }
    
    /**
     * Move one entity from a source tree to a target tree: copy it, with the forest's own copy, and only then take it
     * out of the source. An entity manager of the forest follows it. A copy that fails is taken out of the target
     * again, an index that stored the entity and then threw from a change listener included.
     *
     * @return false if the entity stays in the source tree
     */
    private boolean moveEntity(ID entityId, Point3f position, TreeNode<Key, ID, Content> sourceTree,
                               TreeNode<Key, ID, Content> targetTree) {
        var target = targetTree.getSpatialIndex();
        if (target.containsEntity(entityId)) {
            log.error("Entity {} stays in tree {}: tree {} already holds that ID", entityId, sourceTree.getTreeId(),
                      targetTree.getTreeId());
            return false;
        }
        var copied = false;
        try {
            forest.copyEntity(sourceTree.getSpatialIndex(), entityId, position, targetTree);
            copied = true;
        } catch (RuntimeException e) {
            log.warn("Tree {} did not take entity {}; it stays in tree {}", targetTree.getTreeId(), entityId,
                     sourceTree.getTreeId(), e);
            return false;
        } finally {
            if (!copied) {
                takeBack(targetTree, entityId);
            }
        }
        forest.release(sourceTree, entityId, targetTree.getTreeId());
        return true;
    }
    
    private void takeBack(TreeNode<Key, ID, Content> tree, ID entityId) {
        if (!tree.getSpatialIndex().containsEntity(entityId)) {
            return;
        }
        try {
            tree.getSpatialIndex().removeEntity(entityId);
        } catch (RuntimeException | Error e) {
            log.warn("A listener failed while entity {} was taken back out of tree {}", entityId, tree.getTreeId(), e);
        }
        forest.entityReleased(tree.getTreeId(), entityId);
    }
    
    /**
     * Entities a split or merge lost.
     *
     * @return an empty list, always
     * @deprecated a move copies an entity before it removes it, so none is lost and this always returns an empty list
     */
    @Deprecated
    public List<LostEntity<ID, Content>> getLostEntities() {
        return List.of();
    }
    
    /**
     * An entity a split or merge lost.
     *
     * @param sourceTreeId the tree the entity was in before the operation
     * @deprecated a move copies an entity before it removes it, so none is lost and {@link #getLostEntities()} always
     *             returns an empty list
     */
    @Deprecated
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