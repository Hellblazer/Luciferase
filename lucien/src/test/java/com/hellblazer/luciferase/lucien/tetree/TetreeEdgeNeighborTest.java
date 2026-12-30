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
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for edge neighbor finding in Tetree. Tests the findEdgeNeighbors functionality that finds all tetrahedra
 * sharing a specific edge.
 *
 * @author hal.hildebrand
 */
public class TetreeEdgeNeighborTest {

    private Tetree<LongEntityID, String> tetree;

    @BeforeEach
    void setUp() {
        tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
    }

    @Test
    void testEdgeNeighborIndexValidation() {
        // Create a single tetrahedron at the root
        Point3f p1 = new Point3f(512, 512, 512);
        tetree.insert(p1, (byte) 0, "root");

        // Find the node containing our entity
        var rootTet = tetree.locateTetrahedron(p1, (byte) 0);
        var rootKey = rootTet.tmIndex();

        // Test invalid edge indices
        assertThrows(IllegalArgumentException.class, () -> tetree.findEdgeNeighbors(rootKey, -1));
        assertThrows(IllegalArgumentException.class, () -> tetree.findEdgeNeighbors(rootKey, 6));
        assertThrows(IllegalArgumentException.class, () -> tetree.findEdgeNeighbors(rootKey, 10));
    }

    @Test
    void testEdgeNeighborSymmetry() {
        // Create a more complex structure
        for (int i = 0; i < 10; i++) {
            float x = (float) (100 + i * 80);
            float y = (float) (100 + (i % 3) * 300);
            float z = (float) (100 + (i % 2) * 400);
            Point3f p = new Point3f(x, y, z);
            tetree.insert(p, (byte) 2, "entity" + i);
        }

        // Find two adjacent tetrahedra
        var p1 = new Point3f(200, 200, 200);
        var p2 = new Point3f(300, 200, 200);

        var tet1 = tetree.locateTetrahedron(p1, (byte) 2);
        var tet2 = tetree.locateTetrahedron(p2, (byte) 2);

        // Check if they share any edges
        var tet1Key = tet1.tmIndex();
        var tet2Key = tet2.tmIndex();

        for (int edge1 = 0; edge1 < 6; edge1++) {
            var neighbors1 = tetree.findEdgeNeighbors(tet1Key, edge1);

            if (neighbors1.contains(tet2Key)) {
                // If tet2 is an edge neighbor of tet1, then tet1 should be an edge neighbor of tet2
                boolean foundSymmetric = false;
                for (int edge2 = 0; edge2 < 6; edge2++) {
                    var neighbors2 = tetree.findEdgeNeighbors(tet2Key, edge2);
                    if (neighbors2.contains(tet1Key)) {
                        foundSymmetric = true;
                        break;
                    }
                }
                assertTrue(foundSymmetric, "Edge neighbor relationship should be symmetric between tets");
            }
        }
    }

    @Test
    void testEdgeNeighborsAtRootLevel() {
        // Create entities to force subdivision
        var p1 = new Point3f(100, 100, 100);
        var p2 = new Point3f(900, 100, 100);
        var p3 = new Point3f(100, 900, 100);
        var p4 = new Point3f(100, 100, 900);

        tetree.insert(p1, (byte) 1, "v1");
        tetree.insert(p2, (byte) 1, "v2");
        tetree.insert(p3, (byte) 1, "v3");
        tetree.insert(p4, (byte) 1, "v4");

        // Find a tetrahedron at level 1
        var tet1 = tetree.locateTetrahedron(p1, (byte) 1);
        var tetKey = tet1.tmIndex();

        // Test all 6 edges (0-5): the neighbors are the other stored tets that have both ends of the edge
        var stored = List.of(p1, p2, p3, p4);
        var total = 0;
        for (int edge = 0; edge < 6; edge++) {
            var expected = storedEdgeSharers(stored, tet1, (byte) 1, edge);
            var edgeNeighbors = tetree.findEdgeNeighbors(tetKey, edge);

            assertEquals(expected, new HashSet<Object>(edgeNeighbors), "Edge neighbors for edge " + edge);
            assertEquals(expected.size(), edgeNeighbors.size(), "No duplicates for edge " + edge);
            total += edgeNeighbors.size();
        }
        assertTrue(total > 0, "The four points share a cube, so its diagonal has neighbors");
    }

