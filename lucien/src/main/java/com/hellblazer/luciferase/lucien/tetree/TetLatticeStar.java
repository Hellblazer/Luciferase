/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;

import javax.vecmath.Point3i;
import java.util.HashSet;
import java.util.Set;

/**
 * The same-level star of a lattice point or edge: every tetrahedron of one refinement level that carries the point
 * (or both endpoints of the edge) as vertices. This is the single implementation behind both
 * {@link TetreeNeighborFinder#findVertexNeighbors} / {@link TetreeNeighborFinder#findEdgeNeighbors} and
 * {@code TetreeNeighborDetector} (Luciferase-bhofo; before it, the two classes computed the star separately and the
 * finder returned about one in sixteen of it).
 *
 * <p>At one level the six Kuhn tets of every lattice cube tile space (types 0-5, all of them in every cube), and
 * that triangulation is conforming, so two same-level tets that share two lattice vertices share the edge between
 * them. The star of a grid point lives in the (at most eight) cubes whose closed extent holds the point, and within
 * each cube any of the six types may carry it: at most 48 candidates, independent of the level. A tet that is not
 * an element of the tree is still enumerated; callers that need only stored nodes filter afterwards.
 *
 * <p>Cost (Luciferase-bhofo, measured): a star is at most 8 cubes x 6 types candidates, tested against a vertex
 * offset table without building a {@link Tet} per candidate. Direct {@code Tetree.addNeighboringNodes} calls on a
 * dense level-16 cluster (1554 calls, uniform level): 35 ms on main (before the fix, incomplete results); 249 ms
 * and 312 ms with the first versions of the fix, which built a Tet per candidate (a reviewer's figures); 47 ms with
 * this version. It enqueues about 9% more nodes than main (189072 to 206822) because the same-level edge fan is
 * complete.
 *
 * <p>The enumeration is exact. It is deliberately not a {@link Tet#faceNeighbor(int)} flood: the Bey-SFC face
 * neighbour is non-conforming (it returns geometrically adjacent tets whose type is not the tiling's type at that
 * cell), so a face flood wanders off the tiling and reports phantom neighbours.
 *
 * <p>Scope: pure-Tetree tets ({@code minTetLevel == NO_TET_ANCESTOR}); the self-exclusion relies on
 * {@link Tet#equals}, which does not include {@code minTetLevel}. Level 0 has no star: the root is the single
 * type-0 tet and has no same-level neighbours.
 *
 * @author Hal Hildebrand
 */
public final class TetLatticeStar {

    /**
     * Vertex offsets of each type in units of the cell edge: {@code UNIT[type][vertex]}, read from a level-21 tet
     * (cell edge 1) at the origin, so the pattern comes from {@link Tet#coordinates()} and not from a second copy
     * of its formula. A tet of type {@code t} anchored at {@code a} with cell edge {@code h} has vertex
     * {@code a + h * UNIT[t][v]}; testing a candidate against that costs no allocation.
     */
    private static final int[][][] UNIT = new int[TetreeConnectivity.TET_TYPES][4][3];

    static {
        for (byte type = 0; type < TetreeConnectivity.TET_TYPES; type++) {
            var coords = new Tet(0, 0, 0, Constants.getMaxRefinementLevel(), type).coordinates();
            for (int v = 0; v < 4; v++) {
                UNIT[type][v] = new int[] { coords[v].x, coords[v].y, coords[v].z };
            }
        }
    }

    private TetLatticeStar() {
    }

    /**
     * The same-level tets, other than {@code tet}, that carry both endpoints of {@code tet}'s edge
     * {@code edgeIndex} ({@link TetreeConnectivity#EDGE_VERTICES} numbering).
     *
     * @param edgeIndex 0-5
     * @return a new mutable set; empty at level 0
     * @throws IllegalArgumentException if {@code edgeIndex} is outside 0-5
     */
    public static Set<Tet> edgeStar(Tet tet, int edgeIndex) {
        if (edgeIndex < 0 || edgeIndex >= TetreeConnectivity.EDGES_PER_TET) {
            throw new IllegalArgumentException("Edge index must be between 0 and 5, got: " + edgeIndex);
        }
        if (tet.l() == 0) {
            return new HashSet<>();
        }
        var coords = tet.coordinates();
        var endpoints = TetreeConnectivity.EDGE_VERTICES[edgeIndex];
        var sharers = carriers(coords[endpoints[0]], coords[endpoints[1]], tet.l());
        sharers.remove(tet);
        return sharers;
    }

