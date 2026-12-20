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

import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;

import java.util.*;

/**
 * Context for tree traversal operations. Maintains state and provides utilities for traversal algorithms.
 *
 * @param <ID> The type of EntityID used for entity identification
 * @author hal.hildebrand
 */
public class TraversalContext<Key extends SpatialKey<Key>, ID extends EntityID> {

    private final Set<Key>          visitedNodes;
    private final Deque<Key>        nodeQueue;
    private final Map<Key, Integer> nodeLevels;
    private final Map<Key, Key>     nodeParents;
    private final Map<Key, Integer> nodeStartLevels;
    private       boolean           draining;
    private       int               nodesVisited;
    private       int               entitiesVisited;

    public TraversalContext() {
        this.visitedNodes = new HashSet<>();
        this.nodeQueue = new ArrayDeque<>();
        this.nodeLevels = new HashMap<>();
        this.nodeParents = new HashMap<>();
        this.nodeStartLevels = new HashMap<>();
        this.nodesVisited = 0;
        this.entitiesVisited = 0;
    }

    /**
     * Get the number of entities visited.
     *
     * @return entity visit count
     */
    public int getEntitiesVisited() {
        return entitiesVisited;
    }

    /**
     * Get the reported level of a node (see {@link TreeVisitor}) as queued by {@link #pushNode}.
     *
     * @param nodeIndex The spatial index of the node
     * @return The reported level, or -1 if not found
     */
    public int getNodeLevel(Key nodeIndex) {
        return nodeLevels.getOrDefault(nodeIndex, -1);
    }

    /**
     * Get the number of nodes visited.
     *
     * @return node visit count
     */
    public int getNodesVisited() {
        return nodesVisited;
    }

    /**
     * Create a path from root to a specific node.
     *
     * @param nodeIndex The target node
     * @return list of node indices from root to target
     */
    public List<Key> getPathToNode(Key nodeIndex) {
        // This would require parent tracking - simplified for now
        List<Key> path = new ArrayList<>();
        path.add(nodeIndex);
        return path;
    }

    /**
     * Get an unmodifiable view of visited nodes.
     *
     * @return set of visited node indices
     */
    public Set<Key> getVisitedNodes() {
        return Collections.unmodifiableSet(visitedNodes);
    }

    /**
     * Increment the entity visit counter.
     */
    public void incrementEntitiesVisited() {
        entitiesVisited++;
    }


    /**
     * Check if a node has been visited.
     *
     * @param nodeIndex The spatial index of the node
     * @return true if visited, false otherwise
     */
    public boolean isVisited(Key nodeIndex) {
        return visitedNodes.contains(nodeIndex);
    }

    /**
     * Mark a node as visited.
     *
     * @param nodeIndex The spatial index of the node
     * @return true if this is the first visit, false if already visited
     */
    public boolean markVisited(Key nodeIndex) {
        if (visitedNodes.add(nodeIndex)) {
            nodesVisited++;
            return true;
        }
        return false;
    }

    /**
     * Peek at the next queued node without removing it.
     *
     * @return The spatial index of the head of the queue, or null if the queue is empty
     */
    public Key peekNode() {
        return nodeQueue.peekFirst();
    }

    /**
     * Take the next node from the traversal queue (first in, first out).
     *
     * @return The spatial index of the head of the queue, or null if the queue is empty
     */
    public Key popNode() {
        return nodeQueue.pollFirst();
    }

    /**
     * Append a node to the traversal queue.
     *
     * @param nodeIndex The spatial index of the node
     * @param level     The reported level of the node (see {@link TreeVisitor})
     */
    public void pushNode(Key nodeIndex, int level) {
        pushNode(nodeIndex, level, null);
    }

    /**
     * Append a node to the traversal queue, remembering the node it was reached from.
     *
     * @param nodeIndex   The spatial index of the node
     * @param level       The reported level of the node (see {@link TreeVisitor})
     * @param parentIndex The node it was reached from, or null
     */
    public void pushNode(Key nodeIndex, int level, Key parentIndex) {
        pushNode(nodeIndex, level, parentIndex, level);
    }

    /**
     * Append a node to the traversal queue, remembering the node it was reached from and the level of the node the
     * traversal started from (the depth limit of {@link TreeVisitor#getMaxDepth()} counts from it).
     *
     * @param nodeIndex   The spatial index of the node
     * @param level       The reported level of the node (see {@link TreeVisitor})
     * @param parentIndex The node it was reached from, or null
     * @param startLevel  The reported level of the start node this node descends from
     */
    public void pushNode(Key nodeIndex, int level, Key parentIndex, int startLevel) {
        nodeQueue.addLast(nodeIndex);
        nodeLevels.put(nodeIndex, level);
        nodeStartLevels.put(nodeIndex, startLevel);
        if (parentIndex != null) {
            nodeParents.put(nodeIndex, parentIndex);
        }
    }

    /**
     * Get the reported level of the start node a queued node descends from.
     *
     * @param nodeIndex The spatial index of the node
     * @return The start level, or -1 if the node was never queued
     */
    public int getNodeStartLevel(Key nodeIndex) {
        return nodeStartLevels.getOrDefault(nodeIndex, -1);
    }

    /**
     * Get the node a queued node was reached from, as given to {@link #pushNode(SpatialKey, int, SpatialKey)}.
     *
     * @param nodeIndex The spatial index of the node
     * @return The parent, or null if none was recorded
     */
    public Key getNodeParent(Key nodeIndex) {
        return nodeParents.get(nodeIndex);
    }

    /**
     * Whether the queue is being drained by an enclosing call. A drain that is already running pops the nodes a nested
     * visit queues, so the nested visit must not start another one.
     */
    public boolean isDraining() {
        return draining;
    }

    /**
     * Set whether the queue is being drained.
     */
    public void setDraining(boolean draining) {
        this.draining = draining;
    }

    /**
     * Clear all traversal state.
     */
    public void reset() {
        visitedNodes.clear();
        nodeQueue.clear();
        nodeLevels.clear();
        nodeParents.clear();
        nodeStartLevels.clear();
        draining = false;
        nodesVisited = 0;
        entitiesVisited = 0;
    }
}
