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

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.UUID;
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

    /**
     * An independent oracle for the float rounding: with exact decimal arithmetic, the largest radius the check
     * accepts (the float below the rounded clearance) is strictly below the true clearance edge/sqrt(3), and the
     * rounded clearance is within one float step of it, at every level from 1 to 21.
     */
    @Test
    void theRoundedClearanceIsWithinOneStepOfTheExactValueAndTheLargestAcceptedRadiusIsBelowIt() {
        var mc = new MathContext(60);
        var sqrt3 = new BigDecimal(3).sqrt(mc);
        int levels = 0;
        for (byte level = 1; level <= 21; level++) {
            levels++;
            var exact = new BigDecimal(1L << (21 - level)).divide(sqrt3, mc);
            float rounded = Clearance.ofLevel(level);
            float largestAccepted = Math.nextDown(rounded);
            assertTrue(Clearance.allows(largestAccepted, rounded), "level " + level);
            assertTrue(new BigDecimal((double) largestAccepted).compareTo(exact) < 0,
                       "level " + level + ": the largest accepted radius " + largestAccepted + " must be below " + exact);
            var error = new BigDecimal((double) rounded).subtract(exact).abs();
            assertTrue(error.compareTo(new BigDecimal((double) Math.ulp(rounded))) <= 0,
                       "level " + level + ": " + rounded + " is more than one float step from " + exact);
        }
        assertEquals(21, levels);
    }

    /**
     * Mixed levels: after one leaf of a one-cube grid is split, the smallest leaf present is the children's, wherever
     * that leaf sits in the grid's iteration order, and {@code require} refuses a radius the base leaves alone allow.
     */
    @Test
    void theSmallestLeafPresentIsTheDeepestWhateverTheSplitLeafIs() {
        int leavesTried = 0;
        for (int which = 0; which < 6; which++) {
            grid = new TetreeBubbleGrid((byte) 21);
            grid.createOneCubeBubbles(512f, 10L);
            var accountant = new EntityAccountant();
            var executor = new TopologyExecutor(grid, accountant, new TopologyMetrics());
            var keys = new ArrayList<>(grid.getBubblesWithKeys().keySet());
            keys.sort(java.util.Comparator.comparing(Object::toString));
            var key = keys.get(which);
            var leaf = grid.getBubblesWithKeys().get(key);
            var tet = Tet.tetrahedron(key);
            var v = tet.coordinates();
            var centre = new Point3f((v[0].x + v[1].x + v[2].x + v[3].x) / 4f, (v[0].y + v[1].y + v[2].y + v[3].y) / 4f,
                                     (v[0].z + v[1].z + v[2].z + v[3].z) / 4f);
            for (int i = 0; i < 4; i++) {
                var id = new UUID(which, i);
                leaf.putRecord(new EnhancedBubble.EntityRecord(id.toString(), centre, EntityType.PREY, 0L,
                                                               new Vector3f(), EntityType.PREY, 0f));
                accountant.register(leaf.id(), id);
            }
            assertEquals(12, Clearance.smallestLeafLevel(grid));
            float baseOnlyAllows = Clearance.ofEdge(512f) - 1f;   // below the base leaves' 295.6, above the children's 147.8
            assertDoesNotThrow(() -> Clearance.require(grid, baseOnlyAllows));

            var result = executor.execute(new SplitProposal(UUID.randomUUID(), leaf.id(),
                                                            new SplitPlane(new Point3f(1f, 0f, 0f), 0f),
                                                            DigestAlgorithm.DEFAULT.getOrigin(), 1_000L));
            assertTrue(result.success(), result.message());
            assertEquals(5 + 8, grid.getBubbleCount());
            assertEquals(13, Clearance.smallestLeafLevel(grid), "leaf " + which);
            assertEquals(Clearance.ofEdge(256f), Clearance.ofSmallestLeaf(grid));
            var refused = assertThrows(IllegalArgumentException.class, () -> Clearance.require(grid, baseOnlyAllows));
            assertTrue(refused.getMessage().contains(Float.toString(baseOnlyAllows)), refused.getMessage());
            assertTrue(refused.getMessage().contains(Float.toString(Clearance.ofEdge(256f))), refused.getMessage());
            leavesTried++;
            tearDown();
            grid = null;
        }
        assertEquals(6, leavesTried);
    }
}
