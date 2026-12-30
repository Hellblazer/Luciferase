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

import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.Entity;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Manages entities across all trees in a forest. This class coordinates entity lifecycle,
 * tracks entity locations across trees, and handles entity migration between trees.
 *
 * <p>The ForestEntityManager maintains a global view of all entities in the forest,
 * tracking which tree each entity belongs to and managing the assignment of new entities
 * to appropriate trees based on configurable strategies.
 *
 * <p>Key responsibilities:
 * <ul>
 *   <li>Entity insertion with tree assignment</li>
 *   <li>Entity removal across all trees</li>
 *   <li>Entity position updates with potential tree migration</li>
 *   <li>Tree assignment strategy management</li>
 *   <li>Cross-tree entity queries</li>
 * </ul>
 *
 * <p>Thread Safety: the manager's operations are safe to call from several threads, also while an
 * {@link AdaptiveForest} or a {@link DynamicForestManager} splits, merges or removes trees. A write to such a tree
 * (insert, update, removal, clear) waits until that has finished and then acts on where the entity is by then; a write
 * to another tree does not wait, and neither does a read. A read made while a tree is being split or merged may see it
 * half done: an entity is in the old tree, the new one or both.
 * <p>
 * A write made from inside another write, a split or a merge, of this forest or another (a listener), or by a thread
 * that holds the index lock of one of this forest's trees (a visitor), cannot wait without risking a deadlock: where it
 * would have to, it throws {@link IllegalStateException} instead.
 *
 * @param <Key>     The spatial key type (e.g., MortonKey, TetreeKey)
 * @param <ID>      The entity ID type
 * @param <Content> The content type stored with entities
 * @author hal.hildebrand
 */
public class ForestEntityManager<Key extends SpatialKey<Key>, ID extends EntityID, Content> {
    
    private static final Logger log = LoggerFactory.getLogger(ForestEntityManager.class);
    
    /**
     * Tracks the location of an entity within the forest.
     */
    public static class TreeLocation {
        private final String treeId;
        private final Point3f position;
        
        public TreeLocation(String treeId, Point3f position) {
            this.treeId = Objects.requireNonNull(treeId, "Tree ID cannot be null");
            this.position = new Point3f(Objects.requireNonNull(position, "Position cannot be null"));
        }
        
        public String getTreeId() {
            return treeId;
        }
        
        public Point3f getPosition() {
            return new Point3f(position);
        }
        
        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            var that = (TreeLocation) o;
            return treeId.equals(that.treeId) && position.equals(that.position);
        }
        
