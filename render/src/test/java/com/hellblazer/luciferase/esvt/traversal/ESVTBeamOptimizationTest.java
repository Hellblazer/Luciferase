/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The rule {@code getBeamStart} applies on the CPU, which the compute shader's {@code getBeamStart} mirrors
 * (Luciferase-r8jrw). The coarse buffer is filled through {@code executeCoarsePass} by rays that stand at different
 * distances from a wall, so each coarse pixel holds the depth the test chose, and a ray pointing away holds a miss.
 *
 * <p>A 16 x 16 frame with a coarse size of 4 has a coarse buffer of 5 x 5. Coarse pixel k is the ray through the middle of
 * the block of fine pixels 4k .. 4k + 3, so fine pixel x is bracketed by floor((x - 2) / 4) and that plus one, and the window
 * is the 3 x 3 around the nearer of the two (the first when (x - 2) mod 4 is under 2, else the second).
 */
class ESVTBeamOptimizationTest {

    private static final float GAP = 0.05f;
    private static ESVTData wall;
    /** The distance at which a ray along +z from z = 0 meets the wall. */
    private static float wallDistance;

    @BeforeAll
    static void buildWall() {
        wall = new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(ContourFixtures.block(4, 28, 4, 28, 20, 28), 5, 32);
        var probe = new ESVTRay(0.5f, 0.5f, 0.0f, 0.0f, 0.0f, 1.0f);
        var hit = ESVTTraversal.create().castRay(probe, wall.nodes(), 0);
        if (!hit.hit) {
            throw new IllegalStateException("the probe ray meets no wall");
        }
        wallDistance = hit.t;
    }

    /** A beam object whose coarse buffer holds {@code offsets} (distances beyond the wall's front, NaN a miss), 5 x 5. */
    private static ESVTBeamOptimization coarse(float[] offsets) {
        var beam = new ESVTBeamOptimization(16, 16, 4);
        var rays = new ESVTRay[25];
        for (int i = 0; i < 25; i++) {
            rays[i] = Float.isNaN(offsets[i]) ? new ESVTRay(0.5f, 0.5f, 0.0f, 0.0f, 0.0f, -1.0f)
                                              : new ESVTRay(0.5f, 0.5f, -offsets[i], 0.0f, 0.0f, 1.0f);
        }
        beam.executeCoarsePass(rays, wall.nodes(), 0);
        return beam;
    }

    private static float[] uniform(float offset) {
        var offsets = new float[25];
        java.util.Arrays.fill(offsets, offset);
        return offsets;
    }

    @Test
    void aFlatWindowStartsTheRayOneGapBeforeTheHit() {
        var beam = coarse(uniform(0.0f));
        for (int[] pixel : new int[][] { { 6, 6 }, { 7, 7 }, { 8, 8 }, { 3, 9 }, { 12, 5 } }) {
            assertEquals(wallDistance - GAP, beam.getBeamStart(pixel[0], pixel[1], GAP), 1e-4f, "pixel " + pixel[0] + "," + pixel[1]);
        }
    }

    @Test
    void aPixelOutsideTheBracketingPairsStartsAtZero() {
        var beam = coarse(uniform(0.0f));
        // x - 2 < 0 puts the left coarse pixel at -1; the top and left edges are the cases the kernel handles the same way
        for (int[] pixel : new int[][] { { 0, 6 }, { 1, 6 }, { 6, 0 }, { 6, 1 }, { 0, 0 } }) {
            assertEquals(0.0f, beam.getBeamStart(pixel[0], pixel[1], GAP), "pixel " + pixel[0] + "," + pixel[1]);
        }
        // the far edge: x = 15 is bracketed by coarse 3 and 4, both in the buffer, so a start is given
        assertEquals(wallDistance - GAP, beam.getBeamStart(15, 15, GAP), 1e-4f);
        assertEquals(wallDistance - GAP, beam.getBeamStart(2, 2, GAP), 1e-4f, "x = 2 is the first pixel with both coarse pixels");
    }

