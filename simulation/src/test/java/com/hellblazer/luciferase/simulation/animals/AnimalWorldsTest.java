/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Config;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The demo's animals in {@link AnimalWorld}s, against the one-process simulation and against the count of the animals. */
class AnimalWorldsTest {

    private static Config config(long seed) {
        var d = Config.defaults();
        return new Config(seed, d.worldSize(), d.groupCount(), d.preyPerGroup(), d.groupSpread(), d.scatteredPrey(),
                          d.predators(), d.splitThreshold(), d.collapseThreshold(), d.topologyCheckInterval(),
                          d.minAgeTicks(), d.maxRefinementLevels());
    }

    @Test
    void oneWorldIsTheOneProcessSimulation() {
        try (var simulation = new PredatorPreyGridSimulation(config(42))) {
            var one = new SeveralWorlds(simulation, 1, SeveralWorlds.Network.PROMPT);
            for (int i = 0; i < 500; i++) {
                simulation.tick();
                one.step();
                SeveralWorlds.assertSame(SeveralWorlds.states(simulation), one.states(), true, "tick " + one.tick);
            }
            assertEquals(simulation.catches(), one.catches);
            assertEquals(simulation.births(), one.births);
            assertTrue(one.catches > 0 && one.births > 0, one.catches + " catches, " + one.births + " births");
        }
    }

    /** With every batch in time, the borders between nodes make no difference until a hunter strikes across one. */
    @Test
    void fiveWorldsAreTheOneProcessSimulationUntilAStrikeAcrossABorder() {
        try (var simulation = new PredatorPreyGridSimulation(config(42))) {
            var five = new SeveralWorlds(simulation, 5, SeveralWorlds.Network.PROMPT);
            for (int i = 0; i < 500; i++) {
                simulation.tick();
                five.step();
                SeveralWorlds.assertSame(SeveralWorlds.states(simulation), five.states(), false, "tick " + five.tick);
            }
            assertTrue(five.strikesAbroad.isEmpty(), "the seed has a strike across a border within the run");
            assertTrue(five.handovers > 1_000, five.handovers + " handovers");
            assertTrue(five.catches > 0 && five.births > 0, five.catches + " catches, " + five.births + " births");
        }
    }

    /** Batches are late, overtake each other and get lost, and animals are away for some ticks when they change node. */
    @Test
    void noAnimalIsLostOrDoubledWithABadNetwork() {
        try (var simulation = new PredatorPreyGridSimulation(config(42))) {
            var five = new SeveralWorlds(simulation, 5, new SeveralWorlds.Network(3, 0.1, 3));
            for (int i = 0; i < 1_000; i++) {
                five.step(); // fails if an animal is taken twice
                assertEquals(simulation.initialEntities() + five.births - five.catches - five.starved,
                             five.states().size(), "tick " + five.tick); // fails if an animal is in two places
            }
            assertFalse(five.caughtAbroad.isEmpty(), "no hunter caught anything across a border");
        }
    }
}
