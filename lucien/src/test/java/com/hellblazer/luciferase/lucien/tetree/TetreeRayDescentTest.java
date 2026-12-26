// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.BulkOperationConfig;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.collision.SphereShape;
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
import java.util.HashSet;
import java.util.List;
import java.util.NavigableSet;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    /**
     * Two ordering slacks cover every cell below a cell, at depths up to 21, and one does not: the grown region of a
     * cell pokes out of that of a cell holding it at a sharp corner. See CullGeometry.rayEntry.
     */
    @Test
    void theSubtreeBoundNeedsTwoSlacksAndNoMore() {
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator());
        var random = new Random(13);
        var met = 0;
        var shortWithOne = 0;
        var deepest = 0;
        for (int i = 0; i < 4000; i++) {
            var path = new ArrayList<Tet>();
            var cells = Tetree.childCells(new Tet(0, 0, 0, (byte) 0, (byte) 0));
            var cell = cells.get(random.nextInt(cells.size()));
            path.add(cell);
            var level = 14 + random.nextInt(8);
            while (cell.l() < level) {
                cell = cell.child(random.nextInt(8));
                path.add(cell);
            }
            deepest = Math.max(deepest, cell.l());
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
                    var below = cell;
                    assertTrue(bound(above, ray, 2) <= entry,
                               () -> ray + " meets " + below + " at " + entry + " but two slacks miss it in " + above);
                    if (bound(above, ray, 1) > entry) {
                        shortWithOne++;
                    }
                }
            }
        }
        assertEquals(21, deepest);
        assertTrue(met > 50_000, "rays met the cells: " + met);
        assertTrue(shortWithOne > 0, "one slack covered every cell, so this test tells nothing");
        var ray = new Ray3D(new Point3f(1, 2, 3), new Vector3f(1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> bound(new Tet(0, 0, 0, (byte) 0, (byte) 0), ray, 0));
    }

    /** The entry into the cell's grown region, its ordering planes moved out by {@code slacks} slacks. */
    private static float bound(Tet cell, Ray3D ray, int slacks) {
        var edge = cell.length();
        return CullGeometry.rayEntry(ray, cell.x(), cell.y(), cell.z(), cell.x() + edge, cell.y() + edge,
                                     cell.z() + edge, Tetree.TYPE_ORDER[cell.type()], slacks);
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
     * on many levels, levels 20 and 21 among them. One in {@code boxEvery} entities is inserted with bounds, many
     * reaching far out of its cell, and some are given bounds or a shape after insertion; 0 for none.
     */
    private static Limited build(Build build, int boxEvery, Random random) {
        var tree = build == Build.SPANNING ? new Limited(EntitySpanningPolicy.withSpanning()) : new Limited();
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
        for (int i = 0; i < 40; i++) {
            var at = positions.get(random.nextInt(positions.size()));
            tree.insert(new Point3f(at.x + random.nextFloat() * 8, at.y + random.nextFloat() * 8,
                                    at.z + random.nextFloat() * 8), (byte) (20 + i % 2), "deep" + i);
        }
        if (boxEvery > 0) {
            var placed = new ArrayList<>(tree.getEntitiesWithPositions().entrySet());
            placed.sort((a, b) -> Long.compare(a.getKey().getValue(), b.getKey().getValue()));
            for (int i = 3; i < placed.size(); i += 29) {
                var id = placed.get(i).getKey();
                var at = placed.get(i).getValue();
                var half = 1 + random.nextFloat() * 2000;
                if (i % 2 == 0) {
                    tree.getEntityManager().setEntityCollisionShape(id, new SphereShape(at, half));
                } else {
                    tree.getEntityManager().setEntityBounds(id, new EntityBounds(
                    new Point3f(Math.max(0, at.x - half), Math.max(0, at.y - half), Math.max(0, at.z - half)),
                    new Point3f(at.x + half, at.y + half, at.z + half)));
                }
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
            var occupied = TetreeKey.occupiedLevels(tree.getSortedSpatialIndices());
            assertTrue(occupied.contains((byte) 20) && occupied.contains((byte) 21), "deep nodes: " + occupied);
            levels = Math.max(levels, occupied.size());
            var traversal = new TetreeSFCRayTraversal<>(tree);
            for (int r = 0; r < 400; r++) {
                var ray = ray(keys, random);
                var cells = scanCells(tree, ray);
                assertEquals(cells, traversal.traverseRay(ray).toList(), () -> "cells, boxes " + boxEvery + ": " + ray);
                var reach = scanReach(tree, ray);
                // the nodes holding boxes found one by one, however many, and whatever the tree chooses itself
                for (var limit : new int[] { Integer.MAX_VALUE, -1 }) {
                    tree.limit = limit;
                    assertEquals(reach, tree.getRayTraversalOrder(ray).toList(),
                                 () -> "reach, boxes " + boxEvery + ", limit " + limit + ": " + ray);
                }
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

    /** A grid of points, one to a node, and boxes given to the first {@code boxed} of them. */
    private static Limited grid(int boxed) {
        var tree = new Limited();
        var random = new Random(17);
        for (int i = 0; i < 960; i++) {
            var at = new Point3f(1000 * (i % 10) + 500, 1000 * (i / 10 % 10) + 500, 1000 * (i / 100) + 500);
            tree.insert(new LongEntityID(i), at, (byte) 15, "p" + i);
        }
        assertEquals(960, tree.nodeCount());
        for (int i = 0; i < boxed; i++) {
            var at = tree.getEntityManager().getEntityPosition(new LongEntityID(i));
            var half = 100 + random.nextFloat() * 3000;
            tree.getEntityManager().setEntityBounds(new LongEntityID(i), new EntityBounds(
            new Point3f(at.x - 100, at.y - 100, at.z - 100), new Point3f(at.x + half, at.y + half, at.z + half)));
        }
        return tree;
    }

    @Test
    void theAnswerIsTheSameJustBelowAtAndJustAboveTheScanLimit() {
        assertEquals(30, grid(0).boxedScanLimit());
        for (var boxed : new int[] { 29, 30, 31 }) {
            var tree = grid(boxed);
            var keys = new ArrayList<>(tree.getSortedSpatialIndices());
            var random = new Random(boxed);
            var hits = 0L;
            for (int r = 0; r < 400; r++) {
                var ray = ray(keys, random);
                var reach = scanReach(tree, ray);
                assertEquals(reach, tree.getRayTraversalOrder(ray).toList(), () -> boxed + " boxed: " + ray);
                hits += reach.size();
            }
            assertTrue(hits > 500, "rays met nodes: " + hits);
        }
    }

    @Test
    void aHeavilyBoxedTreeIsScannedAndALightlyBoxedOneDescended() {
        var ray = new Ray3D(new Point3f(0, 500, 500), new Vector3f(1, 0, 0));
        for (var boxed : new int[] { 1, 30 }) {
            var tree = grid(boxed);
            tree.cellTests = 0;
            assertTrue(tree.getRayTraversalOrder(ray).count() > 0);
            assertTrue(tree.cellTests > 0, boxed + " boxed of 960 nodes: descended");
        }
        for (var boxed : new int[] { 31, 960 }) {
            var tree = grid(boxed);
            tree.cellTests = 0;
            tree.nodeTests = 0;
            assertTrue(tree.getRayTraversalOrder(ray).count() > 0);
            assertEquals(0, tree.cellTests, boxed + " boxed of 960 nodes: scanned");
            assertEquals(960, tree.nodeTests, "each node tested once");
        }
    }

    /** The limit is on the cells the boxed entities are filed in, so one entity filed in many cells counts for many. */
    @Test
    void oneBoxFiledInMoreCellsThanTheLimitIsScanned() {
        var tree = new Limited(EntitySpanningPolicy.withSpanning());
        tree.insert(new LongEntityID(1), new Point3f(5000, 5000, 5000), (byte) 14, "wide",
                    new EntityBounds(new Point3f(4000, 4000, 4000), new Point3f(6000, 6000, 6000)));
        var filed = tree.getEntityManager().getEntitySpanCount(new LongEntityID(1));
        assertTrue(filed > tree.boxedScanLimit(), filed + " cells, limit " + tree.boxedScanLimit());
        tree.cellTests = 0;

        assertTrue(tree.getRayTraversalOrder(new Ray3D(new Point3f(0, 5000, 5000), new Vector3f(1, 0, 0))).count() > 0);

        assertEquals(0, tree.cellTests, "scanned");
    }

    /** A query reads the index's keys in place, under the read lock, and copies none of them. */
    @Test
    void aQueryCopiesNoKeysAndHoldsTheReadLock() {
        var tree = grid(3);
        var traversal = new TetreeSFCRayTraversal<>(tree);
        var ray = new Ray3D(new Point3f(0, 500, 500), new Vector3f(1, 0, 0));
        tree.keyCopies = 0;

        tree.unlockedTests = 0;
        assertTrue(tree.getRayTraversalOrder(ray).count() > 0);
        assertTrue(traversal.traverseRay(ray).count() > 0);
        assertTrue(tree.rayIntersectAll(ray).size() > 0);
        assertTrue(tree.rayIntersectFirst(ray).isPresent());

        assertEquals(0, tree.keyCopies, "copies of the key set");
        assertEquals(0, tree.unlockedTests, "cells tested without the read lock");
    }

    /** What finds the nodes holding boxes: the entities that have been given bounds or a shape, and are still there. */
    @Test
    void theEntitiesGivenBoundsAreKept() {
        var tree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 4, (byte) 21);
        var manager = tree.getEntityManager();
        var at = new Point3f(9000, 9000, 9000);
        var box = new EntityBounds(new Point3f(8000, 8000, 8000), new Point3f(10_000, 10_000, 10_000));
        LongEntityID inserted = new LongEntityID(1), bounded = new LongEntityID(2), shaped = new LongEntityID(3),
        point = new LongEntityID(4), absent = new LongEntityID(5);
        tree.insert(inserted, at, (byte) 15, "inserted", box);
        for (var id : List.of(bounded, shaped, point)) {
            tree.insert(id, at, (byte) 15, "point");
        }
        assertEquals(Set.of(inserted), manager.entitiesGivenBounds());

        manager.setEntityBounds(bounded, box);
        assertEquals(Set.of(inserted, bounded), manager.entitiesGivenBounds());
        tree.setCollisionShape(shaped, new SphereShape(at, 50));
        assertEquals(Set.of(inserted, bounded, shaped), manager.entitiesGivenBounds());
        manager.setEntityBounds(absent, box);
        manager.setEntityCollisionShape(absent, new SphereShape(at, 50));
        assertEquals(Set.of(inserted, bounded, shaped), manager.entitiesGivenBounds(), "no entity, nothing kept");

        tree.removeEntity(bounded);
        assertEquals(Set.of(inserted, shaped), manager.entitiesGivenBounds());
        tree.clear();
        assertTrue(manager.entitiesGivenBounds().isEmpty());
    }

    /** A box given after insertion reaches a ray that comes nowhere near the entity's cell. */
    @Test
    void aBoxGivenAfterInsertionIsFound() {
        for (var shape : new boolean[] { false, true }) {
            var tree = grid(0);
            var id = new LongEntityID(0);
            var at = tree.getEntityManager().getEntityPosition(id);
            // along z, 2,000 beyond the grid in x: it meets no node's cell
            var ray = new Ray3D(new Point3f(12_000, at.y, 0), new Vector3f(0, 0, 1));
            assertTrue(tree.rayIntersectAll(ray).isEmpty());

            if (shape) {
                tree.setCollisionShape(id, new SphereShape(at, 12_000));
            } else {
                tree.getEntityManager().setEntityBounds(id, new EntityBounds(at, 12_000, 100, 100));
            }
            tree.cellTests = 0;

            assertTrue(tree.rayIntersectAll(ray).stream().anyMatch(h -> h.entityId().equals(id)),
                       "shape " + shape);
            assertFalse(tree.cellTests == 0, "found by the descent's path, not by a scan");
        }
    }

    /** A tree that counts what a query does, and whose scan limit a test can set. */
    private static final class Limited extends Tetree<LongEntityID, String> {
        private int limit = -1;
        private int nodeTests;
        private int cellTests;
        private int keyCopies;
        private int unlockedTests;

        Limited() {
            super(new SequentialLongIDGenerator(), 4, (byte) 21);
        }

        Limited(EntitySpanningPolicy spanning) {
            super(new SequentialLongIDGenerator(), 4, (byte) 21, spanning);
        }

        @Override
        int boxedScanLimit() {
            return limit < 0 ? super.boxedScanLimit() : limit;
        }

        @Override
        public NavigableSet<TetreeKey<? extends TetreeKey<?>>> getSortedSpatialIndices() {
            keyCopies++;
            return super.getSortedSpatialIndices();
        }

        @Override
        protected float getRayNodeIntersectionDistance(TetreeKey<? extends TetreeKey<?>> nodeIndex, Ray3D ray) {
            nodeTests++;
            if (((ReentrantReadWriteLock) lock).getReadHoldCount() == 0) {
                unlockedTests++;
            }
            return super.getRayNodeIntersectionDistance(nodeIndex, ray);
        }

        @Override
        float getRaySubtreeEntryDistance(Tet cell, Ray3D ray) {
            cellTests++;
            return super.getRaySubtreeEntryDistance(cell, ray);
        }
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
