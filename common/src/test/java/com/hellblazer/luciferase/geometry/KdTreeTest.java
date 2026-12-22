/**
 * Copyright (C) 2023 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.geometry;

import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Nearest-neighbor results of {@link KdTree} against a brute-force scan over seeded random points.
 *
 * @author hal.hildebrand
 */
public class KdTreeTest {

    /**
     * Distances below 1, where a distance and its square order differently than they do above 1.
     */
    @Test
    public void nearestMatchesBruteForceInTheUnitCube() {
        for (int size : new int[] { 1, 2, 3, 10, 1000 }) {
            assertMatchesBruteForce(new Random(0x5eedL + size), size, 1.0f, 200);
        }
    }

    /**
     * Distances above 1.
     */
    @Test
    public void nearestMatchesBruteForceInALargeCube() {
        for (int size : new int[] { 1, 2, 3, 10, 1000 }) {
            assertMatchesBruteForce(new Random(0xca11L + size), size, 1000.0f, 200);
        }
    }

    @Test
    public void nearestOfAStoredPointIsThatPoint() {
        var random = new Random(7);
        var points = randomPoints(random, 500, 1000.0f);
        var owners = new IdentityHashMap<KdTree.Node, Point3f>();
        var tree = treeOf(points, owners);

        for (var point : points) {
            var nearest = tree.findNearest(new KdTree.Node(point));
            assertEquals(point, owners.get(nearest));
            assertEquals(0.0, tree.distance());
        }
    }

    /**
     * Small integer coordinates, so that points repeat, share planes and lie exactly on split planes, and queries are
     * often the same distance from several of them. Half the zeros are negative zero.
     */
    @Test
    public void nearestMatchesBruteForceOnAnIntegerLattice() {
        for (int size : new int[] { 2, 9, 64, 500 }) {
            var random = new Random(0x1a77L + size);
            var volume = new ArrayList<Point3f>(size);
            var plane = new ArrayList<Point3f>(size);
            for (int i = 0; i < size; i++) {
                volume.add(latticePoint(random));
                var flat = latticePoint(random);
                flat.z = 2;
                plane.add(flat);
            }
            for (var points : List.of(volume, plane)) {
                var owners = new IdentityHashMap<KdTree.Node, Point3f>();
                var tree = treeOf(points, owners);
                for (int q = 0; q < 300; q++) {
                    var target = latticePoint(random);
                    if (q % 2 == 1) {
                        target.add(new Point3f(0.5f, 0.5f, 0.5f));
                    }
                    assertNearest(tree, owners, points, target, 1e-9, "size " + size + ", query " + q);
                }
            }
        }
    }

    /**
     * A search that does not prune visits every node. Over seeds 1 to 8 with 4096 points in the unit cube and 200
     * queries each, the most nodes any query visited was 93; the bound leaves a wide margin above that and stays far
     * below the size.
     */
    @Test
    public void nearestPrunesTheSearch() {
        int size = 4096;
        for (long seed = 1; seed <= 3; seed++) {
            var random = new Random(seed);
            var points = randomPoints(random, size, 1.0f);
            var tree = treeOf(points, new IdentityHashMap<>());
            for (int q = 0; q < 200; q++) {
                tree.findNearest(new KdTree.Node(randomPoint(random, 1.0f)));
                assertTrue(tree.visited() > 0 && tree.visited() <= 400,
                           "seed " + seed + ", query " + q + " visited " + tree.visited() + " of " + size);
            }
        }
    }

    @Test
    public void equidistantNodesResolveTheSameWayOnEveryBuild() {
        var random = new Random(11);
        var points = new ArrayList<Point3f>();
        for (int i = 0; i < 200; i++) {
            var point = new Point3f(random.nextInt(3), random.nextInt(3), random.nextInt(3));
            points.add(point);
            points.add(new Point3f(point));
        }
        var targets = new ArrayList<Point3f>();
        for (int i = 0; i < 100; i++) {
            targets.add(new Point3f(random.nextInt(5) / 2.0f, random.nextInt(5) / 2.0f, random.nextInt(5) / 2.0f));
        }

        assertEquals(chosen(points, targets), chosen(points, targets));
    }

