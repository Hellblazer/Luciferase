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
 * <p>
 * The split-then-collapse sequence runs on {@link #SMALL}, which is the demo's code path with the entity
 * counts, thresholds and tick-based hold-offs scaled down. Per-tick cost grows with the square of the
 * entities in a bubble, so the demo's own configuration (1120 entities, a 15 s hold-off before the first
 * collapse) needs about 12 s on a laptop and over 45 s on a CI runner; {@link #SMALL} needs well under a second.
 * <p>
 * What is no longer tested: {@link #defaultConfigSplitsAndConservesEntities} runs the demo's configuration for
 * one topology interval plus 5 ticks and asserts one split and conservation. The default configuration's first
 * collapse (tick 440) and its hold-offs are not run by any test, and on that configuration neither are the
 * ownership check, the event counts, {@code collapsesFailed} and {@code mergeEventsSeen}. Tracked in
 * Luciferase-s786g.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridSimulationTest {

    /**
     * Two herds of 80 prey, 20 scattered prey, 6 predators (186 entities). A leaf over 40 splits; 8 sibling
     * leaves under 16 in total collapse; topology is checked every 10 ticks; a new leaf set cannot collapse
     * for 20 ticks; herds hop every 40 ticks. The world is 512, the demo's default. The first split is at tick 10
     * and the first collapse at tick 200 (it was tick 60 in the world of 100: the waypoints are 5.12 times as
     * far apart and prey are no faster).
     */
    /** Shared with {@link PredatorPreyGridWebTest}. */
    static final PredatorPreyGridSimulation.Config SMALL =
        new PredatorPreyGridSimulation.Config(7L, 512f, 2, 80, 20, 6, 40, 16, 10, 20, 1, 40);

    /** The configuration the browser demo runs: 1120 entities, first topology check at tick 20, which splits three cells. */
    @Test
    void defaultConfigSplitsAndConservesEntities() {
        var defaults = PredatorPreyGridSimulation.Config.defaults();
        try (var sim = new PredatorPreyGridSimulation(defaults)) {
            int baseCells = sim.grid().getBubbleCount();
            int entities  = sim.probe().accountantTotal();
            assertEquals(48, baseCells, "createBubbles(1, [0,512]) gives 48 cells: the six tetrahedra of each of 8 cubes of edge 512");
            assertEquals(12, sim.grid().getBaseLevel(), "a world of 512 is partitioned at level 12 (cube edge 512)");
            assertEquals(1120, entities);
            assertTrue(sim.probe().consistent());

            for (int i = 0; i < defaults.topologyCheckInterval() + 5; i++) {
                sim.tick();
            }

            var p = sim.probe();
            assertTrue(p.consistent(), "conservation broke at tick " + p.tick() + ": " + p);
            assertEquals(entities, p.accountantTotal());
            assertDisplayStatesFollowTheGrid(sim, defaults.splitThreshold());
            assertTrue(sim.splitsSucceeded() >= 1, "the demo's herds fill a cell past " + defaults.splitThreshold() + " entities by the first check");
            assertEquals(0, sim.splitsFailed());
            assertEquals(baseCells + 7 * sim.splitsSucceeded(), sim.grid().getBubbleCount());
        }
    }

    /** Splits, then collapses once the herds move on, with entities conserved and owned by the right leaf throughout. */
    @Test
    void smallConfigSplitsThenCollapsesWhileConservingEntities() {
        try (var sim = new PredatorPreyGridSimulation(SMALL)) {
            var events = new ArrayList<Object>();
            sim.addTopologyListener(events::add);

            int baseCells = sim.grid().getBubbleCount();
            int entities  = sim.probe().accountantTotal();
            assertEquals(48, baseCells, "createBubbles(1, [0,512]) gives 48 cells: the six tetrahedra of each of 8 cubes of edge 512");
            assertEquals(12, sim.grid().getBaseLevel(), "a world of 512 is partitioned at level 12 (cube edge 512)");
            assertEquals(186, entities);
            assertTrue(sim.probe().consistent());

            long collapseTick = -1;
            for (int i = 0; i < 400 && (collapseTick < 0 || sim.currentTick() < collapseTick + SMALL.topologyCheckInterval() * 2); i++) {
                sim.tick();
                if (sim.currentTick() % SMALL.topologyCheckInterval() == 0) {
                    var p = sim.probe();
                    assertTrue(p.consistent(), "conservation broke at tick " + p.tick() + ": " + p);
                    assertEquals(entities, p.accountantTotal(), "entity total changed at tick " + p.tick());
                    assertDisplayStatesFollowTheGrid(sim, SMALL.splitThreshold());
                }
                if (collapseTick < 0 && sim.collapsesSucceeded() > 0) {
                    collapseTick = sim.currentTick();
                }
            }

            assertTrue(collapseTick > 0, "the small configuration must collapse within 400 ticks (20 s)");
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
                    assertInsideWorld(p, SMALL.worldSize());
                    checked++;
                }
            }
            assertEquals(entities, checked);
        }
    }

    /** A base-partition cell can never collapse, so it is never reported as merge-eligible; a leaf at the cap is not "needs split". */
    private static void assertDisplayStatesFollowTheGrid(PredatorPreyGridSimulation sim, int splitThreshold) {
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
                assertTrue(level >= cap && counts.getOrDefault(id, 0) > splitThreshold, "AT_CAP needs a capped leaf over the threshold");
            }
        }
    }

    /** The world size must be the cube edge of a Tetree level; anything else is refused, and the message names it. */
    @Test
    void worldSizeMustBeALevelsCubeEdge() {
        for (float refused : new float[] { 100f, 300f, 0f, -512f, 384f, 4194304f, Float.NaN }) {
            var e = assertThrows(IllegalArgumentException.class, () -> withWorldSize(refused),
                                 "a world of " + refused + " must be refused");
            assertTrue(e.getMessage().contains(Float.toString(refused)), "the message must name the value: " + e.getMessage());
        }
        for (float accepted : new float[] { 256f, 512f, 1024f }) {
            assertEquals(accepted, withWorldSize(accepted).worldSize());
        }
        assertEquals(512f, PredatorPreyGridSimulation.Config.defaults().worldSize(), "the demo's default world");
    }

    /** Spawn, the herd pull and the wall reflection all follow the setting: no entity is ever outside [0, worldSize]. */
    @Test
    void entitiesStayInsideTheConfiguredWorld() {
        for (float worldSize : new float[] { 256f, 512f, 1024f }) {
            try (var sim = new PredatorPreyGridSimulation(withWorldSize(worldSize))) {
                assertEquals(worldSize, sim.world().max());
                assertEquals(0f, sim.world().min());
                float furthest = 0f;
                for (int tick = 0; tick <= 200; tick++) {
                    if (tick > 0) {
                        sim.tick();
                    }
                    for (var bubble : sim.grid().getAllBubbles()) {
                        for (var record : bubble.getAllEntityRecords()) {
                            var p = record.position();
                            assertInsideWorld(p, worldSize);
                            furthest = Math.max(furthest, Math.max(p.x, Math.max(p.y, p.z)));
                        }
                    }
                }
                assertTrue(sim.probe().consistent());
                // Scattered entities spawn over the whole world, so some lie in its far half: a run that
                // still used a world of 100 would fail here at every size tested.
                assertTrue(furthest > worldSize / 2, "no entity beyond " + worldSize / 2 + " in a world of " + worldSize);
            }
        }
    }

    private static PredatorPreyGridSimulation.Config withWorldSize(float worldSize) {
        return new PredatorPreyGridSimulation.Config(SMALL.seed(), worldSize, SMALL.herdCount(), SMALL.preyPerHerd(),
                                                     SMALL.scatteredPrey(), SMALL.predators(), SMALL.splitThreshold(),
                                                     SMALL.collapseThreshold(), SMALL.topologyCheckInterval(),
                                                     SMALL.minAgeTicks(), SMALL.maxRefinementLevels(),
                                                     SMALL.herdHopTicks());
    }

    private static void assertInsideWorld(javax.vecmath.Point3f p, float worldSize) {
        assertTrue(p.x >= 0 && p.x <= worldSize && p.y >= 0 && p.y <= worldSize && p.z >= 0 && p.z <= worldSize,
                   "entity left the world [0," + worldSize + "]: " + p);
    }

    @Test
    void sameSeedGivesSameEntitiesAndSameTopologyHistory() {
        try (var a = new PredatorPreyGridSimulation(SMALL); var b = new PredatorPreyGridSimulation(SMALL)) {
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