    /** The level-{@code level} tets holding one of {@code points}, other than {@code tet}, with both ends of the edge. */
    private Set<Object> storedEdgeSharers(List<Point3f> points, Tet tet, byte level, int edge) {
        var corners = tet.coordinates();
        var a = corners[TetreeConnectivity.EDGE_VERTICES[edge][0]];
        var b = corners[TetreeConnectivity.EDGE_VERTICES[edge][1]];
        var sharers = new HashSet<Object>();
        for (var point : points) {
            var other = tetree.locateTetrahedron(point, level);
            var otherCorners = java.util.Arrays.asList(other.coordinates());
            if (!other.tmIndex().equals(tet.tmIndex()) && otherCorners.contains(a) && otherCorners.contains(b)) {
                sharers.add(other.tmIndex());
            }
        }
        return sharers;
    }

    @Test
    void testEdgeNeighborsConsistency() {
        // Create a simple configuration
        var p1 = new Point3f(300, 300, 300);
        var p2 = new Point3f(700, 300, 300);
        var p3 = new Point3f(300, 700, 300);
        var p4 = new Point3f(300, 300, 700);

        tetree.insert(p1, (byte) 2, "tet1");
        tetree.insert(p2, (byte) 2, "tet2");
        tetree.insert(p3, (byte) 2, "tet3");
        tetree.insert(p4, (byte) 2, "tet4");

        var tet = tetree.locateTetrahedron(p1, (byte) 2);
        var tetKey = tet.tmIndex();

        // Edge-to-face mapping the test derives its expectations from (the faces that contain both edge endpoints):
        // Edge 0 (v0-v1): faces 2, 3
        // Edge 1 (v0-v2): faces 1, 3
        // Edge 2 (v0-v3): faces 1, 2
        // Edge 3 (v1-v2): faces 0, 3
        // Edge 4 (v1-v3): faces 0, 2
        // Edge 5 (v2-v3): faces 0, 1

        // Get face neighbors
        List<TetreeKey<? extends TetreeKey<?>>> face0Neighbors = new ArrayList<>();
        List<TetreeKey<? extends TetreeKey<?>>> face1Neighbors = new ArrayList<>();
        List<TetreeKey<? extends TetreeKey<?>>> face2Neighbors = new ArrayList<>();
        List<TetreeKey<? extends TetreeKey<?>>> face3Neighbors = new ArrayList<>();

        var face0 = tetree.findFaceNeighbor(tetKey, 0);
        if (face0 != null) {
            face0Neighbors.add(face0);
        }

        var face1 = tetree.findFaceNeighbor(tetKey, 1);
        if (face1 != null) {
            face1Neighbors.add(face1);
        }

        var face2 = tetree.findFaceNeighbor(tetKey, 2);
        if (face2 != null) {
            face2Neighbors.add(face2);
        }

        var face3 = tetree.findFaceNeighbor(tetKey, 3);
        if (face3 != null) {
            face3Neighbors.add(face3);
        }

        // Get edge neighbors (edge 0 is bounded by faces {2,3}, edge 3 by faces {0,3})
        var edge0Neighbors = tetree.findEdgeNeighbors(tetKey, 0); // shares faces 2,3
        var edge3Neighbors = tetree.findEdgeNeighbors(tetKey, 3); // shares faces 0,3

        // Edge neighbors must include the same-level face neighbors of the two faces bounding the edge.
        Set<TetreeKey<? extends TetreeKey<?>>> edge0Expected = new HashSet<>();
        edge0Expected.addAll(face2Neighbors);
        edge0Expected.addAll(face3Neighbors);

        Set<TetreeKey<? extends TetreeKey<?>>> edge3Expected = new HashSet<>();
        edge3Expected.addAll(face0Neighbors);
        edge3Expected.addAll(face3Neighbors);

        // Edge neighbors must include the bounding-face neighbors (no isEmpty() escape: the same-level fan is
        // complete, so a present face neighbor across a bounding face MUST appear as an edge neighbor).
        for (var neighbor : edge0Expected) {
            assertTrue(edge0Neighbors.contains(neighbor),
                       "Edge 0 neighbors must include face neighbors from faces 2 and 3");
        }

        for (var neighbor : edge3Expected) {
            assertTrue(edge3Neighbors.contains(neighbor),
                       "Edge 3 neighbors must include face neighbors from faces 0 and 3");
        }
    }

