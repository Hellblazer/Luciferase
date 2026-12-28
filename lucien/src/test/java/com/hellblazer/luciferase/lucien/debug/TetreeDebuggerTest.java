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
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for TetreeDebugger visualization and analysis features
 */
public class TetreeDebuggerTest {

    @Test
    public void testAsciiArtVisualization() {
        var tetree = createSampleTetree();
        var debugger = new TetreeDebugger<>(tetree);
        
        var ascii = debugger.toAsciiArt(3);
        assertNotNull(ascii);
        assertTrue(ascii.contains("Tetree Structure Visualization"));
        assertTrue(ascii.contains("Total Nodes:"));
        assertTrue(ascii.contains("Level") || ascii.contains("nodes"));
        
        System.out.println("Tetree ASCII Art Visualization:");
        System.out.println(ascii);
    }

    @Test
    public void testTreeBalanceAnalysis() {
        var tetree = createSampleTetree();
        var debugger = new TetreeDebugger<>(tetree);
        
        var stats = debugger.analyzeBalance();
        assertNotNull(stats);
        assertEquals(4, stats.totalNodes);
        assertEquals(13, stats.totalEntities);
        assertEquals(3, stats.maxDepth);
                // every node is at level 3 and none holds another
        assertEquals(4, stats.leafNodes);
        assertEquals(0, stats.internalNodes);
        assertEquals(3, stats.minLeafDepth);
        assertEquals(0, stats.balanceFactor);
        assertEquals(0.0, stats.avgBranchingFactor);

        System.out.println("\nTetree Balance Analysis:");
        System.out.println(stats);
    }

    @Test
    public void testTetTypeDistribution() {
        // In a cube of level 3 the six tetrahedra are told apart by the order of a point's offsets from the cube's
        // anchor: type 0 is x>z>y, 1 is x>y>z, 2 is y>x>z, 3 is y>z>x, 4 is z>y>x, 5 is z>x>y. Both cubes here lie
        // wholly in the root tetrahedron (x>z>y by whole cubes).
        var side = 1 << 18;
        var offsets = new int[][] { { 3, 1, 2 }, { 3, 2, 1 }, { 2, 3, 1 }, { 1, 3, 2 }, { 1, 2, 3 }, { 2, 1, 3 } };
        var cubes = new int[][] { { 5, 1, 3 }, { 7, 0, 4 } };
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 100, (byte) 4);
        var nodes = new int[6];
        var entities = new int[6];
        for (var type = 0; type < 6; type++) {
            for (var cube = 0; cube <= type % 2; cube++) { // odd types are in two cells, even types in one
                nodes[type]++;
                for (var i = 0; i <= type; i++) {
                    var at = cubes[cube];
                    var offset = offsets[type];
                    tetree.insert(new Point3f(at[0] * side + offset[0] * 60_000 + i, at[1] * side + offset[1] * 60_000 + i,
                                              at[2] * side + offset[2] * 60_000 + i), (byte) 3, "e");
                    entities[type]++;
                }
            }
        }

        var distribution = new TetreeDebugger<>(tetree).visualizeTetTypeDistribution((byte) 3);

