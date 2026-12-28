package com.hellblazer.luciferase.esvo.io;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The orientation the loader gives the 64^3 bunny. Each figure differs between an axis and its neighbours, and between
 * the two ends of an axis, so swapping or mirroring an axis changes it.
 */
class BunnyOrientationTest {
    @Test
    void analyzeBunnyOrientation() throws IOException {
        var voxels = new VOLLoader().loadResource("/voxels/bunny-64.vol").voxels();

        var min = new int[] { Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE };
        var max = new int[] { Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE };
        var sum = new long[3];
        var slices = new int[3][64];
        for (var v : voxels) {
            var at = new int[] { v.x, v.y, v.z };
            for (int axis = 0; axis < 3; axis++) {
                min[axis] = Math.min(min[axis], at[axis]);
                max[axis] = Math.max(max[axis], at[axis]);
                sum[axis] += at[axis];
                slices[axis][at[axis]]++;
            }
        }

        assertEquals(47705, voxels.size());
        assertArrayEquals(new int[] { 1, 1, 1 }, min, "lowest occupied x, y, z");
        assertArrayEquals(new int[] { 61, 48, 62 }, max, "highest occupied x, y, z");
        assertArrayEquals(new long[] { 22, 29, 29 },
                          Arrays.stream(sum).map(s -> s / voxels.size()).toArray(), "centroid x, y, z");

        // y is the short axis, and its low end is thin where the low ends of x and z fill quickly
        assertArrayEquals(new int[] { 0, 239, 692, 1038, 1072, 1060, 1048, 1037, 1052 },
                          Arrays.copyOf(slices[0], 9), "voxels in x slices 0-8");
        assertArrayEquals(new int[] { 0, 5, 17, 20, 28, 30, 31, 35, 38 }, Arrays.copyOf(slices[1], 9),
                          "voxels in y slices 0-8");
        assertArrayEquals(new int[] { 0, 22, 121, 250, 378, 478, 552, 643, 752 }, Arrays.copyOf(slices[2], 9),
                          "voxels in z slices 0-8");
    }
}
