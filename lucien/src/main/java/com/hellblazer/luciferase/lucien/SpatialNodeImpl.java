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

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;

import javax.vecmath.Point3f;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * Implementation of SpatialNodeStorage providing common functionality for spatial index nodes. This class
 * handles entity storage, child tracking, and threshold checking. Converges on the Octree implementation approach with
 * fine-grained child tracking using a bitmask.
 *
 * Thread Safety: This class uses CopyOnWriteArrayList for entity storage, making iteration thread-safe.
 * However, structural modifications (add/remove) still rely on external synchronization provided by
 * AbstractSpatialIndex's read-write lock.
 *
 * @param <ID> The type of EntityID used for entity identification
 * @author hal.hildebrand
 */
public class SpatialNodeImpl<ID extends EntityID> implements SpatialNodeStorage<ID> {

    protected final int      maxEntitiesBeforeSplit;
    protected final CopyOnWriteArrayList<ID> entityIds;
    protected       byte     childrenMask = 0;

    // The entities this node holds because their bounds span its cell (see addSpanningEntity); null while it holds none
    private java.util.Set<ID> spanning = null;

    // A split the index declined because every entity mapped to one child (see recordDeclinedSplit). Read and written
    // only under the index's write lock, like the rest of the node's structure.
    private int     splitDeclinedAtCount = 0;
    private SpatialKey<?> splitDeclinedChild = null;
    private boolean splitChildRetryUsed  = false;

    // The union of the bounds of the entities listed here, computed when a query first needs it (see boundsUnion). The
    // version changes with the list, and when the index says that the bounds of a listed entity changed.
    private record Union(long version, EntityBounds box) {
    }

    private volatile long    unionVersion;
    private volatile Union   union;
    // Set by the first read of the union: until then a change has nothing to invalidate
    private volatile boolean unionRead;
    // Listed entities that record no location here (see stopKeepingUnionFor); null while there has been none
    private volatile java.util.Set<ID> untold;

    // The box of the cell the node is filed under. It holds while the node stays under that key; a node goes back to the
    // index's pool and out again under another key, so clear() forgets it.
    private volatile Spatial cellBox;

    /**
     * Create a node with default max entities (10)
     */
    public SpatialNodeImpl() {
        this(10);
    }

    /**
     * Create a node with specified max entities before split
     *
     * @param maxEntitiesBeforeSplit threshold for subdivision
     */
    public SpatialNodeImpl(int maxEntitiesBeforeSplit) {
        if (maxEntitiesBeforeSplit <= 0) {
            throw new IllegalArgumentException("Max entities before split must be positive");
        }
        this.maxEntitiesBeforeSplit = maxEntitiesBeforeSplit;
        this.entityIds = new CopyOnWriteArrayList<>();
    }

    @Override
    public boolean addEntity(ID entityId) {
        if (entityId == null) {
            throw new IllegalArgumentException("Entity ID cannot be null");
        }
        // An entity added by any path other than an insert at this node's position (spanning, redistribution, a
        // balancer) may map to another child than the one the declined split saw, so the record no longer holds.
        clearDeclinedSplit();
        return addEntityKeepingSplitRecord(entityId);
    }

    /**
     * Add an entity the way {@link #addEntity} does, but keep the record of a declined split. Only the insert at this
     * node's own position uses it: that caller compares the new entity's child cell with the record afterwards
     * ({@link #shouldRetrySplit}), so the record stays valid.
     * <p>
     * A node lists an entity once however often it is added: an insert under an id the node has, and a split retried
     * after a failure, add it again.
     *
     * @return whether the node is now over its split threshold
     */
    public boolean addEntityKeepingSplitRecord(ID entityId) {
        if (entityId == null) {
            throw new IllegalArgumentException("Entity ID cannot be null");
        }
        entityIds.addIfAbsent(entityId);
        invalidateBoundsUnion();
        return shouldSplit();
    }

