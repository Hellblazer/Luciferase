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
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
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
 * The predator/prey demo's simulation, run headless for a bounded number of ticks: groups fill cells
 * (splits), spread (collapses), and entities are conserved and owned by the leaf that contains them
 * throughout. A split that fails or a collapse that never happens fails this test.
 * <p>
 * The split-then-collapse sequence runs on {@link #SMALL}, which is the demo's code path with the entity
 * counts, thresholds and tick-based hold-offs scaled down. Per-tick cost grows with the square of the
 * entities in a bubble, so the demo's own configuration (2,000 entities, a 15 s hold-off before the first
 * collapse, whose first collapse falls at tick 600 and which takes minutes to reach a steady cost) is not run to its first
 * collapse here; {@link #SMALL} needs well under a second.
 * <p>
 * What is not tested: {@link #defaultConfigSplitsAndConservesEntities} runs the demo's configuration for 100 ticks and
 * asserts the first check's splits, conservation, and no failed split or collapse. The default configuration's first
 * collapse and its hold-offs are not run by any test, and on that configuration neither are the
 * ownership check, the event counts and {@code mergeEventsSeen}. Tracked in Luciferase-s786g.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridSimulationTest {

    /**
     * Two groups of 80 prey (spread 0.05 of the world edge), 20 scattered prey, 6 predators (186 entities). A leaf over 40
     * splits; 8 sibling leaves under 16 in total collapse; topology is checked every 10 ticks; a new leaf set cannot collapse
     * for 20 ticks. The world is 512. Nothing steers a prey but its behaviour, so the groups fill a cell and then
     * spread as they flock and flee, and a cell empties on its own. The first
     * split is at tick 10 and the first collapse at tick 180; both are asserted. Both were read from a run of this
     * configuration, once with ghosts on (10 and 80) and once with them switched off (10 and 230), as step 3b did; the ghosts
     * move the collapse and not the split, as before. Step 1c of RDR-024 (Luciferase-rfxk9.3) changed the trajectory on purpose: neighbours are summed in id order and
     * each entity draws from a stream of its own. Step 1d (Luciferase-rfxk9.4) changed it again: every entity senses the state
     * frozen when the tick began (a snapshot), then every move is applied, then topology runs. Step 3b (Luciferase-rfxk9.7)
     * changed it a third time: an entity senses the ghosts of the neighbouring leaves. {@link PredatorPreyGridVisitOrderTest}
     * shows that neither the order the tick visits leaves in nor the order within a leaf matters. Luciferase-rfxk9's
     * movement-quality change (bounded steering, committed hunts) moved the collapse again, from 110. Shared with
     * {@link PredatorPreyGridWebTest}.
     */
    static final PredatorPreyGridSimulation.Config SMALL =
        new PredatorPreyGridSimulation.Config(7L, 512f, 2, 80, 0.05f, 20, 6, 40, 16, 10, 20, 1);

    /**
     * The configuration the browser demo runs: 2,000 entities in a world of 1024, first topology check at tick 20. Run for 100
     * ticks (five topology checks) with ghosts on: entities are conserved and owned at every check, no split fails, and the
     * first check splits {@value #DEFAULT_FIRST_SPLITS} cells. That count was read from a run and is exact, the run being
     * deterministic; a spawn that did not follow the configuration (group count, spread, thresholds, world) moves it.
     */
    @Test
    void defaultConfigSplitsAndConservesEntities() {
        var defaults = PredatorPreyGridSimulation.Config.defaults();
        try (var sim = new PredatorPreyGridSimulation(defaults)) {
            int baseCells = sim.grid().getBubbleCount();
            int entities  = sim.probe().accountantTotal();
            assertEquals(6, baseCells, "a world of 1024 is one cube: its six Kuhn tetrahedra");
            assertEquals(11, sim.grid().getBaseLevel(), "a world of 1024 is partitioned at level 11 (cube edge 1024)");
            assertEquals(2000, entities);
            assertTrue(sim.probe().consistent());

            int splitsAtFirstCheck = -1;
            for (int i = 1; i <= 100; i++) {
                sim.tick();
                if (i % defaults.topologyCheckInterval() == 0) {
                    var p = sim.probe();
                    assertTrue(p.consistent(), "conservation broke at tick " + p.tick() + ": " + p);
                    assertEquals(entities, p.accountantTotal());
                    assertDisplayStatesFollowTheGrid(sim, defaults.splitThreshold());
                    assertEquals(0, sim.splitsFailed(), "no split may fail, tick " + i);
                    assertEquals(0, sim.collapsesFailed(), "no collapse may fail, tick " + i);
                    if (i == defaults.topologyCheckInterval()) {
                        splitsAtFirstCheck = sim.splitsSucceeded();
                    }
                }
            }
            assertEquals(DEFAULT_FIRST_SPLITS, splitsAtFirstCheck, "cells split at the first check");
            assertEquals(baseCells + 7 * (sim.splitsSucceeded() - sim.collapsesSucceeded()), sim.grid().getBubbleCount());
        }
    }

    static final int DEFAULT_FIRST_SPLITS = 4;

    /** Splits, then collapses once the groups have spread, with entities conserved and owned by the right leaf throughout. */
    @Test
    void smallConfigSplitsThenCollapsesWhileConservingEntities() {
        try (var sim = new PredatorPreyGridSimulation(SMALL)) {
            var events = new ArrayList<Object>();
            sim.addTopologyListener(events::add);

            int baseCells = sim.grid().getBubbleCount();
            int entities  = sim.probe().accountantTotal();
            assertEquals(6, baseCells, "a world of 512 is one cube: its six Kuhn tetrahedra");
            assertEquals(12, sim.grid().getBaseLevel(), "a world of 512 is partitioned at level 12 (cube edge 512)");
            assertEquals(186, entities);
            assertTrue(sim.probe().consistent());

            long splitTick = -1;
            long collapseTick = -1;
            for (int i = 0; i < 400 && (collapseTick < 0 || sim.currentTick() < collapseTick + SMALL.topologyCheckInterval() * 2); i++) {
                sim.tick();
                if (sim.currentTick() % SMALL.topologyCheckInterval() == 0) {
                    var p = sim.probe();
                    assertTrue(p.consistent(), "conservation broke at tick " + p.tick() + ": " + p);
                    assertEquals(entities, p.accountantTotal(), "entity total changed at tick " + p.tick());
                    assertDisplayStatesFollowTheGrid(sim, SMALL.splitThreshold());
                }
                if (splitTick < 0 && sim.splitsSucceeded() > 0) {
                    splitTick = sim.currentTick();
                    // The split replaced level-12 leaves with their level-13 children.
                    for (var e : events) {
                        if (e instanceof SplitEvent s && s.success()) {
                            assertNull(sim.grid().getBubbleById(s.sourceBubbleId()), "a split leaf stays registered");
                            assertEquals(8, s.childBubbleIds().size());
                            for (var child : s.childBubbleIds()) {
                                assertEquals(13, Tet.tetrahedron(sim.grid().getKeyForBubble(child)).l(), "level of a child of a level-12 leaf");
                            }
                        }
                    }
                }
                if (collapseTick < 0 && sim.collapsesSucceeded() > 0) {
                    collapseTick = sim.currentTick();
                    // The collapse put a level-12 leaf back and removed its 8 children.
                    for (var e : events) {
                        if (e instanceof CollapseEvent c && c.success()) {
                            assertEquals(12, Tet.tetrahedron(sim.grid().getKeyForBubble(c.parentBubbleId())).l(), "level of a collapsed parent");
                            assertEquals(8, c.childBubbleIds().size());
                            for (var child : c.childBubbleIds()) {
                                assertNull(sim.grid().getBubbleById(child), "a collapsed child stays registered");
                            }
                        }
                    }
                }
                if (sim.currentTick() % SMALL.topologyCheckInterval() == 0) {
                    assertLeavesFormAnAntichainOfWholeSiblingSets(sim);
                }
            }

            assertTrue(collapseTick > 0, "the small configuration must collapse within 400 ticks (20 s)");
            // Seed 7 in a world of 512. The run is deterministic, so these are exact; a world-size reader that
            // did not follow the setting (spawn span, group placement, wall reflection, the behaviours'
            // bounds) moves the collapse tick.
            assertEquals(10, splitTick, "first split tick");
            assertEquals(180, collapseTick, "first collapse tick");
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

    /**
     * Every leaf is at level 12 or 13; no leaf's parent is also a leaf; and the level-13 leaves come in whole
     * sets of 8 under one level-12 parent.
     */
    private static void assertLeavesFormAnAntichainOfWholeSiblingSets(PredatorPreyGridSimulation sim) {
        var keys = sim.grid().getBubblesWithKeys().keySet();
        var childrenPerParent = new java.util.HashMap<Object, Integer>();
        for (var key : keys) {
            var tet = Tet.tetrahedron(key);
            assertTrue(tet.l() == 12 || tet.l() == 13, "leaf level " + tet.l() + " at tick " + sim.currentTick());
            if (tet.l() == 13) {
                var parent = tet.parent().tmIndex();
                assertFalse(keys.contains(parent), "a leaf and its parent are both registered at tick " + sim.currentTick());
                childrenPerParent.merge(parent, 1, Integer::sum);
            }
        }
        for (var count : childrenPerParent.values()) {
            assertEquals(8, count, "children registered under one parent at tick " + sim.currentTick());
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
        for (float refused : new float[] { 100f, 300f, 0f, -512f, 384f, 2097152f, 4194304f, Float.NaN }) {
            var e = assertThrows(IllegalArgumentException.class, () -> withWorldSize(refused),
                                 "a world of " + refused + " must be refused");
            assertTrue(e.getMessage().contains(Float.toString(refused)), "the message must name the value: " + e.getMessage());
        }
        for (float accepted : new float[] { 256f, 512f, 1024f }) {
            assertEquals(accepted, withWorldSize(accepted).worldSize());
        }
        assertEquals(1024f, PredatorPreyGridSimulation.Config.defaults().worldSize(), "the demo's default world");

        // A world of 1 is a level's cube edge (level 21), but its cells could never be split.
        var tooSmall = assertThrows(IllegalArgumentException.class, () -> withWorldSize(1f));
        assertTrue(tooSmall.getMessage().contains("1.0") && tooSmall.getMessage().contains("at least 2"),
                   tooSmall.getMessage());
        assertEquals(2f, withWorldSize(2f).worldSize(), "2 leaves room for the one refinement level SMALL allows");
    }

    /** Spawn and the wall reflection all follow the setting: no entity is ever outside [0, worldSize]. */
    @Test
    void entitiesStayInsideTheConfiguredWorld() {
        for (float worldSize : new float[] { 256f, 512f, 1024f }) {
            try (var sim = new PredatorPreyGridSimulation(withWorldSize(worldSize))) {
                assertEquals(worldSize, sim.world().max());
                assertEquals(0f, sim.world().min());
                // Taken after the first tick, so after one pass of the wall reflection: a reflection that
                // still clamped to a world of 100 would have pulled every entity back by then.
                float furthest = 0f;
                for (int tick = 0; tick <= 200; tick++) {
                    if (tick > 0) {
                        sim.tick();
                    }
                    for (var bubble : sim.grid().getAllBubbles()) {
                        for (var record : bubble.getAllEntityRecords()) {
                            var p = record.position();
                            assertInsideWorld(p, worldSize);
                            if (tick > 0) {
                                furthest = Math.max(furthest, Math.max(p.x, Math.max(p.y, p.z)));
                            }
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

    /**
     * At every accepted world size the wall keeps an entity where a leaf owns it, never on an upper face. It runs
     * over a bare one-cube grid, not a simulation: the bound is a function of the world size alone, so no world
     * is excluded by the sensing-radius clearance check.
     */
    @Test
    void theWallKeepsEntitiesWhereALeafOwnsThem() {
        int sizes = 0;
        for (float worldSize = 2f; worldSize <= 1048576f; worldSize *= 2) {
            sizes++;
            float hi = PredatorPreyGridSimulation.innerMax(worldSize);
            assertTrue(hi < worldSize, "the bound " + hi + " must be below the edge of a world of " + worldSize);
            var grid = new TetreeBubbleGrid((byte) 21);
            try {
                grid.createOneCubeBubbles(worldSize, 10L);
                assertNotNull(grid.resolveLeafKey(grid.getSpatialIndex(), new javax.vecmath.Point3f(hi, hi, hi)),
                              "no leaf owns the innermost corner (" + hi + ") of a world of " + worldSize);
                assertNotNull(grid.resolveLeafKey(grid.getSpatialIndex(), new javax.vecmath.Point3f(hi, 0.01f, hi / 2)));
                assertNull(grid.resolveLeafKey(grid.getSpatialIndex(), new javax.vecmath.Point3f(worldSize, 0.01f, hi / 2)),
                           "the upper face is outside the six leaves; the bound is what keeps entities off it");
            } finally {
                for (var bubble : grid.getAllBubbles()) {
                    bubble.close();
                }
            }
        }
        assertEquals(20, sizes, "world sizes 2 to 2^20");
    }

    /**
     * Luciferase-y1llg: the bound is what {@code reflect} applies, not only what {@code innerMax} returns. An entity
     * pushed through the upper wall of a world of 2^19, where {@code worldSize - POSITION_EPSILON} rounds back to the edge,
     * is put where a leaf owns it, with its velocity turned back. Writing {@code worldSize - POSITION_EPSILON} into
     * {@code reflect} leaves the point on the face no leaf owns, and this fails.
     */
    @Test
    void reflectPutsAnEntityThroughTheWallWhereALeafOwnsIt() {
        for (float worldSize : new float[] {512f, 524288f, 1048576f}) {
            var grid = new TetreeBubbleGrid((byte) 21);
            try {
                grid.createOneCubeBubbles(worldSize, 10L);
                var p = new javax.vecmath.Point3f(worldSize + 5f, worldSize, -3f);
                var v = new javax.vecmath.Vector3f(4f, 2f, -1f);

                PredatorPreyGridSimulation.reflect(p, v, 0f, worldSize);

                assertTrue(p.x < worldSize && p.y < worldSize, "below the upper face in a world of " + worldSize + ": " + p);
                assertEquals(PredatorPreyGridSimulation.innerMax(worldSize), p.x);
                assertEquals(PredatorPreyGridSimulation.innerMax(worldSize), p.y);
                assertEquals(0.01f, p.z, "the lower wall is epsilon above the floor");
                assertTrue(v.x < 0 && v.y < 0 && v.z > 0, "every component points back into the world: " + v);
                assertNotNull(grid.resolveLeafKey(grid.getSpatialIndex(), p), "a leaf owns the reflected point " + p);
            } finally {
                for (var bubble : grid.getAllBubbles()) {
                    bubble.close();
                }
            }
        }
    }

    private static PredatorPreyGridSimulation.Config withWorldSize(float worldSize) {
        return new PredatorPreyGridSimulation.Config(SMALL.seed(), worldSize, SMALL.groupCount(), SMALL.preyPerGroup(),
                                                     SMALL.groupSpread(), SMALL.scatteredPrey(), SMALL.predators(),
                                                     SMALL.splitThreshold(), SMALL.collapseThreshold(),
                                                     SMALL.topologyCheckInterval(), SMALL.minAgeTicks(),
                                                     SMALL.maxRefinementLevels());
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
