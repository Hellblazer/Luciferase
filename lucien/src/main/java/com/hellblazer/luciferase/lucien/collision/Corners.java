// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import java.util.Arrays;

/** The corners of a mesh being worked on, by number. Corners are added as triangles are cut, and never taken away. */
final class Corners {

    private double[][] at;
    private int        count;

    Corners(double[][] given) {
        at = Arrays.copyOf(given, Math.max(16, given.length));
        count = given.length;
    }

    /** The coordinates of a corner: the array the corners keep, not to be written. */
    double[] at(int corner) {
        return at[corner];
    }

    int add(double[] p) {
        if (count == at.length) {
            at = Arrays.copyOf(at, count + count / 2 + 16);
        }
        at[count] = p;
        return count++;
    }

    int count() {
        return count;
    }
}
