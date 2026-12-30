// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Matrix3f;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Shapes refuse parts that are not finite, as a capsule and a hull do.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ShapeInputTest {

    private static final float[] NOT_FINITE = { Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY };

    @Test
    void aSphereOrABoxOfAPartThatIsNotFiniteIsRefused() {
        var upright = new Matrix3f();
        upright.setIdentity();
        for (var bad : NOT_FINITE) {
            for (var centre : new Point3f[] { new Point3f(bad, 0, 0), new Point3f(0, bad, 0),
                                              new Point3f(0, 0, bad) }) {
                assertThrows(IllegalArgumentException.class, () -> new SphereShape(centre, 1), "sphere " + centre);
                assertThrows(IllegalArgumentException.class, () -> new BoxShape(centre, 1, 1, 1), "box " + centre);
                assertThrows(IllegalArgumentException.class,
                             () -> new OrientedBoxShape(centre, new Vector3f(1, 1, 1), upright), "turned " + centre);
            }
            assertThrows(IllegalArgumentException.class, () -> new SphereShape(new Point3f(), bad), "radius " + bad);
            for (var half : new Vector3f[] { new Vector3f(bad, 1, 1), new Vector3f(1, bad, 1),
                                             new Vector3f(1, 1, bad) }) {
                assertThrows(IllegalArgumentException.class, () -> new BoxShape(new Point3f(), half), "box " + half);
                assertThrows(IllegalArgumentException.class,
                             () -> new OrientedBoxShape(new Point3f(), half, upright), "turned " + half);
            }
            for (var element = 0; element < 9; element++) {
                var turn = new Matrix3f(upright);
                turn.setElement(element / 3, element % 3, bad);
                assertThrows(IllegalArgumentException.class,
                             () -> new OrientedBoxShape(new Point3f(), new Vector3f(1, 1, 1), turn), turn.toString());
            }
        }
    }

    /** A shape already made and then moved beyond the floats can still be copied. */
    @Test
    void aShapeMovedToWhereNothingIsFiniteStillHasACopy() {
        var upright = new Matrix3f();
        upright.setIdentity();
        for (var shape : new CollisionShape[] { new SphereShape(new Point3f(), 1),
                                                new BoxShape(new Point3f(), 1, 1, 1),
                                                new OrientedBoxShape(new Point3f(), new Vector3f(1, 1, 1),
                                                                     upright) }) {
            shape.translate(new Vector3f(Float.POSITIVE_INFINITY, 0, 0));
            var copy = assertDoesNotThrow(shape::copy);
            assertEquals(shape.getClass(), copy.getClass());
            assertEquals(shape.getPosition(), copy.getPosition(), "the copy is where the shape is");
        }
    }
}
