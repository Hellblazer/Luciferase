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

import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;

/**
 * TreeBounds implementation for cubic (axis-aligned bounding box) regions.
 * Uses standard AABB containment testing.
 *
 * This is the default bound type for trees in an AdaptiveForest, representing
 * rectangular regions aligned with the coordinate axes.
 *
 * @param bounds the axis-aligned bounding box
 * @author hal.hildebrand
 */
public record CubicBounds(EntityBounds bounds) implements TreeBounds {

    @Override
    public boolean containsPoint(float x, float y, float z) {
        return x >= bounds.getMinX() && x <= bounds.getMaxX() &&
               y >= bounds.getMinY() && y <= bounds.getMaxY() &&
               z >= bounds.getMinZ() && z <= bounds.getMaxZ();
    }

    @Override
    public EntityBounds toAABB() {
        // Already an AABB, return directly
        return bounds;
    }

    @Override
    public float volume() {
        return (bounds.getMaxX() - bounds.getMinX()) *
               (bounds.getMaxY() - bounds.getMinY()) *
               (bounds.getMaxZ() - bounds.getMinZ());
    }

    /**
     * Why this box is not a Tetree grid cell below the root, or null if it is one. Such a cell is a cube whose edge is
     * a power of two, 1 to 2^20, anchored at non-negative multiples of the edge inside the domain [0, 2^21]^3. It is
     * what six tetrahedra of types 0 to 5 at one level tile exactly; the root cell holds type 0 only.
     */
    String whyNotGridCell() {
        var min = bounds.getMin();
        var max = bounds.getMax();
        float edge = max.x - min.x;
        float domain = 1 << MortonCurve.MAX_REFINEMENT_LEVEL;
        if (max.y - min.y != edge || max.z - min.z != edge) {
            return "are not a cube";
        }
        if (min.x < 0 || min.y < 0 || min.z < 0) {
            return "have a negative anchor coordinate";
        }
        if (max.x > domain || max.y > domain || max.z > domain) {
            return "reach outside the domain [0, 2^21]";
        }
        if (edge == domain) {
            return "are the whole domain, the level 0 cell, which has a tetrahedron of type 0 only";
        }
        if (edge < 1 || edge != (int) edge || Integer.bitCount((int) edge) != 1) {
            return "have an edge of " + edge + ", which is not a power of two from 1 to 2^20";
        }
        if (min.x % edge != 0 || min.y % edge != 0 || min.z % edge != 0) {
            return "have an anchor that is not a multiple of their edge " + (int) edge;
        }
        return null;
    }
}
