/*
 * Copyright (c) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.neighbor;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3i;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Luciferase-nasdz: {@link TetreeNeighborDetector#findVertexNeighbors} must return EVERY same-level
 * tetrahedron whose closed extent touches the query (shares at least a vertex), not the one in six that
 * the single type-0 root descent reached. The oracle is brute force and independent of the detector: every
 * same-level tet in the cubes around the query is built directly from {@code new Tet(x, y, z, level, type)}
 * for all six types, and two tets are adjacent when their closed extents intersect, decided exactly by a
 * separating-axis test in integer arithmetic.
 *
 * @author Hal Hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class TetreeNeighborDetectorCompletenessTest {

    private static final long SEED = 20261219L;

    /** Tets sharing at least a vertex with an interior same-level tet (RDR-024 spike R1: about 70). */
    private static final int EXPECTED_INTERIOR = 70;

    private final TetreeNeighborDetector detector = new TetreeNeighborDetector(
    new Tetree<LongEntityID, String>(new SequentialLongIDGenerator()));

    /** Cases: level, anchor cube indices (in units of the level's edge). */
    private static List<Tet> queryTets() {
        var tets = new ArrayList<Tet>();
        var rnd = new Random(SEED);
        for (byte level : new byte[] { 2, 6, 12, 15, 19 }) {
            int h = Constants.lengthAtLevel(level);
            int cubes = 1 << level; // cubes per axis at this level
            var anchors = new ArrayList<int[]>();
            anchors.add(new int[] { 0, 0, 0 });                                  // domain corner
            anchors.add(new int[] { 0, Math.min(2, cubes - 1), Math.min(3, cubes - 1) }); // on the x=0 wall
            anchors.add(new int[] { cubes / 2, cubes / 2, cubes / 2 });          // interior
            for (int i = 0; i < 3; i++) {
                anchors.add(new int[] { rnd.nextInt(cubes), rnd.nextInt(cubes), rnd.nextInt(cubes) });
            }
            for (var a : anchors) {
                for (byte type = 0; type < 6; type++) {
                    if (level == 0) {
                        continue;
                    }
                    tets.add(new Tet(a[0] * h, a[1] * h, a[2] * h, level, type));
                }
            }
        }
        return tets;
    }

    /** All in-domain tets of the query's level in the cubes within two cube steps, all six types. */
    private static List<Tet> candidates(Tet q) {
        var out = new ArrayList<Tet>();
        int h = Constants.lengthAtLevel(q.l);
        int rootLen = Constants.lengthAtLevel((byte) 0);
        for (int dx = -2; dx <= 2; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    long x = (long) q.x() + (long) dx * h, y = (long) q.y() + (long) dy * h,
                    z = (long) q.z() + (long) dz * h;
                    if (x < 0 || y < 0 || z < 0 || x >= rootLen || y >= rootLen || z >= rootLen) {
                        continue;
                    }
                    for (byte t = 0; t < 6; t++) {
                        out.add(new Tet((int) x, (int) y, (int) z, q.l, t));
                    }
                }
            }
        }
        return out;
    }

    private static Set<TetreeKey<?>> bruteForce(Tet q) {
        var expected = new HashSet<TetreeKey<?>>();
        for (var c : candidates(q)) {
            if (!c.equals(q) && touches(q.coordinates(), c.coordinates())) {
                expected.add(c.tmIndex());
            }
        }
        return expected;
    }

    @Test
    void oracleSelfCheck_knownSharesAndKnownDisjoint() {
        // Same-level type-0 tet at the origin cube, edge 64.
        var a = new Tet(0, 0, 0, (byte) 15, (byte) 0);
        var sameCubeOtherType = new Tet(0, 0, 0, (byte) 15, (byte) 3);
        var far = new Tet(64 * 5, 0, 0, (byte) 15, (byte) 0);
        assertTrue(touches(a.coordinates(), sameCubeOtherType.coordinates()), "tets of one cube share v0 and v7");
        assertTrue(!touches(a.coordinates(), far.coordinates()), "tets five cubes apart are disjoint");
        // Touching is not strict separation: a vertex shared only at one lattice point.
        var vertexOnly = new Tet(64, 64, 64, (byte) 15, (byte) 0);
        assertTrue(touches(a.coordinates(), vertexOnly.coordinates()), "one common vertex is adjacency");
    }

    @Test
    void findVertexNeighbors_equalsBruteForceTouchingSet_everyTypeAndLevel() {
        int checked = 0, missing = 0, extra = 0, expectedTotal = 0;
        var failures = new ArrayList<String>();
        for (var q : queryTets()) {
            var expected = bruteForce(q);
            var actual = new HashSet<TetreeKey<?>>(detector.findVertexNeighbors(q.tmIndex()));
            var miss = new HashSet<>(expected);
            miss.removeAll(actual);
            var extr = new HashSet<>(actual);
            extr.removeAll(expected);
            checked++;
            expectedTotal += expected.size();
            missing += miss.size();
            extra += extr.size();
            if (!miss.isEmpty() || !extr.isEmpty()) {
                failures.add("L" + q.l + " type " + q.type + " at (" + q.x() + "," + q.y() + "," + q.z() + "): expected "
                             + expected.size() + " missing " + miss.size() + " extra " + extr.size());
            }
        }
        assertTrue(checked > 100, "oracle must examine a meaningful number of query tets, got " + checked);
        assertTrue(expectedTotal > 1000, "oracle must find touching tets to compare against, got " + expectedTotal);
        assertEquals(0, failures.size(),
                     checked + " query tets, " + expectedTotal + " expected neighbours, " + missing + " missing, "
                     + extra + " extra; first failures: " + failures.subList(0, Math.min(5, failures.size())));
    }

    @Test
    void findVertexNeighbors_isSymmetric() {
        // Every tet in a window, all six types per cube: a in N(b) iff b in N(a).
        byte level = 12;
        int h = Constants.lengthAtLevel(level);
        int base = 5 * h;
        var window = new ArrayList<Tet>();
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                for (int k = 0; k < 4; k++) {
                    for (byte t = 0; t < 6; t++) {
                        window.add(new Tet(base + i * h, base + j * h, base + k * h, level, t));
                    }
                }
            }
        }
        var keys = new HashSet<TetreeKey<?>>();
        window.forEach(t -> keys.add(t.tmIndex()));
        int asymmetric = 0, pairs = 0;
        for (var t : window) {
            var key = t.tmIndex();
            for (var n : detector.findVertexNeighbors(key)) {
                if (!keys.contains(n)) {
                    continue; // outside the window: reverse not examined
                }
                pairs++;
                if (!detector.findVertexNeighbors(n).contains(key)) {
                    asymmetric++;
                }
            }
        }
        assertTrue(pairs > 1000, "must examine many ordered pairs, got " + pairs);
        assertEquals(0, asymmetric, asymmetric + " of " + pairs + " ordered pairs are not reciprocated");
    }

    /**
     * Interior tet at one level: pins the absolute size, so a regression to the type-0-only descent (about a
     * sixth of the set) cannot hide behind the oracle being wrong in the same way.
     */
    @Test
    void interiorTet_hasTheFullVertexAdjacentSet() {
        byte level = 15;
        int h = Constants.lengthAtLevel(level);
        var q = new Tet(40 * h, 40 * h, 40 * h, level, (byte) 0);
        var actual = detector.findVertexNeighbors(q.tmIndex());
        assertEquals(EXPECTED_INTERIOR, bruteForce(q).size(), "oracle count for an interior tet");
        assertEquals(EXPECTED_INTERIOR, actual.size(), "an interior same-level tet touches this many others");
    }

    // ------------------------------------------------------------------------------------------------
    // Oracle: closed tetrahedra intersect iff no separating axis strictly separates them.
    // ------------------------------------------------------------------------------------------------

    static boolean touches(Point3i[] a, Point3i[] b) {
        long ox = a[0].x, oy = a[0].y, oz = a[0].z;
        long[][] pa = rel(a, ox, oy, oz), pb = rel(b, ox, oy, oz);
        var axes = new ArrayList<long[]>();
        addFaceNormals(pa, axes);
        addFaceNormals(pb, axes);
        for (int i = 0; i < 4; i++) {
            for (int j = i + 1; j < 4; j++) {
                var ea = sub(pa[j], pa[i]);
                for (int k = 0; k < 4; k++) {
                    for (int l = k + 1; l < 4; l++) {
                        axes.add(cross(ea, sub(pb[l], pb[k])));
                    }
                }
            }
        }
        for (var axis : axes) {
            if (axis[0] == 0 && axis[1] == 0 && axis[2] == 0) {
                continue; // parallel edges give no axis
            }
            long minA = Long.MAX_VALUE, maxA = Long.MIN_VALUE, minB = Long.MAX_VALUE, maxB = Long.MIN_VALUE;
            for (var p : pa) {
                long d = dot(axis, p);
                minA = Math.min(minA, d);
                maxA = Math.max(maxA, d);
            }
            for (var p : pb) {
                long d = dot(axis, p);
                minB = Math.min(minB, d);
                maxB = Math.max(maxB, d);
            }
            if (maxA < minB || maxB < minA) {
                return false; // strictly separated
            }
        }
        return true;
    }

    private static long[][] rel(Point3i[] v, long ox, long oy, long oz) {
        var r = new long[4][];
        for (int i = 0; i < 4; i++) {
            r[i] = new long[] { v[i].x - ox, v[i].y - oy, v[i].z - oz };
        }
        return r;
    }

    private static void addFaceNormals(long[][] p, List<long[]> axes) {
        for (int skip = 0; skip < 4; skip++) {
            var f = new ArrayList<long[]>();
            for (int i = 0; i < 4; i++) {
                if (i != skip) {
                    f.add(p[i]);
                }
            }
            axes.add(cross(sub(f.get(1), f.get(0)), sub(f.get(2), f.get(0))));
        }
    }

    private static long[] sub(long[] a, long[] b) {
        return new long[] { a[0] - b[0], a[1] - b[1], a[2] - b[2] };
    }

    private static long[] cross(long[] a, long[] b) {
        return new long[] { Math.subtractExact(Math.multiplyExact(a[1], b[2]), Math.multiplyExact(a[2], b[1])),
                            Math.subtractExact(Math.multiplyExact(a[2], b[0]), Math.multiplyExact(a[0], b[2])),
                            Math.subtractExact(Math.multiplyExact(a[0], b[1]), Math.multiplyExact(a[1], b[0])) };
    }

    private static long dot(long[] a, long[] b) {
        return Math.addExact(Math.addExact(Math.multiplyExact(a[0], b[0]), Math.multiplyExact(a[1], b[1])),
                             Math.multiplyExact(a[2], b[2]));
    }
}