    @Test
    void theWindowIsCentredOnTheNearerOfTheBracketingPair() {
        var offsets = uniform(0.0f);
        // coarse column 3 is a miss in every row: a window that reaches column 3 gives 0
        for (int row = 0; row < 5; row++) {
            offsets[row * 5 + 3] = Float.NaN;
        }
        var beam = coarse(offsets);
        // fine x 6 and 7: pair (1, 2), nearer 1, window 0..2: no miss
        assertEquals(wallDistance - GAP, beam.getBeamStart(6, 6, GAP), 1e-4f, "x = 6, window 0..2");
        assertEquals(wallDistance - GAP, beam.getBeamStart(7, 6, GAP), 1e-4f, "x = 7, window 0..2");
        // fine x 8: pair (1, 2), 8 - 2 = 6, 6 - 4 = 2, 2 * 2 >= 4, so the nearer is 2: window 1..3, which has the miss
        assertEquals(0.0f, beam.getBeamStart(8, 6, GAP), "x = 8 centres on 2, window 1..3");
        // fine x 11: pair (2, 3), 11 - 2 = 9, 9 - 8 = 1: nearer 2, window 1..3
        assertEquals(0.0f, beam.getBeamStart(11, 6, GAP), "x = 11 centres on 2, window 1..3");
        // fine x 12: pair (2, 3), 12 - 2 = 10, 10 - 8 = 2: nearer 3, window 2..4
        assertEquals(0.0f, beam.getBeamStart(12, 6, GAP), "x = 12 centres on 3, window 2..4");
        // the same on the y axis: a miss in coarse row 3
        var rows = uniform(0.0f);
        for (int col = 0; col < 5; col++) {
            rows[3 * 5 + col] = Float.NaN;
        }
        var byRow = coarse(rows);
        assertEquals(wallDistance - GAP, byRow.getBeamStart(6, 7, GAP), 1e-4f);
        assertEquals(0.0f, byRow.getBeamStart(6, 8, GAP), "y = 8 centres on row 2, window 1..3");
    }

    @Test
    void aMissAnywhereInTheWindowGivesZeroAndOneOutsideItDoesNot() {
        var offsets = uniform(0.0f);
        offsets[2 * 5 + 2] = Float.NaN;               // coarse (2, 2)
        var beam = coarse(offsets);
        assertEquals(0.0f, beam.getBeamStart(6, 6, GAP), "window 0..2 x 0..2 holds (2, 2), the corner");
        assertEquals(0.0f, beam.getBeamStart(8, 8, GAP), "window 1..3 holds it in the middle");
        assertEquals(0.0f, beam.getBeamStart(12, 12, GAP), "x = 12 centres on 3, window 2..4 holds it at the corner");
        assertEquals(wallDistance - GAP, beam.getBeamStart(3, 3, GAP), 1e-4f, "x = 3 centres on 0, window -1..1 clamped to 0..1: it is outside");
    }

    @Test
    void aSpreadOverTwoGapsGivesZeroAndOneUnderItStartsEarlier() {
        var offsets = uniform(0.0f);
        offsets[1 * 5 + 1] = 0.09f;                    // spread 0.09 <= 2 * 0.05
        var beam = coarse(offsets);
        assertEquals(wallDistance - 0.09f - GAP, beam.getBeamStart(6, 6, GAP), 1e-4f, "nearest - spread - gap");

        offsets[1 * 5 + 1] = 0.11f;                    // spread 0.11 > 0.10
        assertEquals(0.0f, coarse(offsets).getBeamStart(6, 6, GAP), "a step: no start");
    }

    @Test
    void theStartNeverGoesBelowZero() {
        // the nearest depth is smaller than the gap
        var beam = coarse(uniform(-wallDistance + 0.01f));     // the ray stands 0.01 from the wall
        assertEquals(0.0f, beam.getBeamStart(6, 6, GAP));
    }

    @Test
    void applyToRayMovesTMinForwardOnly() {
        var beam = coarse(uniform(0.0f));
        var ray = new ESVTRay(0.5f, 0.5f, 0.0f, 0.0f, 0.0f, 1.0f);
        ray.tMin = 0.0f;
        beam.applyToRay(ray, 6, 6, GAP);
        assertEquals(wallDistance - GAP, ray.tMin, 1e-4f);
        ray.tMin = wallDistance;                       // already past the start
        beam.applyToRay(ray, 6, 6, GAP);
        assertEquals(wallDistance, ray.tMin, "never moved back");
    }
}
