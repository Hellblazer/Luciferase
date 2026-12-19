/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 1c (Luciferase-rfxk9.3): the demo's trajectory does not depend on the order the tick visits
 * leaves in.
 * <p>
 * Before this step the behaviours drew from shared random streams and summed over neighbours in store order, so
 * the trajectory followed the iteration order of the grid's map: going from 48 to 6 leaves changed it with no
 * change of ownership (PR 363 review). Per-entity random streams and id-ordered results remove that. The run
 * covers the first split and the first collapse, where entities change owner.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridVisitOrderTest {

    private static final int TICKS = 260;

    @Test
    void theTrajectoryDoesNotChangeWhenLeavesAreVisitedInAnotherOrder() {
        var gridOrder = trajectory(null);
        assertTrue(gridOrder.splits() > 0, "the run must split, or ownership never changes");
        assertTrue(gridOrder.collapses() > 0, "the run must collapse, or the collapse path is not covered");

        var byIdAscending  = trajectory(Comparator.comparing(EnhancedBubble::id));
        var byIdDescending = trajectory(Comparator.comparing(EnhancedBubble::id).reversed());
        var shuffled       = trajectory(Comparator.comparingInt((EnhancedBubble b) -> b.id().hashCode() * 0x9E3779B1));

        for (var other : List.of(byIdAscending, byIdDescending, shuffled)) {
            int first = firstDifference(gridOrder.digests(), other.digests());
            assertEquals(-1, first, "the trajectory first differs at tick " + (first + 1)
                                    + " (digest of ids, positions, velocities and owners)");
            assertEquals(gridOrder.splits(), other.splits());
            assertEquals(gridOrder.collapses(), other.collapses());
        }
    }

    /** Index of the first tick whose digests differ, or -1 when the runs are equal. */
    private static int firstDifference(List<String> a, List<String> b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            if (!a.get(i).equals(b.get(i))) {
                return i;
            }
        }
        return a.size() == b.size() ? -1 : Math.min(a.size(), b.size());
    }

    private record Run(List<String> digests, int splits, int collapses) {}

    /** Per-tick digest of every entity's id, position, velocity and owning leaf, for a run that visits leaves in {@code order}. */
    private static Run trajectory(Comparator<EnhancedBubble> order) {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            sim.setVisitOrder(order);
            var digests = new ArrayList<String>();
            for (int t = 1; t <= TICKS; t++) {
                sim.tick();
                digests.add(digest(sim));
            }
            return new Run(digests, sim.splitsSucceeded(), sim.collapsesSucceeded());
        }
    }

    private static String digest(PredatorPreyGridSimulation sim) {
        var all = new TreeMap<String, String>();
        for (var entry : sim.grid().getBubblesWithKeys().entrySet()) {
            for (var r : entry.getValue().getAllEntityRecords()) {
                var p = r.position();
                var v = r.velocity();
                all.put(r.id(), r.id() + " " + Float.floatToRawIntBits(p.x) + " " + Float.floatToRawIntBits(p.y) + " "
                                + Float.floatToRawIntBits(p.z) + " " + Float.floatToRawIntBits(v.x) + " "
                                + Float.floatToRawIntBits(v.y) + " " + Float.floatToRawIntBits(v.z) + " in " + entry.getKey());
            }
        }
        try {
            var md = MessageDigest.getInstance("SHA-256");
            md.update(("bubbles=" + sim.grid().getBubbleCount() + "\n").getBytes(StandardCharsets.UTF_8));
            for (var line : all.values()) {
                md.update((line + "\n").getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
