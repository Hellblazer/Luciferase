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
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for ghost synchronization in MultiBubbleSimulation.
 * <p>
 * This test suite validates:
 * - Ghost sync initialization during simulation startup
 * - Ghost creation for boundary entities
 * - Ghost count tracking and visibility
 * - Ghost lifecycle (create, update, expire)
 * - Performance (60fps with ghosts)
 * - Memory stability (<100MB growth)
 *
 * @author hal.hildebrand
 */
class MultiBubbleSimulationGhostSyncTest {

    private MultiBubbleSimulation simulation;
    private FlockingBehavior behavior;
    private WorldBounds worldBounds;

    @BeforeEach
    void setUp() {
        worldBounds = new WorldBounds(0.0f, 100.0f);
        // FlockingBehavior(separationWeight, alignmentWeight, cohesionWeight)
        behavior = new FlockingBehavior(
            1.5f,   // separationWeight
            1.0f,   // alignmentWeight
            1.0f    // cohesionWeight
        );
    }

    @AfterEach
    void tearDown() {
        if (simulation != null) {
            simulation.close();
        }
    }

    /**
     * Poll wait until entity count reaches expected value or timeout.
     * Fixes race condition where entities may not be fully initialized immediately after start().
     */
    private void waitForEntityCount(MultiBubbleSimulation sim, int expected, long timeoutMs) {
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (sim.getRealEntities().size() >= expected) {
                return;
            }
            try {
                Thread.sleep(50); // Poll every 50ms
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("Interrupted while waiting for entity initialization");
            }
        }
        fail("Timeout waiting for " + expected + " entities. Got: " + sim.getRealEntities().size());
    }

    /**
     * Poll wait until simulation fully stops or timeout.
     * Ensures simulation has completed all ticks before assertions.
     */
    private void waitForStop(MultiBubbleSimulation sim, long timeoutMs) {
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (!sim.isRunning()) {
                return;
            }
            try {
                Thread.sleep(10); // Poll every 10ms
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("Interrupted while waiting for simulation to stop");
            }
        }
        fail("Timeout waiting for simulation to stop");
    }

    @Test
    void testGhostSyncInitialization_ConstructorValid() {
        simulation = new MultiBubbleSimulation(
            9,      // bubbleCount
            (byte) 2, // maxLevel
            100,    // entityCount
            worldBounds,
            behavior
        );

        assertNotNull(simulation, "Simulation should be created");
        assertFalse(simulation.isRunning(), "Should not be running initially");
        assertEquals(0, simulation.getTickCount(), "No ticks before start");
        assertEquals(0, simulation.getGhostCount(), "No ghosts before the first tick");
        assertEquals(100, simulation.getRealEntities().size(), "All 100 entities are placed at construction");
    }

    @Test
    void testGhostCreation_BoundaryEntities() {
        simulation = new MultiBubbleSimulation(
            4,      // bubbleCount
            (byte) 1, // maxLevel
            50,     // entityCount
            worldBounds,
            behavior
        );

        // Drive ticks deterministically instead of start() + Thread.sleep()
        tick(10);

        assertEquals(10, simulation.getTickCount());
        assertGhostLayerConsistent(50);
        // Luciferase-pq144: the adapter used to be built before the partition existed and held no ghost sync for
        // any bubble, so no ghost was ever created. This fails if that comes back.
        assertTrue(simulation.getGhostCount() > 0, "boundary entities must produce ghosts");
    }

    @Test
    void testGhostCount_Tracking() {
        simulation = new MultiBubbleSimulation(
            9,
            (byte) 2,
            200,
            worldBounds,
            behavior
        );

        tick(20);

        // The accessor must track the ghost entities visible in the snapshots, tick after tick
        assertEquals(20, simulation.getTickCount());
        assertGhostLayerConsistent(200);
        tick(5);
        assertEquals(25, simulation.getTickCount());
        assertGhostLayerConsistent(200);
    }

    @Test
    void testGetGhostCount_Accessor() {
        simulation = new MultiBubbleSimulation(
            4,
            (byte) 1,
            50,
            worldBounds,
            behavior
        );

        var initialGhostCount = simulation.getGhostCount();
        assertEquals(0, initialGhostCount, "Should start with no ghosts");

        tick(10);

        var finalGhostCount = simulation.getGhostCount();
        assertEquals(10, simulation.getTickCount());
        assertEquals(simulation.getAllEntities().stream().filter(e -> e.isGhost()).count(), finalGhostCount,
                     "accessor must equal the ghost snapshots");
        assertGhostLayerConsistent(50);
    }

    @Test
    void testGhostLifecycle_CreateUpdateExpire() {
        simulation = new MultiBubbleSimulation(
            4,
            (byte) 1,
            100,
            worldBounds,
            behavior
        );

        // Early phase: ghosts (if any) are created; later phase: 60 more ticks, well past the 5-bucket TTL
        tick(12);
        var midGhostCount = simulation.getGhostCount();
        assertGhostLayerConsistent(100);

        tick(60);
        var finalGhostCount = simulation.getGhostCount();
        assertEquals(72, simulation.getTickCount());
        assertGhostLayerConsistent(100);

        // Ghosts are created (Luciferase-pq144: an adapter with no ghost sync for the bubbles creates none)
        assertTrue(midGhostCount > 0, "ghosts must exist early in the run");
        assertTrue(finalGhostCount > 0, "ghosts are refreshed as entities move, so they are still held after the TTL");
        // A ghost layer that ages out stale entries never grows without bound: every ghost is of a distinct
        // real entity on a distinct holder, so it cannot exceed (real entities x other bubbles)
        assertTrue(midGhostCount <= 100 * simulation.getAllBubbles().size());
        assertTrue(finalGhostCount <= 100 * simulation.getAllBubbles().size());
    }

    /**
     * Validates ghost synchronization maintains ~60fps performance (60 to 70 ticks in one second).
     * <p>
     * Tagged performance: the default build and CI exclude it, so there is one threshold, for a
     * dedicated host (run with {@code -Pperformance}).
     * <p>
     * Reference: TEST_FRAMEWORK_GUIDE.md § Performance Test Thresholds
     */
    @Test
    @Tag("performance")
    void testSimulationWithGhosts_60fps() throws InterruptedException {
        // Tagged performance: CI never runs it, so there is one threshold, for a dedicated host.
        int expectedMinTicks = 60;   // 60 fps x 1s
        int expectedMaxTicks = 70;   // 70 fps x 1s
        long testDurationMs = 1000;

        simulation = new MultiBubbleSimulation(
            9,
            (byte) 2,
            200,
            worldBounds,
            behavior
        );

        simulation.start();

        // Run for configured duration
        Thread.sleep(testDurationMs);

        simulation.stop();

        var tickCount = simulation.getTickCount();
        var metrics = simulation.getMetrics();

        // Should maintain ~60fps
        assertTrue(tickCount >= expectedMinTicks && tickCount <= expectedMaxTicks,
                  String.format("Should maintain ~60fps (expected %d-%d ticks in %dms), got %d ticks",
                               expectedMinTicks, expectedMaxTicks, testDurationMs, tickCount));

        // Average tick time should be <20ms
        var avgTickTimeMs = metrics.getAverageFrameTimeMs();
        assertTrue(avgTickTimeMs < 20.0,
                  "Average tick time should be <20ms, got " + avgTickTimeMs + "ms");
    }

    /**
     * The ghost layer does not accumulate over 1000 ticks: it keeps the invariants of {@link #assertGhostLayerConsistent}
     * and its ghost count stays within the real entities times the other bubbles (one ghost of each in each). Deterministic ticks, no sleeping.
     * The heap bound over the same run is {@link #testGhostMemory_HeapGrowthAfter1000Ticks}.
     */
    @Test
    void testGhostLayer_BoundedAfter1000Ticks() {
        simulation = new MultiBubbleSimulation(
            4,
            (byte) 1,
            100,
            worldBounds,
            behavior
        );

        tick(1000);

        assertEquals(1000, simulation.getTickCount());
        assertGhostLayerConsistent(100);
        assertTrue(simulation.getGhostCount() <= 100 * (4 - 1),
                   "ghosts within real entities x other bubbles, got " + simulation.getGhostCount());
    }

    /**
     * Heap growth over 1000 ticks of the 4-bubble, 100-entity run stays under 500 MB. Tagged performance: the figure
     * depends on the host's heap and collector, so the default build and CI exclude it ({@code -Pperformance} runs it).
     */
    @Test
    @Tag("performance")
    void testGhostMemory_HeapGrowthAfter1000Ticks() {
        simulation = new MultiBubbleSimulation(
            4,
            (byte) 1,
            100,
            worldBounds,
            behavior
        );

        tick(20);  // warm up

        var initialMemory = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();

        tick(1000);

        var finalMemory = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        var memoryGrowthMB = (finalMemory - initialMemory) / (1024.0 * 1024.0);

        assertTrue(memoryGrowthMB < 500,
                  "Memory growth should be <500MB, got " + memoryGrowthMB + "MB");
    }

    @Test
    void testNeighborGhostConsistency() {
        simulation = new MultiBubbleSimulation(
            9,
            (byte) 2,
            200,
            worldBounds,
            behavior
        );

        tick(10);

        // Verify ghost count is consistent with entity count
        // ATOMIC READ: Call getAllEntities() once to avoid race condition
        var allEntities = simulation.getAllEntities();
        var realEntities = allEntities.stream()
                                      .filter(e -> !e.isGhost())
                                      .toList();
        var ghostCount = simulation.getGhostCount();

        assertEquals(200, realEntities.size(), "all real entities must be present");
        assertEquals(realEntities.size() + ghostCount, allEntities.size(),
                     "all entities must be the real entities plus the ghosts");
    }

    @Test
    void testGhostVisibility_InEntitySnapshots() {
        simulation = new MultiBubbleSimulation(
            4,
            (byte) 1,
            100,
            worldBounds,
            behavior
        );

        tick(12);

        var allEntities = simulation.getAllEntities();
        var ghostEntities = allEntities.stream().filter(e -> e.isGhost()).count();

        // Ghost count from snapshots should match getGhostCount()
        assertEquals(simulation.getGhostCount(), ghostEntities,
                    "Ghost count should match between accessor and snapshots");
        assertGhostLayerConsistent(100);
    }

    @Test
    void testGetAllEntities_IncludesGhosts() {
        simulation = new MultiBubbleSimulation(
            4,
            (byte) 1,
            50,
            worldBounds,
            behavior
        );

        tick(10);

        // ATOMIC READ: Call getAllEntities() once to avoid race condition
        var allEntities = simulation.getAllEntities();
        var realEntities = allEntities.stream()
                                      .filter(e -> !e.isGhost())
                                      .toList();

        // All entities should include real + ghosts
        assertEquals(50, realEntities.size());
        assertEquals(realEntities.size() + simulation.getGhostCount(), allEntities.size(),
                  "getAllEntities should include both real and ghost entities");
    }

    @Test
    void testGetRealEntities_ExcludesGhosts() {
        simulation = new MultiBubbleSimulation(
            4,
            (byte) 1,
            100,
            worldBounds,
            behavior
        );

        simulation.start();

        // Wait for entities to initialize with polling (up to 2 seconds)
        waitForEntityCount(simulation, 100, 2000);

        simulation.stop();

        // Wait for simulation to fully stop before assertions
        waitForStop(simulation, 1000);

        var realEntities = simulation.getRealEntities();

        // Real entities should only include non-ghosts
        assertEquals(100, realEntities.size(),
                    "getRealEntities should return exactly 100 real entities");
    }

    /**
     * 500 entities over 16 bubbles: the ghost layer stays consistent and its ghost count stays within the real
     * entities times the other bubbles (one ghost of each in each). A ghost is sent to every neighbour bubble whose bounds the entity is near, so the count is
     * several ghosts per entity (about 3000 for 500 entities here), not the "under 1000" the disabled version asserted.
     * Deterministic ticks, no sleeping; the tick time is {@link #testLargeScaleGhostSync_500Entities_TickTime}.
     */
    @Test
    void testLargeScaleGhostSync_500Entities() {
        simulation = new MultiBubbleSimulation(
            16,     // More bubbles for better distribution
            (byte) 3,
            500,    // Large entity count
            worldBounds,
            behavior
        );

        tick(12);

        assertEquals(12, simulation.getTickCount());
        assertGhostLayerConsistent(500);
        assertTrue(simulation.getGhostCount() > 0, "a 16-bubble topology must produce ghosts");
        assertTrue(simulation.getGhostCount() <= 500 * (16 - 1),
                   "ghosts within real entities x other bubbles, got " + simulation.getGhostCount());
    }

    /**
     * Tick rate and tick time with 500 entities over 16 bubbles. Tagged performance: wall-clock bounds, so the
     * default build and CI exclude it ({@code -Pperformance} runs it).
     */
    @Test
    @Tag("performance")
    void testLargeScaleGhostSync_500Entities_TickTime() throws InterruptedException {
        simulation = new MultiBubbleSimulation(
            16,
            (byte) 3,
            500,
            worldBounds,
            behavior
        );

        simulation.start();

        // Run for 1 second
        Thread.sleep(1000);

        simulation.stop();

        var tickCount = simulation.getTickCount();
        var metrics = simulation.getMetrics();

        assertTrue(tickCount >= 10, "Should run simulation with 500 entities, got " + tickCount + " ticks");

        var avgTickTimeMs = metrics.getAverageFrameTimeMs();
        assertTrue(avgTickTimeMs < 20.0,
                  "Tick time should be <20ms with 500 entities, got " + avgTickTimeMs + "ms");
    }

    @Test
    void testComplexTetrahedralTopology_VariableNeighbors() {
        simulation = new MultiBubbleSimulation(
            20,     // Many bubbles for complex topology
            (byte) 3,
            200,
            worldBounds,
            behavior
        );

        tick(12);

        // Ghost sync over a many-bubble topology keeps the entity accounting intact
        assertEquals(12, simulation.getTickCount());
        assertGhostLayerConsistent(200);
        assertTrue(simulation.getGhostCount() > 0, "a many-bubble topology must produce ghosts (Luciferase-pq144)");
    }

    /** Drive {@code ticks} deterministic single-step ticks (no start(), no sleeping). */
    private void tick(int ticks) {
        for (int i = 0; i < ticks; i++) {
            simulation.tick();
        }
    }

    /**
     * Invariants of the ghost layer that hold at any tick: the real entities are exactly the {@code expectedReal}
     * distinct ones, the ghost accessor equals the ghost snapshots, and every ghost is a copy of a real entity.
     */
    private void assertGhostLayerConsistent(int expectedReal) {
        var all = simulation.getAllEntities();
        var real = all.stream().filter(e -> !e.isGhost()).toList();
        var ghosts = all.stream().filter(e -> e.isGhost()).toList();
        var realIds = new java.util.HashSet<String>();
        real.forEach(e -> realIds.add(e.id()));

        assertEquals(expectedReal, real.size(), "real entity count");
        assertEquals(expectedReal, realIds.size(), "real entity ids must be unique (none lost or duplicated)");
        assertEquals(ghosts.size(), simulation.getGhostCount(), "ghost accessor must equal the ghost snapshots");
        for (var ghost : ghosts) {
            assertTrue(realIds.contains(ghost.id()), "ghost " + ghost.id() + " must be a copy of a real entity");
        }
    }
}
