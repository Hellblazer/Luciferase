/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.hellblazer.luciferase.simulation.consensus.choam.RejoinScenario.Anchor.NATURAL;
import static com.hellblazer.luciferase.simulation.consensus.choam.RejoinScenario.Anchor.ON_CHECKPOINT;
import static com.hellblazer.luciferase.simulation.consensus.choam.RejoinScenario.height;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, A4: a member that starts with an empty block store and an identity read from disk while the group has
 * run on without it. These are the outcomes that repeat; {@code OutcomeMeasurementTest} counts the ones that do not, for
 * a member stopped while it was running.
 * <p>
 * "Caught up" is that its state holds a transaction submitted after it started, its ledger equals every other member's,
 * with no transaction applied more often than it was submitted, and its {@code currentHeight()} is at least the others'
 * from before that transaction. From Delos 0.5.2 the first block after genesis is always a checkpoint. From Delos 0.5.3 a
 * joiner goes on from the genesis while there is no later checkpoint, and otherwise restores the newest checkpoint that
 * enough members hold (Delos ADR-0020, "Taking the genesis"). That it chooses that checkpoint by itself is shown by
 * {@link #aMemberAwayWhileALaterCheckpointIsMadeRestoresItAndCatchesUp}.
 *
 * <p>
 * The method with the longest wait runs last. The order dates from when this class ran in CI beside other test JVMs,
 * whose load changed while it ran.
 *
 * @author hal.hildebrand
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class A4RejoinTest {

    /**
     * A checkpoint is made at the start of each view, so how soon the next one comes is how long a view lasts. The epochs
     * are as short as Ethereal allows (11 units) and a view has two.
     */
    private static final ChoamSettings CHECKPOINTING = ChoamSettings.standard()
                                                                    .withEpochs(11, 2)
                                                                    .withCheckpointDelta(1);

    /**
     * Every wait a test here makes ends by this deadline, counted from its start, so that it fails with its own message
     * and not at its hang guard of 60 s. The waits of the cluster's start and of a restart, and the close, have their
     * own bounds.
     */
    private static final Duration BUDGET = Duration.ofSeconds(45);

    private final long deadline = System.nanoTime() + BUDGET.toNanos();

    @BeforeAll
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    static void warmUp() throws IOException, InterruptedException {
        ChoamCluster.warmUp();
    }

    /**
     * A member that was away from the start, with a checkpoint delta that the test never reaches, so that block 1 is the
     * only checkpoint. It goes on from the genesis and replays the blocks, and restores nothing (Delos ADR-0020, "Taking
     * the genesis", lines 46-52: "A member goes on from the genesis itself only while no block after it can be gone").
     * On Delos 0.5.2 it restored the checkpoint at block 1.
     */
    @Test
    @Order(1)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberAwayFromTheStartGoesOnFromTheGenesisAndCatchesUp(@WorkDirectory Path dir) throws Exception {
        try (var scenario = RejoinScenario.absentFromTheStart(dir, ChoamSettings.standard())) {
            scenario.endBy(deadline);
            scenario.load(8);

            var node = scenario.restart(NATURAL);

            assertEquals(scenario.id(), node.member().getId(), "the same member digest, read from disk");
            assertCaughtUp(scenario, node);
            assertEquals(List.of(), node.ledger().restoredHeights(), "the checkpoints it restored");
        }
    }

    /**
     * A member that was away while the group made a checkpoint after the first one: with nothing queued for it, it takes
     * the genesis, restores a later checkpoint and goes on from there.
     */
    @Test
    @Order(3)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberAwayWhileALaterCheckpointIsMadeRestoresItAndCatchesUp(@WorkDirectory Path dir) throws Exception {
        try (var restored = new LogWatch("com.hellblazer.delos.choam.CHOAM");
             var scenario = RejoinScenario.absentFromTheStart(dir, CHECKPOINTING)) {
            scenario.endBy(deadline);
            var before = scenario.load(1);
            var later = scenario.awaitCheckpointAbove(scenario.survivor().ledger().height());
            scenario.phase("later checkpoint");

            var node = scenario.restart(NATURAL);

            awaitRestore(scenario, restored, node);
            assertEquals(1, node.ledger().restoredHeights().size(), "one checkpoint: " + node.choam().logState());
            assertTrue(node.ledger().restoredHeights().getFirst() >= later,
                       "it restored the checkpoint at " + node.ledger().restoredHeights() + ", not one from " + later);
            var held = node.ledger().restoredTransactions().getFirst();
            assertTrue(held.containsAll(before), "the restored checkpoint does not hold " + before + ": " + held);
            assertCaughtUp(scenario, node);
            scenario.phase("caught up");
        }
    }

    /**
     * On Delos 0.5.1 such a member restored the ledger, left its head at genesis and processed no block again. It takes
     * two checkpoints after genesis to set that up: the member synchronizes from the newest checkpoint block, the oldest
     * block gossip holds, and does not hold the checkpoint before it. Block 1 is the first of the two.
     */
    @Test
    @Order(2)
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberThatAnchorsOnACheckpointBlockCatchesUp(@WorkDirectory Path dir) throws Exception {
        try (var restored = new LogWatch("com.hellblazer.delos.choam.CHOAM");
             var scenario = RejoinScenario.absentFromTheStart(dir, CHECKPOINTING)) {
            scenario.endBy(deadline);
            // a checkpoint above the block that applied it holds it, whatever other blocks there are
            var before = scenario.load(1);
            scenario.awaitCheckpointAbove(scenario.survivor().ledger().height());
            scenario.phase("second checkpoint");

            var node = scenario.restart(ON_CHECKPOINT);

            awaitRestore(scenario, restored, node);
            assertEquals(List.of(scenario.anchorHeight()), node.ledger().restoredHeights(),
                         "it restored the checkpoint queued as its anchor");
            var held = node.ledger().restoredTransactions().getFirst();
            assertTrue(held.containsAll(before),
                       "the restored checkpoint does not hold " + before + ": " + held);
            scenario.phase("anchor restored");
            assertCaughtUp(scenario, node);
            scenario.phase("caught up");
        }
    }

    /** The restorer has been called and CHOAM has said it restored. */
    private static void awaitRestore(RejoinScenario scenario, LogWatch restored, ChoamCluster.Node node) {
        assertTrue(Utils.waitForCondition((int) scenario.left().toMillis(), 20,
                                          () -> !node.ledger().restoredHeights().isEmpty()
                                          && restored.containing("Restored to: ")
                                                     .stream()
                                                     .anyMatch(m -> m.contains("on: " + node.member().getId()))),
                   "no checkpoint was restored: " + node.choam().logState());
    }

    private static void assertCaughtUp(RejoinScenario scenario, ChoamCluster.Node node) {
        var cluster = scenario.cluster();
        var survivor = scenario.survivor();
        var others = height(survivor);
        var txn = cluster.firstDecided(survivor, scenario.left());
        assertTrue(txn >= 0, "the others decided nothing: " + cluster.states());
        assertTrue(cluster.awaitApplied(List.of(node), List.of(txn), scenario.left()),
                   "the member did not apply it: " + cluster.states());
        assertEquals(RejoinScenario.MEMBERS, cluster.running().size(), "every member is compared");
        // The ledgers are read one after another and a transaction asked for above may still be on its way to some of
        // them, so they are read until one pass finds them all the same, and that pass is what is checked.
        var ledgers = new AtomicReference<List<Map<Long, List<LedgerExecutor.Place>>>>();
        assertTrue(Utils.waitForCondition((int) scenario.left().toMillis(), 20, () -> {
            ledgers.set(cluster.running().stream().map(n -> n.ledger().applications()).toList());
            return ledgers.get().stream().distinct().count() == 1;
        }), "the ledgers differ: " + ledgers.get() + cluster.states());
        assertTrue(height(node) >= others, "height: " + node.choam().logState());
        ledgers.get().getFirst().forEach((id, places) -> {
            assertEquals(places.stream().distinct().count(), places.size(),
                         "transaction " + id + " applied again at a place: " + places);
            assertTrue(places.size() <= cluster.submissions(id),
                       "transaction " + id + " applied more often than submitted: " + places);
        });
    }
}
