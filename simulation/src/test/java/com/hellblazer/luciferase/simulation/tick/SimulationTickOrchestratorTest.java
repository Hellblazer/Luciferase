/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.tick;

import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.FlockingBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.config.SimulationMetrics;
import com.hellblazer.luciferase.simulation.distributed.grid.BubbleCoordinate;
import com.hellblazer.luciferase.simulation.distributed.grid.BubbleGrid;
import com.hellblazer.luciferase.simulation.distributed.grid.GridConfiguration;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test SimulationTickOrchestrator using TDD methodology.
 * <p>
 * Tests verify tick orchestration logic:
 * - Velocity buffer swapping
 * - Grid iteration
 * - Metrics recording
 * - Periodic logging
 * - Exception handling
 *
 * @author hal.hildebrand
 */
class SimulationTickOrchestratorTest {

    private static final byte SPATIAL_LEVEL = 10;
    private static final long TICK_INTERVAL_MS = 16L;

    private TestClock testClock;
    private SimulationMetrics metrics;
    private FlockingBehavior behavior;
    private BubbleGrid<EnhancedBubble> bubbleGrid;
    private GridConfiguration gridConfig;

    @BeforeEach
    void setUp() {
        testClock = new TestClock(1000L); // Initialize with absolute time

        metrics = new SimulationMetrics();
        behavior = new FlockingBehavior();

        // Create 2x2 grid for testing
        gridConfig = GridConfiguration.of(2, 2, 100f, 100f);
        bubbleGrid = BubbleGrid.createEmpty(gridConfig);

        // Populate grid with bubbles
        for (int row = 0; row < gridConfig.rows(); row++) {
            for (int col = 0; col < gridConfig.columns(); col++) {
                var coord = new BubbleCoordinate(row, col);
                var bubble = new EnhancedBubble(java.util.UUID.randomUUID(), SPATIAL_LEVEL, TICK_INTERVAL_MS);
                bubbleGrid.setBubble(coord, bubble);
            }
        }
    }

    @Test
    void testVelocityBufferSwapping() {
        var swaps = new java.util.concurrent.atomic.AtomicInteger();
        var flocking = new com.hellblazer.luciferase.simulation.behavior.FlockingBehavior() {
            @Override
            public void swapVelocityBuffers() {
                swaps.incrementAndGet();
                super.swapVelocityBuffers();
            }
        };
        var orchestrator = SimulationTickOrchestrator.create(
            testClock,
            gridConfig,
            bubbleGrid,
            flocking,
            metrics,
            (bubble, deltaTime) -> {} // No-op entity update
        );

        orchestrator.executeTick();
        orchestrator.executeTick();

        assertEquals(2, swaps.get(), "each tick swaps the velocity buffers once");
    }

    @Test
    void testVelocityBufferSwappingWithNonFlockingBehavior() {
        // Given: Non-flocking behavior (no buffer swapping)
        var simpleBehavior = new EntityBehavior() {
            @Override
            public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity,
                                          EnhancedBubble bubble, float deltaTime) {
                return velocity;
            }

            @Override
            public float getAoiRadius() {
                return 10f;
            }

            @Override
            public float getMaxSpeed() {
                return 5f;
            }
        };

        var updated = new java.util.ArrayList<EnhancedBubble>();
        var orchestrator = SimulationTickOrchestrator.create(
            testClock,
            gridConfig,
            bubbleGrid,
            simpleBehavior,
            metrics,
            (bubble, deltaTime) -> updated.add(bubble)
        );

        // When: Execute tick
        orchestrator.executeTick();

