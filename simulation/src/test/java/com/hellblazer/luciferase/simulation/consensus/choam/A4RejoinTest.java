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
 * run on without it. These are the outcomes that repeat; {@code OutcomeMeasurementTest} counts the ones that do not, for
 * a member stopped while it was running.
 * <p>
 * "Caught up" is that its state holds a transaction submitted after it started, its ledger equals every other member's,
 * with no transaction applied more often than it was submitted, and its {@code currentHeight()} is at least the others'
 * from before that transaction. From Delos 0.5.2 the first block after genesis is always a checkpoint, and a joiner
 * restores the newest checkpoint that enough members hold.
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
            assertCaughtUp(scenario, node);
        }
    }

    /**
     * On Delos 0.5.1 such a member restored the ledger, left its head at genesis and processed no block again. It takes
     * two checkpoints after genesis to set that up: the member synchronizes from the newest checkpoint block, the oldest
     * block gossip holds, and does not hold the checkpoint before it.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberThatAnchorsOnACheckpointBlockCatchesUp(@TempDir Path dir) throws Exception {
        try (var restored = new LogWatch("com.hellblazer.delos.choam.CHOAM");
             var scenario = RejoinScenario.awayFromTheStart(dir, CHECKPOINTING)) {
            scenario.load(8);
            var first = scenario.awaitCheckpointAbove(1);
            scenario.awaitCheckpointAbove(first);

            var node = scenario.restart(ON_CHECKPOINT);

            assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20,
                                              () -> !node.ledger().restoredHeights().isEmpty()
                                              && restored.containing("Restored to: ")
                                                         .stream()
                                                         .anyMatch(m -> m.contains("on: " + node.member().getId()))),
                       "no checkpoint was restored: " + node.choam().logState());
            assertCaughtUp(scenario, node);
        }
    }

    private static void assertCaughtUp(RejoinScenario scenario, ChoamCluster.Node node) {
        var cluster = scenario.cluster();
        var survivor = scenario.survivor();
        var others = height(survivor);
        var txn = cluster.firstDecided(survivor, WAIT);
        assertTrue(txn >= 0, "the others decided nothing: " + cluster.states());
        assertTrue(cluster.awaitApplied(List.of(node), List.of(txn), WAIT),
                   "the member did not apply it: " + cluster.states());
        assertTrue(cluster.awaitSameState(cluster.running(), WAIT), "the ledgers differ: " + cluster.states());
        assertTrue(height(node) >= others, "height: " + node.choam().logState());
        assertEquals(RejoinScenario.MEMBERS, cluster.running().size(), "every member is compared");
        var expected = survivor.ledger().applications();
        for (var member : cluster.running()) {
            var applications = member.ledger().applications();
            assertEquals(expected, applications, "the ledger of " + member.member().getId());
            applications.forEach((id, places) -> {
                assertEquals(places.stream().distinct().count(), places.size(),
                             "transaction " + id + " applied again at a place: " + places);
                assertTrue(places.size() <= cluster.submissions(id),
                           "transaction " + id + " applied more often than submitted: " + places);
            });
        }
    }
}
