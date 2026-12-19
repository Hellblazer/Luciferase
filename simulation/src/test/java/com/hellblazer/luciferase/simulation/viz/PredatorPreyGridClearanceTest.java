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
        return new PredatorPreyGridSimulation.Config(small.seed(), worldSize, small.herdCount(), small.preyPerHerd(),
                                                     small.scatteredPrey(), small.predators(), small.splitThreshold(),
                                                     small.collapseThreshold(), small.topologyCheckInterval(),
                                                     small.minAgeTicks(), small.maxRefinementLevels(),
                                                     small.herdHopTicks());
    }

    /** The default demo: six leaves of edge 512 (clearance 295.6), children of edge 256 (147.8): R_max 45 passes. */
    @Test
    void theDefaultConfigurationPasses() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulation.Config.defaults())) {
            assertEquals(45f, sim.maxSensingRadius(), "the largest radius over the prey's 42 and the hunters' 45");
            assertEquals(45f, sim.executor().maxSensingRadius(), "the split check uses the same R_max");
            assertEquals(6, sim.grid().getBubbleCount());
            assertTrue(Clearance.allows(sim.maxSensingRadius(), Clearance.ofSmallestLeaf(sim.grid())));
            assertTrue(Clearance.allows(sim.maxSensingRadius(), Clearance.ofEdge(256f)), "and so do the children");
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
     * A world of 128 accepts R_max 45 for its leaves (clearance 73.9) but not for their children (edge 64,
     * clearance 36.95). A herd crowds one leaf past the split threshold: the demo asks for a split, the split
     * is refused and counted, the grid keeps its six leaves and no entity is lost.
     */
    @Test
    void aSplitThatWouldBreakTheBoundIsRefusedAndCounted() {
        // One herd of 80 prey in a world of 128 and a split threshold of 40; a check every 10 ticks.
        var crowded = new PredatorPreyGridSimulation.Config(7L, 128f, 1, 80, 0, 0, 40, 16, 10, 20, 1, 40);
        try (var sim = new PredatorPreyGridSimulation(crowded)) {
            int entities = sim.probe().accountantTotal();
            for (int i = 0; i < 30; i++) {
                sim.tick();
            }

            assertTrue(sim.splitsRefusedByClearance() >= 1, "a split was asked for and refused");
            assertEquals(0, sim.splitsSucceeded());
            assertEquals(sim.splitsRefusedByClearance(), sim.splitsFailed(), "every failed split here is a refusal");
            assertEquals(6, sim.grid().getBubbleCount(), "the grid never changed");
            var probe = sim.probe();
            assertTrue(probe.consistent(), probe.toString());
            assertEquals(entities, probe.accountantTotal(), "no entity was lost");
        }
    }
}
