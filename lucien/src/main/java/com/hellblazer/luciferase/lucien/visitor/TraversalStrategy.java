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
package com.hellblazer.luciferase.lucien.visitor;

/**
 * Defines the strategy for traversing the spatial tree.
 *
 * @author hal.hildebrand
 */
public enum TraversalStrategy {
    /**
     * Depth-first search traversal. Visits children before siblings.
     */
    DEPTH_FIRST,

    /**
     * Breadth-first search traversal. The start nodes are queued first and the queue is drained once, so a node is
     * visited after every node queued before it. The children of a node are queued when it is visited, not visited
     * then. For {@code traverse} (every root reports level 0) the reported levels never decrease; for
     * {@code traverseRegion} each region node starts at its own key level, shallowest first, unless an earlier region
     * node reaches it as a descendant, and the levels of the descendants follow in queue order.
     */
    BREADTH_FIRST,

    /**
     * Level-order traversal. Similar to breadth-first but processes levels explicitly.
     */
    LEVEL_ORDER,

    /**
     * Pre-order traversal. Visit node, then children (default for depth-first).
     */
    PRE_ORDER,

    /**
     * Post-order traversal. Visit children, then node. Because children are visited before the node, the result of
     * {@link TreeVisitor#visitNode} cannot prune them; returning false only suppresses that node's entity visits and
     * its {@link TreeVisitor#leaveNode} call.
     */
    POST_ORDER,

    /**
     * In-order traversal — meaningful only for binary trees. The Octree/Tetree spatial indices are not binary
     * trees, so {@code AbstractSpatialIndex} treats IN_ORDER identically to {@link #PRE_ORDER} (visit node, then
     * recurse children); the "half children, node, remaining children" split is NOT implemented (Luciferase-lsy13).
     * Retained as a public API value for callers/visitors that distinguish strategies, but it carries no distinct
     * spatial-traversal behavior today.
     */
    IN_ORDER
}
