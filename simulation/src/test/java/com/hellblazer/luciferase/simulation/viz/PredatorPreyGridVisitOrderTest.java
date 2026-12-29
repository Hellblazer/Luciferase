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
import java.util.function.Consumer;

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
        var gridOrder = trajectory(sim -> { });
        assertTrue(gridOrder.splits() > 0, "the run must split, or ownership never changes");
        assertTrue(gridOrder.collapses() > 0, "the run must collapse, or the collapse path is not covered");

        var byIdAscending  = trajectory(sim -> sim.setVisitOrder(Comparator.comparing(EnhancedBubble::id)));
        var byIdDescending = trajectory(sim -> sim.setVisitOrder(Comparator.comparing(EnhancedBubble::id).reversed()));
        // A fixed permutation of the leaves: ordered by a mix of the leaf's key, so it is the same on every run
        // (bubble ids are random, keys are not).
        var shuffled = trajectory(sim -> sim.setVisitOrder(Comparator.comparingLong(b -> leafMix(sim, b))));
        // The same with ghosts sent from bubble to bubble in that order, in place of the shared index.
        var exchanged = trajectory(sim -> {
            sim.setSensing(PredatorPreyGridSimulation.Sensing.EXCHANGED);
            sim.setVisitOrder(Comparator.comparingLong(b -> leafMix(sim, b)));
        });

        for (var other : List.of(byIdAscending, byIdDescending, shuffled, exchanged)) {
            assertSameTrajectory(gridOrder, other);
        }
    }

    /**
     * The order the store holds a bubble's entities in does not matter either: the tick senses a snapshot and
     * sorts nothing. Each run shuffles the records the store returns, with a different seed, before the snapshot is
     * taken; the shuffle is the same as a store that was filled in another order.
     */
    @Test
    void theTrajectoryDoesNotChangeWhenTheStoreHoldsEntitiesInAnotherOrder() {
        var plain = trajectory(sim -> { });
        for (long seed : new long[] { 5L, 6L, 7L }) {
            assertSameTrajectory(plain, trajectory(sim -> sim.setStoreOrderShuffle(seed)));
        }
    }

    /**
     * Within a bubble, the entities are visited in reverse id order, alone and together with the leaves in reverse
     * order. Sensing reads the snapshot and every move is applied after every decision, so the order of either
     * changes nothing; a tick that moves entities as it goes does not pass this, because a later entity then senses
     * an earlier one at its new position (the design step 1c left in place).
     */
    @Test
    void theTrajectoryDoesNotChangeWhenEntitiesWithinABubbleAreVisitedInReverse() {
        var plain = trajectory(sim -> { });
        Comparator<EnhancedBubble.EntityRecord> byId = Comparator.comparing(EnhancedBubble.EntityRecord::id);

        assertSameTrajectory(plain, trajectory(sim -> sim.setEntityOrder(byId.reversed())));
        assertSameTrajectory(plain, trajectory(sim -> {
            sim.setEntityOrder(byId.reversed());
            sim.setVisitOrder(Comparator.comparing(EnhancedBubble::id).reversed());
        }));
        // A fixed permutation of the entities, not only the reverse: ordered by a mix of the id.
        assertSameTrajectory(plain, trajectory(sim -> sim.setEntityOrder(
            Comparator.comparingLong((EnhancedBubble.EntityRecord r) -> r.id().hashCode() * 0x9E3779B97F4A7C15L))));
    }

    private static void assertSameTrajectory(Run expected, Run actual) {
        int first = firstDifference(expected.digests(), actual.digests());
        assertEquals(-1, first, "the trajectory first differs at tick " + (first + 1)
                                + " (digest of ids, positions, velocities and owners)");
        assertEquals(expected.splits(), actual.splits());
        assertEquals(expected.collapses(), actual.collapses());
    }

    /** A fixed function of a leaf's key and level (SplitMix64 finaliser), the same on every run. */
    private static long leafMix(PredatorPreyGridSimulation sim, EnhancedBubble bubble) {
        var key = sim.grid().getKeyForBubble(bubble.id());
        long z = key.getLowBits() * 0x9E3779B97F4A7C15L + key.getHighBits() * 0xC2B2AE3D27D4EB4FL + key.getLevel() + 17L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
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

    /** Per-tick digest of every entity's id, position, velocity and owning leaf, for a run set up by {@code setup}. */
    private static Run trajectory(Consumer<PredatorPreyGridSimulation> setup) {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            setup.accept(sim);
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
