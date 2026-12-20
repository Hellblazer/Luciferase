/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.pyramid;

import com.hellblazer.luciferase.lucien.HybridElement;
import com.hellblazer.luciferase.lucien.tetree.TetreeConnectivity;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shared fixture of the pyramid neighbor parity suite (RDR-010 pi1.4 Phase C, bead Luciferase-3zs). The
 * suite was one class, {@code PyramidNeighborParityTest}, whose five sweeps took 240 to 420 s of one
 * fork on a CI runner and set the wall time of the whole lucien module; each sweep is now its own class
 * ({@code PyramidNeighbor*ReciprocityTest}, {@code PyramidNeighborGhostSeamTest}) so surefire can run
 * them in separate forks. The classes use this helper by composition and carry no shared state.
 *
 * <p>Follows the Prism/Pyramid convention of a peer-index dedicated suite: PyramidIndex and its detector
 * are NOT registered in the shared {@code SpatialIndex*} parameterized providers. Unlike
 * {@link PyramidNeighborDetectorTest} (which pins specific properties on a single fixture), the sweeps
 * walk the whole level-&le;5 SFC pyramid tree.
 *
 * @author hal.hildebrand
 */
final class PyramidNeighborFixtures {

    private PyramidNeighborFixtures() {
    }

    /** Every SFC pyramid of level 1 to {@code maxLevel} under the two root pyramid types. */
    static List<Pyramid> validPyramids(int maxLevel) {
        var out = new ArrayList<Pyramid>();
        out.addAll(validPyramids(Pyramid.TYPE_6, maxLevel));
        out.addAll(validPyramids(Pyramid.TYPE_7, maxLevel));
        return out;
    }

    /**
     * The SFC pyramids of level 1 to {@code maxLevel} under one root pyramid, {@link Pyramid#TYPE_6} or
     * {@link Pyramid#TYPE_7}. The two roots together are exactly {@link #validPyramids(int)}, in that order.
     */
    static List<Pyramid> validPyramids(byte rootType, int maxLevel) {
        var out = new ArrayList<Pyramid>();
        descend(new Pyramid(0, 0, 0, (byte) 0, rootType), maxLevel, out);
        return out;
    }

    private static void descend(Pyramid p, int maxLevel, List<Pyramid> out) {
        if (p.level() >= 1) {
            out.add(p);
        }
        if (p.level() >= maxLevel) {
            return;
        }
        for (int i = 0; i < TetreeConnectivity.CHILDREN_PER_PYRAMID; i++) {
            HybridElement child = p.child(i);
            if (child instanceof Pyramid pc) {
                descend(pc, maxLevel, out);
            }
        }
    }

    /** First interior SFC pyramid whose quad-base neighbor is also an in-domain SFC element. */
    static Pyramid[] selfAndQuadBaseNeighbor() {
        for (var p : validPyramids(5)) {
            var fn = p.faceNeighbor(4);
            if (fn == null || !(fn.element() instanceof Pyramid pn)) {
                continue;
            }
            if (PyramidKeyCodec.encode(p) != null && PyramidKeyCodec.encode(pn) != null) {
                return new Pyramid[] { p, pn };
            }
        }
        return null;
    }

    /**
     * Sweep the level-&le;5 SFC pyramid tree and assert the chosen neighbor relation is symmetric: every
     * neighbor {@code nk} of {@code pk} lists {@code pk} as one of its neighbors. Catches a tree-level
     * regression (a dropped or spurious neighbor) that single-fixture tests would miss.
     */
    static int reciprocitySweep(Function<PyramidKey, List<PyramidKey>> bucket, String label) {
        return reciprocitySweep(validPyramids(5), bucket, label);
    }

    /**
     * The same sweep over the given pyramids as the source of each pair. The neighbor {@code nk} of a source
     * may lie under either root, so the sources of the two root halves partition the pairs of the whole sweep.
     * Returns the number of pairs checked.
     */
    static int reciprocitySweep(List<Pyramid> sources, Function<PyramidKey, List<PyramidKey>> bucket,
                                String label) {
        int checked = 0;
        for (var p : sources) {
            var pk = PyramidKeyCodec.encode(p);
            if (pk == null) {
                continue;
            }
            for (var nk : bucket.apply(pk)) {
                assertTrue(bucket.apply(nk).contains(pk),
                           label + "-neighbor relation must be reciprocal for " + pk + " -> " + nk);
                checked++;
            }
        }
        assertTrue(checked >= 20, "expected a broad " + label + " sweep, only checked " + checked);
        return checked;
    }
}
