/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Vector3f;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 1c (Luciferase-rfxk9.3): the demo hands each behaviour a perception whose radius is the radius on
 * the entity's record, and the record carries its behaviour's declared radius through splits, collapses and
 * crossings.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridRadiusTest {

    /** A behaviour that hands every perception it is given to {@code onPerception}, then moves the entity as {@code delegate} would. */
    private record Spy(EntityBehavior delegate, Consumer<Perception> onPerception) implements EntityBehavior {
        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
            onPerception.accept(perception);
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

    /** The perception the demo gives an entity has the radius on the entity's record: in a world of 512, 53 and 74. */
    @Test
    void thePerceptionTheDemoBuildsCarriesTheRecordsRadius() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var seen = new HashMap<EntityType, Set<Float>>();
            for (var type : EntityType.values()) {
                var behavior = sim.behaviorFor(type);
                if (behavior != null) {
                    var radii = new HashSet<Float>();
                    seen.put(type, radii);
                    sim.bindBehavior(type, new Spy(behavior, p -> radii.add(p.sensingRadius())));
                }
            }
            sim.tick();

            assertEquals(Set.of(52.786312f), seen.get(EntityType.PREY), "prey");
            assertEquals(Set.of(73.90083f), seen.get(EntityType.PREDATOR), "predators");
        }
    }

    /** A behaviour that asks for more than the record carries makes the tick throw, naming both numbers. */
    @Test
    void aBehaviourAskingForMoreThanTheRecordCarriesIsRefusedByTheTick() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var real = sim.behaviorFor(EntityType.PREY);
            sim.bindBehavior(EntityType.PREY, new Spy(real, p -> p.withinRadius(60f)));

            var refused = assertThrows(IllegalArgumentException.class, sim::tick);
            assertTrue(refused.getMessage().contains("60.0") && refused.getMessage().contains("52.786312"),
                       refused.getMessage());
        }
    }

    /**
     * After splits, collapses and crossings, every record's radius is its type's declared radius: the record moves
     * whole, and nothing resets it.
     */
    @Test
    void everyRecordKeepsItsBehavioursDeclaredRadiusThroughSplitsCollapsesAndCrossings() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var owner = new HashMap<String, UUID>();
            int crossings = 0;
            long checked = 0;
            for (int t = 1; t <= 260; t++) {
                sim.tick();
                boolean topologyTick = t % PredatorPreyGridSimulationTest.SMALL.topologyCheckInterval() == 0;
                var now = new HashMap<String, UUID>();
                for (var bubble : sim.grid().getAllBubbles()) {
                    for (var r : bubble.getAllEntityRecords()) {
                        assertNotNull(r.type(), "record of " + r.id() + " at tick " + t);
                        assertEquals(sim.behaviorFor(r.type()).sensingRadius(), r.sensingRadius(),
                                     "radius of " + r.id() + " (" + r.type() + ") at tick " + t);
                        now.put(r.id(), bubble.id());
                        checked++;
                    }
                }
                if (!topologyTick) {
                    for (var e : now.entrySet()) {
                        var before = owner.get(e.getKey());
                        if (before != null && !before.equals(e.getValue())) {
                            crossings++;
                        }
                    }
                }
                owner.clear();
                owner.putAll(now);
            }

            assertTrue(sim.splitsSucceeded() > 0 && sim.collapsesSucceeded() > 0, "the run must split and collapse");
            assertTrue(crossings > 0, "the run must have entities cross a leaf face between topology checks");
            assertTrue(checked > 186 * 200L, "every entity checked on every tick: " + checked);
        }
    }
}
