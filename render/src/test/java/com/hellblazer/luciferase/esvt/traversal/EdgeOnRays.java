// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import java.util.Random;

/**
 * Rays almost in the plane of a leaf face, each through a point of that face.
 */
public final class EdgeOnRays {

    private static final int[][] FACES = { { 1, 2, 3 }, { 0, 2, 3 }, { 0, 1, 3 }, { 0, 1, 2 } };

    private EdgeOnRays() {
    }

    /**
     * @param angle the angle between the ray and the face's plane, radians
     * @return {@code count} rays, six floats each (origin, direction), from 1 to 2 before the point of the face
     */
    public static float[] at(BruteForceOracle oracle, double angle, int count, long seed) {
        var random = new Random(seed);
        var rays = new float[6 * count];
        for (int i = 0; i < count; i++) {
            int leaf = random.nextInt(oracle.leafCount());
            var face = FACES[random.nextInt(4)];
            var a = oracle.vertex(leaf, face[0]);
            var b = oracle.vertex(leaf, face[1]);
            var c = oracle.vertex(leaf, face[2]);
            double u = random.nextDouble(), v = random.nextDouble();
            if (u + v > 1) {
                u = 1 - u;
                v = 1 - v;
            }
            var point = new double[3];
            var e1 = new double[3];
            var e2 = new double[3];
            for (int k = 0; k < 3; k++) {
                e1[k] = (double) b[k] - a[k];
                e2[k] = (double) c[k] - a[k];
                point[k] = a[k] + u * e1[k] + v * e2[k];
            }
            var normal = unit(new double[] { e1[1] * e2[2] - e1[2] * e2[1], e1[2] * e2[0] - e1[0] * e2[2],
                                             e1[0] * e2[1] - e1[1] * e2[0] });
            var along = new double[] { random.nextGaussian(), random.nextGaussian(), random.nextGaussian() };
            double out = along[0] * normal[0] + along[1] * normal[1] + along[2] * normal[2];
            for (int k = 0; k < 3; k++) {
                along[k] -= out * normal[k];
            }
            along = unit(along);
            double side = random.nextBoolean() ? 1 : -1;
            double back = 1 + random.nextDouble();
            for (int k = 0; k < 3; k++) {
                double d = Math.cos(angle) * along[k] + side * Math.sin(angle) * normal[k];
                rays[6 * i + k] = (float) (point[k] - back * d);
                rays[6 * i + 3 + k] = (float) d;
            }
        }
        return rays;
    }

    private static double[] unit(double[] v) {
        double length = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        return new double[] { v[0] / length, v[1] / length, v[2] / length };
    }
}
