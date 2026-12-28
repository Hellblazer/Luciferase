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

import com.hellblazer.luciferase.lucien.collision.CollisionShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityView;
import com.hellblazer.luciferase.lucien.visitor.TraversalStrategy;
import com.hellblazer.luciferase.lucien.visitor.TreeVisitor;

import javax.vecmath.Point3f;
import javax.vecmath.Tuple3i;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Multi-entity spatial indexing interface. This interface supports multiple entities per spatial node and entities
 * spanning multiple nodes.
 *
 * @param <ID>      The type of EntityID used for entity identification
 * @param <Content> The type of content stored with each entity
 * @author hal.hildebrand
 */
public interface SpatialIndex<Key extends SpatialKey<Key>, ID extends EntityID, Content> {

    /**
     * Get all nodes completely contained within a bounding volume: the nodes whose cell lies inside it, and every node
     * that lists an entity with bounds whose box lies inside it, when everything the node lists does.
     * <p>
     * The coordinate domain starts at 0 on each axis. For a volume that begins below it, {@code Tetree} throws
     * {@code IllegalArgumentException}; the other indices answer for the part inside the domain. The same holds for
     * {@link #bounding} and {@link #entitiesInRegion}.
     *
     * @param volume the bounding volume
     * @return stream of nodes contained within the volume
     */
    Stream<SpatialNode<Key, ID>> boundedBy(Spatial volume);

    // ===== Insert Operations =====

    /**
     * Get all nodes that intersect with a bounding volume: the nodes whose cell meets it, and every node that lists an
     * entity with bounds whose box meets it, wherever that node's cell is.
     * <p>
     * A cell the volume only touches is reported by {@code Tetree}, {@code PyramidIndex} and {@code Prism}.
     * {@code Octree} and {@code SFCArrayIndex} report a cell that a {@code Spatial.Cube} only touches when an entity in
     * it reaches the cube, and not for the cell alone.
     *
     * @param volume the bounding volume
     * @return stream of nodes that intersect the volume
     */
    Stream<SpatialNode<Key, ID>> bounding(Spatial volume);

    /**
     * Check if two specific entities are colliding
     *
     * @param entityId1 first entity
     * @param entityId2 second entity
     * @return collision pair if colliding, empty otherwise
     */
    Optional<CollisionPair<ID, Content>> checkCollision(ID entityId1, ID entityId2);

    /**
     * Configure bulk operation behavior.
     *
     * @param config the configuration to apply
     */
    void configureBulkOperations(BulkOperationConfig config);

    // ===== Lookup Operations =====

    /**
     * Check if an entity exists
     *
     * @param entityId the entity ID to check
     * @return true if the entity exists
     */
    boolean containsEntity(ID entityId);

    /**
     * Whether the node at {@code spatialIndex} is INTERNAL — i.e. it has been subdivided and has child nodes.
     * A stored key with no children is a leaf. Used by 2:1-balance checking to distinguish a real leaf element
     * from a retained internal parent (Luciferase-hthxs): a parent that has already been subdivided so its finer
     * children cover the boundary is not itself a 2:1 element. The default returns {@code false} (flat / no
     * child tracking); tree indices that retain parents on subdivision override it.
     *
     * @param spatialIndex the spatial key to test
     * @return true if the node exists and has children (internal); false if it is a leaf or absent
     */
    default boolean hasChildren(Key spatialIndex) {
        return false;
    }

    /**
     * Enable bulk loading mode. In this mode, node subdivisions are deferred until finalizeBulkLoading() is called.
     */
    void enableBulkLoading();

    // ===== Entity Management =====

    /**
     * The smallest occupied node whose cell holds the whole of the volume's bounding box.
     *
     * @param volume the volume to enclose
     * @return the node of the finest level whose cell holds the box, or null if no occupied node's cell does
     */
    SpatialNode<Key, ID> enclosing(Spatial volume);

    /**
     * Find the enclosing node at a specific level
     *
     * @param point the point to enclose
     * @param level the refinement level
     * @return the enclosing node at that level
     */
    SpatialNode<Key, ID> enclosing(Tuple3i point, byte level);

    /**
     * Find all entities within a bounding region: an entity with bounds whose box meets it, and one without whose
     * position is in it.
     *
     * @param region the bounding region
     * @return list of entity IDs in the region
     */
    List<ID> entitiesInRegion(Spatial.Cube region);

