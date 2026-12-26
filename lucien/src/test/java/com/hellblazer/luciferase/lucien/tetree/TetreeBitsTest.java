/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.tetree;

import java.util.TreeSet;
import java.util.Random;
import java.util.List;
import java.util.ArrayList;
import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.Constants;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for TetreeBits utility class
 *
 * @author hal.hildebrand
 */
class TetreeBitsTest {

    @Test
    void testLowestCommonAncestorLevel_AllAxesDifferent() {
        // Test where all three coordinates differ
        int cellSize = Constants.lengthAtLevel((byte) 5);
        Tet tet1 = new Tet(10 * cellSize, 20 * cellSize, 30 * cellSize, (byte) 5, (byte) 2);
        Tet tet2 = new Tet(11 * cellSize, MortonCurve.MAX_REFINEMENT_LEVEL * cellSize, 31 * cellSize, (byte) 5,
                           (byte) 3);

        byte ncaLevel = TetreeBits.lowestCommonAncestorLevel(tet1, tet2);
        assertTrue(ncaLevel <= 5);

        // All coordinates differ by 1, which affects bit 0
        // So the NCA should be at a level that masks out these differences
    }

    @Test
    void testLowestCommonAncestorLevel_DifferentCoordinates() {
        // Test with coordinates that differ at a specific bit position
        // Binary: 4 = 100, 5 = 101 (differ at bit 0)
        int cellSize3 = Constants.lengthAtLevel((byte) 3);
        Tet tet1 = new Tet(4 * cellSize3, 4 * cellSize3, 4 * cellSize3, (byte) 3, (byte) 0);
        Tet tet2 = new Tet(5 * cellSize3, 4 * cellSize3, 4 * cellSize3, (byte) 3, (byte) 0);

        byte ncaLevel = TetreeBits.lowestCommonAncestorLevel(tet1, tet2);
        assertTrue(ncaLevel <= 3);

        // The NCA should be at a level where the differing bit is masked out
        // Since they differ at bit 0, and max level is 21, the NCA should be at level 21-1=20
        // But limited by min(3,3) = 3, so result should be 3
    }

    @Test
    void testLowestCommonAncestorLevel_LargeDifference() {
        // Test with coordinates that have a large difference
        int cellSize10 = Constants.lengthAtLevel((byte) 10);
        Tet tet1 = new Tet(0, 0, 0, (byte) 10, (byte) 0);
        Tet tet2 = new Tet((Integer.MAX_VALUE >> 11) / cellSize10 * cellSize10, 0, 0, (byte) 10, (byte) 0);

        byte ncaLevel = TetreeBits.lowestCommonAncestorLevel(tet1, tet2);
        assertTrue(ncaLevel < 10, "Large coordinate differences should result in low NCA level");
    }

    @Test
    void testLowestCommonAncestorLevel_RootLevel() {
        // Test with tetrahedra at different levels where NCA is root
        Tet tet1 = new Tet(0, 0, 0, (byte) 1, (byte) 0);
        Tet tet2 = new Tet(Constants.lengthAtLevel((byte) 1), 0, 0, (byte) 1, (byte) 0);

        byte ncaLevel = TetreeBits.lowestCommonAncestorLevel(tet1, tet2);
        assertEquals(0, ncaLevel, "Tetrahedra in different level-1 cells should have root as NCA");
    }

    @Test
    void testLowestCommonAncestorLevel_SameCoordinates() {
        // Two types on one anchor are two tetrahedra. The cube here is on the main diagonal, where each type descends
        // from the root tree of its own type, so they meet only at the level 0 node
        int cellSize5 = Constants.lengthAtLevel((byte) 5);
        Tet tet1 = new Tet(cellSize5, cellSize5, cellSize5, (byte) 5, (byte) 0);
        Tet tet2 = new Tet(cellSize5, cellSize5, cellSize5, (byte) 5, (byte) 2);

        byte ncaLevel = TetreeBits.lowestCommonAncestorLevel(tet1, tet2);
        assertEquals(0, ncaLevel);
        assertEquals(5, TetreeBits.lowestCommonAncestorLevel(tet1, tet1), "a tetrahedron meets itself at its level");
    }

    /** The oracle is the parent chain: the level at which walking up from each comes to the same tetrahedron. */
    @Test
    void testLowestCommonAncestorLevel_AgreesWithTheParentChain() {
        var random = new Random(23);
        var wrong = new ArrayList<String>();
        var levelsMet = new TreeSet<Byte>();
        for (int i = 0; i < 4_000; i++) {
            var level = (byte) (1 + random.nextInt(8));
            var other = (byte) (1 + random.nextInt(8));
            var first = randomTet(random, level);
            // half of the pairs share an anchor, or are a few cells apart, so that they meet below level 0
            var second = i % 2 == 0 ? randomTet(random, other)
                                    : new Tet(first.x(), first.y(), first.z(), level,
                                              (byte) random.nextInt(6));
            var expected = meetingLevel(first, second);
            levelsMet.add(expected);
            var found = TetreeBits.lowestCommonAncestorLevel(first, second);
            if (found != expected) {
                wrong.add(first + " and " + second + ": " + found + " not " + expected);
            }
        }
        assertTrue(levelsMet.size() > 3, () -> "pairs meet at several levels: " + levelsMet);
        assertEquals(List.of(), wrong.subList(0, Math.min(5, wrong.size())), wrong.size() + " wrong");
    }

