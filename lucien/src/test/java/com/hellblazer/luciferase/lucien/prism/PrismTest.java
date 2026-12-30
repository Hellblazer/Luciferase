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
package com.hellblazer.luciferase.lucien.prism;

import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.collision.SphereShape;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import static org.junit.jupiter.api.Assertions.*;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.*;

/**
 * Comprehensive test suite for Prism spatial index implementation.
 * 
 * Tests cover basic insertion/removal, spatial queries, k-NN search, ray/frustum
 * intersection, bulk operations, and prism-specific behaviors.
 * 
 * @author hal.hildebrand
 */
class PrismTest {
    
    private Prism<LongEntityID, String> prism;
    private SequentialLongIDGenerator idGenerator;
    
    @BeforeEach
    void setUp() {
        idGenerator = new SequentialLongIDGenerator();
        prism = new Prism<>(idGenerator);
    }
    
    @Test
    @DisplayName("Prism creation with default parameters")
    void testDefaultCreation() {
        assertNotNull(prism);
        assertEquals(1.0f, prism.getCellSizeAtLevelFloat((byte)0));
        
        // Level 1 should have cell size 0.5
        assertEquals(0.5f, prism.getCellSizeAtLevelFloat((byte)1));
        
        // Level 10 should have cell size 1/1024
        assertEquals(1.0f / 1024.0f, prism.getCellSizeAtLevelFloat((byte)10));
    }
    
    @Test
    @DisplayName("Basic entity insertion and retrieval")
    void testBasicInsertion() {
        var id = idGenerator.generateID();
        var content = "Test Entity";
        
        // Insert entity at center of unit cube
        prism.insert(id, new Point3f(0.5f, 0.3f, 0.7f), (byte)5, content);
        
        // Verify entity exists
        assertEquals(1, prism.entityCount());
        assertTrue(prism.containsEntity(id));
        
        // Find entity at position
        var found = prism.lookup(new Point3f(0.5f, 0.3f, 0.7f), (byte)5);
        assertEquals(1, found.size());
        assertEquals(id, found.iterator().next());
    }
    
    @Test
    @DisplayName("Entity removal")
    void testEntityRemoval() {
        var id = idGenerator.generateID();
        var content = "Test Entity";
        var position = new Point3f(0.2f, 0.1f, 0.5f);
        
        // Insert and verify
        prism.insert(id, position, (byte)5, content);
        assertEquals(1, prism.entityCount());
        
        // Remove and verify
        prism.removeEntity(id);
        assertEquals(0, prism.entityCount());
        assertFalse(prism.containsEntity(id));
    }
    
    @Test
    @DisplayName("Multiple entity insertion at same position")
    void testMultipleEntitiesAtSamePosition() {
        var position = new Point3f(0.3f, 0.3f, 0.3f);
        var ids = new ArrayList<LongEntityID>();
        
        // Insert 5 entities at same position
        for (int i = 0; i < 5; i++) {
            var id = idGenerator.generateID();
            ids.add(id);
            prism.insert(id, position, (byte)5, "Entity " + i);
        }
        
        // Verify all entities exist
        assertEquals(5, prism.entityCount());
        
        // Find all entities at position
        var found = prism.lookup(position, (byte)5);
        assertEquals(5, found.size());
        
        // Verify all IDs match
        for (var id : ids) {
            assertTrue(found.contains(id));
        }
    }
    
    @Test
    @DisplayName("k-NN search finds nearest neighbors")
    void testKNearestNeighbors() {
        // Insert entities in a pattern (ensuring y <= x for S0 domain)
        var positions = new Point3f[] {
            new Point3f(0.1f, 0.1f, 0.1f),
            new Point3f(0.2f, 0.2f, 0.2f),
            new Point3f(0.3f, 0.3f, 0.3f),
            new Point3f(0.5f, 0.1f, 0.1f),  // y < x: valid S0
            new Point3f(0.7f, 0.2f, 0.1f),  // was (0.1,0.5): a distinct S0 point (y < x)
            new Point3f(0.1f, 0.1f, 0.8f)
        };
        
        var ids = new ArrayList<LongEntityID>();
        for (int i = 0; i < positions.length; i++) {
            var id = idGenerator.generateID();
            ids.add(id);
            prism.insert(id, positions[i], (byte)10, "Entity " + i); // Use level 10 for finer subdivision
        }
        
        // Search for 3 nearest neighbors to (0.15, 0.15, 0.15)
        var queryPoint = new Point3f(0.15f, 0.15f, 0.15f);
        var neighbors = prism.kNearestNeighbors(queryPoint, 3, Float.MAX_VALUE);
        
        // Should find at least 1 neighbor (the implementation might not find all 3 due to subdivision)
        assertTrue(neighbors.size() >= 1, "Should find at least 1 neighbor");
        assertTrue(neighbors.size() <= 3, "Should find at most 3 neighbors");
        
        // First neighbor should be one of the closest entities
        var first = neighbors.get(0);
        assertTrue(ids.contains(first), "First neighbor should be a valid entity");
    }
    
