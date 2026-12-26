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
import com.hellblazer.luciferase.lucien.entity.EntityID;

/**
 * The points of a move at which a test can look, or stop the mover. Nothing in production sets one, and no probe may
 * take a lock.
 *
 * @author hal.hildebrand
 */
interface MoveProbe {

    MoveProbe NONE = new MoveProbe() {
    };

    /** The destination holds the entry, not yet its history or shape. The destination's write lock is held. */
    default void filed(AbstractSpatialIndex<?, ?, ?> destination, EntityID entity) {
    }

    /** A copy that failed is out of the destination again. The destination's write lock is held. */
    default void takenBack(AbstractSpatialIndex<?, ?, ?> destination, EntityID entity) {
    }

    /** The copy is complete and its hold has ended. No lock of an index is held by the copy. */
    default void copied() {
    }

    /** The departure has been noted. No lock of an index is held by the copy. */
    default void noted() {
    }

    /** The source no longer holds the entity. */
    default void removed() {
    }

    /** A manager has read an entity's record, and holds its own lock. */
    default void recorded() {
    }
}
