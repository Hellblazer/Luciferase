/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.pyramid;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins that the vertex sweep, split by root pyramid type into
 * {@link PyramidNeighborVertexReciprocityType6Test} and {@link PyramidNeighborVertexReciprocityType7Test},
 * still sweeps every source pyramid the unsplit sweep did. A pair is determined by its source pyramid, so
 * two source lists that concatenate to the whole list give pair counts that sum to the whole sweep's.
 * This check is cheap: it runs no detector.
 *
 * @author hal.hildebrand
 */
class PyramidNeighborRootSplitTest {

    @Test
    void theTwoRootHalvesAreExactlyTheWholeSweep() {
        var type6 = PyramidNeighborFixtures.validPyramids(Pyramid.TYPE_6, 5);
        var type7 = PyramidNeighborFixtures.validPyramids(Pyramid.TYPE_7, 5);
        var whole = PyramidNeighborFixtures.validPyramids(5);

        assertFalse(type6.isEmpty(), "the TYPE_6 half must not be empty");
        assertFalse(type7.isEmpty(), "the TYPE_7 half must not be empty");
        assertTrue(type6.size() >= 20 && type7.size() >= 20, "each half must be a broad sweep");
        assertEquals(whole.size(), type6.size() + type7.size(), "the halves must add up to the whole");

        var joined = new ArrayList<Pyramid>(type6);
        joined.addAll(type7);
        assertEquals(whole, joined, "the halves, in order, must be the whole tree: no source pyramid lost or doubled");
    }
}