    /**
     * The union of the bounds of the entities listed here, or {@code null} when none of them has bounds. A query that
     * goes by cells reaches an entity whose box reaches out of its cell through this box. The result is kept until the
     * list changes or {@link #invalidateBoundsUnion} is called, so it costs the node's entities once per change and not
     * once per query.
     *
     * @param boundsOf the bounds of an entity, {@code null} for one that has none
     */
    public EntityBounds boundsUnion(Function<ID, EntityBounds> boundsOf) {
        // before the bounds are read: a writer that still sees false changed them before this read
        unionRead = true;
        // whether an entity is untold of before the version: keepUnionFor moves the version before it takes the entity
        // off, so a read that no longer finds it there finds the union held out of date
        var unknown = untold;
        var orphaned = unknown != null && !unknown.isEmpty();
        var version = unionVersion;
        var held = union;
        if (held != null && held.version() == version && !orphaned) {
            return held.box();
        }
        float loX = Float.MAX_VALUE, loY = Float.MAX_VALUE, loZ = Float.MAX_VALUE;
        float hiX = -Float.MAX_VALUE, hiY = -Float.MAX_VALUE, hiZ = -Float.MAX_VALUE;
        for (var entityId : entityIds) {
            var bounds = boundsOf.apply(entityId);
            if (bounds == null) {
                continue;
            }
            loX = Math.min(loX, bounds.getMinX());
            loY = Math.min(loY, bounds.getMinY());
            loZ = Math.min(loZ, bounds.getMinZ());
            hiX = Math.max(hiX, bounds.getMaxX());
            hiY = Math.max(hiY, bounds.getMaxY());
            hiZ = Math.max(hiZ, bounds.getMaxZ());
        }
        var box = loX > hiX ? null : new EntityBounds(new Point3f(loX, loY, loZ), new Point3f(hiX, hiY, hiZ));
        union = new Union(version, box);
        return box;
    }

    /**
     * A listed entity no longer records this node as a location, which only a write straight to the
     * {@code EntityManager} or to its {@code Entity} record does: a change of its bounds is not told to this node, so
     * while it is listed and not recorded again the union is made again for every query.
     */
    public synchronized void stopKeepingUnionFor(ID entityId) {
        if (untold == null) {
            untold = java.util.concurrent.ConcurrentHashMap.newKeySet();
        }
        untold.add(entityId);
    }

    /** The entity records this node as a location again (see {@link #stopKeepingUnionFor}). */
    public synchronized void keepUnionFor(ID entityId) {
        if (untold != null && untold.contains(entityId)) {
            // its bounds may have changed while this node was not told: the union held is not to be used, and the
            // version says so before the entity is off the list (see boundsUnion)
            unionVersion++;
            untold.remove(entityId);
        }
    }

    /**
     * The box of the node's cell, computed the first time it is asked for. A query that looks at every node does not
     * decode every key again.
     *
     * @param key     the key the node is filed under
     * @param compute the box of a key's cell
     */
    public <K> Spatial cellBox(K key, Function<K, Spatial> compute) {
        var held = cellBox;
        if (held == null) {
            cellBox = held = compute.apply(key);
        }
        return held;
    }

    /** Forget the union of the bounds: the list, or the bounds of an entity on it, changed. */
    public void invalidateBoundsUnion() {
        if (unionRead) {
            advanceUnionVersion();
        }
    }

    /**
     * The work of an invalidation, which a node whose union has never been read is spared: an index that has never held
     * a bounded entity reads no union.
     */
    protected synchronized void advanceUnionVersion() {
        unionVersion++;
    }

    /**
     * Add an entity that is held here because its bounds cover part of this node's cell. A split keeps it here: moving
     * it to the child at its position would take it out of the other cells it covers.
     */
    public void addSpanningEntity(ID entityId) {
        addEntity(entityId);
        if (spanning == null) {
            spanning = new java.util.HashSet<>(4);
        }
        spanning.add(entityId);
    }

    /** Whether the entity was added by {@link #addSpanningEntity}. */
    public boolean isSpanning(ID entityId) {
        return spanning != null && spanning.contains(entityId);
    }

    /**
     * Clear a bit in the children mask when a child is removed
     *
     * @param childIndex the child index (0-7)
     */
    public void clearChildBit(int childIndex) {
        if (childIndex < 0 || childIndex > 7) {
            throw new IllegalArgumentException("Child index must be 0-7");
        }
        childrenMask &= ~(1 << childIndex);
    }

    @Override
    public void clear() {
        clearEntities();
        childrenMask = 0;
        cellBox = null;
    }

    @Override
    public void clearEntities() {
        entityIds.clear();
        invalidateBoundsUnion();
        untold = null;
        spanning = null;
        clearDeclinedSplit();
    }

    @Override
    public boolean containsEntity(ID entityId) {
        if (entityId == null) {
            return false;
        }
        return entityIds.contains(entityId);
    }

    /**
     * Get the children mask indicating which children have nodes
     *
     * @return byte mask where bit i indicates child i exists
     */
    public byte getChildrenMask() {
        return childrenMask;
    }

    @Override
    public int getEntityCount() {
        return entityIds.size();
    }

    @Override
    public Collection<ID> getEntityIds() {
        // CopyOnWriteArrayList is thread-safe for iteration
        return Collections.unmodifiableList(entityIds);
    }
    
    /**
     * Get entity IDs as a Set
     * @return an unmodifiable Set containing all entity IDs
     */
    public java.util.Set<ID> getEntityIdsAsSet() {
        return Collections.unmodifiableSet(new java.util.HashSet<>(entityIds));
    }

