/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.pyramid;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.HybridElement;
import com.hellblazer.luciferase.lucien.balancing.TwoOneBalanceChecker;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two-to-one check over hybrid cells: a coarse ghost beside finer local cells, and the same pairs with the finer
 * cell as the ghost. Two cells are neighbours when their closed pyramids or tetrahedra meet, judged here by a
 * separating-axis test on their corners, independent of the checker's own test.
 */
class PyramidBalanceAdjacencyTest {

    @Test
    void violationsAreTheCellsThatMeetWhicheverSideIsTheGhost() {
        var root = new Pyramid(0, 0, 0, (byte) 0, Pyramid.TYPE_6);
        var levelOne = children(root);
        var levelThree = keyed(levelOne.stream()
                                       .flatMap(e -> children(e).stream())
                                       .flatMap(e -> children(e).stream())
                                       .toList());
        var checker = new TwoOneBalanceChecker<PyramidKey, LongEntityID, String>();
        var meetingPairs = 0;
        var apartPairs = 0;
        var shapes = new java.util.HashSet<String>();

        for (var coarse : keyed(levelOne).entrySet()) {
            var own = children(coarse.getValue()).stream()
                                                 .flatMap(e -> children(e).stream())
                                                 .map(PyramidBalanceAdjacencyTest::key)
                                                 .collect(Collectors.toSet());
            var fine = new LinkedHashMap<>(levelThree);
            fine.keySet().removeAll(own);
            var meeting = fine.entrySet()
                              .stream()
                              .filter(e -> meet(coarse.getValue(), e.getValue()))
                              .map(Map.Entry::getKey)
                              .collect(Collectors.toSet());
            meetingPairs += meeting.size();
            apartPairs += fine.size() - meeting.size();
            if (!meeting.isEmpty()) {
                meeting.forEach(k -> shapes.add(coarse.getValue().getClass().getSimpleName() + "/"
                                                + fine.get(k).getClass().getSimpleName()));
            }

            var finer = checker.findViolations(ghosts(Set.of(coarse.getKey())), forest(fine));
            assertEquals(meeting, finer.stream().map(v -> v.localKey()).collect(Collectors.toSet()),
                         () -> "finer local cells beside the ghost " + coarse.getValue());

            var coarser = checker.findViolations(ghosts(fine.keySet()),
                                                 forest(Map.of(coarse.getKey(), coarse.getValue())));
            assertEquals(meeting, coarser.stream().map(v -> v.ghostKey()).collect(Collectors.toSet()),
                         () -> "the coarse local cell " + coarse.getValue() + " beside each finer ghost");
        }
        assertTrue(meetingPairs > 0 && apartPairs > 0, meetingPairs + " meeting, " + apartPairs + " apart");
        assertEquals(Set.of("Pyramid/Pyramid", "Pyramid/Tet", "Tet/Pyramid", "Tet/Tet"), shapes);
    }

    private static List<HybridElement> children(HybridElement element) {
        var children = new ArrayList<HybridElement>();
        if (element instanceof Pyramid pyramid) {
            for (var i = 0; i < 10; i++) {
                children.add(pyramid.child(i));
            }
        } else {
            for (var i = 0; i < 8; i++) {
                children.add(((Tet) element).child(i));
            }
        }
        return children;
    }

    private static PyramidKey key(HybridElement element) {
        return element instanceof Pyramid pyramid ? PyramidKeyCodec.encode(pyramid)
                                                  : PyramidKeyCodec.encode((Tet) element);
    }

    private static Map<PyramidKey, HybridElement> keyed(List<HybridElement> elements) {
        var keyed = new LinkedHashMap<PyramidKey, HybridElement>();
        elements.forEach(e -> keyed.put(key(e), e));
        return keyed;
    }

    private static Point3i[] corners(HybridElement element) {
        return element instanceof Pyramid pyramid ? pyramid.coordinates() : ((Tet) element).coordinates();
    }

    /**
     * A forest of one tree holding {@code cells}. A pyramid index locates a point no deeper than the shallowest
     * tetrahedron, so the deeper ones are put in by key.
     */
    private static Forest<PyramidKey, LongEntityID, String> forest(Map<PyramidKey, HybridElement> cells) {
        var tree = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator()) {
            void hold(PyramidKey key) {
                var id = new LongEntityID(spatialIndex.size());
                var node = createNode();
                node.addEntity(id);
                spatialIndex.put(key, node);
                entityManager.createOrUpdateEntity(id, "c", new Point3f(), null);
            }
        };
        cells.keySet().forEach(tree::hold);
        var forest = new Forest<PyramidKey, LongEntityID, String>();
        forest.addTree(tree);
        return forest;
    }

    private static GhostLayer<PyramidKey, LongEntityID, String> ghosts(Set<PyramidKey> keys) {
        var layer = new GhostLayer<PyramidKey, LongEntityID, String>(GhostType.FACES);
        var id = 0L;
        for (var key : keys) {
            layer.addGhostElement(new GhostElement<>(key, new LongEntityID(id++), "g", new Point3f(), 2, 0L));
        }
        return layer;
    }

    /** Closed convex cells meet unless a face normal of one, or a cross product of an edge of each, separates them. */
    private static boolean meet(HybridElement one, HybridElement other) {
        var a = lattice(one);
        var b = lattice(other);
        var axes = new ArrayList<long[]>();
        var edges = new ArrayList<List<long[]>>();
        for (var shape : List.of(a, b)) {
            var own = new ArrayList<long[]>();
            for (var i = 0; i < shape.length; i++) {
                for (var j = i + 1; j < shape.length; j++) {
                    own.add(minus(shape[j], shape[i]));
                }
            }
            edges.add(own);
            // Every face normal is the cross product of two differences of corners
            for (var i = 0; i < own.size(); i++) {
                for (var j = i + 1; j < own.size(); j++) {
                    axes.add(cross(own.get(i), own.get(j)));
                }
            }
        }
        for (var e : edges.get(0)) {
            for (var f : edges.get(1)) {
                axes.add(cross(e, f));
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
    private static long[][] lattice(HybridElement element) {
        var unit = Constants.lengthAtLevel((byte) 3);
        return Arrays.stream(corners(element))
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
}
