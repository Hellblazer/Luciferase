// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.balancing.TreeBalancer;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Parents and families in all six root trees. The six tetrahedra of type 0-5 at level 0 fill the root cube, and each
 * level 1 cell lies in one of them. The oracle is geometric: a root tetrahedron is the level 1 tetrahedron of its type
 * at the origin, twice the size.
 *
 * @author hal.hildebrand
 */
class TetRootTreeFamilyTest {

    private static final int HALF = Constants.lengthAtLevel((byte) 1);

    @Test
    void theParentOfEveryCellContainsIt() {
        var random = new Random(17);
        var wrong = new ArrayList<String>();
        var trees = levelOneCells();
        for (var tree : trees.entrySet()) {
            assertEquals(8, tree.getValue().size(), "level 1 cells of tree " + tree.getKey());
            for (var levelOne : tree.getValue()) {
                var parent = levelOne.parent();
                if (parent.l() != 0 || parent.type() != tree.getKey() || !holds(parent, centroid(levelOne))) {
                    wrong.add(levelOne + " of tree " + tree.getKey() + " has parent " + parent);
                }
                var cell = levelOne;
                for (int level = 2; level <= 10; level++) {
                    var child = cell.child(random.nextInt(8));
                    assertTrue(holds(cell, centroid(child)), child + " lies in " + cell);
                    assertEquals(cell, child.parent());
                    cell = child;
                }
            }
        }
        assertEquals(0, wrong.size(), () -> wrong.size() + " wrong, first " + wrong.getFirst());
    }

    @Test
    void theFamilyOfALevelOneCellIsInItsOwnTree() {
        levelOneCells().forEach((tree, cells) -> {
            var indexes = new HashSet<Integer>();
            for (var cell : cells) {
                assertEquals(cells, new HashSet<>(Arrays.asList(TetreeFamily.getSiblings(cell))),
                             "siblings in tree " + tree);
                indexes.add(TetreeFamily.getChildIndex(cell));
            }
            assertEquals(Set.of(0, 1, 2, 3, 4, 5, 6, 7), indexes, "child indexes in tree " + tree);
            assertTrue(TetreeFamily.isFamily(cells.toArray(new Tet[0])));
        });
    }

    /** Cells of different root trees meet only in the root cube, which the type 0 root stands for. */
    @Test
    void theCommonAncestorHoldsBothCells() {
        var trees = levelOneCells();
        var cube = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        trees.forEach((tree, cells) -> {
            var first = cells.iterator().next().child(2);
            var second = cells.stream().skip(1).findFirst().orElseThrow();
            var common = TetreeFamily.findCommonAncestor(first, second);
            assertEquals(0, common.l());
            assertTrue(holds(common, centroid(first)) && holds(common, centroid(second)),
                       common + " holds " + first + " and " + second);
            if (tree != 0) {
                var there = trees.get((byte) 0).iterator().next();
                assertEquals(cube, TetreeFamily.findCommonAncestor(first, there));
                assertFalse(TetreeFamily.isAncestorOf(cube, first));
            }
        });
    }

