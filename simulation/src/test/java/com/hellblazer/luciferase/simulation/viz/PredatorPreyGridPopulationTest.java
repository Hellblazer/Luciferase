/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.behavior.Ecology;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.Offspring;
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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Luciferase-rfxk9: hunters starve and breed, prey breed, and the grid keeps its books: whichever bubble holds the
 * animal, whatever the order of the tick, and the same as one store would.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridPopulationTest {

    private static final float DT = PredatorPreyGridSimulation.TICK_MS / 1000f;

    private static String prey(PredatorPreyGridSimulation sim, Point3f at) {
        return GhostWorld.place(sim, at, EntityType.PREY, sim.behaviorFor(EntityType.PREY).sensingRadius(), new Vector3f());
    }

    private static String hunter(PredatorPreyGridSimulation sim, Point3f at, Vector3f velocity, BehaviourMemory memory) {
        var id = GhostWorld.place(sim, at, EntityType.PREDATOR,
                                  sim.behaviorFor(EntityType.PREDATOR).sensingRadius(), velocity);
        GhostWorld.ownerOf(sim, id).rememberBehaviour(id, memory);
        return id;
    }

    private static BehaviourMemory energy(int energy) {
        return new BehaviourMemory(null, 0, 0, 0, 0, energy);
    }

    private static BehaviourMemory after(String prey, int energy) {
        return new BehaviourMemory(prey, 1, 0, 0, 1, energy);
    }

    private static EntityRecord record(PredatorPreyGridSimulation sim, String id) {
        var owner = GhostWorld.ownerOf(sim, id);
        assertNotNull(owner, "held by a bubble: " + id);
        return owner.getAllEntityRecords().stream().filter(r -> r.id().equals(id)).findFirst().orElseThrow();
    }

    private static Map<String, EntityRecord> records(PredatorPreyGridSimulation sim) {
        var byId = new TreeMap<String, EntityRecord>();
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                assertNull(byId.put(r.id(), r), "one bubble holds it");
            }
        }
        return byId;
    }

    private static Point3f middle(PredatorPreyGridSimulation sim) {
        return GhostWorld.centroid(GhostWorld.leafKeys(sim).get(0));
    }

    private static Point3f off(Point3f from, float x) {
        return new Point3f(from.x + x, from.y, from.z);
    }

    @Test
    void aHunterWithNothingLeftStarves() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var hunter = hunter(sim, middle(sim), new Vector3f(), energy(1));

            sim.tick();

            assertEquals(1, sim.starved());
            assertEquals(0, sim.hunterCount());
            assertNull(GhostWorld.ownerOf(sim, hunter), "no bubble holds it");
            assertNull(sim.accountant().getLocationOfEntity(UUID.fromString(hunter)), "nor does the accountant");
            assertTrue(sim.probe().consistent());
        }
    }

    @Test
    void aHunterThatStrikesWithTheLastOfItsEnergyIsFedAndLives() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var prey = prey(sim, middle(sim));
            var hunter = hunter(sim, off(middle(sim), 8f), new Vector3f(), after(prey, 1));

            sim.tick();

            assertEquals(1, sim.catches());
            assertEquals(0, sim.starved());
            assertEquals(Ecology.DEFAULT.mealEnergy(), record(sim, hunter).memory().energy());
        }
    }

    @Test
    void aHunterThatLosesThePreyToAnotherWithNothingLeftStarves() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var prey = prey(sim, middle(sim));
            var first = hunter(sim, off(middle(sim), 8f), new Vector3f(), after(prey, 1));
            var second = hunter(sim, off(middle(sim), -8f), new Vector3f(), after(prey, 1));

            sim.tick();

            assertEquals(1, sim.catches());
            assertEquals(1, sim.contestedStrikes());
            assertEquals(1, sim.starved());
            assertNotNull(GhostWorld.ownerOf(sim, first));
            assertNull(GhostWorld.ownerOf(sim, second));
        }
    }

    /** A hunter whose prey another takes keeps its chase and takes up the next prey. */
    @Test
    void aHunterWhosePreyIsTakenChoosesAgain() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var taken = prey(sim, middle(sim));
            hunter(sim, off(middle(sim), 8f), new Vector3f(), after(taken, 500_000));
            var waiting = hunter(sim, off(middle(sim), -50f), new Vector3f(), after(taken, 500_000));
            var next = prey(sim, off(middle(sim), -90f));

            sim.tick();

            var memory = record(sim, waiting).memory();
            assertNull(memory.target(), "its prey is gone: " + memory);
            assertEquals(0, memory.recovery(), "it does not stop to draw breath");
            assertEquals(2, memory.chase());

            sim.tick();

            memory = record(sim, waiting).memory();
            assertEquals(next, memory.target(), "it takes up the next: " + memory);
            assertEquals(3, memory.chase(), "on the same chase");
        }
    }

    @Test
    void aWellFedHunterHasAYoungOneThatTakesHalfItsEnergy() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            int energy = 1_800_001;
            // Right by a face, so that its young one starts on the other side of it.
            var parent = hunter(sim, GhostWorld.firstFace(sim).inB(2), new Vector3f(), energy(energy));

            sim.tick();

            assertEquals(1, sim.hunterBirths());
            assertEquals(1, sim.births());
            assertEquals(2, sim.hunterCount());
            var mother = record(sim, parent);
            var born = Offspring.of(GhostWorld.EMPTY.seed(), 1L, parent, mother.position(), mother.velocity(),
                                    BehaviourMemory.UNSET_ENERGY, 0f, GhostWorld.EMPTY.worldSize());
            var child = record(sim, born.id());
            assertEquals(born.position(), child.position(), "beside its parent's new place");
            assertEquals(born.velocity(), child.velocity());
            assertEquals(mother.sensingRadius(), child.sensingRadius());
            int left = energy - Math.round(Ecology.DEFAULT.drain(DT) * Ecology.DEFAULT.torporDrain());
            assertEquals(left / 2, child.memory().energy());
            assertEquals(left - left / 2, mother.memory().energy());
            var owner = GhostWorld.leafAt(sim, child.position());
            assertNotEquals(GhostWorld.ownerOf(sim, parent), owner, "the two are in two leaves, or the next line says nothing");
            assertEquals(owner, GhostWorld.ownerOf(sim, born.id()), "in the leaf that owns its place");
            assertEquals(owner.id(), sim.accountant().getLocationOfEntity(UUID.fromString(born.id())));
        }
    }

    /** The parent's half is taken from its record where it now is, not where it was when the tick began. */
    @Test
    void aParentThatMovedToAnotherBubbleStillGivesItsYoungOneHalf() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var face = GhostWorld.firstFace(sim);
            var over = new Vector3f(face.normalIntoA());
            over.scale(-100f);
            int energy = 1_900_000;
            var parent = hunter(sim, face.inA(0.5), over, energy(energy));
            var from = GhostWorld.ownerOf(sim, parent);

            sim.tick();

            assertNotEquals(from, GhostWorld.ownerOf(sim, parent), "its move took it over the face");
            assertEquals(1, sim.hunterBirths());
            int left = energy - Math.round(Ecology.DEFAULT.drain(DT) * Ecology.DEFAULT.torporDrain());
            assertEquals(left - left / 2, record(sim, parent).memory().energy());
        }
    }

    /** Every prey with fewer than fifty near it has a young one on every tick. */
    private static final Ecology CERTAIN = new Ecology(150f, 0.5f, 800_000, 1_500_000, 2_000_000, 1_700_000, 0, 1f, 1_000_000);

    private static final PredatorPreyGridSimulation.Config EMPTY_BREEDING =
        new PredatorPreyGridSimulation.Config(1L, 512f, 0, 0, 0.05f, 0, 0, 100_000, 10, 10, 20, 1, CERTAIN);

    @Test
    void aPreyTakenHasNoYoungOneOnTheTickItIsTaken() {
        try (var sim = new PredatorPreyGridSimulation(EMPTY_BREEDING)) {
            var prey = prey(sim, middle(sim));
            hunter(sim, off(middle(sim), 8f), new Vector3f(), after(prey, 500_000));

            sim.tick();

            assertEquals(1, sim.catches());
            assertEquals(0, sim.births());
        }
        try (var sim = new PredatorPreyGridSimulation(EMPTY_BREEDING)) {
            prey(sim, middle(sim));
            sim.tick();
            assertEquals(1, sim.preyBirths(), "one not taken does");
            assertEquals(2, sim.preyCount());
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
    void oneWhoseMoveIsRefusedHasNoYoungOne() {
        try (var sim = new PredatorPreyGridSimulation(EMPTY_BREEDING)) {
            prey(sim, middle(sim));
            sim.bindBehavior(EntityType.PREY, new Unmovable(sim.behaviorFor(EntityType.PREY)));

            sim.tick();

            assertEquals(1, sim.movesRefusedNonFinite());
            assertEquals(0, sim.births());
            assertEquals(1, sim.preyCount());
            assertEquals(1, records(sim).size());
        }
    }

    /** As only a bug could: a record goes from its bubble after its entity has decided and before it moves. */
    @Test
    void oneWhoseRecordIsGoneWhenItIsToMoveIsNotCountedAndHasNoYoungOne() {
        try (var sim = new PredatorPreyGridSimulation(EMPTY_BREEDING)) {
            var gone = prey(sim, middle(sim));
            sim.setPhaseListener(new PredatorPreyGridSimulation.PhaseListener() {
                @Override
                public void finished(PredatorPreyGridSimulation.Phase phase) {
                    if (phase == PredatorPreyGridSimulation.Phase.REMOVE) {
                        var owner = GhostWorld.ownerOf(sim, gone);
                        owner.takeRecord(gone);
                        sim.accountant().unregister(owner.id(), UUID.fromString(gone));
                    }
                }
            });

            sim.tick();

            assertEquals(0, sim.births());
            assertEquals(0, sim.preyCount());
            assertTrue(records(sim).isEmpty());
        }
    }

    /**
     * An id held by two bubbles, one of them named by the accountant, and a hunter that takes it: whichever copy the
     * strike lands on, no copy is left to move, to have young or to be counted.
     */
    @Test
    void theOtherCopyOfATakenIdHasNoYoungOneAndIsNotCounted() {
        for (boolean otherLast : new boolean[] { true, false }) {
            try (var sim = new PredatorPreyGridSimulation(EMPTY_BREEDING)) {
                var face = GhostWorld.firstFace(sim);
                var prey = prey(sim, face.inA(4));
                var other = GhostWorld.leafAt(sim, face.inB(4));
                GhostWorld.placeWithId(other, prey, face.inB(4), EntityType.PREY,
                                       sim.behaviorFor(EntityType.PREY).sensingRadius(), new Vector3f());
                hunter(sim, face.inB(12), new Vector3f(), after(prey, 500_000));
                sim.setVisitOrder(Comparator.comparing(b -> b == other == otherLast ? 1 : 0));

                sim.tick();

                var what = otherLast ? "the planted copy decided last" : "the planted copy decided first";
                assertEquals(1, sim.catches(), what);
                assertEquals(0, sim.preyBirths(), what);
                assertEquals(0, sim.preyCount(), what);
                assertNull(GhostWorld.ownerOf(sim, prey), what);
                var probe = sim.probe();
                assertTrue(probe.consistent(), what + ": " + probe);
                assertEquals(1, probe.accountantTotal(), what);
            }
        }
    }

    @Test
    void aStarvedHuntersOtherCopyGoesWithIt() {
        for (boolean otherLast : new boolean[] { true, false }) {
            try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
                var face = GhostWorld.firstFace(sim);
                var hunter = hunter(sim, face.inA(4), new Vector3f(), energy(1));
                var other = GhostWorld.leafAt(sim, face.inB(4));
                GhostWorld.placeWithId(other, hunter, face.inB(4), EntityType.PREDATOR,
                                       sim.behaviorFor(EntityType.PREDATOR).sensingRadius(), new Vector3f());
                other.rememberBehaviour(hunter, energy(1));
                sim.setVisitOrder(Comparator.comparing(b -> b == other == otherLast ? 1 : 0));

                sim.tick();

                var what = otherLast ? "the planted copy decided last" : "the planted copy decided first";
                assertEquals(1, sim.starved(), what);
                assertEquals(0, sim.hunterCount(), what);
                assertNull(GhostWorld.ownerOf(sim, hunter), what);
                var probe = sim.probe();
                assertTrue(probe.consistent(), what + ": " + probe);
                assertEquals(0, probe.accountantTotal(), what);
            }
        }
    }

    /**
     * A second copy of the id that the accountant does not name is planted in another bubble and, decided last, is the
     * one taken: both copies go, and the accountant's entry with them.
     */
    @Test
    void takingOneCopyOfADuplicatedIdLeavesNeitherACopyNorAnEntry() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var face = GhostWorld.firstFace(sim);
            var prey = prey(sim, face.inA(4));
            var named = GhostWorld.ownerOf(sim, prey);
            var other = GhostWorld.leafAt(sim, face.inB(4));
            assertNotEquals(named, other);
            GhostWorld.placeWithId(other, prey, face.inB(4), EntityType.PREY,
                                   sim.behaviorFor(EntityType.PREY).sensingRadius(), new Vector3f());
            hunter(sim, face.inB(12), new Vector3f(), after(prey, 500_000));
            sim.setVisitOrder(Comparator.comparing(b -> b == other ? 1 : 0));

            sim.tick();

            assertEquals(1, sim.catches());
            assertNull(GhostWorld.ownerOf(sim, prey), "no copy is left");
            assertNull(sim.accountant().getLocationOfEntity(UUID.fromString(prey)));
            var probe = sim.probe();
            assertTrue(probe.consistent(), "nor an entry: " + probe);
            assertEquals(1, probe.accountantTotal());
        }
    }

    /**
     * Births and deaths by the hundred in a small world: a hunter uses up a full one's energy in 30 s and breeds on one
     * meal, and prey breed fast.
     */
    static final Ecology FAST = new Ecology(30f, 0.5f, 800_000, 1_000_000, 2_000_000, 1_000_000, 2, 0.004f, 30);

    static final PredatorPreyGridSimulation.Config LIVELY =
        new PredatorPreyGridSimulation.Config(5L, 256f, 2, 100, 0.05f, 60, 24, 60, 24, 10, 20, 1, FAST);

    @Test
    void theRunHoldsWhatItStartedWithAndBoreLessWhatWasTakenAndStarved() {
        try (var sim = new PredatorPreyGridSimulation(LIVELY)) {
            var before = records(sim).keySet();
            for (int t = 1; t <= 900; t++) {
                sim.tick();
                var held = records(sim);
                for (var r : held.values()) {
                    if (before.contains(r.id())) {
                        continue;
                    }
                    var owner = GhostWorld.leafAt(sim, r.position());
                    assertEquals(owner, GhostWorld.ownerOf(sim, r.id()), "tick " + t + ": born into the leaf of its place");
                    assertEquals(owner.id(), sim.accountant().getLocationOfEntity(UUID.fromString(r.id())),
                                 "tick " + t + ": and counted there");
                }
                before = held.keySet();
                long hunters = held.values().stream().filter(r -> r.type() == EntityType.PREDATOR).count();
                assertEquals(260 + sim.preyBirths() - sim.catches(), held.size() - hunters, "prey at tick " + t);
                assertEquals(24 + sim.hunterBirths() - sim.starved(), hunters, "hunters at tick " + t);
                assertEquals(held.size() - hunters, sim.preyCount(), "tick " + t);
                assertEquals(hunters, sim.hunterCount(), "tick " + t);
                var probe = sim.probe();
                assertTrue(probe.consistent(), "tick " + t + ": " + probe);
                assertEquals(held.size(), probe.accountantTotal(), "tick " + t);
                assertTrue(held.values().stream().noneMatch(r -> r.type() == EntityType.PREDATOR
                                                               && r.memory().energy() <= 0), "tick " + t);
            }
            assertTrue(sim.preyBirths() >= 50 && sim.hunterBirths() >= 5 && sim.starved() >= 5 && sim.catches() >= 20,
                       "the run shows all four: " + sim.preyBirths() + " " + sim.hunterBirths() + " " + sim.starved()
                       + " " + sim.catches());
            assertEquals(0, sim.movesRefusedNonFinite());
            assertEquals(0, sim.entitiesUnrestored());
            assertEquals(0, sim.slackBeyondClearance());
            assertEquals(0, sim.advertsFromNonCandidates());
            assertEquals(0, sim.splitsRefusedByClearance());
        }
    }

    @Test
    void theSameSeedGivesTheSameBirthsAndDeathsWhateverTheOrderOfTheTick() {
        try (var one = new PredatorPreyGridSimulation(LIVELY); var other = new PredatorPreyGridSimulation(LIVELY)) {
            other.setStoreOrderShuffle(99L);
            other.setVisitOrder(Comparator.comparing(com.hellblazer.luciferase.simulation.bubble.EnhancedBubble::id));
            other.setEntityOrder(Comparator.comparing(EntityRecord::id).reversed());
            for (int t = 1; t <= 400; t++) {
                one.tick();
                other.tick();
                assertEquals(snapshot(one), snapshot(other), "tick " + t);
            }
            assertTrue(one.births() > 0 && one.starved() > 0, one.births() + " born, " + one.starved() + " starved");
        }
    }

    private static List<String> snapshot(PredatorPreyGridSimulation sim) {
        var out = new ArrayList<String>();
        for (var r : records(sim).values()) {
            out.add(r.id() + r.position() + r.velocity() + r.memory());
        }
        return out;
    }

    /** {@link #LIVELY} with fewer prey and hunters that starve sooner, so that a short run sees every rule. */
    private static final PredatorPreyGridSimulation.Config BRISK = new PredatorPreyGridSimulation.Config(
        5L, 256f, 2, 60, 0.05f, 60, 24, 60, 24, 10, 20, 1,
        new Ecology(20f, 0.5f, 800_000, 1_000_000, 2_000_000, 1_000_000, 2, 0.004f, 30));

    /**
     * Kept short for the class's guard on a slow runner: 2.6 s on a laptop when run with its class, and a GitHub runner
     * is about six times slower. The run at full length is {@link PredatorPreyGridOracleLongTest}'s.
     */
    @Test
    void theGridBearsAndStarvesAsOneStoreDoes() {
        var result = OracleHarness.compare("births and starvation, 400 ticks", BRISK, 400);
        assertTrue(result.preyBirths() >= 50 && result.hunterBirths() >= 5 && result.starved() >= 5
                   && result.catches() >= 10 && result.splits() > 0, result.toString());
    }
}
