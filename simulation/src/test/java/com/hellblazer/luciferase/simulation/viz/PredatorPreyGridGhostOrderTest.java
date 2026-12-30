/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Phase;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.PhaseListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 3b (Luciferase-rfxk9.7): the result of a tick does not depend on the order messages are delivered in, and the
 * ghosts are what makes the trajectory differ from the one without them.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridGhostOrderTest {

    private record Observed(Map<Long, Map<String, List<String>>> perceptions, Map<Long, Map<TetreeKey<?>, Set<String>>> ghosts) {}

    /** 90 prey placed with a seeded stream around the cube's diagonal, where all six leaves meet, sensing and holding still. */
    private static Observed scripted(Consumer<PredatorPreyGridSimulation> setup) {
        try (var sim = GhostWorld.exchanging(GhostWorld.EMPTY)) {
            setup.accept(sim);
            var sensing = new GhostWorld.Sensing(GhostWorld.PREY_RADIUS);
            sim.bindBehavior(EntityType.PREY, sensing);
            var random = new Random(9);
            for (int i = 0; i < 90; i++) {
                var p = new Point3f(180f + random.nextFloat() * 150f, 180f + random.nextFloat() * 150f, 180f + random.nextFloat() * 150f);
                GhostWorld.place(sim, p, EntityType.PREY, GhostWorld.PREY_RADIUS, new Vector3f());
            }
            var ghosts = new TreeMap<Long, Map<TetreeKey<?>, Set<String>>>();
            sim.setPhaseListener(new PhaseListener() {
                @Override
                public void finished(Phase phase) {
                    if (phase == Phase.SEND) {
                        var byLeaf = new HashMap<TetreeKey<?>, Set<String>>();
                        for (var entry : sim.grid().getBubblesWithKeys().entrySet()) {
                            byLeaf.put(entry.getKey(), new HashSet<>(entry.getValue().ghostStore().ids()));
                        }
                        ghosts.put(sim.currentTick(), byLeaf);
                    }
                }
            });
            for (int t = 0; t < 4; t++) {
                sim.tick();
            }
            return new Observed(sensing.seen, ghosts);
        }
    }

    @Test
    void whatEveryEntitySensesAndEveryBubbleHoldsDoesNotDependOnTheOrderMessagesArriveIn() {
        var plain = scripted(sim -> { });
        long crossLeaf = plain.ghosts().get(1L).values().stream().filter(ids -> !ids.isEmpty()).count();
        assertTrue(crossLeaf >= 4, "ghosts were exchanged in most leaves, or the test shows nothing: " + crossLeaf);
        for (long seed : new long[] { 1L, 2L, 3L, 4L }) {
            var shuffled = scripted(sim -> sim.setDeliveryShuffle(seed));
            assertEquals(plain.perceptions(), shuffled.perceptions(), "perceptions, delivery shuffle seed " + seed);
            assertEquals(plain.ghosts(), shuffled.ghosts(), "ghosts held, delivery shuffle seed " + seed);
        }
    }

    private record Run(List<String> digests, int splits, int collapses, long ghostsHeldTotal) {}

    private static Run trajectory(int ticks, Consumer<PredatorPreyGridSimulation> setup) {
        try (var sim = GhostWorld.exchanging(PredatorPreyGridSimulationTest.SMALL)) {
            setup.accept(sim);
            var digests = new ArrayList<String>();
            long held = 0;
            for (int t = 1; t <= ticks; t++) {
                sim.tick();
                for (var bubble : sim.grid().getAllBubbles()) {
                    held += sim.ghostsHeld(bubble.id());
                }
                var all = new TreeMap<String, String>();
                for (var entry : sim.grid().getBubblesWithKeys().entrySet()) {
                    for (var r : entry.getValue().getAllEntityRecords()) {
                        var p = r.position();
                        var v = r.velocity();
                        all.put(r.id(), Float.floatToRawIntBits(p.x) + " " + Float.floatToRawIntBits(p.y) + " " + Float.floatToRawIntBits(p.z)
                                        + " " + Float.floatToRawIntBits(v.x) + " " + Float.floatToRawIntBits(v.y) + " "
                                        + Float.floatToRawIntBits(v.z) + " in " + entry.getKey());
                    }
                }
                digests.add(all.toString());
            }
            return new Run(digests, sim.splitsSucceeded(), sim.collapsesSucceeded(), held);
        }
    }

    /** Through the first split and the first collapse, so leaves are made and removed under the shuffle. */
    @Test
    void theTrajectoryDoesNotChangeWhenMessagesAreDeliveredInAnotherOrder() {
        var plain = trajectory(260, sim -> { });
        assertTrue(plain.splits() > 0 && plain.collapses() > 0, "the run splits and collapses");
        assertTrue(plain.ghostsHeldTotal() > 0, "the run exchanged ghosts");
        for (long seed : new long[] { 5L, 6L, 7L }) {
            var shuffled = trajectory(260, sim -> sim.setDeliveryShuffle(seed));
            assertEquals(plain.digests(), shuffled.digests(), "delivery shuffle seed " + seed);
            assertEquals(plain.splits(), shuffled.splits());
            assertEquals(plain.collapses(), shuffled.collapses());
            assertEquals(plain.ghostsHeldTotal(), shuffled.ghostsHeldTotal());
        }
    }

    @Test
    void ghostsChangeTheTrajectoryAndASwitchedOffRunRepeats() {
        var on = trajectory(60, sim -> { });
        var off = trajectory(60, sim -> sim.setSensing(PredatorPreyGridSimulation.Sensing.OWN_BUBBLE));
        var offAgain = trajectory(60, sim -> sim.setSensing(PredatorPreyGridSimulation.Sensing.OWN_BUBBLE));
        assertEquals(0, off.ghostsHeldTotal());
        assertEquals(off.digests(), offAgain.digests(), "switched off, the run is repeatable");
        assertNotEquals(on.digests(), off.digests(), "with ghosts the entities near a face sense each other and move differently");
    }
}
