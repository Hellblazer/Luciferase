/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cluster that phase 1 of RDR-025 measures: CHOAM nodes on real Fireflies views.
 *
 * @author hal.hildebrand
 */
class ChoamClusterTest {

    private static final Duration WAIT = Duration.ofSeconds(30);

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void fourNodesDrivenByFirefliesViewsKeepOneLog(@TempDir Path dir) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).start()) {
            var ids = new ArrayList<Long>();
            for (long id = 0; id < 20; id++) {
                cluster.node((int) (id % 4)).submit(id, 64, WAIT);
                ids.add(id);
            }

            assertTrue(cluster.awaitApplied(cluster.nodes(), ids, WAIT), "not applied: " + cluster.states());
            assertTrue(cluster.awaitSameState(cluster.nodes(), WAIT), "the ledgers differ: " + cluster.states());
            var view = cluster.node(0).applied().getLast().diadem();
            var members = cluster.nodes().stream().map(n -> n.member().getId()).collect(Collectors.toSet());
            for (var node : cluster.nodes()) {
                assertEquals(view, node.applied().getLast().diadem(), "every node's CHOAM was given the same view");
                assertEquals(members, ChoamCluster.members(node.applied().getLast().context()));
            }
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aMemberRebuiltFromItsFilesKeepsItsIdentity(@TempDir Path dir) throws Exception {
        var files = dir.resolve("identity");
        final var created = DiskIdentity.create(files, new SecureRandom());
        var id = created.member().getId();
        var signature = created.member().sign("before");
        created.close();

        try (var loaded = DiskIdentity.load(files, new SecureRandom())) {
            assertEquals(id, loaded.member().getId(), "the digest");
            assertTrue(loaded.member().verify(signature, "before"), "a signature made before the reload");
            var signedAfter = loaded.member().sign("after");
            assertTrue(loaded.member().verify(signedAfter, "after"), "a signature made after the reload");

            // and it is a member that CHOAM can run with
            try (var cluster = ChoamCluster.builder(dir).diskMember(loaded).start()) {
                var disk = cluster.nodes().stream().filter(n -> n.member().getId().equals(id)).findFirst().orElseThrow();
                disk.submit(1, 64, WAIT);
                assertTrue(cluster.awaitApplied(cluster.nodes(), List.of(1L), WAIT), cluster.states());
            }
        }
    }
}
