/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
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
package com.hellblazer.luciferase.lucien.debug;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.prism.Prism;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for PrismDebugger visualization and analysis features
 */
public class PrismDebuggerTest {

    @Test
    public void testAsciiArtVisualization() {
        var prism = createSamplePrism();
        var debugger = new PrismDebugger<>(prism);
        
        var ascii = debugger.toAsciiArt(3);
        assertNotNull(ascii);
        assertTrue(ascii.contains("Prism Structure Visualization"));
        assertTrue(ascii.contains("Total Nodes:"));
        assertTrue(ascii.contains("Level") || ascii.contains("nodes"));
        
        System.out.println("Prism ASCII Art Visualization:");
        System.out.println(ascii);
    }

    @Test
    public void testTreeBalanceAnalysis() {
        var prism = createSamplePrism();
        var debugger = new PrismDebugger<>(prism);
        
        var stats = debugger.analyzeBalance();
        assertNotNull(stats);
        assertEquals(5, stats.totalNodes);
        assertEquals(13, stats.totalEntities);
        assertEquals(3, stats.maxDepth);
        // every node is at level 3 and none holds another
        assertEquals(5, stats.leafNodes);
        assertEquals(0, stats.internalNodes);
        assertEquals(3, stats.minLeafDepth);
        assertEquals(0, stats.balanceFactor);
        assertEquals(0.0, stats.avgBranchingFactor);

        System.out.println("\nPrism Balance Analysis:");
        System.out.println(stats);
    }

    @Test
    public void testTriangularDistribution() {
        // Cells of level 3 are 125 wide. Each cell (i, j, k) has j < i, so its points have y < x and lie in the lower
        // half of the world, where a triangle's anchor is (i, j) and a segment's is k.
        var cells = new int[][] { { 1, 0, 0 }, { 1, 0, 0 }, { 1, 0, 5 }, { 4, 0, 2 }, { 4, 2, 2 }, { 4, 2, 2 },
                                  { 6, 2, 7 }, { 6, 5, 5 }, { 7, 5, 0 } };
        var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 1000.0f, 8);
        var x = new TreeMap<Integer, Integer>();
        var y = new TreeMap<Integer, Integer>();
        var z = new TreeMap<Integer, Integer>();
        for (var cell : cells) {
            prism.insert(new Point3f(cell[0] * 125 + 90, cell[1] * 125 + 30, cell[2] * 125 + 60), (byte) 3, "e");
            x.merge(cell[0], 1, Integer::sum);
            y.merge(cell[1], 1, Integer::sum);
            z.merge(cell[2], 1, Integer::sum);
        }

        var distribution = new PrismDebugger<>(prism).visualizeTriangularDistribution((byte) 3);

