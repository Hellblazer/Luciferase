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
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.FlockingBehavior;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.behavior.PredatorBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.GhostRule;
import com.hellblazer.luciferase.simulation.topology.events.CollapseEvent;
import com.hellblazer.luciferase.simulation.topology.events.SplitEvent;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Phase;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.PhaseListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 3b (Luciferase-rfxk9.7): ghosts are live in the bubble grid demo. The scenarios of the Test Plan that
 * concern the exchange: sensing across a face, an entity that crosses a face, an entity that moves between two leaves
 * that both touch a third, the last entity leaving a bubble, more ghosts than owned entities, a leaf made by a split
 * or collapse, an entity outside its owner's leaf, and a declared radius of zero.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridGhostScenarioTest {

    private static final float R = GhostWorld.PREY_RADIUS;

    /** A world with no entity, prey bound to a behaviour that holds still and records what it senses. */
    private static GhostWorld.Sensing stillPrey(PredatorPreyGridSimulation sim) {
        var sensing = new GhostWorld.Sensing(R);
        sim.bindBehavior(EntityType.PREY, sensing);
        return sensing;
    }

    // ---------------------------------------------------------------------------------------------
    // Scenario 1: within the radius each perceives the other; beyond it neither does
    // ---------------------------------------------------------------------------------------------

    @Test
    void withinTheRadiusEachPerceivesTheOtherAndBeyondItNeitherDoes() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var sensing = stillPrey(sim);
            var face = GhostWorld.firstFace(sim);
            // 5 apart, 40 apart (inside R = 42), 44 apart and 60 apart (outside); each pair on its own stretch of the face.
            var near = pair(sim, GhostWorld.nearDiagonal(face, 0.10), 2.5, 2.5);
            var edge = pair(sim, GhostWorld.nearDiagonal(face, 0.25), 20.0, 20.0);
            var over = pair(sim, GhostWorld.nearDiagonal(face, 0.40), 22.0, 22.0);
            var far  = pair(sim, GhostWorld.nearDiagonal(face, 0.55), 30.0, 30.0);
            sim.tick();
            // A pair is only compared to its own two members: the pairs are far enough apart not to sense each other.
            for (var within : List.of(near, edge)) {
                assertTrue(sensing.sensedBy(1, within.get(0)).contains(within.get(1)), within + " first sees second");
                assertTrue(sensing.sensedBy(1, within.get(1)).contains(within.get(0)), within + " second sees first");
            }
            for (var beyond : List.of(over, far)) {
                assertFalse(sensing.sensedBy(1, beyond.get(0)).contains(beyond.get(1)), beyond + " first sees second");
                assertFalse(sensing.sensedBy(1, beyond.get(1)).contains(beyond.get(0)), beyond + " second sees first");
            }
        }
    }

    private static List<String> pair(PredatorPreyGridSimulation sim, GhostWorld.Face face, double dA, double dB) {
        var one = GhostWorld.place(sim, face.inA(dA), EntityType.PREY, R, new Vector3f());
        var two = GhostWorld.place(sim, face.inB(dB), EntityType.PREY, R, new Vector3f());
        return List.of(one, two);
    }

    // ---------------------------------------------------------------------------------------------
    // Counters, and what a ghost is not
    // ---------------------------------------------------------------------------------------------

    @Test
    void theCountersSayHowManyGhostsEachBubbleHeldAndSent() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            stillPrey(sim);
            var face = GhostWorld.firstFace(sim);
            var one = GhostWorld.place(sim, face.inA(2.5), EntityType.PREY, R, new Vector3f());
            GhostWorld.place(sim, face.inB(2.5), EntityType.PREY, R, new Vector3f());
            var a = GhostWorld.ownerOf(sim, one);
            var b = GhostWorld.leafAt(sim, face.inB(2.5));
            assertEquals(0, sim.ghostsHeld(a.id()), "before the first tick nothing was exchanged");

            sim.tick();

            assertEquals(1, sim.ghostsHeld(a.id()));
            assertEquals(1, sim.ghostsHeld(b.id()));
            assertEquals(1, sim.ghostsSent(a.id()));
            assertEquals(1, sim.ghostsSent(b.id()));
            for (var other : sim.grid().getAllBubbles()) {
                if (other != a && other != b) {
                    assertEquals(0, sim.ghostsHeld(other.id()), "an empty bubble holds no ghost");
                    assertEquals(0, sim.ghostsSent(other.id()), "an empty bubble sends no ghost");
                }
            }
        }
    }

    @Test
    void aGhostNeverChangesTheEntityBoxOfTheBubbleThatHoldsIt() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            stillPrey(sim);
            var face = GhostWorld.firstFace(sim);
            var onA = face.inA(2.5);
            var onB = face.inB(2.5);
            GhostWorld.place(sim, onA, EntityType.PREY, R, new Vector3f());
            GhostWorld.place(sim, onB, EntityType.PREY, R, new Vector3f());
            sim.tick();
            var a = GhostWorld.leafAt(sim, onA);
            assertEquals(1, a.ghostStore().size());
            assertEquals(onA.x, a.entityBox().min().x);
            assertEquals(onA.x, a.entityBox().max().x);
            assertEquals(onA.y, a.entityBox().max().y);
            assertEquals(onA.z, a.entityBox().max().z, "the box is the owned entity's position, not stretched to the ghost");
        }
    }

    @Test
    void whenGhostsAreOffEveryEntitySensesItsOwnBubbleOnly() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            sim.setGhostsEnabled(false);
            var sensing = stillPrey(sim);
            var face = GhostWorld.firstFace(sim);
            var one = GhostWorld.place(sim, face.inA(2.5), EntityType.PREY, R, new Vector3f());
            var two = GhostWorld.place(sim, face.inB(2.5), EntityType.PREY, R, new Vector3f());
            sim.tick();
            assertEquals(List.of(one), sensing.sensedBy(1, one));
            assertEquals(List.of(two), sensing.sensedBy(1, two));
            assertEquals(0, sim.ghostsHeld(GhostWorld.ownerOf(sim, one).id()));
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Scenario 3: an entity crosses a face
    // ---------------------------------------------------------------------------------------------

    @Test
    void anEntityThatCrossesAFaceIsNeverSensedTwiceAndNeverHeldAsOwnedAndGhostAfterAnyPhase() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var still = stillPrey(sim);
            var face = GhostWorld.firstFace(sim);
            // One unit a tick (20 per second, 50 ms a tick) from 2.5 inside A to 3.5 inside B in 6 ticks.
            var into = new Vector3f(-face.normalIntoA().x * 20f, -face.normalIntoA().y * 20f, -face.normalIntoA().z * 20f);
            var mover = new GhostWorld.Sensing(R, R, into);
            sim.bindBehavior(EntityType.PREDATOR, mover);
            var moving = GhostWorld.place(sim, face.inA(2.5), EntityType.PREDATOR, R, new Vector3f());
            var inA = GhostWorld.place(sim, face.inA(4.0), EntityType.PREY, R, new Vector3f());
            var inB = GhostWorld.place(sim, face.inB(3.0), EntityType.PREY, R, new Vector3f());
            var from = GhostWorld.ownerOf(sim, moving);
            var to = GhostWorld.leafAt(sim, face.inB(3.0));
            assertNotSame(from, to);

            var phases = EnumSet.noneOf(Phase.class);
            sim.setPhaseListener(new PhaseListener() {
                @Override
                public void finished(Phase phase) {
                    phases.add(phase);
                    GhostWorld.assertNoIdOwnedAndGhost(sim, "after " + phase + " of tick " + sim.currentTick());
                }
            });
            var owners = new ArrayList<EnhancedBubble>();
            for (int t = 0; t < 8; t++) {
                sim.tick();
                owners.add(GhostWorld.ownerOf(sim, moving));
            }

            assertEquals(EnumSet.allOf(Phase.class), phases, "the invariant was checked after every phase");
            assertSame(from, owners.get(0), "it starts in A");
            assertSame(to, owners.get(7), "it ends in B: it crossed");
            for (var sensing : List.of(still, mover)) {
                for (var byEntity : sensing.seen.values()) {
                    for (var ids : byEntity.values()) {
                        assertEquals(new HashSet<>(ids).size(), ids.size(), "an id was returned twice: " + ids);
                    }
                }
            }
            // The mover is sensed by the other two on every tick, whichever side of the face it is on.
            for (long t = 1; t <= 8; t++) {
                assertTrue(still.sensedBy(t, inA).contains(moving), "tick " + t + ": A's prey senses it");
                assertTrue(still.sensedBy(t, inB).contains(moving), "tick " + t + ": B's prey senses it");
            }
        }
    }

    private static void assertSame(Object expected, Object actual, String message) {
        org.junit.jupiter.api.Assertions.assertSame(expected, actual, message);
    }

    // ---------------------------------------------------------------------------------------------
    // Scenario 7: an entity moves from A to C, both touching B
    // ---------------------------------------------------------------------------------------------

    @Test
    void anEntityThatMovesFromAToCIsHeldByBExactlyOnceOnEveryTickItIsInRange() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var still = stillPrey(sim);
            var ac = GhostWorld.nearDiagonal(GhostWorld.firstFace(sim), 0.04);
            var into = new Vector3f(-ac.normalIntoA().x * 20f, -ac.normalIntoA().y * 20f, -ac.normalIntoA().z * 20f);
            sim.bindBehavior(EntityType.PREDATOR, new GhostWorld.Sensing(R, R, into));
            var moving = GhostWorld.place(sim, ac.inA(2.5), EntityType.PREDATOR, R, new Vector3f());
            var bKey = GhostWorld.leafKeys(sim).stream().filter(k -> !k.equals(ac.a()) && !k.equals(ac.b())).findFirst().orElseThrow();
            var b = sim.grid().getBubble(bKey);
            var inB = GhostWorld.towardCentroid(bKey, GhostWorld.diagonalMiddle(ac), 0.04);
            assertEquals(bKey, sim.grid().resolveLeafKey(sim.grid().getSpatialIndex(), inB), "the point is in B");
            GhostWorld.place(sim, inB, EntityType.PREY, R, new Vector3f());
            var a = sim.grid().getBubble(ac.a());
            var c = sim.grid().getBubble(ac.b());

            var heldAtSend = new ArrayList<Integer>();
            var owners = new ArrayList<EnhancedBubble>();
            sim.setPhaseListener(new PhaseListener() {
                @Override
                public void finished(Phase phase) {
                    GhostWorld.assertNoIdOwnedAndGhost(sim, "after " + phase + " of tick " + sim.currentTick());
                    if (phase == Phase.SEND) {
                        // Nothing is written yet: the live records are the snapshot. The mover is within R of B's prey.
                        var m = GhostWorld.ownerOf(sim, moving).getAllEntityRecords().stream().filter(r -> r.id().equals(moving)).findFirst().orElseThrow();
                        assertTrue(m.position().distance(inB) <= R - 1f, "the mover is in range of B's entity: " + m.position().distance(inB));
                        heldAtSend.add((int) b.ghostStore().records().stream().filter(g -> g.id().equals(moving)).count());
                    }
                }
            });
            for (int t = 0; t < 8; t++) {
                sim.tick();
                owners.add(GhostWorld.ownerOf(sim, moving));
            }
            assertSame(a, owners.get(0), "it starts in A");
            assertSame(c, owners.get(7), "it ends in C");
            for (int t = 0; t < 8; t++) {
                assertEquals(1, heldAtSend.get(t), "tick " + (t + 1) + ": B holds exactly one ghost of it");
            }
            assertEquals(8, still.seen.size());
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Scenario 9, second half: the last entity leaves a bubble
    // ---------------------------------------------------------------------------------------------

    @Test
    void whenTheLastEntityLeavesABubbleItSendsNoAdvertReceivesNoBatchAndNothingThrows() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var recording = new GhostWorld.RecordingExchange();
            sim.setExchange(recording);
            var still = stillPrey(sim);
            var face = GhostWorld.firstFace(sim);
            // The only entity of B walks into A, one unit a tick.
            var into = new Vector3f(face.normalIntoA().x * 20f, face.normalIntoA().y * 20f, face.normalIntoA().z * 20f);
            sim.bindBehavior(EntityType.PREDATOR, new GhostWorld.Sensing(R, R, into));
            var leaver = GhostWorld.place(sim, face.inB(2.5), EntityType.PREDATOR, R, new Vector3f());
            var stays = GhostWorld.place(sim, face.inA(6.0), EntityType.PREY, R, new Vector3f());
            var b = GhostWorld.ownerOf(sim, leaver);
            var a = GhostWorld.ownerOf(sim, stays);
            var bKey = face.b();
            var aKey = face.a();

            long emptiedAt = -1;
            for (int t = 1; t <= 6; t++) {
                sim.tick();
                if (emptiedAt < 0 && b.getEntities().isEmpty()) {
                    emptiedAt = t;
                }
            }
            assertTrue(emptiedAt > 0 && emptiedAt < 6, "the leaver reached A while ticks remained: " + emptiedAt);

            for (long t = emptiedAt + 1; t <= 6; t++) {
                assertTrue(b.entityBox().empty(), "tick " + t + ": the emptied bubble's entity box is empty");
                assertNull(recording.advertOf(t, bKey), "tick " + t + ": it sends no advert");
                assertEquals(List.of(), recording.batchesTo(t, bKey), "tick " + t + ": nothing is sent to it, so it receives no batch");
                assertEquals(0, b.ghostStore().size(), "tick " + t + ": it holds no ghost");
                assertEquals(0, sim.ghostsHeld(b.id()));
                assertNotNull(recording.advertOf(t, aKey), "tick " + t + ": the bubble that still has an entity advertises");
                assertTrue(recording.advertRecipients(t, aKey).contains(bKey), "tick " + t + ": and the empty bubble is a candidate it advertises to");
                // It answers the advert it received with a batch, and the batch is empty: an empty batch is still sent.
                var toA = recording.batchesTo(t, aKey).stream().filter(x -> x.leafKey().equals(bKey)).toList();
                assertEquals(1, toA.size(), "tick " + t + ": the empty bubble still answers A's advert");
                assertEquals(0, toA.get(0).ghosts().size());
            }
            assertTrue(still.sensedBy(6, stays).contains(stays));
            assertNotNull(a);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Scenario 10: more ghosts than owned entities
    // ---------------------------------------------------------------------------------------------

    @Test
    void aBubbleThatHoldsMoreGhostsThanItOwnsDropsNone() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var sensing = stillPrey(sim);
            var face = GhostWorld.firstFace(sim);
            var lone = GhostWorld.place(sim, face.inB(2.5), EntityType.PREY, R, new Vector3f());
            var crowd = new ArrayList<String>();
            var random = new Random(3);
            for (int i = 0; i < 40; i++) {
                var p = face.inA(2.5 + random.nextDouble() * 3.0);
                p.x += (random.nextFloat() - 0.5f) * 4f;
                p.y += (random.nextFloat() - 0.5f) * 4f;
                p.z += (random.nextFloat() - 0.5f) * 4f;
                crowd.add(GhostWorld.place(sim, p, EntityType.PREY, R, new Vector3f()));
            }
            var b = GhostWorld.ownerOf(sim, lone);
            assertEquals(1, b.getEntities().size());

            sim.tick();

            assertEquals(40, b.ghostStore().size(), "B holds all 40 ghosts, though it owns 1");
            assertEquals(new HashSet<>(crowd), b.ghostStore().ids());
            var seen = sensing.sensedBy(1, lone);
            assertTrue(seen.containsAll(crowd), "the lone entity perceives every one of them");
            assertEquals(41, seen.size());
            assertEquals(40, sim.ghostsHeld(b.id()));
        }
    }

    // ---------------------------------------------------------------------------------------------
    // The ghost rule needs every owned entity inside its leaf
    // ---------------------------------------------------------------------------------------------

    @Test
    void anEntityOutsideItsOwnersLeafStillReceivesEveryGhostItCanSense() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var recording = new GhostWorld.RecordingExchange();
            sim.setExchange(recording);
            var sensing = stillPrey(sim);
            var face = GhostWorld.firstFace(sim);
            var b = sim.grid().getBubble(face.b());
            // f is B's, but lies 3 units on A's side of the face, so 3 outside B's leaf. e is in A, 40 from f and 43
            // from B's leaf: farther than R from the leaf, within R of f. The leaf test alone would drop e.
            var f = GhostWorld.placeIn(sim, b, face.inA(3.0), EntityType.PREY, R, new Vector3f());
            var e = GhostWorld.place(sim, face.inA(43.0), EntityType.PREY, R, new Vector3f());
            assertEquals(face.a(), sim.grid().resolveLeafKey(sim.grid().getSpatialIndex(), face.inA(43.0)));

            sim.tick();

            var advert = recording.advertOf(1, face.b());
            assertEquals(3.0, advert.leafSlack(), 1e-3, "B says how far its entity lies outside its leaf");
            assertTrue(sensing.sensedBy(1, f).contains(e), "f senses e, 40 away, though e is 43 from B's leaf");
        }
    }

    @Test
    void anEntityOnALeafFaceNeedsNoSlack() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var recording = new GhostWorld.RecordingExchange();
            sim.setExchange(recording);
            stillPrey(sim);
            var face = GhostWorld.firstFace(sim);
            var b = sim.grid().getBubble(face.b());
            GhostWorld.placeIn(sim, b, face.centre(), EntityType.PREY, R, new Vector3f());
            GhostWorld.place(sim, face.inA(10.0), EntityType.PREY, R, new Vector3f());
            sim.tick();
            assertEquals(0.0, recording.advertOf(1, face.b()).leafSlack(), 1e-6, "on the face is inside the closed leaf");
        }
    }

    // ---------------------------------------------------------------------------------------------
    // A declared radius of zero never reads a ghost
    // ---------------------------------------------------------------------------------------------

    /** Records what the real behaviour's entities sense, then lets the real behaviour decide. */
    private static final class Spy implements EntityBehavior {
        private final EntityBehavior real;
        final java.util.Map<String, List<String>> senses = new java.util.HashMap<>();

        Spy(EntityBehavior real) {
            this.real = real;
        }

        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
            var ids = senses.computeIfAbsent(perception.entityId(), k -> new ArrayList<>());
            for (var r : perception.withinRadius(real.getAoiRadius())) {
                ids.add(r.id());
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

    private void zeroRadiusEntitiesNeverReadGhosts(EntityType zeroType, EntityBehavior real, EntityType controlType) {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            assertEquals(0f, real.sensingRadius(), "the behaviour under test declares a radius of zero");
            var zero = new Spy(real);
            var control = new GhostWorld.Sensing(R);
            sim.bindBehavior(zeroType, zero);
            sim.bindBehavior(controlType, control);
            var face = GhostWorld.firstFace(sim);
            // In A: one entity of the zero type. In B: one of the zero type and the control, which declares R, so that
            // B asks for ghosts and A sends its entity to B.
            var inA = GhostWorld.place(sim, face.inA(5.0), zeroType, 0f, new Vector3f());
            var zeroInB = GhostWorld.place(sim, face.inB(3.0), zeroType, 0f, new Vector3f());
            var controlInB = GhostWorld.place(sim, face.inB(6.0), controlType, R, new Vector3f());
            var b = GhostWorld.ownerOf(sim, controlInB);
            assertSame(b, GhostWorld.ownerOf(sim, zeroInB), "both in B");

            sim.tick();

            assertTrue(b.ghostStore().holds(inA), "B holds a ghost of A's entity, so the test is not vacuous");
            assertTrue(control.sensedBy(1, controlInB).contains(inA), "the entity that declares R reads the ghost");
            assertFalse(zero.senses.get(zeroInB).contains(inA), "the zero-radius entity in B does not read it: " + zero.senses);
            assertTrue(zero.senses.get(zeroInB).contains(controlInB), "it senses its own bubble: " + zero.senses);
            assertEquals(List.of(inA), zero.senses.get(inA), "the zero-radius entity in A senses itself only: " + zero.senses);
        }
    }

    @Test
    void flockingEntitiesThatDeclareZeroNeverReadGhosts() {
        zeroRadiusEntitiesNeverReadGhosts(EntityType.PREY, new FlockingBehavior(), EntityType.PREDATOR);
    }

    @Test
    void predatorEntitiesThatDeclareZeroNeverReadGhosts() {
        zeroRadiusEntitiesNeverReadGhosts(EntityType.PREDATOR, new PredatorBehavior(), EntityType.PREY);
    }

    // ---------------------------------------------------------------------------------------------
    // The advert's box is the snapshot's
    // ---------------------------------------------------------------------------------------------

    @Test
    void anAdvertCarriesTheEntityBoxAndRadiusOfTheSnapshotOfItsTick() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var recording = new GhostWorld.RecordingExchange();
            sim.setExchange(recording);
            sim.bindBehavior(EntityType.PREY, new GhostWorld.Sensing(R, R, new Vector3f(3f, 1f, 2f)));
            sim.bindBehavior(EntityType.PREDATOR, new GhostWorld.Sensing(30f));
            var face = GhostWorld.firstFace(sim);
            GhostWorld.place(sim, face.inA(8.0), EntityType.PREY, R, new Vector3f());
            GhostWorld.place(sim, face.inA(20.0), EntityType.PREDATOR, 30f, new Vector3f());
            var a = GhostWorld.leafAt(sim, face.inA(8.0));
            for (long t = 1; t <= 3; t++) {
                var before = new ArrayList<>(a.getAllEntityRecords());
                sim.tick();
                var advert = recording.advertOf(t, face.a());
                assertNotNull(advert, "A advertises");
                assertEquals(a.entityBox(), advert.entityBox());
                assertEquals(R, advert.radius(), "R is the largest radius over A's entities");
                assertEquals(t, advert.tick());
                var xs = before.stream().mapToDouble(r -> r.position().x).summaryStatistics();
                assertEquals((float) xs.getMin(), advert.entityBox().min().x, "the box is the one the snapshot held");
                assertEquals(sim.grid().resolveAdjacentLeafKeys(face.a()), recording.advertRecipients(t, face.a()),
                             "A's advert went to its candidates, and to no one else");
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // A leaf made by a split or a collapse
    // ---------------------------------------------------------------------------------------------

    @Test
    void aLeafMadeByASplitTakesPartInTheNextTicksExchangeAndTheRemovedParentIsSentNothing() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var recording = new GhostWorld.RecordingExchange();
            sim.setExchange(recording);
            var splits = new ArrayList<SplitEvent>();
            sim.addTopologyListener(e -> {
                if (e instanceof SplitEvent s && s.success()) {
                    splits.add(s);
                }
            });
            var keysBefore = new java.util.HashMap<java.util.UUID, TetreeKey<?>>();
            while (splits.isEmpty()) {
                keysBefore.clear();
                for (var entry : sim.grid().getBubblesWithKeys().entrySet()) {
                    keysBefore.put(entry.getValue().id(), entry.getKey());
                }
                sim.tick();
                assertTrue(sim.currentTick() < 100, "the run splits");
            }
            long splitTick = sim.currentTick();
            var parentKey = keysBefore.get(splits.get(0).sourceBubbleId());
            assertNotNull(parentKey);
            assertEquals(null, sim.grid().getBubbleById(splits.get(0).sourceBubbleId()), "the parent is gone");

            sim.tick();
            long next = splitTick + 1;

            var children = splits.get(0).childBubbleIds();
            int takingPart = 0;
            for (var childId : children) {
                var child = sim.grid().getBubbleById(childId);
                var key = sim.grid().getKeyForBubble(childId);
                var snapshotBox = child.entityBox();
                if (!snapshotBox.empty()) {
                    takingPart++;
                    assertNotNull(recording.advertOf(next, key), "a non-empty child advertises on the next tick");
                    assertFalse(recording.batchesTo(next, key).isEmpty(), "and receives the batches of the neighbours that advertise");
                } else {
                    assertNull(recording.advertOf(next, key));
                    assertEquals(List.of(), recording.batchesTo(next, key));
                }
            }
            assertTrue(takingPart > 0, "at least one child holds entities");
            assertFalse(recording.sentIn(next).isEmpty(), "the tick's exchange sends batches to check");
            for (var sent : recording.sentIn(next)) {
                assertNotEquals(parentKey, sent.to(), "nothing is addressed to the removed parent");
                assertNotEquals(parentKey, sent.from(), "the removed parent sends nothing");
            }
        }
    }

    @Test
    void aLeafMadeByACollapseTakesPartInTheNextTicksExchangeAndTheRemovedChildrenAreSentNothing() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var recording = new GhostWorld.RecordingExchange();
            sim.setExchange(recording);
            var collapses = new ArrayList<CollapseEvent>();
            sim.addTopologyListener(e -> {
                if (e instanceof CollapseEvent c && c.success()) {
                    collapses.add(c);
                }
            });
            var keysBefore = new java.util.HashMap<java.util.UUID, TetreeKey<?>>();
            while (collapses.isEmpty()) {
                keysBefore.clear();
                for (var entry : sim.grid().getBubblesWithKeys().entrySet()) {
                    keysBefore.put(entry.getValue().id(), entry.getKey());
                }
                sim.tick();
                assertTrue(sim.currentTick() < 400, "the run collapses");
            }
            long next = sim.currentTick() + 1;
            var removed = new HashSet<TetreeKey<?>>();
            for (var entry : keysBefore.entrySet()) {
                if (sim.grid().getBubbleById(entry.getKey()) == null) {
                    removed.add(entry.getValue());
                }
            }
            assertTrue(removed.size() >= 8, "the collapse removed its 8 children");

            sim.tick();

            var parentKey = sim.grid().getKeyForBubble(collapses.get(0).parentBubbleId());
            var parent = sim.grid().getBubbleById(collapses.get(0).parentBubbleId());
            assertNotNull(parent);
            if (!parent.entityBox().empty()) {
                assertNotNull(recording.advertOf(next, parentKey), "the parent advertises on the next tick");
            }
            assertFalse(recording.sentIn(next).isEmpty(), "the tick's exchange sends batches to check");
            for (var sent : recording.sentIn(next)) {
                assertFalse(removed.contains(sent.to()), "nothing is addressed to a removed child");
                assertFalse(removed.contains(sent.from()), "a removed child sends nothing");
            }
        }
    }

    private static void assertNotEquals(Object a, Object b, String message) {
        org.junit.jupiter.api.Assertions.assertNotEquals(a, b, message);
    }

    /**
     * At the end of the send phase, with nothing yet written, a batch holds exactly the sender's entities that pass the
     * ghost rule against the advert it answers; a bubble that advertised is answered by every bubble it touches and a bubble
     * that did not is answered by none.
     */
    @Test
    void theExchangeSendsExactlyTheEntitiesThatPassTheGhostRuleToExactlyTheCandidatesThatAdvertised() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            var recording = new GhostWorld.RecordingExchange();
            sim.setExchange(recording);
            var totals = new int[3];
            sim.setPhaseListener(new PhaseListener() {
                @Override
                public void finished(Phase phase) {
                    if (phase != Phase.SEND) {
                        return;
                    }
                    long tick = sim.currentTick();
                    for (var entry : sim.grid().getBubblesWithKeys().entrySet()) {
                        var key = entry.getKey();
                        var sender = entry.getValue();
                        for (var candidate : sim.grid().resolveAdjacentLeafKeys(key)) {
                            var advert = recording.advertOf(tick, candidate);
                            var answers = recording.batchesTo(tick, candidate).stream().filter(b -> b.leafKey().equals(key)).toList();
                            if (advert == null) {
                                assertEquals(0, answers.size(), "a candidate that did not advertise is sent nothing");
                                continue;
                            }
                            assertEquals(1, answers.size(), "one batch to each candidate that advertised, empty or not");
                            var expected = new HashSet<String>();
                            var leaf = GhostWorld.tet(candidate);
                            for (var r : sender.getAllEntityRecords()) {
                                if (GhostRule.shouldSend(r.position().x, r.position().y, r.position().z, leaf, advert.entityBox(),
                                                         advert.radius(), advert.leafSlack(), GhostRule.tolerance(advert.radius()))) {
                                    expected.add(r.id());
                                }
                            }
                            var actual = new HashSet<String>();
                            answers.get(0).ghosts().forEach(g -> actual.add(g.id()));
                            assertEquals(expected, actual, "tick " + tick + ": the batch is what the rule selects");
                            totals[0]++;
                            totals[1] += actual.size();
                            totals[2] += sender.getEntities().size() - actual.size();
                        }
                    }
                }
            });
            for (int t = 0; t < 30; t++) {
                sim.tick();
            }
            assertTrue(totals[0] > 0, "batches were sent");
            assertTrue(totals[1] > 0, "some entities were sent: " + totals[1]);
            assertTrue(totals[2] > 0, "some entities were withheld, or the rule filters nothing: " + totals[2]);
        }
    }
}
