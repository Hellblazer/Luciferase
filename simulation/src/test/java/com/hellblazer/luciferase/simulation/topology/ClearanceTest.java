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

import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 4 (Luciferase-rfxk9.9): the clearance of a leaf and the strict comparison against R_max.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class ClearanceTest {

    private TetreeBubbleGrid grid;

    @AfterEach
    void tearDown() {
        if (grid != null) {
            for (var bubble : new ArrayList<>(grid.getAllBubbles())) {
                bubble.close();
            }
        }
    }

    /** Clearance is the cube edge over the square root of 3: 512 gives 295.6, 256 gives 147.8, 128 gives 73.9. */
    @Test
    void clearanceIsTheCubeEdgeOverSqrtThree() {
        assertEquals(295.6f, Clearance.ofEdge(512f), 0.05f);
        assertEquals(147.8f, Clearance.ofEdge(256f), 0.05f);
        assertEquals(73.9f, Clearance.ofEdge(128f), 0.05f);
        // Level L has the cube edge 2^(21-L): level 12 is 512, level 13 is 256.
        assertEquals(Clearance.ofEdge(512f), Clearance.ofLevel((byte) 12));
        assertEquals(Clearance.ofEdge(256f), Clearance.ofLevel((byte) 13));
        assertEquals((float) (512.0 / Math.sqrt(3.0)), Clearance.ofEdge(512f));
    }

    /** The bound is strict: a radius equal to the clearance fails, the next float below it passes. */
    @Test
    void theBoundIsStrict() {
        for (float edge : new float[] { 1f, 2f, 64f, 256f, 512f, 1024f, 1048576f }) {
            float clearance = Clearance.ofEdge(edge);
            assertFalse(Clearance.allows(clearance, clearance), "equal fails, edge " + edge);
            assertFalse(Clearance.allows(Math.nextUp(clearance), clearance), "above fails, edge " + edge);
            assertTrue(Clearance.allows(Math.nextDown(clearance), clearance), "just below passes, edge " + edge);
            assertTrue(Clearance.allows(0f, clearance), "a radius of 0 passes trivially, edge " + edge);
        }
    }

    /** A NaN or negative radius is not a radius: it is refused, not passed. */
    @Test
    void aRadiusThatIsNotANumberOrIsNegativeIsRefused() {
        assertFalse(Clearance.allows(Float.NaN, 100f));
        assertFalse(Clearance.allows(-1f, 100f));
    }

    /** The smallest leaf present is read from the grid's registered keys. */
    @Test
    void theSmallestLeafPresentIsTheDeepestRegisteredKey() {
        grid = new TetreeBubbleGrid((byte) 21);
        assertEquals(-1, Clearance.smallestLeafLevel(grid), "an empty grid has no leaf");

        grid.createOneCubeBubbles(512f, 10L);
        assertEquals(12, Clearance.smallestLeafLevel(grid));
        assertEquals(Clearance.ofEdge(512f), Clearance.ofSmallestLeaf(grid));
    }

    /** Both numbers are in the message when the grid's smallest leaf has too little clearance. */
    @Test
    void requireNamesBothNumbers() {
        grid = new TetreeBubbleGrid((byte) 21);
        grid.createOneCubeBubbles(64f, 10L);
        float clearance = Clearance.ofEdge(64f);   // 36.95

        var equal = assertThrows(IllegalArgumentException.class, () -> Clearance.require(grid, clearance));
        assertTrue(equal.getMessage().contains(Float.toString(clearance)), equal.getMessage());

        float over = 45f;
        var refused = assertThrows(IllegalArgumentException.class, () -> Clearance.require(grid, over));
        assertTrue(refused.getMessage().contains("45.0"), refused.getMessage());
        assertTrue(refused.getMessage().contains(Float.toString(clearance)), refused.getMessage());

        assertDoesNotThrow(() -> Clearance.require(grid, Math.nextDown(clearance)));
        assertDoesNotThrow(() -> Clearance.require(grid, 0f));
    }
}
