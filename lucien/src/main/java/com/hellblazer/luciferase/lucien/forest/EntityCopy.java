/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.collision.CollisionShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityDynamics;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.KeptBox;

import javax.vecmath.Point3f;

/**
 * All that a copy of one entity takes with it, read from its source before the destination is locked: nothing done under
 * the destination's lock reads the source.
 * <p>
 * {@link #into} makes the copy under one hold of the destination's write lock, so that no other thread sees an entity
 * without its box, history or shape, and takes it back inside the hold if anything throws before the last write.
 *
 * @param position    where the copy is filed
 * @param bounds      the entity's box, spanned or not, or null
 * @param filingLevel the deepest level the entity is filed at, as a walk from the root gives it
 * @param spanLevel   the level the entity was spanned at, or -1
 * @param insertLevel the level the entity was asked for, or -1 when the source does not say
 * @param heldAt      the coarsest level the source holds the entity at
 * @param fromRoot    whether a lookup from the source's root finds the entity
 * @author hal.hildebrand
 */
record EntityCopy<ID extends EntityID, Content>(ID id, Content content, Point3f position, EntityBounds bounds,
                                                CollisionShape shape, KeptBox kept, EntityDynamics dynamics,
                                                int filingLevel, int spanLevel, int insertLevel, int heldAt,
                                                boolean fromRoot) {

    /**
     * Read {@code id} from {@code source}, to be filed at {@code position}, or null if the source no longer holds it once
     * it has been read: another writer removed it, and what was read of it may be empty. A removal that lands later, while
     * the copy is made, is not seen.
     */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content> EntityCopy<ID, Content> of(
    SpatialIndex<Key, ID, Content> source, ID id, Point3f position) {
        var content = source.getEntity(id);
        var bounds = source.getEntityBounds(id);
        var shape = source.getCollisionShape(id);
        var heldAt = source.getEntityLocations(id).stream().mapToInt(SpatialKey::getLevel).min().orElse(0);
        EntityCopy<ID, Content> copy;
        if (source instanceof AbstractSpatialIndex<Key, ID, Content> index) {
            var held = index.getEntityManager();
            copy = new EntityCopy<>(id, content, position, bounds, shape, held.getKeptBox(id), held.getDynamics(id),
                                    held.getFilingLevel(id), held.getSpanLevel(id), held.getInsertLevel(id), heldAt,
                                    index.isReachedFromRoot(id));
        } else {
            copy = new EntityCopy<>(id, content, position, bounds, shape, KeptBox.SHAPES, null, heldAt, -1, -1, heldAt,
                                    false);
        }
        // asked after every read: an entity removed before this may have left any of them empty
        return source.containsEntity(id) ? copy : null;
    }

    /** This copy filed at {@code to}: the box, and the box kept from before a shape, move with it. */
    EntityCopy<ID, Content> movedTo(Point3f to) {
        var movedBounds = bounds == null || position == null ? bounds : bounds.movedWith(position, to);
        var movedKept = position == null ? kept : kept.movedWith(position, to);
        return new EntityCopy<>(id, content, to, movedBounds, shape, movedKept, dynamics, filingLevel, spanLevel,
                                insertLevel, heldAt, fromRoot);
    }

    /** This copy, filed so that a lookup from the root of its destination finds it. */
    EntityCopy<ID, Content> reachedFromRoot() {
        return new EntityCopy<>(id, content, position, bounds, shape, kept, dynamics, filingLevel, spanLevel,
                                insertLevel, heldAt, true);
    }

    /** The level an entity held at {@code heldAt} levels is filed at, in a tree of this depth. */
    private static byte clamp(int level, byte maxDepth) {
        return (byte) Math.min(level, maxDepth);
    }

    /**
     * Put the entry into {@code target}, spanned if it was spanned in the source: from the root, no deeper than the level
     * it is filed at there, or else at the coarsest level it is held at. The level it was spanned at goes with it, so a
     * later split of the target, or a later move from the root, spans it that far again where its box has few enough
     * cells ({@link com.hellblazer.luciferase.lucien.Constants#MAX_SPANNING_CELLS}). The box goes in with the entry, so
     * no bounds listener is told of it, as for a new entity; only a spanned one decides where the entry is filed.
     */
    <Key extends SpatialKey<Key>> void fileInto(AbstractSpatialIndex<Key, ID, Content> target) {
        var maxDepth = target.getMaxDepth();
        var filing = clamp(filingLevel, maxDepth);
        // Only what was spanned: bounds given to an insert could spread over several nodes an entity held in one
        var spanned = spanLevel >= 0 ? bounds : null;
        if (fromRoot) {
            // The walk from the root stops where the target is not split, at the filing level at the deepest
            target.insertFromRoot(id, position, filing, content, spanned, bounds);
        } else {
            // At the level it is held, not the one it was spanned at, which no walk would bound here
            target.insertAsHeld(id, position, clamp(heldAt, maxDepth), filing, content, spanned, bounds);
        }
    }

    /** {@link #into} with the entry filed by {@link #fileInto} and the shape set as it was in the source. */
    <Key extends SpatialKey<Key>> void into(AbstractSpatialIndex<Key, ID, Content> target, MoveProbe probe) {
        into(target, () -> fileInto(target), () -> {
            if (shape != null) {
                // Setting a shape gives the entity the shape's box, and the source's may have been written since
                target.setCollisionShape(id, shape, kept);
            }
        }, probe);
    }

    /**
     * Make the copy under one hold of the target's write lock: {@code file} inserts the entry, then the level asked for,
     * the movement history, and last whatever {@code lastWrite} writes, which is the shape. Anything that throws before
     * the last write is done takes the copy back before the lock is let go.
     */
    <Key extends SpatialKey<Key>> void into(AbstractSpatialIndex<Key, ID, Content> target, Runnable file,
                                            Runnable lastWrite, MoveProbe probe) {
        var write = TreeGates.lockOf(target).writeLock();
        write.lock();
        try {
            var done = false;
            try {
                file.run();
                if (insertLevel >= 0) {
                    target.getEntityManager().adoptInsertLevel(id, clamp(insertLevel, target.getMaxDepth()));
                }
                probe.filed(target, id);
                if (dynamics != null) {
                    target.getEntityManager().adoptDynamics(id, dynamics);
                }
                lastWrite.run();
                done = true;
            } finally {
                if (!done) {
                    Forest.takeBack(target, id);
                    probe.takenBack(target, id);
                }
            }
        } finally {
            write.unlock();
        }
    }
}