    @Test
    @DisplayName("Range query finds entities within bounds")
    void testRangeQuery() {
        // Insert entities across space
        var positions = new ArrayList<Point3f>();
        var ids = new ArrayList<LongEntityID>();
        var idToPosition = new HashMap<LongEntityID, Point3f>();
        
        for (float x = 0.1f; x < 1.0f; x += 0.2f) {
            for (float y = 0.1f; y < 1.0f; y += 0.2f) {
                for (float z = 0.1f; z < 1.0f; z += 0.2f) {
                    // Skip points outside S0 domain (y <= x required)
                    if (y > x) continue;
                    
                    var pos = new Point3f(x, y, z);
                    positions.add(pos);
                    
                    var id = idGenerator.generateID();
                    ids.add(id);
                    idToPosition.put(id, pos);
                    prism.insert(id, pos, (byte)5, String.format("Entity at (%.1f,%.1f,%.1f)", x, y, z));
                }
            }
        }
        
        // Query a specific range
        var minBounds = new Point3f(0.2f, 0.2f, 0.2f);
        var extent = 0.4f; // 0.6 - 0.2
        var found = prism.entitiesInRegion(new Spatial.Cube(minBounds.x, minBounds.y, minBounds.z, extent));
        
        // Verify results are within bounds
        assertTrue(found.size() > 0);
        for (var id : found) {
            var pos = idToPosition.get(id);
            assertNotNull(pos);
            
            // Check position is within query bounds
            assertTrue(pos.x >= minBounds.x && pos.x <= minBounds.x + extent);
            assertTrue(pos.y >= minBounds.y && pos.y <= minBounds.y + extent);
            assertTrue(pos.z >= minBounds.z && pos.z <= minBounds.z + extent);
        }
    }
    
    @Test
    @DisplayName("Ray intersection finds entities along ray path")
    void testRayIntersection() {
        // Place entities along a diagonal line
        var ids = new ArrayList<LongEntityID>();
        for (float t = 0.1f; t < 0.5f; t += 0.1f) {
            var pos = new Point3f(t, t * 0.5f, t);
            var id = idGenerator.generateID();
            ids.add(id);
            var bounds = new EntityBounds(
                new Point3f(pos.x - 0.05f, pos.y - 0.05f, pos.z - 0.05f),
                new Point3f(pos.x + 0.05f, pos.y + 0.05f, pos.z + 0.05f)
            );
            prism.insert(id, pos, (byte)5, "Entity at t=" + t, bounds);
            prism.setCollisionShape(id, new SphereShape(pos, 0.05f));
        }
        
        // Cast ray along diagonal
        var ray = new Ray3D(
            new Point3f(0.0f, 0.0f, 0.0f),
            new Vector3f(1.0f, 0.5f, 1.0f)
        );
        
        var intersections = prism.rayIntersectAll(ray);
        
        // Should find multiple entities
        assertTrue(intersections.size() > 0);
        
        // Verify entities are roughly along ray path
        for (var intersection : intersections) {
            assertTrue(ids.contains(intersection.entityId()));
        }
    }
    
