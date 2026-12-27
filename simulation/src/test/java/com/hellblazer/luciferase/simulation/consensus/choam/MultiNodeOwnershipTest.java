/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Five nodes on one real CHOAM log, with entities that walk from the region of one node into another's: the ownership
 * rules of RDR-025's phase 2 on the cluster of its phase 1. No entity is run by two nodes, none loses a step on the way,
 * and none disappears, while nodes stop, start again and are cut off with moves waiting for the log.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class MultiNodeOwnershipTest {

    private static final Logger   log      = LoggerFactory.getLogger(MultiNodeOwnershipTest.class);
    private static final Duration WAIT     = Duration.ofSeconds(20);
    private static final int      NODES    = 5;
    private static final int      ENTITIES = 200;

    @BeforeAll
    static void warmUp() throws Exception {
        ChoamCluster.warmUp();
    }

    @Test
    void entitiesCrossBetweenNodesThroughTheLog(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir, Duration.ZERO)) {
            handovers(simulation, 300);
            var tally = settle(simulation);
            assertEquals(ENTITIES, tally.run(), "every entity runs");
        }
    }

    @Test
    void entitiesCrossOverASlowNetwork(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir, Duration.ofMillis(20))) {
            handovers(simulation, 100);
            assertTrue(simulation.delayedCalls() > 0, "no call was held up");
            var tally = settle(simulation);
            assertEquals(ENTITIES, tally.run(), "every entity runs");
        }
    }

    @Test
    void aNodeThatStopsWithMovesUndecidedAndStartsAgainTakesUpItsEntities(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir, Duration.ZERO)) {
            handovers(simulation, 100);
            stopWhileCrossing(simulation, 4);
            handovers(simulation, 50);
            simulation.restart(4, WAIT);
            handovers(simulation, 100);
            var tally = settle(simulation);
            assertEquals(0, tally.waitingForAStoppedNode());
            assertEquals(ENTITIES, tally.run() + tally.neverMovedAndGone());
        }
    }

    @Test
    void theEntitiesOfAStoppedNodeWaitForItAndNoOtherNodeRunsThem(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir, Duration.ZERO)) {
            handovers(simulation, 100);
            stopWhileCrossing(simulation, 4);
            handovers(simulation, 50);
            var tally = settle(simulation);
            assertTrue(tally.waitingForAStoppedNode() > 0, "the stopped node owned nothing: " + tally);
            assertEquals(ENTITIES, tally.run() + tally.waitingForAStoppedNode() + tally.neverMovedAndGone());
        }
    }

    @Test
    void aSplitWhileEntitiesCrossLosesNone(@WorkDirectory Path dir) throws Exception {
        try (var simulation = start(dir, Duration.ZERO)) {
            handovers(simulation, 100);
            crossing(simulation, 4);
            simulation.split(4);
            // with a majority of the committee on their side the others go on, before and after they leave it out
            handovers(simulation, 25);
            simulation.awaitLeftOut(4, WAIT);
            handovers(simulation, 25);
            assertTrue(simulation.node(4).movesUndecided() > 0, "the node that was cut off had its moves decided");
            var heard = simulation.node(4).glance().height();
            var decided = simulation.node(0).glance().height();
            assertTrue(decided > heard + 2, "the node that was cut off had block " + heard + " of " + decided);
            simulation.heal();
            // until here it has run the entities that it owned when it was cut off
            simulation.stop(4);
            simulation.restart(4, WAIT);
            handovers(simulation, 50);
            var tally = settle(simulation);
            assertEquals(0, tally.waitingForAStoppedNode());
            assertEquals(ENTITIES, tally.run() + tally.neverMovedAndGone());
        }
    }

    /** The three ways to go wrong that the tests above would have to notice. */
    @ParameterizedTest
    @EnumSource(value = OwnershipNode.Fault.class, mode = EnumSource.Mode.EXCLUDE, names = "NONE")
    void aNodeThatBreaksTheRulesIsNoticed(OwnershipNode.Fault fault, @WorkDirectory Path dir) throws Exception {
        var settings = OwnershipSimulation.Settings.of(NODES, ENTITIES).withFault(fault);
        try (var simulation = OwnershipSimulation.start(dir, settings)) {
            crossing(simulation, 0);
            if (fault == OwnershipNode.Fault.DROPS_WHAT_IT_IS_GIVEN) {
                var error = assertThrows(AssertionError.class, () -> simulation.settle(WAIT));
                assertTrue(error.getMessage().contains("not where they have to be"), error::getMessage);
            } else {
                assertTrue(OwnershipSimulation.await(WAIT, () -> !simulation.history().violations().isEmpty()),
                           "nothing was noticed");
                assertThrows(AssertionError.class, simulation::requireSound);
            }
        }
    }

    private static OwnershipSimulation start(Path dir, Duration roundTrip) throws InterruptedException {
        return OwnershipSimulation.start(dir, OwnershipSimulation.Settings.of(NODES, ENTITIES)
                                                                          .withRoundTrip(roundTrip));
    }

    /** Wait for this many more entities to go from one node to another. */
    private static void handovers(OwnershipSimulation simulation, int more) {
        var enough = simulation.handovers() + more;
        assertTrue(OwnershipSimulation.await(WAIT, () -> simulation.handovers() >= enough),
                   () -> "too few entities changed nodes: " + simulation.report() + simulation.cluster().states());
    }

    private static void crossing(OwnershipSimulation simulation, int index) {
        assertTrue(OwnershipSimulation.await(WAIT, () -> simulation.node(index).movesUndecided() > 0),
                   "no entity was leaving the node");
    }

    private static void stopWhileCrossing(OwnershipSimulation simulation, int index) {
        crossing(simulation, index);
        simulation.stop(index);
    }

    private static OwnershipSimulation.Tally settle(OwnershipSimulation simulation) {
        var report = simulation.report();
        var tally = simulation.settle(WAIT);
        log.info("{} {}", report, tally);
        simulation.requireSound();
        return tally;
    }
}
