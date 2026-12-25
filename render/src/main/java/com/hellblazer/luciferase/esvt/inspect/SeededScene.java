// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import com.hellblazer.luciferase.geometry.Point3i;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;

/** Voxel scenes drawn from a seed, in a stable order. */
public final class SeededScene {

    private SeededScene() {
    }

    /**
     * @param type  {@code spheres} (the union of {@code count} balls) or {@code scatter} ({@code count} single voxels)
     * @param seed  the seed of every draw
     * @param grid  voxels along a side of the grid
     * @param count balls or voxels
     */
    public static List<Point3i> voxels(String type, long seed, int grid, int count) {
        var random = new Random(seed);
        var voxels = new LinkedHashSet<Point3i>();
        switch (type) {
            case "spheres" -> {
                for (int ball = 0; ball < count; ball++) {
                    float cx = grid * (0.2f + 0.6f * random.nextFloat());
                    float cy = grid * (0.2f + 0.6f * random.nextFloat());
                    float cz = grid * (0.2f + 0.6f * random.nextFloat());
                    float radius = grid * (0.08f + 0.12f * random.nextFloat());
                    for (int x = 0; x < grid; x++) {
                        for (int y = 0; y < grid; y++) {
                            for (int z = 0; z < grid; z++) {
                                float dx = x + 0.5f - cx, dy = y + 0.5f - cy, dz = z + 0.5f - cz;
                                if (dx * dx + dy * dy + dz * dz <= radius * radius) {
                                    voxels.add(new Point3i(x, y, z));
                                }
                            }
                        }
                    }
                }
            }
            case "scatter" -> {
                for (int i = 0; i < count; i++) {
                    voxels.add(new Point3i(random.nextInt(grid), random.nextInt(grid), random.nextInt(grid)));
                }
            }
            default -> throw new IllegalArgumentException("scene type is spheres or scatter, not '" + type + "'");
        }
        return new ArrayList<>(voxels);
    }
}
