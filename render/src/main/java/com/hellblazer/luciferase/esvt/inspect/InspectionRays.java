// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.inspect;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.Random;

/** The rays of an inspection, six floats each (origin, unit direction), as both readers receive them. */
public final class InspectionRays {

    private InspectionRays() {
    }

    static InspectionRay ray(float[] rays, int index) {
        int at = index * 6;
        return new InspectionRay(List.of(rays[at], rays[at + 1], rays[at + 2]),
                                 List.of(rays[at + 3], rays[at + 4], rays[at + 5]));
    }

    /** A ray through {@code origin} along {@code direction}, which is normalised here. */
    static float[] of(Point3f origin, Vector3f direction) {
        var unit = new Vector3f(direction);
        if (unit.lengthSquared() == 0f) {
            throw new IllegalArgumentException("a ray needs a direction");
        }
        unit.normalize();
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
