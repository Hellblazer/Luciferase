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
        seedAnchors(bubbleGrid);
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
        assertEquals(expectedHeldIds(bubbleGrid), actualHeldIds(bubbleGrid));
    }

    @Test
    void testProcessBoundaryEntities_CreatesGhosts() {
        seedAnchors(bubbleGrid);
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
        assertEquals(expectedHeldIds(bubbleGrid), actualHeldIds(bubbleGrid));
        // The source bubble never holds a ghost of its own entity
        assertTrue(adapter.getGhostsForBubble(bubble.id()).stream()
                          .noneMatch(g -> g.entityId().toString().startsWith("entity")));
    }

    @Test
    void testGhostExpiration_AfterTTL() {
        seedAnchors(bubbleGrid);
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubble = new ArrayList<>(bubbleGrid.getAllBubbles()).get(0);
        var pos = new Point3f(10.0f, 10.0f, 10.0f);
        bubble.addEntity("entity1", pos, new Object());
        assertTrue(recipients(bubbleGrid, bubble, pos).size() > 0, "scenario must exercise ghost creation");
        var expectedGhosts = countHeld(expectedHeldIds(bubbleGrid));

        // Create ghosts at bucket 1
        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);
        assertEquals(expectedGhosts, adapter.getTotalGhostCount(), "ghosts delivered at bucket 1");

        // A ghost created at bucket 1 is removed once bucket - GHOST_TTL_BUCKETS (5) >= 1, i.e. at bucket 6: the oldest
        // ghost that survives a bucket is GHOST_TTL_BUCKETS - 1 old, as in GridGhostSyncAdapter (Luciferase-0frcy.96)
        for (long bucket = 2; bucket <= 5; bucket++) {
            adapter.onBucketComplete(bucket);
            assertEquals(expectedGhosts, adapter.getTotalGhostCount(),
                         "ghost must still be live at bucket " + bucket);
        }

        adapter.onBucketComplete(6L);
        assertEquals(0, adapter.getTotalGhostCount(), "ghosts must expire after the 5-bucket TTL");
    }

    @Test
    void testMemoryLimit_EnforceMax1000PerNeighbor() {
        seedAnchors(bubbleGrid);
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

        // GhostBoundarySync.MAX_GHOSTS_PER_NEIGHBOR (1000) caps what this source sends to each recipient: 1500
        // offered (and the source's two anchors), 1000 kept. The other bubbles' anchors also ghost into the
        // recipients, so count the ghosts this source sent.
        for (var b : bubbleGrid.getAllBubbles()) {
            var expected = recipients.contains(b.id()) ? GhostBoundarySync.MAX_GHOSTS_PER_NEIGHBOR : 0;
            var fromSource = adapter.getGhostsForBubble(b.id()).stream()
                                    .filter(g -> g.sourceBubbleId().equals(bubble.id()))
                                    .count();
            assertEquals(expected, fromSource, "ghosts from the source held by " + b.id());
        }
    }

    @Test
    void testMultiNeighborGhosts_Variable4To12Neighbors() {
        seedAnchors(bubbleGrid);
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
        seedAnchors(bubbleGrid);
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        var bubble = new ArrayList<>(bubbleGrid.getAllBubbles()).get(0);
        var pos = new Point3f(10.0f, 10.0f, 10.0f);
        bubble.addEntity("entity1", pos, new Object());
        var expected = recipients(bubbleGrid, bubble, pos);
        assertFalse(expected.isEmpty(), "scenario must exercise ghost creation");

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        assertEquals(countHeld(expectedHeldIds(bubbleGrid)), adapter.getTotalGhostCount());

        // Per-bubble metrics: each recipient holds exactly one ghost of entity1, everyone else none
        for (var b : bubbleGrid.getAllBubbles()) {
            var ghosts = adapter.getGhostsForBubble(b.id()).stream()
                                .filter(g -> g.entityId().toString().equals("entity1")).toList();
            assertEquals(expected.contains(b.id()) ? 1 : 0, ghosts.size(), "ghosts of entity1 held by " + b.id());
        }
    }

    @Test
    void testNeighborVariability_DifferentLevels() {
        // Create bubbles at different levels
        var grid = new TetreeBubbleGrid((byte) 3);
        TetreeBubbleFactory.createBubbles(grid, 20, (byte) 3, 100);

        seedAnchors(grid);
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
        seedAnchors(bubbleGrid);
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
        assertEquals(expectedHeldIds(bubbleGrid), actualHeldIds(bubbleGrid));
    }

    @Test
    void testThreadSafety_ConcurrentGhostOps() throws Exception {
        seedAnchors(bubbleGrid);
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
        for (int t = 0; t < 4; t++) {
            var bubble = bubbles.get(t % bubbles.size());
            assertEquals(10, bubble.getAllEntityRecords().stream().filter(r -> r.id().startsWith("thread")).count(),
                         "bubble " + t + " must hold its 10 entities");
        }
        int expectedGhosts = countHeld(expectedHeldIds(bubbleGrid));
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
        seedAnchors(bubbleGrid);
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

        int expectedGhosts = countHeld(expectedHeldIds(bubbleGrid));
        assertTrue(expectedGhosts > 0, "scenario must exercise ghost creation");

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        assertEquals(expectedGhosts, adapter.getTotalGhostCount(), "ghosts for 500 entities");
        assertEquals(expectedHeldIds(bubbleGrid), actualHeldIds(bubbleGrid));
    }

    @Test
    void testComplexTopology_DeepTreeGhosts() {
        // Create deep tree structure
        var deepGrid = new TetreeBubbleGrid((byte) 4);
        TetreeBubbleFactory.createBubbles(deepGrid, 30, (byte) 4, 100);

        seedAnchors(deepGrid);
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

        int expectedGhosts = countHeld(expectedHeldIds(deepGrid));
        assertTrue(expectedGhosts > 0, "scenario must exercise ghost creation");

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        assertEquals(expectedGhosts, adapter.getTotalGhostCount(), "ghosts across the deep topology");
        assertEquals(expectedHeldIds(deepGrid), actualHeldIds(deepGrid));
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
        seedAnchors(grid);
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
        seedAnchors(bubbleGrid);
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

    /**
     * A bubble's bounds are the box of its entities, so adjacent bubbles' boxes seldom overlap. A neighbour is a bubble
     * whose box is within the AOI radius, and an entity gets a ghost in a neighbour when it is within the AOI radius
     * of that neighbour's box (Luciferase-pq144; the rule used to compare against the root tetrahedron's centroid).
     */
    @Test
    void anEntityWithinTheAoiOfANeighboursBoxGetsAGhostThereAndOneBeyondDoesNot() {
        var source = bubbleGrid.getAllBubbles().iterator().next();
        var sourceKey = bubbleGrid.getKeyForBubble(source.id());
        var target = bubbleGrid.getBubble(bubbleGrid.resolveAdjacentLeafKeys(sourceKey).iterator().next());
        assertNotSame(source, target);
        // Only these two hold entities. The target's box is the single point (60,60,60).
        target.addEntity("target-anchor", new Point3f(60f, 60f, 60f), new Object());
        // The source's box runs from its first entity to the probe, so it always lies within reach of the target's.
        source.addEntity("near", new Point3f(55f, 60f, 60f), new Object());      // 5 from the target's box
        source.addEntity("far", new Point3f(30f, 60f, 60f), new Object());       // 30 from it
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        assertTrue(adapter.findBoundaryNeighbors(source).contains(target.id()),
                   "the source's box (30..55) is within the AOI radius of the target's (60)");
        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        var held = adapter.getGhostsForBubble(target.id()).stream().map(g -> g.entityId().toString()).toList();
        assertTrue(held.contains("near"), "5 units from the target's box: ghosted, got " + held);
        assertFalse(held.contains("far"), "30 units from the target's box: not ghosted, got " + held);
        assertTrue(adapter.getGhostsForBubble(source.id()).stream()
                          .anyMatch(g -> g.entityId().toString().equals("target-anchor")),
                   "the target's anchor is 5 units from the source's box (30..55): ghosted the other way too");
    }

    @Test
    void bubblesWhoseBoxesAreFarApartAreNotNeighbours() {
        var source = bubbleGrid.getAllBubbles().iterator().next();
        var target = bubbleGrid.getBubble(bubbleGrid.resolveAdjacentLeafKeys(bubbleGrid.getKeyForBubble(source.id()))
                                                    .iterator().next());
        source.addEntity("s", new Point3f(10f, 10f, 10f), new Object());
        target.addEntity("t", new Point3f(80f, 80f, 80f), new Object());
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        assertFalse(adapter.findBoundaryNeighbors(source).contains(target.id()), "boxes 120 units apart");
        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);
        assertEquals(0, adapter.getTotalGhostCount());
    }

    /**
     * Luciferase-pq144: the adapter registered the bubbles the grid held when it was built, so a bubble added after it
     * (a split's child, or any bubble of a simulation that builds the adapter first) had no ghost sync and neither
     * sent nor received a ghost.
     */
    @Test
    void aBubbleAddedAfterTheAdapterIsBuiltIsRegisteredAndTakesPartInGhostSync() {
        var emptyGrid = new TetreeBubbleGrid((byte) 2);
        adapter = new TetreeGhostSyncAdapter(emptyGrid, emptyGrid.getNeighborFinder());
        assertEquals(0, adapter.getTotalGhostCount());

        TetreeBubbleFactory.createBubbles(emptyGrid, 9, (byte) 2, 100);
        seedAnchors(emptyGrid);
        var bubbles = new ArrayList<>(emptyGrid.getAllBubbles());
        var source = bubbles.get(0);
        var pos = new Point3f(10f, 10f, 10f);
        source.addEntity("late", pos, new Object());
        var expected = recipients(emptyGrid, source, pos);
        assertFalse(expected.isEmpty(), "scenario must exercise ghost creation");

        assertEquals(bubbles.size(), adapter.registerNewBubbles(), "every bubble is new to the adapter");
        assertEquals(0, adapter.registerNewBubbles(), "a second call finds nothing new");
        assertFalse(adapter.registerBubble(source), "a registered bubble is not registered again");

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);
        assertEquals(expectedHeldIds(emptyGrid), actualHeldIds(emptyGrid));
        assertTrue(adapter.getTotalGhostCount() > 0);
    }

    /** processBoundaryEntities registers a bubble it has not seen, without a call to register it. */
    @Test
    void processBoundaryEntitiesRegistersBubblesTheGridGainedSinceTheLastCall() {
        var grid = new TetreeBubbleGrid((byte) 2);
        adapter = new TetreeGhostSyncAdapter(grid, grid.getNeighborFinder());
        TetreeBubbleFactory.createBubbles(grid, 9, (byte) 2, 100);
        seedAnchors(grid);
        var source = grid.getAllBubbles().iterator().next();
        source.addEntity("late", new Point3f(10f, 10f, 10f), new Object());

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        assertTrue(adapter.getTotalGhostCount() > 0, "ghosts form without an explicit registration");
        assertEquals(expectedHeldIds(grid), actualHeldIds(grid));
    }

    /**
     * The ghost test is conservative in RDG axes: a Cartesian displacement of length d moves an RDG coordinate by up
     * to d * sqrt(3/2), along (-1,1,1)/sqrt(3) for the first. These entities are 9.9 from the target's box point
     * (60,60,60), so they need a ghost there; they sit on the diagonal where the RDG separation is the largest, 12.1,
     * which is just under 10 * sqrt(3/2) = 12.25 once the target's rounded coordinate (42.43 to 42) is counted. A reach of
     * R * 1 instead of R * sqrt(3/2) misses the entity, and so does a reach with either "+1" of rounding left out.
     */
    @Test
    void anEntityNearTheAoiOnTheRdgDiagonalIsGhostedBothWays() {
        for (float sign : new float[]{1f, -1f}) {
            var grid = new TetreeBubbleGrid((byte) 2);
            TetreeBubbleFactory.createBubbles(grid, 9, (byte) 2, 100);
            var source = grid.getAllBubbles().iterator().next();
            var target = grid.getBubble(grid.resolveAdjacentLeafKeys(grid.getKeyForBubble(source.id())).iterator().next());
            target.addEntity("target-anchor", new Point3f(60f, 60f, 60f), new Object());
            // a = 5.70 gives a distance a * sqrt(3) = 9.87 from the target
            float a = 5.70f * sign;
            var probe = new Point3f(60f - a, 60f + a, 60f + a);
            assertEquals(9.87f, probe.distance(new Point3f(60f, 60f, 60f)), 0.01f, "premise: inside the AOI radius");
            source.addEntity("probe", probe, new Object());
            adapter = new TetreeGhostSyncAdapter(grid, grid.getNeighborFinder());

            assertTrue(adapter.findBoundaryNeighbors(source).contains(target.id()),
                       "boxes 9.87 apart are neighbours, sign " + sign);
            adapter.processBoundaryEntities(1L);
            adapter.onBucketComplete(1L);

            assertTrue(adapter.getGhostsForBubble(target.id()).stream().anyMatch(g -> g.entityId().toString().equals("probe")),
                       "the probe is within the AOI radius of the target's box: ghosted there, sign " + sign);
            assertTrue(adapter.getGhostsForBubble(source.id()).stream()
                              .anyMatch(g -> g.entityId().toString().equals("target-anchor")),
                       "and the anchor within the AOI radius of the source's box: ghosted back, sign " + sign);
        }
    }

    /** Past the AOI radius along the same diagonal there is no ghost, so the test above is not an always-true rule. */
    @Test
    void anEntityBeyondTheAoiOnTheRdgDiagonalIsNotGhosted() {
        var source = bubbleGrid.getAllBubbles().iterator().next();
        var target = bubbleGrid.getBubble(bubbleGrid.resolveAdjacentLeafKeys(bubbleGrid.getKeyForBubble(source.id()))
                                                    .iterator().next());
        target.addEntity("target-anchor", new Point3f(60f, 60f, 60f), new Object());
        source.addEntity("probe", new Point3f(60f - 8.1f, 60f + 8.1f, 60f + 8.1f), new Object());  // 14.0 away
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);

        assertEquals(0, adapter.getTotalGhostCount(), "14 units from the target's box is beyond the AOI radius");
    }

    /**
     * Ghost lifetime: nothing removes a ghost when its entity leaves the AOI or the bubble; the TTL does. An entity that
     * stays is refreshed each bucket and stays ghosted, one that was removed or moved away is gone
     * GHOST_TTL_BUCKETS buckets after its last refresh.
     */
    @Test
    void aGhostWhoseEntityLeavesOrIsRemovedIsGoneAfterTheTtlAndOneThatStaysIsKept() {
        var source = bubbleGrid.getAllBubbles().iterator().next();
        var target = bubbleGrid.getBubble(bubbleGrid.resolveAdjacentLeafKeys(bubbleGrid.getKeyForBubble(source.id()))
                                                    .iterator().next());
        target.addEntity("target-anchor", new Point3f(60f, 60f, 60f), new Object());
        source.addEntity("stays", new Point3f(55f, 60f, 60f), new Object());
        source.addEntity("removed", new Point3f(56f, 60f, 60f), new Object());
        source.addEntity("leaves", new Point3f(57f, 60f, 60f), new Object());
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        for (long bucket = 1; bucket <= 3; bucket++) {
            adapter.processBoundaryEntities(bucket);
            adapter.onBucketComplete(bucket);
        }
        assertEquals(Set.of("stays", "removed", "leaves"), heldInTarget(target));

        source.removeEntity("removed");
        source.updateEntityPosition("leaves", new Point3f(20f, 60f, 60f));   // 40 from the target's box
        // Bucket 3 was the last refresh of both. It is live through bucket 3 + TTL - 1 and gone one bucket later.
        long lastLive = 3 + GhostBoundarySync.GHOST_TTL_BUCKETS - 1;
        for (long bucket = 4; bucket <= lastLive; bucket++) {
            adapter.processBoundaryEntities(bucket);
            adapter.onBucketComplete(bucket);
            assertEquals(Set.of("stays", "removed", "leaves"), heldInTarget(target), "still held in bucket " + bucket);
        }
        adapter.processBoundaryEntities(lastLive + 1);
        adapter.onBucketComplete(lastLive + 1);
        assertEquals(Set.of("stays"), heldInTarget(target), "the removed and the departed entity's ghosts expired; the one that stays was refreshed");
    }

    private Set<String> heldInTarget(EnhancedBubble target) {
        var ids = new TreeSet<String>();
        for (var ghost : adapter.getGhostsForBubble(target.id())) {
            ids.add(ghost.entityId().toString());
        }
        ids.remove("target-anchor");
        return ids;
    }

    /** A bubble the grid no longer holds loses its ghost sync, health, tracker and ghost store. */
    @Test
    void registerNewBubblesDropsTheSyncOfABubbleTheGridNoLongerHolds() {
        seedAnchors(bubbleGrid);
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);
        var bubbles = new ArrayList<>(bubbleGrid.getAllBubbles());
        var gone = bubbles.get(0);
        var kept = bubbles.get(1);
        adapter.processBoundaryEntities(1L);
        adapter.onBucketComplete(1L);
        assertNotNull(adapter.getHealth(gone.id()));
        assertFalse(adapter.getGhostsForBubble(gone.id()).isEmpty(), "premise: the bubble held ghosts");

        assertTrue(bubbleGrid.removeBubble(gone.id()));
        adapter.processBoundaryEntities(2L);

        assertNull(adapter.getHealth(gone.id()), "health dropped");
        assertNull(adapter.getTracker(gone.id()), "tracker dropped");
        assertTrue(adapter.getGhostsForBubble(gone.id()).isEmpty(), "ghost store dropped");
        assertNotNull(adapter.getHealth(kept.id()), "a bubble still in the grid keeps its sync");
        assertEquals(0, adapter.registerNewBubbles(), "nothing new, and the removed one stays dropped");
    }

    /** The neighbour count the health record expects follows the bounds, which follow the entities, tick by tick. */
    @Test
    void theExpectedNeighbourCountIsRefreshedEveryTick() {
        var bubbles = new ArrayList<>(bubbleGrid.getAllBubbles());
        var source = bubbles.get(0);
        var target = bubbleGrid.getBubble(bubbleGrid.resolveAdjacentLeafKeys(bubbleGrid.getKeyForBubble(source.id()))
                                                    .iterator().next());
        // Registered while every bubble is empty: no bounds, no neighbours
        adapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);
        assertEquals(0, adapter.getHealth(source.id()).getExpectedNeighbors());

        source.addEntity("s", new Point3f(55f, 60f, 60f), new Object());
        target.addEntity("t", new Point3f(60f, 60f, 60f), new Object());
        assertEquals(1, adapter.findBoundaryNeighbors(source).size(), "premise: the source now has a neighbour");
        adapter.processBoundaryEntities(1L);
        assertEquals(1, adapter.getHealth(source.id()).getExpectedNeighbors(), "refreshed from the bounds");

        target.removeEntity("t");   // the target holds nothing: it has no bounds, so it is no neighbour
        adapter.processBoundaryEntities(2L);
        assertEquals(0, adapter.getHealth(source.id()).getExpectedNeighbors(), "and again when they change");
    }

    // ========== Helpers ==========

    /**
     * Give every bubble two anchor entities, at (2,2,2) and (25,25,25), so that every bubble has bounds. A bubble that
     * holds no entity has no bounds (Luciferase-59ui2) and is nobody's ghost neighbour. Every bubble's box is then the
     * same box, so adjacent leaves overlap and a position inside it is inside every neighbour's bounds. Seed before the
     * adapter is built when a test reads the neighbour counts the adapter takes at registration.
     */
    private static void seedAnchors(TetreeBubbleGrid grid) {
        int i = 0;
        for (var bubble : grid.getAllBubbles()) {
            bubble.addEntity("anchor-lo-" + i, new Point3f(2f, 2f, 2f), new Object());
            bubble.addEntity("anchor-hi-" + i, new Point3f(25f, 25f, 25f), new Object());
            i++;
        }
    }

    /** For every bubble, the ids of the entities that must be ghosted into it: those {@link #recipients} names. */
    private Map<UUID, Set<String>> expectedHeldIds(TetreeBubbleGrid grid) {
        var result = new HashMap<UUID, Set<String>>();
        for (var source : grid.getAllBubbles()) {
            for (var record : source.getAllEntityRecords()) {
                for (var recipient : recipients(grid, source, record.position())) {
                    result.computeIfAbsent(recipient, k -> new TreeSet<>()).add(record.id());
                }
            }
        }
        return result;
    }

    /** For every bubble that holds a ghost, the ids of the ghosts it holds. */
    private Map<UUID, Set<String>> actualHeldIds(TetreeBubbleGrid grid) {
        var result = new HashMap<UUID, Set<String>>();
        for (var bubble : grid.getAllBubbles()) {
            for (var ghost : adapter.getGhostsForBubble(bubble.id())) {
                result.computeIfAbsent(bubble.id(), k -> new TreeSet<>()).add(ghost.entityId().toString());
            }
        }
        return result;
    }

    private static int countHeld(Map<UUID, Set<String>> held) {
        return held.values().stream().mapToInt(Set::size).sum();
    }

    /**
     * Neighbours that must receive a ghost of an entity at {@code position} in {@code source}: the bubbles
     * {@code findBoundaryNeighbors} reports whose bounds contain the position or lie within the 10-unit AOI radius
     * of it. Restated here with the AOI ball taken into the bounds' own coordinates.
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
            if (bounds.contains(position) || aoiBallTouches(bounds, position, 10.0f)) {
                result.add(neighborId);
            }
        }
        return result;
    }

    /**
     * True when the bounds' box meets the box, in RDG coordinates, of the ball of {@code radius} around the position.
     * Each RDG coordinate is a signed sum of the three Cartesian ones over sqrt(2), so the ball reaches
     * {@code radius * sqrt(3/2)} either way on each axis (and one unit more for the rounding of the box).
     */
    private static boolean aoiBallTouches(BubbleBounds bounds, Point3f position, float radius) {
        double reach = radius * Math.sqrt(3.0 / 2.0) + 1.0;
        double[] c = {(-position.x + position.y + position.z) / Math.sqrt(2.0),
                      (position.x - position.y + position.z) / Math.sqrt(2.0),
                      (position.x + position.y - position.z) / Math.sqrt(2.0)};
        var bmin = bounds.rdgMin();
        var bmax = bounds.rdgMax();
        return c[0] + reach >= bmin.x && c[0] - reach <= bmax.x
               && c[1] + reach >= bmin.y && c[1] - reach <= bmax.y
               && c[2] + reach >= bmin.z && c[2] - reach <= bmax.z;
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
