/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.behavior.DemoScale;
import com.hellblazer.luciferase.simulation.behavior.PackHuntingBehavior;
import com.hellblazer.luciferase.simulation.behavior.PreyBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Luciferase-rfxk9: how the demo's animals move on the bubble grid. Turns and changes of speed are bounded, no
 * animal is thrown back off a wall, a run repeats itself, and what a hunter remembers comes with it from bubble to
 * bubble.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class PredatorPreyGridBehaviourTest {

    /** Crowded enough for hunters to chase: 24 hunters among 260 prey in a world of 256. */
    private static final PredatorPreyGridSimulation.Config CROWDED =
        new PredatorPreyGridSimulation.Config(5L, 256f, 2, 100, 0.05f, 60, 24, 60, 24, 10, 20, 1);

    /**
     * Twice the hunters and a world that splits and collapses every few ticks: hunters are in the middle of a chase
     * when their bubble goes, many times over.
     */
    private static final PredatorPreyGridSimulation.Config CHURNING =
        new PredatorPreyGridSimulation.Config(6L, 256f, 2, 100, 0.05f, 60, 48, 40, 36, 5, 5, 1);

    /** The bounds the demo promises, per 50 ms tick: the turn in radians and the change of speed in units per second. */
    private static final double PREY_TURN = PreyBehavior.TURN_RATE * 0.05,
                                PREDATOR_TURN = PackHuntingBehavior.TURN_RATE * 0.05;
    private static final double PREY_SPEED_CHANGE = DemoScale.PREY_THRUST * PreyBehavior.BURST_THRUST,
                                PREDATOR_SPEED_CHANGE = DemoScale.HUNTER_THRUST * PackHuntingBehavior.CHASE_THRUST;
    private static final double PREY_TOP = DemoScale.PREY_BURST, PREDATOR_TOP = DemoScale.HUNTER_BURST;
    /** In a world this narrow a prey is struck by a hunter within this, and only then is it flung. */
    private static final double STRUCK_WITHIN = 0.35 * PredatorPreyGridSimulation.NEAR_PREY_SENSING_RADIUS;

    private static Map<String, EntityRecord> records(PredatorPreyGridSimulation sim) {
        var byId = new TreeMap<String, EntityRecord>();
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                byId.put(r.id(), r);
            }
        }
        return byId;
    }

    @Test
    void turnsAndChangesOfSpeedStayWithinTheirBoundsAndNoWallEverThrowsAnAnimalBack() {
        try (var sim = new PredatorPreyGridSimulation(CROWDED)) {
            var previous = records(sim);
            double turned = 0;
            for (int t = 1; t <= 400; t++) {
                sim.tick();
                var now = records(sim);
                for (var r : now.values()) {
                    if (!previous.containsKey(r.id())) {
                        continue;    // born on this tick: it has not moved yet
                    }
                    boolean prey = r.type() == EntityType.PREY;
                    Vector3f before = previous.get(r.id()).velocity(), after = r.velocity();
                    double speedBefore = before.length(), speed = after.length();
                    assertTrue(speed <= (prey ? PREY_TOP : PREDATOR_TOP) + 1e-3, "tick " + t + " speed " + speed);
                    if (Math.abs(speed - speedBefore) > (prey ? PREY_SPEED_CHANGE : PREDATOR_SPEED_CHANGE) + 1e-3) {
                        var at = previous.get(r.id()).position();
                        boolean flung = prey && previous.values().stream()
                                                        .anyMatch(o -> o.type() == EntityType.PREDATOR
                                                                       && o.position().distance(at) < STRUCK_WITHIN);
                        assertTrue(flung, "tick " + t + " " + r.type() + " speed from " + speedBefore + " to " + speed);
                    }
                    if (speedBefore > 0.1 && speed > 0.1) {
                        var cross = new Vector3f();
                        cross.cross(before, after);
                        double angle = Math.atan2(cross.length(), before.dot(after));
                        turned = Math.max(turned, angle);
                        assertTrue(angle <= (prey ? PREY_TURN : PREDATOR_TURN) + 1e-3,
                                   "tick " + t + " " + r.type() + " turned " + Math.toDegrees(angle) + " degrees, at "
                                   + r.position() + " from " + before + " to " + after);
                    }
                    var p = r.position();
                    float wall = Math.min(Math.min(Math.min(p.x, p.y), p.z),
                                          CROWDED.worldSize() - Math.max(Math.max(p.x, p.y), p.z));
                    assertTrue(wall > 0.5f, "tick " + t + ": " + r.type() + " at " + p + " was stopped by the wall itself");
                }
                previous = now;
            }
            assertTrue(turned > 0.1, "the run had turns to bound: " + turned);
        }
    }

    /** The demo's hunters begin at different points of their hunger, so they do not all set out at once. */
    @Test
    void theHuntersDoNotAllSetOutHungry() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulation.Config.defaults())) {
            var left = new HashSet<Integer>();
            int hunters = 0, waiting = 0;
            sim.tick();
            for (var r : records(sim).values()) {
                if (r.type() == EntityType.PREDATOR) {
                    hunters++;
                    waiting += r.memory().recovery() > 0 ? 1 : 0;
                    left.add(r.memory().recovery());
                }
            }
            assertTrue(waiting >= hunters * 3 / 4, waiting + " of " + hunters + " are not hungry yet");
            assertTrue(left.size() >= hunters / 2, "and they will be at different times: " + left.size());
        }
    }

    /**
     * One seed of the default configuration, to tick {@link #DEMO_TICKS}: the splits after the first hundred ticks and the
     * collapses, what the populations came to, and whether the grid's books still balance.
     */
    private record DemoRun(long seed, int splits, int collapses, long prey, long hunters, long preyBirths,
                           long hunterBirths, long catches, long starved, boolean consistent) {}

    private static final int DEMO_TICKS = 2_000;

    private static List<DemoRun> demoRuns;

    private static DemoRun demoRun(long seed) {
        var d = PredatorPreyGridSimulation.Config.defaults();
        var config = new PredatorPreyGridSimulation.Config(seed, d.worldSize(), d.groupCount(), d.preyPerGroup(),
                                                           d.groupSpread(), d.scatteredPrey(), d.predators(),
                                                           d.splitThreshold(), d.collapseThreshold(),
                                                           d.topologyCheckInterval(), d.minAgeTicks(),
                                                           d.maxRefinementLevels(), d.ecology());
        try (var sim = new PredatorPreyGridSimulation(config)) {
            int spawned = 0;
            for (int t = 1; t <= DEMO_TICKS; t++) {
                sim.tick();
                if (t == 100) {
                    spawned = sim.splitsSucceeded();
                }
            }
            return new DemoRun(seed, sim.splitsSucceeded() - spawned, sim.collapsesSucceeded(), sim.preyCount(),
                               sim.hunterCount(), sim.preyBirths(), sim.hunterBirths(), sim.catches(), sim.starved(),
                               sim.probe().consistent());
        }
    }

    /**
     * Seeds 42, 1 and 2, each on a thread of its own (a run is single-threaded and shares nothing with another), run
     * once for the two tests that read them.
     */
    private static synchronized List<DemoRun> demoRuns() throws Exception {
        if (demoRuns == null) {
            var runs = new ArrayList<DemoRun>();
            try (var pool = Executors.newFixedThreadPool(3)) {
                var futures = new ArrayList<Future<DemoRun>>();
                for (long seed : new long[] { 42L, 1L, 2L }) {
                    futures.add(pool.submit(() -> demoRun(seed)));
                }
                for (var future : futures) {
                    runs.add(future.get());
                }
            }
            demoRuns = runs;
        }
        return demoRuns;
    }

    /**
     * A short check, on every run, that the demo's world still splits and collapses its bubbles at about the rate it
     * does: the default configuration with seeds 42, 1 and 2, to tick 2,000. The splits of the first hundred ticks are
     * the spawned groups being too big for one bubble; what follows is the animals' doing, and much of it comes early, so
     * the count runs well past it. The three seeds give 16 splits and 15 collapses, and with a new bubble made to wait
     * four times as long before it changes again (a minimum age of 1,200 ticks) 5 and 9, so the floors, 20 events of which
     * 10 are collapses, leave room for a change that reshuffles the run and fail a rate that has halved.
     * {@link PredatorPreyGridOracleLongTest} holds the whole rate against main's, over four seeds, under the long
     * profile.
     */
    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void theDemosBubblesStillSplitAndCollapse() throws Exception {
        var runs = demoRuns();
        int splits = runs.stream().mapToInt(DemoRun::splits).sum();
        int collapses = runs.stream().mapToInt(DemoRun::collapses).sum();
        assertTrue(collapses >= COLLAPSE_FLOOR && splits + collapses >= EVENT_FLOOR,
                   "splits " + splits + " after the first 100 ticks, collapses " + collapses + ": " + runs);
    }

    private static final int COLLAPSE_FLOOR = 10, EVENT_FLOOR = 20;

    /**
     * 2,000 ticks of the demo, which is 100 simulated seconds and 50 s on its page: young of both kinds have been born,
     * hunters have starved, neither species has run away or died back, and every animal born, taken and starved is
     * accounted for. So short a run cannot tell the demo's rules from rules a little off them, which
     * {@code PopulationRulesTest} pins; the long run is {@link PredatorPreyGridOracleLongTest}'s.
     */
    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void theDemosPopulationsHoldAndTheirBooksBalance() throws Exception {
        var defaults = PredatorPreyGridSimulation.Config.defaults();
        int prey = defaults.groupCount() * defaults.preyPerGroup() + defaults.scatteredPrey();
        var runs = demoRuns();
        // Hunters are born and starve seldom enough that a seed may see few or none this early.
        assertTrue(runs.stream().mapToLong(DemoRun::hunterBirths).sum() > 0, "no hunter born: " + runs);
        assertTrue(runs.stream().mapToLong(DemoRun::starved).sum() > 0, "no hunter starved: " + runs);
        for (var run : runs) {
            assertEquals(prey + run.preyBirths() - run.catches(), run.prey(), run.toString());
            assertEquals(defaults.predators() + run.hunterBirths() - run.starved(), run.hunters(), run.toString());
            assertTrue(run.consistent(), run.toString());
            assertTrue(run.preyBirths() > 0 && run.catches() > 0, run.toString());
            assertTrue(run.prey() > 1_700 && run.prey() < 2_300, run.toString());
            assertTrue(run.hunters() > 15 && run.hunters() < 60, run.toString());
        }
    }

    @Test
    void theSameSeedGivesTheSameTrajectoriesAndTheSameMemories() {
        try (var a = new PredatorPreyGridSimulation(CROWDED); var b = new PredatorPreyGridSimulation(CROWDED)) {
            boolean hunted = false;
            for (int t = 1; t <= 120; t++) {
                a.tick();
                b.tick();
                var x = records(a);
                var y = records(b);
                assertEquals(x.keySet(), y.keySet());
                for (var r : x.values()) {
                    var s = y.get(r.id());
                    assertEquals(r.position(), s.position(), "tick " + t);
                    assertEquals(r.velocity(), s.velocity(), "tick " + t);
                    assertEquals(r.memory(), s.memory(), "tick " + t);
                    hunted |= r.memory().target() != null;
                }
            }
            assertTrue(hunted, "hunters held targets, so the memories compared were not all empty");
        }
    }

    /**
     * The grid splits the hunt across bubbles; the oracle of {@link OracleHarness} runs it in one store. Velocities,
     * positions and memories must be equal to the bit, over a run in which hunters changed owner while on a chase.
     */
    @Test
    void aChaseAcrossBubblesRunsAsItDoesInOne() {
        int ticks = 400;
        var result = OracleHarness.compare("a chase across bubbles", CHURNING, ticks);
        assertTrue(result.crossLeafObservations() > 1000, "entities sensed across faces: " + result);
        int carried = 0, throughCollapse = 0;
        try (var sim = new PredatorPreyGridSimulation(CHURNING)) {
            var owner = new HashMap<String, UUID>();
            var bubbleOf = new HashMap<String, UUID>();
            int collapses = 0;
            for (int t = 0; t <= ticks; t++) {
                boolean collapsed = sim.collapsesSucceeded() > collapses;
                collapses = sim.collapsesSucceeded();
                var live = new HashSet<UUID>();
                sim.grid().getAllBubbles().forEach(b -> live.add(b.id()));
                for (var bubble : sim.grid().getAllBubbles()) {
                    for (var r : bubble.getAllEntityRecords()) {
                        var was = owner.put(r.id(), bubble.id());
                        if (was != null && !was.equals(bubble.id()) && r.memory().target() != null) {
                            carried++;
                            // Its old bubble is gone with the collapse that just ran.
                            if (collapsed && !live.contains(was)) {
                                throughCollapse++;
                            }
                        }
                    }
                }
                sim.tick();
            }
        }
        assertTrue(carried >= 30, "hunters changed bubble with a target in mind: " + carried);
        assertTrue(throughCollapse >= 3, "collapses moved hunters that had a target in mind: " + throughCollapse);
    }
}
