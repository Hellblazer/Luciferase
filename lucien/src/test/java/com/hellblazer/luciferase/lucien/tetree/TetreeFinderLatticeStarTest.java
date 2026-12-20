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
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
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
 * Luciferase-bhofo: {@link TetreeNeighborFinder#findVertexNeighbors} and {@link TetreeNeighborFinder#findEdgeNeighbors}
 * (and the {@link Tetree} methods in front of them) must return the complete same-level star of the queried vertex
 * or edge (RDR-014 "complete set, no silent incompleteness"). Before the fix they returned about one in sixteen
 * (vertex) and one in four (edge): the same-level part was built from the face neighbours only.
 *
 * <p>The oracle is a brute force that does not use the production code: every same-level tet anchored within two
 * cubes of the query is built with {@code new Tet(x, y, z, level, type)} for all six types, and it is a neighbour
 * across vertex {@code v} when it carries the lattice point {@code coordinates()[v]} as a vertex, across edge
 * {@code e} when it carries both endpoints (the vertex test is {@link CrossLevelNeighborOracle#hasVertex}, shared
 * with the RDR-014 cross-level fixtures). Comparison is exact and per index, so a result that is complete in
 * union but filed under the wrong vertex or edge fails.
 *
 * @author Hal Hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class TetreeFinderLatticeStarTest {

    private static final Logger log = LoggerFactory.getLogger(TetreeFinderLatticeStarTest.class);

    private static final long SEED = 20261220L;
    private static final byte[] SAMPLE_LEVELS = { 2, 3, 5, 15 };
    private static final int PER_LEVEL = 40;

    private final TetreeNeighborFinder finder = new TetreeNeighborFinder();

    // ------------------------------------------------------------------------------------------------
    // Sample and oracle
    // ------------------------------------------------------------------------------------------------

    /** 40 seeded tets at each of levels 2, 3, 5, 15: random cube, random type. */
    private static List<Tet> sample() {
        var rnd = new Random(SEED);
        var tets = new ArrayList<Tet>();
        for (var level : SAMPLE_LEVELS) {
            int h = Constants.lengthAtLevel(level);
            int cubes = 1 << level;
            for (int i = 0; i < PER_LEVEL; i++) {
                tets.add(new Tet(rnd.nextInt(cubes) * h, rnd.nextInt(cubes) * h, rnd.nextInt(cubes) * h, level,
                                 (byte) rnd.nextInt(TetreeConnectivity.TET_TYPES)));
            }
        }
        return tets;
    }

    /** Every tet of a level (all cubes, all types): covers the corners, edges and walls of the domain. */
    private static List<Tet> exhaustive(byte level) {
        int h = Constants.lengthAtLevel(level);
        int cubes = 1 << level;
        var tets = new ArrayList<Tet>();
        for (int i = 0; i < cubes; i++) {
            for (int j = 0; j < cubes; j++) {
                for (int k = 0; k < cubes; k++) {
                    for (byte t = 0; t < TetreeConnectivity.TET_TYPES; t++) {
                        tets.add(new Tet(i * h, j * h, k * h, level, t));
                    }
                }
            }
        }
        return tets;
    }

    /** All in-domain tets of {@code q}'s level anchored within two cubes of it, six types per cube. */
    private static List<Tet> window(Tet q) {
        int h = Constants.lengthAtLevel(q.l());
        int rootLen = Constants.lengthAtLevel((byte) 0);
        var out = new ArrayList<Tet>();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -2; dz <= 2; dz++) {
                    long x = q.x() + (long) dx * h, y = q.y() + (long) dy * h, z = q.z() + (long) dz * h;
                    if (x < 0 || y < 0 || z < 0 || x >= rootLen || y >= rootLen || z >= rootLen) {
                        continue;
                    }
                    for (byte t = 0; t < TetreeConnectivity.TET_TYPES; t++) {
                        out.add(new Tet((int) x, (int) y, (int) z, q.l(), t));
                    }
                }
            }
        }
        return out;
    }

    /** Same-level tets other than {@code q} that carry every point of {@code points} as a vertex. */
    private static Set<TetreeKey<?>> oracle(Tet q, Point3i... points) {
        var expected = new HashSet<TetreeKey<?>>();
        for (var c : window(q)) {
            if (c.equals(q)) {
                continue;
            }
            var all = true;
            for (var p : points) {
                all &= CrossLevelNeighborOracle.hasVertex(c, p);
            }
            if (all) {
                expected.add(c.tmIndex());
            }
        }
        return expected;
    }

    private static Set<TetreeKey<?>> oracleVertex(Tet q, int vertex) {
        return oracle(q, q.coordinates()[vertex]);
    }

    private static Set<TetreeKey<?>> oracleEdge(Tet q, int edge) {
        var e = CrossLevelNeighborOracle.edgeEndpoints(q, edge);
        return oracle(q, e[0], e[1]);
    }

    /** The members of {@code keys} at {@code level}. */
    private static Set<TetreeKey<?>> sameLevel(List<? extends TetreeKey<?>> keys, byte level) {
        var out = new HashSet<TetreeKey<?>>();
        for (var k : keys) {
            if (Tet.tetrahedron(k).l() == level) {
                out.add(k);
            }
        }
        return out;
    }

    /** Tally of one comparison run, for the failure message and the non-vacuity asserts. */
    private static final class Tally {
        int cases, expected, missing, extra;
        final List<String> failures = new ArrayList<>();

        void add(String what, Set<TetreeKey<?>> expectedSet, Set<TetreeKey<?>> actual) {
            var miss = new HashSet<>(expectedSet);
            miss.removeAll(actual);
            var extr = new HashSet<>(actual);
            extr.removeAll(expectedSet);
            cases++;
            expected += expectedSet.size();
            missing += miss.size();
            extra += extr.size();
            if (!miss.isEmpty() || !extr.isEmpty()) {
                failures.add(what + ": expected " + expectedSet.size() + ", missing " + miss.size() + ", extra "
                             + extr.size());
            }
        }

        String summary() {
            return cases + " cases, " + expected + " expected, " + missing + " missing, " + extra + " extra; first: "
            + failures.subList(0, Math.min(4, failures.size()));
        }
    }

    private static String label(Tet q, String what, int index) {
        return "L" + q.l() + " type " + q.type() + " (" + q.x() + "," + q.y() + "," + q.z() + ") " + what + index;
    }

    // ------------------------------------------------------------------------------------------------
    // TetreeNeighborFinder, per vertex and per edge
    // ------------------------------------------------------------------------------------------------

    @Test
    void finderVertexNeighbors_sameLevel_equalsLatticeOracle_perVertex() {
        var tally = new Tally();
        for (var q : sample()) {
            for (int v = 0; v < TetreeConnectivity.VERTICES_PER_TET; v++) {
                var actual = sameLevel(finder.findVertexNeighbors(q.tmIndex(), v), q.l());
                tally.add(label(q, "vertex ", v), oracleVertex(q, v), actual);
            }
        }
        assertEquals(640, tally.cases, "40 tets x 4 levels x 4 vertices");
        assertTrue(tally.expected > 8000, "oracle must find a meaningful neighbour count, got " + tally.expected);
        assertEquals(0, tally.failures.size(), tally.summary());
    }

    @Test
    void finderEdgeNeighbors_sameLevel_equalsLatticeOracle_perEdge() {
        var tally = new Tally();
        for (var q : sample()) {
            for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
                var actual = sameLevel(finder.findEdgeNeighbors(q.tmIndex(), e), q.l());
                tally.add(label(q, "edge ", e), oracleEdge(q, e), actual);
            }
        }
        assertEquals(960, tally.cases, "40 tets x 4 levels x 6 edges");
        assertTrue(tally.expected > 2000, "oracle must find a meaningful neighbour count, got " + tally.expected);
        assertEquals(0, tally.failures.size(), tally.summary());
    }

    /** The union over the four vertices (or six edges) is the set the finder's callers see. */
    @Test
    void finder_sameLevel_unionOverIndices_equalsOracleUnion() {
        var vertexTally = new Tally();
        var edgeTally = new Tally();
        for (var q : sample()) {
            var vertexExpected = new HashSet<TetreeKey<?>>();
            var vertexActual = new HashSet<TetreeKey<?>>();
            for (int v = 0; v < TetreeConnectivity.VERTICES_PER_TET; v++) {
                vertexExpected.addAll(oracleVertex(q, v));
            }
            vertexActual.addAll(sameLevel(new ArrayList<>(CrossLevelNeighborOracle.fullVertexNeighbors(finder, q)),
                                          q.l()));
            vertexTally.add(label(q, "vertex union ", 0), vertexExpected, vertexActual);

            var edgeExpected = new HashSet<TetreeKey<?>>();
            for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
                edgeExpected.addAll(oracleEdge(q, e));
            }
            var edgeActual = sameLevel(new ArrayList<>(CrossLevelNeighborOracle.fullEdgeNeighbors(finder, q)),
                                       q.l());
            edgeTally.add(label(q, "edge union ", 0), edgeExpected, edgeActual);
        }
        assertEquals(160, vertexTally.cases);
        assertEquals(0, vertexTally.failures.size(), "vertex: " + vertexTally.summary());
        assertEquals(0, edgeTally.failures.size(), "edge: " + edgeTally.summary());
    }

    /** All 384 tets of level 2 and all 48 of level 1 (corners, edges and walls of the domain), per index. */
    @Test
    void finder_sameLevel_equalsLatticeOracle_everyTetAtLevels1And2() {
        var vertexTally = new Tally();
        var edgeTally = new Tally();
        for (byte level : new byte[] { 1, 2 }) {
            for (var q : exhaustive(level)) {
                var key = q.tmIndex();
                for (int v = 0; v < TetreeConnectivity.VERTICES_PER_TET; v++) {
                    vertexTally.add(label(q, "vertex ", v), oracleVertex(q, v),
                                    sameLevel(finder.findVertexNeighbors(key, v), level));
                }
                for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
                    edgeTally.add(label(q, "edge ", e), oracleEdge(q, e), sameLevel(finder.findEdgeNeighbors(key, e), level));
                }
            }
        }
        assertEquals(432 * 4, vertexTally.cases);
        assertEquals(432 * 6, edgeTally.cases);
        assertEquals(0, vertexTally.failures.size(), "vertex: " + vertexTally.summary());
        assertEquals(0, edgeTally.failures.size(), "edge: " + edgeTally.summary());
    }

    /**
     * Pins absolute sizes so the oracle and the finder cannot agree on a wrong count: every lattice point is a
     * vertex of 24 tets (6 as the cube's origin corner, 6 as its far corner, 2 for each of the other six
     * corners over the eight cubes around it), so a tet whose four vertices are all interior has 23 vertex
     * neighbours across each vertex. Edge fans are compared with the oracle and must all be non-empty.
     */
    @Test
    void interiorTet_vertexStarIs23_andEdgeFansHaveTheKuhnValences() {
        byte level = 15;
        int h = Constants.lengthAtLevel(level);
        for (byte type = 0; type < TetreeConnectivity.TET_TYPES; type++) {
            var q = new Tet(40 * h, 40 * h, 40 * h, level, type);
            var edgeSizes = new ArrayList<Integer>();
            for (int v = 0; v < TetreeConnectivity.VERTICES_PER_TET; v++) {
                assertEquals(23, sameLevel(finder.findVertexNeighbors(q.tmIndex(), v), level).size(),
                             "type " + type + " vertex " + v);
            }
            for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
                edgeSizes.add(sameLevel(finder.findEdgeNeighbors(q.tmIndex(), e), level).size());
            }
            log.debug("type {} edge neighbour counts {}", type, edgeSizes);
            var expected = new ArrayList<Integer>();
            for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
                expected.add(oracleEdge(q, e).size());
            }
            assertEquals(expected, edgeSizes, "type " + type);
            assertEquals(6, expected.stream().filter(n -> n > 0).count(), "every edge has neighbours");
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Tetree, which filters the finder's result to nodes present in the tree
    // ------------------------------------------------------------------------------------------------

    private static Point3f centroid(Tet t) {
        float x = 0, y = 0, z = 0;
        for (var c : t.coordinates()) {
            x += c.x;
            y += c.y;
            z += c.z;
        }
        return new Point3f(x / 4f, y / 4f, z / 4f);
    }

    /** Tetree results equal the oracle restricted to the nodes present, per vertex and per edge. */
    @Test
    void tetree_sameLevel_equalsLatticeOracleRestrictedToPresentNodes_perIndex() {
        var rnd = new Random(SEED + 1);
        var tally = new Tally();
        var sampled = sample();
        for (int s = 0; s < sampled.size(); s += 4) { // 40 of the 160
            var q = sampled.get(s);
            var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
            var universe = new HashSet<TetreeKey<?>>();
            for (int v = 0; v < TetreeConnectivity.VERTICES_PER_TET; v++) {
                universe.addAll(oracleVertex(q, v));
            }
            var present = new HashSet<TetreeKey<?>>();
            present.add(q.tmIndex());
            tetree.insert(centroid(q), q.l(), "q");
            for (var k : universe) {
                if (rnd.nextBoolean()) {
                    tetree.insert(centroid(Tet.tetrahedron(k)), q.l(), "n");
                    present.add(k);
                }
            }
            for (var k : present) {
                assertTrue(tetree.hasNode(k), "the sample node must exist at the key it was built for");
            }
            for (int v = 0; v < TetreeConnectivity.VERTICES_PER_TET; v++) {
                var expected = new HashSet<>(oracleVertex(q, v));
                expected.retainAll(present);
                tally.add(label(q, "tetree vertex ", v), expected,
                          sameLevel(tetree.findVertexNeighbors(q.tmIndex(), v), q.l()));
            }
            for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
                var expected = new HashSet<>(oracleEdge(q, e));
                expected.retainAll(present);
                tally.add(label(q, "tetree edge ", e), expected,
                          sameLevel(tetree.findEdgeNeighbors(q.tmIndex(), e), q.l()));
            }
        }
        assertEquals(40 * 10, tally.cases);
        assertTrue(tally.expected > 1000, "present-node oracle must find neighbours, got " + tally.expected);
        assertEquals(0, tally.failures.size(), tally.summary());
    }

    // ------------------------------------------------------------------------------------------------
    // The k-NN and collision BFS hook
    // ------------------------------------------------------------------------------------------------

    /**
     * {@code Tetree.addNeighboringNodes} enqueues every present same-level edge neighbour of a node, including
     * the tets of the node's own cube: its strategy 3 skips the centre cell, and before Luciferase-bhofo the edge
     * loop reached only the two face neighbours across each edge. So the edge loop is not redundant.
     */
    @Test
    void addNeighboringNodes_enqueuesEveryPresentSameLevelEdgeNeighbour_includingOwnCube() {
        byte level = 6;
        int h = Constants.lengthAtLevel(level);
        var rnd = new Random(SEED + 2);
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        var present = new ArrayList<Tet>();
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                for (int k = 0; k < 4; k++) {
                    for (byte t = 0; t < TetreeConnectivity.TET_TYPES; t++) {
                        if (rnd.nextInt(4) == 0) {
                            continue; // leave holes so the tree is sparse
                        }
                        var tet = new Tet((20 + i) * h, (20 + j) * h, (20 + k) * h, level, t);
                        tetree.insert(centroid(tet), level, "e");
                        present.add(tet);
                    }
                }
            }
        }
        int checked = 0, ownCube = 0, missing = 0, strays = 0, enqueuedTotal = 0;
        for (var q : present) {
            var queue = new java.util.ArrayDeque<TetreeKey<? extends TetreeKey<?>>>();
            tetree.addNeighboringNodes(q.tmIndex(), queue, new HashSet<>());
            var enqueued = new HashSet<TetreeKey<?>>(queue);
            // Extras beyond the edge neighbours are legitimate here and only of two kinds: strategy 1 enqueues the
            // face neighbours without asking whether they are present, and strategy 3 enqueues every present tet of
            // the 26 neighbouring cubes. So every entry must be a same-level tet (the tree has no other level) in
            // the 3x3x3 cubes around q, and be present or a face neighbour; nothing far away or at another level.
            var faceNeighbours = new HashSet<TetreeKey<?>>();
            for (int f = 0; f < TetreeConnectivity.FACES_PER_TET; f++) {
                var fn = finder.findFaceNeighbor(q, f);
                if (fn != null) {
                    faceNeighbours.add(fn.tmIndex());
                }
            }
            for (var k : enqueued) {
                enqueuedTotal++;
                var n = Tet.tetrahedron(k);
                boolean near = n.l() == level && Math.abs(n.x() - q.x()) <= h && Math.abs(n.y() - q.y()) <= h
                && Math.abs(n.z() - q.z()) <= h;
                if (!near || !(tetree.hasNode(k) || faceNeighbours.contains(k))) {
                    strays++;
                }
            }
            for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
                for (var k : oracleEdge(q, e)) {
                    if (!tetree.hasNode(k)) {
                        continue;
                    }
                    checked++;
                    var n = Tet.tetrahedron(k);
                    if (n.x() == q.x() && n.y() == q.y() && n.z() == q.z()) {
                        ownCube++;
                    }
                    if (!enqueued.contains(k)) {
                        missing++;
                    }
                }
            }
        }
        assertTrue(checked > 1000, "must check many neighbours, got " + checked);
        assertTrue(ownCube > 100, "must include own-cube neighbours, got " + ownCube);
        assertEquals(0, missing, missing + " present edge neighbours were not enqueued");
        assertTrue(enqueuedTotal > checked, "the check on extras must see entries beyond the edge neighbours");
        assertEquals(0, strays, strays + " enqueued entries are far away, at another level, or neither present nor "
                                + "a face neighbour");
    }

    // ------------------------------------------------------------------------------------------------
    // Cross-level (+-1), RDR-014 contract (A): measured against a brute-force geometric oracle
    // ------------------------------------------------------------------------------------------------

    /** Level L+1 tets that carry the vertex, other than q's own children. */
    private static Set<TetreeKey<?>> finerVertexOracle(Tet q, int v) {
        var p = q.coordinates()[v];
        return CrossLevelNeighborOracle.sweep((byte) (q.l() + 1), p, p,
                                              c -> CrossLevelNeighborOracle.hasVertex(c, p) && !c.parent().equals(q));
    }

    /** Level L-1 tets that carry the vertex, other than q's parent. */
    private static Set<TetreeKey<?>> coarserVertexOracle(Tet q, int v) {
        var p = q.coordinates()[v];
        var parent = q.parent();
        return CrossLevelNeighborOracle.sweep((byte) (q.l() - 1), p, p,
                                              c -> CrossLevelNeighborOracle.hasVertex(c, p) && !c.equals(parent));
    }

    private static Set<TetreeKey<?>> atLevel(List<? extends TetreeKey<?>> keys, int level) {
        var out = new HashSet<TetreeKey<?>>();
        for (var k : keys) {
            if (Tet.tetrahedron(k).l() == level) {
                out.add(k);
            }
        }
        return out;
    }

    /**
     * Cross-level VERTEX stars (level +-1) are enumerated geometrically by the finder, so they equal the oracle
     * exactly, per vertex.
     */
    @Test
    void finderVertexNeighbors_crossLevelPlusMinus1_equalsOracle_perVertex() {
        var finer = new Tally();
        var coarser = new Tally();
        for (var q : sample()) {
            for (int v = 0; v < TetreeConnectivity.VERTICES_PER_TET; v++) {
                var result = finder.findVertexNeighbors(q.tmIndex(), v);
                finer.add(label(q, "finer vertex ", v), finerVertexOracle(q, v), atLevel(result, q.l() + 1));
                coarser.add(label(q, "coarser vertex ", v), coarserVertexOracle(q, v), atLevel(result, q.l() - 1));
            }
        }
        log.info("cross-level vertex: finer {}; coarser {}", finer.summary(), coarser.summary());
        assertTrue(finer.expected > 1000 && coarser.expected > 1000, "oracle must find neighbours to compare");
        assertEquals(0, finer.failures.size(), "finer: " + finer.summary());
        assertEquals(0, coarser.failures.size(), "coarser: " + coarser.summary());
    }

    /**
     * Cross-level EDGE rings (level +-1) equal the geometric oracle exactly, per edge: finer = every level-(L+1)
     * tet with two vertices on the edge segment except q's own children; coarser = every level-(L-1) tet except
     * q's parent with an edge containing the whole queried edge (RDR-014 contract A, now over the complete
     * same-level fan). On main the finer ring was 3642 of 7676 and the coarser 446 of 914 on this sample.
     */
    @Test
    void finderEdgeNeighbors_crossLevelPlusMinus1_equalsOracle_perEdge() {
        var finer = new Tally();
        var coarser = new Tally();
        for (var q : sample()) {
            for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
                var result = finder.findEdgeNeighbors(q.tmIndex(), e);
                finer.add(label(q, "finer edge ", e), CrossLevelNeighborOracle.finerEdgeOracle(q, e),
                          atLevel(result, q.l() + 1));
                coarser.add(label(q, "coarser edge ", e), CrossLevelNeighborOracle.coarserEdgeOracle(q, e),
                            atLevel(result, q.l() - 1));
            }
        }
        log.info("cross-level edge: finer {}; coarser {}", finer.summary(), coarser.summary());
        assertEquals(960, finer.cases);
        assertTrue(finer.expected > 5000 && coarser.expected > 500, "oracle must find neighbours to compare");
        assertEquals(0, finer.failures.size(), "finer: " + finer.summary());
        assertEquals(0, coarser.failures.size(), "coarser: " + coarser.summary());
    }

    /**
     * Level 0 has no same-level neighbours (the root is the one type-0 tet) and the queries do not throw. Level 21
     * (the finest, cell edge 1) is compared against the oracle at corners, walls and interior, every index, same
     * level and the coarser ring. Level 1 same-level is covered by the exhaustive test above.
     */
    @Test
    void finder_level0IsEmpty_andLevel21EqualsTheOracle() {
        var root = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        for (int v = 0; v < TetreeConnectivity.VERTICES_PER_TET; v++) {
            assertEquals(0, sameLevel(finder.findVertexNeighbors(root.tmIndex(), v), (byte) 0).size(), "root vertex " + v);
        }
        for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
            assertEquals(0, sameLevel(finder.findEdgeNeighbors(root.tmIndex(), e), (byte) 0).size(), "root edge " + e);
        }

        byte deepest = 21;
        int cubes = 1 << deepest;
        var rnd = new Random(SEED + 3);
        var cases = new ArrayList<Tet>();
        for (int corner = 0; corner < 8; corner++) { // the eight corners of the domain
            for (byte t = 0; t < TetreeConnectivity.TET_TYPES; t++) {
                cases.add(new Tet((corner & 1) * (cubes - 1), ((corner >> 1) & 1) * (cubes - 1),
                                  ((corner >> 2) & 1) * (cubes - 1), deepest, t));
            }
        }
        for (int i = 0; i < 24; i++) { // on a wall: one coordinate at the low or high boundary
            int[] a = { rnd.nextInt(cubes), rnd.nextInt(cubes), rnd.nextInt(cubes) };
            a[rnd.nextInt(3)] = rnd.nextBoolean() ? 0 : cubes - 1;
            cases.add(new Tet(a[0], a[1], a[2], deepest, (byte) rnd.nextInt(6)));
        }
        for (int i = 0; i < 24; i++) { // interior
            cases.add(new Tet(1 + rnd.nextInt(cubes - 2), 1 + rnd.nextInt(cubes - 2), 1 + rnd.nextInt(cubes - 2),
                              deepest, (byte) rnd.nextInt(6)));
        }
        var vertexTally = new Tally();
        var edgeTally = new Tally();
        var coarserTally = new Tally();
        for (var q : cases) {
            var key = q.tmIndex();
            for (int v = 0; v < TetreeConnectivity.VERTICES_PER_TET; v++) {
                var result = finder.findVertexNeighbors(key, v);
                vertexTally.add(label(q, "vertex ", v), oracleVertex(q, v), sameLevel(result, deepest));
                coarserTally.add(label(q, "coarser vertex ", v), coarserVertexOracle(q, v), atLevel(result, deepest - 1));
            }
            for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
                var result = finder.findEdgeNeighbors(key, e);
                edgeTally.add(label(q, "edge ", e), oracleEdge(q, e), sameLevel(result, deepest));
                coarserTally.add(label(q, "coarser edge ", e), CrossLevelNeighborOracle.coarserEdgeOracle(q, e),
                                 atLevel(result, deepest - 1));
            }
        }
        assertEquals(96 * 4, vertexTally.cases);
        assertEquals(96 * 6, edgeTally.cases);
        assertTrue(vertexTally.expected > 1000 && edgeTally.expected > 300, "oracle must find neighbours");
        assertEquals(0, vertexTally.failures.size(), "vertex: " + vertexTally.summary());
        assertEquals(0, edgeTally.failures.size(), "edge: " + edgeTally.summary());
        assertEquals(0, coarserTally.failures.size(), "coarser: " + coarserTally.summary());
    }

    /**
     * The per-edge oracle derives edge endpoints itself (the six vertex pairs in lexicographic order). This pins
     * the production table to that numbering, so a wrong {@code EDGE_VERTICES} row cannot hide behind an oracle
     * that reads the same row.
     */
    @Test
    void edgeVerticesTableIsTheLexicographicPairNumbering() {
        var t = new Tet(0, 0, 0, (byte) 3, (byte) 0);
        for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
            var expected = CrossLevelNeighborOracle.edgeEndpoints(t, e);
            var v = t.coordinates();
            assertEquals(expected[0], v[TetreeConnectivity.EDGE_VERTICES[e][0]], "edge " + e + " first endpoint");
            assertEquals(expected[1], v[TetreeConnectivity.EDGE_VERTICES[e][1]], "edge " + e + " second endpoint");
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Reciprocity (the project's rule for tet neighbours: symmetry, not a vertex-count assertion)
    // ------------------------------------------------------------------------------------------------

    @Test
    void sameLevelVertexAndEdgeNeighbours_areReciprocal() {
        int vertexPairs = 0, edgePairs = 0;
        var asymmetric = new ArrayList<String>();
        for (var q : sample()) {
            var key = q.tmIndex();
            var vertexSet = sameLevel(new ArrayList<>(CrossLevelNeighborOracle.fullVertexNeighbors(finder, q)), q.l());
            for (var n : vertexSet) {
                vertexPairs++;
                var back = sameLevel(new ArrayList<>(CrossLevelNeighborOracle.fullVertexNeighbors(finder,
                                                                                                   Tet.tetrahedron(n))),
                                     q.l());
                if (!back.contains(key)) {
                    asymmetric.add("vertex " + label(q, "", 0));
                }
            }
            var edgeSet = sameLevel(new ArrayList<>(CrossLevelNeighborOracle.fullEdgeNeighbors(finder, q)), q.l());
            for (var n : edgeSet) {
                edgePairs++;
                var back = sameLevel(new ArrayList<>(CrossLevelNeighborOracle.fullEdgeNeighbors(finder,
                                                                                                 Tet.tetrahedron(n))),
                                     q.l());
                if (!back.contains(key)) {
                    asymmetric.add("edge " + label(q, "", 0));
                }
            }
            assertTrue(edgeSet.size() <= vertexSet.size(), "an edge neighbour carries the edge's vertices");
            assertTrue(vertexSet.containsAll(edgeSet), "every edge neighbour is a vertex neighbour");
        }
        assertTrue(vertexPairs > 8000, "must examine many ordered pairs, got " + vertexPairs);
        assertTrue(edgePairs > 2000, "must examine many ordered pairs, got " + edgePairs);
        assertEquals(0, asymmetric.size(), "unreciprocated pairs: " + asymmetric.subList(0, Math.min(5, asymmetric.size())));
    }
}