    /**
     * Get the total number of entities stored
     *
     * @return the number of unique entities
     */
    int entityCount();
    
    /**
     * Clear all entities and nodes from the spatial index.
     * After this operation, the index will be empty.
     */
    void clear();

    /**
     * Finalize bulk loading mode and process any deferred subdivisions. The ghost update that follows runs under the
     * write lock; when it fails, this throws with everything stored.
     */
    void finalizeBulkLoading();

    // ===== Entity Position/Bounds Queries =====

    /**
     * Find all collision pairs within the spatial index
     *
     * @return list of collision pairs
     */
    List<CollisionPair<ID, Content>> findAllCollisions();

    /**
     * Find collisions involving a specific entity
     *
     * @param entityId the entity to check
     * @return list of collision pairs involving this entity
     */
    List<CollisionPair<ID, Content>> findCollisions(ID entityId);

    /**
     * Find collisions within a spatial region
     *
     * @param region the region to check
     * @return list of collision pairs within the region
     */
    List<CollisionPair<ID, Content>> findCollisionsInRegion(Spatial region);

    /**
     * Find all entities that are visible within a view frustum. This performs frustum culling by testing spatial nodes
     * against the frustum planes.
     *
     * @param frustum the view frustum to test against
     * @return list of entity IDs that are potentially visible within the frustum
     */
    List<ID> frustumCullVisible(Frustum3D frustum);

    // ===== Spatial Queries =====

    /**
     * Get collision shape for an entity
     *
     * @param entityId the entity ID
     * @return the collision shape, or null if using default AABB
     */
    CollisionShape getCollisionShape(ID entityId);

    /**
     * Get content for multiple entity IDs
     *
     * @param entityIds list of entity IDs
     * @return the content of each id that is held, in the order asked: an id that is not held is left out, so the list
     * may be shorter than the ids, and an entity that has no content gives a null entry
     */
    List<Content> getEntities(List<ID> entityIds);

    /**
     * Get all entities with their positions
     *
     * @return unmodifiable map of entity IDs to positions
     */
    Map<ID, Point3f> getEntitiesWithPositions();

    /**
     * Get content for a specific entity ID. This is the ambiguous lookup: null means either that the entity is not held
     * or that it is held and has no content. A caller that must tell the two apart, or that also wants the position or
     * the bounds, uses {@link #getEntityView}, which answers in one read.
     *
     * @param entityId the entity ID
     * @return the content; null if the entity is not held, or if it is held and has no content
     */
    Content getEntity(ID entityId);

    /**
     * Get what the index holds of an entity: its content (null when it carries none), position and bounds, read together,
     * so that all three are of one state of the entity.
     *
     * @param entityId the entity ID
     * @return the view; empty if the entity is not held
     */
    Optional<EntityView<Content>> getEntityView(ID entityId);

    /**
     * Get the bounds of a specific entity
     *
     * @param entityId the entity ID
     * @return the entity's bounds, or null if not found or not set
     */
    EntityBounds getEntityBounds(ID entityId);

    // ===== Map Operations =====

    /**
     * Get the position of a specific entity
     *
     * @param entityId the entity ID
     * @return the entity's position, or null if not found
     */
    Point3f getEntityPosition(ID entityId);

    /**
     * Get the number of nodes an entity spans
     *
     * @param entityId the entity ID
     * @return the span count, or 0 if not found
     */
    int getEntitySpanCount(ID entityId);

    /**
     * The spatial keys at which an entity is stored (Luciferase-fhc9). Each key carries the entity's
     * refinement {@link SpatialKey#getLevel() level}; a point entity has a single location, a spanning entity
     * may have several. Used by load balancing to preserve an entity's level when migrating it between trees
     * (rather than re-inserting at a hardcoded level). The default throws; index types backed by an entity
     * manager override it.
     *
     * @param entityId the entity ID
     * @return the set of location keys, empty if the entity is absent
     */
    default Set<Key> getEntityLocations(ID entityId) {
        throw new UnsupportedOperationException(
            getClass().getSimpleName() + " does not support getEntityLocations");
    }

    /**
     * Get comprehensive statistics about the spatial index
     *
     * @return statistics object
     */
    EntityStats getStats();

