/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.luciferase.simulation.consensus.ownership.BackupTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.LeaseTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavedWorld;
import com.hellblazer.luciferase.simulation.persistence.ClusterSaveFiles;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A world on real CHOAM logs is stopped with a last save, and a cluster of another size begins from it: every entity goes
 * on under its identifier from the place where it stood (RDR-025, "Saving a world"). {@link WorldSaveOnNodesTest} has the
 * rest of it.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class ClusterRestartTest {

    private static final Logger   log      = LoggerFactory.getLogger(ClusterRestartTest.class);
    private static final Duration WAIT     = Duration.ofSeconds(40);
    private static final int      ENTITIES = 200;

    private static final OwnershipNode.Recovery RECOVERY = new OwnershipNode.Recovery(
    new LeaseTimes(Duration.ofSeconds(1), Duration.ofSeconds(4), Duration.ofMillis(5500), Duration.ofSeconds(1)),
    BackupTimes.DEFAULT);

    @BeforeAll
    static void warmUp() throws Exception {
        ChoamCluster.warmUp();
    }

    @Test
    void aWorldOfFiveNodesOfWhichOneHasDiedGoesOnWithFour(@WorkDirectory Path dir) throws Exception {
        SavedWorld save;
        try (var five = OwnershipSimulation.start(dir.resolve("five"), settings(5))) {
            handovers(five, 50);
            five.stop(4);
            assertTrue(OwnershipSimulation.await(WAIT, () -> five.allRunWithout(4)), () -> five.report());
            save = stop(five, dir.resolve("saves"));
        }
        goOn(dir.resolve("four"), 4, save);
    }

    @Test
    void aWorldOfFourNodesGoesOnWithFive(@WorkDirectory Path dir) throws Exception {
        SavedWorld save;
        try (var four = OwnershipSimulation.start(dir.resolve("four"), settings(4))) {
            handovers(four, 50);
            save = stop(four, dir.resolve("saves"));
        }
        goOn(dir.resolve("five"), 5, save);
    }

    private static OwnershipSimulation.Settings settings(int nodes) {
        return OwnershipSimulation.Settings.of(nodes, ENTITIES).withRecovery(RECOVERY);
    }

    private static SavedWorld stop(OwnershipSimulation simulation, Path saves) throws Exception {
        var from = System.nanoTime();
        var parts = simulation.standStill(WAIT);
        Path folder = null;
        for (var part : parts) {
            assertTrue(part.last());
            folder = ClusterSaveFiles.write(saves, part, ByteString.EMPTY, 1);
        }
        assertEquals(List.of(), ClusterSaveFiles.complete(folder));
        log.info("stopped and saved after {} ms", (System.nanoTime() - from) / 1_000_000);
        simulation.requireSound();
        var save = ClusterSaveFiles.read(folder);
        assertEquals(ENTITIES, save.entities().size());
        return save;
    }

    private static void goOn(Path dir, int nodes, SavedWorld save) throws Exception {
        try (var simulation = OwnershipSimulation.start(dir, settings(nodes), save)) {
            handovers(simulation, 50);
            var tally = simulation.settle(WAIT);
            log.info("{} {}", simulation.report(), tally);
            simulation.requireSound();
            assertEquals(List.of(ENTITIES, ENTITIES), List.of(tally.created(), tally.run()));
        }
    }

    private static void handovers(OwnershipSimulation simulation, int more) {
        var enough = simulation.handovers() + more;
        assertTrue(OwnershipSimulation.await(WAIT, () -> simulation.handovers() >= enough), simulation::report);
    }
}
