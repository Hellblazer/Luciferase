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

import com.hellblazer.luciferase.simulation.behavior.RandomWalkBehavior;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test migration integration in MultiBubbleSimulation.
 *
 * @author hal.hildebrand
 */
class MultiBubbleSimulationMigrationTest {

    private MultiBubbleSimulation simulation;

    @BeforeEach
    void setUp() {
        // Create a small simulation for testing
        var bubbleCount = 4;
        var maxLevel = (byte) 1;
        var entityCount = 20;
        var worldBounds = new WorldBounds(0.0f, 100.0f);
        var behavior = new RandomWalkBehavior(42L); // Seed

        simulation = new MultiBubbleSimulation(
            bubbleCount,
            maxLevel,
            entityCount,
            worldBounds,
            behavior
        );
    }

    @AfterEach
    void tearDown() {
        if (simulation != null) {
            simulation.close();
        }
    }

    @Test
    void testMigrationMetricsAvailable() {
        var metrics = simulation.getMigrationMetrics();

        assertEquals(0, metrics.getTotalMigrations(), "nothing has ticked");
        assertEquals(0, metrics.getUniquePairCount());
    }

    @Test
    void testMigrationInitialState() {
        var metrics = simulation.getMigrationMetrics();

        // Initially no migrations
        assertEquals(0, metrics.getTotalMigrations());
        assertEquals(0, metrics.getFailureCount());
        assertEquals(0, metrics.getActiveCooldownCount());
    }

    /** Drive N deterministic single-step ticks (no start()/Thread.sleep) — fully reproducible (seeded behavior). */
    private void tickDeterministically(int ticks) {
        for (int i = 0; i < ticks; i++) {
            simulation.tick();
        }
    }

    /** Assert exact real-entity conservation and that no entity id resides in more than one bubble. */
    private void assertConservedAndUnique(int expectedRealCount) {
        var realEntities = simulation.getRealEntities();
        assertEquals(expectedRealCount, realEntities.size(),
                     "real entity count must be exactly conserved (no loss / no creation)");
        var bubblesById = new java.util.HashMap<String, java.util.Set<Object>>();
        for (var e : realEntities) {
            bubblesById.computeIfAbsent(e.id(), k -> new java.util.HashSet<>()).add(e.bubbleKey());
        }
        for (var entry : bubblesById.entrySet()) {
            assertEquals(1, entry.getValue().size(),
                         "entity " + entry.getKey() + " must reside in exactly one bubble (no duplication), "
                         + "found in " + entry.getValue());
        }
    }

    @Test
    void testSimulationRunsWithMigration() {
        // Deterministic single-stepping instead of start()+Thread.sleep (Luciferase-j6ybd).
        int initialReal = simulation.getRealEntities().size();
        tickDeterministically(2000);

        assertTrue(simulation.getTickCount() >= 2000, "simulation must have advanced the driven ticks");
        assertNotNull(simulation.getMigrationMetrics());
        // RDR-015: migration is revived on the live tick() path — entities crossing a bubble face now
        // route to the real neighbor bubble. This previously committed ZERO migrations (dead path).
        assertTrue(simulation.getMigrationMetrics().getTotalMigrations() > 0,
                   "migration must be live: entities crossing bubble faces must commit migrations");
        // Conservation invariant: the per-tick migration must never lose or duplicate an entity.
        assertConservedAndUnique(initialReal);
    }

    /**
     * Exact entity conservation across a long deterministic run (replaces the RDR-004 D3-class vacuous
     * {@code finalEntities >= initialEntities * 0.9}, which tolerated dropping up to 10% of entities every run,
     * and the non-deterministic Thread.sleep). Asserts no loss AND no duplication (Luciferase-j6ybd).
     *
     * <p><b>History:</b> this previously could not assert {@code getTotalMigrations() > 0} because the
     * simulation committed ZERO migrations through normal {@code tick()} (the dead path that motivated
     * RDR-015). That is now fixed — see {@code testSimulationRunsWithMigration}, which asserts migration is
     * live. This test pins the conservation/uniqueness invariants that must hold ACROSS those migrations
     * (RDR-015 AC6): no entity is lost or duplicated when it moves between bubbles.
     */
    @Test
    void testNoEntityLossDuringMigration() {
        int initialReal = simulation.getRealEntities().size();
        assertTrue(initialReal > 0, "fixture must start with real entities");

        tickDeterministically(2000);

        assertConservedAndUnique(initialReal);
    }

    /**
     * The timer-driven path migrates too. This fixture (seed 42, 20 entities, 4 bubbles) commits its first migration
     * at tick 34 and has 4 by tick 50 when stepped by hand, and the timer runs the same ticks, so waiting for 100
     * leaves a margin. The deadline is a hang guard, not a speed bound.
     */
    @Test
    void testMigrationWithMultipleTicks() {
        int initialReal = simulation.getRealEntities().size();
        simulation.start();

        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        while (simulation.getTickCount() < 100 && System.nanoTime() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }

        simulation.stop();  // waits for the tick in flight
        var metrics = simulation.getMigrationMetrics();

        assertTrue(simulation.getTickCount() >= 100, "the timer must reach 100 ticks, got " + simulation.getTickCount());
        assertTrue(metrics.getTotalMigrations() > 0, "entities crossing bubble faces must migrate under the timer too");
        assertEquals(0, metrics.getFailureCount(), "no migration fails");
        assertConservedAndUnique(initialReal);
    }

    @Test
    void testSimulationClosesCleanly() {
        simulation.start();

        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        while (simulation.getTickCount() == 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertTrue(simulation.getTickCount() > 0, "the simulation must be ticking for close to stop it");

        // Close should not throw
        assertDoesNotThrow(() -> simulation.close());

        // Should stop running
        assertFalse(simulation.isRunning());
    }
}
