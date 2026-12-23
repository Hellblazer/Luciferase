/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.behavior.Ecology;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 3c (Luciferase-rfxk9.8): the full-length oracle runs, and the rate of splits and collapses in the demo.
 * Each one takes seconds to minutes (the default configuration's 2,000 entities are run for thousands of ticks), so
 * the default build runs the shorter {@link PredatorPreyGridOracleTest} and these are tagged {@code performance} and
 * {@code performance-long}, which the default build excludes.
 * <p>
 * <b>How to run it:</b> {@code ./mvnw -o test -pl simulation -am -Dtest=PredatorPreyGridOracleLongTest
 * -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.rerunFailingTestsCount=0} (naming the class overrides the group exclusion),
 * or {@code mvn test -pl simulation -Pperformance-long}. It takes some minutes on a laptop.
 * <b>CI runs it once a week:</b> {@code .github/workflows/weekly-integration.yml} names this class and fails when fewer
 * than eight runs execute (Luciferase-pc7wn); there are eleven here. The PR build does not run it.
 * The oracle comparison is the same as the default one: bit for bit, every tick, sensed set then velocity then position,
 * no tolerance.
 */
@Tag("performance")
@Tag("performance-long")
@Timeout(value = 30, unit = TimeUnit.MINUTES)
class PredatorPreyGridOracleLongTest {

    @ParameterizedTest(name = "SMALL seed {0}, 700 ticks")
    @ValueSource(longs = {7L, 1L, 2L, 3L})
    void small(long seed) {
        var result = OracleHarness.compare("SMALL seed " + seed, OracleHarness.small(seed, 1), 700);
        System.out.println("ORACLE " + result);
        OracleHarness.assertCoverage(result);
    }

    @ParameterizedTest(name = "SMALL with 2 refinement levels, seed {0}, 700 ticks")
    @ValueSource(longs = {11L, 12L})
    void smallWithTwoRefinementLevels(long seed) {
        var result = OracleHarness.compare("SMALL L2 seed " + seed, OracleHarness.small(seed, 2), 700);
        System.out.println("ORACLE " + result);
        OracleHarness.assertCoverage(result);
        assertTrue(result.maxLevel() >= 14, "a leaf was split twice (base level 12): " + result);
    }

    @Test
    void aWorldOf256With8PredatorsAnd160Prey() {
        var config = new PredatorPreyGridSimulation.Config(5L, 256f, 2, 60, 0.05f, 40, 8, 30, 12, 10, 20, 1);
        var result = OracleHarness.compare("256 world, 8 predators, 160 prey", config, 500);
        System.out.println("ORACLE " + result);
        OracleHarness.assertCoverage(result);
    }

    /**
     * The browser demo splits and collapses its bubbles at least as often as it did before the animals' behaviour was
     * rewritten (Luciferase-rfxk9): over seeds 42, 1, 2 and 3 the demo then made 29 splits and 9 collapses in the first
     * 2,400 ticks, and 39 and 24 in the first 4,800.
     */
    @Test
    void theDefaultConfigurationKeepsSplittingAndCollapsing() {
        var d = PredatorPreyGridSimulation.Config.defaults();
        int splitsEarly = 0, collapsesEarly = 0, splits = 0, collapses = 0;
        for (long seed : new long[] { 42L, 1L, 2L, 3L }) {
            var config = new PredatorPreyGridSimulation.Config(seed, d.worldSize(), d.groupCount(), d.preyPerGroup(),
                                                               d.groupSpread(), d.scatteredPrey(), d.predators(),
                                                               d.splitThreshold(), d.collapseThreshold(),
                                                               d.topologyCheckInterval(), d.minAgeTicks(),
                                                               d.maxRefinementLevels());
            try (var sim = new PredatorPreyGridSimulation(config)) {
                for (int t = 1; t <= 4800; t++) {
                    sim.tick();
                    if (t == 2400) {
                        splitsEarly += sim.splitsSucceeded();
                        collapsesEarly += sim.collapsesSucceeded();
                    }
                }
                splits += sim.splitsSucceeded();
                collapses += sim.collapsesSucceeded();
                assertEquals(0, sim.splitsFailed() + sim.collapsesFailed(), "seed " + seed + ": failed topology");
                assertEquals(0, sim.splitsRefusedByClearance(), "seed " + seed);
                assertEquals(0, sim.slackBeyondClearance(), "seed " + seed);
                assertEquals(0, sim.advertsFromNonCandidates(), "seed " + seed);
                assertEquals(0, sim.movesRefusedNonFinite(), "seed " + seed);
            }
        }
        var counted = "splits " + splitsEarly + " and " + splits + ", collapses " + collapsesEarly + " and " + collapses;
        System.out.println("EVENTS " + counted);
        assertTrue(splitsEarly >= 29 && collapsesEarly >= 9, "in 2,400 ticks: " + counted);
        assertTrue(splits >= 39 && collapses >= 24, "in 4,800 ticks: " + counted);
    }

    /**
     * The demo's 2,000 entities with rules that run hunters' lives fast: a full one's energy lasts 45 s, one meal is
     * enough to breed on. The demo's own rules take thousands of ticks to starve or bear a hunter, so the other
     * comparisons here see neither.
     */
    @Test
    void theDefaultConfigurationWithHuntersBornAndStarved() {
        var d = PredatorPreyGridSimulation.Config.defaults();
        var fast = new Ecology(45f, 0.5f, 900_000, 900_000, 2_000_000, 900_000, 4, 4.0e-4f, 60);
        var config = new PredatorPreyGridSimulation.Config(d.seed(), d.worldSize(), d.groupCount(), d.preyPerGroup(),
                                                           d.groupSpread(), d.scatteredPrey(), d.predators(),
                                                           d.splitThreshold(), d.collapseThreshold(),
                                                           d.topologyCheckInterval(), d.minAgeTicks(),
                                                           d.maxRefinementLevels(), fast);
        var result = OracleHarness.compare("default, hunters born and starved", config, 1500);
        System.out.println("ORACLE " + result);
        OracleHarness.assertCoverage(result);
        assertTrue(result.hunterBirths() >= 5 && result.starved() >= 5 && result.preyBirths() > 0, result.toString());
    }

    /** The fewest and the most of each species a seed held, over its run, and what it ended with. */
    private record Bounds(long seed, long fewestPrey, long mostPrey, long fewestHunters, long mostHunters, long prey,
                          long hunters) {}

    // 42 is the page's seed; the rules were not tuned on the other three.
    private static final long[] BOUNDS_SEEDS = { 42L, 23L, 101L, 1009L };
    private static final int    BOUNDS_TICKS = 48_000;

    private static Bounds bounds(long seed) {
        var d = PredatorPreyGridSimulation.Config.defaults();
        var config = new PredatorPreyGridSimulation.Config(seed, d.worldSize(), d.groupCount(), d.preyPerGroup(),
                                                           d.groupSpread(), d.scatteredPrey(), d.predators(),
                                                           d.splitThreshold(), d.collapseThreshold(),
                                                           d.topologyCheckInterval(), d.minAgeTicks(),
                                                           d.maxRefinementLevels(), d.ecology());
        try (var sim = new PredatorPreyGridSimulation(config)) {
            long fewestPrey = Long.MAX_VALUE, mostPrey = 0, fewestHunters = Long.MAX_VALUE, mostHunters = 0;
            for (int t = 1; t <= BOUNDS_TICKS; t++) {
                sim.tick();
                long prey = sim.preyCount(), hunters = sim.hunterCount();
                fewestPrey = Math.min(fewestPrey, prey);
                mostPrey = Math.max(mostPrey, prey);
                fewestHunters = Math.min(fewestHunters, hunters);
                mostHunters = Math.max(mostHunters, hunters);
                if (t % 4_800 == 0) {
                    var probe = sim.probe();
                    assertTrue(probe.consistent(), "seed " + seed + " tick " + t + ": " + probe);
                    assertEquals(prey + hunters, probe.accountantTotal(), "seed " + seed + " tick " + t);
                }
            }
            assertEquals(0, sim.splitsFailed() + sim.collapsesFailed(), "seed " + seed + ": failed topology");
            assertEquals(0, sim.movesRefusedNonFinite(), "seed " + seed);
            assertEquals(0, sim.slackBeyondClearance(), "seed " + seed);
            assertEquals(0, sim.advertsFromNonCandidates(), "seed " + seed);
            assertEquals(0, sim.splitsRefusedByClearance(), "seed " + seed);
            return new Bounds(seed, fewestPrey, mostPrey, fewestHunters, mostHunters, sim.preyCount(),
                              sim.hunterCount());
        }
    }

    /**
     * Luciferase-rfxk9: over twenty minutes of the demo at the speed of its page (48,000 ticks), on four seeds, neither
     * species dies out or comes near to, and the prey stay well under the page's starting room of 2,500 of a kind. No
     * rule of the demo reads a count of either species; these bounds are what its local rules come to. A set that was
     * turned down (a meal of 0.8 and a crowd of 50) takes the hunters past their ceiling.
     * <p>
     * The seeds run side by side, as many as there are processors, and there are four so that they run in one round on a
     * GitHub runner of 4 vCPUs. A seed takes about 6 minutes on a Mac mini; on that runner expect 12 to 18 minutes (an
     * estimate, not measured there), inside this class's 30-minute limit on a method.
     */
    @Test
    void theDemosPopulationsStayWithinBounds() throws Exception {
        var runs = new ArrayList<Bounds>();
        try (var pool = Executors.newFixedThreadPool(Math.min(BOUNDS_SEEDS.length,
                                                              Runtime.getRuntime().availableProcessors()))) {
            var futures = new ArrayList<Future<Bounds>>();
            for (long seed : BOUNDS_SEEDS) {
                futures.add(pool.submit(() -> bounds(seed)));
            }
            for (var future : futures) {
                runs.add(future.get());
            }
        }
        runs.forEach(run -> System.out.println("BOUNDS " + run));
        for (var run : runs) {
            assertTrue(run.fewestHunters() >= HUNTER_FLOOR && run.mostHunters() <= HUNTER_CEILING, run.toString());
            assertTrue(run.fewestPrey() >= PREY_FLOOR && run.mostPrey() <= PREY_CEILING, run.toString());
        }
    }

    private static final long HUNTER_FLOOR = 12, HUNTER_CEILING = 80, PREY_FLOOR = 1_700, PREY_CEILING = 2_400;

    /** The browser demo's configuration: 2,000 entities, 1500 ticks, which pass the first collapse (tick 600). */
    @Test
    void theDefaultConfiguration() {
        var result = OracleHarness.compare("default, 2,000 entities", PredatorPreyGridSimulation.Config.defaults(), 1500);
        System.out.println("ORACLE " + result);
        OracleHarness.assertCoverage(result);
    }
}
