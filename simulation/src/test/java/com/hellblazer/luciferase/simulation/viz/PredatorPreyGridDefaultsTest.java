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
 * The two tick numbers below were measured by running the shipped configuration (2026-12-20); nothing else pins them.
 * {@link PredatorPreyGridTrajectoryDigestTest} pins only {@code SMALL}, not the shipped configuration, so a change to
 * the trajectory can move these ticks without moving any digest. The first split is at tick 20 (the first topology
 * check) and the first collapse at tick 780. The minimum-age hold-off (300 ticks by default) does not move the first
 * collapse: with 20 ticks it is at 780 too, so the shipped hold-off is run as shipped.
 * <p>
 * After a deliberate trajectory change: run the first-collapse test, read the tick it reports in its failure message
 * ("the first collapse is at tick N"), and set {@code FIRST_SPLIT_TICK} and {@code FIRST_COLLAPSE_TICK} to the ticks in
 * the messages. If no collapse is found inside the search window the message says so and gives the counts; widen
 * {@code SEARCH_TICKS} to look further.
 * <p>
 * The first-collapse test runs 780 ticks of 2,000 entities. It took 8 to 25 seconds in the author's runs on a loaded
 * laptop (2026-12-20), and the reviewers measured 19 to 45 seconds under heavy load. Its 180-second
 * hang guard is the one exception to the 60-second standard (see {@code TEST_FRAMEWORK_GUIDE.md}); it is not a bound
 * on the speed. The determinism test needs about 60 ticks past the first split and has the standard guard.
 */
class PredatorPreyGridDefaultsTest {

    private static final int FIRST_SPLIT_TICK    = 20;
    private static final int FIRST_COLLAPSE_TICK = 780;
    private static final int SEARCH_TICKS        = FIRST_COLLAPSE_TICK + 100;

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)  // 60 s is too tight for 780 ticks of 2,000 entities on a loaded runner
    void theShippedThresholdsSplitAtTheFirstCheckAndCollapseAtTheMeasuredTick() {
        var config = PredatorPreyGridSimulation.Config.defaults();
        try (var sim = new PredatorPreyGridSimulation(config)) {
            assertEquals(2000, sim.probe().accountantTotal(), "the shipped scale");
            long firstSplit = -1;
            long firstCollapse = -1;
            int splitsAtCollapse = -1;
            for (int i = 0; i < SEARCH_TICKS && firstCollapse < 0; i++) {
                sim.tick();
                if (firstSplit < 0 && sim.splitsSucceeded() > 0) {
                    firstSplit = sim.currentTick();
                }
                if (sim.collapsesSucceeded() > 0) {
                    firstCollapse = sim.currentTick();
                    splitsAtCollapse = sim.splitsSucceeded();
                }
            }

            assertTrue(firstCollapse > 0, "no collapse in " + SEARCH_TICKS + " ticks: the first split was at tick "
                                          + firstSplit + ", splits=" + sim.splitsSucceeded() + ", collapses="
                                          + sim.collapsesSucceeded() + ", failed collapses=" + sim.collapsesFailed()
                                          + "; the trajectory has changed, see the class doc to re-measure");
            assertEquals(FIRST_SPLIT_TICK, firstSplit,
                         "the first split is at tick " + firstSplit + " (set FIRST_SPLIT_TICK if the change is deliberate)");
            assertEquals(FIRST_COLLAPSE_TICK, firstCollapse,
                         "the first collapse is at tick " + firstCollapse
                         + " (set FIRST_COLLAPSE_TICK if the change is deliberate)");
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
     * Two runs of the shipped scale agree, through the first splits (tick 20) and 60 ticks past: the same entities with the
     * same positions, velocities and types, in the same leaves. (The step-1d rewrite checked this on the 1,120-entity
     * configuration, then on SMALL; this is the shipped scale.)
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void twoRunsOfTheShippedScaleAgreeThroughTheFirstSplit() {
        var config = PredatorPreyGridSimulation.Config.defaults();
        try (var a = new PredatorPreyGridSimulation(config); var b = new PredatorPreyGridSimulation(config)) {
            for (int i = 0; i < FIRST_SPLIT_TICK + 60; i++) {
                a.tick();
                b.tick();
            }
            assertTrue(a.splitsSucceeded() > 0, "splits have happened by tick " + (FIRST_SPLIT_TICK + 60));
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
