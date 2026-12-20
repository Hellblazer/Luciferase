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
 * Vertex-neighbor reciprocity for the pairs whose source pyramid lies under the TYPE_6 root of the level-<=5
 * SFC pyramid tree. With {@link PyramidNeighborVertexReciprocityType7Test} it makes up the former
 * {@code PyramidNeighborVertexReciprocityTest}, which took about 275 s in one fork on a CI runner;
 * {@link PyramidNeighborRootSplitTest} pins that the two roots together are the whole tree.
 *
 * @author hal.hildebrand
 */
class PyramidNeighborVertexReciprocityType6Test {

    private PyramidIndex<LongEntityID, String> index;
    private PyramidNeighborDetector detector;

    @BeforeEach
    void setUp() {
        index = new PyramidIndex<>(new SequentialLongIDGenerator());
        detector = new PyramidNeighborDetector(index);
    }

    @Test
    void vertexNeighborReciprocityUnderTheType6Root() {
        PyramidNeighborFixtures.reciprocitySweep(PyramidNeighborFixtures.validPyramids(Pyramid.TYPE_6, 5),
                                                 detector::findVertexNeighbors, "vertex (TYPE_6 root)");
    }
}
