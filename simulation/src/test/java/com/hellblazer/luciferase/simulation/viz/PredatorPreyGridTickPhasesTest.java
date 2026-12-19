/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Phase;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.PhaseListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 1d (Luciferase-rfxk9.4): a tick is snapshot, sense, apply, topology, each finished for every bubble
 * before the next begins; sense writes nothing, and apply is where positions, velocities and owners change.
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
    void aTickRunsSnapshotSenseApplyTopologyInThatOrderEveryTick() {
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
            assertEquals(List.of(Phase.SNAPSHOT, Phase.SENSE, Phase.APPLY, Phase.TOPOLOGY), List.of(Phase.values()));
            var expected = new ArrayList<String>();
            for (int t = 0; t < 3; t++) {
                expected.addAll(oneTick);
            }
            assertEquals(expected, events, "each phase starts and ends before the next starts, every tick");
        }
    }

    @Test
    void nothingIsWrittenBeforeApplyAndApplyWritesEveryTick() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var atSnapshot = new ArrayList<Map<String, String>>();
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
                assertEquals(atSnapshot.get(t), atApplyStart.get(t), "tick " + (t + 1) + ": sense wrote something");
                assertNotEquals(atSnapshot.get(t), atApplyEnd.get(t), "tick " + (t + 1) + ": apply wrote nothing");
                assertEquals(atSnapshot.get(t).keySet(), atApplyEnd.get(t).keySet(), "tick " + (t + 1) + ": entities conserved");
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
            // Prey declare 42 (1.2 x their area of interest of 35) and pack hunters 45: R_max is 45.
            assertEquals(45f, sim.maxSensingRadius());
            assertEquals(45f, sim.snapshotCellSide(), "the cell side is R_max, the value step 4's clearance check uses");
        }
        assertTrue(BubbleSnapshot.MIN_CELL_SIDE > 0f);
        assertEquals(BubbleSnapshot.MIN_CELL_SIDE, BubbleSnapshot.of(List.of(), 0f).cellSide(),
                     "R_max 0 gives the minimum cell side");
    }
}
