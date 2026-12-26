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

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.tetree.Tetree;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A hierarchical forest that manages trees at multiple levels of detail.
 * This implementation provides automatic level-of-detail management,
 * hierarchical query optimization, and multi-level query routing.
 * 
 * Key features:
 * - Multiple levels of spatial detail (coarse to fine)
 * - Automatic entity promotion/demotion between levels
 * - Level-of-detail queries based on camera distance
 * - Hierarchical query optimization
 * - Cross-level entity consistency
 * 
 * @param <Key> The spatial key type
 * @param <ID> The entity ID type
 * @param <Content> The entity content type
 */
public class HierarchicalForest<Key extends SpatialKey<Key>, ID extends EntityID, Content> 
    extends Forest<Key, ID, Content> {
    
    private static final Logger log = LoggerFactory.getLogger(HierarchicalForest.class);
    
    /**
     * Configuration for hierarchical forest
     */
    public static class HierarchyConfig {
        private final int maxLevels;
        private final float[] levelDistances;
        private final int[] maxEntitiesPerLevel;
        private final boolean autoLevelManagement;
        private final float levelTransitionHysteresis;
        private final LevelSelectionStrategy levelStrategy;
        
        public enum LevelSelectionStrategy {
            DISTANCE_BASED,     // Select level based on viewer distance
            DENSITY_BASED,      // Select level based on entity density
            IMPORTANCE_BASED,   // Select level based on entity importance
            HYBRID             // Combine multiple strategies
        }
        
        private HierarchyConfig(Builder builder) {
            this.maxLevels = builder.maxLevels;
            this.levelDistances = builder.levelDistances;
            this.maxEntitiesPerLevel = builder.maxEntitiesPerLevel;
            this.autoLevelManagement = builder.autoLevelManagement;
            this.levelTransitionHysteresis = builder.levelTransitionHysteresis;
            this.levelStrategy = builder.levelStrategy;
        }
        
        public static Builder builder() {
            return new Builder();
        }
        
        public static class Builder {
            private int maxLevels = 3;
            private float[] levelDistances = {100.0f, 500.0f, 2000.0f};
            private int[] maxEntitiesPerLevel = {1000, 5000, 20000};
            private boolean autoLevelManagement = true;
            private float levelTransitionHysteresis = 0.1f;
            private LevelSelectionStrategy levelStrategy = LevelSelectionStrategy.DISTANCE_BASED;
            
            public Builder maxLevels(int levels) {
                this.maxLevels = levels;
                return this;
            }
            
            public Builder levelDistances(float... distances) {
                this.levelDistances = distances;
                return this;
            }
            
            public Builder maxEntitiesPerLevel(int... maxEntities) {
                this.maxEntitiesPerLevel = maxEntities;
                return this;
            }
            
            public Builder autoLevelManagement(boolean enable) {
                this.autoLevelManagement = enable;
                return this;
            }
            
            public Builder levelTransitionHysteresis(float hysteresis) {
                this.levelTransitionHysteresis = hysteresis;
                return this;
            }
            
            public Builder levelStrategy(LevelSelectionStrategy strategy) {
                this.levelStrategy = strategy;
                return this;
            }
            
            public HierarchyConfig build() {
                // Validate configuration
                if (levelDistances.length != maxLevels) {
                    throw new IllegalStateException("Level distances must match max levels");
                }
                if (maxEntitiesPerLevel.length != maxLevels) {
                    throw new IllegalStateException("Max entities per level must match max levels");
                }
                return new HierarchyConfig(this);
            }
        }
        
        // Getters
        public int getMaxLevels() { return maxLevels; }
        public float[] getLevelDistances() { return levelDistances.clone(); }
        public int[] getMaxEntitiesPerLevel() { return maxEntitiesPerLevel.clone(); }
        public boolean isAutoLevelManagementEnabled() { return autoLevelManagement; }
        public float getLevelTransitionHysteresis() { return levelTransitionHysteresis; }
        public LevelSelectionStrategy getLevelStrategy() { return levelStrategy; }
    }
    
    /**
     * Represents a level in the hierarchy
     */
    private static class HierarchyLevel<Key extends SpatialKey<Key>, ID extends EntityID, Content> {
        final int level;
        final float minDistance;
        final float maxDistance;
        final int maxEntities;
        final List<String> treeIds = new CopyOnWriteArrayList<>();
        final Map<ID, String> entityToTree = new ConcurrentHashMap<>();
        final AtomicInteger entityCount = new AtomicInteger(0);
        
        HierarchyLevel(int level, float minDistance, float maxDistance, int maxEntities) {
            this.level = level;
            this.minDistance = minDistance;
            this.maxDistance = maxDistance;
            this.maxEntities = maxEntities;
        }
        
        boolean canAcceptEntity() {
            return entityCount.get() < maxEntities;
        }
        
        void addEntity(ID entityId, String treeId) {
            // an id the level has already counts once
            if (entityToTree.put(entityId, treeId) == null) {
                entityCount.incrementAndGet();
            }
        }
        
        void removeEntity(ID entityId) {
            if (entityToTree.remove(entityId) != null) {
                entityCount.decrementAndGet();
            }
        }
    }
    
    // Instance fields
    private final HierarchyConfig hierarchyConfig;
    private final EntityIDGenerator<ID> idGenerator;
    private final List<HierarchyLevel<Key, ID, Content>> levels;
    private final Map<ID, Integer> entityLevels;
    /** The entities a level move is under way for. */
    private final Set<ID> moving = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> treeLevels;
    private volatile Point3f viewerPosition = new Point3f(0, 0, 0);
    
    /**
     * Create a hierarchical forest with specified configuration
     */
    public HierarchicalForest(ForestConfig forestConfig, HierarchyConfig hierarchyConfig,
                             EntityIDGenerator<ID> idGenerator) {
        super(forestConfig);
        this.hierarchyConfig = Objects.requireNonNull(hierarchyConfig);
        this.idGenerator = Objects.requireNonNull(idGenerator);
        this.levels = new ArrayList<>(hierarchyConfig.maxLevels);
        this.entityLevels = new ConcurrentHashMap<>();
        this.treeLevels = new ConcurrentHashMap<>();
        
        // Initialize hierarchy levels
        initializeLevels();
        
        log.info("Created HierarchicalForest with {} levels", hierarchyConfig.maxLevels);
    }
    
    /**
     * Create hierarchical forest with default configuration
     */
    public HierarchicalForest(EntityIDGenerator<ID> idGenerator) {
        this(ForestConfig.defaultConfig(),
             HierarchyConfig.builder().build(),
             idGenerator);
    }
    
    /**
     * Initialize hierarchy levels
     */
    private void initializeLevels() {
        float prevDistance = 0;
        for (int i = 0; i < hierarchyConfig.maxLevels; i++) {
            var level = new HierarchyLevel<Key, ID, Content>(
                i,
                prevDistance,
                hierarchyConfig.levelDistances[i],
                hierarchyConfig.maxEntitiesPerLevel[i]
            );
            levels.add(level);
            prevDistance = hierarchyConfig.levelDistances[i];
        }
    }
    
    @Override
    public String addTree(AbstractSpatialIndex<Key, ID, Content> spatialIndex, TreeMetadata metadata) {
        var treeId = super.addTree(spatialIndex, metadata);
        
        // The level was recorded before the tree could be seen; its level lists it once it can be chosen. It can be
        // gone already: a removal drops the record and then the listing, so the record is looked at again once listed
        var level = treeLevels.get(treeId);
        if (level != null) {
            levels.get(level).treeIds.add(treeId);
            if (!treeLevels.containsKey(treeId)) {
                levels.get(level).treeIds.remove(treeId);
            }
        }
        
        log.debug("Added tree {} at hierarchy level {}", treeId, level);
        
        return treeId;
    }
    
    @Override
    void treePublishing(String treeId, TreeMetadata metadata) {
        int level = 0;
        if (metadata != null) {
            var levelProp = metadata.getProperty("hierarchyLevel", Integer.class);
            if (levelProp != null) {
                level = Math.min(levelProp, hierarchyConfig.maxLevels - 1);
            }
        }
        treeLevels.put(treeId, level);
    }

    @Override
    public boolean removeTree(String treeId) {
        if (!super.removeTree(treeId)) {
            return false; // not there, or split: it stays in its level
        }
        // Remove from level tracking
        var level = treeLevels.remove(treeId);
        if (level != null) {
            levels.get(level).treeIds.remove(treeId);
        }
        return true;
    }
    
    /**
     * Create a tree at a specific hierarchy level
     */
    public String createLevelTree(int level, EntityBounds bounds, String name) {
        if (level < 0 || level >= hierarchyConfig.maxLevels) {
            throw new IllegalArgumentException("Invalid hierarchy level: " + level);
        }
        
        // Create appropriate tree type based on level
        AbstractSpatialIndex<Key, ID, Content> tree;
        if (level == 0) {
            // Coarsest level - use Tetree for memory efficiency
            tree = createTetree();
        } else {
            // Finer levels - use Octree for accuracy
            tree = createOctree();
        }
        
        // Create metadata
        var metadata = TreeMetadata.builder()
            .name(name != null ? name : "Level" + level + "_Tree")
            .clock(clock())
            .treeType(tree instanceof Octree ? TreeMetadata.TreeType.OCTREE : TreeMetadata.TreeType.TETREE)
            .property("hierarchyLevel", level)
            .property("levelBounds", bounds)
            .build();
        
        var treeId = addTree(tree, metadata);
        
        // Set bounds
        var treeNode = getTree(treeId);
        if (treeNode != null) {
            treeNode.expandGlobalBounds(bounds);
        }
        
        return treeId;
    }
    
    @SuppressWarnings("unchecked")
    private AbstractSpatialIndex<Key, ID, Content> createOctree() {
        return (AbstractSpatialIndex<Key, ID, Content>) new Octree<ID, Content>(idGenerator);
    }
    
    @SuppressWarnings("unchecked")
    private AbstractSpatialIndex<Key, ID, Content> createTetree() {
        return (AbstractSpatialIndex<Key, ID, Content>) new Tetree<ID, Content>(idGenerator);
    }
    
    /**
     * Insert entity at appropriate level based on importance or distance. The insert waits for a split, a merge or a
     * removal that holds the chosen tree, and chooses again if the tree has gone by then.
     *
     * @throws IllegalStateException if it would have to wait and the calling thread must not: it is inside a write to a
     *                               tree, a split or a merge, holds the lock of one of this forest's trees, or is inside
     *                               an entity manager's write
     */
    public void insertAtLevel(ID entityId, Content content, Point3f position, 
                            int preferredLevel, Object metadata) {
        // Clamp to valid level
        int level = Math.max(0, Math.min(preferredLevel, hierarchyConfig.maxLevels - 1));
        
        // A tree that is split, merged or removed while this waits for it may be gone by then: choose again
        while (true) {
            var levelData = levels.get(level);
            var targetTreeId = chooseTree(level, position);
        
            // Insert entity
            var tree = getTree(targetTreeId);
            if (tree == null) {
                continue;
            }
            var index = tree.getSpatialIndex();
            try (var gates = TreeGates.tryShared(List.of(index))) {
                if (gates != null) {
                    if (getTree(targetTreeId) != tree) {
                        continue;
                    }
                    index.insert(entityId, position, (byte)0, content);
                    levelData.addEntity(entityId, targetTreeId);
                    entityLevels.put(entityId, level);

                    log.trace("Inserted entity {} at level {} in tree {}", entityId, level, targetTreeId);
                    return;
                }
            }
            if (mustNotWait()) {
                throw new IllegalStateException("tree " + targetTreeId + " is in use, and this thread must not wait "
                                                + "for it: " + TreeGates.WHY_NOT_WAIT);
            }
            TreeGates.await(index);
        }
    }

    /**
     * The tree of a level that takes a position: one whose bounds contain it, else the nearest, else a new one around
     * it.
     */
    private String chooseTree(int level, Point3f position) {
        var levelData = levels.get(level);
        String targetTreeId = null;

        // First try to find tree that contains position
        for (var treeId : levelData.treeIds) {
            var tree = getTree(treeId);
            if (tree != null && tree.getGlobalBounds() != null &&
                containsPoint(tree.getGlobalBounds(), position)) {
                targetTreeId = treeId;
                break;
            }
        }

        // If no containing tree, find nearest
        if (targetTreeId == null && !levelData.treeIds.isEmpty()) {
            targetTreeId = findNearestTree(position, levelData.treeIds);
        }

        // If still no tree, create one
        if (targetTreeId == null) {
            var bounds = new EntityBounds(
                new Point3f(position.x - 50, position.y - 50, position.z - 50),
                new Point3f(position.x + 50, position.y + 50, position.z + 50)
            );
            targetTreeId = createLevelTree(level, bounds, null);
        }
        return targetTreeId;
    }
    
    /**
     * Update viewer position for LOD calculations. With distance-based levels, entities move to the level their distance
     * now asks for. One level move of an entity runs at a time: an update made while another is moving an entity skips
     * it, without waiting; the skipped move is made up at the next update, and not before. A move takes the entity's box,
     * movement history, collision shape and filing level with it, after applying any move DSOC has deferred; a tree that
     * does not take all of it takes none, the failure comes out of this method, and the entity stays at its level.
     */
    public void updateViewerPosition(Point3f position) {
        this.viewerPosition = new Point3f(position);
        
        if (hierarchyConfig.autoLevelManagement && 
            hierarchyConfig.levelStrategy == HierarchyConfig.LevelSelectionStrategy.DISTANCE_BASED) {
            updateEntityLevels();
        }
    }
    
    /**
     * Update entity levels based on current viewer position
     */
    private void updateEntityLevels() {
        // Check each entity to see if it should change levels
        var entitiesToMove = new ArrayList<EntityLevelChange<ID>>();
        
        for (var entry : entityLevels.entrySet()) {
            var entityId = entry.getKey();
            var currentLevel = entry.getValue();
            
            // Get entity position
            Point3f position = null;
            for (var level : levels) {
                var treeId = level.entityToTree.get(entityId);
                if (treeId != null) {
                    var tree = getTree(treeId);
                    if (tree != null) {
                        position = tree.getSpatialIndex().getEntityPosition(entityId);
                        break;
                    }
                }
            }
            
            if (position != null) {
                var distance = viewerPosition.distance(position);
                var targetLevel = calculateTargetLevel(distance, currentLevel);
                
                if (targetLevel != currentLevel) {
                    entitiesToMove.add(new EntityLevelChange<>(entityId, currentLevel, targetLevel));
                }
            }
        }
        
        // Move entities to new levels
        for (var change : entitiesToMove) {
            moveEntityToLevel(change.entityId, change.fromLevel, change.toLevel);
        }
    }
    
    /**
     * Calculate target level based on distance and hysteresis
     */
    private int calculateTargetLevel(float distance, int currentLevel) {
        // Apply hysteresis to prevent oscillation
        var hysteresis = hierarchyConfig.levelTransitionHysteresis;
        
        // Check each level's distance range
        for (int i = 0; i < hierarchyConfig.maxLevels; i++) {
            var level = levels.get(i);
            
            // Apply hysteresis based on direction
            float minDist = level.minDistance;
            float maxDist = level.maxDistance;
            
            if (i < currentLevel) {
                // Moving to coarser level - add hysteresis
                maxDist *= (1 + hysteresis);
            } else if (i > currentLevel) {
                // Moving to finer level - subtract hysteresis
                minDist *= (1 - hysteresis);
            }
            
            if (distance >= minDist && distance < maxDist) {
                return i;
            }
        }
        
        // Default to finest level if beyond all ranges
        return hierarchyConfig.maxLevels - 1;
    }
    
    /**
     * Move entity from one level to another. Both trees are held, from the look at the entity until it is in the one
     * and out of the other. A call that cannot have them both leaves the entity where it is and logs why.
     */
    private void moveEntityToLevel(ID entityId, int fromLevel, int toLevel) {
        // One move of an entity at a time. A second one is skipped, not waited for: it may be made from within the first
        if (!moving.add(entityId)) {
            log.debug("Entity {} is already being moved between levels", entityId);
            return;
        }
        try {
            // An entity filed at another level since this move was decided is not moved
            var filed = entityLevels.get(entityId);
            if (filed != null && filed == fromLevel) {
                moveClaimed(entityId, fromLevel, toLevel);
            }
        } finally {
            moving.remove(entityId);
        }
    }

    /** A tree made to take the entities of a split tree is of that tree's level. */
    @Override
    void inheritProperties(TreeNode<Key, ID, Content> source, TreeMetadata.Builder metadata) {
        var level = treeLevels.get(source.getTreeId());
        if (level != null) {
            metadata.property("hierarchyLevel", level);
        }
    }

    /**
     * An entity taken out of a tree through an entity manager leaves the level that tracked it there, and its count. One
     * a mover took away has gone to its new tree in {@link #levelDeparted} by the time it is taken out, and stays. A
     * removal made straight from a tree's index reaches no hook, and the levels keep it.
     */
    @Override
    void entityReleased(String treeId, ID entityId) {
        var level = treeLevels.get(treeId);
        if (level != null && levels.get(level).entityToTree.remove(entityId, treeId)) {
            levels.get(level).entityCount.decrementAndGet();
            entityLevels.remove(entityId, level);
        }
    }

    /**
     * The levels follow an entity that any mover takes to another tree: within a level its tree changes, across levels
     * it leaves the one and joins the other, and the counts follow. An entity the levels do not track, or whose tree they
     * do not know, stays as it is.
     */
    @Override
    void levelDeparted(ID entityId, String fromTreeId, String toTreeId) {
        var from = treeLevels.get(fromTreeId);
        var to = treeLevels.get(toTreeId);
        if (from == null || to == null) {
            return;
        }
        if (from.equals(to)) {
            levels.get(from).entityToTree.replace(entityId, fromTreeId, toTreeId);
        } else if (levels.get(from).entityToTree.remove(entityId, fromTreeId)) {
            levels.get(from).entityCount.decrementAndGet();
            levels.get(to).addEntity(entityId, toTreeId);
            entityLevels.replace(entityId, from, to);
        }
    }

    /** The move of an entity this thread has claimed in {@link #moving}. */
    private void moveClaimed(ID entityId, int fromLevel, int toLevel) {
        log.debug("Moving entity {} from level {} to level {}", entityId, fromLevel, toLevel);
        
        var fromLevelData = levels.get(fromLevel);
        var toLevelData = levels.get(toLevel);

        // A tree that is split, merged or removed while this waits for it may be gone by then: look again
        while (true) {
            var sourceTreeId = fromLevelData.entityToTree.get(entityId);
            var sourceTree = sourceTreeId == null ? null : getTree(sourceTreeId);
            if (sourceTree == null) {
                return;
            }
            var source = sourceTree.getSpatialIndex();
            var at = source.getEntityPosition(entityId);
            if (at == null) {
                return;
            }
            var targetTreeId = chooseTree(toLevel, at);
            var targetTree = getTree(targetTreeId);
            if (targetTree == null) {
                continue;
            }
            var target = targetTree.getSpatialIndex();
            try (var gates = TreeGates.shared(List.of(source, target), !mustNotWait())) {
                if (gates == null) {
                    log.warn("Entity {} stays at level {}: a tree of the move is in use, and this thread must not wait "
                             + "for it: {}", entityId, fromLevel, TreeGates.WHY_NOT_WAIT);
                    return;
                }
                if (getTree(sourceTreeId) != sourceTree || getTree(targetTreeId) != targetTree) {
                    continue;
                }
                // A move DSOC has deferred is pending in the source's index, and would be dropped with the entity
                source.applyDeferredMoves();
                var content = source.getEntity(entityId);
                var position = source.getEntityPosition(entityId);
                if (content == null || position == null) {
                    return;
                }
                // The tree was chosen by where the entity was before the deferred move was applied: choose again
                if (!position.equals(at) && !targetTreeId.equals(chooseTree(toLevel, position))) {
                    continue;
                }
                if (target.containsEntity(entityId)) {
                    log.warn("Entity {} stays at level {}: tree {} already holds that ID", entityId, fromLevel,
                             targetTreeId);
                    return;
                }
                // Into the target first, with its box, shape and history: a tree that does not take the entity leaves
                // it where it was
                var copy = copyEntity(source, entityId, position, targetTree);
                if (copy == null) {
                    return; // removed by another writer while it was read
                }
                // notes the move, and takes the level records along
                depart(entityId, source, target, position, copy.bounds());
                probe.noted();
                source.removeEntity(entityId);
                probe.removed();
                return;
            }
        }
    }
    
    /**
     * Perform hierarchical query that searches appropriate levels. The levels are chosen when the query begins, and an
     * entity that moves between trees while it runs is followed among them ({@link Forest}). It waits for no hand-over.
     */
    public List<ID> hierarchicalQuery(Point3f queryPoint, float queryRadius,
                                     QueryMode mode) {
        var reach = reach(queryPoint, queryRadius);
        var chosen = new LinkedHashSet<Integer>();
        var found = askTrees(() -> {
            // chosen once the departure notes are marked, so that no move is read against other levels than these
            chosen.addAll(selectQueryLevels(queryPoint, queryRadius, mode));
            return treesOf(chosen.stream().map(levels::get));
        }, treeId -> {
            var level = treeLevels.get(treeId);
            return level == null || chosen.contains(level);
        }, tree -> mayHoldIn(tree, reach), // only a tree with a position the query may reach is searched
        sofar -> (tree, searched) -> {
            var within = tree.getSpatialIndex().kNearestNeighbors(queryPoint, Integer.MAX_VALUE, queryRadius);
            searched.run();
            return within;
        }, Function.identity(), trees -> null);
        return found.stream().distinct().collect(Collectors.toCollection(ArrayList::new));
    }

    /** The trees of these levels, level by level. */
    private List<TreeNode<Key, ID, Content>> treesOf(Stream<HierarchyLevel<Key, ID, Content>> levelData) {
        return levelData.flatMap(level -> level.treeIds.stream()).map(this::getTree).filter(Objects::nonNull).toList();
    }
    
    /**
     * Query mode for hierarchical queries
     */
    public enum QueryMode {
        CURRENT_LOD,    // Query only the appropriate LOD level
        ALL_LEVELS,     // Query all levels
        PROGRESSIVE,    // Query from coarse to fine until enough results
        ADAPTIVE        // Adapt query strategy based on density
    }
    
    /**
     * Select which levels to query based on mode
     */
    private List<Integer> selectQueryLevels(Point3f queryPoint, float queryRadius, QueryMode mode) {
        var distance = viewerPosition.distance(queryPoint);
        
        switch (mode) {
            case CURRENT_LOD:
                // Only query the appropriate level for this distance
                int level = calculateTargetLevel(distance, 0);
                return Collections.singletonList(level);
                
            case ALL_LEVELS:
                // Query all levels
                var allLevels = new ArrayList<Integer>();
                for (int i = 0; i < hierarchyConfig.maxLevels; i++) {
                    allLevels.add(i);
                }
                return allLevels;
                
            case PROGRESSIVE:
                // Start from coarse and add finer levels
                var progressive = new ArrayList<Integer>();
                int targetLevel = calculateTargetLevel(distance, 0);
                for (int i = 0; i <= targetLevel; i++) {
                    progressive.add(i);
                }
                return progressive;
                
            case ADAPTIVE:
                // Use adaptive strategy based on query size and entity density
                return selectAdaptiveLevels(queryPoint, queryRadius);
                
            default:
                return Collections.singletonList(0);
        }
    }
    
    /**
     * Select levels using adaptive strategy
     */
    private List<Integer> selectAdaptiveLevels(Point3f queryPoint, float queryRadius) {
        var levels = new ArrayList<Integer>();
        
        // Estimate query volume
        float queryVolume = (4.0f / 3.0f) * (float)Math.PI * queryRadius * queryRadius * queryRadius;
        
        // Check each level's average entity density
        for (int i = 0; i < hierarchyConfig.maxLevels; i++) {
            var level = this.levels.get(i);
            // Counted from the trees: an entity written through a tree's index is in no level's own count
            var entities = level.treeIds.stream()
                                        .map(this::getTree)
                                        .filter(Objects::nonNull)
                                        .mapToInt(tree -> tree.getSpatialIndex().entityCount())
                                        .sum();
            if (entities > 0) {
                // Estimate if this level is appropriate for the query
                float avgEntitiesPerTree = (float) entities / level.treeIds.size();
                
                // Include level if it has reasonable density for the query volume
                if (avgEntitiesPerTree * queryVolume > 10) { // Threshold for inclusion
                    levels.add(i);
                }
            }
        }
        
        // Always include at least one level
        if (levels.isEmpty()) {
            levels.add(0);
        }
        
        return levels;
    }
    
    /**
     * The {@code k} entities nearest a point, over the trees of every level, nearest first. A level says nothing about
     * how far its entities are from the query point, so each tree that may hold a nearer one is asked. The search is
     * position-based, as an index's k-nearest-neighbour search is: an entity with bounds is measured to its position,
     * not to its box. An entity that is moving between trees is followed, and the answer can mix positions from
     * different moments ({@link Forest}).
     *
     * @throws IllegalArgumentException if k is negative
     */
    public List<ID> hierarchicalKNN(Point3f queryPoint, int k) {
        if (k < 0) {
            throw new IllegalArgumentException("k must not be negative: " + k);
        }
        if (k == 0) {
            return new ArrayList<>();
        }
        // The nearest found so far, the farthest of them first
        var nearest = new PriorityQueue<Neighbor<ID>>(Comparator.<Neighbor<ID>>comparingDouble(Neighbor::distance)
                                                                .reversed());
        // The entry in nearest for each id, so that two entities that share an id answer as the nearer
        var kept = new HashMap<ID, Neighbor<ID>>();
        Consumer<Neighbor<ID>> offer = found -> {
            var held = kept.get(found.entityId());
            if (held != null) {
                if (held.distance() <= found.distance()) {
                    return;
                }
                nearest.remove(held);
            }
            kept.put(found.entityId(), found);
            nearest.add(found);
            if (nearest.size() > k) {
                kept.remove(nearest.poll().entityId());
            }
        };

        // once k are found, only a tree with a position nearer than the k-th is searched
        this.<Neighbor<ID>>askTrees(() -> treesOf(levels.stream()), treeId -> true,
                                    tree -> nearest.size() < k
                                    || mayHoldIn(tree, reach(queryPoint, (float) nearest.peek().distance())),
                                    sofar -> {
            // a tree read again need be searched no farther than the farthest of k found already
            var within = nearest.size() == k ? Math.nextUp((float) nearest.peek().distance()) : Float.MAX_VALUE;
            return (tree, searched) -> {
                var found = neighborsIn(tree, queryPoint, k, within, Float.MAX_VALUE, searched);
                found.forEach(offer);
                return found;
            };
        }, Neighbor::entityId, trees -> null);

        return nearest.stream()
                      .sorted(Comparator.comparingDouble(Neighbor<ID>::distance))
                      .map(Neighbor::entityId)
                      .collect(Collectors.toList());
    }

    /**
     * Get statistics about the hierarchy
     */
    public HierarchyStatistics getHierarchyStatistics() {
        var stats = new HierarchyStatistics();
        stats.totalLevels = hierarchyConfig.maxLevels;
        stats.viewerPosition = new Point3f(viewerPosition);
        
        for (int i = 0; i < hierarchyConfig.maxLevels; i++) {
            var level = levels.get(i);
            var levelStats = new LevelStatistics();
            levelStats.level = i;
            levelStats.treeCount = level.treeIds.size();
            levelStats.entityCount = level.entityCount.get();
            levelStats.minDistance = level.minDistance;
            levelStats.maxDistance = level.maxDistance;
            levelStats.maxEntities = level.maxEntities;
            
            stats.levelStats.add(levelStats);
        }
        
        return stats;
    }
    
    /**
     * Check if bounds contains a point
     */
    private boolean containsPoint(EntityBounds bounds, Point3f point) {
        return point.x >= bounds.getMinX() && point.x <= bounds.getMaxX() &&
               point.y >= bounds.getMinY() && point.y <= bounds.getMaxY() &&
               point.z >= bounds.getMinZ() && point.z <= bounds.getMaxZ();
    }
    
    /**
     * Calculate distance from bounds to point
     */
    private float distanceToPoint(EntityBounds bounds, Point3f point) {
        // Find closest point on bounds to the query point
        float closestX = Math.max(bounds.getMinX(), Math.min(point.x, bounds.getMaxX()));
        float closestY = Math.max(bounds.getMinY(), Math.min(point.y, bounds.getMaxY()));
        float closestZ = Math.max(bounds.getMinZ(), Math.min(point.z, bounds.getMaxZ()));
        
        // Calculate distance
        float dx = closestX - point.x;
        float dy = closestY - point.y;
        float dz = closestZ - point.z;
        
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
    
    /**
     * Find nearest tree to a position from a list
     */
    private String findNearestTree(Point3f position, List<String> treeIds) {
        String nearest = null;
        float minDistance = Float.MAX_VALUE;
        
        for (var treeId : treeIds) {
            var tree = getTree(treeId);
            if (tree != null && tree.getGlobalBounds() != null) {
                float distance = distanceToPoint(tree.getGlobalBounds(), position);
                if (distance < minDistance) {
                    minDistance = distance;
                    nearest = treeId;
                }
            }
        }
        
        return nearest;
    }
    
    // Helper classes
    
    private static class EntityLevelChange<ID extends EntityID> {
        final ID entityId;
        final int fromLevel;
        final int toLevel;
        
        EntityLevelChange(ID entityId, int fromLevel, int toLevel) {
            this.entityId = entityId;
            this.fromLevel = fromLevel;
            this.toLevel = toLevel;
        }
    }
    
    public static class HierarchyStatistics {
        public int totalLevels;
        public Point3f viewerPosition;
        public List<LevelStatistics> levelStats = new ArrayList<>();
    }
    
    public static class LevelStatistics {
        public int level;
        public int treeCount;
        public int entityCount;
        public float minDistance;
        public float maxDistance;
        public int maxEntities;
        
        @Override
        public String toString() {
            return String.format("Level %d: %d trees, %d/%d entities, distance [%.1f-%.1f]",
                level, treeCount, entityCount, maxEntities, minDistance, maxDistance);
        }
    }
    
    // Getters
    public HierarchyConfig getHierarchyConfig() {
        return hierarchyConfig;
    }
    
    public Point3f getViewerPosition() {
        return new Point3f(viewerPosition);
    }
    
    public int getEntityLevel(ID entityId) {
        return entityLevels.getOrDefault(entityId, -1);
    }
}