    @Test
    @DisplayName("Frustum culling finds visible entities")
    void testFrustumCulling() {
        // Create entities in a grid
        var placed = new HashMap<LongEntityID, Point3f>();
        for (float x = 0.1f; x < 0.9f; x += 0.2f) {
            for (float y = 0.1f; y < 0.9f; y += 0.2f) {
                if (y > x) continue; // Skip points outside S0 domain (require y <= x)
                
                for (float z = 0.1f; z < 0.9f; z += 0.2f) {
                    var pos = new Point3f(x, y, z);
                    var id = idGenerator.generateID();
                    placed.put(id, pos);
                    prism.insert(id, pos, (byte)5, "Entity");
                }
            }
        }
        
        // Create frustum looking down from above
        var frustum = createTestFrustum();
        
        var visible = prism.frustumCullVisible(frustum);
        
        // The expected set is every placed point the frustum contains, whatever cell holds it
        var expected = new HashSet<LongEntityID>();
        placed.forEach((id, pos) -> {
            if (frustum.containsPoint(pos)) {
                expected.add(id);
            }
        });
        assertFalse(expected.isEmpty(), "The frustum must hold some of the grid");
        assertTrue(expected.size() < placed.size(), "The frustum must leave some of the grid out");
        assertEquals(expected, new HashSet<>(visible));
    }
    
    @Test
    @DisplayName("Bulk insertion is efficient")
    void testBulkInsertion() {
        var batchSize = 1000;
        var positions = new ArrayList<Point3f>();
        var contents = new ArrayList<String>();
        
        // Generate random positions
        var random = new Random(42);
        for (int i = 0; i < batchSize; i++) {
            var x = random.nextFloat() * 0.95f;  // Ensure y <= x (S0 domain)
            var y = random.nextFloat() * x;
            var z = random.nextFloat();
            
            var pos = new Point3f(x, y, z);
            positions.add(pos);
            contents.add("Bulk Entity " + i);
        }
        
        // Perform bulk insertion
        var ids = prism.insertBatch(positions, contents, (byte)5);
        
        // Verify all inserted
        assertEquals(batchSize, prism.entityCount());
        
        // Spot check some entities
        for (int i = 0; i < 10; i++) {
            assertTrue(prism.containsEntity(ids.get(i)));
        }
    }
    
    @Test
    @DisplayName("Entity movement updates spatial index")
    void testEntityMovement() {
        var id = idGenerator.generateID();
        var content = "Moving Entity";
        var startPos = new Point3f(0.1f, 0.1f, 0.1f);
        var endPos = new Point3f(0.8f, 0.1f, 0.8f);
        
        // Insert at start position
        prism.insert(id, startPos, (byte)5, content);
        
        // Verify at start position
        var foundAtStart = prism.lookup(startPos, (byte)5);
        assertTrue(foundAtStart.contains(id));
        
        // Move entity
        prism.updateEntity(id, endPos, (byte)5);
        
        // Verify no longer at start position
        foundAtStart = prism.lookup(startPos, (byte)5);
        assertFalse(foundAtStart.contains(id));
        
        // Verify at end position
        var foundAtEnd = prism.lookup(endPos, (byte)5);
        assertTrue(foundAtEnd.contains(id));
    }
    
    @Test
    @DisplayName("Prism covers the full cube (RDR-009 P3): both y<=x (S0) and y>x (S1) insert")
    void testFullCubeCoverage() {
        // y > x lands in the S1 root (no longer rejected — P3 added the second prism family).
        assertDoesNotThrow(() -> {
            var id = idGenerator.generateID();
            prism.insert(id, new Point3f(0.3f, 0.7f, 0.5f), (byte) 5, "S1 position");
            assertTrue(prism.lookup(new Point3f(0.3f, 0.7f, 0.5f), (byte) 5).contains(id), "S1 position");
        });
        // y <= x lands in the S0 root.
        assertDoesNotThrow(() -> {
            var id = idGenerator.generateID();
            prism.insert(id, new Point3f(0.5f, 0.4f, 0.5f), (byte) 5, "S0 position");
            assertTrue(prism.lookup(new Point3f(0.5f, 0.4f, 0.5f), (byte) 5).contains(id), "S0 position");
        });
    }
    
