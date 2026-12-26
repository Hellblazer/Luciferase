/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.entity.*;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Random;

import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.adapt;
import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.awaitAdaptation;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for AdaptiveForest functionality
 */
public class AdaptiveForestTest {
    
    private AdaptiveForest<MortonKey, LongEntityID, String> adaptiveForest;
    private SequentialLongIDGenerator idGenerator;
    
    @BeforeEach
    void setUp() {
        idGenerator = new SequentialLongIDGenerator();
        
        // Create adaptive forest with low thresholds for testing
        var adaptationConfig = AdaptiveForest.AdaptationConfig.builder()
            .maxEntitiesPerTree(100)
            .minEntitiesPerTree(10)
            .densityThreshold(50.0f)
            .densityCheckInterval(10)
            .enableAutoSubdivision(true)
            .enableAutoMerging(true)
            .subdivisionStrategy(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.ADAPTIVE)
            .build();
            
        adaptiveForest = new AdaptiveForest<>(
            ForestConfig.defaultConfig(),
            adaptationConfig,
            idGenerator
        );
    }
    
    @AfterEach
    void tearDown() {
        if (adaptiveForest != null) {
            adaptiveForest.shutdown();
        }
    }
    
    @Test
    void testAdaptiveForestCreation() {
        assertNotNull(adaptiveForest);
        assertEquals(0, adaptiveForest.getTreeCount());
        assertEquals(0, adaptiveForest.getSubdivisionCount());
        assertEquals(0, adaptiveForest.getMergeCount());
    }
    
    @Test
    void testTreeAdditionWithDensityTracking() {
        // Add initial tree
        var tree = new Octree<LongEntityID, String>(idGenerator);
        var metadata = TreeMetadata.builder()
            .name("TestTree")
            .treeType(TreeMetadata.TreeType.OCTREE)
            .build();
            
        var treeId = adaptiveForest.addTree(tree, metadata);
        assertNotNull(treeId);
        assertEquals(1, adaptiveForest.getTreeCount());
        
        // Tree should have bounds initialized
        var treeNode = adaptiveForest.getTree(treeId);
        assertNotNull(treeNode);
        assertNotNull(treeNode.getGlobalBounds());
    }
    
    @Test
    void testEntityDensityTracking() {
        // Create tree
        var tree = new Octree<LongEntityID, String>(idGenerator);
        var treeId = adaptiveForest.addTree(tree);
        
        // Add entities and track density
        for (int i = 0; i < 50; i++) {
            var id = (LongEntityID) idGenerator.generateID();
            var pos = new Point3f(i % 10, i / 10, 0);
            tree.insert(id, pos, (byte)0, "Entity " + i);
            adaptiveForest.trackEntityInsertion(treeId, id, pos);
        }
        
        // Get statistics
        var stats = adaptiveForest.getAdaptationStatistics();
        assertNotNull(stats);
        assertTrue((Double) stats.get("averageDensity") > 0);
    }
    
