/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * RDR-014 Phase 1 independent geometric oracle for cross-level edge/vertex neighbors, implementing the
 * user-confirmed CONTRACT (A) ADJACENCY (see RDR-014 "Implementation-time decision"). The oracle derives
 * expected neighbor sets purely from {@link Tet#coordinates()} geometry (integer vertices → exact
 * collinearity / coincidence tests) — it does NOT re-derive from the connectivity tables the implementation
 * uses ({@code CHILDREN_AT_FACE} / {@code CHILD_VERTEX_PARENT_VERTEX}), so the fixtures cannot be satisfied
 * by a table-tautological or self-children-only implementation.
 *
 * @author hal.hildebrand
 */
final class CrossLevelNeighborOracle {

    private CrossLevelNeighborOracle() {
    }

    /** Collect a refined tet tree (levels 1..maxDepth) by descending the root via Bey children. */
    static List<Tet> refinedTets(int maxDepth) {
        var out = new ArrayList<Tet>();
        descend(new Tet(0, 0, 0, (byte) 0, (byte) 0), maxDepth, out);
        return out;
    }

    private static void descend(Tet t, int maxDepth, List<Tet> out) {
        if (t.l() >= 1) {
            out.add(t);
        }
        if (t.l() >= maxDepth) {
            return;
        }
        for (int c = 0; c < TetreeConnectivity.CHILDREN_PER_TET; c++) {
            try {
                descend(t.child(c), maxDepth, out);
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                // invalid / out-of-domain / max-level child — skip (do not mask programming errors)
            }
        }
    }