    /**
     * Get the maximum entities allowed before split
     */
    public int getMaxEntitiesBeforeSplit() {
        return maxEntitiesBeforeSplit;
    }

    /**
     * Check if a specific child exists
     *
     * @param childIndex the child index (0-7)
     * @return true if the specified child exists
     */
    public boolean hasChild(int childIndex) {
        if (childIndex < 0 || childIndex > 7) {
            throw new IllegalArgumentException("Child index must be 0-7");
        }
        return (childrenMask & (1 << childIndex)) != 0;
    }

    /**
     * Check if this node has any children
     *
     * @return true if any child nodes exist
     */
    public boolean hasChildren() {
        return childrenMask != 0;
    }

    @Override
    public boolean isEmpty() {
        return entityIds.isEmpty();
    }

    @Override
    public boolean removeEntity(ID entityId) {
        if (entityId == null) {
            return false;
        }
        var removed = entityIds.remove(entityId);
        if (removed) {
            var unknown = untold;
            if (unknown != null) {
                unknown.remove(entityId);
            }
            invalidateBoundsUnion();
            if (spanning != null) {
                spanning.remove(entityId);
            }
        }
        // Removing an entity cannot make a declined split possible: the rest still share one child. But a node that
        // has shrunk to under half the declined count is a different node for the doubling rule, so start over.
        if (removed && splitDeclinedAtCount != 0 && entityIds.size() * 2 < splitDeclinedAtCount) {
            clearDeclinedSplit();
        }
        return removed;
    }

    /**
     * Whether the index should try to split this over-full node now. A split the index declined (every entity mapped to
     * one child, so splitting would only move them all down a level) is not tried again on every insert, because each
     * try rebuilds the redistribution map from all the entities. It is tried again when the entity count has doubled
     * since it was declined, and once when an entity arrives that maps to a different child than the one the declined
     * split found. Either way the number of tries for n inserts into one cell is O(log n).
     *
     * @param newEntityChild the child cell the entity just inserted maps to, found the way the index's subdivision
     *                       finds it; compared by {@code equals} with the cell recorded when the split was declined.
     *                       May be null when {@link #hasDeclinedSplit()} is false.
     */
    public boolean shouldRetrySplit(SpatialKey<?> newEntityChild) {
        if (splitDeclinedAtCount == 0) {
            return true;
        }
        if (getEntityCount() >= 2 * splitDeclinedAtCount) {
            return true;
        }
        return !splitChildRetryUsed && newEntityChild != null && !newEntityChild.equals(splitDeclinedChild);
    }

    /** Whether a declined split is on record, which is when the caller needs the new entity's child cell. */
    public boolean hasDeclinedSplit() {
        return splitDeclinedAtCount != 0;
    }

    /**
     * Record that the split was tried with the current entity count and declined.
     *
     * @param child the one child cell the subdivision found for every entity, which is why it declined
     */
    public void recordDeclinedSplit(SpatialKey<?> child) {
        // A second decline at the same or a later count after a different-child retry has used up that retry: until
        // the count doubles, only the doubling rule applies, so alternating cells cannot cause a try per insert.
        var wasRetry = splitDeclinedAtCount != 0 && getEntityCount() < 2 * splitDeclinedAtCount;
        splitChildRetryUsed = wasRetry;
        if (!wasRetry) {
            splitDeclinedAtCount = getEntityCount();
        }
        splitDeclinedChild = child;
    }

    /** Forget a declined split: the node was split, emptied, shrank, or is being reused. */
    public void clearDeclinedSplit() {
        splitDeclinedAtCount = 0;
        splitDeclinedChild = null;
        splitChildRetryUsed = false;
    }

    /**
     * Set a bit in the children mask to indicate a child exists
     *
     * @param childIndex the child index (0-7)
     */
    public void setChildBit(int childIndex) {
        if (childIndex < 0 || childIndex > 7) {
            throw new IllegalArgumentException("Child index must be 0-7");
        }
        childrenMask |= (1 << childIndex);
    }

    /**
     * Set whether this node has children (used during balancing operations)
     *
     * @param hasChildren true if this node has children
     */
    public void setHasChildren(boolean hasChildren) {
        if (hasChildren) {
            // Set at least one bit to indicate children exist
            if (childrenMask == 0) {
                childrenMask = 1; // Set first bit as a flag
            }
        } else {
            // Clear all bits
            childrenMask = 0;
        }
    }

    @Override
    public boolean shouldSplit() {
        return getEntityCount() > maxEntitiesBeforeSplit;
    }

    /**
     * Get mutable entity list for redistribution during splits. Protected for subclass internal use only
     *
     * @return the mutable list of entity IDs
     */
    protected List<ID> getMutableEntityIds() {
        return entityIds;
    }
}
