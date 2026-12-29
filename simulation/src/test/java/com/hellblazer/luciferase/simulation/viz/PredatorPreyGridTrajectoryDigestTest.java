/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A digest of the demo's whole trajectory on the small configuration, so a change that is meant to leave the
 * results alone but changes their order, or any position or velocity, shows as a digest difference (Luciferase-ewa3t critique,
 * carried by the follow-up beads of RDR-024).
 * <p>
 * <b>What is hashed.</b> After every tick: the tick number and the bubble count, then every entity, in id order, as its id and the
 * raw bits of its position and velocity. The raw bits: a difference in the last place of one coordinate changes the digest.
 * The oracle test compares the grid with an unpartitioned run; this pins the grid run to itself across changes, which the oracle
 * cannot do for a change that moves both runs the same way (a different result order in {@code Perception}, say).
 * <p>
 * <b>One digest, two ways to sense.</b> The bubbles of the demo share one index over all entities; bubbles in different processes
 * exchange ghosts. The two must give the same run to the last bit, so both are held to the one constant, which was taken from
 * the exchange before the shared index existed.
 * <p>
 * <b>What a failure means.</b> The trajectory changed. If that was intended (a behaviour, the seed, the spawn, the tick order),
 * recompute the digest by running this test, check that the oracle test still passes, and replace the constant, saying why in the
 * commit. If it was not intended, the change is a defect. The run covers the first split (tick 10) and the first collapse (tick 180).
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class PredatorPreyGridTrajectoryDigestTest {

    /** Long enough to pass the first split (tick 10) and the first collapse (tick 180) of the small configuration. */
    private static final int TICKS = 240;

    /** SHA-256 over {@link #TICKS} ticks of {@link PredatorPreyGridSimulationTest#SMALL}, whichever way the bubbles sense one another. */
    private static final String SMALL = "9a650abfe4cc0b1e33aed49b64456c2476f8a012397e6cb9e3ebd21e8c6759f0";

    @Test
    void theSmallConfigurationTrajectoryDigestIsPinned() throws Exception {
        assertPinned(PredatorPreyGridSimulation.Sensing.SHARED);
    }

    @Test
    void exchangedGhostsGiveTheSameTrajectoryAsTheSharedIndex() throws Exception {
        assertPinned(PredatorPreyGridSimulation.Sensing.EXCHANGED);
    }

    private static void assertPinned(PredatorPreyGridSimulation.Sensing sensing) throws Exception {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            sim.setSensing(sensing);
            var digest = MessageDigest.getInstance("SHA-256");
            long firstSplit = -1;
            long firstCollapse = -1;
            for (int t = 1; t <= TICKS; t++) {
                sim.tick();
                if (firstSplit < 0 && sim.splitsSucceeded() > 0) {
                    firstSplit = t;
                }
                if (firstCollapse < 0 && sim.collapsesSucceeded() > 0) {
                    firstCollapse = t;
                }
                update(digest, sim, t);
            }
            assertEquals(10L, firstSplit, "the run passes the first split, or the digest says nothing about topology changes");
            assertEquals(180L, firstCollapse, "and the first collapse");
            assertEquals(sensing == PredatorPreyGridSimulation.Sensing.EXCHANGED, sim.grid().getAllBubbles().stream()
                                                                                     .anyMatch(b -> sim.ghostsHeld(b.id()) > 0),
                         "only bubbles that exchange ghosts hold any");
            assertEquals(SMALL, HexFormat.of().formatHex(digest.digest()),
                         "the trajectory changed; see the class comment");
        }
    }

    private static void update(MessageDigest digest, PredatorPreyGridSimulation sim, int tick) {
        var byId = new TreeMap<String, String>();
        for (var bubble : sim.grid().getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                var p = r.position();
                var v = r.velocity();
                byId.put(r.id(), r.id() + " " + Float.floatToRawIntBits(p.x) + " " + Float.floatToRawIntBits(p.y) + " "
                                 + Float.floatToRawIntBits(p.z) + " " + Float.floatToRawIntBits(v.x) + " "
                                 + Float.floatToRawIntBits(v.y) + " " + Float.floatToRawIntBits(v.z));
            }
        }
        digest.update(("T" + tick + " bubbles=" + sim.grid().getBubbleCount() + "\n").getBytes(StandardCharsets.UTF_8));
        for (var line : byId.values()) {
            digest.update((line + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }
}
