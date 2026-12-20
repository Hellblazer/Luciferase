/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.pyramid;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.neighbor.NeighborDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the {@code GhostCoordinator} seam is effectively wired: a call THROUGH {@code getNeighborDetector()} returns a real neighbor, not the Phase-A fail-loud stub. Split out of {@code PyramidNeighborParityTest}; see {@link PyramidNeighborFixtures}.
 *
 * @author hal.hildebrand
 */
class PyramidNeighborGhostSeamTest {

    private PyramidIndex<LongEntityID, String> index;
    private PyramidNeighborDetector detector;

    @BeforeEach
    void setUp() {
        index = new PyramidIndex<>(new SequentialLongIDGenerator());
        detector = new PyramidNeighborDetector(index);
    }

    @Test
    void ghostCoordinatorSeamWiresTheRealDetector() {
        NeighborDetector<PyramidKey> wired = index.getNeighborDetector();
        assertInstanceOf(PyramidNeighborDetector.class, wired,
                         "the GhostCoordinator seam must hold the real pyramid detector");

        var pair = PyramidNeighborFixtures.selfAndQuadBaseNeighbor();
        assertNotNull(pair);
        var selfKey = PyramidKeyCodec.encode(pair[0]);
        var neighborKey = PyramidKeyCodec.encode(pair[1]);

        // Effective wiring: a call THROUGH the seam returns the real cross-shape neighbor set.
        var faces = wired.findFaceNeighbors(selfKey);
        assertTrue(faces.contains(neighborKey), "seam must yield the real f4 pyramid neighbor");

        // pi1.5 (honesty-trap pin rewrite): the four triangular faces now contribute cross-shape tet
        // neighbors, so GhostType.FACES yields MORE than one neighbor for a pyramid whose triangular
        // faces are in-domain SFC tets. This pins the cross-shape graduation in test output (was: == 1).
        var ghostFaces = wired.findNeighbors(selfKey, GhostType.FACES);
        assertTrue(ghostFaces.size() > 1,
                   "cross-shape: a pyramid's triangular faces now add tet ghost entries (was 1 in pi1.4)");
        // At least one ghost-face neighbor must be a tet (the cross-shape contribution).
        assertTrue(ghostFaces.stream().anyMatch(k -> PyramidIndex.elementFromKey(k) instanceof com.hellblazer.luciferase.lucien.tetree.Tet),
                   "GhostType.FACES must include at least one cross-shape tet neighbor");
    }
}
