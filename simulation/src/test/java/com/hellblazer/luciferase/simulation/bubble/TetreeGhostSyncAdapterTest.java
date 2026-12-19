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
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.behavior.FlockingBehavior;
import com.hellblazer.luciferase.simulation.bubble.EntityPhysicsManager;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.ghost.GhostBoundarySync;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for TetreeGhostSyncAdapter with tetrahedral topology.
 * <p>
 * This test suite validates:
 * - Bounds-overlap neighbor detection (not distance-based)
 * - Variable neighbor count (4-12, not fixed 8)
 * - Ghost creation and expiration (TTL-based)
 * - Memory limits (1000 ghosts per neighbor)
 * - Performance (<16ms per tick)
 * - Thread safety
 *
 * @author hal.hildebrand
 */
class TetreeGhostSyncAdapterTest {

    private TetreeBubbleGrid bubbleGrid;
    private TetreeNeighborFinder neighborFinder;
    private TetreeGhostSyncAdapter adapter;

    @BeforeEach
    void setUp() {
        bubbleGrid = new TetreeBubbleGrid((byte) 2);
        // Create 9 bubbles distributed across levels 0-2
        TetreeBubbleFactory.createBubbles(bubbleGrid, 9, (byte) 2, 100);
        neighborFinder = bubbleGrid.getNeighborFinder();
    }

