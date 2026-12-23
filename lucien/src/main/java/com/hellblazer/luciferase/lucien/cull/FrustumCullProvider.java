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
package com.hellblazer.luciferase.lucien.cull;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.FrustumIntersection;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.SpatialNodeImpl;
import com.hellblazer.luciferase.lucien.entity.EntityID;

import javax.vecmath.Point3f;
import java.util.List;

/**
 * The standard (non-DSOC) frustum cull service the {@link Culler} provides to occlusion consumers (RDR-008 P4).
 *
 * <p>{@code DsocController} uses this as its fallback path: when DSOC is enabled but the Z-buffer is inactive (or the
 * auto-disable heuristic skips occlusion for the frame), the controller calls {@link #frustumCullVisibleStandard} to
 * get the baseline frustum cull result. The producer is the cull cluster, the consumer is the DSOC cluster — keeping
 * the two surfaces separate makes the DSOC ↔ standard-cull seam explicit and prevents the {@code FrustumGeometry}
 * DSOC consumer interface from accreting cluster-foreign methods (the P2 substantive-critic obligation).
 *
 * @param <Key>     the spatial key type
 * @param <ID>      the entity identifier type
 * @param <Content> the entity content type
 * @author hal.hildebrand
 */
public interface FrustumCullProvider<Key extends SpatialKey<Key>, ID extends EntityID, Content> {

    /** The standard non-DSOC frustum cull. */
    List<FrustumIntersection<ID, Content>> frustumCullVisibleStandard(Frustum3D frustum, Point3f cameraPosition);

    /**
     * Whether the frustum can reach an entity filed in the node at {@code nodeIndex}: the index's cell test, or, when the
     * cell is outside the frustum, a test of the union of the filed entities' boxes. An entity is filed under the cell
     * of its position, and its box may reach out of that cell (a box larger than the cell reaches over many); the cell
     * test alone rejects the node and every entity in it that is in view.
     * <p>
     * The default is the conservative answer for an implementation that does not know the boxes: admit every node, so
     * each entity gets its own exact test. {@link Culler} overrides it. This interface is internal to the index
     * (the cull seam between {@code Culler} and {@code DsocController}) and is not meant to be implemented outside it.
     */
    default boolean frustumAdmitsNode(Key nodeIndex, SpatialNodeImpl<ID> node, Frustum3D frustum) {
        return true;
    }

    /**
     * The standard cull's verdict on one entity: the record {@link #frustumCullVisibleStandard} would return for it
     * (box test with the bounds-centre distance, the closest point on the box and INSIDE or INTERSECTING when the
     * entity has bounds; point test with INSIDE when it has none), or {@code null} when the frustum does not reach it.
     * The occlusion path uses it so that what it returns for an entity is what the standard cull returns.
     */
    FrustumIntersection<ID, Content> frustumIntersectionOf(Frustum3D frustum, Point3f cameraPosition, ID entityId,
                                                           Content content, Point3f position,
                                                           com.hellblazer.luciferase.lucien.entity.EntityBounds bounds);
}
