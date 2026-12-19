/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3i;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Luciferase-nasdz: {@link TetTouch#touches} against two independent definitions. For same-level lattice tets
 * the Kuhn tiling is conforming, so two distinct tets touch iff they share a lattice vertex. For tets of
 * different levels, a fine tet nested in the coarse lattice touches a coarse tet iff a vertex of one lies in
 * the closed other (checked with signed volumes).
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class TetTouchTest {

    @Test
    void sameLevel_touchesIffTheyShareALatticeVertex() {
        byte level = 12;
        int h = Constants.lengthAtLevel(level);
        var window = new ArrayList<Tet>();
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                for (int k = 0; k < 3; k++) {
                    for (byte t = 0; t < 6; t++) {
                        window.add(new Tet((7 + i) * h, (7 + j) * h, (7 + k) * h, level, t));
                    }
                }
            }
        }
        int touching = 0, disjoint = 0;
        for (var a : window) {
            for (var b : window) {
                boolean expected = a.equals(b) || sharesVertex(a, b);
                assertEquals(expected, TetTouch.touches(a, b), a + " vs " + b);
                if (expected) {
                    touching++;
                } else {
                    disjoint++;
                }
            }
        }
        assertTrue(touching > 1000 && disjoint > 1000, "both outcomes must be exercised: " + touching + "/" + disjoint);
    }

    @Test
    void acrossLevels_touchesIffAVertexOfOneLiesInTheOther() {
        // A coarse tet, every same-level tet around it, and the Bey children of each of those.
        byte level = 12;
        int h = Constants.lengthAtLevel(level);
        var coarse = new Tet(20 * h, 20 * h, 20 * h, level, (byte) 3);
        var others = new ArrayList<Tet>();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    for (byte t = 0; t < 6; t++) {
                        var n = new Tet((20 + dx) * h, (20 + dy) * h, (20 + dz) * h, level, t);
                        if (!n.equals(coarse)) {
                            others.add(n);
                            others.addAll(List.of(n.geometricSubdivide()));
                        }
                    }
                }
            }
        }
        int touching = 0, disjoint = 0;
        for (var fine : others) {
            boolean expected = vertexInClosed(coarse, fine) || vertexInClosed(fine, coarse);
            assertEquals(expected, TetTouch.touches(coarse, fine), coarse + " vs " + fine);
            assertEquals(TetTouch.touches(coarse, fine), TetTouch.touches(fine, coarse), "symmetry");
            if (expected) {
                touching++;
            } else {
                disjoint++;
            }
        }
        assertTrue(touching > 100 && disjoint > 100, "both outcomes must be exercised: " + touching + "/" + disjoint);
    }

    @Test
    void aFineChildFarFromAnAdjacentCoarseTetDoesNotTouchIt() {
        // A face neighbour of `own`: only the children that reach the shared face touch own.
        byte level = 12;
        int h = Constants.lengthAtLevel(level);
        var own = new Tet(20 * h, 20 * h, 20 * h, level, (byte) 0);
        var faceNeighbour = own.faceNeighbor(0).tet();
        int touching = 0;
        for (var child : faceNeighbour.geometricSubdivide()) {
            if (TetTouch.touches(own, child)) {
                touching++;
            }
        }
        assertTrue(touching > 0, "some children of a face neighbour lie on the shared face");
        assertFalse(touching == 8, "not all eight children of a face neighbour can touch: the far ones do not");
    }

    private static boolean sharesVertex(Tet a, Tet b) {
        for (var p : a.coordinates()) {
            for (var q : b.coordinates()) {
                if (p.x == q.x && p.y == q.y && p.z == q.z) {
                    return true;
                }
            }
        }
        return false;
    }

    /** True iff some vertex of {@code v} lies in the closed tetrahedron {@code t}. */
    private static boolean vertexInClosed(Tet t, Tet v) {
        var tc = t.coordinates();
        for (var p : v.coordinates()) {
            if (inClosedTet(tc, p)) {
                return true;
            }
        }
        return false;
    }

    private static boolean inClosedTet(Point3i[] t, Point3i p) {
        for (int skip = 0; skip < 4; skip++) {
            var face = new ArrayList<Point3i>();
            for (int i = 0; i < 4; i++) {
                if (i != skip) {
                    face.add(t[i]);
                }
            }
            long inside = orient(face.get(0), face.get(1), face.get(2), t[skip]);
            long here = orient(face.get(0), face.get(1), face.get(2), p);
            if (here != 0 && Long.signum(here) != Long.signum(inside)) {
                return false;
            }
        }
        return true;
    }

    private static long orient(Point3i a, Point3i b, Point3i c, Point3i d) {
        long bx = b.x - a.x, by = b.y - a.y, bz = b.z - a.z;
        long cx = c.x - a.x, cy = c.y - a.y, cz = c.z - a.z;
        long dx = d.x - a.x, dy = d.y - a.y, dz = d.z - a.z;
        return Math.addExact(Math.addExact(Math.multiplyExact(dx, Math.subtractExact(Math.multiplyExact(by, cz), Math.multiplyExact(bz, cy))),
                                           Math.multiplyExact(dy, Math.subtractExact(Math.multiplyExact(bz, cx), Math.multiplyExact(bx, cz)))),
                             Math.multiplyExact(dz, Math.subtractExact(Math.multiplyExact(bx, cy), Math.multiplyExact(by, cx))));
    }
}
