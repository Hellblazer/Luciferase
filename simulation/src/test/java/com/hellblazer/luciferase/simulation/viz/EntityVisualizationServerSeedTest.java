/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.SimulationBubble;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The demo's flocking behaviour takes a seed: two runs with the same seed place their entities identically, and the
 * seed comes from the fourth command-line argument. Without a seed the behaviour is the unseeded one it always was.
 */
class EntityVisualizationServerSeedTest {

    private static List<Point3f> run(Long seed) {
        var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 16);
        // Further apart than the flocking AOI radius (30), so no entity has a neighbour: the wander is what moves it
        for (int i = 0; i < 20; i++) {
            bubble.addEntity("entity-" + i, new Point3f(20f + 40f * (i % 4), 20f + 40f * (i / 4), 100f), null);
        }
        var simulation = new SimulationBubble(bubble, EntityVisualizationServer.flocking(seed), 10);
        try {
            for (int i = 0; i < 30; i++) {
                simulation.step(0.016f);
            }
        } finally {
            simulation.shutdown();
        }
        var positions = new ArrayList<Point3f>();
        bubble.getAllEntityRecords().stream().sorted(java.util.Comparator.comparing(r -> r.id()))
              .forEach(r -> positions.add(new Point3f(r.position())));
        return positions;
    }

    @Test
    void sameSeedGivesTheSamePositionsAndAnotherSeedDoesNot() {
        assertEquals(run(7L), run(7L), "the same seed repeats the run");
        assertNotEquals(run(7L), run(8L), "another seed gives another run");
    }

    @Test
    void withoutASeedTheBehaviourIsTheUnseededOne() {
        assertNotNull(EntityVisualizationServer.flocking(null));
        assertNull(EntityVisualizationServer.seedArgument(new String[]{"7080", "100", "flock"}));
    }

    @Test
    void theSeedIsTheFourthArgument() {
        assertEquals(42L, EntityVisualizationServer.seedArgument(new String[]{"7080", "100", "flock", "42"}));
    }
}
