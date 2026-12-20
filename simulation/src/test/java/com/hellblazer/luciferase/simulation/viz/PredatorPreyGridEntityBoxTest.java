/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.ghost.EntityBox;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Phase;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.PhaseListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 2 (Luciferase-rfxk9.5): the demo's tick takes each bubble's entity box at the snapshot, and a tick
 * that cannot take its snapshots changes nothing.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridEntityBoxTest {

    /** The box of a bubble's records as they are now. */
    private static EntityBox boxOfLiveRecords(EnhancedBubble bubble) {
        var records = bubble.getAllEntityRecords();
        if (records.isEmpty()) {
            return EntityBox.EMPTY;
        }
        var min = new Point3f(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY);
        var max = new Point3f(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY);
        for (var r : records) {
            min.x = Math.min(min.x, r.position().x);
            min.y = Math.min(min.y, r.position().y);
            min.z = Math.min(min.z, r.position().z);
            max.x = Math.max(max.x, r.position().x);
            max.y = Math.max(max.y, r.position().y);
            max.z = Math.max(max.z, r.position().z);
        }
        return EntityBox.of(min, max);
    }

    /** Records, when the snapshot phase ends, the box of every bubble's records: nothing has moved yet. */
    private static final class AtSnapshot implements PhaseListener {
        private final PredatorPreyGridSimulation sim;
        final Map<UUID, EntityBox> expected = new HashMap<>();

        AtSnapshot(PredatorPreyGridSimulation sim) {
            this.sim = sim;
        }

        @Override
        public void started(Phase phase) {
            if (phase == Phase.SNAPSHOT) {
                expected.clear();
            }
        }

        @Override
        public void finished(Phase phase) {
            if (phase == Phase.SNAPSHOT) {
                for (var bubble : sim.grid().getAllBubbles()) {
                    expected.put(bubble.id(), boxOfLiveRecords(bubble));
                }
            }
        }
    }

    /**
     * After every tick, each bubble's box is the box of its positions at the start of that tick, not of where its
     * entities are now: the box is fixed between snapshots while the entities move under it.
     */
    @Test
    void eachBubblesBoxIsTheBoxOfItsPositionsAtTheStartOfTheTickAndStaysThereWhileTheyMove() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var listener = new AtSnapshot(sim);
            sim.setPhaseListener(listener);
            int comparedNonEmpty = 0;
            int boxesThatTheMovesLeftBehind = 0;
            int newLeavesSeen = 0;
            for (int t = 1; t <= 30; t++) {
                sim.tick();
                boolean topologyTick = t % PredatorPreyGridSimulationTest.SMALL.topologyCheckInterval() == 0;
                for (var bubble : sim.grid().getAllBubbles()) {
                    var atSnapshot = listener.expected.get(bubble.id());
                    if (atSnapshot == null) {
                        // A leaf this tick's topology phase made. The phase recorded a snapshot of it when it ended, and
                        // nothing has moved since, so its box is the tight box of the records it holds now, and a leaf
                        // that holds entities is never EMPTY.
                        assertTrue(topologyTick, "a leaf with no snapshot only appears in a topology phase, tick " + t);
                        assertEquals(boxOfLiveRecords(bubble), bubble.entityBox(), "snapshotted at the end of the topology phase, tick " + t);
                        assertEquals(bubble.entityCount() == 0, bubble.entityBox().empty(), "tick " + t);
                        newLeavesSeen++;
                        continue;
                    }
                    assertEquals(atSnapshot, bubble.entityBox(), "box of " + bubble.id() + " at the snapshot of tick " + t);
                    if (!atSnapshot.empty()) {
                        comparedNonEmpty++;
                        if (!boxOfLiveRecords(bubble).equals(atSnapshot)) {
                            boxesThatTheMovesLeftBehind++;
                        }
                    }
                }
            }
            assertTrue(comparedNonEmpty >= 6 * 30, "every non-empty bubble of every tick was compared: " + comparedNonEmpty);
            assertTrue(newLeavesSeen >= 8, "the run made leaves by a split, and they were checked: " + newLeavesSeen);
            assertTrue(boxesThatTheMovesLeftBehind > comparedNonEmpty / 2,
                       "after the tick the entities have moved and the box has not, in most bubbles: " + boxesThatTheMovesLeftBehind
                       + " of " + comparedNonEmpty);
        }
    }

    /**
     * A leaf made by a split or collapse is snapshotted when the topology phase ends, so a populated new leaf is not
     * EMPTY while the tick hook runs; the next tick's snapshot then takes its box again before any advert reads it. The
     * spawned leaves are snapshotted at construction, so no populated leaf is EMPTY before the first tick either.
     */
    @Test
    void aLeafMadeByTheTopologyPhaseOrBySpawningHasItsBoxBeforeTheNextSnapshot() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            int populated = 0;
            for (var bubble : sim.grid().getAllBubbles()) {
                assertEquals(boxOfLiveRecords(bubble), bubble.entityBox(), "spawned leaf before the first tick");
                if (bubble.entityCount() > 0) {
                    populated++;
                    assertFalse(bubble.entityBox().empty());
                }
            }
            assertTrue(populated >= 2, "the spawn fills leaves: " + populated);

            var before = new java.util.HashSet<UUID>();
            for (int t = 1; t <= 12 && sim.splitsSucceeded() == 0; t++) {
                before.clear();
                for (var bubble : sim.grid().getAllBubbles()) {
                    before.add(bubble.id());
                }
                sim.tick();
            }
            assertTrue(sim.splitsSucceeded() > 0, "a split happened");
            int fresh = 0;
            for (var bubble : sim.grid().getAllBubbles()) {
                if (!before.contains(bubble.id())) {
                    fresh++;
                    assertEquals(boxOfLiveRecords(bubble), bubble.entityBox());
                    assertEquals(bubble.entityCount() == 0, bubble.entityBox().empty());
                }
            }
            assertEquals(8 * sim.splitsSucceeded(), fresh, "each split made eight children");
        }
    }

    /** At the next tick's snapshot every owned entity is inside its bubble's box, and a leaf the topology phase made gets a box. */
    @Test
    void everyEntityIsInsideItsBubblesBoxAtTheSnapshotAndNewLeavesGetOneOnTheNextTick() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var inside = new int[1];
            var violations = new int[1];
            sim.setPhaseListener(new PhaseListener() {
                @Override
                public void finished(Phase phase) {
                    if (phase == Phase.SNAPSHOT) {
                        for (var bubble : sim.grid().getAllBubbles()) {
                            for (var r : bubble.getAllEntityRecords()) {
                                if (bubble.entityBox().contains(r.position().x, r.position().y, r.position().z)) {
                                    inside[0]++;
                                } else {
                                    violations[0]++;
                                }
                            }
                        }
                    }
                }
            });
            for (int t = 1; t <= 25; t++) {
                sim.tick();
            }
            assertTrue(sim.splitsSucceeded() > 0, "the run splits, so there are leaves made by the topology phase");
            assertEquals(0, violations[0], "every entity is inside its bubble's box at every snapshot");
            assertTrue(inside[0] > 25 * 100, "and the check ran over the entities of every tick: " + inside[0]);
        }
    }

    /**
     * Test Plan scenario 9, first half, in the demo: with one predator in the world, the five leaves that hold nothing
     * have the empty box on every tick, nothing throws, and when the predator crosses into another leaf the leaf it
     * left has the empty box at the next snapshot and the one it entered has the box of its position.
     */
    @Test
    void whenTheLastEntityLeavesALeafItsBoxIsEmptyAtTheNextSnapshotAndNothingThrows() {
        var lone = new PredatorPreyGridSimulation.Config(11L, 256f, 0, 0, 0.05f, 0, 1, 1_000_000, 1, 1_000_000, 20, 1);
        try (var sim = new PredatorPreyGridSimulation(lone)) {
            assertEquals(1, sim.probe().accountantTotal());
            EnhancedBubble owner = null;
            boolean crossed = false;
            for (int t = 1; t <= 4000 && !crossed; t++) {
                var before = owner;
                sim.tick();
                EnhancedBubble now = null;
                for (var bubble : sim.grid().getAllBubbles()) {
                    if (bubble.entityCount() == 1) {
                        now = bubble;
                    }
                }
                assertTrue(now != null, "the entity is held, tick " + t);
                if (before != null && before != now) {
                    // It crossed in this tick's apply phase. The next snapshot sees it in `now`.
                    var position = now.getAllEntityRecords().get(0).position();
                    sim.tick();
                    assertEquals(EntityBox.EMPTY, before.entityBox(), "the leaf it left holds nothing at the next snapshot");
                    assertTrue(before.entityBox().empty());
                    crossed = true;
                    var box = now.entityBox();
                    assertFalse(box.empty());
                    assertEquals(position, box.min(), "the entered leaf's box is the position at that snapshot");
                    assertEquals(position, box.max());
                }
                owner = now;
                for (var bubble : sim.grid().getAllBubbles()) {
                    if (bubble != now && !crossed) {
                        assertTrue(bubble.entityBox().empty(), "a leaf that holds nothing has the empty box, tick " + t);
                    }
                }
            }
            assertTrue(crossed, "the entity crosses a leaf face within the run, or the test shows nothing");
        }
    }

    /**
     * A tick whose snapshot phase throws does not advance the tick counter and leaves every bubble's box as the last
     * complete tick set it; the same tick can then be run again.
     */
    @Test
    void aTickThatThrowsInTheSnapshotPhaseDoesNotAdvanceTheCounterOrChangeAnyBox() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            for (int t = 0; t < 3; t++) {
                sim.tick();
            }
            assertEquals(3, sim.currentTick());
            var boxes = new HashMap<UUID, EntityBox>();
            for (var bubble : sim.grid().getAllBubbles()) {
                boxes.put(bubble.id(), bubble.entityBox());
            }

            // Corrupt one entity's velocity the way a bug outside the demo's apply could: the store takes a velocity
            // that is not finite (it refuses a position that is not, Luciferase-bh09s) and the snapshot refuses it.
            EnhancedBubble holder = null;
            EnhancedBubble.EntityRecord victim = null;
            for (var bubble : sim.grid().getAllBubbles()) {
                var records = bubble.getAllEntityRecords();
                if (!records.isEmpty() && (victim == null || records.get(0).id().compareTo(victim.id()) < 0)) {
                    holder = bubble;
                    victim = records.get(0);
                }
            }
            holder.updateEntityPosition(victim.id(), victim.position(), new Vector3f(Float.NaN, 0f, 0f));

            for (int attempt = 0; attempt < 2; attempt++) {
                var refused = assertThrows(IllegalArgumentException.class, sim::tick);
                assertTrue(refused.getMessage().contains(victim.id()), "names the entity: " + refused.getMessage());
                assertEquals(3, sim.currentTick(), "the counter did not advance, attempt " + attempt);
                for (var bubble : sim.grid().getAllBubbles()) {
                    assertSame(boxes.get(bubble.id()), bubble.entityBox(), "box unchanged, attempt " + attempt);
                }
            }

            holder.updateEntityPosition(victim.id(), victim.position(), victim.velocity());
            sim.tick();
            assertEquals(4, sim.currentTick(), "with the velocity repaired the same tick runs");
            assertNotEquals(boxes, snapshotOfBoxes(sim), "and the boxes are those of the new snapshot");
        }
    }

    private static Map<UUID, EntityBox> snapshotOfBoxes(PredatorPreyGridSimulation sim) {
        var boxes = new HashMap<UUID, EntityBox>();
        for (var bubble : List.copyOf(sim.grid().getAllBubbles())) {
            boxes.put(bubble.id(), bubble.entityBox());
        }
        return boxes;
    }
}