    @Test
    void testConstructorWithTetreeNeighborFinder() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        assertNotNull(adapter);
        assertEquals(0, adapter.getTotalGhostCount(), "Should start with no ghosts");
    }

    @Test
    void testConstructor_NullBubbleGrid() {
        assertThrows(NullPointerException.class, () -> {
            new TetreeGhostSyncAdapter(null, neighborFinder);
        });
    }

    @Test
    void testConstructor_NullNeighborFinder() {
        assertThrows(NullPointerException.class, () -> {
            new TetreeGhostSyncAdapter(bubbleGrid, null);
        });
    }

    @Test
    void testFindBoundaryNeighbors_OverlapDetection() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubbles = new ArrayList<>(bubbleGrid.getAllBubbles());
        assertTrue(bubbles.size() >= 2, "grid must have at least two bubbles");
        var bubble1 = bubbles.get(0);
        var bubble2 = bubbles.get(1);

        // Add entities near boundary
        var pos1 = new Point3f(5.0f, 5.0f, 5.0f);
        var pos2 = new Point3f(5.1f, 5.1f, 5.1f);
        bubble1.addEntity("entity1", pos1, new Object());
        bubble2.addEntity("entity2", pos2, new Object());

        // A ghost goes to exactly the bounds-overlapping neighbours that contain (or are within the AOI of) the entity
        var expected1 = recipients(bubbleGrid, bubble1, pos1);
        var expected2 = recipients(bubbleGrid, bubble2, pos2);
        assertFalse(expected1.isEmpty(), "scenario must exercise ghost creation for entity1");

        // Process boundary entities; ghosts are delivered when the bucket completes
        adapter.processBoundaryEntities(1L);
        assertEquals(0, adapter.getTotalGhostCount(), "nothing is delivered before onBucketComplete");
        adapter.onBucketComplete(1L);

        assertEquals(expected1, holders(bubbleGrid, "entity1"), "entity1 ghost recipients");
        assertEquals(expected2, holders(bubbleGrid, "entity2"), "entity2 ghost recipients");
        assertEquals(expected1.size() + expected2.size(), adapter.getTotalGhostCount());
    }

    @Test
    void testProcessBoundaryEntities_CreatesGhosts() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubble = new ArrayList<>(bubbleGrid.getAllBubbles()).get(0);

        // Add entities near center of bubble
        var pos1 = new Point3f(10.0f, 10.0f, 10.0f);
        var pos2 = new Point3f(10.5f, 10.5f, 10.5f);
        bubble.addEntity("entity1", pos1, new Object());
        bubble.addEntity("entity2", pos2, new Object());

        var expected1 = recipients(bubbleGrid, bubble, pos1);
        var expected2 = recipients(bubbleGrid, bubble, pos2);
        assertFalse(expected1.isEmpty(), "scenario must exercise ghost creation");

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        assertEquals(expected1, holders(bubbleGrid, "entity1"));
        assertEquals(expected2, holders(bubbleGrid, "entity2"));
        assertEquals(expected1.size() + expected2.size(), adapter.getTotalGhostCount());
        // The source bubble never holds a ghost of its own entity
        assertTrue(adapter.getGhostsForBubble(bubble.id()).isEmpty());
    }

    @Test
    void testGhostExpiration_AfterTTL() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubble = new ArrayList<>(bubbleGrid.getAllBubbles()).get(0);
        var pos = new Point3f(10.0f, 10.0f, 10.0f);
        bubble.addEntity("entity1", pos, new Object());
        var expectedGhosts = recipients(bubbleGrid, bubble, pos).size();
        assertTrue(expectedGhosts > 0, "scenario must exercise ghost creation");

        // Create ghosts at bucket 1
        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);
        assertEquals(expectedGhosts, adapter.getTotalGhostCount(), "ghosts delivered at bucket 1");

        // A ghost created at bucket 1 expires when bucket - GHOST_TTL_BUCKETS (5) > 1, i.e. at bucket 7
        for (long bucket = 2; bucket <= 6; bucket++) {
            adapter.onBucketComplete(bucket);
            assertEquals(expectedGhosts, adapter.getTotalGhostCount(),
                         "ghost must still be live at bucket " + bucket);
        }

        adapter.onBucketComplete(7L);
        assertEquals(0, adapter.getTotalGhostCount(), "ghosts must expire after the 5-bucket TTL");
    }

    @Test
    void testMemoryLimit_EnforceMax1000PerNeighbor() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubble = new ArrayList<>(bubbleGrid.getAllBubbles()).get(0);

        // Add many entities to trigger memory limit
        var positions = new ArrayList<Point3f>();
        for (int i = 0; i < 1500; i++) {
            var x = 10.0f + (i % 10) * 0.1f;
            var y = 10.0f + (i / 10 % 10) * 0.1f;
            var z = 10.0f + (i / 100) * 0.1f;
            var pos = new Point3f(x, y, z);
            positions.add(pos);
            bubble.addEntity("entity" + i, pos, new Object());
        }

        // Every entity needs a ghost on the same set of neighbours
        var recipients = recipients(bubbleGrid, bubble, positions.get(0));
        assertFalse(recipients.isEmpty(), "scenario must exercise ghost creation");
        for (var pos : positions) {
            assertEquals(recipients, recipients(bubbleGrid, bubble, pos));
        }

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        // GhostBoundarySync.MAX_GHOSTS_PER_NEIGHBOR (1000) caps each recipient: 1500 offered, 1000 kept
        for (var b : bubbleGrid.getAllBubbles()) {
            var expected = recipients.contains(b.id()) ? GhostBoundarySync.MAX_GHOSTS_PER_NEIGHBOR : 0;
            assertEquals(expected, adapter.getGhostsForBubble(b.id()).size(), "ghosts held by " + b.id());
        }
        assertEquals(recipients.size() * GhostBoundarySync.MAX_GHOSTS_PER_NEIGHBOR, adapter.getTotalGhostCount());
    }

    @Test
    void testMultiNeighborGhosts_Variable4To12Neighbors() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        // Each bubble's expected-neighbour count is its bounds-overlapping adjacent leaves (at most 12)
        int withNeighbors = 0;
        for (var bubble : bubbleGrid.getAllBubbles()) {
            var health = adapter.getHealth(bubble.id());
            assertNotNull(health, "every bubble must have a health record");
            int expectedNeighbors = health.getExpectedNeighbors();
            assertEquals(adapter.findBoundaryNeighbors(bubble).size(), expectedNeighbors,
                         "expected neighbours must equal the bounds-overlapping adjacent leaves");
            assertTrue(expectedNeighbors <= 12, "Expected neighbor count should be 0-12, got: " + expectedNeighbors);
            if (expectedNeighbors > 0) {
                withNeighbors++;
            }
        }
        assertTrue(withNeighbors > 0, "the topology must have neighbouring bubbles");
    }

    @Test
    void testGhostSyncMetrics_Tracking() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubble = new ArrayList<>(bubbleGrid.getAllBubbles()).get(0);
        var pos = new Point3f(10.0f, 10.0f, 10.0f);
        bubble.addEntity("entity1", pos, new Object());
        var expected = recipients(bubbleGrid, bubble, pos);
        assertFalse(expected.isEmpty(), "scenario must exercise ghost creation");

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        assertEquals(expected.size(), adapter.getTotalGhostCount(), "one ghost per recipient");

        // Per-bubble metrics: each recipient holds exactly one ghost of entity1, everyone else none
        for (var b : bubbleGrid.getAllBubbles()) {
            var ghosts = adapter.getGhostsForBubble(b.id());
            assertEquals(expected.contains(b.id()) ? 1 : 0, ghosts.size(), "ghosts held by " + b.id());
            for (var ghost : ghosts) {
                assertEquals("entity1", ghost.entityId().toString());
            }
        }
    }

    @Test
    void testNeighborVariability_DifferentLevels() {
        // Create bubbles at different levels
        var grid = new TetreeBubbleGrid((byte) 3);
        TetreeBubbleFactory.createBubbles(grid, 20, (byte) 3, 100);

        var finder = grid.getNeighborFinder();
        adapter = new TetreeGhostSyncAdapter(grid, finder);

        // Verify neighbor counts vary by level
        var neighborCounts = new HashSet<Integer>();
        for (var bubble : grid.getAllBubbles()) {
            var health = adapter.getHealth(bubble.id());
            assertNotNull(health, "every bubble must have a health record");
            assertEquals(adapter.findBoundaryNeighbors(bubble).size(), health.getExpectedNeighbors());
            neighborCounts.add(health.getExpectedNeighbors());
        }

        // Bubbles at different levels have different adjacency, so the counts must not all agree
        assertTrue(neighborCounts.size() >= 2, "neighbour counts must vary across levels, got " + neighborCounts);
    }

    @Test
    void testBoundsOverlapDetection_Conservative() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubble1 = new ArrayList<>(bubbleGrid.getAllBubbles()).get(0);

        // Add an entity that may or may not trigger overlap
        var pos = new Point3f(5.0f, 5.0f, 5.0f);
        bubble1.addEntity("e1", pos, new Object());
        var expected = recipients(bubbleGrid, bubble1, pos);
        assertFalse(expected.isEmpty(), "scenario must exercise ghost creation");

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        // Ghosts only go to bounds-overlapping adjacent leaves (a conservative superset of true face
        // neighbours), and to exactly those that contain or are near the entity
        var held = holders(bubbleGrid, "e1");
        assertTrue(adapter.findBoundaryNeighbors(bubble1).containsAll(held),
                   "ghost holders must be boundary neighbours of the source");
        assertEquals(expected, held);
        assertEquals(expected.size(), adapter.getTotalGhostCount());
    }

    @Test
    void testThreadSafety_ConcurrentGhostOps() throws Exception {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubbles = new ArrayList<>(bubbleGrid.getAllBubbles());
        assertFalse(bubbles.isEmpty(), "grid must have bubbles");

        var executor = Executors.newFixedThreadPool(4);
        var futures = new ArrayList<Future<?>>();

        // Concurrent entity additions
        for (int t = 0; t < 4; t++) {
            int threadId = t;
            futures.add(executor.submit(() -> {
                var bubble = bubbles.get(threadId % bubbles.size());
                for (int i = 0; i < 10; i++) {
                    var id = "thread" + threadId + "_entity" + i;
                    var pos = new Point3f(10.0f + i, 10.0f + i, 10.0f + i);
                    bubble.addEntity(id, pos, new Object());
                }
            }));
        }

        // Wait for all additions (a failed addition rethrows here)
        for (var future : futures) {
            future.get(60, TimeUnit.SECONDS);
        }
        executor.shutdown();
        assertTrue(executor.awaitTermination(60, TimeUnit.SECONDS), "executor must terminate");

        // Every entity needs ghosts on exactly its recipients; all 40 entities are in the grid
        int expectedGhosts = 0;
        for (int t = 0; t < 4; t++) {
            var bubble = bubbles.get(t % bubbles.size());
            assertEquals(10, bubble.getAllEntityRecords().size(), "bubble " + t + " must hold its 10 entities");
            for (int i = 0; i < 10; i++) {
                expectedGhosts += recipients(bubbleGrid, bubble, new Point3f(10.0f + i, 10.0f + i, 10.0f + i)).size();
            }
        }
        assertTrue(expectedGhosts > 0, "scenario must exercise ghost creation");

        // Process boundary entities
        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        assertEquals(expectedGhosts, adapter.getTotalGhostCount());
    }

    @Test
    @Tag("performance")
    void testPerformance_ProcessBoundaryUnder16ms() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        // Add 100 entities across bubbles
        var bubbles = new ArrayList<>(bubbleGrid.getAllBubbles());
        for (int i = 0; i < 100; i++) {
            var bubble = bubbles.get(i % bubbles.size());
            bubble.addEntity("entity" + i,
                           new Point3f(10.0f + i * 0.1f, 10.0f + i * 0.1f, 10.0f + i * 0.1f),
                           new Object());
        }

        var startNs = System.nanoTime();
        adapter.processBoundaryEntities(1L);
        var elapsedMs = (System.nanoTime() - startNs) / 1_000_000;

        // Should complete in under 16ms (60fps target)
        assertTrue(elapsedMs < 16, "processBoundaryEntities took " + elapsedMs + "ms, should be <16ms");
    }

    @Test
    void testLargePopulation_500Entities_WithGhosts() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubbles = new ArrayList<>(bubbleGrid.getAllBubbles());
        var random = new Random(42);

        // Add 500 entities
        var positionsByBubble = new HashMap<EnhancedBubble, List<Point3f>>();
        for (int i = 0; i < 500; i++) {
            var bubble = bubbles.get(i % bubbles.size());
            var x = random.nextFloat() * 20.0f;
            var y = random.nextFloat() * 20.0f;
            var z = random.nextFloat() * 20.0f;
            var pos = new Point3f(x, y, z);
            bubble.addEntity("entity" + i, pos, new Object());
            positionsByBubble.computeIfAbsent(bubble, b -> new ArrayList<>()).add(pos);
        }

        int expectedGhosts = 0;
        for (var entry : positionsByBubble.entrySet()) {
            for (var pos : entry.getValue()) {
                expectedGhosts += recipients(bubbleGrid, entry.getKey(), pos).size();
            }
        }
        assertTrue(expectedGhosts > 0, "scenario must exercise ghost creation");

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        assertEquals(expectedGhosts, adapter.getTotalGhostCount(), "ghosts for 500 entities");
    }

    @Test
    void testComplexTopology_DeepTreeGhosts() {
        // Create deep tree structure
        var deepGrid = new TetreeBubbleGrid((byte) 4);
        TetreeBubbleFactory.createBubbles(deepGrid, 30, (byte) 4, 100);

        var deepFinder = deepGrid.getNeighborFinder();
        adapter = new TetreeGhostSyncAdapter(deepGrid, deepFinder);

        // Add entities at various levels
        var bubbles = new ArrayList<>(deepGrid.getAllBubbles());
        var positionsByBubble = new HashMap<EnhancedBubble, List<Point3f>>();
        for (int i = 0; i < 100; i++) {
            var bubble = bubbles.get(i % bubbles.size());
            var pos = new Point3f(10.0f + i * 0.2f, 10.0f + i * 0.2f, 10.0f + i * 0.2f);
            bubble.addEntity("entity" + i, pos, new Object());
            positionsByBubble.computeIfAbsent(bubble, b -> new ArrayList<>()).add(pos);
        }

        int expectedGhosts = 0;
        for (var entry : positionsByBubble.entrySet()) {
            for (var pos : entry.getValue()) {
                expectedGhosts += recipients(deepGrid, entry.getKey(), pos).size();
            }
        }
        assertTrue(expectedGhosts > 0, "scenario must exercise ghost creation");

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        assertEquals(expectedGhosts, adapter.getTotalGhostCount(), "ghosts across the deep topology");
    }

    @Test
    void testGetHealth_ValidBubble() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubbles = new ArrayList<>(bubbleGrid.getAllBubbles());
        assertFalse(bubbles.isEmpty(), "grid must have bubbles");
        var bubble = bubbles.get(0);
        var health = adapter.getHealth(bubble.id());

        assertNotNull(health, "Should return health for valid bubble");
        assertNull(adapter.getHealth(UUID.randomUUID()), "unknown bubble has no health record");
    }

    @Test
    void testGetTracker_ValidBubble() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubbles = new ArrayList<>(bubbleGrid.getAllBubbles());
        assertFalse(bubbles.isEmpty(), "grid must have bubbles");
        var bubble = bubbles.get(0);
        var tracker = adapter.getTracker(bubble.id());

        assertNotNull(tracker, "Should return tracker for valid bubble");
        assertNull(adapter.getTracker(UUID.randomUUID()), "unknown bubble has no tracker");
    }

    @Test
    void testGetGhostsForBubble_EmptyBubble() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubbles = new ArrayList<>(bubbleGrid.getAllBubbles());
        assertFalse(bubbles.isEmpty(), "grid must have bubbles");
        var bubble = bubbles.get(0);
        var ghosts = adapter.getGhostsForBubble(bubble.id());

        assertNotNull(ghosts, "Should return empty list");
        assertEquals(0, ghosts.size(), "Should have no ghosts initially");
        assertTrue(adapter.getGhostsForBubble(UUID.randomUUID()).isEmpty(), "unknown bubble has no ghosts");
    }

    /**
     * Adapter-level velocity propagation test (Luciferase-chmxx Finding 1).
     * <p>
     * Injects an EntityPhysicsManager returning a known non-zero velocity for an entity,
     * drives the adapter's processBoundaryEntities/onBucketComplete path, and asserts
     * that any ghost produced by the adapter carries that non-zero velocity.
     * <p>
     * If no ghost is produced (entity not near any boundary in this topology), the test
     * asserts that at minimum the adapter does not crash with a physics manager set, and
     * notes the non-ghost path. The critical assertion is on the ghost when it IS produced.
     */
    @Test
    void physicsManagerVelocityReachesGhostViaAdapterLayer() {
        // Use a larger grid (3 levels, 30 bubbles) so entities are more likely to be near boundaries
        var grid = new TetreeBubbleGrid((byte) 3);
        TetreeBubbleFactory.createBubbles(grid, 30, (byte) 3, 100);
        var finder = grid.getNeighborFinder();
        adapter = new TetreeGhostSyncAdapter(grid, finder);

        var worldBounds = new WorldBounds(-500f, 500f);
        var behavior = new FlockingBehavior();
        var physicsManager = new EntityPhysicsManager(behavior, worldBounds);

        // Known non-zero velocity for "vel-probe-entity"
        var knownVelocity = new Vector3f(7.0f, 8.0f, 9.0f);
        physicsManager.setVelocity("vel-probe-entity", knownVelocity);
        adapter.setPhysicsManager(physicsManager);

        // Place the entity in a bubble that has boundary neighbours containing the position, so ghosts are produced
        var probePosition = new Point3f(5.0f, 5.0f, 5.0f);
        var source = sourceWithRecipients(grid, probePosition);
        source.addEntity("vel-probe-entity", probePosition, new Object());
        var expected = recipients(grid, source, probePosition);
        assertFalse(expected.isEmpty(), "scenario must exercise ghost creation");

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        // Collect all ghosts across all bubbles for "vel-probe-entity"
        var matchingGhosts = grid.getAllBubbles().stream()
            .flatMap(b -> adapter.getGhostsForBubble(b.id()).stream())
            .filter(g -> "vel-probe-entity".equals(g.entityId().toString()))
            .toList();

        assertEquals(expected.size(), matchingGhosts.size(), "one ghost per recipient");
        // Non-vacuous assertion: every ghost must carry the known velocity (not zero)
        for (var ghost : matchingGhosts) {
            var vel = ghost.velocity();
            assertEquals(knownVelocity.x, vel.x, 1e-5f,
                         "Ghost velX from adapter must equal physics-manager velocity");
            assertEquals(knownVelocity.y, vel.y, 1e-5f,
                         "Ghost velY from adapter must equal physics-manager velocity");
            assertEquals(knownVelocity.z, vel.z, 1e-5f,
                         "Ghost velZ from adapter must equal physics-manager velocity");
        }
    }

    /**
     * Zero-velocity baseline: without setPhysicsManager(), all ghosts carry zero velocity.
     * Verifies the null-physicsManager path is still correct post-chmxx.
     */
    @Test
    void withoutPhysicsManagerGhostsCarryZeroVelocity() {
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);
        // No setPhysicsManager() — physicsManager stays null

        var position = new Point3f(5.0f, 5.0f, 5.0f);
        var source = sourceWithRecipients(bubbleGrid, position);
        source.addEntity("zero-entity", position, new Object());
        var expected = recipients(bubbleGrid, source, position);
        assertFalse(expected.isEmpty(), "scenario must exercise ghost creation");

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        var allGhosts = bubbleGrid.getAllBubbles().stream()
            .flatMap(b -> adapter.getGhostsForBubble(b.id()).stream())
            .filter(g -> "zero-entity".equals(g.entityId().toString()))
            .toList();
        assertEquals(expected.size(), allGhosts.size(), "one ghost per recipient");

        for (var ghost : allGhosts) {
            var vel = ghost.velocity();
            assertEquals(0f, vel.x, 1e-5f, "No physics manager → velX must be zero");
            assertEquals(0f, vel.y, 1e-5f, "No physics manager → velY must be zero");
            assertEquals(0f, vel.z, 1e-5f, "No physics manager → velZ must be zero");
        }
    }

    // ========== Helpers ==========

    /**
     * Neighbours that must receive a ghost of an entity at {@code position} in {@code source}: the bubbles
     * {@code findBoundaryNeighbors} reports whose bounds contain the position or whose centroid is within
     * the 10-unit AOI radius.
     */
    // The 10.0f below mirrors TetreeGhostSyncAdapter.AOI_RADIUS, which is private and so not reachable from here.
    private Set<UUID> recipients(TetreeBubbleGrid grid, EnhancedBubble source, Point3f position) {
        var result = new HashSet<UUID>();
        for (var neighborId : adapter.findBoundaryNeighbors(source)) {
            var neighbor = grid.getAllBubbles().stream()
                               .filter(b -> b.id().equals(neighborId))
                               .findFirst().orElseThrow();
            var bounds = neighbor.bounds();
            if (bounds == null) {
                continue;
            }
            var centroid = bounds.centroid();
            var near = centroid != null
                       && position.distanceSquared(new Point3f((float) centroid.x, (float) centroid.y,
                                                               (float) centroid.z)) <= 10.0f * 10.0f;
            if (bounds.contains(position) || near) {
                result.add(neighborId);
            }
        }
        return result;
    }

    /** First bubble in the grid that has at least one ghost recipient for {@code position}. */
    private EnhancedBubble sourceWithRecipients(TetreeBubbleGrid grid, Point3f position) {
        for (var bubble : grid.getAllBubbles()) {
            if (!recipients(grid, bubble, position).isEmpty()) {
                return bubble;
            }
        }
        return fail("no bubble in the grid has a ghost recipient for " + position);
    }

    /** Ids of the bubbles currently holding a ghost of {@code entityId}. */
    private Set<UUID> holders(TetreeBubbleGrid grid, String entityId) {
        var result = new HashSet<UUID>();
        for (var bubble : grid.getAllBubbles()) {
            for (var ghost : adapter.getGhostsForBubble(bubble.id())) {
                if (entityId.equals(ghost.entityId().toString())) {
                    result.add(bubble.id());
                }
            }
        }
        return result;
    }
}
