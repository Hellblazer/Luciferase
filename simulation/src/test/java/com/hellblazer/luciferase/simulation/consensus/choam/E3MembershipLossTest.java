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
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.hellblazer.luciferase.simulation.consensus.choam.RejoinScenario.height;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-025 phase 1, E3: four members falling to two. The case of four falling to three depends on timing and is counted
 * by {@code OutcomeMeasurementTest}.
 *
 * @author hal.hildebrand
 */
class E3MembershipLossTest {

    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final Duration NONE = Duration.ofSeconds(5);

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aSplitOfTwoAndTwoDecidesNothingAndGoesOnWithTheSameLogOnceHealed(@TempDir Path dir) throws Exception {
        var routers = new PartitionableRouters();
        try (var cluster = ChoamCluster.builder(dir).routers(routers).start()) {
            load(cluster, 10);
            var first = cluster.node(0);
            var second = cluster.node(2);

            routers.split(List.of(cluster.node(0).member().getId(), cluster.node(1).member().getId()));
            assertEquals(-1, cluster.firstDecided(first, NONE), "the first side decided: " + cluster.states());
            assertEquals(-1, cluster.firstDecided(second, NONE), "the second side decided: " + cluster.states());

            routers.heal();
            var one = cluster.firstDecided(first, WAIT);
            var other = cluster.firstDecided(second, WAIT);
            assertTrue(one >= 0 && other >= 0, "nothing was decided after healing: " + cluster.states());
            assertTrue(cluster.awaitApplied(cluster.nodes(), List.of(one, other), WAIT), cluster.states());
            assertTrue(cluster.awaitSameState(cluster.nodes(), WAIT), "the logs differ: " + cluster.states());
        }
    }

    /** The two that stay are too few to decide, and too few to give a returning member a state to start from. */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void onDelos051TwoOfFourBackWithEmptyStoresAndTheirIdentitiesDoNotGoOn(@TempDir Path dir) throws Exception {
        var files = List.of(dir.resolve("first"), dir.resolve("second"));
        var disks = new ArrayList<DiskIdentity>();
        var reloaded = new ArrayList<DiskIdentity>();
        files.forEach(f -> disks.add(DiskIdentity.create(f, new SecureRandom())));
        var builder = ChoamCluster.builder(dir);
        disks.forEach(builder::diskMember);
        try (var cluster = builder.start()) {
            var gone = disks.stream().map(d -> cluster.nodeOf(d.member().getId()).index()).toList();
            var ids = disks.stream().map(d -> d.member().getId()).toList();
            var survivor = cluster.nodes().stream().filter(n -> !gone.contains(n.index())).findFirst().orElseThrow();
            load(cluster, 10);

            gone.forEach(cluster::stop);
            disks.forEach(DiskIdentity::close);
            disks.clear();
            assertEquals(-1, cluster.firstDecided(survivor, NONE), "two of four decided: " + cluster.states());
            var at = height(survivor);

            var returned = new ArrayList<ChoamCluster.Node>();
            for (int i = 0; i < 2; i++) {
                reloaded.add(DiskIdentity.load(files.get(i), new SecureRandom()));
                assertEquals(ids.get(i), reloaded.getLast().member().getId(), "the identity on disk");
                returned.add(cluster.restart(gone.get(i), reloaded.getLast().member(), false));
            }

            assertEquals(-1, cluster.firstDecided(survivor, Duration.ofSeconds(10)), cluster.states());
            assertEquals(at, height(survivor), "the survivor's log went on: " + cluster.states());
            for (var node : returned) {
                assertEquals(-1, height(node), "a returned member has a log: " + node.choam().logState());
            }
        } finally {
            disks.forEach(DiskIdentity::close);
            reloaded.forEach(DiskIdentity::close);
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void onDelos051TwoNewIdentitiesAreNotAdmittedInPlaceOfTwoLost(@TempDir Path dir) throws Exception {
        try (var cluster = ChoamCluster.builder(dir).start()) {
            load(cluster, 10);
            var survivor = cluster.node(0);
            cluster.stop(2);
            cluster.stop(3);
            assertEquals(-1, cluster.firstDecided(survivor, NONE), "two of four decided: " + cluster.states());

            var newcomers = List.of(cluster.newIdentity(), cluster.newIdentity());
            cluster.rejoin(2, newcomers.get(0), false).choam().start();
            cluster.rejoin(3, newcomers.get(1), false).choam().start();

            var admitted = Utils.waitForCondition(10_000, 100, () -> {
                var members = ChoamCluster.members(survivor.view().getContext());
                return newcomers.stream().anyMatch(n -> members.contains(n.getId()));
            });
            assertFalse(admitted, "a new identity was admitted to the view");
            assertEquals(-1, cluster.firstDecided(survivor, NONE), cluster.states());
        }
    }

    private void load(ChoamCluster cluster, int count) {
        var ids = new ArrayList<Long>();
        for (long id = 0; id < count; id++) {
            cluster.node((int) (id % 4)).submit(id, 64, WAIT);
            ids.add(id);
        }
        assertTrue(cluster.awaitApplied(cluster.nodes(), ids, WAIT), "not applied: " + cluster.states());
    }
}
