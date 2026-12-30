// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import java.util.Random;

/**
 * Rays with a zero direction component, six floats each (origin, direction). Those of
 * {@code InspectionRays.grazing} run along an axis or a diagonal of a grid plane; these are the others.
 */
public final class AxisRays {

    private AxisRays() {
    }

    /**
     * Along an axis, either way; one in eight starts inside the cube.
     *
     * @param lattice the other two coordinates of the origin are {@code m / lattice}, so the ray runs along the edges and
     *                through the vertices of a leaf grid; 0 puts them anywhere
     */
    public static float[] alongAxes(long seed, int count, int lattice) {
        var random = new Random(seed);
        var rays = new float[6 * count];
        for (int i = 0; i < count; i++) {
            int axis = random.nextInt(3);
            float way = random.nextBoolean() ? 1 : -1;
            for (int a = 0; a < 3; a++) {
                rays[6 * i + a] = lattice == 0 ? random.nextFloat()
                                               : (1 + random.nextInt(lattice - 1)) / (float) lattice;
            }
            if (i % 8 != 7) {
                rays[6 * i + axis] = way > 0 ? -1 : 2;
            }
            rays[6 * i + 3 + axis] = way;
        }
        return rays;
    }

    /** One component zero, the origin on a grid plane of that axis, the other two anywhere. */
    public static float[] inGridPlanes(long seed, int count) {
        var random = new Random(seed);
        var rays = new float[6 * count];
        for (int i = 0; i < count; i++) {
            int across = random.nextInt(3);
            int level = 1 + random.nextInt(5);
            var origin = new double[3];
            var target = new double[3];
            for (int a = 0; a < 3; a++) {
                origin[a] = random.nextFloat() * 3 - 1;
                target[a] = 0.1 + 0.8 * random.nextFloat();
            }
            origin[across] = (1 + random.nextInt((1 << level) - 1)) / (double) (1 << level);
            target[across] = origin[across];
            aim(rays, i, origin, target);
        }
        return rays;
    }

    /** Ray {@code i} from {@code origin}, rounded to floats, toward {@code target}, with a unit direction. */
    public static void aim(float[] rays, int i, double[] origin, double[] target) {
        var from = new float[] { (float) origin[0], (float) origin[1], (float) origin[2] };
        double dx = target[0] - from[0], dy = target[1] - from[1], dz = target[2] - from[2];
        double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
        System.arraycopy(from, 0, rays, 6 * i, 3);
        rays[6 * i + 3] = (float) (dx / length);
        rays[6 * i + 4] = (float) (dy / length);
        rays[6 * i + 5] = (float) (dz / length);
    }

    /**
     * Rays from inside a leaf at a point of one of its edges: the origin has every barycentric coordinate at least 1/13,
     * so that the rounded origin is inside too.
     */
    public static float[] fromInsideAtEdges(BruteForceOracle oracle, long seed, int count) {
        var random = new java.util.Random(seed);
        var rays = new float[6 * count];
        for (int i = 0; i < count; i++) {
            int leaf = random.nextInt(oracle.leafCount());
            var corners = new float[4][];
            var weight = new double[4];
            double total = 0;
            for (int k = 0; k < 4; k++) {
                corners[k] = oracle.vertex(leaf, k);
                weight[k] = 0.25 + random.nextDouble();
                total += weight[k];
            }
            int from = random.nextInt(4), to = (from + 1 + random.nextInt(3)) % 4;
            double along = random.nextDouble();
            var origin = new double[3];
            var target = new double[3];
            for (int axis = 0; axis < 3; axis++) {
                for (int k = 0; k < 4; k++) {
                    origin[axis] += weight[k] / total * corners[k][axis];
                }
                origin[axis] = (float) origin[axis];
                target[axis] = corners[from][axis] + along * (corners[to][axis] - corners[from][axis]);
            }
            aim(rays, i, origin, target);
        }
        return rays;
    }
}
