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

/**
 * The points of a forest query at which a test can look, or move an entity. Nothing in production sets one, and no probe
 * may take a lock.
 *
 * @author hal.hildebrand
 */
interface QueryProbe {

    QueryProbe NONE = new QueryProbe() {
    };

    /** The trees are listed, and none is read yet. */
    default void listed() {
    }

    /** A tree is about to be read: judged, and then locked and searched if it may answer. */
    default void beforeLock(String treeId) {
    }

    /** A tree has been judged, and is about to be locked and searched if it may answer. */
    default void judged(String treeId) {
    }

    /** A tree has been searched, and its read lock is still held. */
    default void searched(String treeId) {
    }

    /** A tree's read is over, its lock let go if it was taken. */
    default void afterUnlock(String treeId) {
    }

    /** The notes written since the last look have been collected. */
    default void walked(int round) {
    }

    /** The trees to read again have been chosen from those notes. */
    default void scanned(int round) {
    }
}