    /**
     * All spatial keys currently in the index. Used by the ghost-boundary subsystem to iterate over local
     * elements. RDR-008 P2 follow-up (bead Luciferase-703) — hoisted onto the public interface so
     * {@link com.hellblazer.luciferase.lucien.forest.ghost.GhostBoundaryDetector} and
     * {@link com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager} can speak this interface
     * instead of the concrete {@code AbstractSpatialIndex}.
     *
     * <p>Default throws {@link UnsupportedOperationException}; the in-tree {@code AbstractSpatialIndex} override
     * returns a defensive {@code HashSet} copy of the underlying skip-list keyset. The default exists so external
     * implementors of {@code SpatialIndex} that pre-date the P2 ghost extraction continue to compile; only code
     * paths that actually invoke ghost operations through such an implementation hit the throw.
     *
     * @return set of all spatial keys (defensive copy — callers may mutate)
     */
    default java.util.Set<Key> getSpatialKeys() {
        throw new UnsupportedOperationException(
            "getSpatialKeys() is not implemented for " + getClass().getName()
            + "; required for ghost-subsystem integration (RDR-008 P2 follow-up, bead Luciferase-703).");
    }

    /**
     * Whether the index currently contains the given spatial key. Used by the ghost-boundary subsystem to test
     * element existence without materializing the full key set. RDR-008 P2 follow-up (bead Luciferase-703).
     *
     * <p>Default delegates to {@link #getSpatialKeys()}: implementations that override either method get a
     * correct {@code containsSpatialKey} for free, but should override both for efficiency (the default
     * materialises the full key set per call).
     *
     * @param key the spatial key to check
     * @return true if the key is in the index
     */
    default boolean containsSpatialKey(Key key) {
        return getSpatialKeys().contains(key);
    }

    /**
     * Return the entity IDs stored at the given spatial key, in O(log N) time (backed by the underlying
     * {@code ConcurrentSkipListMap}). Used by the ghost-boundary subsystem to populate real entity content
     * without an O(N) stream scan (Luciferase-7wzml.2 H1 fix).
     *
     * <p>Default throws {@link UnsupportedOperationException}; {@code AbstractSpatialIndex} overrides with a
     * direct map lookup. The default exists so external implementors that pre-date this method continue to compile;
     * only ghost-subsystem code paths that call it on non-overriding implementations hit the throw.
     *
     * @param key the spatial key to look up
     * @return set of entity IDs at the key (defensive copy), or empty set if the key is absent
     */
    default Set<ID> getEntityIdsAt(Key key) {
        throw new UnsupportedOperationException(
            "getEntityIdsAt() is not implemented for " + getClass().getName()
            + "; required for ghost-subsystem integration (Luciferase-7wzml.2 H1).");
    }

    /**
     * Refine (subdivide) the node at the given spatial key by one level, on demand.
     *
     * <p>Luciferase-m27q (2:1 balance B10c). Unlike the entity-threshold and deferred bulk-loading subdivision
     * paths, this refines a specific node immediately regardless of its entity count — the operation the
     * distributed 2:1-balance protocol needs when a local element is the coarser side of a boundary violation
     * (t8code's {@code t8_forest_balance_adapt} refines an element so its level increases by one). Entities at the
     * coarse key are redistributed to the appropriate child keys. The caller is responsible for any subsequent
     * ghost-layer re-synchronization.
     *
     * <p>The default is an unconditional no-op returning {@code false}; concrete indices override to perform the real
     * subdivision (those whose structure cannot subdivide, e.g. a flat SFC array, keep the no-op default).
     *
     * @param key the spatial key of the node to refine
     * @return true if a node was refined; false if the key was absent or already at maximum depth
     */
    default boolean subdivide(Key key) {
        return false;
    }

    /**
     * Check if a node exists at the given Morton index
     *
     * @param sfcIndex the sfc index to check
     * @return true if a node exists at that index
     */
    boolean hasNode(Key sfcIndex);

    // ===== k-Nearest Neighbor Operations =====

    /**
     * Insert content with auto-generated entity ID
     *
     * @param position the 3D position
     * @param level    the refinement level
     * @param content  the content to store; may be null, which is an entity all the same: it is held, counted and
     *                 answered by queries
     * @return the generated entity ID
     */
    ID insert(Point3f position, byte level, Content content);

    // ===== Ray Intersection Operations =====

    /**
     * Insert content with explicit entity ID. An entity already held under the id takes the position given and is filed
     * there as well as in the nodes it is in, each listing it once; it keeps its content and, when none are given, its
     * bounds. Use {@link #updateEntity} to move an entity.
     *
     * @param entityId the entity ID to use
     * @param position the 3D position
     * @param level    the refinement level
     * @param content  the content to store; may be null, which is an entity all the same: it is held, counted and
     *                 answered by queries
     */
    void insert(ID entityId, Point3f position, byte level, Content content);

