/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Five nodes on one real CHOAM log give regions to one another while entities cross between them (RDR-025, "Moving a
 * region"). No entity is run by two nodes or lost, and each goes on where it was.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS)
class RegionMoveTest {

    private static final Logger   log      = LoggerFactory.getLogger(RegionMoveTest.class);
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
    void aNodeThatComesBackAfterATakeoverGetsRegionsAgain(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir)) {
            handovers(simulation, 50);
            var had = regions(simulation, 4).size();
            simulation.stop(4);
            await(simulation, "the others to run all", () -> simulation.allRunWithout(4));
            simulation.restart(4, WAIT);
            assertEquals(Set.of(), regions(simulation, 4), "it has regions already");
            awaitCaughtUp(simulation, 0, 4); // it opened its run in its own maps, maybe not yet in the other's

            var wanted = node(simulation, 0).fill(id(simulation, 4)); // another one is asked, and asks the rest
            assertEquals(48 / NODES, wanted.size());
            assertTrue(had >= wanted.size());
            var from = System.nanoTime();
            await(simulation, "it to get them", () -> regions(simulation, 4).equals(wanted) && node(simulation, 4).open());
            log.info("{} regions came within {} ms", wanted.size(), (System.nanoTime() - from) / 1_000_000);
            await(simulation, "it to run entities", () -> !simulation.node(4).glance().running().isEmpty());
            awaitCaughtUp(simulation, 0, 4);
            assertEquals(Set.of(), node(simulation, 0).fill(id(simulation, 4)), "it has its share");
            handovers(simulation, 50);
            assertAllRun(simulation);
        }
    }

    /** It loses nothing, not even the last second before it stops. */
    @Test
    void aMachineIsEmptiedAndStopsWithoutALoss(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir)) {
            handovers(simulation, 50);
            assertFalse(node(simulation, 4).empty().isEmpty());
            await(simulation, "it to give all away", () -> regions(simulation, 4).isEmpty());
            assertEquals(Set.of(), node(simulation, 4).giving());
            await(simulation, "the others to run all", () -> simulation.allRunWithout(4));
            assertEquals(0, simulation.node(4).glance().running().size());
            simulation.stop(4);
            handovers(simulation, 50);
            assertAllRun(simulation);
            assertEquals(0, simulation.history().rewound(), "an entity went back to a backup");
        }
    }

    /** Back and forth, so that entities that never went through the log change nodes at one version several times. */
    @Test
    void regionsGoBackAndForthWhileEntitiesCross(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir)) {
            handovers(simulation, 20);
            for (int i = 0; i < 6; i++) {
                int giver = i % 2;
                var some = regions(simulation, giver).stream().limit(8).toList();
                var target = id(simulation, 1 - giver);
                assertEquals(Set.copyOf(some), node(simulation, giver).give(some, target));
                await(simulation, "all of them to go",
                      () -> regions(simulation, 1 - giver).containsAll(some) && node(simulation, 1 - giver).open());
            }
            handovers(simulation, 20);
            assertAllRun(simulation);
            assertEquals(0, simulation.history().rewound(), "an entity went back to a backup");
        }
    }

    /** The log may have given it some of the regions by then, or not; whoever has them then, nothing is lost. */
    @Test
    void theReceiverDiesWhileTheRegionsMove(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir)) {
            handovers(simulation, 50);
            var before = regions(simulation, 4);
            var some = regions(simulation, 0);
            node(simulation, 0).give(some, id(simulation, 4));
            await(simulation, "the first to go",
                  () -> regions(simulation, 0).size() < some.size() || regions(simulation, 4).size() > before.size());
            simulation.stop(4);
            await(simulation, "the others to run all", () -> simulation.allRunWithout(4));
            await(simulation, "the requests to end", () -> node(simulation, 0).giving().isEmpty());
            handovers(simulation, 50);
            assertAllRun(simulation);
        }
    }

    @Test
    void theGiverDiesWhileTheRegionsMove(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir)) {
            handovers(simulation, 50);
            var some = regions(simulation, 4);
            node(simulation, 4).give(some, id(simulation, 0));
            await(simulation, "the first to go", () -> regions(simulation, 4).size() < some.size());
            simulation.stop(4);
            await(simulation, "the others to run all", () -> simulation.allRunWithout(4));
            handovers(simulation, 50);
            assertAllRun(simulation);
        }
    }

    @Test
    void aNodeGivesOnlyWhatItHasAndOnlyToOneThatIsThere(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir)) {
            var own = regions(simulation, 0);
            var others = regions(simulation, 1);
            assertEquals(Set.of(), node(simulation, 0).give(others, id(simulation, 2)));
            assertEquals(Set.of(), node(simulation, 0).give(own, id(simulation, 0)));
            simulation.stop(4);
            simulation.awaitLeftOut(4, WAIT);
            assertEquals(Set.of(), node(simulation, 0).give(own, id(simulation, 4)));
            assertEquals(Set.of(), node(simulation, 0).fill(id(simulation, 4)));
            assertFalse(own.isEmpty());
            assertTrue(regions(simulation, 0).containsAll(own));
        }
    }

    private static OwnershipSimulation start(Path dir) throws InterruptedException {
        return OwnershipSimulation.start(dir, OwnershipSimulation.Settings.of(NODES, ENTITIES).withRecovery(RECOVERY));
    }

    private static OwnershipNode node(OwnershipSimulation simulation, int index) {
        return simulation.node(index).node();
    }

    private static Digest id(OwnershipSimulation simulation, int index) {
        return node(simulation, index).id();
    }

    private static Set<UUID> regions(OwnershipSimulation simulation, int index) {
        return node(simulation, index).regions();
    }

    private static void await(OwnershipSimulation simulation, String what, BooleanSupplier condition) {
        assertTrue(OwnershipSimulation.await(WAIT, () -> condition.getAsBoolean() || !simulation.history().violations().isEmpty()),
                   () -> "Waited in vain for " + what + ": " + simulation.report() + simulation.cluster().states());
        simulation.requireSound();
    }

    /** Until the node has applied the log as far as the other one has now: each applies it in its own time. */
    private static void awaitCaughtUp(OwnershipSimulation simulation, int index, int other) {
        var height = simulation.node(other).glance().height();
        await(simulation, "node " + index + " to apply the log up to height " + height,
              () -> simulation.node(index).glance().height() >= height);
    }

    private static void handovers(OwnershipSimulation simulation, int more) {
        var enough = simulation.handovers() + more;
        await(simulation, "entities to change nodes", () -> simulation.handovers() >= enough);
    }

    private static void assertAllRun(OwnershipSimulation simulation) {
        var report = simulation.report();
        var tally = simulation.settle(WAIT);
        log.info("{} {}", report, tally);
        simulation.requireSound();
        assertEquals(List.of(ENTITIES, ENTITIES), List.of(tally.created(), tally.run()));
    }
}
