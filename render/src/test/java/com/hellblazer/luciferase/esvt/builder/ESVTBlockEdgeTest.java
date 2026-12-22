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
package com.hellblazer.luciferase.esvt.builder;

import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every ray that passes through the middle of an occupied voxel column hits (Luciferase-r8jrw). A flat block of
 * voxels is built at several sizes, offsets and thicknesses; one ray goes down each voxel column along each axis, in
 * both directions, from outside the block, and must hit within a voxel and a leaf of the block's face.
 */
@Timeout(300)
class ESVTBlockEdgeTest {

    record Result(int rays, int missed, List<String> samples) {
    }

    static Result cast(int grid, int depth, int[] lo, int[] size, boolean contours) {
        var voxels = new ArrayList<Point3i>();
        for (int z = lo[2]; z < lo[2] + size[2]; z++) {
            for (int y = lo[1]; y < lo[1] + size[1]; y++) {
                for (int x = lo[0]; x < lo[0] + size[0]; x++) {
                    voxels.add(new Point3i(x, y, z));
                }
            }
        }
        var data = new ESVTBuilder(contours ? ESVTBuilder.DEFAULT_CONTOUR_ERROR : ESVTBuilder.NO_CONTOURS)
        .buildFromVoxels(voxels, depth, grid);
        return cast(data, grid, depth, lo, size);
    }

    static Result cast(ESVTData data, int grid, int depth, int[] lo, int[] size) {
        return cast(data, grid, depth, lo, size, 3);
    }

    /** @param back how far before the near face the ray starts, in voxels */
    static Result cast(ESVTData data, int grid, int depth, int[] lo, int[] size, double back) {
        var fx = new ContourFixtures(grid);
        var tr = new ESVTTraversal();
        int rays = 0, missed = 0;
        var samples = new ArrayList<String>();
        double tolerance = fx.spacing() + 1.0 / (1 << depth);
        for (int axis = 0; axis < 3; axis++) {
            int a = (axis + 1) % 3, b = (axis + 2) % 3;
            for (int sign = -1; sign <= 1; sign += 2) {
                for (int i = 0; i < size[a]; i++) {
                    for (int j = 0; j < size[b]; j++) {
                        var o = new float[3];
                        o[a] = fx.centre(lo[a] + i);
                        o[b] = fx.centre(lo[b] + j);
                        // start outside the block, inside the unit cube, a few voxels before the near face
                        float face = sign > 0 ? fx.unit(lo[axis]) : fx.unit(lo[axis] + size[axis]);
                        o[axis] = (float) (face - sign * back * fx.spacing());
                        var dir = new float[3];
                        dir[axis] = sign;
                        var r = tr.castRay(new ESVTRay(o[0], o[1], o[2], dir[0], dir[1], dir[2]), data.nodes(),
                                           data.hasContours() ? data.contours() : null, data.farPointers(), 0);
                        rays++;
                                                if (!r.hit || Math.abs(r.t - back * fx.spacing()) > tolerance) {
                            missed++;
                            if (samples.size() < 8) {
                                samples.add("axis " + axis + (sign > 0 ? "+" : "-") + " column (" + i + "," + j
                                            + ") hit=" + r.hit + " t=" + r.t + " expected " + back * fx.spacing());
                            }
                        }
                    }
                }
            }
        }
        return new Result(rays, missed, samples);
    }

