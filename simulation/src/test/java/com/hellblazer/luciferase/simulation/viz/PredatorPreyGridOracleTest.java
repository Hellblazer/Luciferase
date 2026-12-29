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
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 3c (Luciferase-rfxk9.8), test plan scenarios 2, 6 and 11: the grid run against the unpartitioned oracle of
 * {@link OracleHarness}, every tick, bit for bit, in the order sensed set, velocity, position. There is no tolerance in
 * the comparison; a difference fails the test and names the first tick, entity and values.
 * <p>
 * The runs here are the shortest that still pass through a split and a collapse, so that the default build runs them.
 * {@link PredatorPreyGridOracleLongTest} runs the full-length ones (700 ticks, the demo's 2,000 entities).
 * <p>
 * <b>What the oracle cannot see, and where it is covered.</b>
 * <ul>
 *   <li>It shares {@code Perception} with the grid, so a defect in the radius filter, the id order of results or the
 *       per-entity random stream is common to both runs: {@code PerceptionTest} covers them. The harness recomputes
 *       {@code nearest(6, R)} from the sensed set on its own, which covers that query.</li>
 *   <li>An entity at exactly R, a tie in distance at the {@code nearest(6)} cutoff and a hit on the world wall occur rarely or
 *       never in these runs (a reviewer counted 0 neighbours at exactly R and 0 cutoff ties in 113,800 decisions, and 2
 *       wall hits): {@code GhostRuleTest} (the tolerance at R), {@code PerceptionTest}, the harness's own
 *       {@code nearest} recomputation, and the wall test in {@code PredatorPreyGridSimulationTest} rest those.</li>
 *   <li>A grid that sends more ghosts than it needs changes the cost, not the results: a ghost beyond the radius is filtered
 *       out by the perception, so the oracle cannot see it. The exchange measurement reports the copies sent.</li>
 *   <li>A neighbour's sensing radius, content and time stamp are not compared: a ghost record carries zero for the radius and
 *       the time stamp, and the demo's behaviours read only a neighbour's id, position, velocity and type.</li>
 * </ul>
 * Two negative controls ({@link #aGridThatDecidesOneVelocityDifferentlyIsReportedAtThatTickAndEntity},
 * {@link #aGridWithoutGhostsIsReportedAsADifferentSensedSetOnTheFirstTick}) show the comparison does fail, and where.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridOracleTest {

    /** Scenario 2: the same seed on the oracle and on the grid; equal at every tick, through a split and a collapse. */
    @Test
    void theGridRunEqualsTheUnpartitionedRunThroughASplitAndACollapse() {
        var result = OracleHarness.compare("SMALL seed 7, 260 ticks", OracleHarness.small(7L, 1), 260);
        System.out.println("ORACLE " + result);
        OracleHarness.assertCoverage(result);
        assertTrue(result.firstCollapseTick() > result.firstSplitTick() && result.firstCollapseTick() < 260,
                   "the split came first and the collapse is inside the run: " + result);
    }

    /** The same with the bubbles sharing one index, as the demo runs, and no ghost sent. */
    @Test
    void theGridRunWithASharedIndexEqualsTheUnpartitionedRun() {
        try (var sim = new PredatorPreyGridSimulation(OracleHarness.small(7L, 1))) {
            var result = OracleHarness.compare("SMALL seed 7, shared index, 260 ticks", sim, 260);
            System.out.println("ORACLE " + result);
            OracleHarness.assertCoverage(result);
            assertEquals(0, result.ghostsSent());
        }
    }

    /** Two refinement levels: leaves of two sizes. */
    @Test
    void theGridRunEqualsTheUnpartitionedRunWithTwoRefinementLevels() {
        var result = OracleHarness.compare("SMALL L2 seed 11, 260 ticks", OracleHarness.small(11L, 2), 260);
        System.out.println("ORACLE " + result);
        OracleHarness.assertCoverage(result);
    }

    /** A world of 256 with 8 predators and 160 prey: denser than the demo, with leaves the clearance check only just allows. */
    @Test
    void theGridRunEqualsTheUnpartitionedRunInADenseWorldOf256() {
        var config = new PredatorPreyGridSimulation.Config(5L, 256f, 2, 60, 0.05f, 40, 8, 30, 12, 10, 20, 1);
        var result = OracleHarness.compare("256 world, 8 predators, 160 prey, 300 ticks", config, 300);
        System.out.println("ORACLE " + result);
        OracleHarness.assertCoverage(result);
    }

    /**
     * Scenario 6: a bubble splits, then its children collapse (forced by small thresholds and a short interval); on the
     * tick after each event every entity still senses what the oracle's does, across the new faces, and the
     * comparison holds on every tick.
     */
    @Test
    void aSplitThenACollapseLeavePerceptionAcrossTheNewFacesEqualToTheOracle() {
        var config = new PredatorPreyGridSimulation.Config(9L, 256f, 2, 40, 0.05f, 10, 4, 15, 8, 5, 10, 1);
        int ticks = 160;
        var result = OracleHarness.compare("forced split then collapse, 160 ticks", config, ticks);
        System.out.println("ORACLE " + result);
        assertTrue(result.splits() >= 1 && result.collapses() >= 1, "a split and a collapse: " + result);
        assertTrue(result.firstSplitTick() < result.firstCollapseTick(), "the split came before the collapse: " + result);
        assertTrue(result.firstCollapseTick() < ticks, "the collapse is inside the run: " + result);
        assertTrue(result.eventTicks().contains(result.firstSplitTick()) && result.eventTicks().contains(result.firstCollapseTick()),
                   "both events are leaf-set changes: " + result);
        OracleHarness.assertCoverage(result);
        // On the tick after each change of the leaf set, entities sensed across a face of a leaf that change created, and
        // that tick was compared with the oracle. (Cross-leaf sensing as such occurs on every tick: the six base leaves face
        // each other. This counts only sensing in which the sensing or the sensed entity's bubble is a new leaf.)
        int splitsChecked = 0, collapsesChecked = 0;
        for (var event : result.events()) {
            System.out.println("ORACLE event tick " + event.tick() + " " + event.kind() + ": " + event.crossLeafNextTick()
                               + " observations across the new leaves' faces on the next tick");
            if (event.tick() < ticks) {
                assertTrue(event.crossLeafNextTick() > 0, "the tick after the " + event.kind() + " at tick " + event.tick()
                                                         + " had perception across a face of a new leaf: " + event);
                if (event.kind().contains("split")) {
                    splitsChecked++;
                }
                if (event.kind().contains("collapse")) {
                    collapsesChecked++;
                }
            }
        }
        assertTrue(splitsChecked >= 1 && collapsesChecked >= 1,
                   "a split and a collapse were each followed by a compared tick: " + splitsChecked + ", " + collapsesChecked);
    }

    /** Negative control: one entity's velocity differs by one ulp on one tick on the grid side only; the comparison must say where. */
    @Test
    void aGridThatDecidesOneVelocityDifferentlyIsReportedAtThatTickAndEntity() {
        var config = OracleHarness.small(7L, 1);
        try (var sim = new PredatorPreyGridSimulation(config)) {
            var target = new TreeSet<String>();
            for (var bubble : sim.grid().getAllBubbles()) {
                // A predator; any entity would do.
                bubble.getAllEntityRecords().stream().filter(r -> r.type() == EntityType.PREDATOR).forEach(r -> target.add(r.id()));
            }
            var entity = target.first();
            long tick = 5;
            var failure = assertThrows(AssertionError.class, () -> OracleHarness.compare(
                "negative control", sim, 10, b -> new OneUlp(b, entity, tick), b -> b));
            var message = failure.getMessage();
            assertTrue(message.startsWith("tick " + tick + ", entity " + entity + ": velocity.x differs"),
                       "the failure names the tick, the entity and the first comparison to differ (velocity before position): " + message);
        }
    }

    /** Negative control: the grid runs without ghosts, the oracle senses everything; the sensed sets differ on tick 1. */
    @Test
    void aGridWithoutGhostsIsReportedAsADifferentSensedSetOnTheFirstTick() {
        try (var sim = new PredatorPreyGridSimulation(OracleHarness.small(7L, 1))) {
            sim.setSensing(PredatorPreyGridSimulation.Sensing.OWN_BUBBLE);
            var failure = assertThrows(AssertionError.class, () -> OracleHarness.compare("negative control", sim, 10));
            var message = failure.getMessage();
            assertTrue(message.startsWith("tick 1, entity ") && message.contains(": sensed set differs"),
                       "the failure names tick 1, an entity and the sensed set: " + message);
        }
    }

    /** Moves one entity's x velocity one float up on one tick, after the real behaviour decided it. */
    private static final class OneUlp implements EntityBehavior {
        private final EntityBehavior real;
        private final String entity;
        private final long tick;

        OneUlp(EntityBehavior real, String entity, long tick) {
            this.real = real;
            this.entity = entity;
            this.tick = tick;
        }

        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
            var v = real.computeVelocity(perception, velocity, deltaTime);
            if (perception.tick() == tick && perception.entityId().equals(entity)) {
                v.x = Math.nextUp(v.x);
            }
            return v;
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

    /** Entities that move 10 times faster than the demo's: they cross several leaves in a few ticks, and still equal the oracle. */
    @Test
    void entitiesMovingTenTimesFasterThanTheDemosStillEqualTheOracle() {
        var config = new PredatorPreyGridSimulation.Config(2L, 256f, 2, 60, 0.05f, 40, 8, 30, 20, 10, 20, 1);
        float k = 10f;
        var fastest = new float[1];
        try (var sim = GhostWorld.exchanging(config)) {
            var demoMax = Math.max(sim.behaviorFor(EntityType.PREY).getMaxSpeed(), sim.behaviorFor(EntityType.PREDATOR).getMaxSpeed());
            var result = OracleHarness.compare("256 world, speeds x10, 250 ticks", sim, 250, b -> new Faster(b, k, fastest));
            System.out.println("ORACLE " + result + " fastest speed " + fastest[0] + " (the demo's behaviours cap at " + demoMax + ")");
            assertTrue(fastest[0] > 5 * demoMax, "entities moved much faster than the demo's: " + fastest[0] + " against " + demoMax);
            assertTrue(result.splits() > 0 && result.collapses() > 0, "a split and a collapse: " + result);
            assertTrue(result.crossLeafObservations() > 1000, "perception across leaf faces: " + result);
        }
    }

    /** Scales the velocity a behaviour computes; stateless but for the largest speed seen, which a test reads. */
    private static final class Faster implements EntityBehavior {
        private final EntityBehavior real;
        private final float factor;
        private final float[] fastest;

        Faster(EntityBehavior real, float factor, float[] fastest) {
            this.real = real;
            this.factor = factor;
            this.fastest = fastest;
        }

        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
            var v = real.computeVelocity(perception, velocity, deltaTime);
            v.scale(factor);
            fastest[0] = Math.max(fastest[0], v.length());
            return v;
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
            return real.getMaxSpeed() * factor;
        }
    }

    /**
     * A nonzero leaf slack in a real run. A run that only moves entities by the demo's rules never has one (every owner
     * is the leaf containing the entity). This run puts it there: at the end of every tick, up to 12 entities that lie
     * within 9 units of another leaf are moved, with their records, into that leaf's bubble, so on the next tick a bubble
     * holds an entity outside its leaf: the state a split's nearest-child fallback gives. The adverts then carry the
     * slack, the ghost rule widens by it, and the grid run still equals the oracle, which does not know which bubble holds what.
     */
    @Test
    void entitiesHeldByABubbleWhoseLeafDoesNotContainThemStillEqualTheOracle() {
        var config = new PredatorPreyGridSimulation.Config(3L, 512f, 2, 80, 0.05f, 20, 6, 100_000, 10, 10, 20, 1);
        try (var sim = GhostWorld.exchanging(config)) {
            var misplaced = new int[1];
            sim.setTickHook(() -> misplaced[0] += misplaceEntitiesNearFaces(sim, 12));
            var result = OracleHarness.compare("entities outside their leaf, 120 ticks", sim, 120);
            System.out.println("ORACLE " + result + " misplaced " + misplaced[0]);
            assertTrue(misplaced[0] >= 120, "entities were put in a bubble that does not contain them: " + misplaced[0]);
            assertTrue(result.maxLeafSlack() > 0.0, "an advert carried a leaf slack: " + result);
            assertEquals(0L, result.slackBeyondClearance(), "the slack stays below the clearance: " + result);
            assertTrue(result.crossLeafObservations() > 1000, "perception across leaf faces: " + result);
        }
    }

    /** Moves up to {@code limit} entities that lie within 9 units of another leaf into that leaf's bubble; returns how many. */
    private static int misplaceEntitiesNearFaces(PredatorPreyGridSimulation sim, int limit) {
        int moved = 0;
        var grid = sim.grid();
        var records = new TreeMap<String, com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord>();
        var owners = new java.util.HashMap<String, com.hellblazer.luciferase.simulation.bubble.EnhancedBubble>();
        for (var bubble : grid.getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                records.put(r.id(), r);
                owners.put(r.id(), bubble);
            }
        }
        float[][] probes = {{9, 0, 0}, {-9, 0, 0}, {0, 9, 0}, {0, -9, 0}, {0, 0, 9}, {0, 0, -9}};
        for (var r : records.values()) {
            if (moved == limit) {
                break;
            }
            var from = owners.get(r.id());
            for (var d : probes) {
                var q = new Point3f(r.position().x + d[0], r.position().y + d[1], r.position().z + d[2]);
                if (q.x < 0 || q.y < 0 || q.z < 0 || q.x >= sim.config().worldSize() || q.y >= sim.config().worldSize()
                    || q.z >= sim.config().worldSize()) {
                    continue;
                }
                var key = grid.resolveLeafKey(grid.getSpatialIndex(), q);
                var to = key == null ? null : grid.getBubble(key);
                if (to != null && !to.id().equals(from.id())) {
                    assertTrue(sim.accountant().moveBetweenBubbles(UUID.fromString(r.id()), from.id(), to.id()), "the accountant moved " + r.id());
                    to.putRecord(from.takeRecord(r.id()));
                    moved++;
                    break;
                }
            }
        }
        return moved;
    }

    /**
     * A world below 256: the demo's radii (R_max 45) allow a world of 128, whose six leaves have clearance 73.9 and whose
     * children (36.9) would not clear R_max, so no leaf can split. Every leaf then holds ghosts of every other, and the
     * run still equals the oracle. A world of 64 is refused, with both numbers in the message.
     */
    @Test
    void aWorldOf128RunsWithoutSplitsAndEqualsTheOracleAndAWorldOf64IsRefused() {
        var config = new PredatorPreyGridSimulation.Config(3L, 128f, 2, 40, 0.05f, 20, 4, 20, 8, 10, 20, 1);
        try (var sim = new PredatorPreyGridSimulation(config)) {
            var result = OracleHarness.compare("world 128, 200 ticks", sim, 200);
            System.out.println("ORACLE " + result + " refused by clearance " + sim.splitsRefusedByClearance());
            assertEquals(0, result.splits(), "no leaf of a world of 128 can split: " + result);
            assertTrue(sim.splitsRefusedByClearance() > 0, "the topology check wanted to split and the clearance refused it");
            assertEquals(6, sim.grid().getBubbleCount());
            assertTrue(result.crossLeafObservations() > 1000, "perception across leaf faces: " + result);
        }
        var refusal = assertThrows(IllegalArgumentException.class,
                                   () -> new PredatorPreyGridSimulation(new PredatorPreyGridSimulation.Config(3L, 64f, 2, 40, 0.05f, 20, 4, 20, 8, 10, 20, 1)));
        assertTrue(refusal.getMessage().contains("45.0") && refusal.getMessage().contains("36.95"),
                   "the message names R_max and the clearance: " + refusal.getMessage());
    }

    /**
     * Scenario 11: the same seed twice on the grid gives equal entities and an equal topology history, compared by tick
     * and leaf key, not by bubble id (those are random). A different seed differs, so the comparison is not vacuous.
     */
    @Test
    void theSameSeedTwiceOnTheGridGivesEqualEntitiesAndTopologyHistory() {
        int ticks = 260;
        try (var a = new PredatorPreyGridSimulation(OracleHarness.small(7L, 1));
             var b = new PredatorPreyGridSimulation(OracleHarness.small(7L, 1));
             var other = new PredatorPreyGridSimulation(OracleHarness.small(8L, 1))) {
            TreeSet<String> previousLeaves = leafKeys(a);
            long changes = 0;
            boolean otherDiffers = false;
            for (int t = 1; t <= ticks; t++) {
                a.tick();
                b.tick();
                other.tick();
                var leavesA = leafKeys(a);
                assertEquals(leavesA, leafKeys(b), "tick " + t + ": the leaf sets are equal");
                if (!leavesA.equals(previousLeaves)) {
                    changes++;
                    previousLeaves = leavesA;
                }
                var stateA = stateByLeafKey(a);
                assertEquals(stateA.keySet(), stateByLeafKey(b).keySet(), "tick " + t + ": the same entities");
                var stateB = stateByLeafKey(b);
                for (var entry : stateA.entrySet()) {
                    assertEquals(entry.getValue(), stateB.get(entry.getKey()), "tick " + t + ", entity " + entry.getKey()
                                                                                + ": leaf key, position and velocity");
                }
                assertEquals(a.splitsSucceeded(), b.splitsSucceeded(), "tick " + t + ": splits");
                assertEquals(a.collapsesSucceeded(), b.collapsesSucceeded(), "tick " + t + ": collapses");
                otherDiffers |= !stateA.equals(stateByLeafKey(other));
            }
            assertTrue(changes >= 2, "the leaf set changed: " + changes);
            assertTrue(a.splitsSucceeded() > 0 && a.collapsesSucceeded() > 0, "a split and a collapse");
            assertTrue(otherDiffers, "a different seed gives different entities");
        }
    }

    private static TreeSet<String> leafKeys(PredatorPreyGridSimulation sim) {
        var keys = new TreeSet<String>();
        for (var key : sim.grid().getBubblesWithKeys().keySet()) {
            keys.add(keyText(key));
        }
        return keys;
    }

    private static String keyText(TetreeKey<?> key) {
        return key.getLevel() + ":" + key.getHighBits() + ":" + key.getLowBits();
    }

    /** Entity id to its leaf key and its position and velocity as bits. */
    private static Map<String, String> stateByLeafKey(PredatorPreyGridSimulation sim) {
        var state = new TreeMap<String, String>();
        for (var entry : sim.grid().getBubblesWithKeys().entrySet()) {
            for (var r : entry.getValue().getAllEntityRecords()) {
                var bits = new ArrayList<Integer>();
                for (int bit : OracleHarness.bitsOf(r.position(), r.velocity())) {
                    bits.add(bit);
                }
                state.put(r.id(), keyText(entry.getKey()) + " " + bits);
            }
        }
        return state;
    }
}
