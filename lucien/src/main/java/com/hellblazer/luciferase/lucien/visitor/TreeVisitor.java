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

import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;

/**
 * Visitor interface for traversing spatial tree structures. Supports both pre-order and post-order traversal patterns.
 *
 * <p>Two quantities are easy to confuse:
 * <ul>
 *   <li><b>level</b> is the number passed to {@link #visitNode}, {@link #visitEntity} and {@link #leaveNode}. For
 *   {@code traverse}, it is the depth from the root: each root node (a node with no ancestor in the index) reports 0,
 *   its children (the nearest nodes below it) 1, and so on, whatever their key level. For {@code traverseFrom} and {@code traverseRegion}, the start node
 *   reports its own key level ({@code SpatialKey#getLevel()}) and its descendants report one more per generation.</li>
 *   <li><b>depth</b> is the number of generations below the start node of the traversal (0 for the start node). It is
 *   what {@link #getMaxDepth()} limits, in every traversal method; it is independent of the reported level.</li>
 * </ul>
 *
 * @param <Key>     The type of spatial key used in the index
 * @param <ID>      The type of EntityID used for entity identification
 * @param <Content> The type of content stored with each entity
 * @author hal.hildebrand
 */
public interface TreeVisitor<Key extends SpatialKey<Key>, ID extends EntityID, Content> {

    /**
     * Called before traversal begins.
     *
     * @param totalNodes    Total number of nodes to be traversed
     * @param totalEntities Total number of entities in the tree
     */
    default void beginTraversal(int totalNodes, int totalEntities) {
        // Default: do nothing
    }

    /**
     * Called after traversal completes.
     *
     * @param nodesVisited    Number of nodes actually visited
     * @param entitiesVisited Number of entities actually visited
     */
    default void endTraversal(int nodesVisited, int entitiesVisited) {
        // Default: do nothing
    }

    /**
     * Controls the maximum depth to traverse. Depth is counted in generations below the start node of the traversal
     * (0 = the start node), not in reported {@code level}: with {@code traverseFrom} a start node at key level 10 and
     * a maximum depth of 1 visits that node and its children, which report levels 10 and 11.
     *
     * @return maximum depth to traverse (-1 for unlimited)
     */
    default int getMaxDepth() {
        return -1;
    }

    /**
     * Called when leaving a node. Under {@link TraversalStrategy#DEPTH_FIRST}, {@link TraversalStrategy#PRE_ORDER},
     * {@link TraversalStrategy#IN_ORDER} and {@link TraversalStrategy#POST_ORDER} all children have been visited by
     * then; under {@link TraversalStrategy#BREADTH_FIRST} and {@link TraversalStrategy#LEVEL_ORDER} they are only
     * queued, and are visited later. Only called if visitNode returned true.
     *
     * @param node       The spatial node being left
     * @param level      The reported level of this node (see the class comment)
     * @param childCount Number of child nodes that were visited (queued, under the breadth-first strategies)
     */
    default void leaveNode(SpatialIndex.SpatialNode<Key, ID> node, int level, int childCount) {
        // Default: do nothing
    }

    /**
     * Controls whether to visit entities in addition to nodes.
     *
     * @return true to visit entities, false to skip entity visits
     */
    default boolean shouldVisitEntities() {
        return true;
    }

    /**
     * Called for each entity found in a node.
     *
     * @param entityId  The entity ID
     * @param content   The entity content
     * @param nodeIndex The spatial index of the containing node
     * @param level     The reported level of the containing node (see the class comment)
     */
    default void visitEntity(ID entityId, Content content, Key nodeIndex, int level) {
        // Default: do nothing
    }

    /**
     * Called when entering a node during traversal.
     *
     * @param node        The spatial node being visited
     * @param level       The reported level of this node (see the class comment): the depth from the root, 0 for each
     *                    root, in {@code traverse}; the node's own key level in {@code traverseFrom} and
     *                    {@code traverseRegion} (Luciferase-230pk)
     * @param parentIndex The parent node's spatial index (null for root)
     * @return true to continue traversing children, false to skip children. Under
     *         {@link TraversalStrategy#POST_ORDER} the children have already been visited when this is called, so
     *         false cannot skip them; it only suppresses this node's {@link #visitEntity} calls and its
     *         {@link #leaveNode} call
     */
    boolean visitNode(SpatialIndex.SpatialNode<Key, ID> node, int level, Key parentIndex);
}
