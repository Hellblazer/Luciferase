/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.HashSet;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link TetreeBubbleGrid#createOneCubeBubbles}: the six Kuhn leaves of one cube (RDR-024 step 5).
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class TetreeBubbleGridOneCubeTest {

    private static final float[] EDGES  = { 256f, 512f, 1024f };
    private static final byte[]  LEVELS = { 13, 12, 11 };

    @Test
    void oneCubeGivesSixLeavesOneOfEachTypeThatFillTheCube() {
        for (int i = 0; i < EDGES.length; i++) {
            float edge = EDGES[i];
            var grid = new TetreeBubbleGrid((byte) 21);
            byte level = grid.createOneCubeBubbles(edge, 10L);

            assertEquals(LEVELS[i], level, "level of a cube of edge " + edge);
            assertEquals(level, grid.getBaseLevel());
            assertEquals(6, grid.getBubbleCount());

            var types = new HashSet<Byte>();
            long sixVolumes = 0;
            for (var key : grid.getBubblesWithKeys().keySet()) {
                var tet = Tet.tetrahedron(key);
                assertEquals(level, tet.l());
                types.add(tet.type());
                var c = tet.coordinates();
                for (var v : c) {
                    assertTrue(v.x >= 0 && v.x <= edge && v.y >= 0 && v.y <= edge && v.z >= 0 && v.z <= edge,
                               "leaf vertex " + v + " is outside the cube of edge " + edge);
                }
                sixVolumes += sixTimesVolume(tet);
            }
            assertEquals(6, types.size(), "one leaf of each Kuhn type, got " + types);
            long e = (long) edge;
            assertEquals(6 * e * e * e, sixVolumes, "the six leaves' volumes sum to the cube's (both times 6)");
        }
    }

    /** Every point of the cube is routed to one leaf, and that leaf is the only one whose interior holds it. */
    @Test
    void everyInteriorPointHasExactlyOneOwner() {
        for (float edge : EDGES) {
            var grid = new TetreeBubbleGrid((byte) 21);
            grid.createOneCubeBubbles(edge, 10L);
            var random = new Random(20261219L);
            var owners = new HashSet<TetreeKey<?>>();
            for (int n = 0; n < 5000; n++) {
                // Distinct coordinates, so the point is on no face between two leaves.
                float x = random.nextFloat() * edge, y = random.nextFloat() * edge, z = random.nextFloat() * edge;
                if (x == y || y == z || x == z) {
                    continue;
                }
                var owner = grid.resolveLeafKey(grid.getSpatialIndex(), new Point3f(x, y, z));
                assertNotNull(owner, "no leaf owns (" + x + "," + y + "," + z + ") in a cube of edge " + edge);
                int containing = 0;
                for (var key : grid.getBubblesWithKeys().keySet()) {
                    if (Tet.tetrahedron(key).contains12DOP(x, y, z)) {
                        containing++;
                        assertEquals(key, owner, "the router's leaf is the one that contains the point");
                    }
                }
                assertEquals(1, containing, "leaves containing (" + x + "," + y + "," + z + ")");
                owners.add(owner);
            }
            assertEquals(6, owners.size(), "uniform points reach all six leaves");
        }
    }

    /** The six leaves share the cube's main diagonal, so each touches the other five. */
    @Test
    void eachLeafIsAdjacentToTheOtherFive() {
        var grid = new TetreeBubbleGrid((byte) 21);
        grid.createOneCubeBubbles(512f, 10L);
        var all = grid.getBubblesWithKeys().keySet();
        for (var key : all) {
            var expected = new HashSet<TetreeKey<?>>(all);
            expected.remove(key);
            assertEquals(expected, grid.resolveAdjacentLeafKeys(key), "leaves adjacent to " + key);
        }
    }

    @Test
    void anEdgeThatIsNotALevelsCubeEdgeIsRefused() {
        for (float refused : new float[] { 100f, 300f, 0f, -512f, 2097152f, Float.NaN }) {
            var grid = new TetreeBubbleGrid((byte) 21);
            var e = assertThrows(IllegalArgumentException.class, () -> grid.createOneCubeBubbles(refused, 10L),
                                 "an edge of " + refused + " must be refused");
            assertTrue(e.getMessage().contains(Float.toString(refused)), e.getMessage());
            assertEquals(0, grid.getBubbleCount(), "a refused call registers nothing");
        }
        assertThrows(IllegalArgumentException.class, () -> new TetreeBubbleGrid((byte) 21).createOneCubeBubbles(512f, 0L));
    }

    /** The other creation path is unchanged: the same world there is 48 leaves, 42 of them outside it. */
    @Test
    void theWorldBoundsPathStillGivesFortyEightLeaves() {
        var grid = new TetreeBubbleGrid((byte) 21);
        assertEquals(12, grid.createBubbles(1, new WorldBounds(0f, 512f), 10L));
        assertEquals(48, grid.getBubbleCount());

        grid.createOneCubeBubbles(512f, 10L);
        assertEquals(6, grid.getBubbleCount(), "a second creation replaces the first");
    }

    /** Six times the volume: the absolute determinant of the three edge vectors from vertex 0, exact in long. */
    private static long sixTimesVolume(Tet tet) {
        var c = tet.coordinates();
        long ax = c[1].x - c[0].x, ay = c[1].y - c[0].y, az = c[1].z - c[0].z;
        long bx = c[2].x - c[0].x, by = c[2].y - c[0].y, bz = c[2].z - c[0].z;
        long dx = c[3].x - c[0].x, dy = c[3].y - c[0].y, dz = c[3].z - c[0].z;
        long det = ax * (by * dz - bz * dy) - ay * (bx * dz - bz * dx) + az * (bx * dy - by * dx);
        return Math.abs(det);
    }
}