    /**
     * All in-domain tets at {@code level} that carry {@code p} as one of their four vertices.
     *
     * @return a new mutable set
     */
    public static Set<Tet> sharersOfPoint(Point3i p, byte level) {
        return carriers(p, null, level);
    }

    /**
     * The same-level tets, other than {@code tet}, that carry {@code tet}'s vertex {@code vertexIndex}
     * ({@link Tet#coordinates()} numbering).
     *
     * @param vertexIndex 0-3
     * @return a new mutable set; empty at level 0
     * @throws IllegalArgumentException if {@code vertexIndex} is outside 0-3
     */
    public static Set<Tet> vertexStar(Tet tet, int vertexIndex) {
        if (vertexIndex < 0 || vertexIndex >= TetreeConnectivity.VERTICES_PER_TET) {
            throw new IllegalArgumentException("Vertex index must be between 0 and 3, got: " + vertexIndex);
        }
        if (tet.l() == 0) {
            return new HashSet<>();
        }
        var sharers = carriers(tet.coordinates()[vertexIndex], null, tet.l());
        sharers.remove(tet);
        return sharers;
    }

    /** In-domain tets at {@code level} that carry {@code p} and, when {@code q} is not null, {@code q}. */
    private static Set<Tet> carriers(Point3i p, Point3i q, byte level) {
        var result = new HashSet<Tet>();
        int h = Constants.lengthAtLevel(level);
        for (int cx : cubeAnchorsHolding(p.x, h)) {
            for (int cy : cubeAnchorsHolding(p.y, h)) {
                for (int cz : cubeAnchorsHolding(p.z, h)) {
                    for (byte type = 0; type < TetreeConnectivity.TET_TYPES; type++) {
                        if (isVertex(cx, cy, cz, h, type, p) && (q == null || isVertex(cx, cy, cz, h, type, q))) {
                            var t = new Tet(cx, cy, cz, level, type);
                            if (isWithinDomain(t)) {
                                result.add(t);
                            }
                        }
                    }
                }
            }
        }
        return result;
    }

    /** True iff {@code p} is a vertex of the type-{@code type} tet anchored at (cx, cy, cz) with cell edge h. */
    private static boolean isVertex(int cx, int cy, int cz, int h, byte type, Point3i p) {
        for (var u : UNIT[type]) {
            if (cx + h * u[0] == p.x && cy + h * u[1] == p.y && cz + h * u[2] == p.z) {
                return true;
            }
        }
        return false;
    }

    /**
     * Anchors (multiples of {@code h}, non-negative) of the lattice cubes along one axis whose closed interval
     * {@code [a, a+h]} holds coordinate {@code c}: one cube strictly inside a cell, two when {@code c} lies on a
     * cell boundary. Cubes anchored outside {@code [0, rootLength)} are left out.
     */
    private static int[] cubeAnchorsHolding(int c, int h) {
        int lower = Math.floorDiv(c, h) * h;
        int rootLen = Constants.lengthAtLevel((byte) 0);
        boolean upperInDomain = lower < rootLen; // the cube at the far wall of the domain does not exist
        if (c == lower && lower >= h) {
            return upperInDomain ? new int[] { lower - h, lower } : new int[] { lower - h };
        }
        return upperInDomain ? new int[] { lower } : new int[0];
    }

    /** Domain-bounds check for a candidate: anchor in [0, rootLength). */
    private static boolean isWithinDomain(Tet tet) {
        var maxCoord = Constants.lengthAtLevel((byte) 0);
        return tet.x() >= 0 && tet.x() < maxCoord && tet.y() >= 0 && tet.y() < maxCoord && tet.z() >= 0
        && tet.z() < maxCoord;
    }
}