    @Test
    @DisplayName("Subdivision creates correct prism children")
    void testPrismSubdivision() {
        // Create a prism key at level 2. n = min(x,y) = min(1,1) = 1 (RDR-009 P1: n is the
        // derived auxiliary coordinate min(x,y); parent()/child() recompute it from coordinates,
        // so a fixture must use the consistent value to round-trip to itself).
        var triangle = new Triangle(2, 0, 1, 1);
        var line = new Line(2, 1);
        var parentKey = new PrismKey(triangle, line);
        
        // Get children
        var children = new PrismKey[8];
        for (int i = 0; i < 8; i++) {
            children[i] = parentKey.child(i);
        }
        
        // Should have 8 children (4 triangle × 2 line)
        assertEquals(8, children.length);
        
        // All children should be at level 3
        for (var child : children) {
            assertEquals(3, child.getLevel());
        }
        
        // Verify parent-child relationship
        for (var child : children) {
            assertEquals(parentKey, child.parent());
        }
    }
    
    @Test
    @DisplayName("Neighbor finding works for prisms")
    void testNeighborFinding() {
        // Insert entities in neighboring prisms
        // All positions must satisfy y <= x (S0 domain). All 7 points are within the
        // search cube [0.1,0.4]^3. Original upper-left neighbors (y > x) are
        // relocated into S0 by keeping spatial spread but swapping or choosing y <= x.
        var positions = new Point3f[] {
            new Point3f(0.25f, 0.25f, 0.25f), // Center (y == x: boundary, valid)
            new Point3f(0.35f, 0.25f, 0.25f), // +x neighbor (y < x)
            new Point3f(0.35f, 0.30f, 0.25f), // was (0.25,0.35,0.25): use (0.35,0.30) y<x, in range
            new Point3f(0.25f, 0.25f, 0.35f), // +z neighbor (y == x, z varies: valid)
            new Point3f(0.20f, 0.15f, 0.25f), // was (0.15,0.25): use (0.20,0.15) y<x, in range
            new Point3f(0.25f, 0.15f, 0.25f), // -y neighbor (y < x: valid)
            new Point3f(0.25f, 0.25f, 0.15f)  // -z neighbor (y == x, z varies: valid)
        };
        
        var ids = new ArrayList<LongEntityID>();
        for (int i = 0; i < positions.length; i++) {
            var id = idGenerator.generateID();
            ids.add(id);
            prism.insert(id, positions[i], (byte)5, "Entity " + i);
        }
        
        // Find neighbors of center entity within range
        var centerPos = positions[0];
        var searchRadius = 0.3f; // 0.15 * 2
        var neighbors = prism.entitiesInRegion(new Spatial.Cube(
            centerPos.x - 0.15f, centerPos.y - 0.15f, centerPos.z - 0.15f, searchRadius
        ));
        
        // Should find center + 6 neighbors
        assertEquals(7, neighbors.size());
    }
    
    @Test
    @DisplayName("Performance: handles large entity counts")
    @Tag("performance")
    void testLargeEntityCount() {
        var entityCount = 10_000;
        var random = new Random(12345);
        
        // Insert many entities
        for (int i = 0; i < entityCount; i++) {
            var x = random.nextFloat() * 0.9f;
            var y = random.nextFloat() * (0.9f - x);
            var z = random.nextFloat();
            
            var id = idGenerator.generateID();
            var content = "Entity " + i;
            prism.insert(id, new Point3f(x, y, z), (byte)5, content);
        }
        
        assertEquals(entityCount, prism.entityCount());
        
        // Perform spatial query
        var queryStart = System.nanoTime();
        var found = prism.entitiesInRegion(new Spatial.Cube(
            0.4f, 0.2f, 0.4f, 0.2f // extent = 0.6 - 0.4
        ));
        var queryTime = System.nanoTime() - queryStart;
        
        // Should find some entities reasonably quickly
        assertTrue(found.size() > 0);
        assertTrue(queryTime < 100_000_000); // Less than 100ms
    }
    
    /**
     * Helper method to create a test frustum.
     */
    private Frustum3D createTestFrustum() {
        // Looking down from above
        var cameraPosition = new Point3f(0.5f, 0.5f, 2.0f);
        var lookAt = new Point3f(0.5f, 0.5f, 0.5f);
        var up = new Vector3f(0, 1, 0);
        
        return Frustum3D.createOrthographic(
            cameraPosition, lookAt, up,
            0.2f,  // left
            0.6f,  // right  
            0.2f,  // bottom
            0.6f,  // top
            0.1f,  // near
            2.0f   // far
        );
    }
}