    @Test
    void siblingIteratorReturnsTheNodesOfTheCellsOwnTree() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 100, (byte) 10);
        var trees = levelOneCells();
        Map<Byte, Set<LongEntityID>> byTree = new LinkedHashMap<>();
        trees.forEach((tree, cells) -> cells.forEach(
        cell -> byTree.computeIfAbsent(tree, k -> new HashSet<>())
                      .add(tetree.insert(centroid(cell), (byte) 1, "e"))));
        trees.forEach((tree, cells) -> {
            var found = new HashSet<LongEntityID>();
            tetree.siblingIterator(cells.iterator().next().tmIndex())
                  .forEachRemaining(node -> found.addAll(node.getEntityIds()));
            var own = byTree.get(tree);
            assertTrue(own.containsAll(found), "only tree " + tree);
            assertTrue(found.size() >= 7, "the seven siblings of tree " + tree + ", found " + found.size());
        });
    }

    /** The one level-0 node holds entities of all six trees; splitting it must file every one of them. */
    @Test
    void splittingTheRootNodeKeepsTheEntitiesOfEveryTree() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 1000, (byte) 10);
        var random = new Random(23);
        Map<LongEntityID, Point3f> entities = new LinkedHashMap<>();
        for (int i = 0; i < 300; i++) {
            var p = new Point3f(random.nextFloat() * 2_000_000, random.nextFloat() * 2_000_000,
                                random.nextFloat() * 2_000_000);
            entities.put(tetree.insert(p, (byte) 0, "e"), p);
        }
        var rootKey = new Tet(0, 0, 0, (byte) 0, (byte) 0).tmIndex();
        TreeBalancer<TetreeKey<? extends TetreeKey<?>>, LongEntityID> balancer = tetree.createTreeBalancer();

        var children = balancer.splitNode(rootKey, (byte) 0);

        assertFalse(children.isEmpty());
        var lost = new ArrayList<Point3f>();
        entities.forEach((id, p) -> {
            var locations = tetree.getEntityManager().getEntityLocations(id);
            if (locations.size() != 1 || !holds(Tet.tetrahedron(locations.iterator().next()), p)) {
                lost.add(p);
            }
        });
        assertEquals(0, lost.size(), () -> lost.size() + " entities lost, first " + lost.getFirst());
    }

    /** The 48 level 1 cells, by the root tree whose tetrahedron holds them. */
    private static Map<Byte, Set<Tet>> levelOneCells() {
        var trees = new LinkedHashMap<Byte, Set<Tet>>();
        for (int anchor = 0; anchor < 8; anchor++) {
            for (byte type = 0; type < 6; type++) {
                var cell = new Tet((anchor & 1) * HALF, (anchor >> 1 & 1) * HALF, (anchor >> 2 & 1) * HALF, (byte) 1,
                                   type);
                var holders = new ArrayList<Byte>();
                for (byte tree = 0; tree < 6; tree++) {
                    if (holds(rootCorners(tree), centroid(cell))) {
                        holders.add(tree);
                    }
                }
                assertEquals(1, holders.size(), cell + " lies in one root tetrahedron, found " + holders);
                trees.computeIfAbsent(holders.getFirst(), k -> new HashSet<>()).add(cell);
            }
        }
        return trees;
    }

    private static Point3i[] rootCorners(byte type) {
        var corners = new Tet(0, 0, 0, (byte) 1, type).coordinates();
        var root = new Point3i[4];
        for (int i = 0; i < 4; i++) {
            root[i] = new Point3i(2 * corners[i].x, 2 * corners[i].y, 2 * corners[i].z);
        }
        return root;
    }

    private static Point3f centroid(Tet tet) {
        var v = tet.coordinates();
        return new Point3f((v[0].x + v[1].x + v[2].x + v[3].x) / 4f, (v[0].y + v[1].y + v[2].y + v[3].y) / 4f,
                           (v[0].z + v[1].z + v[2].z + v[3].z) / 4f);
    }

    /** Barycentric containment from the four vertices. */
    private static boolean holds(Tet tet, Point3f p) {
        return holds(tet.coordinates(), p);
    }

    private static boolean holds(Point3i[] v, Point3f p) {
        var whole = determinant(v[0], v[1], v[2], v[3]);
        var q = new double[] { p.x, p.y, p.z };
        for (int i = 0; i < 4; i++) {
            var corners = new double[4][];
            for (int k = 0; k < 4; k++) {
                corners[k] = k == i ? q : new double[] { v[k].x, v[k].y, v[k].z };
            }
            if (determinant(corners) * whole < -1e-6 * whole * whole) {
                return false;
            }
        }
        return true;
    }

    private static double determinant(Point3i a, Point3i b, Point3i c, Point3i d) {
        return determinant(new double[][] { { a.x, a.y, a.z }, { b.x, b.y, b.z }, { c.x, c.y, c.z },
                                            { d.x, d.y, d.z } });
    }

    private static double determinant(double[][] p) {
        double ax = p[1][0] - p[0][0], ay = p[1][1] - p[0][1], az = p[1][2] - p[0][2];
        double bx = p[2][0] - p[0][0], by = p[2][1] - p[0][1], bz = p[2][2] - p[0][2];
        double cx = p[3][0] - p[0][0], cy = p[3][1] - p[0][1], cz = p[3][2] - p[0][2];
        return ax * (by * cz - bz * cy) - ay * (bx * cz - bz * cx) + az * (bx * cy - by * cx);
    }
}
