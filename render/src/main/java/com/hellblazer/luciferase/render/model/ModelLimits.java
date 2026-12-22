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

/**
 * The size limits of the model readers and the voxelizer. Each is a refusal with a message, never an out-of-memory
 * error. The voxel cap is the one that bounds memory for the whole build: {@code ESVTBuilder} keeps several maps per
 * leaf.
 *
 * @author hal.hildebrand
 */
public final class ModelLimits {

    /** Largest input file the readers open. */
    public static final long MAX_FILE_BYTES = 1L << 30;

    /** Most vertices a mesh may hold. */
    public static final int MAX_VERTICES = 4_000_000;

    /** Most triangles a mesh may hold after polygons are split into fans. */
    public static final int MAX_TRIANGLES = 8_000_000;

    /** Most set voxels a voxel file may hold, or the voxelizer may produce. */
    public static final int MAX_VOXELS = 2_000_000;

    /** Largest {@code dim} a binvox file may declare (the command line's largest grid). */
    public static final int MAX_BINVOX_DIM = 4096;

    /** Longest line a text reader accepts. */
    public static final int MAX_LINE_BYTES = 1 << 20;

    /** Most shape instances a MagicaVoxel scene graph may place. */
    public static final int MAX_VOX_INSTANCES = 65_536;

    /**
     * Most grid cells the voxelizer's scan may visit over a whole mesh: a triangle costs the cells its projection
     * touches, so 200 million is some tens of seconds, and a legitimate mesh (at most {@link #MAX_VOXELS} voxels)
     * stays far below it.
     */
    public static final long MAX_VOXELIZER_CELLS = 200_000_000L;

    /** Most scene graph nodes (nTRN, nGRP, nSHP) and hidden layers a {@code .vox} file may define. */
    public static final int MAX_VOX_NODES = 1 << 18;

    /** Most work a {@code .vox} scene graph walk may do: visits of nodes, over all instances. */
    public static final int MAX_VOX_VISITS = 1 << 22;

    private ModelLimits() {
    }
}