    /**
     * The wall of the beam test's rods scene, alone (24 x 24 x 3 voxels at 4..28, 4..28, 25..28 on a grid of 32, depth 5),
     * seen from the two front eyes of that test with 128 x 128 perspective rays: every ray that meets the wall's box
     * hits. The box is in the unit cube the readers see: the grid fills 0.1 to 0.9 of it, so voxel {@code i} starts at
     * {@code 0.1 + 0.8 i / 32} (a box taken as {@code i / 32} is 0.1 of the cube too wide on each side, and rays through
     * that margin miss the wall, which is not a hole in it).
     */
    @Test
    void theWallBehindTheRodsIsWhole() {
        var voxels = ContourFixtures.block(4, 28, 4, 28, 25, 28);
        var data = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(voxels, 5, 32);
        var fx = new ContourFixtures(32);
        double[] bl = {fx.unit(4), fx.unit(4), fx.unit(25)}, bh = {fx.unit(28), fx.unit(28), fx.unit(28)};
        float[][] eyes = {{0.43f, 0.52f, -1.6f}, {0.61f, 0.4f, -1.3f}};
        var tr = new ESVTTraversal();
        int size = 128;
        for (var eye : eyes) {
            double[] f = {0.5 - eye[0], 0.5 - eye[1], 0.5 - eye[2]};
            double fl = Math.sqrt(f[0] * f[0] + f[1] * f[1] + f[2] * f[2]);
            for (int k = 0; k < 3; k++) {
                f[k] /= fl;
            }
            // right = f x (0, 1, 0), up = right x f
            double[] right = {-f[2], 0, f[0]};
            double rl = Math.sqrt(right[0] * right[0] + right[2] * right[2]);
            right[0] /= rl;
            right[2] /= rl;
            double[] up = {right[1] * f[2] - right[2] * f[1], right[2] * f[0] - right[0] * f[2],
                           right[0] * f[1] - right[1] * f[0]};
            double tanHalf = Math.tan(Math.toRadians(40) / 2);
            int meets = 0, missed = 0;
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    double nx = (x + 0.5) / size * 2 - 1, ny = (y + 0.5) / size * 2 - 1;
                    var d = new double[3];
                    for (int k = 0; k < 3; k++) {
                        d[k] = f[k] + nx * tanHalf * right[k] + ny * tanHalf * up[k];
                    }
                    double dl = Math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]);
                    for (int k = 0; k < 3; k++) {
                        d[k] /= dl;
                    }
                    double t0 = 0, t1 = 1e9;
                    for (int k = 0; k < 3; k++) {
                        double a = (bl[k] - eye[k]) / d[k], b = (bh[k] - eye[k]) / d[k];
                        t0 = Math.max(t0, Math.min(a, b));
                        t1 = Math.min(t1, Math.max(a, b));
                    }
                    if (t0 >= t1) {
                        continue;
                    }
                    meets++;
                    var r = tr.castRay(new ESVTRay(eye[0], eye[1], eye[2], (float) d[0], (float) d[1], (float) d[2]),
                                       data.nodes(), null, data.farPointers(), 0);
                    if (!r.hit) {
                        missed++;
                    }
                }
            }
            System.out.println("WALL eye " + java.util.Arrays.toString(eye) + ": " + meets + " rays meet the wall box, "
                               + missed + " find no hit");
            assertTrue(meets > 1500, "the probe examined " + meets + " rays");
            assertEquals(0, missed, "rays that meet the wall's box and find no hit, eye " + java.util.Arrays.toString(eye));
        }
    }

    @Test
    void flatBlocksAreWholeAtTheEdges() {
        var failures = new ArrayList<String>();
        int[][] cases = {
        // grid, depth, lox, loy, loz, sx, sy, sz
        {40, 6, 4, 4, 10, 16, 16, 1}, {40, 6, 4, 4, 10, 24, 24, 1}, {40, 6, 4, 4, 10, 32, 32, 1},
        {40, 6, 3, 5, 11, 24, 24, 2}, {40, 6, 0, 0, 0, 24, 24, 4}, {64, 7, 10, 10, 20, 24, 24, 1},
        {40, 5, 4, 4, 10, 24, 24, 3}, {32, 5, 4, 4, 25, 24, 24, 3}, {32, 5, 4, 4, 25, 24, 24, 1},
        {32, 5, 8, 8, 25, 16, 16, 3}, {64, 6, 4, 4, 25, 32, 32, 3}, {32, 4, 4, 4, 25, 24, 24, 3},
        {16, 4, 0, 0, 0, 16, 16, 3}, {16, 5, 0, 0, 0, 16, 16, 3}, {24, 5, 0, 0, 0, 24, 24, 3}, {24, 6, 0, 0, 0, 24, 24, 3},
        {32, 5, 0, 0, 0, 32, 32, 3}, {32, 6, 0, 0, 0, 32, 32, 3}, {24, 5, 0, 0, 0, 24, 24, 1}};
        for (var c : cases) {
            for (boolean contours : new boolean[] {false, true}) {
                var r = cast(c[0], c[1], new int[] {c[2], c[3], c[4]}, new int[] {c[5], c[6], c[7]}, contours);
                String label = "grid " + c[0] + " depth " + c[1] + " lo " + c[2] + "," + c[3] + "," + c[4] + " size "
                               + c[5] + "x" + c[6] + "x" + c[7] + (contours ? " contoured" : "");
                System.out.println("BLOCK " + label + ": " + r.rays + " rays, " + r.missed + " missed " + r.samples);
                if (r.missed != 0) {
                    failures.add(label + ": " + r.missed + " of " + r.rays + " rays missed " + r.samples);
                }
            }
        }
        assertTrue(failures.isEmpty(), String.join("\n", failures));
    }
}
