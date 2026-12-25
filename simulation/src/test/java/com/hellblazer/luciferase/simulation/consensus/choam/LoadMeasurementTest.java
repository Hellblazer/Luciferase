/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, E4: transactions applied more than once and never applied, under load, across a view change and
 * across checkpoints, over {@code -Dchoam.trials} runs (default 5). Every transaction is submitted once with
 * {@code Session.submit(message, timeout)}. It asserts that the running nodes applied the same transactions at the same
 * places; the counts go to {@code target/choam-measurements/e4.txt}.
 *
 * @author hal.hildebrand
 */
@Tag("performance")
@Tag("performance-long")
@Timeout(value = 60, unit = TimeUnit.MINUTES)
class LoadMeasurementTest {

    private static final Logger        log           = LoggerFactory.getLogger(LoadMeasurementTest.class);
    private static final Duration      WAIT          = Duration.ofSeconds(30);
    private static final ChoamSettings CHECKPOINTING = ChoamSettings.standard()
                                                                    .withEpochs(20, 2)
                                                                    .withCheckpointDelta(1);

    private final int trials = Integer.getInteger("choam.trials", 5);

    @Test
    void repeatsAndLossesUnderLoad(@TempDir Path dir) throws Exception {
        var lines = new ArrayList<String>();
        // short views, with a checkpoint in each, and long views with none
        var shapes = Map.of("short views", CHECKPOINTING, "long views", ChoamSettings.standard());
        for (var shape : new TreeMap<>(shapes).entrySet()) {
            for (var viewChange : new boolean[] { false, true }) {
                for (int trial = 1; trial <= trials; trial++) {
                    var line = shape.getKey() + " " + underLoad(dir.resolve(shape.getKey().charAt(0) + "-" + viewChange
                    + "-" + trial), shape.getValue(), viewChange, trial);
                    lines.add(line);
                    log.info("E4 {}", line);
                }
            }
        }
        write(lines);
    }

    private String underLoad(Path dir, ChoamSettings settings, boolean viewChange, int trial) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).members(5).settings(settings).inMemoryBlockStores().start();
             var load = new LoadDriver(cluster, cluster::running, Duration.ofMillis(50), 512, 0)) {
            var survivor = cluster.node(0);
            var first = Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> survivor.ledger().distinct() >= 500);
            var removed = true;
            if (viewChange) {
                cluster.stop(4);
                removed = cluster.awaitViews(WAIT);
            }
            var target = survivor.ledger().distinct() + 1_500;
            var reached = Utils.waitForCondition((int) WAIT.multipliedBy(2).toMillis(), 20,
                                                 () -> survivor.ledger().distinct() >= target);
            load.stop();
            var submitted = load.submissions().keySet();
            var complete = cluster.awaitApplied(cluster.running(), submitted, WAIT);
            assertTrue(cluster.awaitSameState(cluster.running(), WAIT), "the ledgers differ: " + cluster.states());

            var applications = survivor.ledger().applications();
            for (var node : cluster.running()) {
                assertEquals(applications, node.ledger().applications(),
                             "a transaction stands elsewhere in one node's log");
            }
            var lost = submitted.stream().filter(id -> !applications.containsKey(id)).toList();
            var repeated = applications.values().stream().filter(places -> places.size() > 1).toList();
            var apart = repeated.stream()
                                .mapToLong(places -> places.getLast().height() - places.getFirst().height())
                                .max()
                                .orElse(0);
            return ("viewChange=%s trial %d: submitted=%d applied=%d repeated=%d never applied=%d (all applied=%s) "
            + "furthest apart=%d blocks, checkpoints=%d, warm=%s removed=%s group kept deciding=%s; client's answers for "
            + "the never applied %s, for the applied %s").formatted(viewChange, trial, submitted.size(),
                                                                    applications.size(), repeated.size(), lost.size(),
                                                                    complete, apart,
                                                                    survivor.ledger().checkpointHeights().size(), first,
                                                                    removed, reached, load.answers(lost),
                                                                    load.answers(applications.keySet()));
        }
    }

    private void write(List<String> lines) throws IOException {
        var out = Path.of("target", "choam-measurements");
        Files.createDirectories(out);
        Files.write(out.resolve("e4.txt"), lines);
        assertTrue(!lines.isEmpty(), "nothing was measured");
    }
}