    @Test
    void testEdgeNeighborsDenseConfiguration() {
        // Nothing may split, so that every stored node is at the level queried
        tetree = new Tetree<>(new SequentialLongIDGenerator(), 100, (byte) 10);

        // Create a dense configuration where many tets share edges
        // Use level 10 where cells are much smaller (2048 units)
        byte level = 10;
        int cellSize = Constants.lengthAtLevel(level);

        // Create a 3x3x3 grid with entities spaced at half cell size
        // This ensures they're in adjacent cells
        int gridSize = 3;
        float spacing = cellSize / 2.0f;
        float startPos = 100000; // Start far from origin to avoid boundary issues

        var stored = new ArrayList<Point3f>();
        for (int x = 0; x < gridSize; x++) {
            for (int y = 0; y < gridSize; y++) {
                for (int z = 0; z < gridSize; z++) {
                    float px = startPos + x * spacing;
                    float py = startPos + y * spacing;
                    float pz = startPos + z * spacing;
                    Point3f p = new Point3f(px, py, pz);
                    stored.add(p);
                    tetree.insert(p, level, String.format("grid_%d_%d_%d", x, y, z));
                }
            }
        }

        // Pick the central entity
        Point3f center = new Point3f(startPos + spacing, startPos + spacing, startPos + spacing);
        Tet centerTet = tetree.locateTetrahedron(center, level);
        var centerKey = centerTet.tmIndex();

        var total = 0;
        for (int edge = 0; edge < 6; edge++) {
            var expected = storedEdgeSharers(stored, centerTet, level, edge);
            var neighbors = tetree.findEdgeNeighbors(centerKey, edge);

            assertEquals(expected, new HashSet<Object>(neighbors), "Edge neighbors for edge " + edge);
            total += neighbors.size();
        }
        assertTrue(total > 0, "A dense grid puts stored tets around the central tet's edges");
    }

    // ===== RDR-014 Phase 1 (TDD-first, AC3/AC4): cross-level edge neighbor harness =====
    // Written BEFORE the Phase 2 implementation of findEdgeNeighborsAtLevel; the exact-ring fixture is the
    // load-bearing TDD red. Validation = symmetric-membership reciprocity (AC3) + an INDEPENDENT geometric
    // CONTRACT (A) oracle (RDR-014 F3 and the "Implementation-time decision" section), NOT a re-derivation
    // of the connectivity tables the implementation uses, and NOT a dualFace involution / vertex-count
    // heuristic.

    /**
     * AC3 — symmetric-membership reciprocity. For every full edge-neighbor {@code n} of {@code t}
     * (aggregated over all 6 edges) across a refined tet tree, {@code t} must appear in {@code n}'s full
     * edge-neighbor set. Correct validation for a one-to-many ring relation; guards Phase 2/3 against a
     * dropped or spurious cross-level neighbor.
     */
    @Test
    @Timeout(300) // hang guard, not a bound: the class took 59.80 s on the CI runner (run 50633281374)
    void crossLevelEdgeNeighborReciprocitySweep() {
        var finder = new TetreeNeighborFinder();
        // One full edge-neighbor set per distinct tet: the sweep asks for the same tet's set once as a subject and
        // again as the neighbor of each tet that lists it, so the sets are computed once and reused.
        var fullSets = new HashMap<TetreeKey<?>, Set<TetreeKey<?>>>();
        int checked = 0;
        for (var t : CrossLevelNeighborOracle.refinedTets(4)) {
            var tKey = t.tmIndex();
            for (var n : fullSets.computeIfAbsent(tKey, k -> CrossLevelNeighborOracle.fullEdgeNeighbors(finder, t))) {
                var reverse = fullSets.computeIfAbsent(n, k -> CrossLevelNeighborOracle.fullEdgeNeighbors(
                finder, Tet.tetrahedron(k)));
                assertTrue(reverse.contains(tKey),
                           "edge-neighbor relation must be reciprocal: " + tKey + " -> " + n
                           + " but the reverse set does not contain " + tKey);
                checked++;
            }
        }
        assertTrue(checked >= 20, "expected a broad edge reciprocity sweep, only checked " + checked);
    }

    /**
     * AC4 — non-vacuous EXACT-ring fixture for the FINER (level+1) edge contribution under CONTRACT (A).
     * The level-(L+1) slice of {@code findEdgeNeighbors} must equal EXACTLY the set computed by the
     * independent geometric oracle: every level-(L+1) tet with two vertices on the edge segment, other than
     * {@code t}'s own children (adjacency neighbors, never nested sub-elements). Run for two types whose child
     * incidence differs so a wrong type-selection is caught. Would fail a contract-(B) impl ({@code t}'s own
     * children would appear instead of the neighbors' children). {@code assertTrue(count>=0)} is forbidden
     * (RDR-014 AC4).
     */
    @Test
    void edgeFinerRingExactCountContractA() {
        var finder = new TetreeNeighborFinder();
        byte level = 5;
        int cell = Constants.lengthAtLevel(level);
        for (byte type : new byte[] { 0, 5 }) {
            var t = new Tet(cell * 4, cell * 4, cell * 4, level, type);
            int edge = 0;
            var expected = CrossLevelNeighborOracle.finerEdgeOracle(t, edge);
            assertFalse(expected.isEmpty(),
                        "fixture must be non-vacuous: interior type " + type + " edge 0 must have a finer ring");
            var result = new HashSet<TetreeKey<?>>(finder.findEdgeNeighbors(t.tmIndex(), edge));
            var finer = CrossLevelNeighborOracle.finerSlice(result, level);
            assertEquals(expected, finer,
                         "type " + type + " edge 0: the level-" + (level + 1) + " slice of findEdgeNeighbors must "
                         + "equal exactly the level-(L+1) tets along the edge. t's own children appearing = wrong "
                         + "contract (B)");
        }
    }