    @Test
    void testSubdivisionStrategies() {
        // Test with octant subdivision
        var octantConfig = AdaptiveForest.AdaptationConfig.builder()
            .maxEntitiesPerTree(50)
            .subdivisionStrategy(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
            .build();
            
        var octantForest = new AdaptiveForest<MortonKey, LongEntityID, String>(
            ForestConfig.defaultConfig(),
            octantConfig,
            idGenerator
        );
        
        try {
            // Add tree and entities
            var tree = new Octree<LongEntityID, String>(idGenerator);
            var treeId = octantForest.addTree(tree);
            
            // Add many entities to trigger subdivision
            var random = new Random(100);
            for (int i = 0; i < 100; i++) {
                var id = (LongEntityID) idGenerator.generateID();
                var pos = new Point3f(
                    random.nextFloat() * 100,
                    random.nextFloat() * 100,
                    random.nextFloat() * 100
                );
                tree.insert(id, pos, (byte)0, "Entity " + i);
                octantForest.trackEntityInsertion(treeId, id, pos);
            }
            
            // Force adaptation check
            adapt(octantForest);

            assertEquals(1, octantForest.getSubdivisionCount());
            assertEquals(9, octantForest.getTreeCount(), "the parent and its eight octants");
            assertEquals(100, entitiesInChildren(octantForest, treeId));
        } finally {
            octantForest.shutdown();
        }
    }

    @Test
    void testBinarySubdivision() {
        // Test binary subdivision along X axis
        var binaryConfig = AdaptiveForest.AdaptationConfig.builder()
            .maxEntitiesPerTree(30)
            .subdivisionStrategy(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.BINARY_X)
            .densityCheckInterval(5)
            .build();
            
        var binaryForest = new AdaptiveForest<MortonKey, LongEntityID, String>(
            ForestConfig.defaultConfig(),
            binaryConfig,
            idGenerator
        );
        
        try {
            var tree = new Octree<LongEntityID, String>(idGenerator);
            var treeId = binaryForest.addTree(tree);
            
            // Add entities spread along X axis
            for (int i = 0; i < 50; i++) {
                var id = (LongEntityID) idGenerator.generateID();
                var pos = new Point3f(i * 2, 50, 50);
                tree.insert(id, pos, (byte)0, "Entity " + i);
                binaryForest.trackEntityInsertion(treeId, id, pos);
            }
            
            // The check made at the fiftieth insertion, the first past 45 entities, splits the tree
            awaitAdaptation(binaryForest);

            assertEquals(1, binaryForest.getSubdivisionCount());
            assertEquals(List.of(26, 24), childEntityCounts(binaryForest, treeId), "split at x = 50");
        } finally {
            binaryForest.shutdown();
        }
    }

    @Test
    void testAdaptiveSubdivisionStrategy() {
        // Test adaptive strategy selection based on variance
        var adaptiveConfig = AdaptiveForest.AdaptationConfig.builder()
            .maxEntitiesPerTree(40)
            .subdivisionStrategy(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.ADAPTIVE)
            .densityCheckInterval(5)
            .build();
            
        var adaptiveForest = new AdaptiveForest<MortonKey, LongEntityID, String>(
            ForestConfig.defaultConfig(),
            adaptiveConfig,
            idGenerator
        );
        
        try {
            var tree = new Octree<LongEntityID, String>(idGenerator);
            var treeId = adaptiveForest.addTree(tree);
            
            // Add entities with high variance in Z direction, one more than the threshold of 60
            for (int i = 0; i < 61; i++) {
                var id = (LongEntityID) idGenerator.generateID();
                var pos = new Point3f(50, 50, i * 1.5f);
                tree.insert(id, pos, (byte)0, "Entity " + i);
                adaptiveForest.trackEntityInsertion(treeId, id, pos);
            }
            
            // Should select binary Z subdivision
            adapt(adaptiveForest);

            assertEquals(1, adaptiveForest.getSubdivisionCount());
            assertEquals(List.of(34, 27), childEntityCounts(adaptiveForest, treeId), "split at z = 50");
        } finally {
            adaptiveForest.shutdown();
        }
    }

    @Test
    void testTreeMerging() {
        // Test merging of low-density trees
        var mergeConfig = AdaptiveForest.AdaptationConfig.builder()
            .minEntitiesPerTree(20)
            .enableAutoMerging(true)
            .densityThreshold(100.0f)
            .build();
            
        var mergeForest = new AdaptiveForest<MortonKey, LongEntityID, String>(
            ForestConfig.defaultConfig(),
            mergeConfig,
            idGenerator
        );
        
        try {
            // Create two adjacent low-density trees
            var tree1 = new Octree<LongEntityID, String>(idGenerator);
            var tree2 = new Octree<LongEntityID, String>(idGenerator);
            
            var tree1Id = mergeForest.addTree(tree1);
            var tree2Id = mergeForest.addTree(tree2);
            
            // Set adjacent bounds
            var tree1Node = mergeForest.getTree(tree1Id);
            var tree2Node = mergeForest.getTree(tree2Id);
            
            tree1Node.expandGlobalBounds(new EntityBounds(
                new Point3f(0, 0, 0),
                new Point3f(100, 100, 100)
            ));
            
            tree2Node.expandGlobalBounds(new EntityBounds(
                new Point3f(100, 0, 0),
                new Point3f(200, 100, 100)
            ));
            
            // Add few entities to each (below minimum)
            for (int i = 0; i < 5; i++) {
                var id = (LongEntityID) idGenerator.generateID();
                var pos = new Point3f(50, 50, i * 10);
                tree1.insert(id, pos, (byte)0, "Entity " + i);
                mergeForest.trackEntityInsertion(tree1Id, id, pos);
            }
            
            for (int i = 0; i < 5; i++) {
                var id = (LongEntityID) idGenerator.generateID();
                var pos = new Point3f(150, 50, i * 10);
                tree2.insert(id, pos, (byte)0, "Entity " + i);
                mergeForest.trackEntityInsertion(tree2Id, id, pos);
            }
            
            // Run the analysis the forest schedules every ten seconds
            mergeForest.performDensityAnalysis();

            assertEquals(1, mergeForest.getMergeCount());
            assertEquals(1, mergeForest.getTreeCount());
            assertEquals(10, mergeForest.getAllTrees().get(0).getSpatialIndex().entityCount());
        } finally {
            mergeForest.shutdown();
        }
    }

    @Test
    void testAdaptationToggle() {
        // Test enabling/disabling adaptation
        assertTrue(adaptiveForest.getAdaptationStatistics().get("adaptationEnabled").equals(true));
        
        adaptiveForest.setAdaptationEnabled(false);
        assertFalse((Boolean) adaptiveForest.getAdaptationStatistics().get("adaptationEnabled"));
        
        adaptiveForest.setAdaptationEnabled(true);
        assertTrue((Boolean) adaptiveForest.getAdaptationStatistics().get("adaptationEnabled"));
    }
    
    @Test
    void testKMeansSubdivision() {
        // Test k-means clustering subdivision
        var kmeansConfig = AdaptiveForest.AdaptationConfig.builder()
            .maxEntitiesPerTree(50)
            .subdivisionStrategy(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.K_MEANS)
            .build();
            
        var kmeansForest = new AdaptiveForest<MortonKey, LongEntityID, String>(
            ForestConfig.defaultConfig(),
            kmeansConfig,
            idGenerator
        );
        
        try {
            var tree = new Octree<LongEntityID, String>(idGenerator);
            var treeId = kmeansForest.addTree(tree);
            
            // Add entities in clusters
            var random = new Random(90);
            // Cluster 1: around (25, 25, 25)
            for (int i = 0; i < 30; i++) {
                var id = (LongEntityID) idGenerator.generateID();
                var pos = new Point3f(
                    25 + (random.nextFloat() * 10 - 5),
                    25 + (random.nextFloat() * 10 - 5),
                    25 + (random.nextFloat() * 10 - 5)
                );
                tree.insert(id, pos, (byte)0, "Entity " + i);
                kmeansForest.trackEntityInsertion(treeId, id, pos);
            }
            
            // Cluster 2: around (75, 75, 75)
            for (int i = 30; i < 60; i++) {
                var id = (LongEntityID) idGenerator.generateID();
                var pos = new Point3f(
                    75 + (random.nextFloat() * 10 - 5),
                    75 + (random.nextFloat() * 10 - 5),
                    75 + (random.nextFloat() * 10 - 5)
                );
                tree.insert(id, pos, (byte)0, "Entity " + i);
                kmeansForest.trackEntityInsertion(treeId, id, pos);
            }
            
            // Cluster 3: around (25, 75, 25)
            for (int i = 60; i < 90; i++) {
                var id = (LongEntityID) idGenerator.generateID();
                var pos = new Point3f(
                    25 + (random.nextFloat() * 10 - 5),
                    75 + (random.nextFloat() * 10 - 5),
                    25 + (random.nextFloat() * 10 - 5)
                );
                tree.insert(id, pos, (byte)0, "Entity " + i);
                kmeansForest.trackEntityInsertion(treeId, id, pos);
            }
            
            // Should trigger k-means subdivision
            adapt(kmeansForest);

            assertEquals(1, kmeansForest.getSubdivisionCount());
            var root = kmeansForest.getTree(treeId);
            assertFalse(root.getChildTreeIds().isEmpty(), "the tree was split");
            assertEquals(90, root.getSpatialIndex().entityCount() + entitiesInChildren(kmeansForest, treeId),
                         "no entity was lost");
        } finally {
            kmeansForest.shutdown();
        }
    }

    @Test
    void testConfigurationBuilder() {
        // Test configuration builder
        var config = AdaptiveForest.AdaptationConfig.builder()
            .maxEntitiesPerTree(5000)
            .minEntitiesPerTree(50)
            .densityThreshold(200.0f)
            .minTreeVolume(10.0f)
            .maxTreeVolume(1000000.0f)
            .densityCheckInterval(500)
            .enableAutoSubdivision(false)
            .enableAutoMerging(true)
            .subdivisionStrategy(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.BINARY_Y)
            .build();
            
        assertEquals(5000, config.getMaxEntitiesPerTree());
        assertEquals(50, config.getMinEntitiesPerTree());
        assertEquals(200.0f, config.getDensityThreshold());
        assertEquals(10.0f, config.getMinTreeVolume());
        assertEquals(1000000.0f, config.getMaxTreeVolume());
        assertEquals(500, config.getDensityCheckInterval());
        assertFalse(config.isAutoSubdivisionEnabled());
        assertTrue(config.isAutoMergingEnabled());
        assertEquals(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.BINARY_Y,
                    config.getSubdivisionStrategy());
    }

    @Test
    void testClockInjectionDeterminesEventTimestamp() {
        // Inject a fixed TestClock so ForestEvent timestamps are deterministic
        var testClock = new TestClock(42_000L);
        adaptiveForest.setClock(testClock);

        // Collect TreeAdded events
        List<ForestEvent> captured = new ArrayList<>();
        adaptiveForest.addEventListener(captured::add);

        // addTree uses clock.currentTimeMillis() for the TreeAdded timestamp
        var tree = new Octree<LongEntityID, String>(idGenerator);
        var metadata = TreeMetadata.builder()
            .name("ClockTestTree")
            .treeType(TreeMetadata.TreeType.OCTREE)
            .build();
        adaptiveForest.addTree(tree, metadata);

        // Advance clock and add a second tree — its event must carry the new time
        testClock.setTime(99_000L);
        var tree2 = new Octree<LongEntityID, String>(idGenerator);
        var metadata2 = TreeMetadata.builder()
            .name("ClockTestTree2")
            .treeType(TreeMetadata.TreeType.OCTREE)
            .build();
        adaptiveForest.addTree(tree2, metadata2);

        var addedEvents = captured.stream()
            .filter(e -> e instanceof ForestEvent.TreeAdded)
            .map(e -> (ForestEvent.TreeAdded) e)
            .toList();

        assertEquals(2, addedEvents.size(), "Expected 2 TreeAdded events");
        assertEquals(42_000L, addedEvents.get(0).timestamp(),
            "First TreeAdded must use injected clock time 42000");
        assertEquals(99_000L, addedEvents.get(1).timestamp(),
            "Second TreeAdded must use advanced clock time 99000");
    }

    /** A tree with no tree bounds cannot be cut into tetrahedra, and is not cut into anything else. */
    @Test
    void tetrahedralSubdivisionOfATreeWithoutBoundsFallsBackToOctants() throws Exception {
        assertSubdividedInto(8, null);
    }

    /** The six tetrahedra of a box tile it whatever its sign. */
    @Test
    void tetrahedralSubdivisionOfBoundsBelowZeroMakesSixTetrahedra() throws Exception {
        assertSubdividedInto(6, new EntityBounds(new Point3f(-10, 0, 0), new Point3f(54, 64, 64)));
    }

    /** And whatever its size: a box need not fit the tetrahedral grid's domain. */
    @Test
    void tetrahedralSubdivisionOfBoundsWiderThanTheDomainMakesSixTetrahedra() throws Exception {
        assertSubdividedInto(6, new EntityBounds(new Point3f(0, 0, 0), new Point3f(3_000_000, 64, 64)));
    }

    /** A region of side 1 around a point inside the domain. */
    private static Spatial.Cube at(Point3f p) {
        return new Spatial.Cube(Math.max(0, p.x - 0.5f), Math.max(0, p.y - 0.5f), Math.max(0, p.z - 0.5f), 1);
    }

    private static List<Integer> childEntityCounts(AdaptiveForest<MortonKey, LongEntityID, String> forest,
                                                   String treeId) {
        return forest.getTree(treeId)
                     .getChildTreeIds()
                     .stream()
                     .map(child -> forest.getTree(child).getSpatialIndex().entityCount())
                     .toList();
    }

    private static int entitiesInChildren(AdaptiveForest<MortonKey, LongEntityID, String> forest, String treeId) {
        return childEntityCounts(forest, treeId).stream().mapToInt(Integer::intValue).sum();
    }

    private void assertSubdividedInto(int children, EntityBounds bounds) throws Exception {
        var config = AdaptiveForest.AdaptationConfig.builder()
            .subdivisionStrategy(AdaptiveForest.AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL)
            .build();
        var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config,
                                                                         idGenerator);
        try {
            var parent = forest.addTree(new Octree<LongEntityID, String>(idGenerator));
            var tree = forest.getTree(parent);
            if (bounds != null) {
                tree.expandGlobalBounds(bounds);
                tree.setTreeBounds(new CubicBounds(bounds));
            }
            // inside every box this is asked about, and inside the index's domain
            var random = new Random(31);
            var entities = new LinkedHashMap<LongEntityID, Point3f>();
            for (int i = 0; i < 60; i++) {
                var id = idGenerator.generateID();
                var pos = new Point3f(random.nextFloat() * 50, random.nextFloat() * 60, random.nextFloat() * 60);
                tree.getSpatialIndex().insert(id, pos, (byte) 0, "e");
                forest.trackEntityInsertion(parent, id, pos);
                entities.put(id, pos);
            }
            var step = AdaptiveForest.class.getDeclaredMethod("considerSubdivision", String.class);
            step.setAccessible(true);

            step.invoke(forest, parent);

            assertEquals(1 + children, forest.getTreeCount(), "the parent and its children");
            assertEquals(0, tree.getSpatialIndex().entityCount(), "the parent hands every entity on");
            entities.forEach((id, pos) -> {
                var holders = tree.getChildTreeIds()
                                  .stream()
                                  .map(forest::getTree)
                                  .filter(child -> child.getSpatialIndex().containsEntity(id))
                                  .toList();
                assertEquals(1, holders.size(), "trees that hold the entity at " + pos);
                assertTrue(forest.findEntitiesInRegion(at(pos)).contains(id), "a region query finds " + pos);
            });
        } finally {
            forest.shutdown();
        }
    }
}
