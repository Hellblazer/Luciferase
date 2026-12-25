// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.BulkOperationConfig;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.cull.CullGeometry;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The descent behind Tetree's ray traversal reports what a scan of every node reports, in the same order. The two scans
 * here are the oracles: they test each node of the index, as the traversal did before it descended.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class TetreeRayDescentTest {

    private static final int DOMAIN = Constants.lengthAtLevel((byte) 0);

    enum Build {
        INCREMENTAL, BULK, DEFERRED, STACK, SPANNING
    }

    private record Reached(TetreeKey<? extends TetreeKey<?>> key, float distance) {
    }

    /** The scan of {@link TetreeSFCRayTraversal#traverseRay}: every node whose cell the ray meets. */
    private static List<TetreeKey<? extends TetreeKey<?>>> scanCells(Tetree<LongEntityID, String> tree, Ray3D ray) {
        var hits = new ArrayList<Reached>();
        for (var key : tree.getSortedSpatialIndices()) {
            if (tree.doesRayIntersectNode(key, ray)) {
                hits.add(new Reached(key, tree.getRayNodeIntersectionDistance(key, ray)));
            }
        }
        return nearestFirst(hits);
    }

    /** The scan of the ray queries: the nearer of the node's cell and the union of its entities' bounds. */
    private static List<TetreeKey<? extends TetreeKey<?>>> scanReach(Tetree<LongEntityID, String> tree, Ray3D ray) {
        var hits = new ArrayList<Reached>();
        for (var entry : tree.getSpatialIndex().entrySet()) {
            var distance = tree.getRayNodeIntersectionDistance(entry.getKey(), ray);
            var union = entry.getValue().boundsUnion(tree::getEntityBounds);
            if (union != null) {
                distance = Math.min(distance, CullGeometry.rayEntry(ray, union.getMinX(), union.getMinY(),
                                                                    union.getMinZ(), union.getMaxX(),
                                                                    union.getMaxY(), union.getMaxZ()));
            }
            if (distance < Float.MAX_VALUE && distance <= ray.maxDistance()) {
                hits.add(new Reached(entry.getKey(), distance));
            }
        }
        return nearestFirst(hits);
    }

    /** A stable sort of hits listed in key order: ties stay in key order. */
    private static List<TetreeKey<? extends TetreeKey<?>>> nearestFirst(List<Reached> hits) {
        hits.sort((a, b) -> Float.compare(a.distance(), b.distance()));
        var keys = new ArrayList<TetreeKey<? extends TetreeKey<?>>>(hits.size());
        hits.forEach(h -> keys.add(h.key()));
        return keys;
    }

    private static Tet randomCell(Random random, int level) {
        var cell = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        var children = Tetree.childCells(cell);
        cell = children.get(random.nextInt(children.size()));
        while (cell.l() < level) {
            cell = cell.child(random.nextInt(8));
        }
        return cell;
    }

    private static boolean within(TetreeKey<? extends TetreeKey<?>> key, TetreeKey<? extends TetreeKey<?>> ancestor) {
        return key.compareTo(ancestor.firstDescendantAtLevel(key.getLevel())) >= 0
        && key.compareTo(ancestor.lastDescendantAtLevel(key.getLevel())) <= 0;
    }

    /**
     * What the descent's emptiness test rests on: on one level, the keys of the cells below a cell are those between its
     * first and last descendant key, and no others.
     */
    @Test
    void theKeysBelowACellAreOneRangeOnEachLevel() {
        var random = new Random(7);
        for (int i = 0; i < 2000; i++) {
            var cell = randomCell(random, 1 + random.nextInt(8));
            var below = cell;
            var path = new ArrayList<Tet>();
            path.add(cell);
            var level = cell.l() + 1 + random.nextInt(21 - cell.l());
            while (below.l() < level) {
                below = below.child(random.nextInt(8));
                path.add(below);
            }
            var key = below.tmIndex();
            for (var ancestor : path) {
                assertTrue(within(key, ancestor.tmIndex()), () -> key + " is not below " + ancestor);
            }
            var other = randomCell(random, cell.l());
            if (!other.tmIndex().equals(cell.tmIndex())) {
                var found = below;
                assertTrue(!within(key, other.tmIndex()), () -> found + " is not below " + other);
            }
        }
    }

    /** The bound the descent prunes by: a ray that meets a node's cell meets every cell above it, no later. */
    @Test
    void theSubtreeBoundCoversEveryCellBelow() {
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        var random = new Random(11);
        var met = 0;
        for (int i = 0; i < 4000; i++) {
            var path = new ArrayList<Tet>();
            var cells = Tetree.childCells(new Tet(0, 0, 0, (byte) 0, (byte) 0));
            var cell = cells.get(random.nextInt(cells.size()));
            path.add(cell);
            var level = 2 + random.nextInt(20);
            while (cell.l() < level) {
                cell = cell.child(random.nextInt(8));
                path.add(cell);
            }
            var node = cell.tmIndex();
            var corners = cell.coordinates();
            for (int r = 0; r < 100; r++) {
                var ray = grazing(corners, random);
                var entry = tree.getRayNodeIntersectionDistance(node, ray);
                if (entry == Float.MAX_VALUE) {
                    continue;
                }
                met++;
                for (var above : path) {
                    var bound = tree.getRaySubtreeEntryDistance(above, ray);
                    var deepest = cell;
                    assertTrue(bound <= entry,
                               () -> ray + " meets " + deepest + " at " + entry + " but " + above + " at " + bound);
                }
            }
        }
        assertTrue(met > 50_000, "rays met the cells: " + met);
    }

    /** A ray that passes within a few times the growth of a corner of the cell, or along one of its edges. */
    private static Ray3D grazing(Point3i[] corners, Random random) {
        var at = corners[random.nextInt(4)];
        var ulps = 4 * Math.ulp((float) Math.max(at.x, Math.max(at.y, at.z)));
        var reach = 2.5f * (CullGeometry.POINT_HIT_RADIUS + ulps);
        var near = new Point3f(at.x + (random.nextFloat() - 0.5f) * 2 * reach,
                               at.y + (random.nextFloat() - 0.5f) * 2 * reach,
                               at.z + (random.nextFloat() - 0.5f) * 2 * reach);
        var direction = new Vector3f();
        switch (random.nextInt(4)) {
            case 0 -> {
                var other = corners[random.nextInt(4)];
                direction.set(other.x - at.x, other.y - at.y, other.z - at.z);
            }
            case 1 -> direction.set(random.nextInt(3) - 1, random.nextInt(3) - 1, random.nextInt(3) - 1);
            default -> direction.set(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f, random.nextFloat() - 0.5f);
        }
        if (direction.lengthSquared() == 0) {
            direction.set(1, 0, 0);
        }
        direction.normalize();
        var back = random.nextBoolean() ? 0 : random.nextFloat() * 8 * reach;
        return new Ray3D(new Point3f(near.x - back * direction.x, near.y - back * direction.y,
                                     near.z - back * direction.z), direction);
    }

    /**
     * A tree of clustered points: the clusters are at sizes from the whole domain down to a few units, so the nodes are
     * on many levels. One in {@code boxEvery} entities has bounds, many reaching far out of its cell; 0 for none.
     */
    private static Tetree<LongEntityID, String> build(Build build, int boxEvery, Random random) {
        var ids = new SequentialLongIDGenerator();
        var tree = build == Build.SPANNING ? new Tetree<LongEntityID, String>(ids, 4, (byte) 21,
                                                                              EntitySpanningPolicy.withSpanning())
                                           : new Tetree<LongEntityID, String>(ids, 4, (byte) 21);
        var clusters = new float[][] { { 0, DOMAIN * 0.9f }, { DOMAIN * 0.5f, 5000 }, { DOMAIN - 600, 500 },
                                       { 1000, 40 } };
        var positions = new ArrayList<Point3f>();
        var contents = new ArrayList<String>();
        for (int i = 0; i < 400; i++) {
            var cluster = clusters[random.nextInt(clusters.length)];
            positions.add(new Point3f(cluster[0] + random.nextFloat() * cluster[1],
                                      cluster[0] + random.nextFloat() * cluster[1],
                                      cluster[0] + random.nextFloat() * cluster[1]));
            contents.add("e" + i);
        }
        var level = (byte) (build == Build.SPANNING ? 6 : 12 + random.nextInt(8));
        switch (build) {
            case INCREMENTAL, SPANNING -> {
                for (int i = 0; i < positions.size(); i++) {
                    // a few at coarse levels: nodes above other nodes
                    tree.insert(positions.get(i), i % 40 == 0 ? (byte) (i / 40 % 6) : level, contents.get(i));
                }
            }
            case BULK -> {
                tree.configureBulkOperations(BulkOperationConfig.highPerformance());
                tree.insertBatch(positions, contents, level);
            }
            case DEFERRED -> {
                tree.enableBulkLoading();
                for (int i = 0; i < positions.size(); i++) {
                    tree.insert(positions.get(i), level, contents.get(i));
                }
                tree.finalizeBulkLoading();
            }
            case STACK -> tree.buildTreeStackBased(positions, contents, (byte) 3);
        }
        if (boxEvery > 0) {
            for (int i = 0; i < positions.size(); i += boxEvery) {
                var at = positions.get(i);
                var half = random.nextInt(8) == 0 ? 200_000f : 1 + random.nextFloat() * 500;
                if (build == Build.SPANNING) {
                    half = Math.min(half, 40_000);
                }
                var bounds = new EntityBounds(
                new Point3f(Math.max(0, at.x - half), Math.max(0, at.y - half), Math.max(0, at.z - half)),
                new Point3f(at.x + half, at.y + half, at.z + half));
                tree.insert(new LongEntityID(10_000 + i), at, level, "box" + i, bounds);
            }
        }
        // removals leave holes: nodes whose ancestors and siblings are gone
        for (var id : new ArrayList<>(tree.getEntitiesWithPositions().keySet())) {
            if (random.nextInt(5) == 0) {
                tree.removeEntity(id);
            }
        }
        return tree;
    }

    /** A ray of one of the kinds that matter: through or past a node, axis aligned, from inside, or a miss. */
    private static Ray3D ray(List<TetreeKey<? extends TetreeKey<?>>> keys, Random random) {
        var cell = Tet.tetrahedron(keys.get(random.nextInt(keys.size())));
        var corners = cell.coordinates();
        var anywhere = new Point3f(random.nextFloat() * DOMAIN * 1.4f - DOMAIN * 0.2f,
                                   random.nextFloat() * DOMAIN * 1.4f - DOMAIN * 0.2f,
                                   random.nextFloat() * DOMAIN * 1.4f - DOMAIN * 0.2f);
        var target = new Point3f();
        for (var corner : corners) {
            var weight = 0.25f;
            target.x += weight * corner.x;
            target.y += weight * corner.y;
            target.z += weight * corner.z;
        }
        var axis = new Vector3f();
        var component = random.nextInt(3);
        var sign = random.nextBoolean() ? 1 : -1;
        axis.set(component == 0 ? sign : 0, component == 1 ? sign : 0, component == 2 ? sign : 0);
        return switch (random.nextInt(7)) {
            case 0 -> grazing(corners, random);
            case 1 -> Ray3D.fromPointsUnbounded(anywhere, target);
            case 2 -> Ray3D.fromPoints(anywhere, target);
            case 3 -> new Ray3D(new Point3f(target.x - sign * 3000 * axis.x * axis.x,
                                            target.y - sign * 3000 * axis.y * axis.y,
                                            target.z - sign * 3000 * axis.z * axis.z), axis);
            case 4 -> new Ray3D(target, new Vector3f(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f,
                                                     random.nextFloat() - 0.5f));
            // from outside the domain, heading away: meets nothing but boxes reaching past the domain
            case 5 -> new Ray3D(new Point3f(-DOMAIN, -DOMAIN, -DOMAIN), new Vector3f(-1, -0.5f, -0.25f));
            default -> new Ray3D(anywhere, new Vector3f(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f,
                                                        random.nextFloat() - 0.5f), 1 + random.nextFloat() * DOMAIN);
        };
    }

    @ParameterizedTest
    @EnumSource(Build.class)
    void theDescentReportsWhatAScanReportsInTheSameOrder(Build build) {
        var rays = 0;
        var hits = 0L;
        var levels = 0;
        // no boxes, a few (their nodes are found from them), and mostly boxes (every node is a candidate)
        for (var boxEvery : new int[] { 0, 37, 1 }) {
            var random = new Random(build.ordinal() * 100L + boxEvery);
            var tree = build(build, boxEvery, random);
            var keys = new ArrayList<>(tree.getSortedSpatialIndices());
            levels = Math.max(levels, TetreeKey.occupiedLevels(tree.getSortedSpatialIndices()).size());
            var traversal = new TetreeSFCRayTraversal<>(tree);
            for (int r = 0; r < 400; r++) {
                var ray = ray(keys, random);
                var cells = scanCells(tree, ray);
                assertEquals(cells, traversal.traverseRay(ray).toList(), () -> "cells, boxes " + boxEvery + ": " + ray);
                var reach = scanReach(tree, ray);
                assertEquals(reach, tree.getRayTraversalOrder(ray).toList(),
                             () -> "reach, boxes " + boxEvery + ": " + ray);
                rays++;
                hits += reach.size();
            }
        }
        assertEquals(1200, rays);
        assertTrue(hits > 5_000, "rays met nodes: " + hits);
        var found = levels;
        assertTrue(found > 1 || build == Build.SPANNING, "levels with nodes: " + found);
    }

    /** The level 0 node holds entities anywhere in the root cube; it is found beside the nodes below it. */
    @Test
    void theRootNodeIsFoundBesideDeeperNodes() {
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 4, (byte) 21);
        tree.insert(new Point3f(100, 200, 300), (byte) 0, "root");
        tree.insert(new Point3f(9000, 9000, 9000), (byte) 15, "deep");
        var ray = new Ray3D(new Point3f(DOMAIN - 10, 5, DOMAIN - 10), new Vector3f(1, 0, 0));

        var order = tree.getRayTraversalOrder(ray).toList();

        assertEquals(List.of(TetreeKey.getRoot()), order);
        assertEquals(scanReach(tree, ray), order);
    }

    /** A node with no node above it: the descent must not stop at a cell that is not itself a node. */
    @Test
    void aDeepNodeWithNoNodeAboveItIsFound() {
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        var at = new Point3f(700_000.5f, 300_000.5f, 1_500_000.5f);
        tree.insert(at, (byte) 20, "alone");
        assertEquals(1, tree.nodeCount());
        var ray = Ray3D.fromPointsUnbounded(new Point3f(5, 5, 5), at);

        assertEquals(1, tree.getRayTraversalOrder(ray).count());
        assertEquals(1, new TetreeSFCRayTraversal<>(tree).traverseRay(ray).count());
    }

    /** A node holding a box is found from the box and may be met by the descent too: it is tested once. */
    @Test
    void noNodeIsTestedTwice() {
        var tested = new ArrayList<TetreeKey<? extends TetreeKey<?>>>();
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 4, (byte) 21) {
            @Override
            protected float getRayNodeIntersectionDistance(TetreeKey<? extends TetreeKey<?>> nodeIndex, Ray3D ray) {
                tested.add(nodeIndex);
                return super.getRayNodeIntersectionDistance(nodeIndex, ray);
            }
        };
        var at = new Point3f(9000, 9000, 9000);
        tree.insert(new LongEntityID(1), at, (byte) 15, "box",
                    new EntityBounds(new Point3f(8000, 8000, 8000), new Point3f(10_000, 10_000, 10_000)));
        for (int i = 2; i < 200; i++) {
            tree.insert(new Point3f(9000 + 100 * i, 9000, 9000), (byte) 15, "point" + i);
        }

        assertTrue(tree.getRayTraversalOrder(Ray3D.fromPointsUnbounded(new Point3f(0, 0, 0), at)).count() > 0);

        assertTrue(!tested.isEmpty());
        assertEquals(new java.util.HashSet<>(tested).size(), tested.size(), "nodes tested: " + tested);
    }

    /** Counts the ray tests the traversal makes: those of nodes and those of the cells it decides whether to enter. */
    private static final class Counting extends Tetree<LongEntityID, String> {
        private int tests;

        Counting() {
            super(new SequentialLongIDGenerator(), 4, (byte) 21);
        }

        @Override
        protected float getRayNodeIntersectionDistance(TetreeKey<? extends TetreeKey<?>> nodeIndex, Ray3D ray) {
            tests++;
            return super.getRayNodeIntersectionDistance(nodeIndex, ray);
        }

        @Override
        float getRaySubtreeEntryDistance(Tet cell, Ray3D ray) {
            tests++;
            return super.getRaySubtreeEntryDistance(cell, ray);
        }
    }

    @Test
    void aRayThatMeetsFewNodesIsTestedAgainstFewOfThem() {
        var tree = new Counting();
        var random = new Random(3);
        var last = new Point3f();
        for (int i = 0; i < 40_000; i++) {
            last = new Point3f(random.nextFloat() * DOMAIN, random.nextFloat() * DOMAIN, random.nextFloat() * DOMAIN);
            tree.insert(last, (byte) 10, "e" + i);
        }
        var nodes = tree.nodeCount();
        assertTrue(nodes > 10_000, "a large tree: " + nodes);
        // along x, through the node of one entity
        var ray = new Ray3D(new Point3f(0, last.y, last.z), new Vector3f(1, 0, 0));

        tree.tests = 0;
        var met = tree.getRayTraversalOrder(ray).count();
        var tests = tree.tests;

        assertTrue(met > 0 && met < nodes / 50, "the ray meets few: " + met);
        System.out.println("descent: " + tests + " ray tests, " + nodes + " nodes, " + met + " met");
        assertTrue(tests < nodes / 10, tests + " ray tests for " + nodes + " nodes, " + met + " met");

        tree.tests = 0;
        var away = new Ray3D(new Point3f(-10, -10, -10), new Vector3f(-1, -1, -1));
        assertEquals(0, tree.getRayTraversalOrder(away).count());
        assertEquals(48, tree.tests, "a ray that misses the domain is tested against the level 1 cells alone");
    }
}
