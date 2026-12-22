/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Frustum3D#createPerspective} for near planes from 1e-4 to 1 times the scale of the scene: the planes come
 * from the camera axes and the field of view, not from three points that are nearly one line when the near plane is
 * small. The check is an independent classification of random points in camera coordinates (double precision).
 *
 * @author hal.hildebrand
 */
class Frustum3DPerspectiveConstructionTest {

    static Stream<Arguments> nearAndScale() {
        var out = Stream.<Arguments>builder();
        for (float scale : new float[] { 1f, 10f, 1000f }) {
            for (float nearUnit : new float[] { 1e-4f, 1e-3f, 1e-2f, 1e-1f, 1f }) {
                out.add(Arguments.of(scale, nearUnit));
            }
        }
        return out.build();
    }

    @ParameterizedTest(name = "scale {0}, near {1} of it")
    @MethodSource("nearAndScale")
    void aSmallNearPlaneBuildsTheFrustumTheCameraDescribes(float scale, float nearUnit) {
        // At scale 1000 a near plane of 1e-4 of it is 0.1: float precision at 500 is 3e-5, so the near plane is
        // resolved. The same near plane at scale 1 is 1e-4, with the coordinates near 0.5.
        float near = nearUnit * scale;
        float far = 10f * scale;
        float fovy = (float) Math.toRadians(40);
        float aspect = 1.5f;
        var eye = new Point3f(0.5f * scale, 0.15f * scale, 0.5f * scale);
        var forward = new Vector3f(0.3f, 0.1f, 0.9f);
        forward.normalize();
        var target = new Point3f(eye.x + forward.x * scale, eye.y + forward.y * scale, eye.z + forward.z * scale);
        var up = new Vector3f(0.2f, 1f, -0.1f);

        var frustum = Frustum3D.createPerspective(eye, target, up, fovy, aspect, near, far);

        // The camera axes, in double precision, from the same inputs.
        double[] f = norm(forward.x, forward.y, forward.z);
        double[] r = norm(cross(f, new double[] { up.x, up.y, up.z }));
        double[] u = cross(r, f);
        double tanH = Math.tan(fovy / 2.0), tanW = tanH * aspect;

        var random = new Random(20_261_222L);
        int inside = 0, outside = 0;
        // Points in a cone-sized box ahead of the camera, so that both sides are common.
        for (int i = 0; i < 20_000; i++) {
            double depth = Math.pow(10, random.nextDouble() * 2.2 - 1.2) * scale; // 0.06 .. 10 times the scale
            double lx = (random.nextDouble() * 2 - 1) * 1.3 * depth * tanW;
            double ly = (random.nextDouble() * 2 - 1) * 1.3 * depth * tanH;
            double px = eye.x + f[0] * depth + r[0] * lx + u[0] * ly;
            double py = eye.y + f[1] * depth + r[1] * lx + u[1] * ly;
            double pz = eye.z + f[2] * depth + r[2] * lx + u[2] * ly;
            if (px < 0 || py < 0 || pz < 0) {
                continue; // containsPoint takes positive coordinates only
            }
            var p = new Point3f((float) px, (float) py, (float) pz);
            // Camera coordinates of the float point, in double.
            double dx = p.x - (double) eye.x, dy = p.y - (double) eye.y, dz = p.z - (double) eye.z;
            double cf = dx * f[0] + dy * f[1] + dz * f[2];
            double cr = dx * r[0] + dy * r[1] + dz * r[2];
            double cu = dx * u[0] + dy * u[1] + dz * u[2];
            // Margin: float rounding of the coordinates and of the plane arithmetic, relative to the scale.
            double margin = 2e-4 * scale;
            double slackW = margin + 1e-3 * cf * tanW, slackH = margin + 1e-3 * cf * tanH;
            boolean clearlyIn = cf > near + margin && cf < far - margin && Math.abs(cr) < cf * tanW - slackW
                                && Math.abs(cu) < cf * tanH - slackH;
            boolean clearlyOut = cf < near - margin || cf > far + margin || Math.abs(cr) > cf * tanW + slackW
                                 || Math.abs(cu) > cf * tanH + slackH;
            if (clearlyIn) {
                inside++;
                assertTrue(frustum.containsPoint(p), "point " + p + " is inside the camera's view volume (depth " + cf
                                                     + ", across " + cr + ", up " + cu + ") and outside the frustum");
            } else if (clearlyOut) {
                outside++;
                assertTrue(!frustum.containsPoint(p), "point " + p + " is outside the camera's view volume (depth "
                                                      + cf + ", across " + cr + ", up " + cu + ") and inside the frustum");
            }
        }
        assertTrue(inside > 200 && outside > 200, "the check saw both sides: in " + inside + " out " + outside);
    }

    @Test
    void theSidePlanesPassThroughTheCameraAndTheNearPlaneIsAtTheNearDistance() {
        var eye = new Point3f(0.5f, 0.15f, 0.5f);
        var target = new Point3f(0.5f, 0.15f, 1.5f);
        var frustum = Frustum3D.createPerspective(eye, target, new Vector3f(0, 1, 0), (float) Math.toRadians(30), 1f,
                                                  0.001f, 10f);
        var planes = frustum.getPlanes();
        // near, far, left, right, top, bottom
        for (int i = 2; i < 6; i++) {
            assertEquals(0f, planes[i].distanceToPoint(eye), 1e-6f, "side plane " + i + " contains the camera");
        }
        // A point 0.003 ahead is 0.002 behind the near plane's outward side: distance -0.002 (inside is negative).
        assertEquals(-0.002f, planes[0].distanceToPoint(new Point3f(0.5f, 0.15f, 0.503f)), 1e-6f,
                     "the near plane is 0.001 ahead of the camera");
    }

    private static double[] cross(double[] a, double[] b) {
        return new double[] { a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0] };
    }

    private static double[] norm(double x, double y, double z) {
        return norm(new double[] { x, y, z });
    }

    private static double[] norm(double[] v) {
        double l = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        return new double[] { v[0] / l, v[1] / l, v[2] / l };
    }
}