        var total = Arrays.stream(nodes).sum();
        var expected = new StringBuilder("Tetrahedral Type Distribution at Level 3\n")
        .append("==========================================\n");
        for (var type = 0; type < 6; type++) {
            expected.append(String.format("Type %d (S%d): %3d nodes (%5.1f%%), %4d entities\n", type, type,
                                          nodes[type], nodes[type] * 100.0 / total, entities[type]));
        }
        assertEquals(expected.toString(), distribution);
    }

    @Test
    public void testSubdivisionVisualization() {
        var tetree = createSampleTetree();
        var debugger = new TetreeDebugger<>(tetree);
        
        var subdivision = debugger.visualizeSubdivisionAt(new Point3f(100, 100, 100), (byte) 3);
        assertNotNull(subdivision);
        assertTrue(subdivision.contains("Tetrahedral Subdivision"));
        
        System.out.println("\nTetree Subdivision Visualization:");
        System.out.println(subdivision);
    }

    @Test
    public void testObjExport() throws IOException {
        var tetree = createSampleTetree();
        var debugger = new TetreeDebugger<>(tetree);
        
        var tempFile = Files.createTempFile("tetree_debug_", ".obj");
        try {
            debugger.exportToObj(tempFile.toString());
            
            // Verify file was created and contains expected content
            assertTrue(Files.exists(tempFile));
            var content = Files.readString(tempFile);
            assertTrue(content.contains("# Tetree Export"));
            assertTrue(content.contains("v ")); // vertices
            // Lines might not be present if no valid tetrahedra are generated
            assertTrue(content.length() > 100, "File should have substantial content");
            
            System.out.println("\nTetree OBJ Export created at: " + tempFile);
            System.out.println("First 500 characters:");
            System.out.println(content.substring(0, Math.min(500, content.length())));
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    @Test
    public void testUnbalancedTetree() {
        // Create an unbalanced tetree by clustering points
        var idGenerator = new SequentialLongIDGenerator();
        var tetree = new Tetree<LongEntityID, String>(idGenerator, 5, (byte) 5);
        
        // Insert points clustered in one region
        for (int i = 0; i < 100; i++) {
            var x = 10.0f + (float) (Math.random() * 20);
            var y = 10.0f + (float) (Math.random() * 20);
            var z = 10.0f + (float) (Math.random() * 20);
            tetree.insert(new Point3f(x, y, z), (byte) 4, "Entity " + i);
        }
        
        var debugger = new TetreeDebugger<>(tetree);
        var stats = debugger.analyzeBalance();
        
        System.out.println("\nUnbalanced Tetree Analysis:");
        System.out.println(stats);
        
        assertTrue(stats.totalNodes > 0);
        assertTrue(stats.totalEntities == 100);
    }

    @Test
    public void testEmptyTetree() {
        var idGenerator = new SequentialLongIDGenerator();
        var tetree = new Tetree<LongEntityID, String>(idGenerator);
        var debugger = new TetreeDebugger<>(tetree);
        
        var ascii = debugger.toAsciiArt(3);
        assertNotNull(ascii);
        assertTrue(ascii.contains("Total Nodes: 0"));
        
        var stats = debugger.analyzeBalance();
        assertEquals(0, stats.totalNodes);
        assertEquals(0, stats.totalEntities);
    }

    @Test
    @Tag("performance")
    public void testLargeTetreePerformance() {
        var idGenerator = new SequentialLongIDGenerator();
        var tetree = new Tetree<LongEntityID, String>(idGenerator, 10, (byte) 6);
        
        // Insert a moderate number of points
        var startInsert = System.currentTimeMillis();
        for (int i = 0; i < 1000; i++) {
            var x = (float) (Math.random() * 1000);
            var y = (float) (Math.random() * 1000);
            var z = (float) (Math.random() * 1000);
            tetree.insert(new Point3f(x, y, z), (byte) 4, "Entity " + i);
        }
        var insertTime = System.currentTimeMillis() - startInsert;
        
        var debugger = new TetreeDebugger<>(tetree);
        
        // Time ASCII art generation
        var startAscii = System.currentTimeMillis();
        var ascii = debugger.toAsciiArt(2); // Only show first 2 levels
        var asciiTime = System.currentTimeMillis() - startAscii;
        
        // Time balance analysis
        var startAnalysis = System.currentTimeMillis();
        var stats = debugger.analyzeBalance();
        var analysisTime = System.currentTimeMillis() - startAnalysis;
        
        System.out.println("\nTetree Performance Test Results:");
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
    public void testTypeDistributionAtDifferentLevels() {
        var tetree = createSampleTetree();
        var debugger = new TetreeDebugger<>(tetree);
        var counted = 0;

        for (byte level = 1; level <= 4; level++) {
            var nodes = new int[6];
            var entities = new int[6];
            for (var key : tetree.getSpatialKeys()) {
                if (key.getLevel() == level) {
                    var type = Tet.tetrahedron(key).type();
                    nodes[type]++;
                    entities[type] += tetree.getEntityIdsAt(key).size();
                    counted += tetree.getEntityIdsAt(key).size();
                }
            }
            var all = java.util.Arrays.stream(nodes).sum();
            var expected = new StringBuilder(String.format("Tetrahedral Type Distribution at Level %d\n", level))
                           .append("==========================================\n");
            for (var type = 0; type <= 5; type++) {
                expected.append(String.format("Type %d (S%d): %3d nodes (%5.1f%%), %4d entities\n", type, type,
                                              nodes[type], all == 0 ? 0.0 : nodes[type] * 100.0 / all, entities[type]));
            }

            assertEquals(expected.toString(), debugger.visualizeTetTypeDistribution(level));
        }
        assertEquals(tetree.entityCount(), counted, "every entity is in the distribution of its level");
    }

    @Test
    public void testNodeCountsAndTypesAreTheCellsOfTheKeys() {
        // A level-2 tetrahedron holding three of its children, and a level-1 tetrahedron outside it
        var root = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        var parent = root.child(0).child(3);
        var apart = root.child(7);
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 5, (byte) 4);
        var cells = List.of(parent, parent.child(0), parent.child(1), parent.child(4), apart);
        for (var cell : cells) {
            tetree.insert(centroid(cell), cell.l(), "at " + cell);
        }
        var debugger = new TetreeDebugger<>(tetree);

        var stats = assertInstanceOf(TetreeDebugger.TreeBalanceStats.class, debugger.analyzeBalance());

        assertEquals(5, stats.totalNodes);
        assertEquals(5, stats.totalEntities);
        assertEquals(3, stats.maxDepth);
        assertEquals(4, stats.leafNodes);
        assertEquals(1, stats.internalNodes);
        assertEquals(1, stats.minLeafDepth);
        assertEquals(3, stats.maxLeafDepth);
        assertEquals(2, stats.balanceFactor);
        assertEquals(3.0, stats.avgBranchingFactor);
        assertEquals(Map.of(1, 1, 2, 1, 3, 3), stats.nodesByLevel);
        var types = cells.stream().collect(Collectors.groupingBy(Tet::type, Collectors.counting()));
        assertTrue(types.size() > 1 && types.keySet().stream().anyMatch(type -> type != 0),
                   "the cells are of more than one type: " + types);
        var fewest = types.values().stream().mapToLong(Long::longValue).min().orElseThrow();
        var most = types.values().stream().mapToLong(Long::longValue).max().orElseThrow();
        assertEquals((double) fewest / most, stats.tetTypeBalance);

        var ascii = debugger.toAsciiArt(3);
        for (var cell : cells) {
            assertTrue(ascii.contains("[T" + cell.type() + "] " + cell.tmIndex()), cell + " in " + ascii);
        }
    }

    private static Point3f centroid(Tet cell) {
        var sum = new Point3f();
        for (var vertex : cell.coordinates()) {
            sum.x += vertex.x / 4f;
            sum.y += vertex.y / 4f;
            sum.z += vertex.z / 4f;
        }
        return sum;
    }

    // Helper method to create a sample tetree
    private Tetree<LongEntityID, String> createSampleTetree() {
        var idGenerator = new SequentialLongIDGenerator();
        var tetree = new Tetree<LongEntityID, String>(idGenerator, 5, (byte) 4);
        
        // Add some points in different regions to create interesting structure
        // Cluster 1: Near origin
        tetree.insert(new Point3f(10, 10, 10), (byte) 3, "A1");
        tetree.insert(new Point3f(20, 20, 20), (byte) 3, "A2");
        tetree.insert(new Point3f(30, 30, 30), (byte) 3, "A3");
        
        // Cluster 2: Mid-range
        tetree.insert(new Point3f(100, 100, 100), (byte) 3, "B1");
        tetree.insert(new Point3f(110, 110, 110), (byte) 3, "B2");
        tetree.insert(new Point3f(120, 100, 100), (byte) 3, "B3");
        tetree.insert(new Point3f(100, 120, 100), (byte) 3, "B4");
        tetree.insert(new Point3f(100, 100, 120), (byte) 3, "B5");
        
        // Cluster 3: Far corner
        tetree.insert(new Point3f(200, 200, 200), (byte) 3, "C1");
        tetree.insert(new Point3f(210, 210, 210), (byte) 3, "C2");
        
        // Some scattered points
        tetree.insert(new Point3f(50, 150, 75), (byte) 3, "D1");
        tetree.insert(new Point3f(150, 50, 125), (byte) 3, "D2");
        tetree.insert(new Point3f(75, 75, 175), (byte) 3, "D3");
        
        return tetree;
    }
}