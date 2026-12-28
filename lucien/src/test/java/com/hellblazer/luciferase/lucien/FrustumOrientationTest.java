// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Both frustum factories hold the view volume their camera describes, whichever way the camera looks. Points are placed
 * in camera coordinates (across, up, depth) from axes the test derives itself.
 *
 * @author hal.hildebrand
 */
class FrustumOrientationTest {

    private static final Point3f CAMERA = new Point3f(500, 500, 500);
    private static final float   NEAR   = 10;
    private static final float   FAR    = 200;

    enum Look {
        PLUS_X(1, 0, 0, 0, 1, 0), MINUS_X(-1, 0, 0, 0, 1, 0), PLUS_Y(0, 1, 0, 0, 0, 1), MINUS_Y(0, -1, 0, 0, 0, 1),
        PLUS_Z(0, 0, 1, 0, 1, 0), MINUS_Z(0, 0, -1, 0, 1, 0), OBLIQUE(1, 1, 1, 0, 1, 0),
        PLUS_Z_UP_DOWN(0, 0, 1, 0, -1, 0), MINUS_Z_UP_DOWN(0, 0, -1, 0, -1, 0);

        final Vector3f forward;
        final Vector3f up;

        Look(float fx, float fy, float fz, float ux, float uy, float uz) {
            forward = new Vector3f(fx, fy, fz);
            forward.normalize();
            up = new Vector3f(ux, uy, uz);
        }

        Point3f lookAt() {
            return new Point3f(CAMERA.x + forward.x * 100, CAMERA.y + forward.y * 100, CAMERA.z + forward.z * 100);
        }

        /** The point {@code across} to the camera's right, {@code upward} above and {@code depth} ahead. */
        Point3f at(float across, float upward, float depth) {
            var right = new Vector3f();
            right.cross(forward, up);
            right.normalize();
            var above = new Vector3f();
            above.cross(right, forward);
            above.normalize();
            return new Point3f(CAMERA.x + forward.x * depth + right.x * across + above.x * upward,
                               CAMERA.y + forward.y * depth + right.y * across + above.y * upward,
                               CAMERA.z + forward.z * depth + right.z * across + above.z * upward);
        }
    }

    /** A window of half width 50 and half height 30, centred on the camera's axis. */
    @ParameterizedTest
    @EnumSource(Look.class)
    void orthographicHoldsItsWindow(Look look) {
        var frustum = Frustum3D.createOrthographic(CAMERA, look.lookAt(), look.up, 450, 550, 470, 530, NEAR, FAR);

        assertInside(frustum, look.at(0, 0, 100));
        for (var across : new float[] { -45, 45 }) {
            for (var upward : new float[] { -25, 25 }) {
                assertInside(frustum, look.at(across, upward, 100));
            }
        }
        assertOutside(frustum, look.at(-60, 0, 100));
        assertOutside(frustum, look.at(60, 0, 100));
        assertOutside(frustum, look.at(0, -40, 100));
        assertOutside(frustum, look.at(0, 40, 100));
        assertOutside(frustum, look.at(0, 0, 5));
        assertOutside(frustum, look.at(0, 0, 250));
        assertOutside(frustum, look.at(0, 0, -50));

        var centre = look.at(0, 0, 100);
        assertTrue(frustum.intersectsAABB(centre.x - 1, centre.y - 1, centre.z - 1, centre.x + 1, centre.y + 1,
                                          centre.z + 1), "a box at the centre");
        var aside = look.at(90, 0, 100);
        assertFalse(frustum.intersectsAABB(aside.x - 1, aside.y - 1, aside.z - 1, aside.x + 1, aside.y + 1,
                                           aside.z + 1), "a box well to the right");
    }

