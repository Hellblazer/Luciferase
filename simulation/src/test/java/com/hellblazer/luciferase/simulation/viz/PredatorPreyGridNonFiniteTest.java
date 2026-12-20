/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 2 (Luciferase-rfxk9.5), review item (a) of step 1d: a behaviour that returns a NaN or infinite
 * velocity costs one entity its move. The demo's apply phase refuses a non-finite new position or velocity, keeps
 * the entity's old state, and logs its id once, so one bad value does not make every later tick throw in the
 * snapshot (which stays fail-loud: see {@code BubbleSnapshotTest} and {@code PredatorPreyGridEntityBoxTest}).
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridNonFiniteTest {

    private static final int TICKS = 12;
    private static final int POISON_FROM = 3;

    /** Returns {@code bad} for each entity in {@code victims} from tick {@code POISON_FROM} on, and as the delegate for the rest. */
    private record Poison(EntityBehavior delegate, Map<String, Vector3f> victims) implements EntityBehavior {
        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
            var bad = victims.get(perception.entityId());
            if (bad != null && perception.tick() >= POISON_FROM) {
                return new Vector3f(bad);
            }
            return delegate.computeVelocity(perception, velocity, deltaTime);
        }

        @Override
        public float getAoiRadius() {
            return delegate.getAoiRadius();
        }

        @Override
        public float getMaxSpeed() {
            return delegate.getMaxSpeed();
        }

        @Override
        public float sensingRadius() {
            return delegate.sensingRadius();
        }
    }

    private static Map<String, EnhancedBubble.EntityRecord> recordsById(PredatorPreyGridSimulation sim) {
        var all = new HashMap<String, EnhancedBubble.EntityRecord>();
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                all.put(r.id(), r);
            }
        }
        return all;
    }

    /** The ids of the {@code count} entities of {@code type} with the smallest ids: seeded, so the same entities on every run. */
    private static Set<String> some(PredatorPreyGridSimulation sim, EntityType type, int count) {
        var ids = new TreeSet<String>();
        for (var r : recordsById(sim).values()) {
            if (r.type() == type) {
                ids.add(r.id());
            }
        }
        var picked = new TreeSet<String>();
        for (var id : ids) {
            if (picked.size() < count) {
                picked.add(id);
            }
        }
        return picked;
    }

    /**
     * Runs the seeded SMALL simulation with each of {@code bads} injected as the new velocity of one entity of
     * {@code type} (the entities of that type with the smallest ids) from tick 3, and checks what the bad values cost.
     */
    private static void run(EntityType type, Vector3f[] bads) {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(PredatorPreyGridSimulation.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            int entities = sim.probe().accountantTotal();
            var chosen = new ArrayList<>(some(sim, type, bads.length));
            var victims = new HashMap<String, Vector3f>();
            for (int i = 0; i < bads.length; i++) {
                victims.put(chosen.get(i), bads[i]);
            }
            sim.bindBehavior(type, new Poison(sim.behaviorFor(type), victims));

            var frozen = new HashMap<String, EnhancedBubble.EntityRecord>();
            int moved = 0;
            int others = 0;
            for (int t = 1; t <= TICKS; t++) {
                var before = recordsById(sim);
                long refusedBefore = sim.movesRefusedNonFinite();
                assertDoesNotThrow(sim::tick, "tick " + t);
                var after = recordsById(sim);
                assertEquals(t >= POISON_FROM ? bads.length : 0, sim.movesRefusedNonFinite() - refusedBefore,
                             "refusals counted at tick " + t);

                var probe = sim.probe();
                assertTrue(probe.consistent(), "totals are consistent at tick " + t + ": " + probe);
                assertEquals(entities, probe.accountantTotal(), "no entity is lost, tick " + t);
                assertEquals(entities, after.size(), "every entity is still held once, tick " + t);

                for (var id : victims.keySet()) {
                    if (t >= POISON_FROM) {
                        // Refused: the record is what it was, bit for bit, position and velocity.
                        assertEquals(before.get(id).position(), after.get(id).position(), id + " keeps its position, tick " + t);
                        assertEquals(before.get(id).velocity(), after.get(id).velocity(), id + " keeps its velocity, tick " + t);
                        frozen.put(id, after.get(id));
                    }
                }
                if (t >= POISON_FROM) {
                    for (var e : after.entrySet()) {
                        if (!victims.containsKey(e.getKey())) {
                            others++;
                            if (!e.getValue().position().equals(before.get(e.getKey()).position())) {
                                moved++;
                            }
                        }
                    }
                }
            }
            assertEquals(bads.length, frozen.size());
            assertTrue(others > 0);
            assertEquals(others, moved, "every other entity moved on every tick from the first bad value on");

            assertEquals((long) bads.length * (TICKS - POISON_FROM + 1), sim.movesRefusedNonFinite(),
                         "every refusal is counted, once per entity per tick");

            // One line per entity, not one per tick, at error.
            for (var id : victims.keySet()) {
                var lines = appender.list.stream()
                                         .filter(e -> e.getFormattedMessage().contains(id))
                                         .filter(e -> e.getLevel() == Level.ERROR)
                                         .toList();
                assertEquals(1, lines.size(), id + " is logged once over " + (TICKS - POISON_FROM + 1) + " bad ticks: " + lines);
            }
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void aNaNVelocityCostsOneEntityItsMoveAndNothingElse() {
        run(EntityType.PREY, new Vector3f[] { new Vector3f(Float.NaN, 1f, 1f) });
    }

    @Test
    void anInfiniteVelocityCostsOneEntityItsMoveAndNothingElse() {
        run(EntityType.PREY, new Vector3f[] { new Vector3f(1f, Float.POSITIVE_INFINITY, 1f) });
    }

    @Test
    void severalBadEntitiesAreEachLoggedOnceAndTheRestKeepMoving() {
        run(EntityType.PREY, new Vector3f[] { new Vector3f(Float.NaN, Float.NaN, Float.NaN),
                                              new Vector3f(Float.NEGATIVE_INFINITY, 0f, 0f),
                                              new Vector3f(0f, 0f, Float.POSITIVE_INFINITY) });
    }

    /**
     * A predator has no herd, so nothing steers its velocity after the behaviour. An infinite component makes the new
     * position infinite on that axis, which {@code reflect} clamps to the world's edge; the position is finite and
     * only the velocity (which reflect leaves infinite) is bad. So only the velocity half of the apply guard stops this
     * one: a guard on the position alone lets it through, and the next tick's snapshot refuses the record.
     */
    @Test
    void anInfiniteVelocityOnAnEntityWithNoHerdIsStoppedByTheVelocityCheckAlone() {
        run(EntityType.PREDATOR, new Vector3f[] { new Vector3f(Float.POSITIVE_INFINITY, 0f, 0f) });
        run(EntityType.PREDATOR, new Vector3f[] { new Vector3f(0f, Float.NEGATIVE_INFINITY, 0f),
                                                  new Vector3f(1f, 1f, Float.POSITIVE_INFINITY) });
    }
}
