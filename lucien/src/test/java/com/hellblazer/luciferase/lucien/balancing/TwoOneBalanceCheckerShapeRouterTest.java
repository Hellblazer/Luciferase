/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.pyramid.PyramidKey;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-010 pi1.6 Phase C (Approach §4d): {@link TwoOneBalanceChecker} must check non-Morton ghost keys
 * (TetreeKey, PyramidKey) instead of silently skipping them, in both directions: a local cell coarser than the ghost
 * and one finer. Two cells are neighbours when their closed tetrahedra or pyramids meet and neither holds the other,
 * judged here by a separating-axis test on {@link Tet#coordinates()}, independent of the checker's own test.
 *
 * <p><b>Non-vacuous:</b> on the pre-pi1.6 checker (MortonKey-only {@code instanceof}), every positive
 * assertion here returns zero violations — the silent-skip gap the RDR flags. Each test seeds a real
 * ghost-fine / local-coarse arrangement (level difference 2) and asserts the violation is DETECTED.
 *
 * <p>Construction: insert one local coarse element at level 1 (its key {@code Kc}); insert several
 * <em>remote</em> fine elements at level 3 in the same region; pick a remote fine key whose detector
 * face-neighbor has {@code Kc} as its level-1 grandparent. The router walks that neighbor's parent chain
 * to {@code Kc} (local), levels 3 vs 1 → diff 2 → violation.
 */
class TwoOneBalanceCheckerShapeRouterTest {

    private static GhostLayer<TetreeKey<?>, LongEntityID, String> tetGhostLayer(TetreeKey<?> ghostKey, int rank) {
        var layer = new GhostLayer<TetreeKey<?>, LongEntityID, String>(GhostType.FACES);
        layer.addGhostElement(new GhostElement<>(ghostKey, new LongEntityID(1), "g",
                                                 new Point3f(0, 0, 0), rank, 0L));
        return layer;
    }

    private static GhostLayer<PyramidKey, LongEntityID, String> pyrGhostLayer(PyramidKey ghostKey, int rank) {
        var layer = new GhostLayer<PyramidKey, LongEntityID, String>(GhostType.FACES);
        layer.addGhostElement(new GhostElement<>(ghostKey, new LongEntityID(1), "g",
                                                 new Point3f(0, 0, 0), rank, 0L));
        return layer;
    }

    @Test
    void detectsViolationOnTetreeKeyGhostNeighbor() {
        var local = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        var forest = new Forest<TetreeKey<?>, LongEntityID, String>();
        forest.addTree(local);
        var detector = local.getNeighborDetector();
        assertNotNull(detector, "Tetree must wire a neighbor detector");

        // Local coarse node at level 1.
        var base = new Point3f(300.5f, 250.5f, 100.5f);
        local.insert(base, (byte) 1, "local");
        TetreeKey<?> kc = firstAtLevel(local.getSpatialKeys(), 1);
        assertNotNull(kc, "expected a local level-1 coarse key");

        // Remote fine cells (level 3) INSIDE Kc (grandparent == Kc), then take their face neighbors as
        // ghost candidates: a Bey face neighbor of an inside-Kc cell sits in a different level-1 cell, but
        // by reciprocity the inside-Kc cell is one of ITS face neighbors — so the router, probing the
        // ghost's neighbors, walks the inside-Kc cell's parent chain to the local Kc.
        var remote = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        TetreeKey<?> ghostKey = pickGhostWithNeighborUnderCoarse(remote, detector, local, base, kc);
        assertNotNull(ghostKey, "expected a fine ghost whose face-neighbor descends from the local coarse key");

        var checker = new TwoOneBalanceChecker<TetreeKey<?>, LongEntityID, String>();
        var violations = checker.findViolations(tetGhostLayer(ghostKey, 7), forest);

        assertFalse(violations.isEmpty(), "TetreeKey ghost must produce a balance violation (no silent skip)");
        final var gk = ghostKey;
        assertTrue(violations.stream().anyMatch(v -> v.ghostKey().equals(gk) && v.localKey().equals(kc)
                                                     && v.levelDifference() == 2 && v.sourceRank() == 7),
                   "violation must name the coarse local + fine ghost with diff 2 and the ghost's rank");
    }

    @Test
    void detectsViolationOnPyramidKeyGhostNeighbor() {
        var local = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator());
        var forest = new Forest<PyramidKey, LongEntityID, String>();
        forest.addTree(local);
        var detector = local.getNeighborDetector();
        assertNotNull(detector, "PyramidIndex must wire a neighbor detector");

        var base = new Point3f(300.5f, 250.5f, 100.5f);
        local.insert(base, (byte) 1, "local");
        PyramidKey kc = firstAtLevel(local.getSpatialKeys(), 1);
        assertNotNull(kc, "expected a local level-1 coarse key");

        var remote = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator());
        PyramidKey ghostKey = pickGhostWithNeighborUnderCoarse(remote, detector, local, base, kc);
        assertNotNull(ghostKey, "expected a fine pyramid ghost whose face-neighbor descends from the local coarse");

        var checker = new TwoOneBalanceChecker<PyramidKey, LongEntityID, String>();
        var violations = checker.findViolations(pyrGhostLayer(ghostKey, 5), forest);

        assertFalse(violations.isEmpty(), "PyramidKey ghost must produce a balance violation (no silent skip)");
        final var gk = ghostKey;
        assertTrue(violations.stream().anyMatch(v -> v.ghostKey().equals(gk) && v.localKey().equals(kc)
                                                     && v.levelDifference() == 2),
                   "violation must name the coarse local pyramid + fine ghost with diff 2");
    }

    @Test
    void noFalsePositiveOnEmptyLocalTetree() {
        // Ghost with no local neighbors at all → no violations (guards against spurious detection).
        var local = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        var forest = new Forest<TetreeKey<?>, LongEntityID, String>();
        forest.addTree(local); // empty: nothing local to violate against

        var remote = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        remote.insert(new Point3f(10.5f, 8.5f, 3.5f), (byte) 3, "f");
        var ghostKey = remote.getSpatialKeys().iterator().next();

        var checker = new TwoOneBalanceChecker<TetreeKey<?>, LongEntityID, String>();
        var violations = checker.findViolations(tetGhostLayer(ghostKey, 1), forest);
        assertTrue(violations.isEmpty(), "no local elements → no balance violations");
    }

    /**
     * Find a level-3 ghost key whose detector face-neighbor set contains a cell descending (grandparent)
     * from the local coarse key {@code kc}. Seeds {@code remote} with fine cells inside Kc's region, then
     * uses their face neighbors (which sit outside Kc) as ghost candidates — the router, probing such a
     * candidate's neighbors, walks the inside-Kc cell's parent chain back to the local {@code kc}.
     */
    private static <K extends com.hellblazer.luciferase.lucien.SpatialKey<K>>
    K pickGhostWithNeighborUnderCoarse(
        com.hellblazer.luciferase.lucien.SpatialIndex<K, LongEntityID, String> remote,
        com.hellblazer.luciferase.lucien.neighbor.NeighborDetector<K> detector,
        com.hellblazer.luciferase.lucien.SpatialIndex<K, LongEntityID, String> local,
        Point3f base, K kc) {
        for (int i = 0; i < 40; i++) {
            remote.insert(new Point3f(base.x + i, base.y + (i % 7), base.z + (i % 5)), (byte) 3, "f" + i);
        }
        for (var inside : remote.getSpatialKeys()) {
            if (inside.getLevel() != 3 || !isGrandchildOf(inside, kc)) {
                continue;
            }
            for (var candidate : detector.findFaceNeighbors(inside)) {
                if (candidate.getLevel() != 3 || local.containsSpatialKey(candidate)) {
                    continue;
                }
                if (hasGrandparent(detector.findFaceNeighbors(candidate), kc)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static <K extends com.hellblazer.luciferase.lucien.SpatialKey<K>> boolean isGrandchildOf(
        K key, K coarse) {
        var p = key.parent();
        if (p == null) {
            return false;
        }
        var gp = p.parent();
        return gp != null && gp.equals(coarse);
    }

    @Test
    void finerCellsInsideTheGhostsOwnCellAreNotItsNeighbours() {
        var ghost = descendants(new Tet(0, 0, 0, (byte) 0, (byte) 0), 1).get(3);
        var local = tetreeOf(descendants(ghost, 3));
        var forest = new Forest<TetreeKey<?>, LongEntityID, String>();
        forest.addTree(local);

        var violations = new TwoOneBalanceChecker<TetreeKey<?>, LongEntityID, String>().findViolations(
        tetGhostLayer(ghost.tmIndex(), 2), forest);

        assertTrue(violations.isEmpty(), () -> "held by the ghost's cell, not beside it: " + violations);
    }

    /**
     * A coarse ghost beside finer local cells, and the same pairs from the other side: the finer cell's ghost beside the
     * coarse local cell. Each is a violation exactly when the two tetrahedra meet, so what one partition asks of the
     * other is what the other finds to refine.
     */
    @Test
    void tetViolationsAreTheTetrahedraThatMeetWhicheverSideIsTheGhost() {
        var levelOne = descendants(new Tet(0, 0, 0, (byte) 0, (byte) 0), 1);
        var levelThree = levelOne.stream().flatMap(t -> descendants(t, 3).stream()).toList();
        var checker = new TwoOneBalanceChecker<TetreeKey<?>, LongEntityID, String>();
        var meetingPairs = 0;
        var apartPairs = 0;

        for (var coarse : levelOne) {
            var own = descendants(coarse, 3).stream().map(Tet::tmIndex).collect(Collectors.toSet());
            var fine = levelThree.stream().filter(t -> !own.contains(t.tmIndex())).toList();
            var meeting = fine.stream()
                              .filter(t -> meet(coarse, t))
                              .map(Tet::tmIndex)
                              .collect(Collectors.<TetreeKey<?>>toSet());
            meetingPairs += meeting.size();
            apartPairs += fine.size() - meeting.size();

            var fineForest = new Forest<TetreeKey<?>, LongEntityID, String>();
            fineForest.addTree(tetreeOf(fine));
            var finer = checker.findViolations(tetGhostLayer(coarse.tmIndex(), 2), fineForest);
            assertEquals(meeting, finer.stream().map(v -> (TetreeKey<?>) v.localKey()).collect(Collectors.toSet()),
                         () -> "finer local cells beside the ghost " + coarse);

            var coarseForest = new Forest<TetreeKey<?>, LongEntityID, String>();
            coarseForest.addTree(tetreeOf(List.of(coarse)));
            var ghosts = new GhostLayer<TetreeKey<?>, LongEntityID, String>(GhostType.FACES);
            var id = 0L;
            for (var t : fine) {
                ghosts.addGhostElement(new GhostElement<>(t.tmIndex(), new LongEntityID(id++), "g",
                                                          new Point3f(0, 0, 0), 2, 0L));
            }
            var coarser = checker.findViolations(ghosts, coarseForest);
            assertEquals(meeting, coarser.stream().map(v -> (TetreeKey<?>) v.ghostKey()).collect(Collectors.toSet()),
                         () -> "the coarse local cell " + coarse + " beside each finer ghost");
        }
        assertTrue(meetingPairs > 0 && apartPairs > 0, meetingPairs + " meeting, " + apartPairs + " apart");
    }

    @Test
    void aPairIsReportedOnceThoughTwoTreesHoldItsLocalCell() {
        var coarse = descendants(new Tet(0, 0, 0, (byte) 0, (byte) 0), 1).get(0);
        var own = descendants(coarse, 3).stream().map(Tet::tmIndex).collect(Collectors.toSet());
        var fine = descendants(new Tet(0, 0, 0, (byte) 0, (byte) 0), 3).stream()
                                                                       .filter(t -> !own.contains(t.tmIndex()))
                                                                       .toList();
        var meeting = fine.stream().filter(t -> meet(coarse, t)).count();
        var forest = new Forest<TetreeKey<?>, LongEntityID, String>();
        forest.addTree(tetreeOf(fine));
        forest.addTree(tetreeOf(fine));

        var violations = new TwoOneBalanceChecker<TetreeKey<?>, LongEntityID, String>().findViolations(
        tetGhostLayer(coarse.tmIndex(), 2), forest);

        assertTrue(meeting > 0, "precondition");
        assertEquals(meeting, violations.size(), "one for each pair of cells, not one for each tree");
    }

    /** The descendants of {@code tet} at {@code level}. */
    private static List<Tet> descendants(Tet tet, int level) {
        var cells = List.of(tet);
        while (cells.get(0).l() < level) {
            cells = cells.stream().flatMap(t -> IntStream.range(0, 8).mapToObj(t::child)).toList();
        }
        return cells;
    }

    /** A tree holding one entity in each of {@code cells}, inserted at the centroid of its four corners. */
    private static Tetree<LongEntityID, String> tetreeOf(List<Tet> cells) {
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        for (var cell : cells) {
            var centroid = new Point3f();
            for (var v : cell.coordinates()) {
                centroid.add(new Point3f(v.x, v.y, v.z));
            }
            centroid.scale(0.25f);
            tree.insert(centroid, cell.l(), "c");
        }
        assertEquals(cells.stream().map(Tet::tmIndex).collect(Collectors.toSet()), tree.getSpatialKeys(),
                     "precondition: the tree holds the cells asked for");
        return tree;
    }

    /** Closed tetrahedra meet unless a face normal of one, or a cross product of an edge of each, separates them. */
    private static boolean meet(Tet one, Tet other) {
        var a = lattice(one);
        var b = lattice(other);
        var axes = new ArrayList<long[]>();
        for (var shape : List.of(a, b)) {
            for (var skip = 0; skip < 4; skip++) {
                var face = new ArrayList<long[]>(List.of(shape));
                face.remove(skip);
                axes.add(cross(minus(face.get(1), face.get(0)), minus(face.get(2), face.get(0))));
            }
        }
        for (var i = 0; i < 4; i++) {
            for (var j = i + 1; j < 4; j++) {
                for (var k = 0; k < 4; k++) {
                    for (var m = k + 1; m < 4; m++) {
                        axes.add(cross(minus(a[j], a[i]), minus(b[m], b[k])));
                    }
                }
            }
        }
        for (var axis : axes) {
            var alongA = Arrays.stream(a).mapToLong(v -> dot(axis, v)).summaryStatistics();
            var alongB = Arrays.stream(b).mapToLong(v -> dot(axis, v)).summaryStatistics();
            if (alongA.getMax() < alongB.getMin() || alongB.getMax() < alongA.getMin()) {
                return false;
            }
        }
        return true;
    }

    /** The corners in units of a level-3 cell. */
    private static long[][] lattice(Tet tet) {
        var unit = Constants.lengthAtLevel((byte) 3);
        return Arrays.stream(tet.coordinates())
                     .map(v -> new long[] { v.x / unit, v.y / unit, v.z / unit })
                     .toArray(long[][]::new);
    }

    private static long[] minus(long[] p, long[] q) {
        return new long[] { p[0] - q[0], p[1] - q[1], p[2] - q[2] };
    }

    private static long[] cross(long[] p, long[] q) {
        return new long[] { p[1] * q[2] - p[2] * q[1], p[2] * q[0] - p[0] * q[2], p[0] * q[1] - p[1] * q[0] };
    }

    private static long dot(long[] p, long[] q) {
        return p[0] * q[0] + p[1] * q[1] + p[2] * q[2];
    }

    private static <K extends com.hellblazer.luciferase.lucien.SpatialKey<K>> K firstAtLevel(
        java.util.Set<K> keys, int level) {
        for (var k : keys) {
            if (k.getLevel() == level) {
                return k;
            }
        }
        return null;
    }

    private static <K extends com.hellblazer.luciferase.lucien.SpatialKey<K>> boolean hasGrandparent(
        java.util.List<K> neighbors, K target) {
        for (var n : neighbors) {
            var p = n.parent();
            if (p == null) {
                continue;
            }
            var gp = p.parent();
            if (gp != null && gp.equals(target)) {
                return true;
            }
        }
        return false;
    }
}
