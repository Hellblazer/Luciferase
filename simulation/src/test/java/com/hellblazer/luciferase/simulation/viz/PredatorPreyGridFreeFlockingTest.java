/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.behavior.DemoScale;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.behavior.PreyBehavior;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 6b (Luciferase-rfxk9.12): the demo's prey flock freely. They spawn in loose groups around seeded
 * centres, and nothing in the simulation pulls them toward a fixed point.
 * <p>
 * The pull test ({@link #aLonePreyIsMovedByItsBehaviourAndNothingElse}) shows that the simulation adds nothing to the
 * velocity the behaviour returns: a lone prey senses nothing, so what the behaviour returns depends on the prey's own
 * state and its seeded meander alone, and any force the simulation added after the behaviour would make the two differ.
 * What it does not show is a pull that depends on other entities, or one that acts only near a wall; those are covered by the bit-for-bit
 * comparison with the unpartitioned oracle in {@link PredatorPreyGridOracleTest}, which computes the integration itself.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridFreeFlockingTest {

    private static final float SPREAD = 0.05f;

    private static PredatorPreyGridSimulation.Config groups(long seed, float world, int groups, int perGroup, float spread,
                                                            int scattered, int predators) {
        return new PredatorPreyGridSimulation.Config(seed, world, groups, perGroup, spread, scattered, predators, 1_000_000, 10, 20, 20,
                                                     1);
    }

    // -----------------------------------------------------------------------------------------
    // Validation of the spawn parameters
    // -----------------------------------------------------------------------------------------

    @Test
    void groupCountMustBeBetweenZeroAndTheLimit() {
        for (int refused : new int[] { -1, PredatorPreyGridSimulation.Config.MAX_GROUPS + 1, Integer.MIN_VALUE }) {
            var e = assertThrows(IllegalArgumentException.class, () -> groups(1L, 512f, refused, 10, SPREAD, 0, 0),
                                 "groupCount " + refused + " must be refused");
            assertTrue(e.getMessage().contains("groupCount") && e.getMessage().contains(Integer.toString(refused)),
                       "the message names the field and the value: " + e.getMessage());
        }
        assertEquals(0, groups(1L, 512f, 0, 10, SPREAD, 5, 0).groupCount(), "no groups: every prey is scattered");
        assertEquals(PredatorPreyGridSimulation.Config.MAX_GROUPS,
                     groups(1L, 512f, PredatorPreyGridSimulation.Config.MAX_GROUPS, 1, SPREAD, 0, 0).groupCount());
    }

    @Test
    void preyPerGroupAndTheOtherCountsMayNotBeNegative() {
        var e = assertThrows(IllegalArgumentException.class, () -> groups(1L, 512f, 2, -1, SPREAD, 0, 0));
        assertTrue(e.getMessage().contains("preyPerGroup") && e.getMessage().contains("-1"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> groups(1L, 512f, 2, 5, SPREAD, -3, 0));
        assertTrue(e.getMessage().contains("scatteredPrey") && e.getMessage().contains("-3"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> groups(1L, 512f, 2, 5, SPREAD, 0, -2));
        assertTrue(e.getMessage().contains("predators") && e.getMessage().contains("-2"), e.getMessage());
    }

    @Test
    void groupSpreadMustBeAFractionOfTheWorldEdgeInsideTheLimit() {
        for (float refused : new float[] { 0f, -0.01f, Float.NaN, Float.POSITIVE_INFINITY,
                                           Math.nextUp(PredatorPreyGridSimulation.Config.MAX_GROUP_SPREAD), 1f }) {
            var e = assertThrows(IllegalArgumentException.class, () -> groups(1L, 512f, 2, 10, refused, 0, 0),
                                 "groupSpread " + refused + " must be refused");
            assertTrue(e.getMessage().contains("groupSpread") && e.getMessage().contains(Float.toString(refused)),
                       "the message names the field and the value: " + e.getMessage());
        }
        assertEquals(PredatorPreyGridSimulation.Config.MAX_GROUP_SPREAD,
                     groups(1L, 512f, 2, 10, PredatorPreyGridSimulation.Config.MAX_GROUP_SPREAD, 0, 0).groupSpread());
        assertEquals(0.001f, groups(1L, 512f, 2, 10, 0.001f, 0, 0).groupSpread());
    }

    /** The pair of thresholds that no property reaches in a direct construction: the collapse threshold must be below the split threshold. */
    @Test
    void collapseThresholdMustBeBelowSplitThreshold() {
        for (int[] pair : new int[][] { { 10, 10 }, { 10, 11 }, { 1, 1_000_000 } }) {
            var e = assertThrows(IllegalArgumentException.class,
                                 () -> new PredatorPreyGridSimulation.Config(1L, 512f, 2, 5, SPREAD, 0, 0, pair[0], pair[1], 20, 20, 1),
                                 "split " + pair[0] + " collapse " + pair[1] + " must be refused");
            assertTrue(e.getMessage().contains("collapseThreshold") && e.getMessage().contains("splitThreshold"), e.getMessage());
        }
        assertEquals(9, new PredatorPreyGridSimulation.Config(1L, 512f, 2, 5, SPREAD, 0, 0, 10, 9, 20, 20, 1).collapseThreshold(),
                     "one below is accepted");
    }

    /** Prey and predators are bounded so that an absurd count is refused and never attempted; the prey bound counts grouped and scattered together. */
    @Test
    void preyAndPredatorCountsHaveAnUpperBound() {
        int maxPrey = PredatorPreyGridSimulation.Config.MAX_PREY;
        int maxPredators = PredatorPreyGridSimulation.Config.MAX_PREDATORS;
        assertEquals(maxPrey, groups(1L, 512f, 0, 0, SPREAD, maxPrey, 0).scatteredPrey(), "the bound itself is accepted");
        assertEquals(maxPredators, groups(1L, 512f, 0, 0, SPREAD, 0, maxPredators).predators());
        var e = assertThrows(IllegalArgumentException.class, () -> groups(1L, 512f, 0, 0, SPREAD, maxPrey + 1, 0));
        assertTrue(e.getMessage().contains("prey") && e.getMessage().contains(Integer.toString(maxPrey + 1)), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> groups(1L, 512f, 0, 0, SPREAD, Integer.MAX_VALUE, 0));
        assertTrue(e.getMessage().contains(Integer.toString(Integer.MAX_VALUE)), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> groups(1L, 512f, 64, Integer.MAX_VALUE, SPREAD, 0, 0),
                         "64 * Integer.MAX_VALUE overflows an int and must still be refused");
        assertTrue(e.getMessage().contains("prey"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> groups(1L, 512f, 2, maxPrey / 2, SPREAD, 1, 0),
                         "grouped and scattered prey count together");
        assertTrue(e.getMessage().contains(Integer.toString(maxPrey + 1)), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> groups(1L, 512f, 0, 0, SPREAD, 0, maxPredators + 1));
        assertTrue(e.getMessage().contains("predators") && e.getMessage().contains(Integer.toString(maxPredators + 1)), e.getMessage());
    }

    /** With no groups the spread is never read, so any value is accepted, and the run is the same as with a valid one. */
    @Test
    void groupSpreadIsIgnoredWhenThereAreNoGroups() {
        for (float spread : new float[] { 0f, -1f, Float.NaN, 5f }) {
            var config = groups(9L, 512f, 0, 0, spread, 30, 4);
            try (var sim = new PredatorPreyGridSimulation(config); var valid = new PredatorPreyGridSimulation(groups(9L, 512f, 0, 0, SPREAD, 30, 4))) {
                assertEquals(34, sim.probe().accountantTotal());
                assertEquals(positions(valid), positions(sim), "the spread does not change a run with no groups: " + spread);
            }
        }
    }

    private static List<Point3f> positions(PredatorPreyGridSimulation sim) {
        var all = new java.util.ArrayList<Point3f>();
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var record : bubble.getAllEntityRecords()) {
                all.add(new Point3f(record.position()));
            }
        }
        all.sort(java.util.Comparator.<Point3f>comparingDouble(q -> q.x).thenComparingDouble(q -> q.y).thenComparingDouble(q -> q.z));
        return all;
    }

    /**
     * The R_max the simulation reports is the one the demo's clearance rules are written against: the hunters' radius,
     * half the clearance of the smallest leaf the world allows, up to the demo's 147 and down to 45.
     */
    @Test
    void theSimulationReportsTheDemosRMax() {
        try (var sim = new PredatorPreyGridSimulation(groups(1L, 512f, 1, 5, SPREAD, 0, 1))) {
            assertEquals(73.9f, sim.maxSensingRadius(), 0.01f, "half of a clearance of 147.8");
        }
        try (var sim = new PredatorPreyGridSimulation(groups(1L, 1024f, 1, 5, SPREAD, 0, 1))) {
            assertEquals(DemoScale.HUNTER_SENSING, sim.maxSensingRadius(), "clearance 295.6 in the demo's world");
            assertEquals(45f, sim.snapshotCellSide(), "and the index keeps cubes the size of the near radius");
        }
        assertEquals(73.9f, PredatorPreyGridSimulation.hunterSensingRadius(1024f, 2), 0.01f, "split twice it has 147.8");
        assertEquals(52.79f, PredatorPreyGridSimulation.preySensingRadius(1024f, 2), 0.01f, "and the prey their share");
        assertEquals(DemoScale.HUNTER_SENSING, PredatorPreyGridSimulation.hunterSensingRadius(2048f, 2));
        assertEquals(45f, PredatorPreyGridSimulation.hunterSensingRadius(128f, 1), "as before in a small world");
        // A clearance of 294 is where the radius stops growing: there is no step there, nor anywhere.
        float below = PredatorPreyGridSimulation.hunterSensingRadius(1018f, 1);
        assertEquals(DemoScale.HUNTER_SENSING, below, 0.2f, "just under the widest");
        assertTrue(below < DemoScale.HUNTER_SENSING, "but under it: " + below);
        assertEquals(DemoScale.HUNTER_SENSING, PredatorPreyGridSimulation.hunterSensingRadius(1019f, 1), "just over");
        assertEquals(DemoScale.PREY_SENSING, PredatorPreyGridSimulation.preySensingRadius(1018f, 1), 0.2f);
        float last = 0, lastPrey = 0;
        for (float world = 128f; world <= 2048f; world += 1f) {
            float hunter = PredatorPreyGridSimulation.hunterSensingRadius(world, 1);
            float prey = PredatorPreyGridSimulation.preySensingRadius(world, 1);
            assertTrue(last == 0 || hunter >= last && hunter - last < 0.2f, world + ": " + last + " to " + hunter);
            assertTrue(lastPrey == 0 || prey >= lastPrey && prey - lastPrey < 0.2f, world + ": " + prey);
            last = hunter;
            lastPrey = prey;
        }
        assertFalse(PredatorPreyGridSimulation.cellsCanSplit(128f, 1), "at 128 the child's clearance is 36.9, under R_max");
        assertTrue(PredatorPreyGridSimulation.cellsCanSplit(256f, 1), "at 256 it is 73.9");
    }

    // -----------------------------------------------------------------------------------------
    // Spawn in loose groups
    // -----------------------------------------------------------------------------------------

    /** Centres are inside the world and clear of the walls by 3 spread and by the zone a prey turns away in; same seed, same centres. */
    @Test
    void groupCentresAreSeededInsideTheWorldAndClearOfTheWalls() {
        for (float world : new float[] { 256f, 512f, 1024f }) {
            for (float spread : new float[] { 0.01f, SPREAD, PredatorPreyGridSimulation.Config.MAX_GROUP_SPREAD }) {
                var config = groups(7L, world, 12, 5, spread, 0, 0);
                List<Point3f> centres;
                float clear;
                try (var sim = new PredatorPreyGridSimulation(config)) {
                    centres = sim.groupCentres();
                    clear = Math.max(3 * spread * world, sim.groupWallClearance());
                    // The margin of 80 (a fifth of a narrow world) and 0.75 s of cruise: the prey's wall zone.
                    assertEquals(Math.min(80f, 0.2f * world) + 0.75f * DemoScale.PREY_CRUISE, sim.groupWallClearance(), 1e-3f);
                }
                assertEquals(12, centres.size());
                for (var c : centres) {
                    for (float v : new float[] { c.x, c.y, c.z }) {
                        assertTrue(v >= clear && v <= world - clear,
                                   "centre " + c + " is closer than " + clear + " to a wall of a world of " + world);
                    }
                }
                try (var again = new PredatorPreyGridSimulation(config)) {
                    assertEquals(centres, again.groupCentres(), "same seed, same centres");
                }
                try (var other = new PredatorPreyGridSimulation(groups(8L, world, 12, 5, spread, 0, 0))) {
                    assertNotEquals(centres, other.groupCentres(), "another seed, other centres");
                }
            }
        }
    }

    /** Members scatter around their own centre with the configured spread, scaled to the world, and every one is inside the world. */
    @Test
    void groupMembersScatterAroundTheirCentreWithTheConfiguredSpread() {
        for (float world : new float[] { 256f, 512f, 1024f }) {
            var config = groups(7L, world, 1, 600, SPREAD, 0, 0);
            try (var sim = new PredatorPreyGridSimulation(config)) {
                var centre = sim.groupCentres().get(0);
                double sx = 0, sy = 0, sz = 0, sq = 0;
                int n = 0;
                for (var bubble : sim.grid().getAllBubbles()) {
                    for (var record : bubble.getAllEntityRecords()) {
                        var p = record.position();
                        assertEquals(EntityType.PREY, record.type());
                        assertTrue(p.x > 0 && p.x < world && p.y > 0 && p.y < world && p.z > 0 && p.z < world, "inside the world: " + p);
                        sx += p.x;
                        sy += p.y;
                        sz += p.z;
                        sq += (p.x - centre.x) * (p.x - centre.x) + (p.y - centre.y) * (p.y - centre.y)
                        + (p.z - centre.z) * (p.z - centre.z);
                        n++;
                    }
                }
                assertEquals(600, n);
                float sigma = SPREAD * world;
                // The mean of 600 draws is within 0.2 sigma of the centre (its standard error is 0.04 sigma), and the root mean square
                // distance in three axes is sigma times the square root of 3 (3 sigma clear of the wall means no clamping).
                assertEquals(centre.x, sx / n, 0.2 * sigma, "mean x in a world of " + world);
                assertEquals(centre.y, sy / n, 0.2 * sigma, "mean y in a world of " + world);
                assertEquals(centre.z, sz / n, 0.2 * sigma, "mean z in a world of " + world);
                assertEquals(Math.sqrt(3) * sigma, Math.sqrt(sq / n), 0.1 * Math.sqrt(3) * sigma, "spread in a world of " + world);
            }
        }
    }

    /**
     * The widest spread, the most members and a small world: a group's cloud reaches past the walls and is clamped back to the spawn
     * margin (2 percent of the edge), so every spawn point is inside it and the construction finds an owner for each.
     */
    @Test
    void membersOfTheWidestGroupsInASmallWorldStayInsideTheSpawnMargin() {
        float world = 256f;
        float margin = 2.0f * (world / 100f);
        int perGroup = 120;
        int clamped = 0;
        for (long seed : new long[] { 1L, 2L, 3L, 42L, 1234L }) {
            var config = groups(seed, world, PredatorPreyGridSimulation.Config.MAX_GROUPS, perGroup,
                                PredatorPreyGridSimulation.Config.MAX_GROUP_SPREAD, 0, 0);
            try (var sim = new PredatorPreyGridSimulation(config)) {
                assertEquals(PredatorPreyGridSimulation.Config.MAX_GROUPS * perGroup, sim.probe().accountantTotal());
                for (var p : positions(sim)) {
                    for (float v : new float[] { p.x, p.y, p.z }) {
                        assertTrue(v >= margin && v <= world - margin, "spawn point " + p + " is outside the margin " + margin);
                        if (v == margin || v == world - margin) {
                            clamped++;
                        }
                    }
                }
            }
        }
        assertTrue(clamped > 0, "the case reaches the clamp (otherwise it tests nothing): " + clamped + " coordinates were clamped");
    }

    /**
     * Consecutive seeds give unrelated group centres. A bare {@code new Random(seed)} puts the first {@code nextFloat} of seeds 1, 2, 3
     * nearly at one value, so the first centres of seeds 1..12 would all sit at about one x; with the mixer, twelve independent uniform
     * draws spread over the centre range: their range exceeds half of it on every axis (the chance of independent draws failing that
     * is 0.3 percent, and this run is deterministic).
     */
    @Test
    void consecutiveSeedsPutTheirFirstGroupsAtUnrelatedCentres() {
        float world = 1024f;
        float clear = Math.max(3 * SPREAD * world, 80f + 0.75f * DemoScale.PREY_CRUISE);
        float span = world - 2 * clear;
        float[] lo = { Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE };
        float[] hi = { -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE };
        for (long seed = 1; seed <= 12; seed++) {
            try (var sim = new PredatorPreyGridSimulation(groups(seed, world, 1, 1, SPREAD, 0, 0))) {
                var c = sim.groupCentres().get(0);
                float[] v = { c.x, c.y, c.z };
                for (int axis = 0; axis < 3; axis++) {
                    lo[axis] = Math.min(lo[axis], v[axis]);
                    hi[axis] = Math.max(hi[axis], v[axis]);
                }
            }
        }
        for (int axis = 0; axis < 3; axis++) {
            assertTrue(hi[axis] - lo[axis] > 0.5f * span,
                       "axis " + axis + ": the first centres of seeds 1..12 lie within " + (hi[axis] - lo[axis]) + " of each other, under half of " + span);
        }
    }

    /** Groups, scattered prey and predators are all spawned, once each; groups of different centres are apart. */
    @Test
    void everyEntityIsSpawnedOnceAndPredatorsAreNotInGroups() {
        var config = groups(3L, 512f, 3, 40, SPREAD, 17, 6);
        try (var sim = new PredatorPreyGridSimulation(config)) {
            assertEquals(3 * 40 + 17 + 6, sim.probe().accountantTotal());
            assertTrue(sim.probe().consistent());
            int prey = 0, predators = 0;
            for (var bubble : sim.grid().getAllBubbles()) {
                for (var record : bubble.getAllEntityRecords()) {
                    if (record.type() == EntityType.PREY) {
                        prey++;
                    } else {
                        predators++;
                    }
                }
            }
            assertEquals(3 * 40 + 17, prey);
            assertEquals(6, predators);
        }
    }

    // -----------------------------------------------------------------------------------------
    // No waypoint pull
    // -----------------------------------------------------------------------------------------

    /**
     * One prey and nothing else, in a world of 1024, away from every wall for the whole run: it senses nothing, so the
     * behaviour only wanders: it meanders gently about its heading and works up to its cruising speed. The
     * velocity after each tick is compared, bit for bit, with what a separate {@link PreyBehavior} with the demo's parameters returns for a
     * prey that senses nothing. A force added by the simulation after the behaviour, toward a waypoint or anywhere, makes the two differ.
     */
    @Test
    void aLonePreyIsMovedByItsBehaviourAndNothingElse() {
        var config = groups(5L, 1024f, 1, 1, SPREAD, 0, 0);
        try (var sim = new PredatorPreyGridSimulation(config)) {
            var record = sim.grid().getAllBubbles().stream().flatMap(b -> b.getAllEntityRecords().stream()).findFirst().orElseThrow();
            var id = record.id();
            var position = new Point3f(record.position());
            var velocity = new Vector3f(record.velocity());
            // The demo's prey behaviour (PredatorPreyGridSimulation's constructor), written out again.
            var world = new WorldBounds(0f, 1024f);
            var behaviour = new PreyBehavior(PredatorPreyGridSimulation.preySensingRadius(1024f, 1) / 1.2f, DemoScale.PREY_CRUISE,
                                             DemoScale.PREY_BURST, DemoScale.PREY_THRUST, 1.0f, 1.0f, 1.0f, 1.0f, world,
                                             new Random(config.seed() + 1));
            float dt = PredatorPreyGridSimulation.TICK_MS / 1000.0f;
            Perception.Source nothing = (centre, radius) -> List.of();
            float travelled = 0;
            for (int t = 1; t <= 100; t++) {
                sim.tick();
                var expected = behaviour.computeVelocity(Perception.of(nothing, id, position, record.sensingRadius(), sim.currentTick(),
                                                                       config.seed()), new Vector3f(velocity), dt);
                position = new Point3f(position.x + expected.x * dt, position.y + expected.y * dt, position.z + expected.z * dt);
                velocity = expected;
                var now = sim.grid().getAllBubbles().stream().flatMap(b -> b.getAllEntityRecords().stream()).findFirst().orElseThrow();
                assertEquals(expected, now.velocity(), "velocity at tick " + t);
                assertEquals(position, now.position(), "position at tick " + t);
                travelled += expected.length() * dt;
            }
            // 100 ticks at about a cruise is about 160 units; the prey never reached a wall, so nothing put it back.
            assertTrue(travelled < 1.05f * 5 * DemoScale.PREY_CRUISE, "travelled " + travelled);
            for (float v : new float[] { position.x, position.y, position.z }) {
                assertTrue(v > 1f && v < 1023f, "the prey stayed clear of the walls: " + position);
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Determinism
    // -----------------------------------------------------------------------------------------

    /** Two runs of a grouped configuration: the same centres, the same entities, bit-equal positions and velocities after 150 ticks. */
    @Test
    void sameSeedGivesTheSameGroupedRun() {
        var config = groups(9L, 512f, 3, 60, SPREAD, 30, 6);
        try (var a = new PredatorPreyGridSimulation(config); var b = new PredatorPreyGridSimulation(config)) {
            assertEquals(a.groupCentres(), b.groupCentres());
            for (int t = 0; t < 150; t++) {
                a.tick();
                b.tick();
            }
            assertEquals(state(a), state(b));
            assertTrue(a.probe().consistent());
        }
    }

    private static java.util.Map<String, String> state(PredatorPreyGridSimulation sim) {
        var all = new java.util.TreeMap<String, String>();
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                all.put(r.id(), Float.floatToRawIntBits(r.position().x) + "," + Float.floatToRawIntBits(r.position().y) + ","
                                + Float.floatToRawIntBits(r.position().z) + "," + Float.floatToRawIntBits(r.velocity().x) + ","
                                + Float.floatToRawIntBits(r.velocity().y) + "," + Float.floatToRawIntBits(r.velocity().z));
            }
        }
        return all;
    }
}