    /** Full edge-neighbor set of {@code t}, aggregated over all 6 edges. */
    static Set<TetreeKey<?>> fullEdgeNeighbors(TetreeNeighborFinder finder, Tet t) {
        var all = new HashSet<TetreeKey<?>>();
        var key = t.tmIndex();
        for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
            all.addAll(finder.findEdgeNeighbors(key, e));
        }
        return all;
    }

    /** Full vertex-neighbor set of {@code t}, aggregated over all 4 vertices. */
    static Set<TetreeKey<?>> fullVertexNeighbors(TetreeNeighborFinder finder, Tet t) {
        var all = new HashSet<TetreeKey<?>>();
        var key = t.tmIndex();
        for (int v = 0; v < TetreeConnectivity.VERTICES_PER_TET; v++) {
            all.addAll(finder.findVertexNeighbors(key, v));
        }
        return all;
    }

    /**
     * Contract-(A) finer (level+1) VERTEX star: every level-(L+1) tet that carries the shared vertex,
     * EXCLUDING {@code t}'s own children (a parent is not an adjacency neighbor of its child). Enumerated
     * by a geometric box sweep around the vertex and filtered by exact vertex coincidence — independent of
     * any connectivity table.
     */
    static Set<TetreeKey<?>> finerVertexStarPlus1(Tet t, int vertex) {
        var p = t.coordinates()[vertex];
        byte lf = (byte) (t.l() + 1);
        int h = Constants.lengthAtLevel(lf);
        var star = new HashSet<TetreeKey<?>>();
        // A level-(L+1) tet with anchor a has vertices within [a, a+h], so to carry point p its anchor
        // must lie in [p-h, p] per axis. Sweep that box, all 6 types.
        for (int ax = anchorFloor(p.x - h, h); ax <= p.x; ax += h) {
            for (int ay = anchorFloor(p.y - h, h); ay <= p.y; ay += h) {
                for (int az = anchorFloor(p.z - h, h); az <= p.z; az += h) {
                    if (ax < 0 || ay < 0 || az < 0) {
                        continue;
                    }
                    for (byte type = 0; type < TetreeConnectivity.TET_TYPES; type++) {
                        Tet cand;
                        try {
                            cand = new Tet(ax, ay, az, lf, type);
                            if (!cand.isValid()) {
                                continue;
                            }
                        } catch (RuntimeException e) {
                            continue;
                        }
                        if (!hasVertex(cand, p)) {
                            continue;
                        }
                        if (cand.parent().equals(t)) {
                            continue; // exclude t's own nested children (contract A)
                        }
                        star.add(cand.tmIndex());
                    }
                }
            }
        }
        return star;
    }

    /**
     * The endpoints of edge {@code edge} of {@code t}, derived here and NOT read from
     * {@link TetreeConnectivity#EDGE_VERTICES}: the six vertex pairs {@code (i, j), i < j} of
     * {@link Tet#coordinates()} in lexicographic order, which is the documented numbering (e0=(0,1) e1=(0,2)
     * e2=(0,3) e3=(1,2) e4=(1,3) e5=(2,3)). {@code TetreeFinderLatticeStarTest} pins the production table to it.
     */
    static Point3i[] edgeEndpoints(Tet t, int edge) {
        int n = 0;
        var v = t.coordinates();
        for (int i = 0; i < 4; i++) {
            for (int j = i + 1; j < 4; j++) {
                if (n++ == edge) {
                    return new Point3i[] { v[i], v[j] };
                }
            }
        }
        throw new IllegalArgumentException("edge " + edge);
    }

    /**
     * Contract-(A) finer (level+1) EDGE ring: every level-(L+1) tet with at least two vertices on the edge
     * segment, other than {@code t}'s own children (a parent is not an adjacency neighbor of its child). Brute
     * force over an anchor box around the segment, all six types; no connectivity table and no neighbour finder.
     */
    static Set<TetreeKey<?>> finerEdgeOracle(Tet t, int edge) {
        var e = edgeEndpoints(t, edge);
        var pa = e[0];
        var pb = e[1];
        return sweep((byte) (t.l() + 1), min(pa, pb), max(pa, pb),
                     c -> sharesEdgeSegment(c, pa, pb) && !c.parent().equals(t));
    }

    /**
     * Contract-(A) coarser (level-1) EDGE ring: every level-(L-1) tet, other than {@code t}'s parent, with an
     * edge that contains the whole queried edge. The exact inverse of {@link #finerEdgeOracle}. Brute force.
     */
    static Set<TetreeKey<?>> coarserEdgeOracle(Tet t, int edge) {
        var e = edgeEndpoints(t, edge);
        var pa = e[0];
        var pb = e[1];
        var parent = t.parent();
        return sweep((byte) (t.l() - 1), min(pa, pb), max(pa, pb), c -> onEdgeOf(c, pa, pb) && !c.equals(parent));
    }

    /** All in-domain level-{@code level} tets, all six types, anchored in the box {@code lo}..{@code hi} padded by one cube. */
    static Set<TetreeKey<?>> sweep(byte level, Point3i lo, Point3i hi, java.util.function.Predicate<Tet> keep) {
        int h = Constants.lengthAtLevel(level);
        int rootLen = Constants.lengthAtLevel((byte) 0);
        var out = new HashSet<TetreeKey<?>>();
        for (long ax = Math.floorDiv(lo.x - h, h) * (long) h; ax <= hi.x; ax += h) {
            for (long ay = Math.floorDiv(lo.y - h, h) * (long) h; ay <= hi.y; ay += h) {
                for (long az = Math.floorDiv(lo.z - h, h) * (long) h; az <= hi.z; az += h) {
                    if (ax < 0 || ay < 0 || az < 0 || ax >= rootLen || ay >= rootLen || az >= rootLen) {
                        continue;
                    }
                    for (byte type = 0; type < TetreeConnectivity.TET_TYPES; type++) {
                        var c = new Tet((int) ax, (int) ay, (int) az, level, type);
                        if (keep.test(c)) {
                            out.add(c.tmIndex());
                        }
                    }
                }
            }
        }
        return out;
    }

    /** True iff some edge of {@code m} contains both {@code pa} and {@code pb}. */
    static boolean onEdgeOf(Tet m, Point3i pa, Point3i pb) {
        for (int i = 0; i < 4; i++) {
            for (int j = i + 1; j < 4; j++) {
                var ma = m.coordinates()[i];
                var mb = m.coordinates()[j];
                if (onSegment(pa, ma, mb) && onSegment(pb, ma, mb)) {
                    return true;
                }
            }
        }
        return false;
    }

    static Point3i min(Point3i a, Point3i b) {
        return new Point3i(Math.min(a.x, b.x), Math.min(a.y, b.y), Math.min(a.z, b.z));
    }

    static Point3i max(Point3i a, Point3i b) {
        return new Point3i(Math.max(a.x, b.x), Math.max(a.y, b.y), Math.max(a.z, b.z));
    }

    /** The level-(L-1) members of {@code result} (the coarser slice of a merged neighbor set). */
    static Set<TetreeKey<?>> coarserSlice(Set<TetreeKey<?>> result, byte level) {
        var out = new HashSet<TetreeKey<?>>();
        for (var k : result) {
            if (Tet.tetrahedron(k).l() == level - 1) {
                out.add(k);
            }
        }
        return out;
    }

    /** The level-(L+1) members of {@code result} (the finer slice of a merged neighbor set). */
    static Set<TetreeKey<?>> finerSlice(Set<TetreeKey<?>> result, byte level) {
        var out = new HashSet<TetreeKey<?>>();
        for (var k : result) {
            if (Tet.tetrahedron(k).l() == level + 1) {
                out.add(k);
            }
        }
        return out;
    }

    /** True iff at least 2 vertices of {@code cand} lie on the segment [pa, pb] (i.e. cand has an edge on it). */
    static boolean sharesEdgeSegment(Tet cand, Point3i pa, Point3i pb) {
        int onSeg = 0;
        for (var v : cand.coordinates()) {
            if (onSegment(v, pa, pb)) {
                onSeg++;
            }
        }
        return onSeg >= 2;
    }

    static boolean hasVertex(Tet cand, Point3i p) {
        for (var v : cand.coordinates()) {
            if (v.equals(p)) {
                return true;
            }
        }
        return false;
    }

    /** Exact integer test: v is collinear with [pa,pb] and lies within the inclusive segment. */
    private static boolean onSegment(Point3i v, Point3i pa, Point3i pb) {
        long dx = pb.x - pa.x, dy = pb.y - pa.y, dz = pb.z - pa.z;
        long wx = v.x - pa.x, wy = v.y - pa.y, wz = v.z - pa.z;
        // collinear: (d × w) == 0
        long cx = dy * wz - dz * wy;
        long cy = dz * wx - dx * wz;
        long cz = dx * wy - dy * wx;
        if (cx != 0 || cy != 0 || cz != 0) {
            return false;
        }
        long dot = wx * dx + wy * dy + wz * dz;
        long len2 = dx * dx + dy * dy + dz * dz;
        return dot >= 0 && dot <= len2;
    }

    private static int anchorFloor(int v, int h) {
        int a = (v / h) * h;
        return a > v ? a - h : a; // floor toward -inf (v can be slightly negative)
    }
}
