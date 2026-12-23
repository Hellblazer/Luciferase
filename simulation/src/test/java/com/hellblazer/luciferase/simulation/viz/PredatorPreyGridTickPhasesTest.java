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
import com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Phase;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.PhaseListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 1d (Luciferase-rfxk9.4) and step 3b (Luciferase-rfxk9.7): a tick is snapshot, advertise, send, sense, apply,
 * topology, each finished for every bubble before the next begins; sense writes nothing, and apply is where positions, velocities and owners change.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridTickPhasesTest {

    /** Every entity's id, position, velocity and leaf, as bits, so that any change at all is a difference. */
    private static Map<String, String> state(PredatorPreyGridSimulation sim) {
        var all = new TreeMap<String, String>();
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                var p = r.position();
                var v = r.velocity();
                all.put(r.id(), Float.floatToRawIntBits(p.x) + " " + Float.floatToRawIntBits(p.y) + " " + Float.floatToRawIntBits(p.z)
                                + " " + Float.floatToRawIntBits(v.x) + " " + Float.floatToRawIntBits(v.y) + " "
                                + Float.floatToRawIntBits(v.z) + " in " + bubble.id());
            }
        }
        return all;
    }

    @Test
    void aTickRunsSnapshotAdvertiseSendSenseApplyTopologyInThatOrderEveryTick() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var events = new ArrayList<String>();
            sim.setPhaseListener(new PhaseListener() {
                @Override
                public void started(Phase phase) {
                    events.add("start " + phase);
                }

                @Override
                public void finished(Phase phase) {
                    events.add("end " + phase);
                }
            });
            for (int t = 0; t < 3; t++) {
                sim.tick();
            }
            var oneTick = new ArrayList<String>();
            for (var phase : EnumSet.allOf(Phase.class)) {
                oneTick.add("start " + phase);
                oneTick.add("end " + phase);
            }
            assertEquals(List.of(Phase.SNAPSHOT, Phase.ADVERTISE, Phase.SEND, Phase.SENSE, Phase.RESOLVE, Phase.REMOVE,
                                 Phase.APPLY, Phase.TOPOLOGY), List.of(Phase.values()));
            var expected = new ArrayList<String>();
            for (int t = 0; t < 3; t++) {
                expected.addAll(oneTick);
            }
            assertEquals(expected, events, "each phase starts and ends before the next starts, every tick");
        }
    }

    @Test
    void nothingIsWrittenBeforeRemoveAndApplyWritesEveryTick() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var atSnapshot = new ArrayList<Map<String, String>>();
            var atRemoveStart = new ArrayList<Map<String, String>>();
            var atApplyStart = new ArrayList<Map<String, String>>();
            var atApplyEnd = new ArrayList<Map<String, String>>();
            sim.setPhaseListener(new PhaseListener() {
                @Override
                public void finished(Phase phase) {
                    switch (phase) {
                        case SNAPSHOT -> atSnapshot.add(state(sim));
                        case APPLY -> atApplyEnd.add(state(sim));
                        default -> { }
                    }
                }

                @Override
                public void started(Phase phase) {
                    if (phase == Phase.REMOVE) {
                        atRemoveStart.add(state(sim));
                    }
                    if (phase == Phase.APPLY) {
                        atApplyStart.add(state(sim));
                    }
                }
            });
            var beforeFirstTick = state(sim);
            for (int t = 0; t < 30; t++) {
                sim.tick();
            }
            assertEquals(30, atSnapshot.size());
            assertEquals(beforeFirstTick, atSnapshot.get(0), "the snapshot is of the state the tick began with");
            for (int t = 0; t < 30; t++) {
                assertEquals(atSnapshot.get(t), atRemoveStart.get(t), "tick " + (t + 1) + ": sense or resolve wrote something");
                assertNotEquals(atSnapshot.get(t), atApplyEnd.get(t), "tick " + (t + 1) + ": apply wrote nothing");
                assertEquals(atApplyStart.get(t).keySet(), atApplyEnd.get(t).keySet(), "tick " + (t + 1) + ": apply conserves");
            }
        }
    }

    /** Sense and apply both finish for every bubble before topology runs: a split sees every entity at its new position. */
    @Test
    void topologyRunsAfterEveryEntityHasMoved() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var atApplyEnd = new ArrayList<Map<String, String>>();
            var atTopologyStart = new ArrayList<Map<String, String>>();
            sim.setPhaseListener(new PhaseListener() {
                @Override
                public void finished(Phase phase) {
                    if (phase == Phase.APPLY) {
                        atApplyEnd.add(state(sim));
                    }
                }

                @Override
                public void started(Phase phase) {
                    if (phase == Phase.TOPOLOGY) {
                        atTopologyStart.add(state(sim));
                    }
                }
            });
            for (int t = 0; t < 12; t++) {
                sim.tick();
            }
            assertTrue(sim.splitsSucceeded() > 0, "the run reached the first split at tick 10");
            assertEquals(atApplyEnd, atTopologyStart);
        }
    }

    @Test
    void theSnapshotIndexHasRMaxAsItsCellSideAndAPositiveMinimumWhenRMaxIsZero() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            // In a world of 512 the pack hunters sense half a child leaf's clearance, 73.9: that is R_max.
            assertEquals(73.90083f, sim.maxSensingRadius());
            assertEquals(45f, sim.snapshotCellSide(), "a cube of the index is no wider than 45 however far R_max reaches");
        }
        assertTrue(BubbleSnapshot.MIN_CELL_SIDE > 0f);
        assertEquals(BubbleSnapshot.MIN_CELL_SIDE, BubbleSnapshot.of(List.of(), 0f).cellSide(),
                     "R_max 0 gives the minimum cell side");
    }

    /** Delegates to the real behaviour and notes every position at which {@code target} was sensed by anyone. */
    private static final class Recorder implements EntityBehavior {
        private final EntityBehavior real;
        private final String target;
        final List<Point3f> seen = new ArrayList<>();

        Recorder(EntityBehavior real, String target) {
            this.real = real;
            this.target = target;
        }

        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
            for (var n : perception.withinRadius(perception.sensingRadius())) {
                if (n.id().equals(target)) {
                    seen.add(new Point3f(n.position()));
                }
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

    /**
     * Sense reads the snapshot, not the live store. At the start of SENSE one entity is moved in the live store; its
     * neighbours must still sense it where it was when the tick began, and apply must still give it the move its own
     * decision (from the frozen state) calls for, not one measured from the moved position. A tick whose perceptions
     * are built over the live bubble sees the moved entity and fails the first assertion.
     */
    @Test
    void senseReadsTheSnapshotNotTheLiveStore() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            for (int t = 0; t < 5; t++) {
                sim.tick();
            }
            // The entity with the smallest id in the most crowded leaf: it has neighbours.
            var crowded = sim.grid().getAllBubbles().stream()
                             .max(Comparator.comparingInt((EnhancedBubble b) -> b.getEntities().size()))
                             .orElseThrow();
            var target = crowded.getAllEntityRecords().stream()
                                .min(Comparator.comparing(EnhancedBubble.EntityRecord::id))
                                .orElseThrow();
            var frozen = new Point3f(target.position());
            var prey = new Recorder(sim.behaviorFor(EntityType.PREY), target.id());
            var predator = new Recorder(sim.behaviorFor(EntityType.PREDATOR), target.id());
            sim.bindBehavior(EntityType.PREY, prey);
            sim.bindBehavior(EntityType.PREDATOR, predator);
            sim.setPhaseListener(new PhaseListener() {
                @Override
                public void started(Phase phase) {
                    if (phase == Phase.SENSE) {
                        // Another part of the system moves the entity while the tick is deciding.
                        crowded.updateEntityPosition(target.id(), new Point3f(frozen.x + 3f, frozen.y + 3f, frozen.z + 3f),
                                                     target.velocity());
                    }
                }
            });
            sim.tick();

            var seen = new ArrayList<>(prey.seen);
            seen.addAll(predator.seen);
            assertTrue(seen.size() > 0, "the target was sensed by someone, or the test shows nothing");
            for (var at : seen) {
                assertEquals(frozen, at, "sensed where it was when the tick began, not where the live store moved it");
            }

            // Apply wrote the entity's own decision, taken from the frozen position.
            EnhancedBubbleRecord now = null;
            for (var bubble : sim.grid().getAllBubbles()) {
                for (var r : bubble.getAllEntityRecords()) {
                    if (r.id().equals(target.id())) {
                        now = new EnhancedBubbleRecord(r.position(), r.velocity());
                    }
                }
            }
            assertNotNull(now, "the entity is still in a leaf");
            float dt = PredatorPreyGridSimulation.TICK_MS / 1000.0f;
            assertEquals(new Point3f(frozen.x + now.velocity.x * dt, frozen.y + now.velocity.y * dt, frozen.z + now.velocity.z * dt),
                         now.position, "new position = frozen position + the entity's own new velocity x dt");
        }
    }

    private record EnhancedBubbleRecord(Point3f position, Vector3f velocity) {}
}
