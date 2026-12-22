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

import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.FlockingBehavior;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.ghost.GhostBoundarySync;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.UUID;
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

    /**
     * Seed of the behaviour's wander draws. The population (seed 42) and the initial velocities (seed 43) are seeded
     * by the simulation; with this one a run repeats exactly (see {@link #testSameSeedGivesTheSameGhostCounts}).
     */
    private static final long SEED = 7L;

    /**
     * Retained heap growth over 1000 ticks of the 4-bubble, 100-entity run, read after collections. Three runs
     * measured 1.15, 1.55 and -0.46 MB; the limit is more than ten times the largest. The ghost store holds one entry
     * per entity per bubble, so the layer cannot grow without bound: this catches a leak elsewhere in the tick, and
     * the ghost bounds are the untagged tests'.
     */
    private static final double HEAP_GROWTH_LIMIT_MB = 20;

    private MultiBubbleSimulation simulation;
    private FlockingBehavior behavior;
    private WorldBounds worldBounds;

    private static FlockingBehavior seededBehavior(long seed) {
        return new FlockingBehavior(new Random(seed));
    }

    @BeforeEach
    void setUp() {
        worldBounds = new WorldBounds(0.0f, 100.0f);
        behavior = seededBehavior(SEED);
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
     * The 4-bubble ghost layer keeps its contract over 1000 deterministic ticks ({@link #assertGhostLayerConsistent}
     * checks it after the last tick), produces ghosts, and no tick fails. The heap bound over the same run is
     * {@link #testGhostMemory_HeapGrowthAfter1000Ticks}.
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
        assertEquals(0, simulation.getMetrics().getFailedTicks(), "no tick may have thrown");
        assertTrue(simulation.getGhostCount() > 0, "the 4-bubble topology must produce ghosts");
        assertGhostLayerConsistent(100);
    }

    /**
     * Retained heap growth over 1000 ticks of the 4-bubble, 100-entity run stays under {@link #HEAP_GROWTH_LIMIT_MB}. Tagged performance: the figure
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

        var initialMemory = settledHeapBytes();

        tick(1000);

        var memoryGrowthMB = (settledHeapBytes() - initialMemory) / (1024.0 * 1024.0);
        System.out.printf("ghost heap growth after 1000 ticks: %.2f MB%n", memoryGrowthMB);

        assertTrue(memoryGrowthMB < HEAP_GROWTH_LIMIT_MB,
                  "Retained heap growth should be <" + HEAP_GROWTH_LIMIT_MB + "MB, got " + memoryGrowthMB + "MB");
    }

    /** Heap in use after collections: what the simulation retains, not what it has allocated since the last GC. */
    private static long settledHeapBytes() {
        for (int i = 0; i < 3; i++) {
            System.gc();
        }
        return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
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
     * 500 entities over 16 bubbles: the ghost layer keeps its contract ({@link #assertGhostLayerConsistent}) and no
     * tick fails. A ghost is sent to every neighbour bubble whose bounds the entity is near, so the count is several
     * ghosts per entity (seed 7: 2026 at tick 1, 2186 at tick 12, 3455 at tick 100), not the "under 1000" the
     * disabled version asserted. The tick time is {@link #testLargeScaleGhostSync_500Entities_TickTime}.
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
        assertEquals(0, simulation.getMetrics().getFailedTicks(), "no tick may have thrown");
        assertTrue(simulation.getGhostCount() > 0, "a 16-bubble topology must produce ghosts");
        assertGhostLayerConsistent(500);
    }

    /**
     * The ghost count is a function of the seed: two simulations built the same way with the same seed hold the same
     * number of ghosts at every checked tick, and another seed does not. This is what the "deterministic" of these
     * tests rests on; the behaviour's wander draws used to come from an unseeded {@code Random}.
     */
    @Test
    void testSameSeedGivesTheSameGhostCounts() {
        var first = ghostCountsAt(SEED, 1, 12, 50, 100);
        var second = ghostCountsAt(SEED, 1, 12, 50, 100);
        var other = ghostCountsAt(SEED + 1, 1, 12, 50, 100);

        assertEquals(first, second, "the same seed must give the same ghost counts");
        assertNotEquals(first, other, "another seed must give other ghost counts (the counts depend on the seed)");
        assertTrue(first.stream().allMatch(c -> c > 0), "every checked tick has ghosts: " + first);
    }

    /** Ghost counts of a fresh 9-bubble, 200-entity simulation at the given ticks (ascending). */
    private List<Integer> ghostCountsAt(long seed, int... ticks) {
        try (var sim = new MultiBubbleSimulation(9, (byte) 2, 200, worldBounds, seededBehavior(seed))) {
            var counts = new ArrayList<Integer>();
            int done = 0;
            for (int target : ticks) {
                while (done < target) {
                    sim.tick();
                    done++;
                }
                counts.add(sim.getGhostCount());
            }
            return counts;
        }
    }

    /**
     * The ghost layer is steady once it has formed: the mean ghost count over ticks 991 to 1000 is within 25% of the
     * mean over ticks 91 to 100 (500 entities, 16 bubbles). Seed 7 gives 3420 and 2970, 13% apart; seeds 1, 2 and 3
     * give 8%, 6% and 11% lower. The count peaks near tick 100 and settles (seed 7: 2965 at tick 500, 2970 at tick
     * 1000); an accumulating layer would be far above. The means smooth the tick-to-tick change as entities cross
     * the boundaries.
     */
    @Test
    void testGhostCountIsSteadyBetweenTick100AndTick1000() {
        simulation = new MultiBubbleSimulation(16, (byte) 3, 500, worldBounds, behavior);

        tick(90);
        var early = meanGhostCountOverNextTicks(10);
        tick(890);
        var late = meanGhostCountOverNextTicks(10);

        assertEquals(1000, simulation.getTickCount());
        assertEquals(0, simulation.getMetrics().getFailedTicks(), "no tick may have thrown");
        assertTrue(early > 0, "the layer has formed by tick 100");
        assertEquals(early, late, 0.25 * early,
                     "ghost count must not drift: mean of ticks 91-100 is " + early + ", of ticks 991-1000 is " + late);
        assertGhostLayerConsistent(500);
    }

    private double meanGhostCountOverNextTicks(int ticks) {
        long sum = 0;
        for (int i = 0; i < ticks; i++) {
            simulation.tick();
            sum += simulation.getGhostCount();
        }
        return sum / (double) ticks;
    }

    /**
     * An entity that migrates into a bubble that held a ghost of it leaves no ghost of itself there. Before the fix
     * the ghost stayed (the sender kept re-sending it) for up to {@code GHOST_TTL_BUCKETS} buckets, and the bubble
     * listed the entity twice, as real and as a ghost at an older position. Checked after every tick of 150 (16
     * bubbles, 500 entities, seed 7: the first one appeared at tick 12), with migrations required so the check cannot
     * pass for want of any.
     */
    @Test
    void testMigrationLeavesNoGhostOfTheEntityInItsNewBubble() {
        simulation = new MultiBubbleSimulation(16, (byte) 3, 500, worldBounds, behavior);

        for (int t = 1; t <= 150; t++) {
            simulation.tick();
            assertEquals(List.of(), ghostsOfOwnEntities(), "tick " + t + ": a bubble holds a ghost of its own entity");
        }

        assertEquals(0, simulation.getMetrics().getFailedTicks(), "no tick may have thrown");
        assertTrue(simulation.getMigrationMetrics().getTotalMigrations() > 0, "the run must migrate entities");
    }

    /** {@code bubble-id/entity-id} of every ghost that sits in a bubble that owns the entity. */
    private List<String> ghostsOfOwnEntities() {
        var own = new ArrayList<String>();
        for (var bubble : simulation.getAllBubbles()) {
            for (var ghost : simulation.ghostSyncAdapter().getGhostsForBubble(bubble.id())) {
                var id = ghost.entityId().toString();
                if (bubble.hasEntity(id)) {
                    own.add(bubble.id() + "/" + id);
                }
            }
        }
        return own;
    }

    /**
     * A ghost leaves with its entity: after an entity is removed from its bubble, no bubble holds a ghost of it more
     * than {@code GHOST_TTL_BUCKETS} ticks later, and until then the ghost is at most that old.
     */
    @Test
    void testGhostsExpireWithinTheTtlAfterTheEntityIsRemoved() {
        simulation = new MultiBubbleSimulation(9, (byte) 2, 200, worldBounds, behavior);
        tick(12);

        // Remove every entity that has a ghost somewhere, so the check does not hang on one entity's luck
        var ghosted = new java.util.HashSet<String>();
        for (var bubble : simulation.getAllBubbles()) {
            for (var ghost : simulation.ghostSyncAdapter().getGhostsForBubble(bubble.id())) {
                ghosted.add(ghost.entityId().toString());
            }
        }
        assertFalse(ghosted.isEmpty(), "the run must have ghosts to expire");
        for (var bubble : simulation.getAllBubbles()) {
            ghosted.stream().filter(bubble::hasEntity).forEach(bubble::removeEntity);
        }
        var removedAt = simulation.getTickCount();

        for (int t = 1; t <= GhostBoundarySync.GHOST_TTL_BUCKETS + 1; t++) {
            simulation.tick();
            for (var bubble : simulation.getAllBubbles()) {
                for (var ghost : simulation.ghostSyncAdapter().getGhostsForBubble(bubble.id())) {
                    if (ghosted.contains(ghost.entityId().toString())) {
                        assertTrue(simulation.getTickCount() - ghost.bucket() <= GhostBoundarySync.GHOST_TTL_BUCKETS,
                                   "a ghost of a removed entity outlived the TTL, tick " + (removedAt + t));
                    }
                }
            }
        }

        for (var bubble : simulation.getAllBubbles()) {
            for (var ghost : simulation.ghostSyncAdapter().getGhostsForBubble(bubble.id())) {
                assertFalse(ghosted.contains(ghost.entityId().toString()),
                            "ghost of removed entity " + ghost.entityId() + " still in " + bubble.id());
            }
        }
    }

    /** A tick that throws is counted; the simulation carries on. */
    @Test
    void testAThrowingTickIsCounted() {
        simulation = new MultiBubbleSimulation(4, (byte) 1, 20, worldBounds, new EntityBehavior() {
            @Override
            public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
                throw new IllegalStateException("test failure");
            }

            @Override
            public float getAoiRadius() {
                return 10f;
            }

            @Override
            public float getMaxSpeed() {
                return 10f;
            }
        });

        tick(3);

        assertEquals(3, simulation.getMetrics().getFailedTicks());
        assertEquals(0, simulation.getMetrics().getTotalTicks(), "a failed tick records no frame");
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
        System.out.printf("500 entities, 16 bubbles: %d ticks in 1 s, average tick %.3f ms%n", tickCount, avgTickTimeMs);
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
     * The ghost layer's contract, checked right after a tick. Real entities: {@code expectedReal} distinct ids, each
     * real in one bubble. Per ghost, in bubble X, of an entity whose home bubble is H: it is a copy of a real entity;
     * X is not H; it is at most {@code GHOST_TTL_BUCKETS} buckets old. A ghost of the current bucket also came from H,
     * X is in H's neighbour set ({@code findBoundaryNeighbors}) and the ghost's position is near X's bounds by the
     * adapter's own test, within {@code AOI_RADIUS}. An older ghost is one the entity has since left behind (it moved
     * away from X's boundary, or migrated), which the TTL allows. The fresh ghosts number at most the sum over home
     * bubbles of real entities times neighbours.
     */
    private void assertGhostLayerConsistent(int expectedReal) {
        var adapter = simulation.ghostSyncAdapter();
        var tick = simulation.getTickCount();
        var all = simulation.getAllEntities();
        long ghostSnapshots = all.stream().filter(e -> e.isGhost()).count();

        var home = new HashMap<String, EnhancedBubble>();
        var neighbours = new HashMap<UUID, java.util.Set<UUID>>();
        long budget = 0;
        for (var bubble : simulation.getAllBubbles()) {
            var records = bubble.getAllEntityRecords();
            for (var record : records) {
                assertNull(home.put(record.id(), bubble), "entity " + record.id() + " is real in two bubbles");
            }
            var found = adapter.findBoundaryNeighbors(bubble);
            neighbours.put(bubble.id(), found);
            budget += (long) records.size() * found.size();
        }
        assertEquals(expectedReal, home.size(), "real entity count (none lost or duplicated)");
        assertEquals(ghostSnapshots, simulation.getGhostCount(), "ghost accessor must equal the ghost snapshots");

        long fresh = 0;
        for (var bubble : simulation.getAllBubbles()) {
            for (var ghost : adapter.getGhostsForBubble(bubble.id())) {
                var id = ghost.entityId().toString();
                var owner = home.get(id);
                assertNotNull(owner, "ghost " + id + " must be a copy of a real entity");
                assertNotSame(owner, bubble, "ghost " + id + " sits in the bubble that owns the entity");
                var age = tick - ghost.bucket();
                assertTrue(age >= 0 && age <= GhostBoundarySync.GHOST_TTL_BUCKETS,
                           "ghost " + id + " is " + age + " buckets old, the TTL is " + GhostBoundarySync.GHOST_TTL_BUCKETS);
                if (age == 0) {
                    fresh++;
                    assertEquals(owner.id(), ghost.sourceBubbleId(), "ghost " + id + " must come from the entity's bubble");
                    assertTrue(neighbours.get(owner.id()).contains(bubble.id()),
                               "ghost " + id + " is in a bubble that is not a neighbour of the entity's bubble");
                    assertTrue(adapter.isNearBounds(ghost.position(), bubble.bounds(), TetreeGhostSyncAdapter.AOI_RADIUS),
                               "ghost " + id + " is not near the bounds of the bubble that holds it");
                }
            }
        }
        assertTrue(fresh <= budget, "fresh ghosts " + fresh + " exceed real entities x neighbours " + budget);
    }
}