    @Test
    public void aNonFiniteCoordinateIsRefused() {
        for (float bad : new float[] { Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY }) {
            var points = List.of(new Point3f(0, 0, 0), new Point3f(0.5f, bad, 0), new Point3f(1, 0, 0));

            assertThrows(IllegalArgumentException.class,
                         () -> treeOf(points, new IdentityHashMap<>()).findNearest(new KdTree.Node(new Point3f())),
                         "stored " + bad);

            var tree = treeOf(List.of(new Point3f(0, 0, 0), new Point3f(1, 0, 0)), new IdentityHashMap<>());
            for (var target : List.of(new Point3f(bad, 0, 0), new Point3f(0, bad, 0), new Point3f(0, 0, bad))) {
                assertThrows(IllegalArgumentException.class, () -> tree.findNearest(new KdTree.Node(target)),
                             "queried " + target);
            }
        }
    }

    @Test
    public void distanceIsZeroBeforeAnySearch() {
        var tree = treeOf(List.of(new Point3f(1, 2, 3)), new IdentityHashMap<>());

        assertEquals(0.0, tree.distance());
        assertEquals(0, tree.visited());
    }

    @Test
    public void emptyTreeRefusesASearch() {
        var tree = new KdTree(3, new ArrayList<>());

        assertThrows(IllegalStateException.class, () -> tree.findNearest(new KdTree.Node(new Point3f())));
    }

    private static void assertMatchesBruteForce(Random random, int size, float extent, int queries) {
        var points = randomPoints(random, size, extent);
        var owners = new IdentityHashMap<KdTree.Node, Point3f>();
        var tree = treeOf(points, owners);

        for (int q = 0; q < queries; q++) {
            assertNearest(tree, owners, points, randomPoint(random, extent), 1e-9 * extent,
                          "size " + size + ", extent " + extent + ", query " + q);
        }
    }

    private static void assertNearest(KdTree tree, Map<KdTree.Node, Point3f> owners, List<Point3f> points,
                                      Point3f target, double tolerance, String label) {
        double expected = Double.POSITIVE_INFINITY;
        for (var point : points) {
            expected = Math.min(expected, distance(point, target));
        }

        var nearest = tree.findNearest(new KdTree.Node(target));

        var found = owners.get(nearest);
        assertNotNull(found, "the result is one of the stored nodes");
        var context = label + ", target " + target + ", found " + found;
        assertEquals(expected, distance(found, target), tolerance, context);
        assertEquals(expected, tree.distance(), tolerance, context);
        assertTrue(tree.visited() >= 1 && tree.visited() <= points.size(), context + ", visited " + tree.visited());
    }

    /** For a tree built from {@code points}, the position in that list of the node each target resolves to. */
    private static List<Integer> chosen(List<Point3f> points, List<Point3f> targets) {
        var positions = new IdentityHashMap<KdTree.Node, Integer>();
        var nodes = new ArrayList<KdTree.Node>(points.size());
        for (int i = 0; i < points.size(); i++) {
            var node = new KdTree.Node(points.get(i));
            positions.put(node, i);
            nodes.add(node);
        }
        var tree = new KdTree(3, nodes);
        var result = new ArrayList<Integer>(targets.size());
        for (var target : targets) {
            result.add(positions.get(tree.findNearest(new KdTree.Node(target))));
        }
        return result;
    }

    private static Point3f latticePoint(Random random) {
        return new Point3f(latticeCoordinate(random), latticeCoordinate(random), latticeCoordinate(random));
    }

    private static float latticeCoordinate(Random random) {
        int value = random.nextInt(5) - 2;
        return value == 0 && random.nextBoolean() ? -0.0f : value;
    }

    private static double distance(Point3f a, Point3f b) {
        double dx = (double) a.x - b.x;
        double dy = (double) a.y - b.y;
        double dz = (double) a.z - b.z;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static Point3f randomPoint(Random random, float extent) {
        return new Point3f(random.nextFloat() * extent, random.nextFloat() * extent, random.nextFloat() * extent);
    }

    private static List<Point3f> randomPoints(Random random, int size, float extent) {
        var points = new ArrayList<Point3f>(size);
        for (int i = 0; i < size; i++) {
            points.add(randomPoint(random, extent));
        }
        return points;
    }

    /**
     * Builds the tree from its own list, because construction reorders the list it is given.
     */
    private static KdTree treeOf(List<Point3f> points, Map<KdTree.Node, Point3f> owners) {
        var nodes = new ArrayList<KdTree.Node>(points.size());
        for (var point : points) {
            var node = new KdTree.Node(point);
            owners.put(node, point);
            nodes.add(node);
        }
        return new KdTree(3, nodes);
    }
}