    /**
     * Insert content with explicit entity ID and bounds (for spanning)
     *
     * @param entityId the entity ID to use
     * @param position the 3D position
     * @param level    the refinement level
     * @param content  the content to store; may be null, which is an entity all the same: it is held, counted and
     *                 answered by queries
     * @param bounds   the entity bounds for spanning calculations
     */
    void insert(ID entityId, Point3f position, byte level, Content content, EntityBounds bounds);

    /**
     * Insert multiple entities in a single batch operation. This is significantly more efficient than individual
     * insertions.
     *
     * <p>
     * The ghost update follows the store. It runs after the batch has let the write lock go, with two exceptions. A batch
     * that defers subdivision ({@code deferSubdivision}) synchronizes under the lock, in its
     * {@link #finalizeBulkLoading}, and then rebuilds the local boundary set after letting the lock go. A region of a
     * parallel insert holds the lock through all of it. A synchronization made under the lock waits for the other ranks
     * under it. If the tree of this index leaves its forest, or is split, while any part of the update runs without the
     * lock, the batch cannot be taken out and <b>stands</b>: a refused update is then logged and the call returns, and
     * any other failure is thrown with the batch still stored. A caller has no public way to detect a standing batch:
     * what tells it apart is internal to the library.
     *
     * <p>
     * With {@code deferSubdivision} the batch puts its splits off until it has stored: its own
     * {@link #finalizeBulkLoading} makes them before this returns, under the same hold of the write lock. A batch
     * inside the caller's own bulk load ({@link #enableBulkLoading}), whatever {@code deferSubdivision} says, returns
     * with them outstanding: the nodes over the split threshold are not split, hold all their entities, and are queried
     * as they are until the caller calls {@link #finalizeBulkLoading}. Nodes are also split during a load each time
     * 10,000 of them are waiting. A batch that goes to the stack-based builder defers nothing.
     *
     * @param positions the positions of entities to insert
     * @param contents  the contents to store (must be same length as positions)
     * @param level     the refinement level for all insertions
     * @return the generated entity IDs, the i-th for the i-th position. The list is empty when the batch goes to the
     *         stack-based builder and its configuration has {@code trackInsertedIds} off
     * @throws RuntimeException if storing or the ghost update fails; nothing of the batch is then stored, except as
     *                          above: what was is removed again, which change listeners see
     */
    List<ID> insertBatch(List<Point3f> positions, List<Content> contents, byte level);

    // ===== Collision Detection Operations =====

    /**
     * Insert multiple entities with bounds in a single batch operation. Supports entity spanning across multiple
     * nodes.
     *
     * <p>
     * The ghost update follows the store. It runs after the batch has let the write lock go, except for a batch that
     * defers subdivision ({@code deferSubdivision}), whose {@link #finalizeBulkLoading} holds the lock. If the tree of
     * this index leaves its forest, or is split, while the update runs without the lock, the batch cannot be taken out
     * and <b>stands</b>: a refused update is then logged and the call returns, and any other failure is thrown with the
     * batch still stored.
     *
     * @param bounds   the bounds of entities to insert
     * @param contents the contents to store (must be same length as bounds)
     * @param level    the refinement level for all insertions
     * @return list of generated entity IDs in the same order as inputs
     * @throws RuntimeException if storing or the ghost update fails; nothing of the batch is then stored, except as
     *                          above: what was is removed again, which change listeners see
     */
    List<ID> insertBatchWithSpanning(List<EntityBounds> bounds, List<Content> contents, byte level);

    /**
     * Find the k nearest neighbors to a query point
     *
     * @param queryPoint  the query point
     * @param k           the number of neighbors to find
     * @param maxDistance maximum distance to search, inclusive; 0 finds the entities exactly at the point
     * @return list of entity IDs sorted by distance, equal distances in ascending id order
     * @throws IllegalArgumentException if maxDistance is negative and k is positive
     */
    List<ID> kNearestNeighbors(Point3f queryPoint, int k, float maxDistance);

