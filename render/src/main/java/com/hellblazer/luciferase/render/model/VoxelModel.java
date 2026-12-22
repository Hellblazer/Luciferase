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
package com.hellblazer.luciferase.render.model;

import java.util.List;

import com.hellblazer.luciferase.geometry.Point3i;

/**
 * Occupied voxels, moved so the smallest occupied coordinate on each axis is 0.
 *
 * @param voxels  the set voxels, each once, in a fixed order
 * @param extentX voxels along x of the occupied box
 * @param extentY voxels along y
 * @param extentZ voxels along z
 * @author hal.hildebrand
 */
public record VoxelModel(List<Point3i> voxels, int extentX, int extentY, int extentZ) {

    /** The longest side of the occupied box: the grid size to hand to the builder. */
    public int grid() {
        return Math.max(extentX, Math.max(extentY, extentZ));
    }

    /** Move {@code raw} so each axis starts at 0 and record the extents. */
    static VoxelModel normalized(List<Point3i> raw) {
        if (raw.isEmpty()) {
            return new VoxelModel(List.of(), 0, 0, 0);
        }
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (var v : raw) {
            minX = Math.min(minX, v.x);
            minY = Math.min(minY, v.y);
            minZ = Math.min(minZ, v.z);
            maxX = Math.max(maxX, v.x);
            maxY = Math.max(maxY, v.y);
            maxZ = Math.max(maxZ, v.z);
        }
        var out = new java.util.ArrayList<Point3i>(raw.size());
        for (var v : raw) {
            out.add(new Point3i((int) ((long) v.x - minX), (int) ((long) v.y - minY), (int) ((long) v.z - minZ)));
        }
        return new VoxelModel(java.util.Collections.unmodifiableList(out), (int) Math.min(Integer.MAX_VALUE, (long) maxX - minX + 1),
                              (int) Math.min(Integer.MAX_VALUE, (long) maxY - minY + 1),
                              (int) Math.min(Integer.MAX_VALUE, (long) maxZ - minZ + 1));
    }
}
