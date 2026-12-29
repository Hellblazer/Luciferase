/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.luciferase.simulation.consensus.ownership.BackupTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.LeaseTimes;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Five nodes on one real CHOAM log, one of which dies or is cut off for good: the others take over all that it ran, from
 * the backup that it sent them, those entities included that had never changed nodes and that the log never named
 * (RDR-025, "Taking over a dead node's entities" and "Backups"). No entity is run by two nodes, and each goes on from a
 * place where it has been.
 * <p>
 * The leases are shorter than {@link LeaseTimes#DEFAULT}, so that a test does not wait for them so long.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class NodeTakeoverTest {

    private static final Logger   log      = LoggerFactory.getLogger(NodeTakeoverTest.class);
    private static final Duration WAIT     = Duration.ofSeconds(40);
    private static final int      NODES    = 5;
    private static final int      ENTITIES = 200;

    private static final OwnershipNode.Recovery RECOVERY = new OwnershipNode.Recovery(
    new LeaseTimes(Duration.ofSeconds(1), Duration.ofSeconds(4), Duration.ofMillis(5500), Duration.ofSeconds(1)),
    BackupTimes.DEFAULT);

    @BeforeAll
    static void warmUp() throws Exception {
        ChoamCluster.warmUp();
    }

    @Test
    void theOthersRunAllEntitiesOfANodeThatDies(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir, OwnershipNode.Fault.NONE)) {
            handovers(simulation, 50);
            simulation.stopWhileCrossing(4, WAIT);
            takenOver(simulation, 4);
            handovers(simulation, 50);
            assertAllRun(simulation);
        }
    }

    @Test
    void aNodeThatDiedAndStartsAgainFindsItsEntitiesWithTheOthers(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir, OwnershipNode.Fault.NONE)) {
            handovers(simulation, 50);
            simulation.stopWhileCrossing(4, WAIT);
            takenOver(simulation, 4);
            simulation.restart(4, WAIT);
            handovers(simulation, 50);
            assertAllRun(simulation);
        }
    }

    /** Its new run ends the earlier one, before the others would have called it silent, and then it asks for the backup. */
    @Test
    void aNodeThatStartsAgainAtOnceHasWhatItRanTakenOver(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir, OwnershipNode.Fault.NONE)) {
            handovers(simulation, 50);
            simulation.stopWhileCrossing(4, WAIT);
            simulation.restart(4, WAIT);
            handovers(simulation, 50);
            assertAllRun(simulation);
        }
    }

    @Test
    void aNodeThatIsCutOffStopsItsEntitiesBeforeTheOthersRunThem(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir, OwnershipNode.Fault.NONE)) {
            handovers(simulation, 50);
            simulation.split(4);
            takenOver(simulation, 4);
            assertEquals(0, simulation.node(4).glance().running().size(), "the node that is cut off still runs some");
            simulation.stop(4);
            assertAllRun(simulation);
        }
    }

    /** What the test above would have to notice. */
    @Test
    void aNodeThatIsCutOffAndRunsOnIsNoticed(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir, OwnershipNode.Fault.RUNS_WITHOUT_A_LEASE)) {
            handovers(simulation, 50);
            simulation.split(4);
            assertTrue(OwnershipSimulation.await(WAIT, () -> !simulation.history().violations().isEmpty()),
                       "nothing was noticed");
            assertThrows(AssertionError.class, simulation::requireSound);
        }
    }

    private static OwnershipSimulation start(Path dir, OwnershipNode.Fault fault) throws InterruptedException {
        return OwnershipSimulation.start(dir, OwnershipSimulation.Settings.of(NODES, ENTITIES)
                                                                          .withFault(fault)
                                                                          .withRecovery(RECOVERY));
    }

    private static void takenOver(OwnershipSimulation simulation, int index) {
        var from = System.nanoTime();
        assertTrue(OwnershipSimulation.await(WAIT, () -> simulation.allRunWithout(index)),
                   () -> "the others do not run all entities: " + simulation.report() + simulation.cluster().states());
        log.info("all run again after {} ms", (System.nanoTime() - from) / 1_000_000);
    }

    private static void handovers(OwnershipSimulation simulation, int more) {
        var enough = simulation.handovers() + more;
        assertTrue(OwnershipSimulation.await(WAIT, () -> simulation.handovers() >= enough),
                   () -> "too few entities changed nodes: " + simulation.report() + simulation.cluster().states());
    }

    private static void assertAllRun(OwnershipSimulation simulation) {
        var report = simulation.report();
        var tally = simulation.settle(WAIT);
        log.info("{} {}", report, tally);
        simulation.requireSound();
        assertEquals(List.of(ENTITIES, ENTITIES), List.of(tally.created(), tally.run()));
    }
}
