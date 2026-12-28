/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;

import javax.vecmath.Point3d;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The cube of the Tetree, divided into the tetrahedra of one level, each of them one bubble. The bubbles are dealt out
 * to the nodes in runs along the space-filling curve, so that each node hosts one region and entities cross between
 * nodes by moving.
 *
 * @author hal.hildebrand
 */
final class OwnershipSpace {

    /** Positions are in 0 to this, exclusive. */
    static final double EDGE = Constants.lengthAtLevel((byte) 0);

    private static final int TYPES = 6;

    private final byte                 level;
    private final List<PlacementEntry> placement = new ArrayList<>();

    /** The coarsest level that has at least two bubbles for each node. */
    OwnershipSpace(List<Digest> nodes) {
        byte fine = 1;
        while (TYPES * (1L << 3 * fine) < 2L * nodes.size()) {
            fine++;
        }
        level = fine;
        var cells = new ArrayList<TetreeKey<?>>();
        var length = Constants.lengthAtLevel(level);
        for (int x = 0; x < EDGE; x += length) {
            for (int y = 0; y < EDGE; y += length) {
                for (int z = 0; z < EDGE; z += length) {
                    for (byte type = 0; type < TYPES; type++) {
                        cells.add(new Tet(x, y, z, level, type).tmIndex());
                    }
                }
            }
        }
        cells.sort(OwnershipSpace::alongTheCurve);
        if (cells.stream().distinct().count() != cells.size()) {
            throw new IllegalStateException("two cells of level " + level + " share a key");
        }
        for (int i = 0; i < cells.size(); i++) {
            var node = nodes.get((int) ((long) i * nodes.size() / cells.size()));
            placement.add(new PlacementEntry(new UUID(level, i + 1), cells.get(i), node));
        }
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static int alongTheCurve(TetreeKey<?> a, TetreeKey<?> b) {
        return ((Comparable) a).compareTo(b);
    }

    List<PlacementEntry> placement() {
        return List.copyOf(placement);
    }

    /** The edge of the cube that holds a bubble's cell. */
    double cellEdge() {
        return Constants.lengthAtLevel(level);
    }

    TetreeKey<?> cellAt(Point3d position) {
        return Tet.locatePointS0Tree((float) position.x, (float) position.y, (float) position.z, level).tmIndex();
    }
}
