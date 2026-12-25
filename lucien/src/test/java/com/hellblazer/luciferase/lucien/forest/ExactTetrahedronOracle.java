// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import javax.vecmath.Point3d;
import java.math.BigDecimal;

/**
 * Containment by the signs of four determinants, filtered in double and exact when in doubt, for any tetrahedron: the
 * oracle for {@link TetrahedralBounds#containsPoint}, which decides by the order of the coordinates.
 *
 * @author hal.hildebrand
 */
final class ExactTetrahedronOracle {

    /** Relative error bound of the determinant in double arithmetic, with room to spare. */
    private static final double FILTER = 1e-14;

    private final double[][] v;
    private final float      topX;
    private final float      topY;
    private final float      topZ;

    ExactTetrahedronOracle(TetrahedralBounds tetrahedron) {
        v = new double[4][];
        var vertices = tetrahedron.vertices();
        for (int i = 0; i < 4; i++) {
            Point3d p = vertices[i];
            v[i] = new double[] { p.x, p.y, p.z };
        }
        topX = tetrahedron.domain().getMaxX();
        topY = tetrahedron.domain().getMaxY();
        topZ = tetrahedron.domain().getMaxZ();
    }

    boolean containsPoint(float x, float y, float z) {
        var p = new double[] { x, y, z };
        // the step off a face goes up, except from the box's high face, where up would leave the box
        var step = new int[] { x >= topX ? -1 : 1, y >= topY ? -1 : 1, z >= topZ ? -1 : 1 };
        for (int opposite = 0; opposite < 4; opposite++) {
            var a = v[(opposite + 1) & 3];
            var b = v[(opposite + 2) & 3];
            var c = v[(opposite + 3) & 3];
            var inside = side(a, b, c, v[opposite]);
            if (inside == 0) {
                return false; // flat: holds nothing
            }
            var side = side(a, b, c, p);
            if (side == 0) {
                side = sideOfStep(a, b, c, step);
            }
            if (side != inside) {
                return false;
            }
        }
        return true;
    }

    /** The sign of det(b - a, c - a, p - a), exact. */
    private static int side(double[] a, double[] b, double[] c, double[] p) {
        double ux = b[0] - a[0], uy = b[1] - a[1], uz = b[2] - a[2];
        double vx = c[0] - a[0], vy = c[1] - a[1], vz = c[2] - a[2];
        double wx = p[0] - a[0], wy = p[1] - a[1], wz = p[2] - a[2];
        var det = wx * (uy * vz - uz * vy) + wy * (uz * vx - ux * vz) + wz * (ux * vy - uy * vx);
        var magnitude = Math.abs(wx) * (Math.abs(uy * vz) + Math.abs(uz * vy))
                        + Math.abs(wy) * (Math.abs(uz * vx) + Math.abs(ux * vz))
                        + Math.abs(wz) * (Math.abs(ux * vy) + Math.abs(uy * vx));
        if (Math.abs(det) > FILTER * magnitude) {
            return det > 0 ? 1 : -1;
        }
        var exact = BigDecimal.ZERO;
        for (int axis = 0; axis < 3; axis++) {
            exact = exact.add(exact(p[axis]).subtract(exact(a[axis])).multiply(normal(a, b, c, axis)));
        }
        return exact.signum();
    }

    /** The side a point on the plane of a, b and c moves to under the step: the first axis the plane is not along. */
    private static int sideOfStep(double[] a, double[] b, double[] c, int[] step) {
        for (int axis = 0; axis < 3; axis++) {
            var sign = normal(a, b, c, axis).signum();
            if (sign != 0) {
                return sign * step[axis];
            }
        }
        return 0;
    }

    /** One component of (b - a) x (c - a), exact. */
    private static BigDecimal normal(double[] a, double[] b, double[] c, int axis) {
        int j = (axis + 1) % 3, k = (axis + 2) % 3;
        var uj = exact(b[j]).subtract(exact(a[j]));
        var uk = exact(b[k]).subtract(exact(a[k]));
        var vj = exact(c[j]).subtract(exact(a[j]));
        var vk = exact(c[k]).subtract(exact(a[k]));
        return uj.multiply(vk).subtract(uk.multiply(vj));
    }

    private static BigDecimal exact(double value) {
        return new BigDecimal(value);
    }
}
