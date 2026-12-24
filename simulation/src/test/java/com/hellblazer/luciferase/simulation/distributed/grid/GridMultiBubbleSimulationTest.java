/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.distributed.grid;

import com.hellblazer.luciferase.simulation.behavior.FlockingBehavior;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Test GridMultiBubbleSimulation - N-bubble coordinator.
 *
 * @author hal.hildebrand
 */
class GridMultiBubbleSimulationTest {

    @Test
    void testCreate2x2Simulation() {
        var config = GridConfiguration.DEFAULT_2X2;
        var sim = new GridMultiBubbleSimulation(config, 100, WorldBounds.DEFAULT);

        assertNotNull(sim);
        assertEquals(config, sim.getGridConfiguration());
        assertEquals(WorldBounds.DEFAULT, sim.getWorldBounds());
        assertFalse(sim.isRunning());
        assertEquals(0, sim.getTickCount());

        sim.close();
    }

    @Test
    void testCreate3x3Simulation() {
        var config = GridConfiguration.DEFAULT_3X3;
        var sim = new GridMultiBubbleSimulation(config, 200, WorldBounds.DEFAULT);

        assertNotNull(sim);
        assertEquals(config, sim.getGridConfiguration());

        sim.close();
    }

    @Test
    void testCreate1x1Simulation() {
        var config = GridConfiguration.square(1, 100f);
        var sim = new GridMultiBubbleSimulation(config, 50, WorldBounds.DEFAULT);

        assertNotNull(sim);
        assertEquals(1, sim.getGridConfiguration().bubbleCount());

        sim.close();
    }

    @Test
    void testCreate4x4Simulation() {
        var config = GridConfiguration.square(4, 100f);
        var sim = new GridMultiBubbleSimulation(config, 300, WorldBounds.DEFAULT);

        assertEquals(16, sim.getGridConfiguration().bubbleCount());

        sim.close();
    }

    @Test
    void testInitialEntityDistribution() {
        var config = GridConfiguration.DEFAULT_2X2;
        var sim = new GridMultiBubbleSimulation(config, 100, WorldBounds.DEFAULT);

        // Entities should be distributed across bubbles
        int totalEntities = sim.getAllEntities().size();
        assertEquals(100, totalEntities);

        sim.close();
    }

    @Test
    void testGetAllEntitiesEmpty() {
        var config = GridConfiguration.square(2, 100f);
        var sim = new GridMultiBubbleSimulation(config, 0, WorldBounds.DEFAULT);

        var entities = sim.getAllEntities();
        assertTrue(entities.isEmpty());

        sim.close();
    }

    @Test
    void testGetBubbleAtCoordinate() {
        var config = GridConfiguration.DEFAULT_2X2;
        var sim = new GridMultiBubbleSimulation(config, 100, WorldBounds.DEFAULT);

        var bubble00 = sim.getBubble(new BubbleCoordinate(0, 0));
        assertNotNull(bubble00);

        var bubble11 = sim.getBubble(new BubbleCoordinate(1, 1));
        assertNotNull(bubble11);

        assertNotEquals(bubble00.id(), bubble11.id());

        sim.close();
    }

    @Test
    void testStartStop() {
        var config = GridConfiguration.square(2, 100f);
        var sim = new GridMultiBubbleSimulation(config, 50, WorldBounds.DEFAULT);

        assertFalse(sim.isRunning());

        sim.start();
        assertTrue(sim.isRunning());

        sim.stop();
        assertFalse(sim.isRunning());

        sim.close();
    }

    @Test
    void testTickProgression() {
        var config = GridConfiguration.square(2, 100f);
        var sim = new GridMultiBubbleSimulation(config, 50, WorldBounds.DEFAULT);

        sim.start();
        try {
            // Await instead of a fixed 100ms sleep: under CI runner contention the tick
            // thread can miss the whole window (Luciferase-ez6ej — failed 3 of 4 batch-3 runs)
            await().alias("tick count should increase")
                   .atMost(Duration.ofSeconds(10))
                   .until(() -> sim.getTickCount() > 0);
        } finally {
            sim.stop();
            sim.close();
        }
    }

    @Test
    void testDoubleStart() {
        var config = GridConfiguration.square(2, 100f);
        var sim = new GridMultiBubbleSimulation(config, 50, WorldBounds.DEFAULT);

        sim.start();
        assertTrue(sim.isRunning());

        // Second start should be no-op
        sim.start();
        assertTrue(sim.isRunning());

        sim.stop();
        sim.close();
    }