    /** A tetrahedron near the origin corner, where pairs of them share ancestors at every level. */
    private static Tet randomTet(Random random, byte level) {
        var h = Constants.lengthAtLevel(level);
        var cells = 1 << Math.min(level, 3);
        return new Tet(random.nextInt(cells) * h, random.nextInt(cells) * h, random.nextInt(cells) * h, level,
                       (byte) random.nextInt(6));
    }

    private static byte meetingLevel(Tet first, Tet second) {
        while (first.l() > second.l()) {
            first = first.parent();
        }
        while (second.l() > first.l()) {
            second = second.parent();
        }
        while (first.l() > 0 && !first.equals(second)) {
            first = first.parent();
            second = second.parent();
        }
        return first.l();
    }

    @Test
    void testLowestCommonAncestorLevel_TypeDifference() {
        // Test case where tetrahedra have different types at the cube level
        // This tests the t8code parity fix we just implemented

        // Create two tetrahedra that will have different types at their initial common level
        // Using different types should trigger the while loop that decreases the level
        Tet tet1 = new Tet(0, 0, 0, (byte) 5, (byte) 0);
        Tet tet2 = new Tet(0, 0, 0, (byte) 5, (byte) 3);

        byte ncaLevel = TetreeBits.lowestCommonAncestorLevel(tet1, tet2);

        // At the origin each type descends from the root tree of its own type: they meet only at the level 0 node
        assertEquals(0, ncaLevel);

        // More complex case with actual coordinate differences
        int cellSize = Constants.lengthAtLevel((byte) 8);
        Tet tet3 = new Tet(cellSize * 2, cellSize * 2, cellSize * 2, (byte) 8, (byte) 1);
        Tet tet4 = new Tet(cellSize * 3, cellSize * 2, cellSize * 2, (byte) 8, (byte) 4);

        byte ncaLevel2 = TetreeBits.lowestCommonAncestorLevel(tet3, tet4);
        assertTrue(ncaLevel2 <= 8, "NCA level should be at most the minimum input level");
    }

    @Test
    void testLowestCommonAncestorLevel_VerifyTypeCheck() {
        // This test specifically verifies that the type checking logic works
        // by creating a scenario where types differ at the initial computed level

        // We need to create tetrahedra where computeType returns different values
        // at the initial c_level but same values at a lower level

        // Using coordinates that put them in adjacent cells
        int cellSize4 = Constants.lengthAtLevel((byte) 4);
        Tet tet1 = new Tet(7 * cellSize4, 0, 0, (byte) 4, (byte) 0);
        Tet tet2 = new Tet(8 * cellSize4, 0, 0, (byte) 4, (byte) 1);

        byte ncaLevel = TetreeBits.lowestCommonAncestorLevel(tet1, tet2);

        // Verify that both tetrahedra have the same type at the NCA level
        byte tet1TypeAtNCA = tet1.computeType(ncaLevel);
        byte tet2TypeAtNCA = tet2.computeType(ncaLevel);

        assertEquals(tet1TypeAtNCA, tet2TypeAtNCA,
                     "Tetrahedra should have same type at their lowest common ancestor level");

        // The NCA level should be valid (not negative)
        assertTrue(ncaLevel >= 0, "NCA level should be non-negative");
        assertTrue(ncaLevel <= Math.min(tet1.l(), tet2.l()),
                   "NCA level should not exceed minimum of the two input levels");
    }

    @Test
    void testLowestCommonAncestorLevel_RejectsPyramidRootedFirstArg() {
        // Luciferase-rzn79: a pyramid-rooted Tet (minTetLevel != NO_TET_ANCESTOR) must be rejected
        // with an attributable IllegalArgumentException at the call site, not a deep IllegalStateException
        // from Tet.computeType. Build a pyramid-rooted tet via the 6-arg constructor.
        int cellSize = Constants.lengthAtLevel((byte) 5);
        Tet pure = new Tet(2 * cellSize, 2 * cellSize, 2 * cellSize, (byte) 5, (byte) 0);
        Tet pyramidRooted = new Tet(2 * cellSize, 2 * cellSize, 2 * cellSize, (byte) 5, (byte) 0, (byte) 2);

        var ex = assertThrows(IllegalArgumentException.class,
                              () -> TetreeBits.lowestCommonAncestorLevel(pyramidRooted, pure));
        assertTrue(ex.getMessage().contains("lowestCommonAncestorLevel"),
                   "message must name the operation, got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("Luciferase-q3p"),
                   "message must reference the deferral, got: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("tet1"), "message must name the offending arg");
    }

    @Test
    void testLowestCommonAncestorLevel_RejectsPyramidRootedSecondArg() {
        int cellSize = Constants.lengthAtLevel((byte) 5);
        Tet pure = new Tet(2 * cellSize, 2 * cellSize, 2 * cellSize, (byte) 5, (byte) 0);
        Tet pyramidRooted = new Tet(2 * cellSize, 2 * cellSize, 2 * cellSize, (byte) 5, (byte) 0, (byte) 2);

        var ex = assertThrows(IllegalArgumentException.class,
                              () -> TetreeBits.lowestCommonAncestorLevel(pure, pyramidRooted));
        assertTrue(ex.getMessage().contains("tet2"), "message must name the offending arg");
    }
}