    @ParameterizedTest
    @EnumSource(Look.class)
    void perspectiveHoldsItsViewVolume(Look look) {
        var frustum = Frustum3D.createPerspective(CAMERA, look.lookAt(), look.up, (float) Math.toRadians(60), 1.5f,
                                                  NEAR, FAR);
        var halfHeight = (float) (100 * Math.tan(Math.toRadians(30)));
        var halfWidth = 1.5f * halfHeight;

        assertInside(frustum, look.at(0, 0, 100));
        for (var across : new float[] { -0.9f, 0.9f }) {
            for (var upward : new float[] { -0.9f, 0.9f }) {
                assertInside(frustum, look.at(across * halfWidth, upward * halfHeight, 100));
            }
        }
        assertOutside(frustum, look.at(-1.1f * halfWidth, 0, 100));
        assertOutside(frustum, look.at(1.1f * halfWidth, 0, 100));
        assertOutside(frustum, look.at(0, -1.1f * halfHeight, 100));
        assertOutside(frustum, look.at(0, 1.1f * halfHeight, 100));
        assertOutside(frustum, look.at(0, 0, 5));
        assertOutside(frustum, look.at(0, 0, 250));
        assertOutside(frustum, look.at(0, 0, -50));
    }

    /** Off-centre windows of a camera along z are world x and y ranges, looking either way. */
    @ParameterizedTest
    @EnumSource(names = { "PLUS_Z", "MINUS_Z", "PLUS_Z_UP_DOWN", "MINUS_Z_UP_DOWN" })
    void anOffCentreWindowAlongZIsAWorldRange(Look look) {
        var frustum = Frustum3D.createOrthographic(CAMERA, look.lookAt(), look.up, 520, 580, 530, 570, NEAR, FAR);
        var z = CAMERA.z + look.forward.z * 100;

        assertInside(frustum, new Point3f(550, 550, z));
        assertOutside(frustum, new Point3f(450, 550, z));
        assertOutside(frustum, new Point3f(590, 550, z));
        assertOutside(frustum, new Point3f(550, 450, z));
        assertOutside(frustum, new Point3f(550, 580, z));
    }

    /** An up vector along the view direction leaves the roll open, so only points that no roll changes are asked. */
    @ParameterizedTest
    @EnumSource(names = { "PLUS_Y", "MINUS_Y" })
    void anUpVectorAlongTheViewStillMakesAFrustum(Look look) {
        var up = new Vector3f(0, 1, 0);
        var orthographic = Frustum3D.createOrthographic(CAMERA, look.lookAt(), up, 450, 550, 470, 530, NEAR, FAR);
        var perspective = Frustum3D.createPerspective(CAMERA, look.lookAt(), up, (float) Math.toRadians(60), 1f, NEAR,
                                                      FAR);
        for (var frustum : new Frustum3D[] { orthographic, perspective }) {
            assertInside(frustum, look.at(0, 0, 100));
            assertInside(frustum, look.at(20, 0, 100));
            assertInside(frustum, look.at(0, -20, 100));
            assertOutside(frustum, look.at(100, 0, 100));
            assertOutside(frustum, look.at(0, -100, 100));
            assertOutside(frustum, look.at(0, 0, 5));
            assertOutside(frustum, look.at(0, 0, 250));
            var beside = look.at(100, 0, 100);
            assertFalse(frustum.intersectsAABB(beside.x - 1, beside.y - 1, beside.z - 1, beside.x + 1, beside.y + 1,
                                               beside.z + 1), "a box well to the side");
        }
    }

    @Test
    void aCameraThatLooksAtItselfIsRefused() {
        var up = new Vector3f(0, 1, 0);
        assertThrows(IllegalArgumentException.class,
                     () -> Frustum3D.createOrthographic(CAMERA, CAMERA, up, 450, 550, 470, 530, NEAR, FAR));
        assertThrows(IllegalArgumentException.class,
                     () -> Frustum3D.createPerspective(CAMERA, CAMERA, up, 1f, 1f, NEAR, FAR));
    }

    private static void assertInside(Frustum3D frustum, Point3f point) {
        assertTrue(frustum.containsPoint(point), "inside: " + point);
    }

    private static void assertOutside(Frustum3D frustum, Point3f point) {
        assertFalse(frustum.containsPoint(point), "outside: " + point);
    }
}