    @Test
    void testDoubleStop() {
        var config = GridConfiguration.square(2, 100f);
        var sim = new GridMultiBubbleSimulation(config, 50, WorldBounds.DEFAULT);

        sim.start();
        sim.stop();
        assertFalse(sim.isRunning());

        // Second stop should be no-op
        sim.stop();
        assertFalse(sim.isRunning());

        sim.close();
    }

    @Test
    void testCloseWhileRunning() {
        var config = GridConfiguration.square(2, 100f);
        var sim = new GridMultiBubbleSimulation(config, 50, WorldBounds.DEFAULT);

        sim.start();
        assertTrue(sim.isRunning());

        sim.close();
        assertFalse(sim.isRunning());
    }

    @Test
    void testGetMetrics() {
        var config = GridConfiguration.square(2, 100f);
        var sim = new GridMultiBubbleSimulation(config, 50, WorldBounds.DEFAULT);

        var metrics = sim.getMetrics();
        assertEquals(0, metrics.getTotalTicks(), "nothing has ticked");
        assertEquals(0, metrics.getTotalEntitiesProcessed());

        sim.close();
    }

    /**
     * The velocity a behaviour returns goes into the entity's record, where the other behaviours read it: a prey tells
     * from a hunter's record that it is coming.
     */
    @Test
    void testTheVelocityGoesIntoTheRecord() {
        var config = GridConfiguration.square(2, 100f);
        var drift = new javax.vecmath.Vector3f(3f, 2f, 0f);
        var behavior = new FlockingBehavior() {
            @Override
            public javax.vecmath.Vector3f computeVelocity(String entityId, javax.vecmath.Point3f position,
                                                          javax.vecmath.Vector3f velocity,
                                                          com.hellblazer.luciferase.simulation.bubble.EnhancedBubble bubble,
                                                          float deltaTime) {
                return new javax.vecmath.Vector3f(drift);
            }
        };
        try (var sim = new GridMultiBubbleSimulation(config, 50, WorldBounds.DEFAULT, behavior)) {
            sim.tick();
            sim.tick();
            int records = 0;
            for (int row = 0; row < config.rows(); row++) {
                for (int col = 0; col < config.columns(); col++) {
                    for (var record : sim.getBubble(new BubbleCoordinate(row, col)).getAllEntityRecords()) {
                        assertEquals(drift, record.velocity(), record.id());
                        records++;
                    }
                }
            }
            assertEquals(50, records, "every entity was looked at");
        }
    }

    @Test
    void testCustomBehavior() {
        var config = GridConfiguration.square(2, 100f);
        var asked = new java.util.concurrent.atomic.AtomicBoolean();
        var behavior = new FlockingBehavior() {
            @Override
            public javax.vecmath.Vector3f computeVelocity(String entityId, javax.vecmath.Point3f position,
                                                          javax.vecmath.Vector3f velocity,
                                                          com.hellblazer.luciferase.simulation.bubble.EnhancedBubble bubble,
                                                          float deltaTime) {
                asked.set(true);
                return super.computeVelocity(entityId, position, velocity, bubble, deltaTime);
            }
        };
        var sim = new GridMultiBubbleSimulation(config, 50, WorldBounds.DEFAULT, behavior);
        try {
            sim.start();
            var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
            while (!asked.get() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
        } finally {
            sim.close();
        }
        assertTrue(asked.get(), "the simulation moves its entities with the behaviour it was given");
    }

    @Test
    @Tag("performance")
    void testRunFor100Ticks() throws InterruptedException {
        var config = GridConfiguration.square(2, 100f);
        var sim = new GridMultiBubbleSimulation(config, 50, WorldBounds.DEFAULT);

        sim.start();

        // Wait for ~100 ticks (16ms * 100 = 1600ms)
        Thread.sleep(1700);

        long tickCount = sim.getTickCount();
        assertTrue(tickCount >= 90, "Should have at least 90 ticks, got " + tickCount);

        sim.stop();
        sim.close();
    }

    @Test
    void testEntityCountStability() {
        var config = GridConfiguration.square(2, 100f);
        var sim = new GridMultiBubbleSimulation(config, 100, WorldBounds.DEFAULT);

        int initialCount = sim.getRealEntities().size();  // Count only real entities (no ghosts)
        assertEquals(100, initialCount);

        sim.start();
        try {
            // Await real ticks rather than sleeping a fixed 200ms: a starved window would
            // pass vacuously with zero ticks executed (Luciferase-ez6ej)
            await().alias("at least 5 ticks should run")
                   .atMost(Duration.ofSeconds(10))
                   .until(() -> sim.getTickCount() >= 5);
        } finally {
            sim.stop();
        }

        int finalCount = sim.getRealEntities().size();  // Count only real entities (no ghosts)
        assertEquals(initialCount, finalCount, "Entity count should remain stable");

        sim.close();
    }
}