    /**
     * Look up all entities at a specific position. The answer is what the cell holding the position at the given level
     * holds: below a split node, the entities of the cell at that position further down; and, in Octree and Tetree,
     * the entities held by a coarser node (after a merge, or after an insert at a coarser level) whose position is in
     * the cell, or whose spanning bounds meet it.
     *
     * @param position the 3D position
     * @param level    the refinement level
     * @return list of entity IDs at that position
     */
    List<ID> lookup(Point3f position, byte level);

    /**
     * Get the total number of nodes in the spatial index
     *
     * @return the number of nodes
     */
    int nodeCount();

    /**
     * Stream all nodes in the spatial index
     *
     * @return stream of spatial nodes with their entity IDs
     */
    Stream<SpatialNode<Key, ID>> nodes();

    /**
     * The occupied spatial keys whose SFC order falls in the range {@code [fromKey, toKey]} (inclusivity per the
     * flags), in ascending SFC order (Luciferase-3uwx).
     *
     * <p>This is the SFC-subrange primitive for t8code-style owner-range ghost pruning: a descent maps a tree
     * node's contiguous descendant range {@code [firstDescendantAtLevel, lastDescendantAtLevel]} to the occupied
     * leaves it contains, so an entirely locally-owned subtree can be skipped without visiting its elements. The
     * default throws; index types backed by a navigable SFC map override it.
     *
     * @param fromKey       lower bound of the SFC subrange
     * @param fromInclusive whether {@code fromKey} itself is included
     * @param toKey         upper bound of the SFC subrange
     * @param toInclusive   whether {@code toKey} itself is included
     * @apiNote For {@code MortonKey}-backed indices, {@code MortonKey.compareTo} orders <em>level-first</em>
     *          then by Morton code, so a single call captures only the occupied keys stored at the same level
     *          as {@code fromKey}/{@code toKey}. A descent over a multi-level index must therefore group by
     *          level and query each level's contiguous code range separately (cross-level bounds silently
     *          return an empty or partial set, not an error).
     * @return the occupied keys in the subrange, in ascending SFC order
     * @throws UnsupportedOperationException if this index type does not expose a navigable SFC view
     * @throws IllegalArgumentException if {@code fromKey} sorts after {@code toKey} (propagated from the
     *                                  underlying navigable map's {@code subMap})
     */
    default NavigableSet<Key> spatialKeysInRange(Key fromKey, boolean fromInclusive, Key toKey,
                                                 boolean toInclusive) {
        throw new UnsupportedOperationException(
            getClass().getSimpleName() + " does not support spatialKeysInRange");
    }

    /**
     * The world-space AABB enclosing every occupied node's cell, derived from the actual stored contents
     * (Luciferase-36lp). This is <em>content-authoritative</em>: unlike a forest's maintained tree bounds (which
     * are only expanded on the {@code ForestEntityManager} insert path), this reflects whatever is actually in
     * the index regardless of how it was inserted (including direct {@link #insert} calls). It is the sound basis
     * for forest-level spatial routing — skipping trees whose occupied region cannot overlap a query cell.
     *
     * <p>The default returns {@code null} ("unknown bounds"); callers must treat {@code null} as "cannot route,
     * do not skip" so an index that lacks this view is never silently excluded. Use {@link #entityCount()} to
     * detect a genuinely empty index. An implementation that does NOT override this method therefore runs
     * <em>without</em> the routing optimization: every non-empty tree backed by it is probed regardless of
     * spatial position (correct, just unpruned). {@link AbstractSpatialIndex} provides a content-derived override.
     *
     * @return the occupied-cell AABB, or {@code null} if empty or unknown
     */
    default VolumeBounds getOccupiedBounds() {
        return null;
    }

    /**
     * Find all entities intersected by a ray, sorted by distance
     *
     * @param ray the ray to test
     * @return list of ray intersections sorted by distance along the ray
     */
    List<RayIntersection<ID, Content>> rayIntersectAll(Ray3D ray);

    // ===== Statistics =====

    /**
     * Find the first entity intersected by a ray
     *
     * @param ray the ray to test
     * @return the first intersection, or empty if no intersection
     */
    Optional<RayIntersection<ID, Content>> rayIntersectFirst(Ray3D ray);

    /**
     * Find all entities intersected by a ray within a maximum distance
     *
     * @param ray         the ray to test
     * @param maxDistance maximum distance along the ray
     * @return list of ray intersections within the distance, sorted by distance
     */
    List<RayIntersection<ID, Content>> rayIntersectWithin(Ray3D ray, float maxDistance);

