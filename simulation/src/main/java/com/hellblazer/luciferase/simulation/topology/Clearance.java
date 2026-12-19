/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.topology;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;

/**
 * The clearance of a leaf and the bound on the sensing radius (RDR-024 step 4, Luciferase-rfxk9.9).
 * <p>
 * The clearance of a leaf is its cube edge divided by the square root of 3. Candidate neighbours for the
 * ghost rule are the leaves that touch a bubble's own leaf, which is enough while
 * <pre>    R_max &lt; clearance of the smallest leaf present</pre>
 * The inequality is strict: at exactly that distance a point can lie on a leaf that does not touch. A
 * radius of 0 (no behaviour senses anything) always passes.
 * <p>
 * <b>Floating-point form.</b> The clearance is computed once, in double, and rounded to float:
 * {@code (float) (edge / Math.sqrt(3))}. The test is the float comparison {@code rMax < clearance}.
 * A radius equal to that float fails, and the next float below it passes. The nearest float to the clearance
 * can lie below the true value by at most half a float step, so the test may refuse a radius that is below the
 * true clearance by less than that; it never accepts one at or above it. A NaN radius fails, because every
 * comparison with NaN is false.
 */
public final class Clearance {

    private static final double SQRT_3 = Math.sqrt(3.0);

    private Clearance() {
    }

    /** Clearance of a leaf whose cube edge is {@code cubeEdge}. */
    public static float ofEdge(float cubeEdge) {
        return (float) (cubeEdge / SQRT_3);
    }

    /** Clearance of a leaf at Tetree {@code level}; its cube edge is {@code 2^(21 - level)}. */
    public static float ofLevel(byte level) {
        return ofEdge(Constants.lengthAtLevel(level));
    }

    /** True when {@code rMax} is strictly below {@code clearance}. False for NaN. */
    public static boolean allows(float rMax, float clearance) {
        return rMax >= 0f && rMax < clearance;
    }

    /** The level of the deepest (smallest) leaf registered in {@code grid}, or {@code -1} when it has none. */
    public static byte smallestLeafLevel(TetreeBubbleGrid grid) {
        byte deepest = -1;
        for (var key : grid.getBubblesWithKeys().keySet()) {
            deepest = (byte) Math.max(deepest, key.getLevel());
        }
        return deepest;
    }

    /** Clearance of the smallest leaf present in {@code grid}; {@code +Infinity} when the grid has no leaf. */
    public static float ofSmallestLeaf(TetreeBubbleGrid grid) {
        var level = smallestLeafLevel(grid);
        return level < 0 ? Float.POSITIVE_INFINITY : ofLevel(level);
    }

    /**
     * Requires {@code rMax} to be strictly below the clearance of the smallest leaf present in {@code grid}.
     *
     * @throws IllegalArgumentException with both numbers in the message when it is not
     */
    public static void require(TetreeBubbleGrid grid, float rMax) {
        var level = smallestLeafLevel(grid);
        if (level < 0) {
            return;
        }
        float clearance = ofLevel(level);
        if (!allows(rMax, clearance)) {
            throw new IllegalArgumentException(
                "sensing radius R_max " + rMax + " must be below the clearance " + clearance
                + " of the smallest leaf (level " + level + ", cube edge " + Constants.lengthAtLevel(level)
                + ", clearance = edge / sqrt(3))");
        }
    }
}
