/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 3c (Luciferase-rfxk9.8): the full-length oracle runs. Each one takes seconds to minutes (the default
 * configuration's 900 ticks take about one minute: its 2,000 entities sense 64 million neighbours between them), so
 * the default build runs the shorter {@link PredatorPreyGridOracleTest} and these are tagged {@code performance} and
 * {@code performance-long}, which the default build excludes.
 * <p>
 * <b>How to run it:</b> {@code ./mvnw -o test -pl simulation -am -Dtest=PredatorPreyGridOracleLongTest
 * -Dsurefire.failIfNoSpecifiedTests=false -Dsurefire.rerunFailingTestsCount=0} (naming the class overrides the group exclusion),
 * or {@code mvn test -pl simulation -Pperformance-long}. It took about three minutes for all eight on a laptop.
 * <b>CI runs it once a week:</b> {@code .github/workflows/weekly-integration.yml} names this class and fails when fewer
 * than eight runs execute (Luciferase-pc7wn); raise that floor when a run is added here. The PR build does not run it.
 * The comparison is the same as the default one: bit for bit, every tick, sensed set then velocity then position, no tolerance.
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

    /** The browser demo's configuration: 2,000 entities, 1500 ticks, which pass the first collapse (tick 1340). */
    @Test
    void theDefaultConfiguration() {
        var result = OracleHarness.compare("default, 2,000 entities", PredatorPreyGridSimulation.Config.defaults(), 1500);
        System.out.println("ORACLE " + result);
        OracleHarness.assertCoverage(result);
    }
}
