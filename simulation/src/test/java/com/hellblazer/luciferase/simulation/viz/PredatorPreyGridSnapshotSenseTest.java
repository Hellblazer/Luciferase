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
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 1d (Luciferase-rfxk9.4): what every entity senses on a tick is the state frozen when the tick began.
 * <p>
 * A probe stands in for each behaviour and checks, for every entity and every neighbour it senses, that the
 * neighbour is the one the start-of-tick state holds, at the position and with the velocity it had then, and that
 * the neighbours are exactly the start-of-tick entities of the same leaf within the entity's sensing radius. The
 * start-of-tick state is read from the bubbles before {@code tick()} is called, so the check does not depend on
 * how the tick is built inside. A tick that moves entities as it goes fails it on the first tick, because a later
 * entity then senses an earlier one at its new position.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridSnapshotSenseTest {

    private static final int TICKS = 40;

    /** Delegates to the real behaviour and checks what its perception holds against the state at the start of the tick. */
    private static final class Probe implements EntityBehavior {
        private final EntityBehavior real;
        final Map<String, EntityRecord> startOf = new HashMap<>();
        final Map<String, UUID> leafOf = new HashMap<>();
        final Map<String, Integer> calls = new HashMap<>();
        final List<String> failures = new ArrayList<>();
        int neighbourObservations;

        Probe(EntityBehavior real) {
            this.real = real;
        }

        void newTick() {
            calls.clear();
        }

        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
            var id = perception.entityId();
            calls.merge(id, 1, Integer::sum);
            float radius = perception.sensingRadius();
            var found = perception.withinRadius(radius);

            // What the start-of-tick state says the entity can sense: its own leaf, within its radius, by the same
            // single-precision distance the perception uses.
            var expected = new TreeSet<String>();
            var at = perception.position();
            float limit = radius * radius;
            for (var other : startOf.values()) {
                if (!leafOf.get(other.id()).equals(leafOf.get(id))) {
                    continue;
                }
                float dx = other.position().x - at.x;
                float dy = other.position().y - at.y;
                float dz = other.position().z - at.z;
                if (dx * dx + dy * dy + dz * dz <= limit) {
                    expected.add(other.id());
                }
            }
            var sensed = new TreeSet<String>();
            for (var n : found) {
                sensed.add(n.id());
                var start = startOf.get(n.id());
                neighbourObservations++;
                if (start == null) {
                    failures.add(id + " sensed " + n.id() + ", which was not in any leaf when the tick began");
                } else if (!start.position().equals(n.position()) || !start.velocity().equals(n.velocity())) {
                    failures.add(id + " sensed " + n.id() + " at " + n.position() + " moving " + n.velocity()
                                 + ", but it was at " + start.position() + " moving " + start.velocity() + " when the tick began");
                }
            }
            if (!expected.equals(sensed)) {
                failures.add(id + " sensed " + sensed.size() + " entities, the start of the tick holds " + expected.size()
                             + " within " + radius + " of " + at + " in its leaf");
            }
            return real.computeVelocity(perception, velocity, deltaTime);
        }

        @Override
        public float getAoiRadius() {
            return real.getAoiRadius();
        }

        @Override
        public float sensingRadius() {
            return real.sensingRadius();
        }

        @Override
        public float getMaxSpeed() {
            return real.getMaxSpeed();
        }
    }

    private static void captureStart(PredatorPreyGridSimulation sim, Probe... probes) {
        for (var probe : probes) {
            probe.startOf.clear();
            probe.leafOf.clear();
        }
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                for (var probe : probes) {
                    probe.startOf.put(r.id(), r);
                    probe.leafOf.put(r.id(), bubble.id());
                }
            }
        }
    }

    @Test
    void everyEntitySensesTheStateFrozenWhenTheTickBeganAndNoEntityIsSensedTwiceOrDecidedTwice() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var preyProbe = new Probe(sim.behaviorFor(EntityType.PREY));
            var predatorProbe = new Probe(sim.behaviorFor(EntityType.PREDATOR));
            sim.bindBehavior(EntityType.PREY, preyProbe);
            sim.bindBehavior(EntityType.PREDATOR, predatorProbe);

            int entities = sim.probe().accountantTotal();
            for (int t = 1; t <= TICKS; t++) {
                preyProbe.newTick();
                predatorProbe.newTick();
                captureStart(sim, preyProbe, predatorProbe);
                sim.tick();

                int tickNow = t;
                assertTrue(preyProbe.failures.isEmpty() && predatorProbe.failures.isEmpty(),
                           () -> "tick " + tickNow + ": " + first(preyProbe.failures, predatorProbe.failures));
                // Each entity was decided once: by exactly one behaviour, exactly one time.
                var all = new HashMap<String, Integer>(preyProbe.calls);
                predatorProbe.calls.forEach((k, v) -> all.merge(k, v, Integer::sum));
                assertEquals(entities, all.size(), "tick " + t + ": every entity was decided");
                assertTrue(all.values().stream().allMatch(c -> c == 1), "tick " + t + ": each entity was decided once");
            }
            // The check was not vacuous: entities did sense neighbours.
            assertTrue(preyProbe.neighbourObservations > 1000, "prey neighbour observations: " + preyProbe.neighbourObservations);
            assertTrue(predatorProbe.neighbourObservations > 0, "predator neighbour observations: " + predatorProbe.neighbourObservations);
        }
    }

    /** The same through a leaf split and a collapse, where entities change owner and the snapshots are of new leaves. */
    @Test
    void theSnapshotIsTakenAgainFromTheLeavesThatExistWhenTheTickBegins() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var preyProbe = new Probe(sim.behaviorFor(EntityType.PREY));
            var predatorProbe = new Probe(sim.behaviorFor(EntityType.PREDATOR));
            sim.bindBehavior(EntityType.PREY, preyProbe);
            sim.bindBehavior(EntityType.PREDATOR, predatorProbe);

            int ticksWithEntitiesInNewLeaves = 0;
            int bubbles = sim.grid().getBubbleCount();
            for (int t = 1; t <= 215; t++) {
                preyProbe.newTick();
                predatorProbe.newTick();
                captureStart(sim, preyProbe, predatorProbe);
                sim.tick();
                int tickNow = t;
                assertTrue(preyProbe.failures.isEmpty() && predatorProbe.failures.isEmpty(),
                           () -> "tick " + tickNow + ": " + first(preyProbe.failures, predatorProbe.failures));
                // Every owner change in the demo (spawn, move, split, collapse) is take-record and put-record, so no
                // record is ever re-made with zero velocity or radius. The unconverted sites (MultiDirectionalMigration,
                // EntityPhysicsManager, CrossProcessMigration) are not reached from the demo; this is what shows it.
                for (var bubble : sim.grid().getAllBubbles()) {
                    for (var r : bubble.getAllEntityRecords()) {
                        assertEquals(sim.behaviorFor(r.type()).sensingRadius(), r.sensingRadius(), "tick " + t + ": " + r.id());
                        assertTrue(r.sensingRadius() > 0f && r.velocity().length() > 0f, "tick " + t + ": " + r.id() + " was re-made");
                    }
                }
                if (sim.grid().getBubbleCount() != bubbles) {
                    bubbles = sim.grid().getBubbleCount();
                    ticksWithEntitiesInNewLeaves++;
                }
            }
            assertTrue(sim.splitsSucceeded() > 0 && sim.collapsesSucceeded() > 0, "the run split and collapsed");
            assertTrue(ticksWithEntitiesInNewLeaves >= 2, "the leaf set changed at least twice: " + ticksWithEntitiesInNewLeaves);
        }
    }

    private static String first(List<String> a, List<String> b) {
        return a.isEmpty() ? b.get(0) : a.get(0);
    }
}
