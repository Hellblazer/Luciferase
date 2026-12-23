/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.behavior.Ecology;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Luciferase-rfxk9: hunters take prey. Which hunter gets one that several reach, that a prey goes whichever bubble owns
 * it, that the meal stays with the hunter, that a catch on the tick of a split or a collapse loses nothing else, and that
 * the run's ledger adds up.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridPredationTest {

    /** Each hunter stands this far from its prey: inside the strike distance. */
    private static final float NEAR   = 8f;
    private static final int   ENERGY = Ecology.FULL_ENERGY / 2;
    private static final float DT     = PredatorPreyGridSimulation.TICK_MS / 1000f;

    private static String prey(PredatorPreyGridSimulation sim, Point3f at) {
        return GhostWorld.place(sim, at, EntityType.PREY, sim.behaviorFor(EntityType.PREY).sensingRadius(), new Vector3f());
    }

    /** A hungry hunter already after {@code prey}. */
    private static String hunter(PredatorPreyGridSimulation sim, Point3f at, String prey, Vector3f velocity) {
        var id = GhostWorld.place(sim, at, EntityType.PREDATOR,
                                  sim.behaviorFor(EntityType.PREDATOR).sensingRadius(), velocity);
        chase(sim, id, prey);
        return id;
    }

    private static void chase(PredatorPreyGridSimulation sim, String hunter, String prey) {
        GhostWorld.ownerOf(sim, hunter).rememberBehaviour(hunter, new BehaviourMemory(prey, 1, 0, 0, 1, ENERGY));
    }

    private static EntityRecord record(PredatorPreyGridSimulation sim, String id) {
        var owner = GhostWorld.ownerOf(sim, id);
        assertNotNull(owner, "held by a bubble: " + id);
        return owner.getAllEntityRecords().stream().filter(r -> r.id().equals(id)).findFirst().orElseThrow();
    }

    private static Point3f off(Point3f from, float x) {
        return new Point3f(from.x + x, from.y, from.z);
    }

    private static void assertGone(PredatorPreyGridSimulation sim, String id) {
        assertNull(GhostWorld.ownerOf(sim, id), "no bubble holds it");
        assertNull(sim.accountant().getLocationOfEntity(UUID.fromString(id)), "nor does the accountant");
    }

    /** A hunter that has just taken a prey: after nothing, digesting, and a meal up. */
    private static void assertFed(PredatorPreyGridSimulation sim, String hunter) {
        var memory = record(sim, hunter).memory();
        assertNull(memory.target(), "it is after nothing: " + memory);
        assertTrue(memory.recovery() > 0, "it is sated: " + memory);
        assertEquals(ENERGY - Ecology.DEFAULT.drain(DT) + Ecology.DEFAULT.mealEnergy(), memory.energy());
    }

    @Test
    void ofTwoHuntersThatReachOnePreyTheLowerIdTakesItWhicheverIsVisitedFirst() {
        for (boolean reversed : new boolean[] { false, true }) {
            try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
                var middle = GhostWorld.centroid(GhostWorld.leafKeys(sim).get(0));
                var prey = prey(sim, middle);
                var first = hunter(sim, off(middle, NEAR), prey, new Vector3f());
                var second = hunter(sim, off(middle, -NEAR), prey, new Vector3f());
                assertTrue(first.compareTo(second) < 0);
                if (reversed) {
                    sim.setEntityOrder(Comparator.comparing(EntityRecord::id).reversed());
                }

                sim.tick();

                assertEquals(1, sim.catches());
                assertEquals(1, sim.contestedStrikes());
                assertGone(sim, prey);
                assertEquals(0, sim.preyCount());
                assertEquals(2, sim.hunterCount());
                assertFed(sim, first);
                var missed = record(sim, second).memory();
                assertNull(missed.target(), "the prey the other was after is gone: " + missed);
                assertEquals(2, missed.chase(), "its chase goes on: " + missed);
                assertEquals(0, missed.recovery(), "and is not sated");
                assertEquals(ENERGY - Ecology.DEFAULT.drain(DT), missed.energy(), "and has had nothing");
            }
        }
    }

    @Test
    void aPreyIsTakenByAHunterInAnotherBubble() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var face = GhostWorld.firstFace(sim);
            var prey = prey(sim, face.inB(NEAR / 2));
            var hunter = hunter(sim, face.inA(NEAR / 2), prey, new Vector3f());
            var preyBubble = GhostWorld.ownerOf(sim, prey);
            assertNotEquals(preyBubble, GhostWorld.ownerOf(sim, hunter), "they are in two bubbles");

            sim.tick();

            assertEquals(1, sim.catches());
            assertFalse(preyBubble.hasEntity(prey));
            assertGone(sim, prey);
            assertFed(sim, hunter);
        }
    }

    @Test
    void theMealGoesWithAHunterWhoseMoveTakesItIntoAnotherBubble() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var face = GhostWorld.firstFace(sim);
            var prey = prey(sim, face.inB(NEAR));
            var toPrey = new Vector3f(face.normalIntoA());
            toPrey.scale(-100f);
            var hunter = hunter(sim, face.inA(0.5), prey, toPrey);
            var from = GhostWorld.ownerOf(sim, hunter);

            sim.tick();

            assertNotEquals(from, GhostWorld.ownerOf(sim, hunter), "its move took it over the face");
            assertEquals(1, sim.catches());
            assertFed(sim, hunter);
        }
    }

    /** A behaviour that decides as another does and then asks for a move that is refused. */
    private record Unmovable(EntityBehavior real) implements EntityBehavior {
        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
            real.computeVelocity(perception, velocity, deltaTime);
            return new Vector3f(Float.NaN, 0f, 0f);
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

    @Test
    void theMealIsKeptWhenTheHuntersMoveIsRefused() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var middle = GhostWorld.centroid(GhostWorld.leafKeys(sim).get(0));
            var prey = prey(sim, middle);
            var hunter = hunter(sim, off(middle, NEAR), prey, new Vector3f());
            sim.bindBehavior(EntityType.PREDATOR, new Unmovable(sim.behaviorFor(EntityType.PREDATOR)));

            sim.tick();

            assertEquals(1, sim.movesRefusedNonFinite());
            assertEquals(1, sim.catches());
            assertFed(sim, hunter);
        }
    }

    /** Leaves split over eight entities and sibling sets collapse under seven, checked on every tick. */
    private static final PredatorPreyGridSimulation.Config SMALL_LEAVES =
        new PredatorPreyGridSimulation.Config(1L, 512f, 0, 0, 0.05f, 0, 0, 8, 7, 1, 0, 1);

    /** A leaf of ten: a hunter, the prey it is near, and eight prey out of its sight (returned after those two). */
    private static List<String> crowd(PredatorPreyGridSimulation sim) {
        var middle = GhostWorld.centroid(GhostWorld.leafKeys(sim).get(0));
        var ids = new ArrayList<String>();
        ids.add(GhostWorld.place(sim, off(middle, NEAR), EntityType.PREDATOR,
                                 sim.behaviorFor(EntityType.PREDATOR).sensingRadius(), new Vector3f()));
        ids.add(prey(sim, middle));
        for (int i = 0; i < 8; i++) {
            ids.add(prey(sim, new Point3f(middle.x, middle.y + 90f + 3f * i, middle.z)));
        }
        return ids;
    }

    @Test
    void aPreyTakenOnTheTickItsLeafSplitsIsGoneAndNothingElseIs() {
        try (var sim = new PredatorPreyGridSimulation(SMALL_LEAVES)) {
            var placed = crowd(sim);
            chase(sim, placed.get(0), placed.get(1));

            sim.tick();

            assertEquals(1, sim.catches());
            assertEquals(1, sim.splitsSucceeded(), "the nine left are still over the threshold");
            assertGone(sim, placed.get(1));
            var probe = sim.probe();
            assertTrue(probe.consistent(), "no entity lost or held twice: " + probe);
            assertEquals(9, probe.accountantTotal());
            assertFed(sim, placed.get(0));
        }
    }

    @Test
    void aPreyTakenOnTheTickItsSiblingsCollapseIsGoneAndNothingElseIs() {
        try (var sim = new PredatorPreyGridSimulation(SMALL_LEAVES)) {
            var placed = crowd(sim);
            sim.tick();
            assertEquals(1, sim.splitsSucceeded());
            // Three of the bystanders go, so that the siblings hold seven: not under the threshold until a prey is taken.
            for (var id : placed.subList(7, 10)) {
                GhostWorld.ownerOf(sim, id).takeRecord(id);
                sim.accountant().unregister(sim.accountant().getLocationOfEntity(UUID.fromString(id)),
                                            UUID.fromString(id));
            }
            assertTrue(record(sim, placed.get(0)).position().distance(record(sim, placed.get(1)).position()) < 2 * NEAR - 1,
                       "it is still within a strike");
            chase(sim, placed.get(0), placed.get(1));
            assertEquals(0, sim.collapsesSucceeded());

            sim.tick();

            assertEquals(1, sim.catches());
            assertEquals(1, sim.collapsesSucceeded(), "the six left are under it");
            assertGone(sim, placed.get(1));
            var probe = sim.probe();
            assertTrue(probe.consistent(), "no entity lost or held twice: " + probe);
            assertEquals(6, probe.accountantTotal());
        }
    }

    /** 200 prey and 24 hunters in a world of 512: crowded enough that hunters take prey from the first ticks. */
    private static final PredatorPreyGridSimulation.Config CROWDED =
        new PredatorPreyGridSimulation.Config(42L, 512f, 2, 80, 0.05f, 40, 24, 60, 30, 10, 40, 1);

    private static void assertLedger(PredatorPreyGridSimulation sim) {
        var probe = sim.probe();
        assertTrue(probe.consistent(), "tick " + probe.tick() + ": " + probe);
        assertEquals(sim.initialEntities() + sim.births() - sim.catches() - sim.starved(), probe.accountantTotal(),
                     "tick " + probe.tick() + ": spawned and born, less taken and starved");
        int prey = 0, hunters = 0;
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                if (r.type() == EntityType.PREY) {
                    prey++;
                } else {
                    hunters++;
                }
            }
        }
        assertEquals(prey, sim.preyCount(), "tick " + probe.tick());
        assertEquals(hunters, sim.hunterCount(), "tick " + probe.tick());
    }

    @Test
    void theRunHoldsWhatItSpawnedLessWhatWasTakenOnEveryTick() {
        try (var sim = new PredatorPreyGridSimulation(CROWDED)) {
            assertEquals(224, sim.initialEntities());
            assertLedger(sim);
            for (int t = 1; t <= 600; t++) {
                sim.tick();
                assertLedger(sim);
            }
            assertTrue(sim.catches() >= 10, "hunters took prey: " + sim.catches());
            assertEquals(0, sim.movesRefusedNonFinite());
            assertEquals(0, sim.slackBeyondClearance());
            assertEquals(0, sim.advertsFromNonCandidates());
            assertEquals(0, sim.splitsFailed());
            assertEquals(0, sim.collapsesFailed());
            assertEquals(0, sim.entitiesUnrestored());
        }
    }

    /** 150 prey and 60 hunters in a world of 256: hunters take about one prey in four in 800 ticks. */
    private static final PredatorPreyGridSimulation.Config HUNTING =
        new PredatorPreyGridSimulation.Config(42L, 256f, 1, 150, 0.05f, 0, 60, 40, 16, 10, 20, 1);

    /** The grid run against one store (see {@link OracleHarness}) with prey being taken all the way through. */
    @Test
    void theGridTakesTheSamePreyAsOneStore() {
        var result = OracleHarness.compare("hunting", HUNTING, 800);

        assertTrue(result.catches() >= 30, "hunters took prey: " + result);
        assertTrue(result.splits() > 0 && result.collapses() > 0, "leaves split and collapsed: " + result);
        assertTrue(result.crossLeafObservations() > 10_000, "across leaf faces: " + result);
    }

    /**
     * Two hunters in two bubbles reach one prey on the same tick, which a run of its own accord never does (they keep
     * two body lengths apart): the grid and one store give it to the same one.
     */
    @Test
    void theGridAndOneStoreGiveAPreyReachedByTwoToTheSameHunter() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var face = GhostWorld.firstFace(sim);
            var prey = prey(sim, face.inB(1));
            var first = hunter(sim, face.inA(NEAR - 1), prey, new Vector3f());
            var second = hunter(sim, face.inB(1 + NEAR), prey, new Vector3f());
            assertNotEquals(GhostWorld.ownerOf(sim, first), GhostWorld.ownerOf(sim, second), "they are in two bubbles");

            var result = OracleHarness.compare("contested", sim, 40);

            assertEquals(1, result.catches(), result.toString());
            assertEquals(1, result.contestedStrikes(), result.toString());
        }
    }

    @Test
    void theStatusCarriesTheCountsOfTheRun() {
        try (var sim = new PredatorPreyGridSimulation(CROWDED)) {
            for (int t = 1; t <= 200; t++) {
                sim.tick();
            }
            assertTrue(sim.catches() > 0, "hunters took prey: " + sim.catches());

            var status = new PredatorPreyGridDemo.Status().build(sim);

            assertEquals((int) (200 + sim.preyBirths() - sim.catches()), status.get("prey"));
            assertEquals((int) (24 + sim.hunterBirths() - sim.starved()), status.get("hunters"));
            assertEquals(sim.catches(), status.get("catches"));
            assertEquals(sim.births(), status.get("births"));
            assertEquals(sim.starved(), status.get("starved"));
            assertTrue(sim.preyBirths() > 0, "young were born in the run: " + sim.preyBirths());
        }
    }

    @Test
    void huntersAreSpawnedWithFromHalfToAllOfAHuntersEnergyAndPreyWithNoneCounted() {
        try (var sim = new PredatorPreyGridSimulation(CROWDED)) {
            var energies = new java.util.HashSet<Integer>();
            int hunters = 0;
            for (var bubble : sim.grid().getAllBubbles()) {
                for (var r : bubble.getAllEntityRecords()) {
                    int energy = r.memory().energy();
                    if (r.type() == EntityType.PREY) {
                        assertEquals(BehaviourMemory.UNSET_ENERGY, energy);
                    } else {
                        hunters++;
                        energies.add(energy);
                        assertTrue(energy >= Ecology.FULL_ENERGY / 2 && energy <= Ecology.FULL_ENERGY,
                                   "half to all: " + energy);
                    }
                }
            }
            assertEquals(24, hunters);
            assertTrue(energies.size() > 12, "not all alike: " + energies);
        }
    }

    private static Map<String, String> state(PredatorPreyGridSimulation sim) {
        var state = new TreeMap<String, String>();
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                state.put(r.id(), r.position() + " " + r.velocity() + " " + r.memory());
            }
        }
        return state;
    }

    @Test
    void theSameSeedTakesTheSamePrey() {
        try (var first = new PredatorPreyGridSimulation(CROWDED);
             var second = new PredatorPreyGridSimulation(CROWDED)) {
            for (int t = 1; t <= 300; t++) {
                first.tick();
                second.tick();
            }
            assertTrue(first.catches() > 0, "hunters took prey: " + first.catches());
            assertEquals(first.catches(), second.catches());
            assertEquals(state(first), state(second));
        }
    }
}
