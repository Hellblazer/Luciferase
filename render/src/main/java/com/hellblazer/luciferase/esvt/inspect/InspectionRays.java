// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.Random;

/** The rays of an inspection, six floats each (origin, unit direction), as both readers receive them. */
public final class InspectionRays {

    private static final float UNIT = 1e-6f;

    private InspectionRays() {
    }

    static InspectionRay ray(float[] rays, int index) {
        int at = index * 6;
        return new InspectionRay(List.of(rays[at], rays[at + 1], rays[at + 2]),
                                 List.of(rays[at + 3], rays[at + 4], rays[at + 5]));
    }

    /**
     * A ray through {@code origin} along {@code direction}. A direction whose squared length is within {@value #UNIT} of
     * 1 is taken bit for bit, so that a ray copied out of a report is the same ray; any other is normalised.
     */
    static float[] of(Point3f origin, Vector3f direction) {
        var unit = new Vector3f(direction);
        float squared = unit.lengthSquared();
        if (squared == 0f) {
            throw new IllegalArgumentException("a ray needs a direction");
        }
        if (Math.abs(squared - 1f) > UNIT) {
            unit.normalize();
        }
        return new float[] { origin.x, origin.y, origin.z, unit.x, unit.y, unit.z };
    }

    /** The pinhole camera's ray through a pixel; (0, 0) is the top left. */
    static float[] pixel(Point3f eye, Point3f lookAt, float fovDegrees, int width, int height, int x, int y) {
        var forward = new Vector3f();
        forward.sub(lookAt, eye);
        forward.normalize();
        var right = new Vector3f();
        right.cross(forward, new Vector3f(0, 1, 0));
        if (right.lengthSquared() < 1e-6f) {
            right.cross(forward, new Vector3f(0, 0, 1));
        }
        right.normalize();
        var up = new Vector3f();
        up.cross(right, forward);
        float tan = (float) Math.tan(Math.toRadians(fovDegrees) / 2);
        float across = (2f * x / width - 1f) * tan * width / height;
        float down = (1f - 2f * y / height) * tan;
        var direction = new Vector3f(forward.x + across * right.x + down * up.x,
                                     forward.y + across * right.y + down * up.y,
                                     forward.z + across * right.z + down * up.z);
        return of(eye, direction);
    }

    /**
     * Rays that run inside the grid planes of the unit cube, where rounding decides what they touch: each lies in a
     * plane {@code m / 2^k} (k 1-6) of one axis, runs along an axis or a diagonal of that plane, and aims at a point of
     * the 1/64 grid. Every origin is on that grid too, and one in eight is inside the cube.
     */
    public static float[] grazing(long seed, int count) {
        var random = new Random(seed);
        var rays = new float[count * 6];
        var origin = new float[3];
        var direction = new float[3];
        for (int i = 0; i < count; i++) {
            int across = random.nextInt(3);
            int first = (across + 1) % 3, second = (across + 2) % 3;
            int level = 1 + random.nextInt(6);
            origin[across] = (1 + random.nextInt((1 << level) - 1)) / (float) (1 << level);
            direction[across] = 0f;
            // the eight directions of the plane: (1, 0), (1, 1), (0, 1) and so on around
            int turn = random.nextInt(8);
            direction[first] = sign(turn);
            direction[second] = sign((turn + 6) % 8);
            // one in eight starts at the point it aims at, inside the cube
            float back = i % 8 == 7 ? 0f : (64 + random.nextInt(128)) / 64f;
            for (int axis : new int[] { first, second }) {
                origin[axis] = (1 + random.nextInt(63)) / 64f - direction[axis] * back;
            }
            System.arraycopy(of(new Point3f(origin), new Vector3f(direction)), 0, rays, i * 6, 6);
        }
        return rays;
    }

    /** The cosine's sign of eighth turn {@code turn}: 1, 1, 0, -1, -1, -1, 0, 1. */
    private static float sign(int turn) {
        return turn == 2 || turn == 6 ? 0f : turn > 2 && turn < 6 ? -1f : 1f;
    }

    /**
     * Rays toward points inside the unit cube: seven in eight start 2 from its centre, one in eight starts inside it.
     */
    public static float[] seeded(long seed, int count) {
        var random = new Random(seed);
        var rays = new float[count * 6];
        for (int i = 0; i < count; i++) {
            var origin = new Point3f();
            if (i % 8 == 7) {
                origin.set(random.nextFloat(), random.nextFloat(), random.nextFloat());
            } else {
                var out = new Vector3f((float) random.nextGaussian(), (float) random.nextGaussian(),
                                       (float) random.nextGaussian());
                out.normalize();
                origin.set(0.5f + 2 * out.x, 0.5f + 2 * out.y, 0.5f + 2 * out.z);
            }
            var direction = new Vector3f(0.1f + 0.8f * random.nextFloat() - origin.x,
                                         0.1f + 0.8f * random.nextFloat() - origin.y,
                                         0.1f + 0.8f * random.nextFloat() - origin.z);
            System.arraycopy(of(origin, direction), 0, rays, i * 6, 6);
        }
        return rays;
    }
}
