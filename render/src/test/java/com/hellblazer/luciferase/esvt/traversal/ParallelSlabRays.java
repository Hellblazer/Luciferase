// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import java.util.ArrayList;

/**
 * Rays that run inside a leaf's clip slab, parallel to it: for each leaf with a slab, a ray through a point of the slab
 * inside the leaf along each of the directions {@code (b, -a, 0)}, {@code (c, 0, -a)} and {@code (0, c, -b)} of its
 * normal {@code (a, b, c)}. A decoded normal's components are multiples of one power of two below 64 of them, so the dot
 * product of normal and direction is zero exactly, in float.
 */
public final class ParallelSlabRays {

    private ParallelSlabRays() {
    }

    /** @return the rays, six floats each (origin, direction), from 1.5 before the point, in either direction */
    public static float[] of(BruteForceOracle oracle) {
        var rays = new ArrayList<float[]>();
        for (int leaf = 0; leaf < oracle.leafCount(); leaf++) {
            var slab = oracle.slab(leaf);
            if (slab == null) {
                continue;
            }
            var centre = new double[3];
            for (int corner = 0; corner < 4; corner++) {
                var vertex = oracle.vertex(leaf, corner);
                for (int axis = 0; axis < 3; axis++) {
                    centre[axis] += vertex[axis] / 4.0;
                }
            }
            double square = slab[0] * slab[0] + slab[1] * slab[1] + slab[2] * slab[2];
            double off = (slab[5] - (slab[0] * centre[0] + slab[1] * centre[1] + slab[2] * centre[2])) / square;
            var point = new float[] { (float) (centre[0] + off * slab[0]), (float) (centre[1] + off * slab[1]),
                                      (float) (centre[2] + off * slab[2]) };
            var directions = new double[][] { { slab[1], -slab[0], 0 }, { slab[2], 0, -slab[0] },
                                              { 0, slab[2], -slab[1] } };
            for (int k = 0; k < 3; k++) {
                var d = directions[k];
                double longest = Math.max(Math.abs(d[0]), Math.max(Math.abs(d[1]), Math.abs(d[2])));
                if (longest == 0) {
                    continue;
                }
                // a power of two keeps the zero exact
                double scale = Math.scalb(1.0, -Math.getExponent(longest)) * ((leaf + k) % 2 == 0 ? 1 : -1);
                var ray = new float[6];
                for (int axis = 0; axis < 3; axis++) {
                    ray[3 + axis] = (float) (d[axis] * scale);
                    ray[axis] = (float) (point[axis] - 1.5 * d[axis] * scale);
                }
                rays.add(ray);
            }
        }
        var all = new float[6 * rays.size()];
        for (int i = 0; i < rays.size(); i++) {
            System.arraycopy(rays.get(i), 0, all, 6 * i, 6);
        }
        return all;
    }
}
