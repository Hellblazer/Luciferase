/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.topology.Clearance;
import com.hellblazer.luciferase.simulation.behavior.DemoScale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 4 (Luciferase-rfxk9.9), Test Plan scenario 8, configuration half: the demo's R_max (45, the
 * pack hunters' radius, above the prey's 42) must be below the clearance of the smallest leaf present, and a
 * split that would break it is refused and counted.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class PredatorPreyGridClearanceTest {

    private static PredatorPreyGridSimulation.Config world(float worldSize) {
        var small = PredatorPreyGridSimulationTest.SMALL;
        return new PredatorPreyGridSimulation.Config(small.seed(), worldSize, small.groupCount(), small.preyPerGroup(),
                                                     small.groupSpread(), small.scatteredPrey(), small.predators(),
                                                     small.splitThreshold(), small.collapseThreshold(),
                                                     small.topologyCheckInterval(), small.minAgeTicks(),
                                                     small.maxRefinementLevels());
    }

    /** The default demo: six leaves of edge 1024 (clearance 591.2), children of edge 512 (295.6): R_max 147 passes. */
    @Test
    void theDefaultConfigurationPasses() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulation.Config.defaults())) {
            assertEquals(DemoScale.HUNTER_SENSING, sim.maxSensingRadius(),
                         "the largest radius over the prey's 105 and the hunters' 147");
            assertEquals(DemoScale.HUNTER_SENSING, sim.executor().maxSensingRadius(), "the split check uses the same R_max");
            assertEquals(6, sim.grid().getBubbleCount());
            assertEquals(591.2f, Clearance.ofSmallestLeaf(sim.grid()), 0.05f, "six leaves of edge 1024");
            assertEquals(295.6f, Clearance.ofEdge(512f), 0.05f, "their children, one refinement level");
            assertEquals(0L, sim.splitsRefusedByClearance());
        }
    }

    /** A world whose leaf clearance is at or below R_max fails construction, naming both numbers. */
    @Test
    void aWorldWhoseLeavesHaveTooLittleClearanceFailsConstruction() {
        // World 64: clearance 36.95, below R_max 45.
        var refused = assertThrows(IllegalArgumentException.class, () -> new PredatorPreyGridSimulation(world(64f)));
        assertTrue(refused.getMessage().contains("45.0"), "R_max is named: " + refused.getMessage());
        assertTrue(refused.getMessage().contains(Float.toString(Clearance.ofEdge(64f))),
                   "the clearance is named: " + refused.getMessage());
        assertTrue(refused.getMessage().contains("64.0"), "the world is named: " + refused.getMessage());
    }

    /** World 128 has clearance 73.9: accepted. */
    @Test
    void aWorldWithEnoughClearanceIsAccepted() {
        try (var sim = new PredatorPreyGridSimulation(world(128f))) {
            assertEquals(6, sim.grid().getBubbleCount());
            assertEquals(Clearance.ofEdge(128f), Clearance.ofSmallestLeaf(sim.grid()));
        }
    }

    /**
     * Every world size from 2 to 2^20 against R_max 45. The threshold is literal: a world below 128 has a leaf
     * clearance of at most 36.95 and is refused, 128 (73.9) and above is accepted.
     */
    @Test
    void worldsBelow128AreRefusedAndWorldsFrom128AreAccepted() {
        int refused = 0;
        int accepted = 0;
        for (float worldSize = 2f; worldSize <= 1048576f; worldSize *= 2) {
            var empty = new PredatorPreyGridSimulation.Config(7L, worldSize, 0, 0, 0.05f, 0, 0, 40, 16, 10, 20, 1);
            if (worldSize < 128f) {
                var e = assertThrows(IllegalArgumentException.class, () -> new PredatorPreyGridSimulation(empty),
                                     "world " + worldSize);
                assertTrue(e.getMessage().contains("45.0"), e.getMessage());
                assertTrue(e.getMessage().contains(Float.toString(Clearance.ofEdge(worldSize))), e.getMessage());
                refused++;
            } else {
                try (var sim = new PredatorPreyGridSimulation(empty)) {
                    // Half the clearance of a child leaf, from 45 up to the demo's 147.
                    float half = 0.5f * Clearance.ofEdge(worldSize / 2);
                    assertEquals(Math.max(45f, Math.min(DemoScale.HUNTER_SENSING, half)), sim.maxSensingRadius(),
                                 "world " + worldSize);
                    assertEquals(6, sim.grid().getBubbleCount(), "world " + worldSize);
                }
                accepted++;
            }
        }
        assertEquals(6, refused, "2, 4, 8, 16, 32, 64");
        assertEquals(14, accepted, "128 to 2^20");
    }

    /**
     * A world of 128 accepts R_max 45 for its leaves (clearance 73.9) but not for their children (edge 64,
     * clearance 36.95). A group crowds one leaf past the split threshold: at each topology check the demo skips the
     * leaf without building a proposal, so nothing is executed and nothing fails. The sum counter reports those
     * skips; the splitter's own refusal still enforces the bound for a proposal sent to the executor directly.
     */
    @Test
    void aSplitThatWouldBreakTheBoundIsNotProposedAndAProposalIsRefused() {
        // One group of 80 prey in a world of 128 and a split threshold of 40; a check every 10 ticks.
        var crowded = new PredatorPreyGridSimulation.Config(7L, 128f, 1, 80, 0.01f, 0, 0, 40, 16, 10, 20, 1);
        try (var sim = new PredatorPreyGridSimulation(crowded)) {
            int entities = sim.probe().accountantTotal();
            for (int i = 0; i < 30; i++) {
                sim.tick();
            }

            assertTrue(sim.splitsNotProposedForClearance() >= 1, "a crowded leaf was skipped at a check");
            assertEquals(0L, sim.executor().getMetrics().splitsRefusedByClearance(), "no proposal reached the splitter");
            assertEquals(sim.splitsNotProposedForClearance(), sim.splitsRefusedByClearance(),
                         "the sum counts the skips; the splitter's refusals are 0");
            assertEquals(0, sim.splitsSucceeded());
            assertEquals(0, sim.splitsFailed(), "a skipped split is not a failed split");
            assertEquals(6, sim.grid().getBubbleCount(), "the grid never changed");
            assertEquals(0L, sim.executor().getMetrics().getSplitMetrics().totalAttempts(), "no split was attempted");
            var probe = sim.probe();
            assertTrue(probe.consistent(), probe.toString());
            assertEquals(entities, probe.accountantTotal(), "no entity was lost");

            // The splitter enforces the same bound for a proposal that bypasses the demo's pre-check.
            long skipped = sim.splitsNotProposedForClearance();
            var leaf = sim.grid().getAllBubbles().iterator().next();
            var result = sim.executor().execute(new com.hellblazer.luciferase.simulation.topology.SplitProposal(
                java.util.UUID.randomUUID(), leaf.id(),
                new com.hellblazer.luciferase.simulation.topology.SplitPlane(new javax.vecmath.Point3f(1f, 0f, 0f), 0f),
                com.hellblazer.delos.cryptography.DigestAlgorithm.DEFAULT.getOrigin(), 1L));
            assertFalse(result.success());
            assertEquals(1L, sim.executor().getMetrics().splitsRefusedByClearance());
            assertEquals(skipped + 1, sim.splitsRefusedByClearance(), "the sum includes the splitter's refusal");
            assertEquals(6, sim.grid().getBubbleCount());
            assertTrue(sim.probe().consistent());
        }
    }
}
