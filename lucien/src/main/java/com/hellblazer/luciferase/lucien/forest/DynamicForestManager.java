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

import com.hellblazer.luciferase.common.concurrent.FailureLog;
import com.hellblazer.luciferase.common.concurrent.PeriodicTask;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.MoveGate;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import java.util.concurrent.atomic.AtomicLong;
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
 *       what may be merged: a group a caller passes to {@link #mergeTrees} is allowed or refused as a whole, and a pass
 *       of {@link #checkAndMergeTrees} merges each group they allow, and a part of one they refuse. A plain {@link Forest} refuses
 *       nothing. {@link #removeTree}, which moves a tree's entities into another, is held to two of the rules: a target
 *       with {@link TetrahedralBounds}, or with an index of another kind or settings, is refused</li>
 *   <li>Entity migration during split, merge and removal: every entity the source tree's index holds is moved, with its
 *       content, position, bounds, level and collision shape, and no tree is removed while it still holds one</li>
 *   <li>A split, a merge and a removal hold off writes to the trees they work on from their first check to their
 *       last move: a write to one of those trees, and another split, merge or removal of it, waits until the call
 *       has finished; reads go on, and may see an entity in two trees while it moves. A call made from inside a
 *       write, a split or a merge (a listener), by a thread that holds the index lock of one of the forest's trees,
 *       or from inside an entity manager's write, does not wait: where it would have to, it returns false. The index
 *       of a tree the call takes away takes no more writes, unless another forest holds it. Listeners told while a
 *       call is under way must not wait for another thread that writes to its trees</li>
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
    
    /** The reason last logged for each set of trees the latest pass found refused. */
    private final Map<Set<String>, String> reportedMergeRefusals = new ConcurrentHashMap<>();
    /** The split last refused for each tree the forest still has. */
    private final Map<String, RefusedSplit> reportedSplitRefusals = new ConcurrentHashMap<>();

    /** Why a tree was not split, and how many entities it held then. */
    private record RefusedSplit(String reason, int entityCount) {
    }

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
        // The map alone, so that the forest does not keep the manager
        var refusals = reportedSplitRefusals;
        forest.addTreeRemovalListener(refusals::remove);
        
        // Default strategies
        this.splitStrategy = new EntityCountSplitStrategy<>(DEFAULT_SPLIT_THRESHOLD);
        // The merge cap is the split threshold: a merged tree is never one the split strategy would split again. The
        // default cap used to be 15000 against a split threshold of 10000, so a merge of many small trees could
        // produce a tree that the next pass split.
        // A forest with a lower limit of its own is not offered groups that it would refuse for their size.
        this.mergeStrategy = new UnderutilizedMergeStrategy<>(DEFAULT_MIN_ENTITIES,
                                                              Math.min(DEFAULT_SPLIT_THRESHOLD, forest.mergeCap()));
        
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
     */
    public String addTree(TreeMetadata.TreeType treeType, String name, EntityBounds bounds) {
        return addTree(createTree(treeType), treeType, name, bounds,
                       bounds == null ? null : new CubicBounds(bounds));
    }

    private String addTree(AbstractSpatialIndex<Key, ID, Content> tree, TreeMetadata.TreeType treeType, String name,
                           EntityBounds bounds, CubicBounds treeBounds) {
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
     * <p>
     * On an {@link AdaptiveForest} a target is also held to two of the forest's merge rules: it has no
     * {@link TetrahedralBounds}, and its index is of the same kind and settings as that of the tree being removed. The
     * other merge rules do not hold a removal, which has to put the entities somewhere.
     * Naming a target that fails makes the method return false, whether or not there is anything to move. When none is
     * named, the trees that fail are passed over, and the method returns false if none is left. A plain {@link Forest}
     * refuses no target.
     *
     * @param treeId            the ID of the tree to remove
     * @param targetTreeId      optional target tree for entity migration
     * @return true if the tree was removed
     */
    public boolean removeTree(String treeId, String targetTreeId) {
        // The target whose gate to hold: the named one, or the one picked on the pass before
        var chosen = targetTreeId;
        while (true) {
            var tree = forest.getTree(treeId);
            if (tree == null) {
                log.warn("Tree {} not found for removal", treeId);
                return false;
            }
            var indexes = new ArrayList<AbstractSpatialIndex<Key, ID, Content>>(2);
            indexes.add(tree.getSpatialIndex());
            var picked = chosen == null ? null : forest.getTree(chosen);
            if (picked != null) {
                indexes.add(picked.getSpatialIndex());
            }
            try (var gates = TreeGates.exclusive(indexes, !forest.mustNotWait())) {
                if (gates == null) {
                    log.warn("Tree {} is not removed: it or its target is in use, and this thread must not wait for "
                             + "them: {}", treeId, TreeGates.WHY_NOT_WAIT);
                    return false;
                }
                if (tree.isSubdivided()) {
                    log.warn("Tree {} is not removed: it is split, and its {} children belong to it", treeId,
                             tree.getChildTreeIds().size());
                    return false;
                }
                var named = targetTreeId == null ? null : forest.getTree(targetTreeId);
                if (named != null && inSplitSet(named)) {
                    log.warn("Tree {} is not removed: target {} is split or is a child of a split", treeId,
                             targetTreeId);
                    return false;
                }
                var refusal = named == null ? null : forest.removalRefusal(tree, named);
                if (refusal != null) {
                    log.warn("Tree {} is not removed into {}: {}", treeId, targetTreeId, refusal);
                    return false;
                }

                // Migrate entities if any exist
                var held = tree.getSpatialIndex().entityCount();
                if (held > 0) {
                    var target = targetTreeId;
                    if (target == null) {
                        // A target picked on the pass before is kept while it can still take the entities
                        var kept = chosen == null ? null : forest.getTree(chosen);
                        if (kept == null || inSplitSet(kept) || forest.removalRefusal(tree, kept) != null) {
                            // Select a target tree automatically
                            var otherTrees = forest.getAllTrees().stream()
                                .filter(t -> !t.getTreeId().equals(treeId) && !inSplitSet(t))
                                .collect(Collectors.toList());

                            if (otherTrees.isEmpty()) {
                                log.error("Cannot remove tree {} with entities: no other tree outside a split set can "
                                          + "take them", treeId);
                                return false;
                            }

                            // Choose the tree with the fewest entities among those the forest lets take them
                            var able = otherTrees.stream()
                                .filter(t -> forest.removalRefusal(tree, t) == null)
                                .min(Comparator.comparingInt(TreeNode::getEntityCount));
                            if (able.isEmpty()) {
                                var reasons = otherTrees.stream()
                                    .map(t -> forest.removalRefusal(tree, t))
                                    .distinct()
                                    .collect(Collectors.joining("; "));
                                log.warn("Tree {} is not removed: none of the {} other trees can take its entities: {}",
                                         treeId, otherTrees.size(), reasons);
                                return false;
                            }
                            chosen = able.get().getTreeId();
                            continue;
                        }
                        target = chosen;
                    }

                    if (MoveGate.mustNotWait(indexes)) {
                        log.warn("Tree {} is not removed: {}", treeId, MoveGate.WHY_REFUSED);
                        return false;
                    }
                    log.info("Migrating {} entities from tree {} to {}", held, treeId, target);

                    migrateEntities(treeId, target);

                    var stillThere = tree.getSpatialIndex().entityCount();
                    if (stillThere > 0) {
                        log.error("Tree {} still holds {} entities after migration into {}; it is kept", treeId,
                                  stillThere, target);
                        return false;
                    }
                }

                // Remove the tree
                var removed = forest.removeTree(treeId);
                if (removed) {
                    if (held > 0) {
                        forest.retired(tree, "has been removed from the forest, and its entities moved into another");
                    }
                    log.info("Removed tree {} from forest", treeId);
                }

                return removed;
            }
        }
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
            // Held from the count to the removal: an entity that arrives in between keeps its tree
            try (var gates = TreeGates.exclusive(List.of(tree.getSpatialIndex()), !forest.mustNotWait())) {
                // The index says what the tree holds: the cached count and the entity manager know only some of it
                if (gates != null && !inSplitSet(tree) && tree.getSpatialIndex().entityCount() == 0
                && removeTree(tree.getTreeId(), null)) {
                    removed++;
                    remaining--;
                }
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
     * child of a split, or a tree whose split was refused for its supplier's index and that holds as many entities as it
     * did then.
     *
     * @return number of trees split
     */
    public int checkAndSplitTrees() {
        var splitCount = 0;
        var treesToSplit = forest.getAllTrees().stream()
            .filter(tree -> !inSplitSet(tree))
            .filter(tree -> !refusedAsItStands(tree))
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
     * child of a split.
     *
     * <p>What moves is decided for each group before anything in it moves. A group the forest allows whole is merged
     * whole. Otherwise sources join the target one at a time, each only if the forest allows the group so far together
     * with it, until no other can, and only those are merged; not every part of a refused group is tried. On a plain
     * {@link Forest} the whole group is allowed.
     *
     * <p>When a group leaves a source out, the strategy is asked again in the same pass, offered the trees still in the
     * forest without the targets that left one out, for as long as that offers fewer trees than before. If a target
     * could take none of its group, the strategy is then asked once more, offered every tree still in the forest except
     * the sources such targets refused, so that the target can have another partner. A pass asks the strategy at most
     * one time more than the number of trees it first offered. Tree statistics are refreshed before each offer.
     *
     * <p>A refusal is logged when a pass first meets it for a set of trees, and again if its reason changes, or if a
     * pass in between did not meet it.
     *
     * @return number of merge operations performed
     */
    public int checkAndMergeTrees() {
        var eligible = forest.getAllTrees().stream().filter(tree -> !inSplitSet(tree)).toList();
        var refused = new HashSet<Set<String>>();
        var unwanted = new HashSet<String>();
        var offered = eligible;
        var offeredAgain = false;
        var mergeCount = 0;
        while (true) {
            var turnedDown = new HashSet<String>();
            mergeCount += mergeRound(offered, offeredAgain, refused, turnedDown, unwanted);
            var next = remaining(offered, turnedDown);
            // Each of these rounds offers fewer trees than the one before, so they end
            if (turnedDown.isEmpty() || next.size() < 2 || next.size() >= offered.size()) {
                break;
            }
            offered = next;
            offeredAgain = true;
        }
        var others = remaining(eligible, unwanted);
        if (!unwanted.isEmpty() && others.size() >= 2) {
            mergeCount += mergeRound(others, true, refused, new HashSet<>(), new HashSet<>());
        }
        reportedMergeRefusals.keySet().retainAll(refused);
        return mergeCount;
    }

    /** The trees of these that are still in the forest and not named. */
    private List<TreeNode<Key, ID, Content>> remaining(List<TreeNode<Key, ID, Content>> trees, Set<String> without) {
        return trees.stream()
                    .filter(tree -> !without.contains(tree.getTreeId()) && forest.getTree(tree.getTreeId()) == tree)
                    .toList();
    }

    /**
     * Offer these trees to the strategy and merge what the forest allows of each group it proposes.
     *
     * @param offeredAgain whether to pass over a group whose target is not among the offered trees
     * @param turnedDown   receives the targets that left a source out
     * @param unwanted     receives the sources of each target that could take none
     * @return the number of groups merged
     */
    private int mergeRound(List<TreeNode<Key, ID, Content>> offered, boolean offeredAgain, Set<Set<String>> refused,
                           Set<String> turnedDown, Set<String> unwanted) {
        // A tree's entity count is a cached statistic. The trees a split just created still read 0 until it is
        // refreshed, which makes every one of them underutilized, so the pass that split a tree merged its pieces
        // straight back and the next pass split it again. A round of merges changes counts too.
        forest.refreshAllStatistics();
        var ids = offered.stream().map(TreeNode::getTreeId).collect(Collectors.toSet());
        var mergeCount = 0;
        for (var group : mergeStrategy.findMergeCandidates(offered)) {
            if (offeredAgain && !ids.contains(group.getTargetTreeId())) {
                continue;
            }
            try {
                var allowed = allowedPartOf(group, refused, turnedDown, unwanted);
                if (allowed != null && mergeTrees(allowed, refused)) {
                    mergeCount++;
                }
            } catch (Exception e) {
                operationFailures.incrementAndGet();
                mergeFailures.failed(e, " into tree " + group.getTargetTreeId());
            }
        }
        return mergeCount;
    }

    /**
     * The part of a group that may be merged into its target, decided before anything moves. A source left out is
     * logged, and its target noted.
     *
     * @return the group itself if nothing is left out, null if no source can join the target
     */
    private MergeGroup allowedPartOf(MergeGroup group, Set<Set<String>> refused, Set<String> turnedDown,
                                     Set<String> unwanted) {
        var targetId = group.getTargetTreeId();
        var waiting = new LinkedHashSet<>(group.getTreeIds());
        waiting.remove(targetId);
        if (targetId == null || waiting.isEmpty()) {
            return group;
        }
        var taken = new LinkedHashSet<String>();
        taken.add(targetId);
        // The whole group may be allowed where no part of it is: the box of a part can hold space of the rest
        var whole = new LinkedHashSet<>(taken);
        whole.addAll(waiting);
        if (refusal(whole) == null) {
            return group;
        }
        // One tree can make another reachable, so go round until none joins
        while (waiting.removeIf(id -> refusal(with(taken, id)) == null && taken.add(id))) {
            log.trace("{} trees may be merged into {}", taken.size() - 1, targetId);
        }
        if (waiting.isEmpty()) {
            return group;
        }
        for (var id : waiting) {
            var members = with(taken, id);
            var reason = refusal(members);
            if (reason != null) {
                report(members, List.of(id), targetId, reason, refused);
            }
        }
        turnedDown.add(targetId);
        if (taken.size() == 1) {
            unwanted.addAll(waiting);
            return null;
        }
        return new MergeGroup(new ArrayList<>(taken), targetId);
    }

    private static Set<String> with(Set<String> trees, String another) {
        var all = new LinkedHashSet<>(trees);
        all.add(another);
        return all;
    }

    /** Why these trees, the target first, may not be merged, or null if they may. */
    private String refusal(Collection<String> members) {
        for (var id : members) {
            var tree = forest.getTree(id);
            if (tree != null && inSplitSet(tree)) {
                return "tree " + id + " is split or is a child of a split";
            }
        }
        return forest.mergeRefusal(members);
    }

    /** Log a refusal a pass has met, unless the pass before logged it for the same reason. */
    private void report(Set<String> members, List<String> sourceIds, String targetId, String reason,
                        Set<Set<String>> refused) {
        var key = Set.copyOf(members);
        refused.add(key);
        if (!reason.equals(reportedMergeRefusals.put(key, reason))) {
            log.warn("Trees {} are not merged into {}: {}", sourceIds, targetId, reason);
        }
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
     * <p>Each new tree's index comes from the supplier this manager was built with, and is held to what an
     * {@link ForestIndexFactory} is held to: new, empty, in no forest, of the class of the index being split, with its
     * node capacity, maximum depth, spanning policy and, for a {@code Prism}, world size. It is then given the other
     * settings of the index being split ({@link AbstractSpatialIndex#adoptSettings}). When one does not meet this, the
     * tree is not split, nothing changes, the method returns false and the reason is logged once. A supplier or a
     * {@code differingSetting} that throws refuses the split the same way; a {@code VirtualMachineError} is not caught.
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
        if (MoveGate.mustNotWait(List.of(tree.getSpatialIndex()))) {
            log.warn("Tree {} is not split: {}", treeId, MoveGate.WHY_REFUSED);
            return false;
        }
        try (var gates = TreeGates.exclusive(List.of(tree.getSpatialIndex()), !forest.mustNotWait())) {
            if (gates == null) {
                log.warn("Tree {} is not split: it is in use, and this thread must not wait for it: {}", treeId,
                         TreeGates.WHY_NOT_WAIT);
                return false;
            }
            // Another split, a merge or a removal may have got there while this waited
            if (forest.getTree(treeId) != tree || inSplitSet(tree)) {
                log.warn("Tree {} is not split: it has been split or removed", treeId);
                return false;
            }
            // Create split specifications
            var splits = splitStrategy.createSplits(tree);
            if (splits.isEmpty()) {
                log.warn("No splits created for tree {}", treeId);
                return false;
            }
            
            var metadata = tree.getMetadata("metadata");
            var treeType = metadata instanceof TreeMetadata treeMetadata ? treeMetadata.getTreeType()
                                                                         : TreeMetadata.TreeType.OCTREE;
            // Every index is made and checked before the first new tree is added
            var indexes = splitIndexes(tree, treeType, splits.size());
            if (indexes == null) {
                return false;
            }
            log.info("Splitting tree {} with {} entities", treeId, tree.getEntityCount());

            // Create new trees
            var newTreeIds = new ArrayList<String>();
            // Held before any of them is in the forest, so nothing writes to a new tree until the split is over
            indexes.forEach(gates::add);
            for (var i = 0; i < splits.size(); i++) {
                var split = splits.get(i);
                var newTreeId = addTree(indexes.get(i), treeType, split.getName(), split.getBounds(),
                                        split.getBounds() == null ? null : new CubicBounds(split.getBounds()));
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
                incomplete(splitFailures, "split of tree " + treeId,
                           "Split of tree " + treeId + " incomplete: " + remaining + " entities stay in it, "
                           + migratedCount + " moved into " + newTreeIds.size()
                           + " new trees; the original tree and the new trees are kept");
                return false;
            }
            removeTree(treeId, null);
            forest.retired(tree, "was split into trees " + newTreeIds);
            
            // Record statistics
            getOrCreateStats(treeId).recordSplit(migratedCount);
            
            log.info("Successfully split tree {} into {} new trees, migrated {} entities",
                    treeId, newTreeIds.size(), migratedCount);
            splitFailures.succeeded();
            moveFailures.succeeded();
            
            return true;
            
        } catch (Exception e) {
            operationFailures.incrementAndGet();
            splitFailures.failed(e, " for tree " + treeId);
            return false;
        }
    }
    
    /**
     * The supplier's indexes for the pieces of a split of the tree, given its settings, or null if one cannot be used.
     * That is recorded against the tree, and logged unless it was the last thing logged of it.
     */
    private List<AbstractSpatialIndex<Key, ID, Content>> splitIndexes(TreeNode<Key, ID, Content> tree,
                                                                      TreeMetadata.TreeType treeType, int count) {
        var original = tree.getSpatialIndex();
        var indexes = new ArrayList<AbstractSpatialIndex<Key, ID, Content>>(count);
        for (var i = 0; i < count; i++) {
            AbstractSpatialIndex<Key, ID, Content> index = null;
            String fault;
            Throwable thrown = null;
            try {
                index = createTree(treeType);
                fault = AdaptiveForest.prepare(forest, original, index, ForestIndexFactory.Kind.SAME_AS_SOURCE,
                                               indexes);
            } catch (VirtualMachineError e) {
                throw e;
            } catch (Throwable e) {
                // The class and not the message, which may differ at each attempt
                fault = "making it threw " + e.getClass().getName();
                thrown = e;
            }
            if (fault != null) {
                var reason = "Tree " + tree.getTreeId() + " is not split: the tree supplier made no usable index for "
                + "one of kind " + original.getClass().getName() + ": " + fault;
                var previous = reportedSplitRefusals.put(tree.getTreeId(),
                                                         new RefusedSplit(reason, original.entityCount()));
                if (previous == null || !previous.reason().equals(reason)) {
                    log.warn(reason, thrown);
                }
                return null;
            }
            indexes.add(index);
        }
        reportedSplitRefusals.remove(tree.getTreeId());
        return indexes;
    }

    /** Whether a split of the tree has been refused and it holds as many entities as it did then. */
    private boolean refusedAsItStands(TreeNode<Key, ID, Content> tree) {
        var refused = reportedSplitRefusals.get(tree.getTreeId());
        return refused != null && refused.entityCount() == tree.getSpatialIndex().entityCount();
    }

    /**
     * Merge multiple trees into one.
     *
     * <p>Each entity a source tree's index holds is copied into the target tree and then taken out of the source. When
     * the copy fails, the target already holding that entity ID included, the entity stays where it was.
     *
     * <p>A group that names a split tree or a child of a split, as one of its trees or as its target, is refused: those
     * merge only as a complete set into their parent, which is the forest's own merge.
     *
     * <p>The forest may refuse the group. A plain {@link Forest} refuses none. An {@link AdaptiveForest} holds the
     * group to the rules of its own pairwise merge, taken over all its trees, the target included, and allows or refuses
     * it as a whole: every tree it names is in the forest; none has {@link TetrahedralBounds}; each is reached from the
     * target through trees of the group whose regions overlap or touch; their indexes are of one kind and settings and
     * no two hold the same entity; together they hold at most half of {@code maxEntitiesPerTree}; and the box around
     * them holds no space of a tree outside the group. A refused group changes nothing, and the reason is logged.
     *
     * <p>An allowed group can still fail partway, and the method then returns false. A source tree is removed only when
     * it holds no entity any more: one that still holds an entity stays in the forest with it, and the entities already
     * moved stay in the target. A tree of the group that goes from the forest before its turn is not moved. The
     * statistics of a removed source tree count the entities that moved out of it.
     *
     * <p>Every tree of the group is held over the whole call, so no other thread writes to one, splits one or removes
     * one between the check and the end of the move. A listener told of a move on the merging thread is not held off:
     * if it removes the target, or splits a source, what had not moved stays where it was, the copies of what a split
     * source or a tree below it holds are taken out of the target again, and the method returns false. If an
     * {@link Error} escapes the move, no copy is taken back.
     *
     * @param mergeGroup the group of trees to merge
     * @return true if every source tree was emptied into the target and removed
     */
    public boolean mergeTrees(MergeGroup mergeGroup) {
        return mergeTrees(mergeGroup, null);
    }

    /** @param refused the sets of trees the pass under way has found refused, or null for a caller's own merge */
    private boolean mergeTrees(MergeGroup mergeGroup, Set<Set<String>> refused) {
        var targetId = mergeGroup.getTargetTreeId();
        var sourceIds = mergeGroup.getTreeIds().stream()
            .filter(id -> !id.equals(targetId))
            .distinct()
            .collect(Collectors.toList());
        
        try {
            // The target first, and each tree once; a group need not list its target among its trees
            var members = new LinkedHashSet<String>();
            if (targetId != null) {
                members.add(targetId);
            }
            members.addAll(sourceIds);
            // Noted before the check, so that a tree which goes during it or after it is known to have gone
            var present = members.stream().filter(id -> forest.getTree(id) != null).collect(Collectors.toSet());
            var indexes = present.stream()
                                 .map(forest::getTree)
                                 .filter(Objects::nonNull)
                                 .map(TreeNode::getSpatialIndex)
                                 .toList();
            // Held from the check to the last move
            if (MoveGate.mustNotWait(indexes)) {
                log.warn("Trees {} are not merged into {}: {}", sourceIds, targetId, MoveGate.WHY_REFUSED);
                return false;
            }
            try (var gates = TreeGates.exclusive(indexes, !forest.mustNotWait())) {
                if (gates == null) {
                    log.warn("Trees {} are not merged into {}: one of them is in use, and this thread must not wait "
                             + "for it: {}", sourceIds, targetId, TreeGates.WHY_NOT_WAIT);
                    return false;
                }
                var reason = refusal(members);
                if (reason != null) {
                    if (refused == null) {
                        log.warn("Trees {} are not merged into {}: {}", sourceIds, targetId, reason);
                    } else {
                        report(members, sourceIds, targetId, reason, refused);
                    }
                    return false;
                }
                log.info("Merging {} trees into tree {}", sourceIds.size(), targetId);
                var migratedCount = 0;
                var complete = true;
            
                for (var sourceId : sourceIds) {
                    if (hasGone(present, sourceId) || hasGone(present, targetId)) {
                        complete = false;
                        incomplete(mergeFailures, "tree " + sourceId + " left out of " + targetId,
                                   "Tree " + sourceId + " is not merged into " + targetId
                                   + ": one of them has left the forest");
                        continue;
                    }
                    var source = forest.getTree(sourceId);
                    var target = forest.getTree(targetId);
                    var moved = migrateEntities(sourceId, targetId);
                    var stillThere = source == null ? 0 : source.getSpatialIndex().entityCount();
                
                    // Remove source tree. This merges into a PRE-EXISTING targetId (entities migrated above),
                    // so — unlike AdaptiveForest.mergeTrees which creates a NEW merged tree — the correct event
                    // is TreeRemoved per source (emitted by AdaptiveForest.removeTree, RDR-010 Luciferase-juts),
                    // NOT TreesMerged. The target keeps its own server assignment; the gone sources are cleared.
                    // Do NOT "fix" this to emit TreesMerged: handleTreesMerged would reassign the live target to
                    // a new server, corrupting its assignment.
                    // The forest refuses to remove a source it has split since the move began.
                    if (stillThere == 0 && (source == null || forest.removeTree(sourceId))) {
                        if (source != null) {
                            forest.retired(source, "was merged into tree " + targetId);
                        }
                        migratedCount += moved.size();
                        getOrCreateStats(sourceId).recordMerge(moved.size());
                        continue;
                    }
                    complete = false;
                    var takenBack = source != null && target != null && source.isSubdivided()
                                    ? takeBackCopies(source, target, moved) : 0;
                    migratedCount += moved.size() - takenBack;
                    incomplete(mergeFailures, "source " + sourceId + " kept out of " + targetId,
                               "Source tree " + sourceId + " is kept: "
                               + (source == null ? 0 : source.getSpatialIndex().entityCount())
                               + " entities are still in it, " + takenBack + " were taken back out of " + targetId);
                }
            
                // Update target tree statistics
                getOrCreateStats(targetId).recordMerge(migratedCount);
            
                if (!complete) {
                    incomplete(mergeFailures, "merge into " + targetId,
                               "Merge into " + targetId + " incomplete: " + migratedCount
                               + " entities moved; source trees that were not emptied are kept");
                    return false;
                }
                log.info("Successfully merged {} trees into {}, migrated {} entities",
                        sourceIds.size(), targetId, migratedCount);
                mergeFailures.succeeded();
                moveFailures.succeeded();
            
                return true;
            }

        } catch (Exception e) {
            operationFailures.incrementAndGet();
            mergeFailures.failed(e, " into tree " + targetId);
            return false;
        }
    }

    /** Whether a tree that was in the forest when a merge began is in it no longer. */
    private boolean hasGone(Set<String> present, String treeId) {
        return present.contains(treeId) && forest.getTree(treeId) == null;
    }

    /**
     * A source split while its entities were moving has had some of them copied to its children that the move copied to
     * the target too. Take out of the target each one that the source or a tree below it holds; one that had left the
     * source before the split is held only by the target, and stays.
     *
     * @return how many were taken out
     */
    private int takeBackCopies(TreeNode<Key, ID, Content> source, TreeNode<Key, ID, Content> target, List<ID> moved) {
        var branch = new ArrayList<TreeNode<Key, ID, Content>>();
        branch.add(source);
        for (var i = 0; i < branch.size(); i++) {
            for (var childId : branch.get(i).getChildTreeIds()) {
                var child = forest.getTree(childId);
                if (child != null) {
                    branch.add(child);
                }
            }
        }
        var takenBack = 0;
        for (var entityId : moved) {
            var holder = branch.stream().filter(tree -> tree.getSpatialIndex().containsEntity(entityId)).findFirst();
            if (holder.isPresent()) {
                releaseHeld(target, entityId, holder.get().getTreeId());
                takenBack++;
            }
        }
        return takenBack;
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
        
        scheduler.scheduleAtFixedRate(
            new PeriodicTask("Auto-management", log, () -> clock.currentTimeMillis(), this::performAutoManagement),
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
    
    /** How many trees have a refused split recorded against them. */
    int refusedSplitCount() {
        return reportedSplitRefusals.size();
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
    
    /** Move every entity the source tree's index holds into the target. @return the ones that moved */
    private List<ID> migrateEntities(String sourceTreeId, String targetTreeId) {
        var sourceTree = forest.getTree(sourceTreeId);
        var targetTree = forest.getTree(targetTreeId);
        
        if (sourceTree == null || targetTree == null) {
            log.error("Cannot migrate: source or target tree not found");
            return List.of();
        }
        
        var source = sourceTree.getSpatialIndex();
        // A move DSOC has deferred is not yet in the index: the target is filled from the index
        source.applyDeferredMoves();
        var moved = new ArrayList<ID>();
        for (var entry : source.getEntitiesWithPositions().entrySet()) {
            if (moveEntity(entry.getKey(), entry.getValue(), sourceTree, targetTree)) {
                moved.add(entry.getKey());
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
            moveFailures.failedWithout("entity " + entityId + " held elsewhere, in " + sourceTree.getTreeId(),
                                       "Entity " + entityId + " stays in tree " + sourceTree.getTreeId() + ": tree "
                                       + targetTree.getTreeId() + " already holds that ID");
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
        // A target removed while it was being filled took the copy with it
        if (forest.getTree(targetTree.getTreeId()) != targetTree) {
            moveFailures.failedWithout("entity " + entityId + " lost its target, in " + sourceTree.getTreeId(),
                                       "Entity " + entityId + " stays in tree " + sourceTree.getTreeId() + ": tree "
                                       + targetTree.getTreeId() + " has left the forest");
            return false;
        }
        releaseHeld(sourceTree, entityId, targetTree.getTreeId());
        return true;
    }

    /**
     * Take an entity that has been copied on out of its old tree, with no query of the forest running, so that none
     * passes the new tree before the copy is in it and reaches the old one after the entity has left. A removal, a split
     * or a merge refuses a thread that must not wait before it changes anything, so this one waits.
     */
    private void releaseHeld(TreeNode<Key, ID, Content> from, ID entityId, String toTreeId) {
        forest.announceMove(from, entityId, toTreeId);
        try (var hold = Objects.requireNonNull(MoveGate.hold(List.of(from.getSpatialIndex())), MoveGate.WHY_REFUSED)) {
            forest.release(from, entityId, toTreeId);
        }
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
    
    /** What an auto-management pass that fails puts in the log. */
    private final FailureLog autoManagementFailures = FailureLog.oncePerInterval("Auto-management", log,
                                                                                 this::nowMillis);

    private long nowMillis() {
        return clock.currentTimeMillis();
    }

    /** What a split or a merge that fails puts in the log, and how many have failed. */
    private final FailureLog splitFailures     = FailureLog.oncePerInterval("Split", log, this::nowMillis);
    private final FailureLog mergeFailures     = FailureLog.oncePerInterval("Merge", log, this::nowMillis);
    private final FailureLog moveFailures      = FailureLog.oncePerInterval("Entity move", log, this::nowMillis);
    private final AtomicLong operationFailures = new AtomicLong();

    /** A split or a merge that could not finish, with nothing thrown. It counts against the pass as an exception does. */
    private void incomplete(FailureLog failures, String which, String line) {
        operationFailures.incrementAndGet();
        failures.failedWithout(which, line);
    }

    private void performAutoManagement() {
        if (!autoManagementEnabled) {
            return;
        }
        var failuresBefore = operationFailures.get();
        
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
            if (operationFailures.get() == failuresBefore) {
                splitFailures.succeeded();
                mergeFailures.succeeded();
                moveFailures.succeeded();
            }
            autoManagementFailures.succeeded();
        } catch (Exception e) {
            autoManagementFailures.failed(e);
        }
    }
}