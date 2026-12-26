// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;

/**
 * What goes with an entity from one tree to another that no insert gives the new tree.
 *
 * @author hal.hildebrand
 */
final class Relocation {

    private Relocation() {
    }

    /** Give the tree that now holds the entity the movement history the tree it is leaving keeps of it. */
    static <Key extends SpatialKey<Key>, ID extends EntityID, Content> void carryDynamics(
    SpatialIndex<Key, ID, Content> from, SpatialIndex<Key, ID, Content> to, ID id) {
        if (from instanceof AbstractSpatialIndex<Key, ID, Content> source
        && to instanceof AbstractSpatialIndex<Key, ID, Content> target) {
            var dynamics = source.getEntityManager().getDynamics(id);
            if (dynamics != null) {
                target.getEntityManager().adoptDynamics(id, dynamics);
            }
        }
    }
}
