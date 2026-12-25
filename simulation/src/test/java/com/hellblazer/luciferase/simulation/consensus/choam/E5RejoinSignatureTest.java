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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, E5: a member that restarts in the view that seated it.
 * <p>
 * A committee member signs its units with the consensus key it generated for the view. On Delos 0.5.1 the key was held
 * in memory only, so a restarted member had a new one, the view listed the old public key, and the member's first unit
 * did not verify. From Delos 0.5.2 the member keeps the key, and the log of what it signed with it, beside its block
 * store, and a member that restarts from those takes up its seat.
 *
 * @author hal.hildebrand
 */
class E5RejoinSignatureTest {

    private static final Duration      WAIT       = Duration.ofSeconds(20);
    private static final String        UNVERIFIED = "failed signature verification";
    /** Enough epochs that the view which seated the member is still current when it is back. */
    private static final ChoamSettings LONG_VIEWS = ChoamSettings.standard().withEpochs(33, 120);

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRestartedFromItsStoresTakesUpItsSeatAgain(@TempDir Path dir) throws Exception {
        try (var creator = new LogWatch("com.hellblazer.delos.ethereal.Creator");
             var producer = new LogWatch("com.hellblazer.delos.choam.Producer");
             var choam = new LogWatch("com.hellblazer.delos.choam.CHOAM");
             var cluster = ChoamCluster.builder(dir).members(5).settings(LONG_VIEWS).start()) {
            var victim = cluster.nodes()
                                .stream()
                                .filter(n -> n.choam().logState().contains("committee: Associate"))
                                .findFirst()
                                .orElseThrow();
            var survivor = cluster.nodes().stream().filter(n -> n != victim).findFirst().orElseThrow();
            var ids = new ArrayList<Long>();
            for (long id = 0; id < 10; id++) {
                ids.add(id);
            }
            assertTrue(cluster.submitUntilApplied(List.of(survivor), cluster.nodes(), ids, WAIT), cluster.states());
            var keys = cluster.consensusDirectory(victim.member().getId());
            assertTrue(Files.isDirectory(keys), "no consensus records beside the block store: " + keys);
            cluster.stop(victim.index());
            assertTrue(cluster.awaitViews(WAIT), "not removed: " + cluster.states());

            var node = cluster.restartFromStores(victim.index(), victim.member());

            var on = "on: " + node.member().getId();
            assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> producer.containing("Resumed view:")
                                                                                     .stream()
                                                                                     .anyMatch(m -> m.contains(on))),
                       "it did not take up its seat again: " + node.choam().logState() + " " + choam.containing(
                       "No consensus key"));
            assertTrue(node.choam().logState().contains("committee: Associate"), node.choam().logState());
            var txn = cluster.firstDecided(survivor, WAIT);
            assertTrue(txn >= 0, "the others decided nothing: " + cluster.states());
            assertTrue(cluster.awaitApplied(List.of(node), List.of(txn), WAIT),
                       "the member did not apply it: " + cluster.states());
            assertEquals(List.of(), creator.containing(UNVERIFIED), "a unit did not verify");
        }
    }
}
