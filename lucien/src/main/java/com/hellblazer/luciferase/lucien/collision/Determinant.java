// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import javax.vecmath.Tuple3f;
import java.math.BigDecimal;

/**
 * The determinant of three differences of float points, with a sign that is never wrong: it is worked out in double,
 * and again in exact decimals where the double's rounding could have decided the sign.
 *
 * @author hal.hildebrand
 */
final class Determinant {

    /** More than the double working can be out by, as a part of the sum of its terms' magnitudes. */
    private static final double ERROR = 16 * Math.ulp(1.0);

    private Determinant() {
    }

    /** {@code det[a1 - a0, b1 - b0, c1 - c0]}. Not a number if a coordinate is not finite. */
    static double of(Tuple3f a1, Tuple3f a0, Tuple3f b1, Tuple3f b0, Tuple3f c1, Tuple3f c0) {
        var ax = (double) a1.x - a0.x;
        var ay = (double) a1.y - a0.y;
        var az = (double) a1.z - a0.z;
        var bx = (double) b1.x - b0.x;
        var by = (double) b1.y - b0.y;
        var bz = (double) b1.z - b0.z;
        var cx = (double) c1.x - c0.x;
        var cy = (double) c1.y - c0.y;
        var cz = (double) c1.z - c0.z;
        var det = ax * (by * cz - bz * cy) + ay * (bz * cx - bx * cz) + az * (bx * cy - by * cx);
        var magnitude = Math.abs(ax) * (Math.abs(by * cz) + Math.abs(bz * cy))
        + Math.abs(ay) * (Math.abs(bz * cx) + Math.abs(bx * cz))
        + Math.abs(az) * (Math.abs(bx * cy) + Math.abs(by * cx));
        if (!Double.isFinite(magnitude)) {
            return Double.NaN;
        }
        // no term of a determinant of floats underflows, so a magnitude of nothing is a determinant of nothing
        if (Math.abs(det) > ERROR * magnitude || magnitude == 0) {
            return det;
        }
        return exact(a1.x, a0.x).multiply(minor(b1.y, b0.y, c1.z, c0.z, b1.z, b0.z, c1.y, c0.y))
                                .add(exact(a1.y, a0.y).multiply(minor(b1.z, b0.z, c1.x, c0.x, b1.x, b0.x, c1.z, c0.z)))
                                .add(exact(a1.z, a0.z).multiply(minor(b1.x, b0.x, c1.y, c0.y, b1.y, b0.y, c1.x, c0.x)))
                                .doubleValue();
    }

    private static BigDecimal minor(float a1, float a0, float b1, float b0, float c1, float c0, float d1, float d0) {
        return exact(a1, a0).multiply(exact(b1, b0)).subtract(exact(c1, c0).multiply(exact(d1, d0)));
    }

    private static BigDecimal exact(float to, float from) {
        return new BigDecimal(to).subtract(new BigDecimal(from));
    }
}