        var expected = new StringBuilder("Triangular Subdivision Distribution at Level 3\n")
        .append("===============================================\n").append("X-Axis Distribution:\n");
        x.forEach((at, n) -> expected.append(String.format("  X=%d: %d entities\n", at, n)));
        expected.append("\nY-Axis Distribution:\n");
        y.forEach((at, n) -> expected.append(String.format("  Y=%d: %d entities\n", at, n)));
        expected.append("\nZ-Axis Distribution:\n");
        z.forEach((at, n) -> expected.append(String.format("  Z=%d: %d entities\n", at, n)));
        assertEquals(expected.toString(), distribution);
    }

    @Test
    public void test2DSliceVisualization() {
        var prism = createSamplePrism();
        var debugger = new PrismDebugger<>(prism);
        
        // Test slices at different Z coordinates
        var sliceAt0_5 = debugger.visualize2DSlice(0.5f, '■');
        assertNotNull(sliceAt0_5);
        assertTrue(sliceAt0_5.contains("2D Horizontal Slice"));
        
        System.out.println("\n2D Slice Visualization at Z=0.5:");
        System.out.println(sliceAt0_5);
        
        var sliceAt0_8 = debugger.visualize2DSlice(0.8f, '□');
        assertNotNull(sliceAt0_8);
        
        System.out.println("\n2D Slice Visualization at Z=0.8:");
        System.out.println(sliceAt0_8);
    }

    @Test
    public void testObjExport() throws IOException {
        var prism = createSamplePrism();
        var debugger = new PrismDebugger<>(prism);
        
        var tempFile = Files.createTempFile("prism_debug_", ".obj");
        try {
            debugger.exportToObj(tempFile.toString());
            
            // Verify file was created and contains expected content
            assertTrue(Files.exists(tempFile));
            var content = Files.readString(tempFile);
            assertTrue(content.contains("# Prism Export"));
            assertTrue(content.contains("v ")); // vertices
            assertTrue(content.contains("l ")); // lines
            
            System.out.println("\nPrism OBJ Export created at: " + tempFile);
            System.out.println("First 500 characters:");
            System.out.println(content.substring(0, Math.min(500, content.length())));
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    @Test
    public void testUnbalancedPrism() {
        // Create an unbalanced prism by clustering points in S0 domain (y <= x)
        var idGenerator = new SequentialLongIDGenerator();
        var prism = new Prism<LongEntityID, String>(idGenerator, 1000.0f, 10);

        // Insert points clustered in one region; use x in [20,40] and y in [10,20] so y <= x always
        for (int i = 0; i < 100; i++) {
            var x = 20.0f + (float) (Math.random() * 20); // [20,40]
            var y = 10.0f + (float) (Math.random() * 10); // [10,20] <= x always
            var z = 10.0f + (float) (Math.random() * 20);
            prism.insert(new Point3f(x, y, z), (byte) 4, "Entity " + i);
        }
        
        var debugger = new PrismDebugger<>(prism);
        var stats = debugger.analyzeBalance();
        
        System.out.println("\nUnbalanced Prism Analysis:");
        System.out.println(stats);
        
        assertTrue(stats.totalNodes > 0);
        assertTrue(stats.totalEntities == 100);
    }

    @Test
    public void testEmptyPrism() {
        var idGenerator = new SequentialLongIDGenerator();
        var prism = new Prism<LongEntityID, String>(idGenerator);
        var debugger = new PrismDebugger<>(prism);
        
        var ascii = debugger.toAsciiArt(3);
        assertNotNull(ascii);
        assertTrue(ascii.contains("Total Nodes: 0"));
        
        var stats = debugger.analyzeBalance();
        assertEquals(0, stats.totalNodes);
        assertEquals(0, stats.totalEntities);
    }

    @Test
    @Tag("performance")
    public void testLargePrismPerformance() {
        var idGenerator = new SequentialLongIDGenerator();
        var prism = new Prism<LongEntityID, String>(idGenerator, 1000.0f, 8);
        
        // Insert a moderate number of points in S0 domain (y <= x)
        var startInsert = System.currentTimeMillis();
        for (int i = 0; i < 1000; i++) {
            var x = (float) (Math.random() * 950); // up to 950
            var y = (float) (Math.random() * x);   // y <= x always
            var z = (float) (Math.random() * 1000);
            prism.insert(new Point3f(x, y, z), (byte) 4, "Entity " + i);
        }
        var insertTime = System.currentTimeMillis() - startInsert;
        
        var debugger = new PrismDebugger<>(prism);
        
        // Time ASCII art generation
        var startAscii = System.currentTimeMillis();
        var ascii = debugger.toAsciiArt(2); // Only show first 2 levels
        var asciiTime = System.currentTimeMillis() - startAscii;
        
        // Time balance analysis
        var startAnalysis = System.currentTimeMillis();
        var stats = debugger.analyzeBalance();
        var analysisTime = System.currentTimeMillis() - startAnalysis;
        
        System.out.println("\nPrism Performance Test Results:");
        System.out.println("Insert 1000 entities: " + insertTime + "ms");
        System.out.println("Generate ASCII art: " + asciiTime + "ms");
        System.out.println("Analyze balance: " + analysisTime + "ms");
        System.out.println("\nTree stats: " + stats.totalNodes + " nodes, " + 
                         stats.totalEntities + " entities");
        
        // Performance assertions
        assertTrue(asciiTime < 1000, "ASCII generation should be fast");
        assertTrue(analysisTime < 1000, "Balance analysis should be fast");
    }

    @Test
    public void testDistributionAtDifferentLevels() {
        var prism = createSamplePrism();
        var debugger = new PrismDebugger<>(prism);
        var counted = 0;

        for (byte level = 1; level <= 8; level++) {
            var x = new java.util.TreeMap<Integer, Integer>();
            var y = new java.util.TreeMap<Integer, Integer>();
            var z = new java.util.TreeMap<Integer, Integer>();
            for (var key : prism.getSpatialKeys()) {
                if (key.getLevel() == level) {
                    var triangle = key.getTriangle();
                    assertEquals(0, triangle.getHalf(), "precondition: every point has y <= x");
                    var entities = prism.getEntityIdsAt(key).size();
                    x.merge(triangle.getX(), entities, Integer::sum);
                    y.merge(triangle.getY(), entities, Integer::sum);
                    z.merge(key.getLine().getZ(), entities, Integer::sum);
                    counted += entities;
                }
            }

            assertEquals(String.format("Triangular Subdivision Distribution at Level %d\n", level)
                         + "===============================================\n" + "X-Axis Distribution:\n"
                         + axis("X", x) + "\nY-Axis Distribution:\n" + axis("Y", y) + "\nZ-Axis Distribution:\n"
                         + axis("Z", z), debugger.visualizeTriangularDistribution(level));
        }
        assertEquals(prism.entityCount(), counted, "every entity is in the distribution of its level");
    }

    private static String axis(String name, java.util.Map<Integer, Integer> counts) {
        var lines = new StringBuilder();
        counts.forEach((at, entities) -> lines.append(String.format("  %s=%d: %d entities\n", name, at, entities)));
        return lines.toString();
    }

    @Test
    public void testAnisotropicAnalysis() {
        // Create a prism with anisotropic distribution
        var idGenerator = new SequentialLongIDGenerator();
        var prism = new Prism<LongEntityID, String>(idGenerator, 1000.0f, 8);
        
        // Insert points with high horizontal spread, low vertical spread (y <= x for S0 domain)
        var random = new Random(20_261_228L);
        for (int i = 0; i < 100; i++) {
            var x = random.nextFloat() * 800 + 1.0f; // Wide X range [1,801]
            var y = random.nextFloat() * x;           // y <= x always
            var z = 100.0f + random.nextFloat() * 50; // Narrow Z range
            prism.insert(new Point3f(x, y, z), (byte) 4, "Entity " + i);
        }
        
        var debugger = new PrismDebugger<>(prism);
        var stats = debugger.analyzeBalance();

        System.out.println("\nAnisotropic Prism Analysis:");
        System.out.println(stats);

        var prismStats = assertInstanceOf(PrismDebugger.PrismBalanceStats.class, stats);
        // level 4 cells are 62.5 high, so z in [100, 150) crosses one boundary: two vertical cells
        assertEquals(2, prismStats.verticalLevels);
        assertTrue(prismStats.horizontalNodes > 20, "wide in x and y: " + prismStats.horizontalNodes);
        assertTrue(prismStats.horizontalDensity > prismStats.verticalDensity);
    }

    @Test
    public void testHorizontalAndVerticalFiguresAndNodeCounts() {
        var stats = createNestedPrism().analyzeBalance();

        // one level-2 prism with four children among the level-3 prisms, F and G outside it, two level-1 prisms
        assertEquals(9, stats.totalNodes);
        assertEquals(10, stats.totalEntities);
        assertEquals(3, stats.maxDepth);
        assertEquals(8, stats.leafNodes);
        assertEquals(1, stats.internalNodes);
        assertEquals(1, stats.minLeafDepth);
        assertEquals(3, stats.maxLeafDepth);
        assertEquals(2, stats.balanceFactor);
        assertEquals(4.0, stats.avgBranchingFactor);
        assertEquals(Map.of(1, 2, 2, 1, 3, 6), stats.nodesByLevel);
        // triangles: the level-2 one, A's (also C's), B's (also E's), F's (also G's), the level-1 one of D and D2
        assertEquals(5, stats.horizontalNodes);
        // z cells: L2 z0; L3 z0, z1, z3; L1 z0, z1
        assertEquals(6, stats.verticalLevels);
        assertEquals(5.0 / 9, stats.horizontalDensity);
        assertEquals(6.0 / 9, stats.verticalDensity);
    }

    @Test
    public void testCoordinatesAreTheCellsOfTheKey() {
        var debugger = createNestedPrism();

        var distribution = debugger.visualizeTriangularDistribution((byte) 3);
        assertTrue(distribution.contains("""
            X-Axis Distribution:
              X=0: 4 entities
              X=1: 3 entities

            Y-Axis Distribution:
              Y=0: 6 entities
              Y=1: 1 entities

            Z-Axis Distribution:
              Z=0: 4 entities
              Z=1: 2 entities
              Z=3: 1 entities
            """), distribution);
        // F is above the diagonal, in the second root: its cell is column 0, row 1
        assertTrue(debugger.toAsciiArt(3).contains("[(0,1,0)]"), debugger.toAsciiArt(3));
    }

    @Test
    public void testSliceShowsTheTrianglesAtTheHeight() {
        var slice = createNestedPrism().visualize2DSlice(40, '#');

        assertTrue(slice.contains("Bounds: X[0.00 - 1000.00], Y[0.00 - 500.00]"), slice);
        assertTrue(slice.contains("Nodes in slice: 5"), slice);
        assertTrue(slice.contains("Total entities: 6"), slice);
        // row 31 is y = 112.5: x = 200 is in the level-2 triangle, x = 50 above its diagonal, x = 800 in D2's
        var rows = slice.lines().filter(line -> line.length() == 40).toList();
        assertEquals(40, rows.size(), slice);
        assertEquals('#', rows.get(31).charAt(8), slice);
        assertEquals('.', rows.get(31).charAt(2), slice);
        assertEquals('.', rows.get(31).charAt(16), slice);
        assertEquals('#', rows.get(31).charAt(32), slice);
    }

    @Test
    public void testObjExportWritesThePrismsOfTheKeys() throws Exception {
        var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 1000.0f, 8);
        prism.insert(new Point3f(100, 20, 40), (byte) 3, "A");
        var tempFile = Files.createTempFile("prism_vertices_", ".obj");
        try {
            new PrismDebugger<>(prism).exportToObj(tempFile.toString());

            var vertices = Files.readAllLines(tempFile).stream().filter(line -> line.startsWith("v ")).sorted().toList();
            assertEquals(Stream.of("v 0.000000 0.000000 0.000000", "v 125.000000 0.000000 0.000000",
                                   "v 125.000000 125.000000 0.000000", "v 0.000000 0.000000 125.000000",
                                   "v 125.000000 0.000000 125.000000", "v 125.000000 125.000000 125.000000",
                                   "v 100.000000 20.000000 40.000000").sorted().toList(), vertices);
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    /**
     * A level-2 prism holding children A, B, C and E, level-3 prisms F (above the diagonal) and G outside it, and
     * level-1 prisms D and D2. A holds two entities.
     */
    private PrismDebugger<LongEntityID, String> createNestedPrism() {
        var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 1000.0f, 8);
        prism.insert(new Point3f(200, 30, 40), (byte) 2, "P0");
        prism.insert(new Point3f(100, 20, 40), (byte) 3, "A");
        prism.insert(new Point3f(101, 20, 40), (byte) 3, "A again");
        prism.insert(new Point3f(220, 30, 40), (byte) 3, "B");
        prism.insert(new Point3f(100, 20, 200), (byte) 3, "C");
        prism.insert(new Point3f(220, 30, 200), (byte) 3, "E");
        prism.insert(new Point3f(30, 220, 40), (byte) 3, "F");
        prism.insert(new Point3f(220, 30, 400), (byte) 3, "G");
        prism.insert(new Point3f(900, 100, 900), (byte) 1, "D");
        prism.insert(new Point3f(900, 100, 100), (byte) 1, "D2");
        return new PrismDebugger<>(prism);
    }

    // Helper method to create a sample prism.
    // All positions must satisfy y <= x (S0 domain; RDR-009 P2).
    private Prism<LongEntityID, String> createSamplePrism() {
        var idGenerator = new SequentialLongIDGenerator();
        var prism = new Prism<LongEntityID, String>(idGenerator, 1000.0f, 8);

        // Cluster 1: Near origin (y == x on diagonal)
        prism.insert(new Point3f(10, 10, 10), (byte) 3, "A1");
        prism.insert(new Point3f(20, 20, 20), (byte) 3, "A2");
        prism.insert(new Point3f(30, 30, 30), (byte) 3, "A3");

        // Cluster 2: Mid-range; all y <= x
        prism.insert(new Point3f(100, 100, 100), (byte) 3, "B1");
        prism.insert(new Point3f(110, 110, 110), (byte) 3, "B2");
        prism.insert(new Point3f(120, 100, 100), (byte) 3, "B3");
        prism.insert(new Point3f(120, 100, 100), (byte) 3, "B4"); // was (100,120): flip to y<=x, distinct z
        prism.insert(new Point3f(100, 100, 120), (byte) 3, "B5");

        // Cluster 3: Far corner
        prism.insert(new Point3f(200, 200, 200), (byte) 3, "C1");
        prism.insert(new Point3f(210, 210, 210), (byte) 3, "C2");

        // Some scattered points; y <= x
        prism.insert(new Point3f(150, 50, 75),  (byte) 3, "D1"); // was (50,150): flip to y<x
        prism.insert(new Point3f(150, 50, 125), (byte) 3, "D2");
        prism.insert(new Point3f(75,  75, 175), (byte) 3, "D3"); // y==x: valid

        return prism;
    }
}