    /**
     * Remove an entity from all nodes
     *
     * @param entityId the entity ID to remove
     * @return true if the entity was removed
     */
    boolean removeEntity(ID entityId);

    // ===== Bulk Operations =====

    /**
     * Set collision shape for an entity. If not set, AABB will be used for collision detection. The shape gives the
     * entity its box, in place of any box it had; a box given after the shape stands and moves with the entity, and one
     * set to null stays null when it moves. Null removes the shape and the box it gave, not a box the caller gave. An
     * entity whose box changes is filed again by it.
     *
     * @param entityId the entity ID
     * @param shape    the collision shape (null to use AABB)
     */
    void setCollisionShape(ID entityId, CollisionShape shape);

    /**
     * Traverse the spatial tree using the visitor pattern. The visitor's {@code level} is the depth from the root:
     * each root node reports 0, whatever its key level. {@link TreeVisitor#getMaxDepth()} limits depth below the roots.
     *
     * @param visitor  The visitor to apply to each node
     * @param strategy The traversal strategy to use
     */
    void traverse(TreeVisitor<Key, ID, Content> visitor, TraversalStrategy strategy);

    /**
     * Traverse the spatial tree starting from a specific node. The start node reports its own key level
     * ({@code SpatialKey#getLevel()}) as the visitor's {@code level} and its descendants one more per generation.
     * {@link TreeVisitor#getMaxDepth()} limits the depth below the start node, not the reported level.
     *
     * @param visitor        The visitor to apply to each node
     * @param strategy       The traversal strategy to use
     * @param startNodeIndex The spatial index of the starting node
     */
    void traverseFrom(TreeVisitor<Key, ID, Content> visitor, TraversalStrategy strategy, Key startNodeIndex);

    /**
     * Traverse the nodes of the given region. The region is cut by the range query of the volume's bounding box, which
     * over-includes: nodes outside the volume, and outside its box, may be visited, so test entities against the region
     * where that matters. Each node so found that is not already visited
     * as a descendant of an earlier one starts a traversal and reports its own key level as the visitor's
     * {@code level}. {@link TreeVisitor#getMaxDepth()} limits depth below each such start node, so a node pruned by
     * it can still be visited as a start of its own.
     *
     * @param visitor  The visitor to apply to each node
     * @param region   The spatial region to constrain traversal
     * @param strategy The traversal strategy to use
     */
    void traverseRegion(TreeVisitor<Key, ID, Content> visitor, Spatial region, TraversalStrategy strategy);

    /**
     * Update an entity's position.
     * <p>
     * With DSOC enabled on the index, a move of an entity that is hidden behind a valid temporal bounding volume may
     * be deferred: the call returns, and position queries, k-NN, range, ray and collision queries see the previous
     * position until the deferral ends (the entity is visible at the new position, the TBV expires, DSOC is switched
     * off or skipped for a cull, or the entity is updated again), when the move is applied. See
     * {@code AbstractSpatialIndex#updateEntity}.
     *
     * @param entityId    the entity ID
     * @param newPosition the new position
     * @param level       the refinement level
     */
    void updateEntity(ID entityId, Point3f newPosition, byte level);

    /**
     * Node wrapper that provides uniform access to spatial data with multiple entities
     */
    record SpatialNode<Key extends SpatialKey<Key>, ID extends EntityID>(Key sfcIndex, Set<ID> entityIds) {
    }

    // ===== Tree Traversal =====

    /**
     * Statistics about the spatial index with entity information
     */
    record EntityStats(int nodeCount, int entityCount, int totalEntityReferences, int maxDepth) {
        /**
         * Calculate the average entities per node
         */
        public double averageEntitiesPerNode() {
            return nodeCount > 0 ? (double) totalEntityReferences / nodeCount : 0.0;
        }

        /**
         * Calculate the entity spanning factor (how many nodes per entity on average)
         */
        public double entitySpanningFactor() {
            return entityCount > 0 ? (double) totalEntityReferences / entityCount : 0.0;
        }
    }

