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

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Loads an occupancy model from {@code .obj}, {@code .ply} (surface-voxelized at the requested grid), {@code .vox} or
 * {@code .binvox} (read as voxels) by file extension.
 *
 * @author hal.hildebrand
 */
public final class ModelLoader {

    /**
     * A loaded model.
     *
     * @param model       the occupied voxels, starting at 0 on every axis
     * @param grid        the grid size to hand to the builder: the requested grid for a mesh, the longest side of the
     *                    occupied box for a voxel file
     * @param fromMesh    true when the voxels came from voxelizing a mesh
     * @param kind        the format name
     * @param meshStats   for a mesh, "N vertices, M triangles"; empty otherwise
     * @param triangles   for a mesh, its triangles in voxel-grid coordinates ({@link TriangleVoxelizer#gridTriangles},
     *                    nine floats each); null for a voxel file
     */
    public record Loaded(VoxelModel model, int grid, boolean fromMesh, String kind, String meshStats,
                         float[] triangles) {

        public Loaded(VoxelModel model, int grid, boolean fromMesh, String kind, String meshStats) {
            this(model, grid, fromMesh, kind, meshStats, null);
        }
    }

    private ModelLoader() {
    }

    /** True for the four extensions {@link #load} reads. */
    public static boolean supported(Path file) {
        var ext = extension(file);
        return ext.equals("obj") || ext.equals("ply") || ext.equals("vox") || ext.equals("binvox");
    }

    /**
     * @param file           the model file
     * @param meshResolution voxels along the longest side when the file is a mesh (ignored for voxel files)
     */
    public static Loaded load(Path file, int meshResolution) throws IOException {
        return load(file, meshResolution, "the grid size");
    }

    /**
     * @param file           the model file
     * @param meshResolution voxels along the longest side when the file is a mesh (ignored for voxel files)
     * @param gridOption     how the caller's command line names the grid size, for the messages that say to lower it
     */
    public static Loaded load(Path file, int meshResolution, String gridOption) throws IOException {
        switch (extension(file)) {
            case "obj" -> {
                var mesh = ObjReader.read(file);
                return mesh(file, mesh, meshResolution, "OBJ", gridOption);
            }
            case "ply" -> {
                var mesh = PlyReader.read(file);
                return mesh(file, mesh, meshResolution, "PLY", gridOption);
            }
            case "vox" -> {
                var m = VoxReader.read(file);
                return new Loaded(m, m.grid(), false, "VOX", "");
            }
            case "binvox" -> {
                var m = BinvoxReader.read(file);
                return new Loaded(m, m.grid(), false, "BINVOX", "");
            }
            default -> throw new ModelFormatException(file, -1, "unsupported file type; supported are .obj, .ply, .vox "
                                                                + "and .binvox");
        }
    }

    private static Loaded mesh(Path file, SurfaceMesh mesh, int resolution, String kind, String gridOption)
    throws IOException {
        var model = TriangleVoxelizer.voxelize(mesh, resolution, file, gridOption);
        return new Loaded(model, resolution, true, kind,
                          mesh.vertexCount() + " vertices, " + mesh.triangleCount() + " triangles",
                          TriangleVoxelizer.gridTriangles(mesh, resolution));
    }

    private static String extension(Path file) {
        var name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1);
    }
}
