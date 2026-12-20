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

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Luciferase-s786g: the demo's shipped configuration ({@link PredatorPreyGridSimulation.Config#defaults()}: 2,000 entities
 * in a world of 1024, a leaf over 330 splits, 8 siblings under 130 collapse) is run at its own scale, as far as its first
 * collapse. The other tests run {@code SMALL} or stop after the first split, so nothing else shows that the shipped
 * thresholds still collapse (a collapse threshold under the load the siblings carry never fires), or that two runs of the
 * shipped scale agree.
 * <p>
 * The ticks are measured, on the trajectory {@link PredatorPreyGridTrajectoryDigestTest} pins: the first split is at tick
 * 20 (the first topology check), the first collapse at tick 780, and 3,000 ticks hold 10 splits and 4 collapses. The
 * minimum-age hold-off (300 ticks by default) does not move the first collapse: with 20 ticks it is at 780 too, so the
 * shipped hold-off is run as shipped. A change that moves the trajectory on purpose moves these numbers with the digests.
 * <p>
 * The first-collapse test takes 8 to 25 seconds on a loaded machine (780 ticks of 2,000 entities), so its timeout is a
 * hang guard of 3 minutes and not a bound on the speed.
 */
class PredatorPreyGridDefaultsTest {

    private static final int FIRST_SPLIT_TICK    = 20;
    private static final int FIRST_COLLAPSE_TICK = 780;

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void theShippedThresholdsSplitAtTheFirstCheckAndCollapseAtTheMeasuredTick() {
        var config = PredatorPreyGridSimulation.Config.defaults();
        try (var sim = new PredatorPreyGridSimulation(config)) {
            assertEquals(2000, sim.probe().accountantTotal(), "the shipped scale");
            long firstSplit = -1;
            long firstCollapse = -1;
            int splitsAtCollapse = -1;
            for (int i = 0; i < FIRST_COLLAPSE_TICK + 100 && firstCollapse < 0; i++) {
                sim.tick();
                if (firstSplit < 0 && sim.splitsSucceeded() > 0) {
                    firstSplit = sim.currentTick();
                }
                if (sim.collapsesSucceeded() > 0) {
                    firstCollapse = sim.currentTick();
                    splitsAtCollapse = sim.splitsSucceeded();
                }
            }

            assertEquals(FIRST_SPLIT_TICK, firstSplit, "the first split is at the first topology check");
            assertEquals(FIRST_COLLAPSE_TICK, firstCollapse, "the shipped collapse threshold fires at the measured tick");
            assertTrue(splitsAtCollapse > 0, "a collapse needs a split before it");
            assertEquals(0, sim.splitsFailed());
            assertEquals(0, sim.collapsesFailed());
            assertEquals(0, sim.entitiesUnrestored());
            var probe = sim.probe();
            assertTrue(probe.consistent(), "the accountant and the stores agree after the collapse");
            assertEquals(2000, probe.accountantTotal());
            assertEquals(2000, probe.distinctIds(), "no entity was lost or held twice");
        }
    }

    /**
     * Two runs of the shipped scale agree, through the first splits (tick 20) and a hundred ticks past: the same entities with the
     * same positions, velocities and types, in the same leaves. (The step-1d rewrite checked this on the 1,120-entity
     * configuration, then on SMALL; this is the shipped scale.)
     */
    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void twoRunsOfTheShippedScaleAgreeThroughTheFirstSplit() {
        var config = PredatorPreyGridSimulation.Config.defaults();
        try (var a = new PredatorPreyGridSimulation(config); var b = new PredatorPreyGridSimulation(config)) {
            for (int i = 0; i < 120; i++) {
                a.tick();
                b.tick();
            }
            assertTrue(a.splitsSucceeded() > 0, "splits have happened by tick 120");
            assertEquals(a.splitsSucceeded(), b.splitsSucceeded());
            assertEquals(a.grid().getBubbleCount(), b.grid().getBubbleCount());
            assertEquals(state(a), state(b), "the same entities in the same leaves with the same state");
        }
    }

    /** Entity id to {@code leaf key | record}, over every leaf. */
    private static Map<String, String> state(PredatorPreyGridSimulation sim) {
        var all = new TreeMap<String, String>();
        for (var entry : sim.grid().getBubblesWithKeys().entrySet()) {
            EnhancedBubble bubble = entry.getValue();
            for (var record : bubble.getAllEntityRecords()) {
                assertNull(all.put(record.id(), entry.getKey() + " | " + record), "entity " + record.id() + " is held twice");
            }
        }
        return all;
    }
}
