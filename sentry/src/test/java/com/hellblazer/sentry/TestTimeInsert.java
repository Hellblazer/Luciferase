/**
 * Copyright (C) 2010 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the 3D Incremental Voronoi system
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.sentry;

import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 *
 * @author <a href="mailto:hal.hildebrand@gmail.com">Hal Hildebrand</a>
 *
 */

public class TestTimeInsert {

    int iterations = 100;

    @Test
    public void testCubic() throws Exception {

        Random random = new Random(666);

        MutableGrid tet = new MutableGrid();

        Point3f[] cubicCrystalStructure = TestCases.getCubicCrystalStructure();
        for (var v : cubicCrystalStructure) {
            tet.track(v, random);
        }

        long now = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            tet = new MutableGrid();
            for (var v : cubicCrystalStructure) {
                tet.track(v, random);
            }
        }
        long iter = (System.nanoTime() - now) / iterations;
        System.out.println("insert cubic (" + cubicCrystalStructure.length + " points): " + iter / 1E6 + " Ms");
        assertHoldsExactly(tet, cubicCrystalStructure);
    }

    @Test
    public void testGrid() throws Exception {

        Random random = new Random(666);

        MutableGrid tet = new MutableGrid();

        Point3f[] grid = TestCases.getGrid();
        for (var v : grid) {
            tet.track(v, random);
        }

        long now = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            tet = new MutableGrid();
            for (var v : grid) {
                tet.track(v, random);
            }
        }
        long iter = (System.nanoTime() - now) / iterations;
        System.out.println("insert grid (" + grid.length + " points): " + iter / 1E6 + " Ms");
        assertHoldsExactly(tet, grid);
    }

    @Test
    public void testLargeRandom() {
        Random random = new Random(666);
        Point3f ourPoints[] = Vertex.getRandomPoints(random, 600, 1.0F, false);

        MutableGrid tet = new MutableGrid();

        for (var v : ourPoints) {
            tet.track(v, random);
        }
        long now = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            tet = new MutableGrid();
            for (var v : ourPoints) {
                tet.track(v, random);
            }
        }
        long iter = (System.nanoTime() - now) / iterations;
        System.out.println("insert random case (" + ourPoints.length + " points): " + iter / 1E6 + " Ms");
        assertHoldsExactly(tet, ourPoints);
    }

    @Test
    public void testSuperLargeRandom() {
        Random random = new Random(666);
        Point3f ourPoints[] = Vertex.getRandomPoints(random, 6000, 10.0F, false);

        MutableGrid tet = new MutableGrid();

        for (var v : ourPoints) {
            tet.track(v, random);
        }
        long now = System.nanoTime();
        for (int i = 0; i < 2; i++) {
            tet = new MutableGrid();
            for (var v : ourPoints) {
                tet.track(v, random);
            }
        }
        long iter = (System.nanoTime() - now) / 2;
        System.out.println("insert random case (" + ourPoints.length + " points): " + iter / 1E6 + " Ms");
        assertHoldsExactly(tet, ourPoints);
    }

    @Test
    public void testWorstCase() throws Exception {
        Random random = new Random(666);

        MutableGrid tet = new MutableGrid();

        Point3f[] worstCase = TestCases.getWorstCase();
        for (var v : worstCase) {
            tet.track(v, random);
        }

        long now = System.nanoTime();
        for (int i = 0; i < iterations; i++) {
            tet = new MutableGrid();
            for (var v : worstCase) {
                tet.track(v, random);
            }
        }
        long iter = (System.nanoTime() - now) / iterations;
        System.out.println("insert worst case (" + worstCase.length + " points): " + iter / 1E6 + " Ms");
        assertHoldsExactly(tet, worstCase);
    }

    /**
     * The grid counts every point, and the vertices of its tetrahedra are exactly those points plus the four corners of
     * the universe.
     */
    private static void assertHoldsExactly(MutableGrid grid, Point3f[] points) {
        Set<Point3f> expected = new HashSet<>();
        for (var point : points) {
            expected.add(new Point3f(point));
        }
        assertEquals(points.length, expected.size(), "the input has no duplicate point");
        assertEquals(points.length, grid.size());

        for (var corner : Grid.getFourCorners()) {
            expected.add(new Point3f(corner));
        }
        Set<Point3f> meshed = new HashSet<>();
        for (var tetrahedron : grid.tetrahedrons()) {
            for (var vertex : tetrahedron.getVertices()) {
                meshed.add(new Point3f(vertex));
            }
        }
        assertEquals(expected, meshed);
    }
}
