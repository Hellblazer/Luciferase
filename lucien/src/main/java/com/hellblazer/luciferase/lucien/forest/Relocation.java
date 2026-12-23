// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.MoveGate;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.collision.CollisionShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityDynamics;
import com.hellblazer.luciferase.lucien.entity.EntityID;

import javax.vecmath.Point3f;

/**
 * What an index holds of one entity, to be given to another index, and the move from one to the other.
 *
 * @author hal.hildebrand
 */
record Relocation<Content>(Content content, EntityBounds box, CollisionShape shape, EntityDynamics dynamics) {

    /**
     * Take an entity out of {@code from} and put it in {@code to} with everything {@code from} holds of it, behind the
     * gates of the forests the two belong to. When {@code to} refuses it, it goes back where it was.
     *
     * @param position where it is put; null to keep its position
     * @return where it was put, or null, having done nothing, when {@code from} does not hold it
     */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content> Point3f move(SpatialIndex<Key, ID, Content> from,
                                                                                  SpatialIndex<Key, ID, Content> to,
                                                                                  ID id, Point3f position, byte level) {
        return MoveGate.move(from, to, () -> {
            if (from instanceof AbstractSpatialIndex<Key, ID, Content> index) {
                index.applyDeferredMoves();
            }
            if (!from.containsEntity(id)) {
                return null;
            }
            var carried = of(from, id);
            var was = from.getEntityPosition(id);
            var at = position == null ? was : position;
            from.removeEntity(id);
            try {
                carried.insertInto(to, id, at, level);
            } catch (RuntimeException refused) {
                if (to.containsEntity(id)) {
                    to.removeEntity(id);
                }
                carried.insertInto(from, id, was, level);
                throw refused;
            }
            return at;
        });
    }

    /** What {@code index} holds of the entity. */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content> Relocation<Content> of(
    SpatialIndex<Key, ID, Content> index, ID id) {
        var dynamics = index instanceof AbstractSpatialIndex<Key, ID, Content> held ? held.getEntityManager()
                                                                                          .getDynamics(id) : null;
        return new Relocation<>(index.getEntity(id), index.getEntityBounds(id), index.getCollisionShape(id), dynamics);
    }

    /** Give the index that now holds the entity its collision shape, its box and its dynamics. */
    <Key extends SpatialKey<Key>, ID extends EntityID> void settle(SpatialIndex<Key, ID, Content> index, ID id) {
        if (shape != null) {
            index.setCollisionShape(id, shape);
        }
        if (index instanceof AbstractSpatialIndex<Key, ID, Content> holder) {
            if (shape != null) {
                // the shape's own box is not the entity's when the entity was given one after it
                holder.getEntityManager().setEntityBounds(id, box);
            }
            if (dynamics != null) {
                holder.getEntityManager().adoptDynamics(id, dynamics);
            }
        }
    }

    private <Key extends SpatialKey<Key>, ID extends EntityID> void insertInto(SpatialIndex<Key, ID, Content> index,
                                                                               ID id, Point3f position, byte level) {
        if (box == null) {
            index.insert(id, position, level, content);
        } else {
            index.insert(id, position, level, content, box);
        }
        settle(index, id);
        MoveGate.arrived(index, box != null ? box : new EntityBounds(position, position));
    }
}
