// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.balancing.TreeBalancer;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Parents and families in all six root trees. The six tetrahedra of type 0-5 at level 0 fill the root cube; a cell's
 * parent at level 0 is the one of its own tree. The oracle is the refinement that made the cell, checked against the
 * cell's vertices.
 *
 * @author hal.hildebrand
 */
class TetRootTreeFamilyTest {

    @Test
    void theParentOfEveryCellIsTheCellThatWasRefinedToMakeIt() {
        var random = new Random(17);
        var wrong = new ArrayList<String>();
        for (byte tree = 0; tree < 6; tree++) {
            for (int path = 0; path < 50; path++) {
                var cell = root(tree);
                for (int level = 1; level <= 10; level++) {
                    var child = cell.child(random.nextInt(8));
                    assertTrue(holds(cell, centroid(child)), child + " lies in " + cell);
                    if (!child.parent().equals(cell)) {
                        wrong.add("tree " + tree + " " + child + " parent " + child.parent() + " not " + cell);
                    }
                    cell = child;
                }
            }
        }
        assertEquals(0, wrong.size(), () -> wrong.size() + " wrong, first " + wrong.getFirst());
    }

    @Test
    void theFamilyOfALevelOneCellIsInItsOwnTree() {
        for (byte tree = 0; tree < 6; tree++) {
            var root = root(tree);
            var children = new Tet[8];
            for (int i = 0; i < 8; i++) {
                children[i] = root.child(i);
            }
            for (int i = 0; i < 8; i++) {
                assertArrayEquals(children, TetreeFamily.getSiblings(children[i]), "siblings in tree " + tree);
                assertEquals(i, TetreeFamily.getChildIndex(children[i]), "child index in tree " + tree);
                assertTrue(TetreeFamily.isParentOf(root, children[i]));
                assertEquals(tree == 0, TetreeFamily.isParentOf(root((byte) 0), children[i]));
            }
            assertTrue(TetreeFamily.isFamily(children));
        }
    }

    /** Cells of different root trees meet only in the root cube, which the type 0 root stands for. */
    @Test
    void theCommonAncestorOfTwoTreesIsTheRoot() {
        for (byte tree = 1; tree < 6; tree++) {
            var here = root(tree).child(2).child(5);
            var there = root((byte) 0).child(1);
            assertEquals(root((byte) 0), TetreeFamily.findCommonAncestor(here, there));
            assertEquals(root(tree), TetreeFamily.findCommonAncestor(here, root(tree).child(0)));
            assertFalse(TetreeFamily.isAncestorOf(root((byte) 0), here));
        }
    }

    @Test
    void siblingIteratorReturnsTheNodesOfTheCellsOwnTree() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 100, (byte) 10);
        Map<Byte, Set<LongEntityID>> byTree = new LinkedHashMap<>();
        for (byte tree = 0; tree < 6; tree++) {
            for (int i = 0; i < 8; i++) {
                byTree.computeIfAbsent(tree, k -> new HashSet<>())
                      .add(tetree.insert(centroid(root(tree).child(i)), (byte) 1, "e"));
            }
        }
        for (byte tree = 0; tree < 6; tree++) {
            var found = new HashSet<LongEntityID>();
            tetree.siblingIterator(root(tree).child(3).tmIndex())
                  .forEachRemaining(node -> found.addAll(node.getEntityIds()));
            var own = byTree.get(tree);
            assertTrue(own.containsAll(found), "only tree " + tree);
            assertTrue(found.size() >= 7, "the seven siblings of tree " + tree + ", found " + found.size());
        }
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
        var rootKey = root((byte) 0).tmIndex();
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

    private static Tet root(byte type) {
        return Tet.rootTetrahedron(type);
    }

    private static Point3f centroid(Tet tet) {
        var v = tet.coordinates();
        return new Point3f((v[0].x + v[1].x + v[2].x + v[3].x) / 4f, (v[0].y + v[1].y + v[2].y + v[3].y) / 4f,
                           (v[0].z + v[1].z + v[2].z + v[3].z) / 4f);
    }

    /** Barycentric containment from the four vertices. */
    private static boolean holds(Tet tet, Point3f p) {
        var v = tet.coordinates();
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
