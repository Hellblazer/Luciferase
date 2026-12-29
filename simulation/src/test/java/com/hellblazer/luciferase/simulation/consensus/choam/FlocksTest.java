/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * That the entities of {@link Flocks} gather and stay together, whichever node moves them.
 *
 * @author hal.hildebrand
 */
class FlocksTest {

    private static final double RADIUS = 0.05;
    private static final double SPEED  = 0.1;
    private static final double TICK   = 0.05;

    @Test
    void membersGatherAndStayWithTheirFlockThoughAnotherNodeTakesThemOver() {
        var clock = new TestClock(1_798_520_000_000L);
        var one = new Flocks(4, RADIUS, SPEED, clock);
        var other = new Flocks(4, RADIUS, SPEED, clock);
        var random = new Random(3);
        var places = new HashMap<String, Point3d>();
        for (int i = 0; i < 60; i++) {
            var at = new Point3d(random.nextDouble(), random.nextDouble(), random.nextDouble());
            at.scale(OwnershipSpace.EDGE - 1);
            places.put("entity-" + i, at);
        }
        for (int tick = 0; tick < 1200; tick++) {
            var by = tick / 7 % 2 == 0 ? one : other;
            places.forEach((id, at) -> {
                var velocity = by.velocity(id, at, new Vector3f(), TICK);
                assertTrue(velocity.length() <= 2.001 * SPEED * OwnershipSpace.EDGE, "too fast: " + velocity);
                at.x += velocity.x * TICK;
                at.y += velocity.y * TICK;
                at.z += velocity.z * TICK;
            });
            clock.advance((long) (TICK * 1000));
            if (tick < 600) {
                continue; // 30 s, in which the farthest gets to its flock
            }
            var now = clock.currentTimeMillis() / 1e3;
            places.forEach((id, at) -> {
                var away = at.distance(other.centre(other.flockOf(id), now)) / OwnershipSpace.EDGE;
                assertTrue(away < 1.01 * RADIUS, id + " is away from its flock by " + away);
                for (var along : new double[] { at.x, at.y, at.z }) {
                    assertTrue(along >= 0 && along <= OwnershipSpace.EDGE - 1, id + " has left the world: " + at);
                }
            });
        }
        assertEquals(4, places.keySet().stream().mapToInt(one::flockOf).distinct().count());
    }

    @Test
    void anEntityThatIsNotToMoveKeepsItsVelocity() {
        var flocks = new Flocks(1, RADIUS, SPEED, new TestClock(1000));
        var velocity = new Vector3f(1, 2, 3);
        assertEquals(velocity, flocks.velocity("a", new Point3d(5, 5, 5), velocity, 0));
    }

    @Test
    void thePlanSaysHowManyFlocksThereAre(@TempDir Path directory) throws Exception {
        var nodes = "a:1,b:2,c:3,d:4";
        var flocking = directory.resolve("flocking");
        OwnershipNodeMain.prepare(flocking, new HashMap<>(Map.of("nodes", nodes, "flocks", "8", "flockRadius", "0.1")));
        assertEquals(8, WorldPlan.read(flocking).flocks());
        assertEquals(0.1, WorldPlan.read(flocking).flockRadius());
        var usual = directory.resolve("usual");
        OwnershipNodeMain.prepare(usual, new HashMap<>(Map.of("nodes", nodes)));
        assertEquals(0, WorldPlan.read(usual).flocks());
        assertThrows(IllegalArgumentException.class, () -> new Flocks(8, 0.5, SPEED, new TestClock(0)));
    }
}
