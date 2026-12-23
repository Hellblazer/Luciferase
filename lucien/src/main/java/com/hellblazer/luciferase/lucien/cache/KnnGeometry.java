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
package com.hellblazer.luciferase.lucien.cache;

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.VolumeBounds;
import com.hellblazer.luciferase.lucien.entity.EntityDistance;
import com.hellblazer.luciferase.lucien.entity.EntityID;

import javax.vecmath.Point3f;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;

/**
 * Façade operations the k-NN feature object consumes during search.
 *
 * <p>P3 (RDR-008) refines the seam architecture into per-cluster sub-interfaces. {@code KnnSearcher} calls
 * {@link #validateSpatialConstraints} and {@link #getKnnCellBounds}; the other operations declared or inherited here
 * are not called by it. The façade
 * implements this through a private inner class so the underlying methods keep their original
 * ({@code protected}/abstract) visibility.
 *
 * <p>Note: {@link #getCachedEntityPosition} is duplicated on {@link com.hellblazer.luciferase.lucien.occlusion.FrustumGeometry}
 * by intent — each per-cluster sub-interface keeps its own narrow surface so the façade's private inner classes can
 * route the entity-cache lookup without growing a single fat callback. The duplication is one method declaration each;
 * if a third cluster needs the same lookup, factor it into a tiny shared sub-interface at that point (YAGNI until then).
 *
 * @param <Key> the spatial key type
 * @param <ID>  the entity identifier type
 * @author hal.hildebrand
 */
public interface KnnGeometry<Key extends SpatialKey<Key>, ID extends EntityID>
extends com.hellblazer.luciferase.lucien.SpatialIndexGeometry<ID>,
        com.hellblazer.luciferase.lucien.NodeBoundsQueryGeometry<Key> {

    // ---- Subclass-overridden geometry hooks -----------------------------------------------------------------------

    /** Spatial key of the cell containing {@code position} at the given level (subclass geometry). */
    Key calculateSpatialIndex(Point3f position, byte level);

    /** Lower-bound distance estimate from {@code queryPoint} to the node at the given key (subclass geometry). */
    float estimateNodeDistance(Key nodeIndex, Point3f queryPoint);

    /**
     * Whether k-NN search should continue traversing through the given node given the current candidate frontier.
     * {@code KnnSearcher} does not call it.
     */
    boolean shouldContinueKNNSearch(Key nodeIndex, Point3f queryPoint, PriorityQueue<EntityDistance<ID>> candidates);

    /**
     * World-space edge length of a cell at the given subdivision level. Returned as {@code float} so fractional-
     * coordinate indices (Prism) report a meaningful sub-unit cell size; integer-coordinate indices widen exactly to
     * {@code float} for all levels (cell sizes are powers of two below 2^24).
     */
    float getCellSizeAtLevel(byte level);

    /**
     * {@code KnnSearcher} does not call it: its search covers every node within {@code maxDistance}.
     */
    boolean knnRequiresFullDomainSweep();

    // findNodesIntersectingBounds + addNeighboringNodes inherited from NodeBoundsQueryGeometry (Luciferase-rk8hv).

    // ---- Façade helpers -------------------------------------------------------------------------------------------

    /** Validate that {@code position} satisfies the façade's spatial constraints (range, positivity, etc.). */
    void validateSpatialConstraints(Point3f position);

    // getCachedEntityPosition is inherited from SpatialIndexGeometry (Luciferase-rk8hv).

    /** The façade's maximum subdivision depth (constant for the lifetime of the index). */
    byte maxDepth();
    /**
     * A box of the cell of {@code nodeIndex} that holds, boundary included, the position of every entity the node
     * holds, except the ones recorded as away from their nodes; {@code null} when the cell can hold positions anywhere.
     * k-NN skips a node whose box is farther than the k-th candidate, with no allowance of its own for rounding.
     */
    Spatial getKnnCellBounds(Key nodeIndex);

}
