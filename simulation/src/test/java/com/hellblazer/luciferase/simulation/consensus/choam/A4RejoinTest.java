/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.hellblazer.luciferase.simulation.consensus.choam.RejoinScenario.Anchor.NATURAL;
import static com.hellblazer.luciferase.simulation.consensus.choam.RejoinScenario.Anchor.ON_CHECKPOINT;
import static com.hellblazer.luciferase.simulation.consensus.choam.RejoinScenario.WAIT;
import static com.hellblazer.luciferase.simulation.consensus.choam.RejoinScenario.height;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, A4: a member that starts with an empty block store and an identity read from disk while the group has
 * run on without it. These are the outcomes that repeat; {@code A4RejoinMeasurementTest} counts the ones that do not,
 * for a member stopped while it was running.
 * <p>
 * "Caught up" is that its state holds a transaction submitted after it started and equals the others' state, with its
 * {@code currentHeight()} at least theirs from before that transaction.
 *
 * @author hal.hildebrand
 */
class A4RejoinTest {

    private static final ChoamSettings CHECKPOINTING = ChoamSettings.standard()
                                                                    .withEpochs(20, 2)
                                                                    .withCheckpointDelta(1);

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberThatStartsBeforeAnyCheckpointCatchesUp(@TempDir Path dir) throws Exception {
        try (var scenario = RejoinScenario.awayFromTheStart(dir, ChoamSettings.standard())) {
            scenario.load(8);

            var node = scenario.restart(NATURAL);

            assertEquals(scenario.id(), node.member().getId(), "the same member digest, read from disk");
            var survivor = scenario.survivor();
            var others = height(survivor);
            var txn = scenario.cluster().firstDecided(survivor, WAIT);
            assertTrue(txn >= 0, "the others decided nothing: " + scenario.cluster().states());
            assertTrue(scenario.cluster().awaitApplied(List.of(node), List.of(txn), WAIT),
                       "the member did not apply it: " + scenario.cluster().states());
            assertTrue(scenario.cluster().awaitSameState(scenario.cluster().running(), WAIT),
                       "the ledgers differ: " + scenario.cluster().states());
            assertTrue(height(node) >= others, "height: " + node.choam().logState());
            assertEquals(List.of(), node.ledger().restoredHeights(), "there was no checkpoint to restore");
        }
    }

    /**
     * Pins a failure of Delos 0.5.1. The member synchronizes from a checkpoint block when that is the oldest block gossip
     * holds. {@code StateRestorer} then looks up the checkpoint before it, which the member does not hold, so it
     * restores the ledger and leaves the head at genesis, and processes no block again. It takes two checkpoints: with
     * only one, the checkpoint before it is genesis, which the member has.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void onDelos051AMemberThatAnchorsOnACheckpointBlockStaysAtGenesis(@TempDir Path dir) throws Exception {
        try (var restored = new LogWatch("com.hellblazer.delos.choam.CHOAM");
             var scenario = RejoinScenario.awayFromTheStart(dir, CHECKPOINTING)) {
            scenario.load(8);
            var first = scenario.awaitCheckpointAbove(0);
            scenario.awaitCheckpointAbove(first);

            var node = scenario.restart(ON_CHECKPOINT);

            assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20,
                                              () -> !node.ledger().restoredHeights().isEmpty()
                                              && restored.containing("Restored to: ")
                                                         .stream()
                                                         .anyMatch(m -> m.contains("on: " + node.member().getId()))),
                       "no checkpoint was restored: " + node.choam().logState());
            var survivor = scenario.survivor();
            var others = height(survivor);
            var moved = Utils.waitForCondition(8_000, 20, () -> height(node) > 0 || height(survivor) >= others + 10);
            assertEquals(0, height(node),
                         "the member's head moved (others moved=" + moved + "): " + node.choam().logState());
            assertTrue(node.ledger().distinct() < survivor.ledger().distinct() || !node.choam().active(),
                       "the member holds what the others hold: " + node.choam().logState());
        }
    }
}
