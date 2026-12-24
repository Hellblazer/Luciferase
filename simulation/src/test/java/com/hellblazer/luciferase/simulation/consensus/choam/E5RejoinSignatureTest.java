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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, E5: the "failed signature verification" message in a member that rejoins.
 * <p>
 * A committee member signs its units with the consensus key it generated for the view. The key is held in memory only,
 * so a restarted member has a new one. If the view that seated it is still current when it comes back, the view lists
 * the old public key, and the first unit it makes does not verify. What happens afterwards is measured by
 * {@code OutcomeMeasurementTest}.
 *
 * @author hal.hildebrand
 */
class E5RejoinSignatureTest {

    private static final Duration WAIT    = Duration.ofSeconds(20);
    private static final String   MESSAGE = "failed signature verification";

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void onDelos051AMemberBackInTheViewThatSeatedItCannotVerifyItsOwnUnit(@TempDir Path dir) throws Exception {
        try (var creator = new LogWatch("com.hellblazer.delos.ethereal.Creator");
             var cluster = ChoamCluster.builder(dir).members(5).start()) {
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
            cluster.stop(victim.index());
            assertTrue(cluster.awaitViews(WAIT), "not removed: " + cluster.states());
            assertEquals(0, creator.containing(MESSAGE).size(), "no member had failed to verify before");

            var node = cluster.restart(victim.index(), victim.member(), false);

            assertTrue(Utils.waitForCondition((int) WAIT.toMillis(), 20, () -> !creator.containing(MESSAGE).isEmpty()),
                       "no unit failed to verify: " + node.choam().logState());
            var message = creator.containing(MESSAGE).getFirst();
            assertTrue(message.contains("on: " + node.member().getId()), "another member's unit: " + message);
        }
    }
}
