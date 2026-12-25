/**
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.distributed.grid;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.behavior.FlockingBehavior;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.time.Duration;
import org.slf4j.LoggerFactory;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Per-entity update-failure observability (Luciferase-nqk13).
 *
 * <p>{@code updateBubbleEntities} isolates a throwing entity — it logs and continues to the next entity so
 * one bad entity cannot abort a whole bubble's tick. That swallow was previously invisible. These tests pin
 * the fix: per-entity failures are counted ({@link GridMultiBubbleSimulation#getEntityUpdateFailureCount()})
 * AND the isolation holds (the tick still succeeds, the simulation stays healthy, and tickCount advances —
 * a per-entity failure does NOT trip the tick-level circuit-breaker).
 *
 * @author hal.hildebrand
 */
class GridMultiBubbleSimulationEntityFailureTest {

    /** FlockingBehavior whose per-entity velocity computation always throws — every entity update fails. */
    private static final class ThrowingComputeVelocity extends FlockingBehavior {
        @Override
        public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity,
                                        com.hellblazer.luciferase.simulation.bubble.EnhancedBubble bubble,
                                        float deltaTime) {
            throw new IllegalStateException("test-injected per-entity update failure for " + entityId);
        }
    }

    @Test
    void perEntityUpdateFailuresAreCountedAndIsolated() {
        var config = GridConfiguration.DEFAULT_2X2;
        try (var sim = new GridMultiBubbleSimulation(config, 20, WorldBounds.DEFAULT, new ThrowingComputeVelocity())) {
            sim.start();

            // Every entity's computeVelocity throws → the per-entity catch counts each and continues.
            await("per-entity failures are surfaced")
                .atMost(Duration.ofSeconds(10))
                .until(() -> sim.getEntityUpdateFailureCount() > 0);

            // Isolation held: a per-entity failure must NOT trip the tick-level breaker — the tick itself
            // completes (the catch is inside the per-entity loop), so the sim stays healthy and ticks advance.
            assertFalse(sim.isFailed(),
                        "a per-entity update failure must be isolated — it must NOT circuit-break the tick");
            assertTrue(sim.isHealthy(), "the simulation must remain healthy despite per-entity failures");
            await("ticks keep advancing despite per-entity failures")
                .atMost(Duration.ofSeconds(10))
                .until(() -> sim.getTickCount() > 0);
            assertEquals(0L, sim.getTickFailureCount(),
                         "per-entity failures must not be counted as tick failures (distinct surfaces)");
        }
    }

    /** Fails for the entities named, and records every entity it is asked about. */
    private static final class StuckEntities extends FlockingBehavior {
        private final Set<String> stuck = ConcurrentHashMap.newKeySet();
        private final Set<String> seen  = ConcurrentHashMap.newKeySet();

        @Override
        public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity,
                                        com.hellblazer.luciferase.simulation.bubble.EnhancedBubble bubble,
                                        float deltaTime) {
            seen.add(entityId);
            if (stuck.contains(entityId)) {
                throw new IllegalStateException("test-injected per-entity update failure");
            }
            return super.computeVelocity(entityId, position, velocity, bubble, deltaTime);
        }
    }

    @Test
    void eachStuckEntityIsNamedOnceAndAgainWhenItSticksAgain() {
        var behavior = new StuckEntities();
        var clock = new TestClock(1_000L);
        var logger = (Logger) LoggerFactory.getLogger(GridMultiBubbleSimulation.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        try (var sim = new GridMultiBubbleSimulation(GridConfiguration.DEFAULT_2X2, 20, WorldBounds.DEFAULT,
                                                     behavior)) {
            sim.setClock(clock);
            logger.addAppender(appender);
            sim.tick();
            var ids = behavior.seen.stream().sorted().toList();
            var one = ids.get(0);
            var two = ids.get(1);

            behavior.stuck.add(one);
            sim.tick();
            sim.tick();
            sim.tick();
            assertNamed(errors(appender), one);

            behavior.stuck.clear();
            sim.tick();                              // a tick with no failed entity
            clock.advance(60_000);
            behavior.stuck.add(one);
            sim.tick();
            assertNamed(errors(appender), one, one);

            behavior.stuck.add(two);
            sim.tick();
            assertNamed(errors(appender), one, one, two);

            behavior.stuck.remove(two);
            sim.tick();                              // two recovers while one stays stuck
            clock.advance(60_000);
            behavior.stuck.add(two);
            sim.tick();
            assertNamed(errors(appender), one, one, two, two);
        } finally {
            logger.detachAppender(appender);
        }
    }

    private static List<String> errors(ListAppender<ILoggingEvent> log) {
        return log.list.stream().filter(e -> e.getLevel() == Level.ERROR).map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static void assertNamed(List<String> errors, String... entities) {
        assertEquals(entities.length, errors.size(), errors.toString());
        for (var i = 0; i < entities.length; i++) {
            assertTrue(errors.get(i).startsWith("Entity update failed for entity " + entities[i] + " (lifetime "),
                       errors.toString());
        }
    }

    @Test
    void healthyEntitiesProduceNoUpdateFailures() {
        var config = GridConfiguration.DEFAULT_2X2;
        // Default FlockingBehavior — no injected failures.
        try (var sim = new GridMultiBubbleSimulation(config, 20, WorldBounds.DEFAULT)) {
            sim.start();
            await("simulation ticks").atMost(Duration.ofSeconds(10)).until(() -> sim.getTickCount() > 2);
            assertEquals(0L, sim.getEntityUpdateFailureCount(),
                         "a healthy simulation must report zero per-entity update failures");
        }
    }
}
