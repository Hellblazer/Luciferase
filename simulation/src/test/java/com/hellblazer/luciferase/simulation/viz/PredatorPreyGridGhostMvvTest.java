/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Vector3f;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 3b (Luciferase-rfxk9.7), Minimum Viable Validation: two bubbles on touching leaves, one prey in
 * each, 5 units apart across the shared face. Each prey's perception returns the other. Before step 3b it
 * returned only the prey itself.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridGhostMvvTest {

    @Test
    void twoPreyFiveApartAcrossAFaceEachPerceiveTheOther() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var sensing = new GhostWorld.Sensing(GhostWorld.PREY_RADIUS);
            sim.bindBehavior(EntityType.PREY, sensing);
            var face = GhostWorld.firstFace(sim);
            var one = GhostWorld.place(sim, face.inA(2.5), EntityType.PREY, GhostWorld.PREY_RADIUS, new Vector3f());
            var two = GhostWorld.place(sim, face.inB(2.5), EntityType.PREY, GhostWorld.PREY_RADIUS, new Vector3f());
            assertNotSame(GhostWorld.ownerOf(sim, one), GhostWorld.ownerOf(sim, two), "the two prey are in different bubbles");

            sim.tick();

            var seenByOne = sensing.sensedBy(1, one);
            var seenByTwo = sensing.sensedBy(1, two);
            assertNotNull(seenByOne);
            assertNotNull(seenByTwo);
            assertTrue(seenByOne.contains(two), "the first prey perceives the second across the face: " + seenByOne);
            assertTrue(seenByTwo.contains(one), "the second prey perceives the first across the face: " + seenByTwo);
        }
    }
}
