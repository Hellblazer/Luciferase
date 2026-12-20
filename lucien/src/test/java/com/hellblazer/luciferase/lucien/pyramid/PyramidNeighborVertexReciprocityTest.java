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

/**
 * Vertex-neighbor reciprocity across the level-<=5 SFC pyramid tree. Split out of {@code PyramidNeighborParityTest}; see {@link PyramidNeighborFixtures}.
 *
 * @author hal.hildebrand
 */
class PyramidNeighborVertexReciprocityTest {

    private PyramidIndex<LongEntityID, String> index;
    private PyramidNeighborDetector detector;

    @BeforeEach
    void setUp() {
        index = new PyramidIndex<>(new SequentialLongIDGenerator());
        detector = new PyramidNeighborDetector(index);
    }

    @Test
    void vertexNeighborReciprocityAcrossTheRefinedTree() {
        PyramidNeighborFixtures.reciprocitySweep(detector::findVertexNeighbors, "vertex");
    }
}
