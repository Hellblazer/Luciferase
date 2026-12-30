// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision.physics;

import java.util.Arrays;

/**
 * The impulses of several contacts solved all at once, for the collisions that passing over them one at a time does not
 * finish: contacts that hold much the same motion trade their impulse by very little a pass.
 * <p>
 * The conditions are those of {@link CoulombContact} at every contact together, written as one equation that is zero
 * where they hold (Alart and Curnier's), and brought to zero by Newton's method, held back as Levenberg and Marquardt
 * do: redundant contacts leave the matrix singular.
 * <p>
 * Each contact has one unknown, the impulse along the normal, or with friction three, that and two along the tangents.
 * {@code w} takes impulses to the change they make in the velocities of A against B at the contacts.
 *
 * @author hal.hildebrand
 */
final class ContactNewton {

    private static final int    STEPS   = 60;
    private static final double LEAST   = 1e-12; // of the damping, against the size of the matrix
    private static final double GIVE_UP = 1e8;

    private ContactNewton() {
    }

    /**
     * The impulses at which every contact's conditions hold to within {@code tolerance} of a speed, or null where none
     * was come to from {@code start}.
     *
     * @param w        the change of velocity at one contact for an impulse at another, symmetric
     * @param free     the velocities of A against B with no impulse at any contact
     * @param floor    the least impulse along the normal at each contact
     * @param friction the coefficient of friction; nothing for one unknown at a contact
     */
    static double[] solve(double[][] w, double[] free, double[] floor, double friction, double[] start,
                          double tolerance) {
        var unknowns = free.length;
        var impulse = start.clone();
        var jacobian = new double[unknowns][unknowns];
        var residual = new double[unknowns];
        residual(w, free, floor, friction, impulse, residual, jacobian);
        var merit = square(residual);
        var damping = 1e-6;
        var tried = new double[unknowns];
        var other = new double[unknowns];
        var otherJacobian = new double[unknowns][unknowns];
        for (var step = 0; step < STEPS; step++) {
            if (largest(residual) <= tolerance) {
                for (var k = 0; k < floor.length; k++) {
                    var n = k * unknowns / floor.length;
                    impulse[n] = Math.max(impulse[n], floor[k]);
                }
                return impulse;
            }
            var change = damped(jacobian, residual, damping);
            if (change != null) {
                for (var i = 0; i < unknowns; i++) {
                    tried[i] = impulse[i] + change[i];
                }
                residual(w, free, floor, friction, tried, other, otherJacobian);
                var next = square(other);
                if (next < merit) {
                    merit = next;
                    System.arraycopy(tried, 0, impulse, 0, unknowns);
                    System.arraycopy(other, 0, residual, 0, unknowns);
                    var swap = jacobian;
                    jacobian = otherJacobian;
                    otherJacobian = swap;
                    damping = Math.max(LEAST, damping / 10);
                    continue;
                }
            }
            damping *= 10;
            if (damping > GIVE_UP) {
                break;
            }
        }
        return null;
    }

    /** How far the conditions are from holding, each as a speed, and how that changes with each unknown. */
    private static void residual(double[][] w, double[] free, double[] floor, double friction, double[] impulse,
                                 double[] residual, double[][] jacobian) {
        var unknowns = free.length;
        var each = unknowns / floor.length;
        var velocity = new double[unknowns];
        for (var i = 0; i < unknowns; i++) {
            velocity[i] = free[i];
            for (var j = 0; j < unknowns; j++) {
                velocity[i] -= w[i][j] * impulse[j];
            }
            Arrays.fill(jacobian[i], 0);
        }
        for (var k = 0; k < floor.length; k++) {
            var n = k * each;
            var give = w[n][n];
            // pushed until it stops closing, or left with no more than the least
            if (impulse[n] + velocity[n] / give > floor[k]) {
                residual[n] = -velocity[n];
                System.arraycopy(w[n], 0, jacobian[n], 0, unknowns);
            } else {
                residual[n] = (impulse[n] - floor[k]) * give;
                jacobian[n][n] = give;
            }
            if (each == 1) {
                continue;
            }
            var along = (w[n + 1][n + 1] + w[n + 2][n + 2]) / 2;
            var x = impulse[n + 1] + velocity[n + 1] / along;
            var y = impulse[n + 2] + velocity[n + 2] / along;
            var size = Math.hypot(x, y);
            var most = friction * Math.max(0, impulse[n]);
            if (size <= most) {
                // not sliding
                for (var t = 1; t <= 2; t++) {
                    residual[n + t] = -velocity[n + t];
                    System.arraycopy(w[n + t], 0, jacobian[n + t], 0, unknowns);
                }
                continue;
            }
            // sliding: the friction at its limit and dead against the sliding
            var way = new double[] { x / size, y / size };
            var bend = most / size;
            for (var t = 0; t < 2; t++) {
                var row = jacobian[n + 1 + t];
                residual[n + 1 + t] = (impulse[n + 1 + t] - most * way[t]) * along;
                row[n + 1 + t] += along;
                if (impulse[n] > 0) {
                    row[n] -= way[t] * friction * along;
                }
                for (var q = 0; q < 2; q++) {
                    var turn = bend * ((t == q ? 1 : 0) - way[t] * way[q]);
                    row[n + 1 + q] -= turn * along;
                    for (var j = 0; j < unknowns; j++) {
                        row[j] += turn * w[n + 1 + q][j];
                    }
                }
            }
        }
    }

    /** The change that would bring the residual to nothing, held back by {@code damping}; null if none can be had. */
    private static double[] damped(double[][] jacobian, double[] residual, double damping) {
        var unknowns = residual.length;
        var square = new double[unknowns][unknowns];
        var change = new double[unknowns];
        var size = 0.0;
        for (var i = 0; i < unknowns; i++) {
            for (var j = 0; j <= i; j++) {
                for (var row = 0; row < unknowns; row++) {
                    square[i][j] += jacobian[row][i] * jacobian[row][j];
                }
            }
            for (var row = 0; row < unknowns; row++) {
                change[i] -= jacobian[row][i] * residual[row];
            }
            size = Math.max(size, square[i][i]);
        }
        // Cholesky's, in place in the lower half, then the two triangles
        for (var i = 0; i < unknowns; i++) {
            square[i][i] += damping * size;
            for (var j = 0; j <= i; j++) {
                var sum = square[i][j];
                for (var k = 0; k < j; k++) {
                    sum -= square[i][k] * square[j][k];
                }
                if (i == j) {
                    if (!(sum > 0)) {
                        return null;
                    }
                    square[i][i] = Math.sqrt(sum);
                } else {
                    square[i][j] = sum / square[j][j];
                }
            }
        }
        for (var i = 0; i < unknowns; i++) {
            for (var k = 0; k < i; k++) {
                change[i] -= square[i][k] * change[k];
            }
            change[i] /= square[i][i];
        }
        for (var i = unknowns - 1; i >= 0; i--) {
            for (var k = i + 1; k < unknowns; k++) {
                change[i] -= square[k][i] * change[k];
            }
            change[i] /= square[i][i];
        }
        return change;
    }

    private static double square(double[] values) {
        var sum = 0.0;
        for (var value : values) {
            sum += value * value;
        }
        return sum;
    }

    private static double largest(double[] values) {
        var most = 0.0;
        for (var value : values) {
            most = Math.max(most, Math.abs(value));
        }
        return most;
    }
}
