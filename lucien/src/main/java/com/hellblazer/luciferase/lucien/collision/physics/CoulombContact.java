// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision.physics;

/**
 * The impulse of one contact with friction, everything else held: it is solved outright, not stepped toward. Stepping
 * the push and then the friction in turn need not arrive: with much friction off the middle of a body each undoes the
 * other for ever, and where the passes leave off is then decided by float rounding, so that adding one velocity to both
 * bodies changed the outcome.
 * <p>
 * Everything is in the contact's frame, the normal first and two tangents after it. {@code k} takes an impulse to the
 * change it makes in the velocity of A against B (the Delassus matrix): symmetric and positive definite for a body that
 * can move.
 *
 * @author hal.hildebrand
 */
final class CoulombContact {

    private static final int HALVINGS = 60;

    private CoulombContact() {
    }

    /**
     * The impulse along the normal, no less than {@code floor}, and the friction, no longer than {@code friction} times
     * it. Either the point is pushed by the floor alone and does not close, with the friction that dissipates most; or
     * it is pushed until it stops closing, and then either does not slide at all or slides with the friction at its
     * limit and dead against the sliding.
     * <p>
     * Where much friction off the middle drives the point in however hard it is pushed, neither is to be had, and the
     * floor's answer is given although the point is left closing.
     *
     * @param u the velocity of A against B with no impulse at this contact
     */
    static double[] impulse(double[][] k, double[] u, double floor, double friction) {
        var held = new double[] { floor, 0, 0 };
        var radius = friction * floor;
        if (radius > 0) {
            var x = u[1] - k[1][0] * floor;
            var y = u[2] - k[2][0] * floor;
            var f = solve(k[1][1], k[1][2], k[2][2], x, y);
            if (Math.hypot(f[0], f[1]) > radius) {
                // on the rim of the disc: (K + t I) f = b, for the t that makes f that long
                double low = 0, high = Math.hypot(x, y) / radius;
                for (var i = 0; i < HALVINGS; i++) {
                    var t = (low + high) / 2;
                    var g = solve(k[1][1] + t, k[1][2], k[2][2] + t, x, y);
                    if (Math.hypot(g[0], g[1]) > radius) {
                        low = t;
                    } else {
                        high = t;
                    }
                }
                f = solve(k[1][1] + high, k[1][2], k[2][2] + high, x, y);
            }
            held[1] = f[0];
            held[2] = f[1];
        }
        if (u[0] - k[0][0] * floor - k[0][1] * held[1] - k[0][2] * held[2] <= 0) {
            return held;
        }

        // pushed until it stops: the push follows from the friction, and the friction opposes the sliding left, which
        // is t times itself for some t of nothing (not sliding) or more (sliding, the friction at its limit)
        var a = k[1][1] - k[1][0] * k[0][1] / k[0][0];
        var b = k[1][2] - k[1][0] * k[0][2] / k[0][0];
        var c = k[2][2] - k[2][0] * k[0][2] / k[0][0];
        var x = u[1] - k[1][0] * u[0] / k[0][0];
        var y = u[2] - k[2][0] * u[0] / k[0][0];
        var stick = solve(a, b, c, x, y);
        var push = push(k, u, stick);
        if (Math.hypot(stick[0], stick[1]) <= friction * push) {
            return push >= floor ? new double[] { push, stick[0], stick[1] } : held;
        }
        var scale = a + c;
        double low = 0, high = scale * 1e-3;
        while (excess(k, u, friction, solve(a + high, b, c + high, x, y)) > 0) {
            if (high > scale * 1e9) {
                return held;
            }
            low = high;
            high *= 2;
        }
        for (var i = 0; i < HALVINGS; i++) {
            var t = (low + high) / 2;
            if (excess(k, u, friction, solve(a + t, b, c + t, x, y)) > 0) {
                low = t;
            } else {
                high = t;
            }
        }
        var slide = solve(a + high, b, c + high, x, y);
        push = push(k, u, slide);
        return push >= floor ? new double[] { push, slide[0], slide[1] } : held;
    }

    /** The push that stops the point, with this friction. */
    private static double push(double[][] k, double[] u, double[] f) {
        return (u[0] - k[0][1] * f[0] - k[0][2] * f[1]) / k[0][0];
    }

    /** How far the friction is past what its push allows. */
    private static double excess(double[][] k, double[] u, double friction, double[] f) {
        return Math.hypot(f[0], f[1]) - friction * push(k, u, f);
    }

    /** The answer to the pair of equations {@code a p + b q = x} and {@code b p + c q = y}. */
    private static double[] solve(double a, double b, double c, double x, double y) {
        var determinant = a * c - b * b;
        return new double[] { (c * x - b * y) / determinant, (a * y - b * x) / determinant };
    }
}
