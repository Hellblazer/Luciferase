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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.hellblazer.luciferase.geometry.Point3i;

/**
 * One asymmetric solid, written as each input format, with the rays and the hits that follow from its shape
 * (Luciferase-r8jrw). The numbers are the shape's, not a builder's: a build test maps them to its own frame by hand.
 *
 * <p>The solid is two boxes in world units: the main box {@code [0,10] x [0,6] x [0,4]} and a block on its top at one
 * end, {@code [0,2] x [6,8] x [0,2]}. Its extents are 10, 8 and 4, all different, and it is not symmetric about any
 * plane, so a build that swaps two axes, flips one or mirrors the model fails on some ray here and not on a sphere.
 *
 * <p>Voxel files hold it at one voxel per unit (a solid, as stored). The mesh formats hold the two boxes as closed
 * triangle meshes (a shell).
 */
public final class SolidOracle {

    private SolidOracle() {
    }

    /** The boxes, as {x0, y0, z0, x1, y1, z1}. */
    public static final double[][] BOXES = {{0, 0, 0, 10, 6, 4}, {0, 6, 0, 2, 8, 2}};

    /** Extents of the whole solid, in world units. */
    public static final double[] EXTENT = {10, 8, 4};

    /** The voxels at one per unit: 240 in the main box and 8 in the block. */
    public static List<Point3i> voxels() {
        var out = new ArrayList<Point3i>();
        for (var b : BOXES) {
            for (int x = (int) b[0]; x < b[3]; x++) {
                for (int y = (int) b[1]; y < b[4]; y++) {
                    for (int z = (int) b[2]; z < b[5]; z++) {
                        out.add(new Point3i(x, y, z));
                    }
                }
            }
        }
        return out;
    }

    /** The two boxes as one mesh of two closed cuboids. */
    public static SurfaceMesh mesh() {
        float[] v = new float[3 * 8 * BOXES.length];
        int[] t = new int[3 * 12 * BOXES.length];
        int[] faces = {0, 2, 1, 0, 3, 2, 4, 5, 6, 4, 6, 7, 0, 1, 5, 0, 5, 4, 3, 7, 6, 3, 6, 2, 0, 4, 7, 0, 7, 3, 1, 2, 6,
                       1, 6, 5};
        for (int k = 0; k < BOXES.length; k++) {
            var b = BOXES[k];
            double[][] corners = {{b[0], b[1], b[2]}, {b[3], b[1], b[2]}, {b[3], b[4], b[2]}, {b[0], b[4], b[2]},
                                  {b[0], b[1], b[5]}, {b[3], b[1], b[5]}, {b[3], b[4], b[5]}, {b[0], b[4], b[5]}};
            for (int c = 0; c < 8; c++) {
                for (int a = 0; a < 3; a++) {
                    v[3 * (8 * k + c) + a] = (float) corners[c][a];
                }
            }
            for (int i = 0; i < faces.length; i++) {
                t[36 * k + i] = 8 * k + faces[i];
            }
        }
        return SurfaceMesh.of(v, t);
    }

    /**
     * The same voxels stored rotated, as a version 200 file with a scene graph: transform, group, transform with
     * {@code _r 105} and a translation, shape. {@code _r 105} places local {@code (x, y, z)} at {@code (y, -z, -x)}
     * (the reader's documented rule), so local {@code y = X}, {@code z = 7 - Y}, {@code x = 3 - Z} for the voxel
     * {@code (X, Y, Z)} of the solid; the pivot and the translation only shift the placed set, and a built tree is
     * normalised to the occupied box.
     */
    public static byte[] rotatedVox() {
        var xyz = voxels().stream().map(p -> new int[] {3 - p.z, p.x, 7 - p.y}).toArray(int[][]::new);
        return new ModelFixtures.Vox(200).model(4, 10, 8, xyz)
                                         .transform(0, 1, -1, false, null, null)
                                         .group(1, 2)
                                         .transform(2, 3, -1, false, "105", "5 -3 7")
                                         .shape(3, 0)
                                         .bytes();
    }

    /** The five inputs, keyed by file name, written into {@code dir}. */
    public static Map<String, Path> inputs(Path dir) throws IOException {
        var m = new LinkedHashMap<String, Path>();
        var mesh = mesh();
        m.put("solid.obj", ModelFixtures.writeObj(dir.resolve("solid.obj"), mesh));
        m.put("solid-ascii.ply", ModelFixtures.writePlyAscii(dir.resolve("solid-ascii.ply"), mesh));
        m.put("solid-bin.ply", ModelFixtures.writePlyBinary(dir.resolve("solid-bin.ply"), mesh));
        var voxels = voxels();
        Files.write(dir.resolve("solid.binvox"), ModelFixtures.binvox(10, 2, voxels));
        m.put("solid.binvox", dir.resolve("solid.binvox"));
        var xyz = voxels.stream().map(p -> new int[] {p.x, p.y, p.z}).toArray(int[][]::new);
        m.put("solid.vox", new ModelFixtures.Vox(150).model(10, 8, 4, xyz).write(dir.resolve("solid.vox")));
        Files.write(dir.resolve("rotated.vox"), rotatedVox());
        m.put("rotated.vox", dir.resolve("rotated.vox"));
        return m;
    }

    /**
     * One ray along an axis, in world units: {@code axis} 0 to 2, travelling in the {@code positive} direction from
     * outside the solid; {@code p} and {@code q} are the other two coordinates, in axis order (for the y axis, x and
     * z); when it {@code hits}, the first hit is at {@code at} along the axis. Every ray is at least 0.5 units from
     * the edge of any region whose answer differs, so the answer does not depend on a voxel's size.
     */
    public record Ray(int axis, boolean positive, double p, double q, boolean hits, double at) {
        @Override
        public String toString() {
            return "xyz".charAt(axis) + (positive ? "+" : "-") + " at (" + p + ", " + q + ") "
                   + (hits ? "hits at " + at : "misses");
        }
    }

    /** Hand-computed from {@link #BOXES}: what the first surface along each ray is. */
    public static List<Ray> rays() {
        return List.of(
            // along x (p = y, q = z)
            new Ray(0, true, 3, 2, true, 0), new Ray(0, false, 3, 2, true, 10),   // main box, both ends
            new Ray(0, true, 7, 1, true, 0), new Ray(0, false, 7, 1, true, 2),    // the block: its far face is at 2
            new Ray(0, true, 7, 3, false, 0),                                     // above the block in z
            new Ray(0, false, 5, 3.2, true, 10), new Ray(0, true, 3, 5, false, 0), new Ray(0, false, -1, 2, false, 0),
            // along y (p = x, q = z)
            new Ray(1, true, 5, 2, true, 0), new Ray(1, false, 5, 2, true, 6),    // main top is at 6
            new Ray(1, false, 1, 1, true, 8), new Ray(1, true, 1, 1, true, 0),    // block top at 8
            new Ray(1, false, 5, 3.3, true, 6), new Ray(1, false, 3, 1, true, 6), // x = 3 is past the block
            new Ray(1, true, 5, -1, false, 0), new Ray(1, false, -1, 2, false, 0),
            // along z (p = x, q = y)
            new Ray(2, true, 5, 3, true, 0), new Ray(2, false, 5, 3, true, 4),
            new Ray(2, true, 1, 7, true, 0), new Ray(2, false, 1, 7, true, 2),    // block top in z is at 2
            new Ray(2, true, 5, 7, false, 0), new Ray(2, false, 8, 5, true, 4), new Ray(2, false, 3, 7, false, 0),
            new Ray(2, true, 11, 3, false, 0));
    }
}
