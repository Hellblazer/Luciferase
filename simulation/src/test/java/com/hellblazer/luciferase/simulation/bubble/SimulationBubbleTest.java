/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.PreyBehavior;
import com.hellblazer.luciferase.simulation.behavior.PackHuntingBehavior;
import com.hellblazer.luciferase.simulation.behavior.CompositeEntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.FlockingBehavior;
import com.hellblazer.luciferase.simulation.behavior.RandomWalkBehavior;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.tick.EventEnds;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.EventListener;
import com.hellblazer.primeMover.api.Kronos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Test suite for SimulationBubble.
 * <p>
 * Validates:
 * <ul>
 *   <li>Lifecycle control (start/stop)</li>
 *   <li>Physics tick execution</li>
 *   <li>Entity movement</li>
 *   <li>World bounds clamping</li>
 *   <li>Determinism (same seed = identical results)</li>
 *   <li>FlockingBehavior integration</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class SimulationBubbleTest {

    private EnhancedBubble bubble;
    private SimulationBubble simulation;

    @BeforeEach
    void setUp() throws Exception {
        // Create a test bubble with 10 entities
        bubble = TestBubbleFactory.createTestBubble(10, new Random(42));
    }

    @AfterEach
    void tearDown() {
        if (simulation != null) {
            simulation.shutdown();
        }
        bubble.close();  // idempotent; covers tests that never build a simulation on the setUp bubble
    }

    @Test
    void testStartStop() throws Exception {
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior);

        assertFalse(simulation.isRunning(), "Should not be running initially");

        simulation.start();
        assertTrue(simulation.isRunning(), "Should be running after start");

        awaitTicks(simulation, 1);

        simulation.stop();
        assertFalse(simulation.isRunning(), "Should not be running after stop");

        assertTrue(simulation.getTickCount() > 0, "Should have executed at least one tick");
    }

    @Test
    void testTicksExecute() throws Exception {
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior);

        simulation.start();
        awaitTicks(simulation, 3);
        simulation.stop();

        var tickCount = simulation.getTickCount();
        assertTrue(tickCount > 0, "Should have executed at least one tick");
        assertTrue(tickCount >= 3, "Should have executed at least 3 ticks");

        System.out.println("Executed " + tickCount + " ticks");
    }

    @Test
    void testEntitiesMove() throws Exception {
        var behavior = new RandomWalkBehavior(new Random(42), 10.0f, 20.0f, 0.5f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior);

        // Capture initial positions
        var initialPositions = capturePositions(bubble);

        for (int i = 0; i < 12; i++) {  // about 200 ms at 16 ms per tick
            simulation.step(0.016f);
        }

        // Capture final positions
        var finalPositions = capturePositions(bubble);

        // Verify at least one entity moved
        boolean anyMoved = false;
        for (var entityId : initialPositions.keySet()) {
            var initial = initialPositions.get(entityId);
            var finalPos = finalPositions.get(entityId);

            if (!positionsEqual(initial, finalPos)) {
                anyMoved = true;
                break;
            }
        }

        assertTrue(anyMoved, "At least one entity should have moved");
    }

    /**
     * The store refuses a position it cannot index (Luciferase-bh09s). The tick must isolate that per entity, as
     * EntityPhysicsManager does: the refused entity stays where it was and the others move.
     */
    @Test
    void aRefusedPositionStopsOnlyThatEntity() throws Exception {
        // World bounds that allow negative coordinates, which the index refuses
        var worldBounds = new WorldBounds(-100.0f, 300.0f);
        var pushLeft = new EntityBehavior() {
            @Override
            public javax.vecmath.Vector3f computeVelocity(String entityId, Point3f position,
                                                          javax.vecmath.Vector3f velocity, EnhancedBubble b,
                                                          float deltaTime) {
                return new javax.vecmath.Vector3f(-50f, 0f, 0f);
            }

            @Override
            public float getAoiRadius() {
                return 10f;
            }

            @Override
            public float getMaxSpeed() {
                return 50f;
            }
        };
        var small = new EnhancedBubble(java.util.UUID.randomUUID(), (byte) 10, 16L);
        try {
            small.addEntity("edge", new Point3f(5f, 100f, 100f), null);     // moves to x = -20: refused
            small.addEntity("inner", new Point3f(150f, 100f, 100f), null);
            simulation = new SimulationBubble(small, pushLeft, 16, worldBounds);

            simulation.step(0.5f);   // moves each entity 25 to the left: edge to -20 (refused), inner to 125

            var positions = capturePositions(small);
            assertEquals(new Point3f(5f, 100f, 100f), positions.get("edge"), "the refused entity stays where it was");
            assertEquals(new Point3f(125f, 100f, 100f), positions.get("inner"), "the other entity still moves");
            assertEquals(1, simulation.getMetrics().getTotalTicks(), "the tick completed");
        } finally {
            simulation.shutdown();
            simulation = null;
            small.close();
        }
    }

    /** An entity whose move is refused every tick is logged on the first refusal and then every 100th, naming it. */
    @Test
    void aRepeatedlyRefusedPositionIsLoggedFirstAndThenEveryHundredth() throws Exception {
        var pushLeft = new EntityBehavior() {
            @Override
            public javax.vecmath.Vector3f computeVelocity(String entityId, Point3f position,
                                                          javax.vecmath.Vector3f velocity, EnhancedBubble b,
                                                          float deltaTime) {
                return new javax.vecmath.Vector3f(-50f, 0f, 0f);
            }

            @Override
            public float getAoiRadius() {
                return 10f;
            }

            @Override
            public float getMaxSpeed() {
                return 50f;
            }
        };
        var ctx = (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
        var logger = ctx.getLogger(SimulationBubble.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.setContext(ctx);
        appender.start();
        logger.addAppender(appender);
        var small = new EnhancedBubble(java.util.UUID.randomUUID(), (byte) 10, 16L);
        try {
            small.addEntity("stuck", new Point3f(5f, 100f, 100f), null);
            simulation = new SimulationBubble(small, pushLeft, 16, new WorldBounds(-100.0f, 300.0f));

            for (int i = 0; i < 250; i++) {
                simulation.step(0.5f);       // to x = -20 every time: refused every time
            }

            assertEquals(250, simulation.refusedPositionCount());
            var warnings = appender.list.stream()
                                   .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                                   .filter(e -> e.getFormattedMessage().contains("refused"))
                                   .toList();
            assertEquals(3, warnings.size(), "refusals 1, 100 and 200 of 250 are logged");
            assertTrue(warnings.get(0).getFormattedMessage().contains("Entity stuck"), "the entity is named");
            assertTrue(warnings.get(2).getFormattedMessage().contains("200 refusals of this entity so far"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            simulation.shutdown();
            simulation = null;
            small.close();
        }
    }

    /** The count is per entity: a second entity's first refusal is logged though the first entity has been refused before. */
    @Test
    void eachEntitysFirstRefusalIsLogged() throws Exception {
        var pushLeft = new EntityBehavior() {
            @Override
            public javax.vecmath.Vector3f computeVelocity(String entityId, Point3f position,
                                                          javax.vecmath.Vector3f velocity, EnhancedBubble b,
                                                          float deltaTime) {
                return new javax.vecmath.Vector3f(-50f, 0f, 0f);
            }

            @Override
            public float getAoiRadius() {
                return 10f;
            }

            @Override
            public float getMaxSpeed() {
                return 50f;
            }
        };
        var ctx = (ch.qos.logback.classic.LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
        var logger = ctx.getLogger(SimulationBubble.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.setContext(ctx);
        appender.start();
        logger.addAppender(appender);
        var small = new EnhancedBubble(java.util.UUID.randomUUID(), (byte) 10, 16L);
        try {
            small.addEntity("first", new Point3f(5f, 100f, 100f), null);
            simulation = new SimulationBubble(small, pushLeft, 16, new WorldBounds(-100.0f, 300.0f));
            for (int i = 0; i < 150; i++) {
                simulation.step(0.5f);       // "first" is refused 150 times: logged at 1 and 100
            }
            small.addEntity("second", new Point3f(5f, 100f, 100f), null);
            simulation.step(0.5f);           // "second" is refused for the first time

            var messages = appender.list.stream()
                                        .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                                        .map(e -> e.getFormattedMessage())
                                        .filter(m -> m.contains("refused"))
                                        .toList();
            assertEquals(3, messages.size(), "first: refusals 1 and 100; second: its first: " + messages);
            assertTrue(messages.get(2).contains("Entity second "), "the second entity's first refusal is logged");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            simulation.shutdown();
            simulation = null;
            small.close();
        }
    }

    /** Every entity is driven far past the bounds in one tick, so only the clamp keeps it inside them. */
    @Test
    void testEntitiesStayInBounds() {
        var worldBounds = new WorldBounds(50.0f, 150.0f);
        var direction = new float[]{1000f};
        var push = new EntityBehavior() {
            @Override
            public javax.vecmath.Vector3f computeVelocity(String entityId, Point3f position,
                                                          javax.vecmath.Vector3f velocity, EnhancedBubble b,
                                                          float deltaTime) {
                return new javax.vecmath.Vector3f(direction[0], direction[0], direction[0]);
            }

            @Override
            public float getAoiRadius() {
                return 10f;
            }

            @Override
            public float getMaxSpeed() {
                return 1000f;
            }
        };
        simulation = new SimulationBubble(bubble, push, 16, worldBounds);

        simulation.step(1.0f);
        for (var entity : bubble.getAllEntityRecords()) {
            assertEquals(new Point3f(150f, 150f, 150f), entity.position(), entity.id() + " stops at the upper bound");
        }

        direction[0] = -1000f;
        simulation.step(1.0f);
        for (var entity : bubble.getAllEntityRecords()) {
            assertEquals(new Point3f(50f, 50f, 50f), entity.position(), entity.id() + " stops at the lower bound");
        }
        assertEquals(10, bubble.getAllEntityRecords().size());
    }

    /**
     * Two simulations built from the same seed and driven for the same number of ticks must end in
     * exactly the same state. Ticks are driven through {@link SimulationBubble#step(float)}, so no
     * timer, sleep or wall clock is involved and the tick count is the same by construction.
     */
    @Test
    void testDeterminismWithSameSeed() throws Exception {
        var seed = 42L;
        var worldBounds = WorldBounds.DEFAULT;
        var ticks = 62;  // about one second at 16 ms per tick
        var deltaTime = 0.016f;

        var bubble1 = TestBubbleFactory.createTestBubble(10, new Random(seed));
        var behavior1 = new RandomWalkBehavior(new Random(seed), 10.0f, 20.0f, 0.5f, worldBounds);
        var sim1 = new SimulationBubble(bubble1, behavior1, 16L, worldBounds);

        var bubble2 = TestBubbleFactory.createTestBubble(10, new Random(seed));
        var behavior2 = new RandomWalkBehavior(new Random(seed), 10.0f, 20.0f, 0.5f, worldBounds);
        var sim2 = new SimulationBubble(bubble2, behavior2, 16L, worldBounds);

        try {
            var initial = capturePositions(bubble1);
            assertEquals(initial, capturePositions(bubble2), "Same seed must give the same starting layout");

            for (int i = 0; i < ticks; i++) {
                sim1.step(deltaTime);
                sim2.step(deltaTime);
            }

            assertEquals(ticks, sim1.getMetrics().getTotalTicks(), "sim1 tick count");
            assertEquals(ticks, sim2.getMetrics().getTotalTicks(), "sim2 tick count");

            var positions1 = capturePositions(bubble1);
            var positions2 = capturePositions(bubble2);
            assertEquals(positions1.keySet(), positions2.keySet(), "Both runs must hold the same entities");

            var moved = 0;
            for (var entityId : positions1.keySet()) {
                // Point3f.equals compares x, y, z exactly
                assertEquals(positions1.get(entityId), positions2.get(entityId),
                             "Entity " + entityId + " must end at the same position in both runs");
                if (!positions1.get(entityId).equals(initial.get(entityId))) {
                    moved++;
                }
            }
            assertTrue(moved > 0, "Entities must have moved, otherwise equality proves nothing");
        } finally {
            sim1.shutdown();
            sim2.shutdown();
        }
    }

    /**
     * The timer-driven path (Prime-Mover {@code physicsTick} event: tickCount++, reschedule via
     * {@code Kronos.sleep}) must leave entities exactly where {@link SimulationBubble#step(float)} leaves
     * them after the same number of ticks. Production deltaTime is {@code frameRateNs / 1e9f}, not wall
     * time, so state is a function of seed and tick count.
     * <p>
     * The tick counter is a plain field and the controller runs on, so the test reads at a known tick: a decorating
     * behavior parks the controller thread at the first entity of tick {@code K + 1}; the latch gives the
     * test thread a happens-before edge to everything the controller thread did in ticks 1..K, which are
     * then the only completed ticks. No sleep is involved.
     */
    @Test
    void testTimerDrivenTicksMatchStep() throws Exception {
        var seed = 42L;
        var worldBounds = WorldBounds.DEFAULT;
        var completedTicks = 3;  // ticks 2 and 3 only run if the Kronos reschedule works

        var twinBubble = TestBubbleFactory.createTestBubble(10, new Random(seed));
        var twinBehavior = new RandomWalkBehavior(new Random(seed), 10.0f, 20.0f, 0.5f, worldBounds);
        var twin = new SimulationBubble(twinBubble, twinBehavior, 16L, worldBounds);

        var timerBubble = TestBubbleFactory.createTestBubble(10, new Random(seed));
        var parking = new ParkingBehavior(new RandomWalkBehavior(new Random(seed), 10.0f, 20.0f, 0.5f, worldBounds),
                                          completedTicks * 10);  // 10 entities, one call each per tick
        simulation = new SimulationBubble(timerBubble, parking, 16L, worldBounds);

        try {
            simulation.start();
            assertTrue(parking.parked.await(10, TimeUnit.SECONDS), "Timer-driven ticks should reach the park point");

            // Controller thread is parked at the first entity of tick K+1: K ticks are complete.
            var positions = capturePositions(timerBubble);
            var tickCount = simulation.getTickCount();
            var recorded = simulation.getMetrics().getTotalTicks();
            parking.release.countDown();
            simulation.stop();

            assertEquals(completedTicks + 1, tickCount, "physicsTick increments tickCount before the tick work");
            assertEquals(completedTicks, recorded, "Metrics record completed ticks");

            for (int i = 0; i < completedTicks; i++) {
                twin.step(0.016f);
            }
            var twinPositions = capturePositions(twinBubble);

            assertEquals(twinPositions.keySet(), positions.keySet(), "Same entities in both runs");
            for (var entityId : twinPositions.keySet()) {
                assertEquals(twinPositions.get(entityId), positions.get(entityId),
                             "Entity " + entityId + " must match step() after " + completedTicks + " ticks");
            }
        } finally {
            parking.release.countDown();
            twin.shutdown();
        }
    }

    @Test
    void testFlockingBehaviorIntegration() throws Exception {
        // Create bubble with more entities for flocking
        var flockBubble = TestBubbleFactory.createTestBubble(20, new Random(42));

        var behavior = new FlockingBehavior(
            50.0f,   // AOI radius
            5.0f,    // max speed
            0.5f,    // max force
            0.5f,    // separation weight
            0.3f,    // alignment weight
            0.2f,    // cohesion weight
            WorldBounds.DEFAULT,
            new Random(42)
        );

        simulation = new SimulationBubble(flockBubble, behavior);

        var initialPositions = capturePositions(flockBubble);

        // Drive the ticks (about 300 ms at 16 ms per tick) instead of starting the timer and sleeping
        for (int i = 0; i < 20; i++) {
            simulation.step(0.016f);
        }

        // Verify entities moved (flocking should cause movement)
        var entities = flockBubble.getAllEntityRecords();
        assertEquals(20, entities.size(), "Should still have its entities");
        assertNotEquals(initialPositions, capturePositions(flockBubble), "flocking should have moved the entities");

        // Verify tick count
        assertEquals(20, simulation.getMetrics().getTotalTicks(), "Should have executed the 20 ticks driven");
    }

    @Test
    void testClockInjection() throws Exception {
        var testClock = new TestClock(1_000_000L);
        testClock.setTime(1000L);

        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior);
        simulation.setClock(testClock);

        // Clock injection doesn't affect Prime-Mover timing (uses Kronos),
        // but it does affect nanoTime() calls in physicsTick() for metrics
        simulation.start();
        awaitTicks(simulation, 1);
        simulation.stop();

        assertTrue(simulation.getTickCount() > 0, "Should have executed ticks");
    }

    @Test
    void testDefaultConstructor() {
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior);

        assertNotNull(simulation.getBubble());
        assertNotNull(simulation.getBehavior());
        assertNotNull(simulation.getWorldBounds());
        assertNotNull(simulation.getController());
        assertFalse(simulation.isRunning());
        assertEquals(0, simulation.getTickCount());
    }

    @Test
    void testNullValidation() {
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);

        assertThrows(IllegalArgumentException.class, () ->
            new SimulationBubble(null, behavior));

        assertThrows(IllegalArgumentException.class, () ->
            new SimulationBubble(bubble, null));

        assertThrows(IllegalArgumentException.class, () ->
            new SimulationBubble(bubble, behavior, 0, WorldBounds.DEFAULT));

        assertThrows(IllegalArgumentException.class, () ->
            new SimulationBubble(bubble, behavior, 16, null));
    }

    // Helper methods

    /**
     * Wait, up to 10 seconds, until the controller thread has completed {@code ticks} ticks. Polls the
     * metrics counter, which is a LongAdder: reading a value of at least {@code ticks} gives the test thread a
     * happens-before edge to the tick counter write that precedes each recordTick call, so the
     * {@code getTickCount()} assertions after this call are guaranteed to see at least that many ticks.
     */
    private static void awaitTicks(SimulationBubble sim, long ticks) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (sim.getMetrics().getTotalTicks() < ticks) {
            if (System.nanoTime() > deadline) {
                fail("Timed out waiting for " + ticks + " ticks; completed " + sim.getMetrics().getTotalTicks());
            }
            Thread.sleep(2);
        }
    }

    /**
     * Delegates to a real behavior and parks the calling (controller) thread on the call with index
     * {@code parkAtCall} until released. Only the controller thread touches {@code calls}.
     */
    private static final class ParkingBehavior implements EntityBehavior {
        final CountDownLatch parked  = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final EntityBehavior delegate;
        private final int            parkAtCall;
        private int                  calls;
        final AtomicInteger          inside    = new AtomicInteger();
        final AtomicInteger          maxInside = new AtomicInteger(); // over every entity of every tick
        volatile Runnable            beforeParking = () -> {
        };

        ParkingBehavior(EntityBehavior delegate, int parkAtCall) {
            this.delegate = delegate;
            this.parkAtCall = parkAtCall;
        }

        @Override
        public javax.vecmath.Vector3f computeVelocity(String entityId, Point3f position,
                                                      javax.vecmath.Vector3f velocity, EnhancedBubble bubble,
                                                      float deltaTime) {
            maxInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
            try {
                return park(entityId, position, velocity, bubble, deltaTime);
            } finally {
                inside.decrementAndGet();
            }
        }

        private javax.vecmath.Vector3f park(String entityId, Point3f position, javax.vecmath.Vector3f velocity,
                                            EnhancedBubble bubble, float deltaTime) {
            if (calls++ == parkAtCall) {
                beforeParking.run();
                parked.countDown();
                try {
                    assertTrue(release.await(60, TimeUnit.SECONDS),  // longer than the test's park wait, so a slow test thread cannot be overtaken
                               "timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return delegate.computeVelocity(entityId, position, velocity, bubble, deltaTime);
        }

        @Override
        public float getAoiRadius() {
            return delegate.getAoiRadius();
        }

        @Override
        public float getMaxSpeed() {
            return delegate.getMaxSpeed();
        }
    }

    private Map<String, Point3f> capturePositions(EnhancedBubble bubble) {
        var positions = new HashMap<String, Point3f>();
        for (var entity : bubble.getAllEntityRecords()) {
            positions.put(entity.id(), new Point3f(entity.position()));
        }
        return positions;
    }

    private boolean positionsEqual(Point3f p1, Point3f p2) {
        float epsilon = 0.0001f;
        return Math.abs(p1.x - p2.x) < epsilon &&
               Math.abs(p1.y - p2.y) < epsilon &&
               Math.abs(p1.z - p2.z) < epsilon;
    }

    @Test
    void testEntityChurnRobustness() throws Exception {
        // A direction change every tick, so every entity a tick updates has moved
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 1.0f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior);

        // Add initial entities
        for (int i = 0; i < 10; i++) {
            bubble.addEntity("initial-" + i, new Point3f(100, 100, 100), null);
        }

        simulation.start();
        awaitTicks(simulation, 3);  // Let simulation run for a bit

        // Simulate entity churn: remove old entities and add new ones
        for (int cycle = 0; cycle < 5; cycle++) {
            // Remove all existing entities
            var entities = bubble.getAllEntityRecords();
            for (var entity : entities) {
                bubble.removeEntity(entity.id());
            }

            // Add new entities with different IDs
            for (int i = 0; i < 10; i++) {
                bubble.addEntity("cycle-" + cycle + "-entity-" + i,
                                new Point3f(100 + i * 10, 100, 100), null);
            }

            // Let entities be processed: at least two ticks run on this cycle's entities
            awaitTicks(simulation, simulation.getMetrics().getTotalTicks() + 2);
        }

        simulation.stop();

        // Only the last cycle's entities remain (no tick brought a removed one back), and the ticks moved each
        var expected = new HashMap<String, Point3f>();
        for (int i = 0; i < 10; i++) {
            expected.put("cycle-4-entity-" + i, new Point3f(100 + i * 10, 100, 100));
        }
        var finalPositions = capturePositions(bubble);
        assertEquals(expected.keySet(), finalPositions.keySet());
        for (var entry : expected.entrySet()) {
            assertNotEquals(entry.getValue(), finalPositions.get(entry.getKey()), entry.getKey() + " was ticked");
        }
    }

    /** Two simulations built and started on one thread each tick on their own controller (they used to share one). */
    @Test
    void twoSimulationsOnOneThreadBothTick() throws Exception {
        var callers = com.hellblazer.primeMover.runtime.Kairos.queryController();
        var other = TestBubbleFactory.createTestBubble(10, new Random(7));
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior);
        var second = new SimulationBubble(other, new RandomWalkBehavior(new Random(43), 5.0f, 10.0f, 0.1f,
                                                                        WorldBounds.DEFAULT));
        try {
            simulation.start();
            second.start();

            awaitTicks(simulation, 3);
            awaitTicks(second, 3);
            assertSame(callers, com.hellblazer.primeMover.runtime.Kairos.queryController(),
                       "building and starting a simulation leaves the calling thread's controller as it was");
        } finally {
            second.shutdown();
        }
    }

    /** One controller for the bubble's life: a restart neither replaces it nor leaves one behind. */
    @Test
    void restartsKeepTheOneController() throws Exception {
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior, 1L);
        var controller = simulation.getController();
        for (int i = 0; i < 100; i++) {
            simulation.start();
            if (i % 10 == 0) {
                awaitTicks(simulation, simulation.getMetrics().getTotalTicks() + 2); // some runs end, some do not
            }
            simulation.stop();
            assertSame(controller, simulation.getController(), "restart " + i + " replaced the controller");
        }
        simulation.start();
        awaitTicks(simulation, simulation.getMetrics().getTotalTicks() + 1);
    }

    /**
     * The controller's time does not go back across a restart, and the time the bubble stood stopped is taken up at
     * once, not ticked through one interval at a time.
     */
    @Test
    void aRestartMovesSimulatedTimeOnAndNeverBack() throws Exception {
        var skew = new AtomicLong();
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior, 16L, WorldBounds.DEFAULT, aheadBy(skew));
        simulation.start();
        awaitTicks(simulation, 5);
        simulation.stop();
        var controller = simulation.getController();
        var before = controller.getCurrentTime();
        var ticks = simulation.getMetrics().getTotalTicks();
        var hour = TimeUnit.HOURS.toNanos(1);
        skew.set(hour); // as if the bubble had stood stopped for an hour
        try {
            simulation.start();

            await().atMost(Duration.ofSeconds(60)).until(() -> controller.getCurrentTime() - before >= hour);
            assertTrue(simulation.getMetrics().getTotalTicks() > ticks);
            simulation.stop();
            assertTrue(controller.getCurrentTime() >= before + hour);
        } finally {
            skew.set(0); // the queued tick is then an hour off, and shutdown() stops the controller
        }
    }

    /** stop(), start(), stop(), start() around a tick that outlasts the wait: nothing runs beside that tick. */
    @Test
    void restartsAroundAHeldTickNeverRunTwoAtOnce() throws Exception {
        var parking = new ParkingBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                 WorldBounds.DEFAULT), 0);
        try {
            simulation = new SimulationBubble(bubble, parking, 16L);
            simulation.start();
            assertTrue(parking.parked.await(60, TimeUnit.SECONDS));
            simulation.setStopWaitForTesting(Duration.ofMillis(1));
            simulation.stop();
            simulation.start();
            simulation.stop();
            simulation.start();

            simulation.setStopWaitForTesting(Duration.ofSeconds(60));
            var stopper = new Thread(simulation::stop);
            stopper.start();

            // nothing releases the tick during this second: a stop() that returns in it did not wait for the tick
            assertFalse(stopper.join(Duration.ofSeconds(1)), "stop() returned over the held tick");
            parking.release.countDown();
            assertTrue(stopper.join(Duration.ofSeconds(60)));
            assertEquals(1, parking.maxInside.get(), "two ticks ran at once");
        } finally {
            parking.release.countDown();
        }
    }

    /** The same four calls from inside a tick: each stop() returns there without waiting, and no second tick starts. */
    @Test
    void restartsFromInsideATickNeverRunTwoAtOnce() throws Exception {
        var parking = new ParkingBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                 WorldBounds.DEFAULT), 0);
        parking.beforeParking = () -> {
            simulation.stop();
            simulation.start();
            simulation.stop();
            simulation.start();
        };
        try {
            simulation = new SimulationBubble(bubble, parking, 16L);
            simulation.setStopWaitForTesting(Duration.ofSeconds(60)); // a stop() that waited here would not return
            simulation.start();
            assertTrue(parking.parked.await(30, TimeUnit.SECONDS), "stop() from within a tick waited for itself");
            var stopper = new Thread(simulation::stop);
            stopper.start();

            assertFalse(stopper.join(Duration.ofSeconds(1)), "stop() returned over the held tick");
            parking.release.countDown();
            assertTrue(stopper.join(Duration.ofSeconds(60)));
            assertEquals(1, parking.maxInside.get(), "two ticks ran at once");
        } finally {
            parking.release.countDown();
        }
    }

    /** A stop() made after another thread has restarted still waits for the tick an earlier run has in flight. */
    @Test
    void aStopAfterAnotherThreadRestartedStillWaitsForTheHeldTick() throws Exception {
        var parking = new ParkingBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                 WorldBounds.DEFAULT), 0);
        try {
            simulation = new SimulationBubble(bubble, parking, 16L);
            simulation.setStopWaitForTesting(Duration.ofSeconds(60));
            simulation.start();
            assertTrue(parking.parked.await(60, TimeUnit.SECONDS));
            var first = new Thread(simulation::stop);
            first.start();
            await().atMost(Duration.ofSeconds(60))
                   .until(() -> first.getState() == Thread.State.TIMED_WAITING || !first.isAlive());
            simulation.start();
            var third = new Thread(simulation::stop);
            third.start();

            assertFalse(third.join(Duration.ofSeconds(1)), "stop() returned over the held tick");
            parking.release.countDown();
            assertTrue(first.join(Duration.ofSeconds(60)));
            assertTrue(third.join(Duration.ofSeconds(60)));
        } finally {
            parking.release.countDown();
        }
    }

    /** An interrupt does not cut the wait for the tick in flight short, and is still set afterwards. */
    @Test
    void anInterruptedStopStillWaitsForTheTickInFlight() throws Exception {
        var parking = new ParkingBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                 WorldBounds.DEFAULT), 0);
        try {
            simulation = new SimulationBubble(bubble, parking, 16L);
            simulation.setStopWaitForTesting(Duration.ofSeconds(60));
            simulation.start();
            assertTrue(parking.parked.await(60, TimeUnit.SECONDS));
            var interrupted = new AtomicBoolean();
            var stopper = new Thread(() -> {
                Thread.currentThread().interrupt();
                simulation.stop();
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            stopper.start();

            assertFalse(stopper.join(Duration.ofSeconds(1)), "the interrupt cut the wait short");
            parking.release.countDown();
            assertTrue(stopper.join(Duration.ofSeconds(60)));
            assertTrue(interrupted.get(), "the interrupt was swallowed");
        } finally {
            parking.release.countDown();
        }
    }

    /** shutdown() is final, also for a start() made while it is still waiting for a tick. */
    @Test
    void aShutDownBubbleDoesNotStartAgain() throws Exception {
        var parking = new ParkingBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                 WorldBounds.DEFAULT), 0);
        try {
            simulation = new SimulationBubble(bubble, parking, 16L);
            simulation.setStopWaitForTesting(Duration.ofSeconds(60));
            simulation.start();
            assertTrue(parking.parked.await(60, TimeUnit.SECONDS));
            var closer = new Thread(simulation::shutdown);
            closer.start();
            await().atMost(Duration.ofSeconds(60))
                   .until(() -> closer.getState() == Thread.State.TIMED_WAITING || !closer.isAlive());

            assertThrows(IllegalStateException.class, simulation::start, "started while shutting down");
            parking.release.countDown();
            assertTrue(closer.join(Duration.ofSeconds(60)));
            assertThrows(IllegalStateException.class, simulation::start, "started after shutdown");
            assertFalse(simulation.isRunning());
        } finally {
            parking.release.countDown();
        }
    }

    /** With the next tick far off there is nothing to wait for, and shutdown() stops the controller all the same. */
    @Test
    void shutdownStopsTheControllerOfALongInterval() throws Exception {
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior, 100_000L);
        var stops = new AtomicInteger();
        simulation.setControllerStopForTesting(controller -> {
            stops.incrementAndGet();
            controller.stop();
        });
        simulation.setStopWaitForTesting(Duration.ofMillis(10));
        simulation.start();
        awaitTicks(simulation, 1);
        await().atMost(Duration.ofSeconds(60)).until(() -> simulation.getController().getCurrentTime() > 0);

        simulation.shutdown();

        await().atMost(Duration.ofSeconds(60)).until(() -> stops.get() == 1);
    }

    /** A queued tick that is far off does not let shutdown() stop the controller under an event that is running. */
    @Test
    void shutdownLeavesTheControllerToARunningEventThoughTheNextTickIsFarOff() throws Exception {
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior, 100_000L);
        var stops = countControllerStops(simulation);
        simulation.setStopWaitForTesting(Duration.ofMillis(10));
        simulation.start();
        awaitTicks(simulation, 1);
        var controller = simulation.getController();
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        controller.submit(() -> {
            // as a sleeping event does: the controller's time is well ahead while the event still runs
            controller.advance(TimeUnit.SECONDS.toNanos(10));
            running.countDown();
            try {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertTrue(running.await(60, TimeUnit.SECONDS));

            simulation.shutdown();

            assertEquals(0, stops.get(), "no controller is stopped under a running event");
        } finally {
            release.countDown();
        }
        await().atMost(Duration.ofSeconds(60)).until(() -> stops.get() == 1);
    }

    /** A tick that shuts its bubble down cannot wait for itself: the controller is stopped once it has returned. */
    @Test
    void aTickMayShutItsOwnBubbleDown() throws Exception {
        var uncaught = new CopyOnWriteArrayList<Throwable>();
        var handler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, thrown) -> uncaught.add(thrown));
        var parking = new ParkingBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                 WorldBounds.DEFAULT), 0);
        parking.beforeParking = () -> simulation.shutdown();
        parking.release.countDown(); // no parking: the tick only shuts down
        try {
            simulation = new SimulationBubble(bubble, parking, 16L);
            var stopped = new CountDownLatch(1);
            simulation.setControllerStopForTesting(controller -> {
                controller.stop();
                stopped.countDown();
            });
            var ends = EventEnds.of(simulation.getController());

            simulation.start();

            assertTrue(stopped.await(60, TimeUnit.SECONDS), "the controller was left running");
            ends.await();
            assertEquals(List.of(), ends.failures(), "the tick that shut its bubble down did not fail");
            assertEquals(List.of(), uncaught);
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(handler);
        }
    }

    /** A tick that threw posts no successor; shutdown() stops the controller all the same, at once. */
    @Test
    void shutdownStopsTheControllerAfterATickThrew() throws Exception {
        var throwing = new ParkingBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                  WorldBounds.DEFAULT), 0);
        throwing.beforeParking = () -> {
            throw new IllegalStateException("the tick fails");
        };
        simulation = new SimulationBubble(bubble, throwing, 16L);
        var stops = countControllerStops(simulation);
        var ends = EventEnds.of(simulation.getController());
        simulation.start();
        ends.await();
        assertEquals(List.of("the tick fails"), ends.failures().stream().map(Throwable::getMessage).toList());

        simulation.shutdown();

        assertEquals(1, stops.get());
    }

    /** A tick that throws schedules no next one: the next start() begins a new run instead of doing nothing. */
    @Test
    void startAfterATickThrewTicksAgain() throws Exception {
        var throwing = new ParkingBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                  WorldBounds.DEFAULT), 0);
        throwing.beforeParking = () -> {
            throw new IllegalStateException("the tick fails");
        };
        simulation = new SimulationBubble(bubble, throwing, 16L);
        var ends = EventEnds.of(simulation.getController());
        simulation.start();
        ends.await();
        assertEquals(1, ends.failures().size(), "the premise: the tick threw");

        simulation.start();

        awaitTicks(simulation, 3);
    }

    /** A tick that throws ends the run: the bubble says it is not running until start() begins another. */
    @Test
    void aSimulationWhoseTickThrewIsNotRunning() throws Exception {
        var throwing = new ParkingBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                  WorldBounds.DEFAULT), 0);
        throwing.beforeParking = () -> {
            throw new IllegalStateException("the tick fails");
        };
        simulation = new SimulationBubble(bubble, throwing, 16L);
        var ends = EventEnds.of(simulation.getController());
        simulation.start();
        ends.await();
        assertEquals(1, ends.failures().size(), "the premise: the tick threw");

        assertFalse(simulation.isRunning(), "no tick follows the one that threw");

        simulation.start();
        assertTrue(simulation.isRunning());
    }

    /**
     * No tick interval leaves the controller running: on either side of the second past which a queued tick is far off,
     * of the two seconds shutdown() waits, and of the two together.
     */
    @ParameterizedTest
    @ValueSource(longs = { 900, 1100, 1900, 2100, 2500, 3100 })
    void shutdownStopsTheControllerAtAnyTickInterval(long intervalMs) throws Exception {
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior, intervalMs);
        var stops = countControllerStops(simulation);
        simulation.start();
        awaitTicks(simulation, 1);

        simulation.shutdown();

        await().atMost(Duration.ofSeconds(60)).until(() -> stops.get() > 0);
        assertEquals(1, stops.get());
    }

    /** A stop() made after a tick has begun and before it holds the tick lock: that tick does no work. */
    @Test
    void aTickThatStopOvertakesDoesNothing() throws Exception {
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior, 16L);
        var lock = simulation.tickLockForTesting();
        lock.lock();
        try {
            simulation.start();
            await().atMost(Duration.ofSeconds(60)).until(lock::hasQueuedThreads);
            simulation.stop(); // does not wait: this thread holds the lock
        } finally {
            lock.unlock();
        }
        await().atMost(Duration.ofSeconds(60)).until(() -> simulation.getController().getTotalEvents() > 0);

        assertEquals(0, simulation.getMetrics().getTotalTicks());
    }

    /** A shutdown on the controller's thread before the first tick cannot wait there for that tick. */
    @Test
    void shutdownOnTheControllersThreadBeforeTheFirstTickDoesNotWaitForIt() throws Exception {
        simulation = new SimulationBubble(bubble, new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                         WorldBounds.DEFAULT), 16L);
        var stops = countControllerStops(simulation);
        simulation.setStopWaitForTesting(Duration.ofSeconds(120));
        var controller = simulation.getController();
        var returned = new CountDownLatch(1);
        controller.start();

        controller.submit(() -> {
            simulation.start(); // queues the first tick, which runs only once this event has returned
            simulation.shutdown();
            returned.countDown();
        });

        assertTrue(returned.await(60, TimeUnit.SECONDS), "shutdown() held the controller's thread");
        await().atMost(Duration.ofSeconds(60)).until(() -> stops.get() == 1);
        assertEquals(0, simulation.getMetrics().getTotalTicks());
    }

    private static AtomicInteger countControllerStops(SimulationBubble bubble) {
        var stops = new AtomicInteger();
        bubble.setControllerStopForTesting(controller -> {
            stops.incrementAndGet();
            controller.stop();
        });
        return stops;
    }

    private static Clock aheadBy(AtomicLong skew) {
        return new Clock() {
            @Override
            public long currentTimeMillis() {
                return Clock.system().currentTimeMillis();
            }

            @Override
            public long nanoTime() {
                return Clock.system().nanoTime() + skew.get();
            }
        };
    }

    /** A second start() of a running simulation does not add a second chain of ticks. */
    @Test
    void startingARunningSimulationDoesNotDoubleItsRate() throws Exception {
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior, 16L);
        simulation.start();
        simulation.start();

        awaitTicks(simulation, 60);
        var ticks = simulation.getMetrics().getTotalTicks();
        var simulatedMs = simulation.getController().getCurrentTime() / 1_000_000;
        simulation.stop();

        // One chain ticks once per 16 ms of simulated time; two tick twice. The margin covers the reads being apart
        assertTrue(ticks * 16 <= simulatedMs * 3 / 2,
                   ticks + " ticks in " + simulatedMs + " ms of simulated time");
    }

    /** stop() returns only once the tick in flight has run to its end. */
    @Test
    void stopWaitsForTheTickInFlight() throws Exception {
        var parking = new ParkingBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                 WorldBounds.DEFAULT), 0);
        simulation = new SimulationBubble(bubble, parking);
        simulation.setStopWaitForTesting(Duration.ofSeconds(60));
        simulation.start();
        assertTrue(parking.parked.await(60, TimeUnit.SECONDS));
        var ticksWhenStopReturned = new AtomicLong(-1);
        var stopper = new Thread(() -> {
            simulation.stop();
            ticksWhenStopReturned.set(simulation.getMetrics().getTotalTicks());
        });
        stopper.start();
        // Either stop() is waiting, or it has already returned without doing so
        await().atMost(Duration.ofSeconds(60))
               .until(() -> stopper.getState() == Thread.State.TIMED_WAITING || !stopper.isAlive());

        parking.release.countDown();

        assertTrue(stopper.join(Duration.ofSeconds(60)));
        assertEquals(1, ticksWhenStopReturned.get(), "the tick in flight finished before stop() returned");
    }

    /**
     * A stop that gives up on a tick in flight leaves the controller running, so a restart queues its first tick behind
     * that one on the same controller: the two do not run at once, and one chain of ticks runs.
     */
    @Test
    void restartWhileATickIsInFlightRunsOneChain() throws Exception {
        var uncaught = new CopyOnWriteArrayList<Throwable>();
        var handler = Thread.getDefaultUncaughtExceptionHandler();
        // A tick that fails is logged, and seen by a listener below; only what escapes the event loop reaches this
        Thread.setDefaultUncaughtExceptionHandler((thread, thrown) -> uncaught.add(thrown));
        var parking = new ParkingBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                 WorldBounds.DEFAULT), 0);
        try {
            simulation = new SimulationBubble(bubble, parking, 16L);
            var ends = EventEnds.of(simulation.getController());
            simulation.start();
            assertTrue(parking.parked.await(60, TimeUnit.SECONDS));

            simulation.setStopWaitForTesting(Duration.ofMillis(1));
            simulation.stop(); // gives up: the tick is held
            var controller = simulation.getController();
            simulation.start();
            assertSame(controller, simulation.getController(), "a controller of its own would tick beside the held one");
            parking.release.countDown();

            awaitTicks(simulation, 30);
            var ticks = simulation.getMetrics().getTotalTicks();
            var simulatedMs = simulation.getController().getCurrentTime() / 1_000_000;
            // One chain ticks once per 16 ms of simulated time; two tick twice. The margin covers the reads being apart
            assertTrue(ticks * 16 <= simulatedMs * 3 / 2,
                       ticks + " ticks in " + simulatedMs + " ms of simulated time");
            simulation.setStopWaitForTesting(Duration.ofSeconds(60));
            simulation.stop();
            assertEquals(List.of(), ends.failures(), "no tick failed");
            assertEquals(List.of(), uncaught);
        } finally {
            parking.release.countDown();
            Thread.setDefaultUncaughtExceptionHandler(handler);
        }
    }

    /**
     * shutdown() does not stop the controller under a tick that is still in flight: Prime-Mover's stop() does not wait
     * for it, so the stop is made once the tick has returned.
     */
    @Test
    void shutdownLeavesTheControllerToATickStillInFlight() throws Exception {
        var uncaught = new CopyOnWriteArrayList<Throwable>();
        var handler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, thrown) -> uncaught.add(thrown));
        var parking = new ParkingBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                 WorldBounds.DEFAULT), 0);
        try {
            simulation = new SimulationBubble(bubble, parking);
            simulation.start();
            assertTrue(parking.parked.await(60, TimeUnit.SECONDS));
            simulation.setStopWaitForTesting(Duration.ofMillis(1));
            var stops = new AtomicInteger();
            simulation.setControllerStopForTesting(controller -> {
                stops.incrementAndGet();
                controller.stop();
            });

            var ends = EventEnds.of(simulation.getController()); // of the held tick
            simulation.shutdown(); // gives up: the tick is held
            assertEquals(0, stops.get(), "no controller is stopped under a tick in flight");
            parking.release.countDown();

            ends.await();
            assertEquals(List.of(), ends.failures(), "the held tick ran to its end without throwing");
            await().atMost(Duration.ofSeconds(60)).until(() -> stops.get() == 1);
            assertEquals(List.of(), uncaught);
        } finally {
            parking.release.countDown();
            Thread.setDefaultUncaughtExceptionHandler(handler);
        }
    }

    /** With nothing in flight, shutdown() stops the run's controller. */
    @Test
    void shutdownStopsTheController() throws Exception {
        simulation = new SimulationBubble(bubble, new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                         WorldBounds.DEFAULT));
        var stops = new AtomicInteger();
        simulation.setControllerStopForTesting(controller -> {
            stops.incrementAndGet();
            controller.stop();
        });
        simulation.start();
        awaitTicks(simulation, 1);

        simulation.shutdown();

        assertEquals(1, stops.get());
    }

    /**
     * Events of a caller's own on a bubble's controller, which block and move the controller's time on. The time an
     * event has slept is when what it posts falls due, the event of a blocking call included.
     */
    @Entity
    public static class Sleeper {
        public void sleepThen(long nanos, long ahead, Runnable after) {
            Kronos.blockingSleep(nanos);
            Kronos.sleep(ahead);
            after.run();
        }

        /** Block on a call whose own event is {@code ahead} off, so that nothing runs after this one has blocked. */
        public void blockBehind(long ahead) {
            Kronos.sleep(ahead);
            Kronos.blockingSleep(1);
        }
    }

    /** A bubble whose first tick has run and whose next is an hour off, counting the stops of its controller. */
    private AtomicInteger startWithAFarOffTick() throws InterruptedException {
        simulation = new SimulationBubble(bubble, new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                         WorldBounds.DEFAULT), 3_600_000L);
        var stops = new AtomicInteger();
        simulation.setControllerStopForTesting(controller -> {
            stops.incrementAndGet();
            controller.stop();
        });
        var firstTick = EventEnds.of(simulation.getController());
        simulation.start();
        firstTick.await();
        simulation.setStopWaitForTesting(Duration.ofMillis(1));
        return stops;
    }

    /**
     * An event of a caller's own moves the controller's time back to now. The queued tick is an hour off all the same,
     * and shutdown() stops the controller without waiting for it.
     */
    @Test
    void shutdownStopsTheControllerOfAFarOffTickAfterACallersEvent() throws Exception {
        var stops = startWithAFarOffTick();
        var controller = simulation.getController();
        var onTheFarOffTick = controller.getCurrentTime();
        var ran = EventEnds.of(controller);
        controller.submit(() -> { });
        ran.await();
        assertTrue(onTheFarOffTick - controller.getCurrentTime() > TimeUnit.MINUTES.toNanos(30),
                   "the premise: the caller's event moved the controller's time back");

        simulation.shutdown();

        assertEquals(1, stops.get(), "the controller was not stopped by the time shutdown() returned");
    }

    /**
     * A restart's first tick is queued for the controller's time at the start, not for the far-off time of the stopped
     * run's. shutdown() before it has run does not take it for a far-off one, and does not stop the controller under
     * it.
     */
    @Test
    void shutdownBeforeARestartsFirstTickDoesNotTakeItForAFarOffOne() throws Exception {
        var stops = startWithAFarOffTick();
        var controller = simulation.getController();
        var onTheFarOffTick = controller.getCurrentTime();
        var callers = new AtomicBoolean();
        var movedBack = new AtomicBoolean();
        var stopsAtReturn = new AtomicInteger(-1);
        var returned = new CountDownLatch(1);
        controller.addEventListener(new EventListener() {
            @Override
            public void ended(Event event, long time) {
                if (!callers.compareAndSet(true, false)) {
                    return;
                }
                movedBack.set(onTheFarOffTick - controller.getCurrentTime() > TimeUnit.MINUTES.toNanos(30));
                simulation.stop();
                simulation.start(); // the new run's first tick cannot run until this callback has returned
                simulation.shutdown();
                stopsAtReturn.set(stops.get());
                returned.countDown();
            }
        });

        controller.submit(() -> callers.set(true)); // moves the controller's time back, where start() then posts

        assertTrue(returned.await(60, TimeUnit.SECONDS), "shutdown() did not return");
        assertTrue(movedBack.get(), "the premise: the caller's event moved the controller's time back");
        assertEquals(0, stopsAtReturn.get(), "the queued tick of the new run was taken for a far-off one");
        await().atMost(Duration.ofSeconds(60)).until(() -> stops.get() == 1);
    }

    /** An event that has blocked is no longer being evaluated: nothing holds the stop back. */
    @Test
    void shutdownStopsTheControllerAtOnceUnderABlockedEventAndAFarOffTick() throws Exception {
        var stops = startWithAFarOffTick();
        var controller = simulation.getController();
        var blocked = new CountDownLatch(1);
        controller.addEventListener(new EventListener() {
            @Override
            public void blocked(Event event, Event on, long time) {
                blocked.countDown();
            }
        });
        try {
            var sleeper = new Sleeper();
            controller.submit(() -> sleeper.blockBehind(TimeUnit.HOURS.toNanos(1)));
            assertTrue(blocked.await(60, TimeUnit.SECONDS), "the event did not block");

            simulation.shutdown();

            assertEquals(1, stops.get(), "the controller was not stopped by the time shutdown() returned");
        } finally {
            controller.close(); // ends the blocked event
        }
    }

    /**
     * An event that has been resumed is being evaluated again: the controller is not stopped under it, although the
     * queued tick is an hour off.
     */
    @Test
    void shutdownDoesNotStopTheControllerUnderAResumedEvent() throws Exception {
        var stops = startWithAFarOffTick();
        var controller = simulation.getController();
        var resumed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            var sleeper = new Sleeper();
            controller.submit(() -> sleeper.sleepThen(TimeUnit.MILLISECONDS.toNanos(1), TimeUnit.HOURS.toNanos(1), () -> {
                resumed.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertTrue(resumed.await(60, TimeUnit.SECONDS), "the event did not resume");

            simulation.shutdown();

            assertEquals(0, stops.get(), "the controller was stopped under the resumed event");
            release.countDown();
            await().atMost(Duration.ofSeconds(60)).until(() -> stops.get() == 1);
        } finally {
            release.countDown();
            controller.close();
        }
    }

    /**
     * Cleanup drops the velocity-cache entries of entities that are gone and keeps the others. It runs directly
     * after deterministic {@code step()} calls; the old form started the controller and slept 31 seconds for the
     * 1800-tick cycle to come round (Luciferase-mklrp).
     */
    @Test
    void testCleanupDropsVelocitiesOfRemovedEntities() {
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior);
        for (int i = 0; i < 20; i++) {
            bubble.addEntity("temp-" + i, new Point3f(100, 100, 100), null);
        }
        simulation.step(0.016f);
        var total = bubble.entityCount();
        assertEquals(total, simulation.velocityCacheSize(), "a step caches one velocity per entity");

        var records = bubble.getAllEntityRecords();
        var removed = records.size() / 2;
        for (int i = 0; i < removed; i++) {
            bubble.removeEntity(records.get(i).id());
        }
        assertEquals(total, simulation.velocityCacheSize(), "removal alone leaves stale entries");

        simulation.cleanupRemovedEntities();

        assertEquals(total - removed, bubble.entityCount());
        assertEquals(total - removed, simulation.velocityCacheSize(),
                     "cleanup drops exactly the removed entities' entries");
    }

    /**
     * The timer path itself calls cleanup: the tick counter is placed one tick before the cleanup tick, the
     * controller runs the real {@code physicsTick}, and the entries of removed entities are gone after it. A
     * physicsTick that no longer called cleanup leaves them, and this test fails at its deadline. The counter is
     * placed through a package-private seam; there is no sleep for 1800 ticks and no clock to inject (the bubble
     * is driven by a wall-clock controller).
     */
    @Test
    void testTimerPathRunsCleanupOnTheCleanupTick() throws Exception {
        var behavior = new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f, WorldBounds.DEFAULT);
        simulation = new SimulationBubble(bubble, behavior);
        simulation.step(0.016f);
        var total = bubble.entityCount();
        assertEquals(total, simulation.velocityCacheSize());
        var records = bubble.getAllEntityRecords();
        var removed = records.size() / 2;
        for (int i = 0; i < removed; i++) {
            bubble.removeEntity(records.get(i).id());
        }
        assertEquals(total, simulation.velocityCacheSize(), "removal alone leaves stale entries");
        simulation.setTickCountForTesting(1799L);  // the next tick is tick 1800

        simulation.start();
        try {
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (simulation.velocityCacheSize() != total - removed && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }
            assertEquals(total - removed, simulation.velocityCacheSize(),
                         "the timer-driven tick 1800 ran the cleanup");
            assertTrue(simulation.getTickCount() >= 1800L);
        } finally {
            simulation.stop();
        }
    }

    /**
     * The predator-prey mode of the visualization server: its two behaviours read each other's motion from the
     * records, so a hunter that closes on a prey is seen to (Luciferase-rfxk9).
     */
    @Test
    void aClosingHunterSetsOffItsPreyUnderThisBubble() {
        var sea = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 16L);
        sea.addEntity("prey", new Point3f(120f, 100f, 100f), EntityType.PREY);
        sea.addEntity("zz-hunter", new Point3f(100f, 100f, 100f), EntityType.PREDATOR);
        var behavior = new CompositeEntityBehavior(new RandomWalkBehavior(new Random(42), 5.0f, 10.0f, 0.1f,
                                                                          WorldBounds.DEFAULT));
        behavior.addBehavior(EntityType.PREY, new PreyBehavior());
        behavior.addBehavior(EntityType.PREDATOR, new PackHuntingBehavior());
        simulation = new SimulationBubble(sea, behavior);
        try {
            boolean burst = false;
            float fastest = 0;
            for (int i = 0; i < 200 && !burst; i++) {
                simulation.step(0.016f);
                burst = sea.behaviourMemory("prey").effort() > 0;
                for (var r : sea.getAllEntityRecords()) {
                    if (r.id().equals("zz-hunter")) {
                        fastest = Math.max(fastest, r.velocity().length());
                    }
                }
            }
            assertTrue(fastest > 10, "the hunter's record says how it is moving: " + fastest);
            assertTrue(burst, "and the prey it closes on bolts");
        } finally {
            sea.close();
        }
    }

    /** The periodic trigger: every 1800 ticks, never at tick 0. */
    @Test
    void testCleanupIsDueEvery1800Ticks() {
        assertFalse(SimulationBubble.cleanupDue(0));
        assertFalse(SimulationBubble.cleanupDue(1));
        assertFalse(SimulationBubble.cleanupDue(1799));
        assertTrue(SimulationBubble.cleanupDue(1800));
        assertFalse(SimulationBubble.cleanupDue(1801));
        assertTrue(SimulationBubble.cleanupDue(3600));
    }
}
