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
            var target = randomPoint(random, extent);
            double expected = Double.POSITIVE_INFINITY;
            for (var point : points) {
                expected = Math.min(expected, distance(point, target));
            }

            var nearest = tree.findNearest(new KdTree.Node(target));

            var found = owners.get(nearest);
            assertNotNull(found, "the result is one of the stored nodes");
            var context = "size " + size + ", extent " + extent + ", query " + q + ", target " + target + ", found "
                          + found;
            assertEquals(expected, distance(found, target), 1e-9 * extent, context);
            assertEquals(expected, tree.distance(), 1e-9 * extent, context);
            assertTrue(tree.visited() >= 1 && tree.visited() <= size, context + ", visited " + tree.visited());
        }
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
