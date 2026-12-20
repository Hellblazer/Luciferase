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
 * Cross-shape (pyramid to tet, triangular face) reciprocity across the level-<=5 SFC pyramid tree. Split out of {@code PyramidNeighborParityTest}; see {@link PyramidNeighborFixtures}.
 *
 * @author hal.hildebrand
 */
class PyramidNeighborCrossShapeReciprocityTest {

    private PyramidIndex<LongEntityID, String> index;
    private PyramidNeighborDetector detector;

    @BeforeEach
    void setUp() {
        index = new PyramidIndex<>(new SequentialLongIDGenerator());
        detector = new PyramidNeighborDetector(index);
    }

    @Test
    void crossShapeFaceNeighborReciprocityAcrossTheRefinedTree() {
        // BFS-symmetry guard (pi1.4 critic forward-flag): a pyramid's triangular-face tet neighbor must
        // list the pyramid back, and vice versa — a one-sided union would silently miss ghost entities.
        int checkedPyrToTet = 0;
        int checkedTetToPyr = 0;
        for (var p : PyramidNeighborFixtures.validPyramids(5)) {
            var pk = PyramidKeyCodec.encode(p);
            if (pk == null) {
                continue;
            }
            for (int f = 0; f < 4; f++) {
                var fn = p.faceNeighbor(f);
                if (fn == null || !(fn.element() instanceof com.hellblazer.luciferase.lucien.tetree.Tet t)) {
                    continue;
                }
                var tk = PyramidKeyCodec.encode(t);
                if (tk == null) {
                    continue;
                }
                // pyramid -> tet present, and reciprocally tet -> pyramid present.
                assertTrue(detector.findFaceNeighbors(pk).contains(tk),
                           "pyramid " + p + " must report its triangular-face tet neighbor " + t);
                assertTrue(detector.findFaceNeighbors(tk).contains(pk),
                           "tet " + t + " must report its pyramid back (BFS symmetry) for " + p);
                checkedPyrToTet++;
                checkedTetToPyr++;
            }
        }
        assertTrue(checkedPyrToTet >= 5, "expected a broad cross-shape sweep, only checked " + checkedPyrToTet);
        assertTrue(checkedTetToPyr >= 5, "cross-shape reciprocity must be exercised both directions");
    }
}