        @Override
        public int hashCode() {
            return Objects.hash(treeId, position);
        }
    }
    
    /**
     * Strategy interface for assigning entities to trees.
     */
    public interface TreeAssignmentStrategy<Key extends SpatialKey<Key>, ID extends EntityID, Content> {
        /**
         * Select a tree for a new entity.
         *
         * @param entityId the entity ID
         * @param position the entity position
         * @param bounds   optional entity bounds
         * @param forest   the forest containing available trees
         * @return the selected tree ID, or null if no suitable tree
         */
        String selectTree(ID entityId, Point3f position, EntityBounds bounds,
                         Forest<Key, ID, Content> forest);
        
        /**
         * Determine if an entity should migrate to a different tree.
         *
         * @param entityId    the entity ID
         * @param currentTree the current tree ID
         * @param newPosition the new entity position
         * @param forest      the forest containing available trees
         * @return the new tree ID, or null to keep in current tree
         */
        String shouldMigrate(ID entityId, String currentTree, Point3f newPosition,
                           Forest<Key, ID, Content> forest);
    }
    
    /**
     * Basic round-robin tree assignment strategy.
     */
    public static class RoundRobinStrategy<Key extends SpatialKey<Key>, ID extends EntityID, Content> 
            implements TreeAssignmentStrategy<Key, ID, Content> {
        
        private int nextTreeIndex = 0;
        
        @Override
        public synchronized String selectTree(ID entityId, Point3f position, EntityBounds bounds,
                                            Forest<Key, ID, Content> forest) {
            var trees = forest.getAllTrees();
            if (trees.isEmpty()) {
                return null;
            }
            
            var selectedTree = trees.get(nextTreeIndex % trees.size());
            nextTreeIndex++;
            return selectedTree.getTreeId();
        }
        
        @Override
        public String shouldMigrate(ID entityId, String currentTree, Point3f newPosition,
                                  Forest<Key, ID, Content> forest) {
            // Round-robin strategy doesn't migrate entities
            return null;
        }
    }
    
    /**
     * Spatial bounds-based tree assignment strategy.
     */
    public static class SpatialBoundsStrategy<Key extends SpatialKey<Key>, ID extends EntityID, Content> 
            implements TreeAssignmentStrategy<Key, ID, Content> {
        
        @Override
        public String selectTree(ID entityId, Point3f position, EntityBounds bounds,
                               Forest<Key, ID, Content> forest) {
            // Find the tree whose bounds best contain the entity
            var bestTree = (TreeNode<Key, ID, Content>) null;
            var bestContainment = 0.0;
            
            for (var tree : forest.getAllTrees()) {
                var treeBounds = tree.getGlobalBounds();
                if (treeBounds != null && containsPoint(treeBounds, position)) {
                    // Prefer trees that tightly contain the position
                    var containment = calculateContainmentScore(treeBounds, position);
                    if (containment > bestContainment) {
                        bestContainment = containment;
                        bestTree = tree;
                    }
                }
            }
            
            // If no tree contains the position, choose the closest one
            if (bestTree == null) {
                var closestDistance = Double.MAX_VALUE;
                for (var tree : forest.getAllTrees()) {
                    var treeBounds = tree.getGlobalBounds();
                    if (treeBounds != null) {
                        var distance = distanceToBounds(treeBounds, position);
                        if (distance < closestDistance) {
                            closestDistance = distance;
                            bestTree = tree;
                        }
                    }
                }
            }
            
            // If still no tree found (all have null bounds), use round-robin
            if (bestTree == null && !forest.getAllTrees().isEmpty()) {
                bestTree = forest.getAllTrees().get(0);
            }
            
            return bestTree != null ? bestTree.getTreeId() : null;
        }
        
        @Override
        public String shouldMigrate(ID entityId, String currentTree, Point3f newPosition,
                                  Forest<Key, ID, Content> forest) {
            var current = forest.getTree(currentTree);
            if (current == null) {
                return null;
            }
            
            // Check if position is still within current tree bounds
            var currentBounds = current.getGlobalBounds();
            if (currentBounds != null && containsPoint(currentBounds, newPosition)) {
                return null;
            }
            
            // Find a better tree
            var newTreeId = selectTree(entityId, newPosition, null, forest);
            return newTreeId != null && !newTreeId.equals(currentTree) ? newTreeId : null;
        }
        
        private boolean containsPoint(EntityBounds bounds, Point3f point) {
            var min = bounds.getMin();
            var max = bounds.getMax();
            return point.x >= min.x && point.x <= max.x &&
                   point.y >= min.y && point.y <= max.y &&
                   point.z >= min.z && point.z <= max.z;
        }
        
        private double calculateContainmentScore(EntityBounds bounds, Point3f point) {
            // Higher score for smaller volumes (tighter fit)
            var min = bounds.getMin();
            var max = bounds.getMax();
            var volume = (max.x - min.x) * (max.y - min.y) * (max.z - min.z);
            return volume > 0 ? 1.0 / volume : 0.0;
        }
        
        private double distanceToBounds(EntityBounds bounds, Point3f point) {
            var min = bounds.getMin();
            var max = bounds.getMax();
            
            // Calculate squared distance to closest point on bounds
            var dx = Math.max(min.x - point.x, Math.max(0, point.x - max.x));
            var dy = Math.max(min.y - point.y, Math.max(0, point.y - max.y));
            var dz = Math.max(min.z - point.z, Math.max(0, point.z - max.z));
            
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
    }
    
    // Entity location tracking: Entity ID → Tree location
    private final Map<ID, TreeLocation> entityLocations;
    
    // The forest being managed
    private final Forest<Key, ID, Content> forest;
    
    // ID generation strategy
    private final EntityIDGenerator<ID> idGenerator;
    
    // Tree assignment strategy
    private TreeAssignmentStrategy<Key, ID, Content> assignmentStrategy;
    
    // Lock for thread-safe operations. Ordered after the trees' gates: see TreeGates
    private final ReentrantReadWriteLock lock;
    
    /** How many trees that have gone a write looks past before it is refused. */
    private static final int MOST_TREES_GONE = 8;

    /**
     * Create a forest entity manager with default round-robin assignment strategy.
     *
     * @param forest      the forest to manage
     * @param idGenerator the entity ID generator
     */
    public ForestEntityManager(Forest<Key, ID, Content> forest, EntityIDGenerator<ID> idGenerator) {
        this(forest, idGenerator, new RoundRobinStrategy<>());
    }
    
    /**
     * Create a forest entity manager with a specific assignment strategy.
     *
     * @param forest             the forest to manage
     * @param idGenerator        the entity ID generator
     * @param assignmentStrategy the tree assignment strategy
     */
    public ForestEntityManager(Forest<Key, ID, Content> forest, EntityIDGenerator<ID> idGenerator,
                              TreeAssignmentStrategy<Key, ID, Content> assignmentStrategy) {
        this.forest = Objects.requireNonNull(forest, "Forest cannot be null");
        this.idGenerator = Objects.requireNonNull(idGenerator, "ID generator cannot be null");
        this.assignmentStrategy = Objects.requireNonNull(assignmentStrategy, "Assignment strategy cannot be null");
        this.entityLocations = new ConcurrentHashMap<>();
        this.lock = new ReentrantReadWriteLock();
        
        forest.addEntityMoveListener(this::relocate);
        forest.addTreeRemovalListener(this::forget);

        log.info("Created ForestEntityManager with {} strategy", assignmentStrategy.getClass().getSimpleName());
    }

    /**
     * An entity moved: a mover took it from one tree of the forest to another, and filed it at {@code position}. Only a
     * record that names the tree it left follows. Takes no lock, so that the mover never waits for this manager: a write
     * of this manager removes and rewrites a record only as it read it, and looks again when the record has changed.
     */
    private void relocate(ID entityId, String fromTreeId, String toTreeId, Point3f position) {
        entityLocations.computeIfPresent(entityId, (id, location) -> location.getTreeId().equals(fromTreeId)
        ? new TreeLocation(toTreeId, position == null ? location.getPosition() : position) : location);
    }
    
    /**
     * A tree has been removed or emptied, and what it held went with it: an entity this manager still has in it is gone,
     * and its ID is free to insert again. A split or a merge moves its entities out before it removes a tree. An emptied
     * tree stays in the forest, and what it holds by now is still tracked.
     * <p>
     * Takes neither this manager's lock nor an index's, so that a tree removed from inside a write to another waits for
     * neither. Each record is looked at and dropped in one step of the map, which every other write of that record waits
     * for; whether the tree holds the entity is read without a lock.
     */
    private void forget(String treeId) {
        var tree = forest.getTree(treeId);
        var held = tree == null ? null : tree.getSpatialIndex().getEntityManager();
        entityLocations.keySet()
                       .forEach(entityId -> entityLocations.computeIfPresent(entityId, (id, location) -> location
                       .getTreeId()
                       .equals(treeId) && (held == null || !held.containsEntity(id)) ? null : location));
    }

    /**
     * Set a new tree assignment strategy.
     *
     * @param strategy the new strategy
     */
    public void setAssignmentStrategy(TreeAssignmentStrategy<Key, ID, Content> strategy) {
        lock.writeLock().lock();
        try {
            this.assignmentStrategy = Objects.requireNonNull(strategy, "Assignment strategy cannot be null");
            log.info("Changed assignment strategy to {}", strategy.getClass().getSimpleName());
        } finally {
            lock.writeLock().unlock();
        }
    }
    
    /**
     * Insert a new entity into the forest, in the tree the assignment strategy chooses. If that tree has been split, the
     * entity goes into the leaf below it for its position.
     *
     * @param entityId the entity ID
     * @param content  the entity content, which may be null
     * @param position the entity position
     * @param bounds   optional entity bounds
     * @return the tree ID where the entity was inserted, or null if insertion failed
     * @throws IllegalStateException if a tree it needs is held by a split, a merge or a removal and the calling thread
     *                               must not wait for it: it is inside a write of a manager, a write to a tree, a split or
     *                               a merge, or holds the lock of one of this forest's trees
     */
    public String insert(ID entityId, Content content, Point3f position, EntityBounds bounds) {
        var mayWait = mayWait();
        var chosen = new String[1];
        var missed = new HashSet<String>();
        // The strategy is asked once, and again only when the tree it chose has gone since
        return writing(mayWait, () -> {
            // Check if entity already exists
            if (tracked(entityId)) {
                return Step.done(null);
            }

            // Select a tree for the entity
            if (chosen[0] == null || forest.getTree(chosen[0]) == null) {
                chosen[0] = assignmentStrategy.selectTree(entityId, position, bounds, forest);
            }
            if (chosen[0] == null) {
                log.error("No tree available for entity {}", entityId);
                return Step.done(null);
            }

            return insertStep(chosen[0], entityId, content, position, bounds, missed);
        });
    }

    /**
     * Insert an entity into a named tree, whatever the assignment strategy would choose. A split tree holds no
     * entities: if the named tree has been split, the entity goes into the leaf below it for its position.
     * <p>
     * An index finishes an insert whose change listener fails and then throws. This method then throws too, and the
     * entity is tracked in the tree, as it is held there.
     * <p>
     * An {@link AdaptiveForest} counts the entity against the tree, and its density analysis may then split that tree.
     * A refused insert, and one that is undone, counts nothing.
     *
     * @param namedTreeId the tree to insert into
     * @param entityId the entity ID
     * @param content  the entity content, which may be null
     * @param position the entity position
     * @param bounds   optional entity bounds
     * @return the ID of the tree that took the entity, or null if the entity already exists or the tree is not in the
     *         forest, which a tree merged away while this waited for the merge is not
     * @throws IllegalStateException if the tree is held by a split, a merge or a removal and the calling thread must not
     *                               wait for it, as for {@link #insert}
     */
    public String insertInto(String namedTreeId, ID entityId, Content content, Point3f position, EntityBounds bounds) {
        var mayWait = mayWait();
        return writing(mayWait, () -> insertStep(namedTreeId, entityId, content, position, bounds, null));
    }

    /**
     * Whether the ID is tracked already, which it logs. The record is read once: a removal of its tree drops it without
     * this manager's lock ({@link #forget}).
     */
    private boolean tracked(ID entityId) {
        var location = entityLocations.get(entityId);
        if (location == null) {
            return false;
        }
        log.warn("Entity {} already exists in tree {}", entityId, location.getTreeId());
        return true;
    }

    /**
     * One attempt at an insert by tree name. The caller holds the write lock.
     *
     * @param missed for an insert whose tree the strategy chose, the trees found gone so far; null for an insert by
     *               name, which is refused when the tree it names is gone
     */
    private Step<String> insertStep(String namedTreeId, ID entityId, Content content, Point3f position,
                                    EntityBounds bounds, Set<String> missed) {
        var treeId = forest.leafFor(namedTreeId, position);
        if (tracked(entityId)) {
            return Step.done(null);
        }

        var treeNode = forest.getTree(treeId);
        if (treeNode == null) {
            if (missed != null && lookAgain(missed, treeId)) {
                return Step.again();
            }
            log.error("Tree {} not found in forest", treeId);
            return Step.done(null);
        }

        // Insert into the selected tree
        var spatialIndex = treeNode.getSpatialIndex();
        try (var gates = TreeGates.tryShared(List.of(spatialIndex))) {
            if (gates == null) {
                return Step.await(spatialIndex);
            }
            // A split or a merge may have finished between the look at the tree and the hold on it
            if (forest.getTree(treeId) != treeNode || !forest.leafFor(namedTreeId, position).equals(treeId)) {
                return Step.again();
            }
            // An insert would keep the content the index holds under this ID and move that entity
            if (spatialIndex.containsEntity(entityId)) {
                log.warn("Entity {} is not inserted: tree {} already holds that ID", entityId, treeId);
                return Step.done(null);
            }
            // An index finishes a write whose change listener fails and then throws. Held here, that failure comes after
            // the entity is tracked, and anything insert itself throws is a write that did not finish
            var held = spatialIndex.getEntityManager().holdListenerFailures();
            Throwable thrown = null;
            try {
                var inserted = false;
                try {
                    spatialIndex.insert(entityId, position, (byte)0, content, bounds);
                    inserted = true;
                } finally {
                    if (!inserted) {
                        Forest.takeBack(spatialIndex, entityId);
                    }
                }
                // Track the location
                entityLocations.put(entityId, new TreeLocation(treeId, position));
                // Update tree bounds, with point bounds for an entity without any
                treeNode.expandGlobalBounds(bounds != null ? bounds : new EntityBounds(position, position));
                // Counted as a migration counts its entity, so that an AdaptiveForest can split a tree filled this way
                forest.entityCopied(treeId, entityId, position);
            } catch (Throwable e) {
                thrown = e;
                throw e;
            } finally {
                held.closeAfter(thrown);
            }
            
            log.debug("Inserted entity {} into tree {}", entityId, treeId);
            return Step.done(treeId);
        }
    }
    
    /**
     * Remove an entity from the forest. The record follows an entity that another move takes to another tree; a removal
     * that finds its record changed under it looks again.
     *
     * @param entityId the entity ID to remove
     * @return true if the entity was removed, false if not found
     * @throws IllegalStateException if the entity's tree is held by a split, a merge or a removal and the calling thread
     *                               must not wait for it, as for {@link #insert}
     */
    public boolean remove(ID entityId) {
        var mayWait = mayWait();
        return writing(mayWait, () -> removeStep(entityId));
    }

    /** One attempt at a removal. The caller holds the write lock. */
    private Step<Boolean> removeStep(ID entityId) {
        var location = entityLocations.get(entityId);
        if (location == null) {
            log.debug("Entity {} not found in forest", entityId);
            return Step.done(false);
        }
        forest.probe.recorded();

        var treeNode = forest.getTree(location.getTreeId());
        if (treeNode == null) {
            // a move that finished since the record was read has taken it to another tree
            if (!entityLocations.remove(entityId, location)) {
                return Step.again();
            }
            log.warn("Tree {} not found for entity {}", location.getTreeId(), entityId);
            return Step.done(false);
        }

        // Remove from the tree
        var spatialIndex = treeNode.getSpatialIndex();
        try (var gates = TreeGates.tryShared(List.of(spatialIndex))) {
            if (gates == null) {
                return Step.await(spatialIndex);
            }
            // A split tree takes no write. What it holds stays, with its record, until the tree is a leaf again
            var closed = TreeGates.refusal(spatialIndex) != null;
            if (closed && spatialIndex.containsEntity(entityId)) {
                log.warn("Entity {} stays in tree {}, which takes no writes while it is split", entityId,
                         location.getTreeId());
                return Step.done(false);
            }
            if (!entityLocations.remove(entityId, location)) {
                return Step.again();
            }
            boolean removed;
            try {
                // A record of an entity a split tree no longer holds is stale: it goes, and nothing is written
                removed = !closed && spatialIndex.removeEntity(entityId);
            } finally {
                forest.entityReleased(location.getTreeId(), entityId);
            }
            
            if (removed) {
                log.debug("Removed entity {} from tree {}", entityId, location.getTreeId());
            } else {
                log.warn("Entity {} not found in tree {} during removal", entityId, location.getTreeId());
            }
            
            return Step.done(removed);
        }
    }
    
    /**
     * Update an entity's position, potentially migrating it to a different tree. Either way the entity is filed where
     * an insert from the root leads, so that a lookup from the root finds it: an entity of one node goes down through
     * every split node, whatever level it was held at before. A spanned entity spans the cells of the level it was
     * spanned at, or of the level the tree is split to around the new position where that is coarser; in a tree not split
     * at all it is held in the root node, and the tree spans it again as it splits
     * ({@link com.hellblazer.luciferase.lucien.entity.EntityManager#getSpanLevel}). A migration puts the entity into the
     * new tree before it takes it out of the old one, so a tree that does not take it, its collision shape included,
     * leaves it where it was, and the method throws: the record, the position and the entity in the old tree are as
     * they were, and the caller's shape object has not moved. It takes the box, the movement history and the collision
     * shape along and moves shape and bounds by as much as the position, as an update within a tree does. The caller's
     * shape object ends in the new tree; while the move runs, the old tree holds a copy of it, so a listener or a lookup
     * there meets the copy. When a change listener of either index fails, the index finishes its write: the method
     * throws, and the entity is tracked where it then is.
     *
     * @param entityId    the entity ID
     * @param newPosition the new position
     * @return true if the update was successful, false if entity not found
     * @throws IllegalStateException if the tree to migrate to already holds an entity with this ID, or if the entity's
     *                               tree or the one to migrate to is held by a split, a merge or a removal and the calling
     *                               thread must not wait for it, as for {@link #insert}; nothing is changed
     */
    public boolean updatePosition(ID entityId, Point3f newPosition) {
        var mayWait = mayWait();
        var missed = new HashSet<String>();
        return writing(mayWait, () -> updateStep(entityId, newPosition, missed));
    }

    /** One attempt at an update. The caller holds the write lock. */
    private Step<Boolean> updateStep(ID entityId, Point3f newPosition, Set<String> missed) {
        var location = entityLocations.get(entityId);
        if (location == null) {
            log.debug("Entity {} not found in forest", entityId);
            return Step.done(false);
        }
        forest.probe.recorded();

        var currentTreeId = location.getTreeId();
        var currentTree = forest.getTree(currentTreeId);
        if (currentTree == null) {
            // A split or a merge that finished since the location was read has moved the entity on
            if (lookAgain(missed, currentTreeId)) {
                return Step.again();
            }
            log.error("Tree {} not found for entity {}", currentTreeId, entityId);
            return Step.done(false);
        }

        try (var currentGate = TreeGates.tryShared(List.of(currentTree.getSpatialIndex()))) {
            if (currentGate == null) {
                return Step.await(currentTree.getSpatialIndex());
            }
            // Check if migration is needed
            var chosen = assignmentStrategy.shouldMigrate(entityId, currentTreeId, newPosition, forest);
            // A split tree holds no entities: go to the leaf below it
            var newTreeId = chosen == null ? null : forest.leafFor(chosen, newPosition);

            if (newTreeId != null && !newTreeId.equals(currentTreeId)) {
                // Migrate to new tree
                var newTree = forest.getTree(newTreeId);
                if (newTree == null) {
                    if (lookAgain(missed, newTreeId)) {
                        return Step.again();
                    }
                    log.error("Target tree {} not found for migration", newTreeId);
                    return Step.done(false);
                }

                try (var newGate = TreeGates.tryShared(List.of(newTree.getSpatialIndex()))) {
                    if (newGate == null) {
                        return Step.await(newTree.getSpatialIndex());
                    }
                    if (forest.getTree(newTreeId) != newTree || !forest.leafFor(chosen, newPosition).equals(newTreeId)) {
                        return Step.again();
                    }
                    var migration = migrate(entityId, location, currentTree, newTree, newPosition);
                    if (migration == Migration.RECORD_CHANGED) {
                        return Step.again();
                    }
                    if (migration == Migration.DROPPED) {
                        return Step.done(false);
                    }
                }

                log.info("Migrated entity {} from tree {} to tree {}", entityId, currentTreeId, newTreeId);

            } else {
                // Update position within current tree
                var spatialIndex = currentTree.getSpatialIndex();
                if (!spatialIndex.containsEntity(entityId)) {
                    return dropStaleRecord(entityId, location) ? Step.done(false) : Step.again();
                }
                // The level asked for, not that of the cells it is in: a box or a pyramid index's tetrahedron can be in
                // coarser ones, and each move would go on from them
                var level = (byte) Math.min(spatialIndex.getEntityManager().getInsertLevel(entityId),
                                            spatialIndex.getMaxDepth());
                var updated = false;
                try {
                    spatialIndex.updateEntityFromRoot(entityId, newPosition, level);
                    updated = true;
                } finally {
                    // Update location tracking, also when the index moved the entity and then threw
                    if (updated || newPosition.equals(spatialIndex.getEntityPosition(entityId))) {
                        // unless a move has since taken the record to another tree
                        entityLocations.computeIfPresent(entityId,
                                                         (id, seen) -> seen.getTreeId().equals(currentTreeId)
                                                         ? new TreeLocation(currentTreeId, newPosition) : seen);
                        forest.entityRepositioned(currentTreeId, entityId, newPosition);
                    }
                }
                
                log.debug("Updated position for entity {} in tree {}", entityId, currentTreeId);
            }

            return Step.done(true);
        }
    }

    /**
     * Whether to make another attempt at a write that found a tree gone between the choice of it and the look at it:
     * once for each tree, and for no more than {@value #MOST_TREES_GONE} trees, so that a strategy which names a tree
     * that was never there is refused.
     */
    private static boolean lookAgain(Set<String> missed, String treeId) {
        return missed.size() < MOST_TREES_GONE && missed.add(treeId);
    }

    /**
     * Whether a write starting now may wait for a split or a merge. Not from within a write of this manager: the split
     * or merge may be waiting for the lock that write holds.
     */
    private boolean mayWait() {
        return !lock.isWriteLockedByCurrentThread();
    }

    /**
     * Run a write under the write lock. A step that finds a tree it needs held by a split or a merge is run again, from
     * the start, once that is over; the wait is made with the lock released, which the split or merge needs.
     */
    private <T> T writing(boolean mayWait, Supplier<Step<T>> write) {
        while (true) {
            Step<T> step;
            lock.writeLock().lock();
            // Nothing under this lock waits for a gate: a strategy that removes a tree from here only tries for it
            TreeGates.writing();
            try {
                step = write.get();
            } finally {
                TreeGates.wrote();
                lock.writeLock().unlock();
            }
            if (step.done) {
                return step.result;
            }
            if (step.busy != null) {
                if (!mayWait || forest.mustNotWait()) {
                    throw new IllegalStateException("a tree this write needs is in use, and this thread must not wait "
                                                    + "for it: " + TreeGates.WHY_NOT_WAIT);
                }
                if (step.alone) {
                    TreeGates.awaitAlone(step.busy);
                } else {
                    TreeGates.await(step.busy);
                }
            }
        }
    }

    /** What one attempt at a write came to: its result, a tree to wait for, or neither, to try again at once. */
    private record Step<T>(boolean done, T result, SpatialIndex<?, ?, ?> busy, boolean alone) {
        private static <T> Step<T> done(T result) {
            return new Step<>(true, result, null, false);
        }

        private static <T> Step<T> await(SpatialIndex<?, ?, ?> busy) {
            return new Step<>(false, null, busy, false);
        }

        /** Wait until the gate is free to be held exclusively. */
        private static <T> Step<T> awaitAlone(SpatialIndex<?, ?, ?> busy) {
            return new Step<>(false, null, busy, true);
        }

        private static <T> Step<T> again() {
            return new Step<>(false, null, null, false);
        }
    }
    
    /** What came of a move to another tree. */
    private enum Migration {
        MOVED,
        /** The tree the record names no longer holds the entity: the record is dropped. */
        DROPPED,
        /** The same, but the record has changed since it was read: look again. */
        RECORD_CHANGED
    }

    /**
     * Move an entity to another tree at a new position. The caller holds the write lock.
     *
     * @param location the record of the entity, as read
     */
    private Migration migrate(ID entityId, TreeLocation location, TreeNode<Key, ID, Content> from,
                              TreeNode<Key, ID, Content> to, Point3f newPosition) {
        var currentIndex = from.getSpatialIndex();
        var newIndex = to.getSpatialIndex();
        // A record of an entity its tree no longer holds: there is nothing to move, and an insert would file one with
        // no content
        if (!currentIndex.containsEntity(entityId)) {
            return dropStaleRecord(entityId, location) ? Migration.DROPPED : Migration.RECORD_CHANGED;
        }
        // An insert would keep the entity the new tree holds under this ID, and the move would then drop this one
        if (newIndex.containsEntity(entityId)) {
            throw new IllegalStateException("Entity " + entityId + " stays in tree " + from.getTreeId() + ": tree "
                                            + to.getTreeId() + " already holds that ID");
        }
        var oldPosition = currentIndex.getEntityPosition(entityId);
        var delta = new Vector3f();
        if (oldPosition != null) {
            delta.sub(newPosition, oldPosition);
        }
        // All that moves with the entity, read before the new tree is locked
        var read = EntityCopy.of(currentIndex, entityId, oldPosition);
        if (read == null) {
            // removed by another writer while it was read: as for a record of an entity its tree no longer holds
            return dropStaleRecord(entityId, location) ? Migration.DROPPED : Migration.RECORD_CHANGED;
        }
        var copy = read.movedTo(newPosition).reachedFromRoot();
        var shape = read.shape();

        // Into the new tree first: the old one gives the entity up only once the new one holds it. A listener failure of
        // either tree is held until the move is made, so anything else that throws is a write that did not finish
        var sourceHeld = currentIndex.getEntityManager().holdListenerFailures();
        var held = newIndex.getEntityManager().holdListenerFailures();
        Throwable thrown = null;
        try {
            // The caller's shape object goes to the new tree and is moved there. The old tree is given a copy of it
            // first, so that nothing there reads the object while it moves. A tree that refuses the moved shape leaves
            // the object as it was: where it is was saved first
            var putBack = shape == null ? null : shape.savePlacement();
            var swapped = false;
            var copied = false;
            try {
                if (shape != null) {
                    currentIndex.setCollisionShape(entityId, shape.copy(), read.kept());
                    swapped = true;
                }
                copy.into(newIndex, () -> copy.fileInto(newIndex), () -> {
                    if (shape != null) {
                        shape.translate(delta);
                        newIndex.setCollisionShape(entityId, shape, copy.kept());
                    }
                    newIndex.getEntityManager().recordDynamicsSample(entityId, newPosition);
                }, forest.probe);
                copied = true;
            } finally {
                if (!copied && swapped) {
                    putBack.run();
                    currentIndex.setCollisionShape(entityId, shape, read.kept());
                }
            }
            forest.probe.copied();
            try {
                to.expandGlobalBounds(new EntityBounds(newPosition, newPosition));
                var reached = newIndex.getEntityBounds(entityId);
                if (reached != null) {
                    to.expandGlobalBounds(reached);
                }
                forest.entityCopied(to.getTreeId(), entityId, newPosition);
            } finally {
                try {
                    // notes the move, and takes the records of every manager along
                    Forest.depart(entityId, currentIndex, newIndex, newPosition, copy.bounds());
                    forest.probe.noted();
                    currentIndex.removeEntity(entityId);
                    forest.probe.removed();
                } finally {
                    forest.entityReleased(from.getTreeId(), entityId);
                }
            }
        } catch (Throwable e) {
            thrown = e;
            throw e;
        } finally {
            try {
                held.closeAfter(thrown);
            } catch (Throwable e) {
                thrown = e;
                throw e;
            } finally {
                sourceHeld.closeAfter(thrown);
            }
        }
        return Migration.MOVED;
    }

    /**
     * A record of an entity its tree no longer holds is dropped, if it is still as it was read. The caller holds the
     * write lock.
     *
     * @return whether it was dropped
     */
    private boolean dropStaleRecord(ID entityId, TreeLocation seen) {
        if (!entityLocations.remove(entityId, seen)) {
            return false;
        }
        log.warn("Entity {} is no longer in tree {}: its record is dropped", entityId, seen.getTreeId());
        return true;
    }

    /**
     * Get the tree location for an entity.
     *
     * @param entityId the entity ID
     * @return the tree location, or null if not found
     */
    public TreeLocation getEntityLocation(ID entityId) {
        lock.readLock().lock();
        try {
            return entityLocations.get(entityId);
        } finally {
            lock.readLock().unlock();
        }
    }
    
    /**
     * Get all entity IDs in the forest.
     *
     * @return set of all entity IDs
     */
    public Set<ID> getAllEntityIds() {
        lock.readLock().lock();
        try {
            return new HashSet<>(entityLocations.keySet());
        } finally {
            lock.readLock().unlock();
        }
    }
    
    /**
     * Get entity IDs by tree.
     *
     * @param treeId the tree ID
     * @return list of entity IDs in the specified tree
     */
    public List<ID> getEntitiesInTree(String treeId) {
        lock.readLock().lock();
        try {
            return entityLocations.entrySet().stream()
                .filter(entry -> entry.getValue().getTreeId().equals(treeId))
                .map(Map.Entry::getKey)
                .collect(Collectors.toList());
        } finally {
            lock.readLock().unlock();
        }
    }
    
    /**
     * Get the total entity count across all trees.
     *
     * @return the total entity count
     */
    public int getEntityCount() {
        lock.readLock().lock();
        try {
            return entityLocations.size();
        } finally {
            lock.readLock().unlock();
        }
    }
    
    /**
     * Check if an entity exists in the forest.
     *
     * @param entityId the entity ID
     * @return true if the entity exists
     */
    public boolean containsEntity(ID entityId) {
        lock.readLock().lock();
        try {
            return entityLocations.containsKey(entityId);
        } finally {
            lock.readLock().unlock();
        }
    }
    
    /**
     * Get entity content by ID.
     *
     * @param entityId the entity ID
     * @return the entity content; null if the entity is not held, or if it is held and has no content
     */
    public Content getEntityContent(ID entityId) {
        lock.readLock().lock();
        try {
            while (true) {
                var location = entityLocations.get(entityId);
                if (location == null) {
                    return null;
                }
                forest.probe.recorded();

                var tree = forest.getTree(location.getTreeId());
                var content = tree == null ? null : tree.getSpatialIndex().getEntity(entityId);
                // A move changes the record before it takes the entity out of the tree the record named: with the same
                // record still there, the tree does not hold it because nothing does
                if (content != null || entityLocations.get(entityId) == location) {
                    return content;
                }
            }
        } finally {
            lock.readLock().unlock();
        }
    }
    
    /**
     * Get entity position by ID.
     *
     * @param entityId the entity ID
     * @return the entity position, or null if not found
     */
    public Point3f getEntityPosition(ID entityId) {
        lock.readLock().lock();
        try {
            var location = entityLocations.get(entityId);
            return location != null ? location.getPosition() : null;
        } finally {
            lock.readLock().unlock();
        }
    }
    
    /**
     * Generate a new entity ID.
     *
     * @return a new unique entity ID
     */
    public ID generateEntityId() {
        return idGenerator.generateID();
    }
    
    /**
     * Clear all entities from all trees, those written straight into a tree's index included. Every entity manager of
     * the forest forgets them, and they are no longer counted in density tracking. A change listener that fails does not
     * stop this: every tree is cleared, and then the failure is thrown, an {@code Error} before an exception, the others
     * suppressed under it.
     *
     * @throws IllegalStateException if a tree is held by a split, a merge or a removal and the calling thread must not
     *                               wait for it, as for {@link #insert}; nothing is cleared
     */
    public void clear() {
        var mayWait = mayWait();
        var emptied = new ArrayList<String>();
        var failure = writing(mayWait, () -> clearStep(emptied));
        // The other managers, once this write is done
        emptied.forEach(forest::treeEmptied);

        if (failure instanceof Error error) {
            throw error;
        }
        if (failure != null) {
            throw (RuntimeException) failure;
        }
        log.info("Cleared all entities from forest");
    }

    /** One attempt at clearing every tree. The caller holds the write lock. */
    private Step<Throwable> clearStep(List<String> emptied) {
        var trees = forest.getAllTrees();
        var indexes = new ArrayList<SpatialIndex<Key, ID, Content>>(trees.size());
        // A split tree holds nothing as a rule. One that does is held exclusively, since its index takes writes only
        // from the holder of its gate
        var stranded = new ArrayList<SpatialIndex<Key, ID, Content>>();
        for (var tree : trees) {
            var index = tree.getSpatialIndex();
            try (var probe = TreeGates.tryShared(List.of(index))) {
                if (probe == null) {
                    return Step.await(index);
                }
            }
            if (tree.isSubdivided() && index.entityCount() > 0) {
                try (var probe = TreeGates.exclusive(List.of(index), false)) {
                    if (probe == null) {
                        return Step.awaitAlone(index);
                    }
                }
                stranded.add(index);
            } else {
                indexes.add(index);
            }
        }
        try (var alone = TreeGates.exclusive(stranded, false); var gates = TreeGates.tryShared(indexes)) {
            // A split finished since the trees were listed has put entities into trees not listed
            if (alone == null || gates == null
                || !new HashSet<>(forest.getAllTrees()).equals(new HashSet<>(trees))) {
                return Step.again();
            }
            Throwable failure = null;
            for (var tree : trees) {
                var index = tree.getSpatialIndex();
                var held = new ArrayList<>(index.getEntitiesWithPositions().keySet());
                try {
                    if (!tree.isSubdivided() || !held.isEmpty()) {
                        index.clear();
                    }
                } catch (RuntimeException | Error e) {
                    failure = gather(failure, e);
                }
                held.stream()
                    .filter(entityId -> !index.containsEntity(entityId))
                    .forEach(entityId -> forest.entityReleased(tree.getTreeId(), entityId));
                forget(tree.getTreeId());
                emptied.add(tree.getTreeId());
            }
            return Step.done(failure);
        }
    }

    /** The failure to throw of the two, the other suppressed under it: an {@code Error}, else the earlier one. */
    private static Throwable gather(Throwable first, Throwable next) {
        if (first == null || first == next) {
            return next;
        }
        if (next instanceof Error && !(first instanceof Error)) {
            next.addSuppressed(first);
            return next;
        }
        first.addSuppressed(next);
        return first;
    }
    
    /**
     * Get statistics about entity distribution across trees.
     *
     * @return map of tree ID to entity count
     */
    public Map<String, Integer> getEntityDistribution() {
        lock.readLock().lock();
        try {
            var distribution = new HashMap<String, Integer>();
            
            for (var entry : entityLocations.entrySet()) {
                var treeId = entry.getValue().getTreeId();
                distribution.merge(treeId, 1, Integer::sum);
            }
            
            return distribution;
        } finally {
            lock.readLock().unlock();
        }
    }
    
    @Override
    public String toString() {
        lock.readLock().lock();
        try {
            return String.format("ForestEntityManager[entities=%d, trees=%d, strategy=%s]",
                               entityLocations.size(), forest.getTreeCount(), 
                               assignmentStrategy.getClass().getSimpleName());
        } finally {
            lock.readLock().unlock();
        }
    }
}