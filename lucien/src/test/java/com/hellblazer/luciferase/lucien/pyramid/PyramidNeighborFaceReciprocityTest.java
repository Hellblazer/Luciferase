/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.pyramid;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Face-neighbor (quad-base) reciprocity across the level-<=5 SFC pyramid tree. Split out of {@code PyramidNeighborParityTest}; see {@link PyramidNeighborFixtures}.
 *
 * @author hal.hildebrand
 */
class PyramidNeighborFaceReciprocityTest {

    private PyramidIndex<LongEntityID, String> index;
    private PyramidNeighborDetector detector;

    @BeforeEach
    void setUp() {
        index = new PyramidIndex<>(new SequentialLongIDGenerator());
        detector = new PyramidNeighborDetector(index);
    }

    @Test
    void faceNeighborReciprocityAcrossTheRefinedTree() {
        int checked = 0;
        int crossParent = 0;
        for (var p : PyramidNeighborFixtures.validPyramids(5)) {
            var fn = p.faceNeighbor(4);
            if (fn == null || !(fn.element() instanceof Pyramid pn)) {
                continue;
            }
            var pk = PyramidKeyCodec.encode(p);
            var nk = PyramidKeyCodec.encode(pn);
            if (pk == null || nk == null) {
                continue;
            }
            assertTrue(detector.findFaceNeighbors(pk).contains(nk),
                       "detector must find the quad-base neighbor of " + p);
            assertTrue(detector.findFaceNeighbors(nk).contains(pk),
                       "face-neighbor relation must be reciprocal for " + p + " <-> " + pn);
            checked++;
            if (pk.parent() != null && nk.parent() != null && !pk.parent().equals(nk.parent())) {
                crossParent++;
            }
        }
        assertTrue(checked >= 20, "expected a broad multi-level sweep, only checked " + checked);
        assertTrue(crossParent >= 1, "sweep must include cross-parent f4 pairs (the graduation target)");
    }
}
