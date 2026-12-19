/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.simulation.topology.events.CollapseEvent;
import com.hellblazer.luciferase.simulation.topology.events.SplitEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The predator/prey demo's simulation, run headless for a bounded number of ticks: herds fill cells
 * (splits), move on (collapses), and entities are conserved and owned by the leaf that contains them
 * throughout. A split that fails or a collapse that never happens fails this test.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridSimulationTest {

    /** Fast variant: herds hop every 100 ticks (5 s) and new leaf sets may collapse after 60 ticks. */
    private static final PredatorPreyGridSimulation.Config FAST =
        new PredatorPreyGridSimulation.Config(7L, 3, 260, 300, 40, 150, 60, 20, 60, 1, 100);

    /** The configuration the browser demo runs, ticked until just past its first collapse (about 21 s of demo time). */
    @Test
    void defaultConfigSplitsThenCollapsesWhileConservingEntities() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulation.Config.defaults())) {
            var events = new ArrayList<Object>();
            sim.addTopologyListener(events::add);

            int baseCells = sim.grid().getBubbleCount();
            int entities  = sim.probe().accountantTotal();
            assertEquals(48, baseCells, "createBubbles(1, [0,100]) gives the 48-cell level-15 partition");
            assertEquals(1120, entities);
            assertTrue(sim.probe().consistent());

            long collapseTick = -1;
            for (int i = 0; i < 800 && (collapseTick < 0 || sim.currentTick() < collapseTick + 40); i++) {
                sim.tick();
                if (sim.currentTick() % 20 == 0) {
                    var p = sim.probe();
                    assertTrue(p.consistent(), "conservation broke at tick " + p.tick() + ": " + p);
                    assertEquals(entities, p.accountantTotal(), "entity total changed at tick " + p.tick());
                    assertDisplayStatesFollowTheGrid(sim);
                }
                if (collapseTick < 0 && sim.collapsesSucceeded() > 0) {
                    collapseTick = sim.currentTick();
                }
            }

            assertTrue(collapseTick > 0, "the default configuration must collapse within 800 ticks (40 s)");
            assertTrue(sim.splitsSucceeded() >= 3, "expected at least 3 splits, got " + sim.splitsSucceeded());
            assertEquals(0, sim.splitsFailed(), "no split may fail");
            assertEquals(0, sim.collapsesFailed(), "no collapse may fail");
            assertEquals(0, sim.mergeEventsSeen(), "the demo never sends a two-bubble MergeProposal");
            assertEquals(baseCells + 7 * (sim.splitsSucceeded() - sim.collapsesSucceeded()), sim.grid().getBubbleCount(),
                         "each split adds 7 bubbles and each collapse removes 7");

            long splitEvents = events.stream().filter(e -> e instanceof SplitEvent s && s.success()).count();
            long collapseEvents = events.stream().filter(e -> e instanceof CollapseEvent c && c.success()).count();
            assertEquals(sim.splitsSucceeded(), splitEvents);
            assertEquals(sim.collapsesSucceeded(), collapseEvents);

            // Cooldown entries of removed bubbles are pruned.
            for (var id : sim.cooldownBubbleIds()) {
                assertNotNull(sim.grid().getBubbleById(id), "cooldown entry for a removed bubble " + id);
            }

            // Ownership: each entity is in the leaf whose tetrahedron contains it.
            int checked = 0;
            for (var entry : sim.grid().getBubblesWithKeys().entrySet()) {
                var tet = Tet.tetrahedron(entry.getKey());
                for (var record : entry.getValue().getAllEntityRecords()) {
                    var p = record.position();
                    assertTrue(tet.contains12DOP(p.x, p.y, p.z),
                               "entity at " + p + " is not inside its leaf " + entry.getKey());
                    assertTrue(p.x >= 0 && p.x <= 100 && p.y >= 0 && p.y <= 100 && p.z >= 0 && p.z <= 100,
                               "entity left the world: " + p);
                    checked++;
                }
            }
            assertEquals(entities, checked);
        }
    }

    /** A base-partition cell can never collapse, so it is never reported as merge-eligible; a leaf at the cap is not "needs split". */
    private static void assertDisplayStatesFollowTheGrid(PredatorPreyGridSimulation sim) {
        var grid = sim.grid();
        int cap = grid.getBaseLevel() + 1;
        var counts = sim.accountant().getDistribution();
        for (var entry : grid.getBubblesWithKeys().entrySet()) {
            var id    = entry.getValue().id();
            var level = Tet.tetrahedron(entry.getKey()).l();
            var state = sim.displayState(id);
            if (level == grid.getBaseLevel()) {
                assertFalse(state.contains("MERGE"), "base cell shown as " + state);
            }
            if (level >= cap) {
                assertNotEquals("NEEDS_SPLIT", state, "a leaf at the refinement cap cannot split");
                assertNotEquals("APPROACHING_SPLIT", state);
            }
            if ("AT_CAP".equals(state)) {
                assertTrue(level >= cap && counts.getOrDefault(id, 0) > 150, "AT_CAP needs a capped leaf over the threshold");
            }
        }
    }

    @Test
    void sameSeedGivesSameEntitiesAndSameTopologyHistory() {
        try (var a = new PredatorPreyGridSimulation(FAST); var b = new PredatorPreyGridSimulation(FAST)) {
            assertEquals(positions(a), positions(b), "the same seed must spawn the same entities at the same positions");

            var historyA = new ArrayList<String>();
            var historyB = new ArrayList<String>();
            a.addTopologyListener(e -> historyA.add(a.currentTick() + ":" + e.eventType()));
            b.addTopologyListener(e -> historyB.add(b.currentTick() + ":" + e.eventType()));
            for (int i = 0; i < 100; i++) {
                a.tick();
                b.tick();
            }
            assertFalse(historyA.isEmpty(), "the run must split something");
            assertEquals(historyA, historyB, "same seed, same split and collapse ticks");
            assertEquals(positions(a), positions(b), "same seed, same positions after 100 ticks");
        }
    }

    /** id to "x,y,z" for every entity in every bubble. */
    private static Map<String, String> positions(PredatorPreyGridSimulation sim) {
        var all = new TreeMap<String, String>();
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var record : bubble.getAllEntityRecords()) {
                var p = record.position();
                all.put(record.id(), p.x + "," + p.y + "," + p.z);
            }
        }
        return all;
    }
}