    /**
     * AC4 — non-vacuous EXACT-count fixture for the COARSER (level-1) edge contribution under CONTRACT (A).
     * The level-(L-1) slice of {@code findEdgeNeighbors} must equal EXACTLY the independent geometric oracle:
     * every level-(L-1) tet, other than {@code t}'s parent, with an edge that contains the whole queried edge.
     * Pins the per-edge scope: an {@code m} that touches {@code t} across a different edge must not appear.
     * {@code assertTrue(count>=0)} is forbidden (RDR-014 AC4).
     */
    @Test
    void edgeCoarserRingExactCountContractA() {
        var finder = new TetreeNeighborFinder();
        byte level = 5;
        int cell = Constants.lengthAtLevel(level);
        for (byte type : new byte[] { 0, 5 }) {
            var t = new Tet(cell * 4, cell * 4, cell * 4, level, type);
            int edge = 0;
            var expected = CrossLevelNeighborOracle.coarserEdgeOracle(t, edge);
            assertFalse(expected.isEmpty(),
                        "fixture must be non-vacuous: interior type " + type + " edge 0 must have a coarser ring");
            var result = new HashSet<TetreeKey<?>>(finder.findEdgeNeighbors(t.tmIndex(), edge));
            var coarser = CrossLevelNeighborOracle.coarserSlice(result, level);
            assertEquals(expected, coarser,
                         "type " + type + " edge 0: the level-" + (level - 1) + " slice of findEdgeNeighbors must "
                         + "equal exactly the level-(L-1) tets with an edge containing the queried edge. Extra "
                         + "entries = an m reported across an edge t does not share with m");
        }
    }

    /**
     * Per-edge reciprocity across levels. If N is in the finer slice of T's edge e, then T is in the coarser slice
     * of N's edge e' (the N edge that lies on T's segment); if M is in the coarser slice of T's edge e, then T is
     * in the finer slice of M's edge e'' (the M edge that contains T's segment). Holds because the finer ring is
     * the children of the same-level fan along the edge and the coarser ring is its inverse.
     */
    @Test
    @Timeout(300) // hang guard, not a bound: the class took 59.80 s on the CI runner (run 50633281374)
    void crossLevelEdgeNeighborPerEdgeReciprocity() {
        var finder = new TetreeNeighborFinder();
        int finerPairs = 0, coarserPairs = 0;
        for (var t : CrossLevelNeighborOracle.refinedTets(3)) {
            var tKey = t.tmIndex();
            for (int e = 0; e < TetreeConnectivity.EDGES_PER_TET; e++) {
                var result = new HashSet<TetreeKey<?>>(finder.findEdgeNeighbors(tKey, e));
                for (var n : CrossLevelNeighborOracle.finerSlice(result, t.l())) {
                    finerPairs++;
                    boolean back = false;
                    for (int e2 = 0; e2 < TetreeConnectivity.EDGES_PER_TET && !back; e2++) {
                        back = CrossLevelNeighborOracle.coarserSlice(new HashSet<>(finder.findEdgeNeighbors(n, e2)),
                                                                     (byte) (t.l() + 1)).contains(tKey);
                    }
                    assertTrue(back, "finer " + n + " of " + tKey + " edge " + e + " does not list it as coarser");
                }
                for (var m : CrossLevelNeighborOracle.coarserSlice(result, t.l())) {
                    coarserPairs++;
                    boolean back = false;
                    for (int e2 = 0; e2 < TetreeConnectivity.EDGES_PER_TET && !back; e2++) {
                        back = CrossLevelNeighborOracle.finerSlice(new HashSet<>(finder.findEdgeNeighbors(m, e2)),
                                                                   (byte) (t.l() - 1)).contains(tKey);
                    }
                    assertTrue(back, "coarser " + m + " of " + tKey + " edge " + e + " does not list it as finer");
                }
            }
        }
        assertTrue(finerPairs > 100 && coarserPairs > 100,
                   "sweep must examine many pairs: finer " + finerPairs + ", coarser " + coarserPairs);
    }
}
