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
package com.hellblazer.luciferase.esvt.traversal;

/**
 * Receives every read {@link ESVTTraversal} makes of the node array and of the far-pointer table, so a layout can be
 * measured by what a traversal touches (Luciferase-r8jrw). Set with {@link ESVTTraversal#setAccessTrace}; with none
 * set the traversal does no extra work.
 *
 * <p>A read is reported when the traversal reads the node: the root, the node it visits, and a child it looks at (a
 * leaf for its contour, a non-leaf to read its type before it descends). A node's own child pointer is part of the
 * node and is not a second read.
 */
public interface ESVTAccessTrace {

    /** The traversal read the node at {@code index} of the node array. */
    void nodeRead(int index);

    /** The traversal read the entry at {@code index} of the far-pointer table. */
    void farPointerRead(int index);
}
