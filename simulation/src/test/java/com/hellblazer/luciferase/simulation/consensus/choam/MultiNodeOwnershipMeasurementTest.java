/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import ch.qos.logback.classic.Level;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OwnershipSimulation} at growing sizes: how long an entity stands still between two nodes and how long the log
 * takes to decide, with the load of the machine beside them. The sizes are {@code -Downership.nodes} (default
 * {@code 5,20,40,100}), the added round-trip times in milliseconds {@code -Downership.roundTrips} ({@code 0,50}), the
 * length of each run {@code -Downership.seconds} (30), and the entities for each node {@code -Downership.entities} (40).
 * <p>
 * Each run is quiet, or in it one node stops with moves undecided and starts again, and another is cut off until the
 * others have left it out, and starts again.
 * It asserts what {@link MultiNodeOwnershipTest} does about the entities, and nothing about a time. A run that fails does
 * not keep the others from running. The results go to {@code target/choam-measurements/ownership.txt}.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@Tag("performance-long")
@Timeout(value = 120, unit = TimeUnit.MINUTES)
class MultiNodeOwnershipMeasurementTest {

    private static final Logger   log  = LoggerFactory.getLogger(MultiNodeOwnershipMeasurementTest.class);
    private static final Duration WAIT = Duration.ofMinutes(2);
    private static final Path     OUT  = Path.of("target", "choam-measurements", "ownership.txt");

    private final int[]    sizes      = numbers("ownership.nodes", "5,20,40,100");
    private final int[]    roundTrips = numbers("ownership.roundTrips", "0,50");
    private final Duration length     = Duration.ofSeconds(Integer.getInteger("ownership.seconds", 30));
    private final int      perNode    = Integer.getInteger("ownership.entities", 40);

    @Test
    void sizes(@WorkDirectory Path dir) throws Exception {
        ChoamCluster.warmUp();
        // a node that is cut off logs thousands of lines a second at INFO, which would be measured too
        try (var quiet = new LogWatch("com.hellblazer.delos", Level.WARN)) {
            measure(dir);
        }
    }

    private void measure(Path dir) throws IOException, InterruptedException {
        var lines = new ArrayList<String>();
        var failed = new ArrayList<String>();
        for (var nodes : sizes) {
            for (var roundTrip : roundTrips) {
                for (var disturbed : new boolean[] { false, true }) {
                    var name = "%s nodes=%d roundTrip=%dms".formatted(disturbed ? "disturbed" : "quiet", nodes,
                                                                      roundTrip);
                    try {
                        lines.add(name + ": " + run(dir.resolve(name.replace(' ', '-')), nodes, roundTrip, disturbed));
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (Exception | AssertionError e) {
                        log.error("{} failed", name, e);
                        lines.add(name + ": FAILED " + String.valueOf(e.getMessage()).lines().limit(3).toList());
                        failed.add(name);
                    }
                    log.info("{}", lines.getLast());
                    write(lines);
                }
            }
        }
        assertEquals(List.of(), failed);
    }

    private String run(Path dir, int nodes, int roundTrip, boolean disturbed) throws Exception {
        Files.createDirectories(dir);
        var settings = OwnershipSimulation.Settings.of(nodes, nodes * perNode)
                                                   .withRoundTrip(Duration.ofMillis(roundTrip))
                                                   .withStart(WAIT);
        try (var simulation = OwnershipSimulation.start(dir, settings)) {
            if (disturbed) {
                disturb(simulation, nodes);
            } else {
                TimeUnit.NANOSECONDS.sleep(length.toNanos());
            }
            var report = simulation.report();
            var tally = simulation.settle(WAIT);
            simulation.requireSound();
            assertTrue(simulation.handovers() > 0, "no entity changed nodes");
            assertEquals(settings.entities(), tally.run() + tally.neverMovedAndGone());
            return report + " " + tally;
        }
    }

    private void disturb(OwnershipSimulation simulation, int nodes) throws InterruptedException {
        var part = length.toNanos() / 4;
        TimeUnit.NANOSECONDS.sleep(part);
        simulation.stopWhileCrossing(nodes - 1, WAIT);
        TimeUnit.NANOSECONDS.sleep(part);
        simulation.restart(nodes - 1, WAIT);
        TimeUnit.NANOSECONDS.sleep(part);
        crossing(simulation, nodes - 2);
        simulation.split(nodes - 2);
        simulation.awaitLeftOut(nodes - 2, WAIT);
        simulation.heal();
        simulation.stop(nodes - 2);
        simulation.restart(nodes - 2, WAIT);
        TimeUnit.NANOSECONDS.sleep(part);
    }

    private static void crossing(OwnershipSimulation simulation, int index) {
        assertTrue(OwnershipSimulation.await(WAIT, () -> simulation.node(index).movesUndecided() > 0),
                   "no entity was leaving the node");
    }

    private static int[] numbers(String property, String otherwise) {
        return Arrays.stream(System.getProperty(property, otherwise).split(",")).mapToInt(Integer::parseInt).toArray();
    }

    private static void write(List<String> lines) throws IOException {
        Files.createDirectories(OUT.getParent());
        Files.write(OUT, lines);
    }
}
