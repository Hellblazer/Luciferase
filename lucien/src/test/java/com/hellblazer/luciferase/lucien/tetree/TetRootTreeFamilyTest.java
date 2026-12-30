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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Parents and families in all six root trees. The six tetrahedra of type 0-5 at level 0 fill the root cube, each level 1
 * cell lies in one of them, and the six together are the one level 0 node. The oracle for which tree a cell is in is
 * geometric: a root tetrahedron is the level 1 tetrahedron of its type at the origin, twice the size.
 *
 * @author hal.hildebrand
 */
class TetRootTreeFamilyTest {

    private static final int HALF = Constants.lengthAtLevel((byte) 1);
    private static final Tet NODE = new Tet(0, 0, 0, (byte) 0, (byte) 0);

    /**
     * There is one level 0 node, the root cube, and it is the parent of all 48 level 1 cells; below it a parent is the
     * tetrahedron that contains the cell.
     */
    @Test
    void theOneLevelZeroNodeIsTheParentOfEveryLevelOneCell() {
        var random = new Random(17);
        levelOneCells().forEach((tree, cells) -> {
            assertEquals(8, cells.size(), "level 1 cells of tree " + tree);
            for (var levelOne : cells) {
                var parent = levelOne.parent();
                assertEquals(NODE, parent, "parent of " + levelOne + " of tree " + tree);
                assertTrue(TetreeFamily.isParentOf(parent, levelOne));
                var cell = levelOne;
                for (int level = 2; level <= 10; level++) {
                    var child = cell.child(random.nextInt(8));
                    assertTrue(holds(cell, centroid(child)), child + " lies in " + cell);
                    assertEquals(cell, child.parent());
                    assertTrue(TetreeFamily.isAncestorOf(NODE, child), "the node is an ancestor of " + child);
                    cell = child;
                }
            }
        });
        var levelOne = new HashSet<Tet>();
        levelOneCells().values().forEach(levelOne::addAll);
        assertEquals(levelOne, new HashSet<>(Arrays.asList(TetreeFamily.getDescendantsAtLevel(NODE, (byte) 1))));
    }

    /** Every level 0 tetrahedron names the one node, whose key they share. */
    @Test
    void theRootTreeTetrahedraNameTheOneNode() {
        for (byte tree = 0; tree < 6; tree++) {
            var root = Tet.rootTetrahedron(tree);
            assertEquals(NODE.tmIndex(), root.tmIndex());
            for (var cell : levelOneCells().get((byte) ((tree + 1) % 6))) {
                assertTrue(TetreeFamily.isAncestorOf(root, cell) && TetreeFamily.isParentOf(root, cell),
                           root + " names the node above " + cell);
            }
        }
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

    /**
     * The common ancestor of two cells is an ancestor of both, on the tetrahedra and on their keys: the one node for
     * cells of different level 1 cells, of one tree or two, and the level 1 cell for two of its own children.
     */
    @Test
    void theCommonAncestorIsAnAncestorOfBothCells() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        var random = new Random(19);
        var cells = new ArrayList<Tet>();
        levelOneCells().values().forEach(cells::addAll);
        var wrong = new ArrayList<String>();
        for (var one : cells) {
            for (var other : cells) {
                var first = one.child(random.nextInt(8));
                var second = other.child(random.nextInt(8));
                if (first.equals(second)) {
                    continue;
                }
                var expected = one.equals(other) ? one : NODE;
                var common = TetreeFamily.findCommonAncestor(first, second);
                var key = tetree.findCommonAncestor(first.tmIndex(), second.tmIndex());
                if (!common.equals(expected) || !key.equals(expected.tmIndex()) || !TetreeFamily.isAncestorOf(common, first)
                || !TetreeFamily.isAncestorOf(common, second)) {
                    wrong.add(first + " and " + second + " gave " + common + " and key level " + key.getLevel());
                }
            }
        }
        assertEquals(0, wrong.size(), () -> wrong.size() + " wrong, first " + wrong.getFirst());
    }

    @Test
    void siblingIteratorReturnsTheOtherNodesOfTheCellsOwnTree() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 100, (byte) 10);
        var trees = levelOneCells();
        Map<Byte, Map<Tet, LongEntityID>> byTree = new LinkedHashMap<>();
        trees.forEach((tree, cells) -> cells.forEach(
        cell -> byTree.computeIfAbsent(tree, k -> new LinkedHashMap<>())
                      .put(cell, tetree.insert(centroid(cell), (byte) 1, "e"))));
        trees.forEach((tree, cells) -> {
            var input = cells.iterator().next();
            var found = new ArrayList<LongEntityID>();
            tetree.siblingIterator(input.tmIndex()).forEachRemaining(node -> found.addAll(node.getEntityIds()));
            var others = new HashSet<>(byTree.get(tree).values());
            others.remove(byTree.get(tree).get(input));
            assertEquals(7, found.size(), "the seven siblings of tree " + tree);
            assertEquals(others, new HashSet<>(found), "only the others of tree " + tree);
        });
    }

    /** A node is not its own sibling, however its key was come by. */
    @Test
    void findSiblingsLeavesOutAnEqualKeyThatIsAnotherInstance() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 100, (byte) 10);
        var cells = levelOneCells().get((byte) 3);
        cells.forEach(cell -> tetree.insert(centroid(cell), (byte) 1, "e"));
        var balancer = (TetreeBalancer<LongEntityID>) tetree.createTreeBalancer();
        var key = cells.iterator().next().tmIndex();
        var copy = TetreeKey.create(key.getLevel(), key.getLowBits(), key.getHighBits());

        var siblings = balancer.findSiblings(copy);

        assertEquals(7, siblings.size(), "the other seven of tree 3");
        assertFalse(siblings.contains(key), "not the node itself");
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

    /**
     * A tet rooted hybrid tetrahedron (minimum tet level 0) may be in any of the six root trees, and its parent is the
     * same one level 0 node.
     */
    @Test
    void theOneNodeIsTheParentOfTetRootedHybridCellsToo() {
        for (byte type = 0; type < 6; type++) {
            var tree = Tet.rootTetrahedron(type).withMinTetLevel((byte) 0);
            assertEquals(type, tree.type());
            assertEquals(0, tree.minTetLevel());
            assertEquals(type, tree.withMinTetLevel((byte) -1).type());
            for (int child = 0; child < 8; child++) {
                var cell = tree.child(child).withMinTetLevel((byte) 0);
                var parent = cell.parent();
                assertEquals(NODE, parent, "parent of " + cell);
                assertEquals(0, parent.minTetLevel(), "the parent stays tet rooted");
            }
        }
        var tets = 0;
        var root = new Tet(0, 0, 0, (byte) 0, (byte) 0, (byte) 0);
        for (int child = 0; child < 8; child++) {
            for (int face = 0; face < 4; face++) {
                var neighbor = root.child(child).withMinTetLevel((byte) 0).faceNeighborElement(face);
                if (neighbor != null && neighbor.element() instanceof Tet tet) {
                    assertEquals(NODE, tet.parent(), "parent of " + tet);
                    tets++;
                }
            }
        }
        assertTrue(tets > 0, "some face neighbour is a tetrahedron");
    }


    /**
     * A root tree's tetrahedron is not a node: the level 0 node is the whole root cube, which has no face neighbour.
     */
    @Test
    void aRootTreeTetrahedronHasNoFaceNeighbor() {
        for (byte type = 0; type < 6; type++) {
            for (int face = 0; face < 4; face++) {
                assertNull(Tet.rootTetrahedron(type).faceNeighbor(face), "type " + type + " face " + face);
            }
        }
    }
}