        // Then: the tick completes without a buffer swap. executeTick logs and swallows what fails inside it, so the
        // tick count is what shows it completed
        assertEquals(1, orchestrator.getTickCount(), "the tick completed");
        assertEquals(4, updated.size(), "one update per bubble");
        assertEquals(4, new java.util.HashSet<>(updated).size(), "of four different bubbles");
    }

    @Test
    void testGridIteration() {
        // Given: Counter to track bubble updates
        var updateCount = new int[1];
        var orchestrator = SimulationTickOrchestrator.create(
            testClock,
            gridConfig,
            bubbleGrid,
            behavior,
            metrics,
            (bubble, deltaTime) -> updateCount[0]++
        );

        // When: Execute tick
        orchestrator.executeTick();

        // Then: All 4 bubbles were updated (2x2 grid)
        assertEquals(4, updateCount[0], "Should update all 4 bubbles in 2x2 grid");
    }

    @Test
    void testMetricsRecording() {
        // Given: Empty metrics
        assertEquals(0L, metrics.getTotalTicks());

        var orchestrator = SimulationTickOrchestrator.create(
            testClock,
            gridConfig,
            bubbleGrid,
            behavior,
            metrics,
            (bubble, deltaTime) -> testClock.advance(5L)   // each of the four bubbles takes 5 ms
        );

        // Advance clock for frame time measurement
        testClock.setTime(1000L);

        // When: Execute tick
        orchestrator.executeTick();

        // Then: Metrics were recorded
        assertEquals(1L, metrics.getTotalTicks(), "Should record 1 tick");
        assertEquals(20, metrics.getLastFrameTimeMs(), "the frame lasts as long as its four bubbles");
    }

    @Test
    void testPeriodicLogging() {
        // Given: Orchestrator with tick counter
        var tickCounter = new long[1];
        var orchestrator = SimulationTickOrchestrator.create(
            testClock,
            gridConfig,
            bubbleGrid,
            behavior,
            metrics,
            (bubble, deltaTime) -> {}
        );

        // When: Execute 600 ticks (logging threshold)
        for (int i = 0; i < 600; i++) {
            testClock.advance(16L); // Advance 16ms
            orchestrator.executeTick();
            tickCounter[0]++;
        }

        // Then: All ticks executed without exception
        assertEquals(600L, tickCounter[0]);
        assertEquals(600L, metrics.getTotalTicks());
    }

    @Test
    void testFullSequence() {
        // Given: Complete orchestrator setup with entity counting
        var totalEntitiesProcessed = new int[1];
        Function<EnhancedBubble, Integer> entityCounter = bubble -> {
            int count = bubble.entityCount();
            totalEntitiesProcessed[0] += count;
            return count;
        };

        var orchestrator = SimulationTickOrchestrator.create(
            testClock,
            gridConfig,
            bubbleGrid,
            behavior,
            metrics,
            (bubble, deltaTime) -> entityCounter.apply(bubble)
        );

        // Add entities to bubbles
        for (int row = 0; row < gridConfig.rows(); row++) {
            for (int col = 0; col < gridConfig.columns(); col++) {
                var bubble = bubbleGrid.getBubble(new BubbleCoordinate(row, col));
                bubble.addEntity("entity-" + row + "-" + col, new Point3f(0, 0, 0), null);
            }
        }

        // When: Execute tick
        testClock.setTime(1000L);
        orchestrator.executeTick();
        testClock.advance(100L); // 100ms later

        // Then: Full sequence executed
        assertEquals(1L, metrics.getTotalTicks());
        assertEquals(4, totalEntitiesProcessed[0], "Should process 4 entities (one per bubble)");
        assertEquals(0, metrics.getLastFrameTimeMs(), "the clock did not move during the tick");
    }

    @Test
    void aBubbleThatThrowsDoesNotStopTheOthersAndTheTickIsRecordedAsFailed() {
        var attempted = new java.util.ArrayList<EnhancedBubble>();
        var orchestrator = SimulationTickOrchestrator.create(testClock, gridConfig, bubbleGrid, behavior, metrics,
                                                             (bubble, deltaTime) -> {
                                                                 attempted.add(bubble);
                                                                 if (attempted.size() == 1) {
                                                                     throw new IllegalStateException("update failed");
                                                                 }
                                                             });
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(SimulationTickOrchestrator.class);
        var errors = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        errors.start();
        logger.addAppender(errors);
        try {
            assertDoesNotThrow(orchestrator::executeTick, "the orchestrator does not propagate the failure");
        } finally {
            logger.detachAppender(errors);
        }

        assertEquals(4, attempted.size(), "every bubble is updated");
        assertEquals(1, orchestrator.getTickCount());
        assertEquals(1, metrics.getFailedTicks());
        assertEquals(0, metrics.getTotalTicks());
        var failed = errors.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR).toList();
        assertEquals(1, failed.size());
        assertTrue(failed.get(0).getFormattedMessage().contains(attempted.get(0).id().toString()),
                   () -> failed.get(0).getFormattedMessage());

        orchestrator.executeTick();

        assertEquals(8, attempted.size());
        assertEquals(2, orchestrator.getTickCount());
        assertEquals(1, metrics.getFailedTicks());
        assertEquals(1, metrics.getTotalTicks());
    }

    @Test
    void aTickInWhichSeveralBubblesThrowIsOneFailedTick() {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var orchestrator = SimulationTickOrchestrator.create(testClock, gridConfig, bubbleGrid, behavior, metrics,
                                                             (bubble, deltaTime) -> {
                                                                 attempts.incrementAndGet();
                                                                 throw new IllegalStateException("update failed");
                                                             });

        orchestrator.executeTick();

        assertEquals(4, attempts.get());
        assertEquals(1, orchestrator.getTickCount());
        assertEquals(1, metrics.getFailedTicks());
        assertEquals(0, metrics.getTotalTicks());
    }

    @Test
    void testDeltaTimeCalculation() {
        // Given: Known tick interval
        var capturedDeltaTime = new float[1];
        var orchestrator = SimulationTickOrchestrator.create(
            testClock,
            gridConfig,
            bubbleGrid,
            behavior,
            metrics,
            (bubble, deltaTime) -> capturedDeltaTime[0] = deltaTime
        );

        // When: Execute tick
        orchestrator.executeTick();

        // Then: Delta time matches expected value (16ms = 0.016s)
        assertEquals(TICK_INTERVAL_MS / 1000.0f, capturedDeltaTime[0], 0.001f,
                    "Delta time should be " + TICK_INTERVAL_MS + "ms in seconds");
    }
}