    /**
     * Result of a ray-entity intersection test
     *
     * @param <ID>      The type of EntityID used for entity identification
     * @param <Content> The type of content stored with each entity
     */
    record RayIntersection<ID extends EntityID, Content>(ID entityId, Content content, float distance,
                                                         Point3f intersectionPoint, Vector3f normal,
                                                         EntityBounds bounds)
    implements Comparable<RayIntersection<ID, Content>> {

        /**
         * Compare intersections by distance for sorting
         */
        @Override
        public int compareTo(RayIntersection<ID, Content> other) {
            return Float.compare(this.distance, other.distance);
        }

        /**
         * Get the entity position (may differ from intersection point for bounded entities)
         */
        public Point3f getEntityPosition() {
            if (bounds != null) {
                // Return center of bounds
                return new Point3f((bounds.getMinX() + bounds.getMaxX()) / 2, (bounds.getMinY() + bounds.getMaxY()) / 2,
                                   (bounds.getMinZ() + bounds.getMaxZ()) / 2);
            }
            return intersectionPoint;
        }

        /**
         * Check if this intersection has bounds information
         */
        public boolean hasBounds() {
            return bounds != null;
        }
    }

    /**
     * Result of a collision detection between two entities
     *
     * @param <ID>      The type of EntityID used for entity identification
     * @param <Content> The type of content stored with each entity
     */
    record CollisionPair<ID extends EntityID, Content>(ID entityId1, Content content1, EntityBounds bounds1,
                                                       ID entityId2, Content content2, EntityBounds bounds2,
                                                       Point3f contactPoint, Vector3f contactNormal,
                                                       float penetrationDepth, List<Point3f> contactManifold)
    implements Comparable<CollisionPair<ID, Content>> {

        // Luciferase-zz8xp: the multi-point contact manifold (from CollisionShape.CollisionResult.contactManifold)
        // is carried through the spatial-index collision path so an angular resolver can distribute impulse across
        // the real contact area. The default CollisionSystem resolver is linear and ignores it; see CollisionSystem.
        // Manifold contact points are positions, so the create() swap does NOT negate them (only the normal flips).
        public CollisionPair {
            contactManifold = contactManifold != null ? List.copyOf(contactManifold) : List.of();
        }

        /**
         * Create a collision pair ensuring consistent ordering (smaller ID first), with an empty contact manifold.
         */
        public static <ID extends EntityID, Content> CollisionPair<ID, Content> create(ID id1, Content content1,
                                                                                       EntityBounds bounds1, ID id2,
                                                                                       Content content2,
                                                                                       EntityBounds bounds2,
                                                                                       Point3f contactPoint,
                                                                                       Vector3f contactNormal,
                                                                                       float penetrationDepth) {
            return create(id1, content1, bounds1, id2, content2, bounds2, contactPoint, contactNormal,
                          penetrationDepth, List.of());
        }

        /**
         * Create a collision pair ensuring consistent ordering (smaller ID first), carrying a contact manifold.
         */
        public static <ID extends EntityID, Content> CollisionPair<ID, Content> create(ID id1, Content content1,
                                                                                       EntityBounds bounds1, ID id2,
                                                                                       Content content2,
                                                                                       EntityBounds bounds2,
                                                                                       Point3f contactPoint,
                                                                                       Vector3f contactNormal,
                                                                                       float penetrationDepth,
                                                                                       List<Point3f> contactManifold) {
            // Ensure consistent ordering for deduplication
            if (id1.compareTo(id2) > 0) {
                // Swap entities and invert normal (manifold points are positions — left unchanged)
                Vector3f invertedNormal = new Vector3f(contactNormal);
                invertedNormal.negate();
                return new CollisionPair<>(id2, content2, bounds2, id1, content1, bounds1, contactPoint, invertedNormal,
                                           penetrationDepth, contactManifold);
            }
            return new CollisionPair<>(id1, content1, bounds1, id2, content2, bounds2, contactPoint, contactNormal,
                                       penetrationDepth, contactManifold);
        }

        /**
         * Compare collision pairs by penetration depth (deeper collisions first)
         */
        @Override
        public int compareTo(CollisionPair<ID, Content> other) {
            return Float.compare(other.penetrationDepth, this.penetrationDepth);
        }

        /**
         * Get the other entity in this collision
         */
        public ID getOtherEntity(ID entityId) {
            if (entityId1.equals(entityId)) {
                return entityId2;
            } else if (entityId2.equals(entityId)) {
                return entityId1;
            }
            throw new IllegalArgumentException("Entity not involved in this collision: " + entityId);
        }

        /**
         * Check if both entities have bounds (not point entities)
         */
        public boolean hasBounds() {
            return bounds1 != null && bounds2 != null;
        }

        /**
         * Check if this collision involves a specific entity
         */
        public boolean involves(ID entityId) {
            return entityId1.equals(entityId) || entityId2.equals(entityId);
        }
    }
}
