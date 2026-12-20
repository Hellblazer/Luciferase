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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * RDR-024 step 1d (Luciferase-rfxk9.4): the whole tick, timed from outside, on the scale spike's after-split condition
 * (world 256, uniform prey, seed 42, all six cells split at tick 20 into 48 leaves). It uses only the public
 * constructor, {@code Config} and {@code tick()}, so this one file can be copied into an earlier commit's tree
 * and run there by the same procedure; that is how the 827ad91a (before the bounds tracker change), f0f0820d (after
 * it) and 1278fe96 (step 1c) columns of the step 1d report were taken. {@link PredatorPreyGridTickMeasurementTest}
 * splits the tick into phases and needs this tree's phase listener.
 * <p>
 * Properties: {@code ppgrid.sizes} (default {@code 1120,5000,10000}; one size per JVM gives a cold figure each) and
 * {@code ppgrid.out} (a file to write the report to as well as standard output). Run, on any commit:
 * {@code ./mvnw -o test -pl simulation -am -Dtest=PredatorPreyGridWholeTickMeasurementTest -Dtest.excluded.groups=performance-long
 * -Dsurefire.failIfNoSpecifiedTests=false -Dppgrid.sizes=5000}.
 * <p>
 * Wall-clock figures are printed, not asserted; tagged {@code performance}, so the default build and CI skip it.
 */
@Tag("performance")
@Timeout(value = 30, unit = TimeUnit.MINUTES)
class PredatorPreyGridWholeTickMeasurementTest {

    @Test
    void measureTheWholeTick() throws IOException {
        var report = new StringBuilder();
        for (var size : System.getProperty("ppgrid.sizes", "1120,5000,10000").split(",")) {
            int entities = Integer.parseInt(size.trim());
            int predators = Math.round(entities / 28f);
            var config = new PredatorPreyGridSimulation.Config(42L, 256f, 0, 0, 0.05f, entities - predators, predators, 150, 60, 20, 300, 1);
            try (var sim = new PredatorPreyGridSimulation(config)) {
                long[] nanos = new long[61];
                for (int t = 1; t <= 60; t++) {
                    long start = System.nanoTime();
                    sim.tick();
                    nanos[t] = System.nanoTime() - start;
                }
                assertEquals(6, sim.splitsSucceeded(), "all six cells split");
                assertEquals(48, sim.grid().getBubbleCount(), "48 leaves after the split");
                double before = 0, after = 0;
                for (int t = 1; t <= 19; t++) {
                    before += nanos[t];
                }
                for (int t = 21; t <= 60; t++) {
                    after += nanos[t];
                }
                report.append(String.format("N=%d whole tick: ticks 21-60 mean %.2f ms; ticks 1-19 (6 cells) mean %.2f ms%n",
                                            entities, after / 40e6, before / 19e6));
            }
        }
        System.out.println(report);
        var out = System.getProperty("ppgrid.out");
        if (out != null) {
            Files.writeString(Path.of(out), report.toString());
        }
    }
}
