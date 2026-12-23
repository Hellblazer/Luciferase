// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.examples.benchmarks;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The migration benchmark's two halves, connected in memory: what one sends the other holds, and what arrives stays
 * (Luciferase-8znoq.64).
 */
@Timeout(60)
class SimpleMigrationNodeTest {

    /** Enough ids that any folding of them into a small space collides. */
    private static final int COUNT = 2_000;

    private final List<EnhancedBubble> bubbles = new ArrayList<>();

    @AfterEach
    void tearDown() {
        bubbles.forEach(EnhancedBubble::close);
    }

    private SimpleMigrationNode.Half half(boolean lower) {
        var bubble = new EnhancedBubble(UUID.randomUUID(), (byte) 10, 10L);
        bubbles.add(bubble);
        return new SimpleMigrationNode.Half(bubble, UUID.randomUUID(), lower);
    }

    @Test
    void everyEntitySentIsHeldByTheOtherNodeUnderItsOwnId() {
        var lower = half(true);
        var upper = half(false);
        lower.spawn(COUNT);
        var spawned = lower.ids();
        assertEquals(COUNT, spawned.size());

        var departed = 0;
        for (int tick = 0; tick < 30; tick++) { // 5 units at 0.25 a tick: all have crossed by the 21st
            departed += lower.step(event -> {
                upper.arrive(event);
                return true;
            });
        }

        assertEquals(COUNT, departed);
        assertEquals(spawned, upper.ids(), "Every entity sent must be held, under the id it left with");
    }

    @Test
    void anEntityKeepsItsIdOnTheWayBack() {
        var lower = half(true);
        var upper = half(false);
        lower.spawn(100);
        var spawned = lower.ids();
        // To the far wall and back again: long enough for every entity to cross twice
        var backHome = new HashSet<String>();
        for (int tick = 0; tick < 450; tick++) {
            lower.step(event -> {
                upper.arrive(event);
                return true;
            });
            upper.step(event -> {
                lower.arrive(event);
                backHome.add(event.getEntityId().toString());
                return true;
            });
        }

        assertEquals(spawned, backHome, "The same entities must come back");
    }

    @Test
    void anArrivalStaysOnEitherNode() {
        for (var lowerReceives : new boolean[] { true, false }) {
            var sender = half(!lowerReceives);
            var receiver = half(lowerReceives);
            sender.spawn(1);
            for (int tick = 0; tick < 30; tick++) {
                sender.step(event -> {
                    receiver.arrive(event);
                    return true;
                });
            }
            assertEquals(1, receiver.ids().size(), "lower receives: " + lowerReceives);

            var departed = receiver.step(event -> true);

            assertEquals(0, departed, "An arrival must not leave at once; lower receives: " + lowerReceives);
        }
    }

    @Test
    void entitiesSpawnInsideTheirOwnRegionAndSpreadOverIt() {
        for (var lower : new boolean[] { true, false }) {
            var half = half(lower);

            half.spawn(COUNT);

            var positions = half.positions();
            assertTrue(positions.stream().allMatch(p -> lower ? p.x <= 50f : p.x >= 50f), "x in region: " + lower);
            assertTrue(positions.stream().allMatch(p -> p.y >= 0f && p.y <= 100f), "y inside the world: " + lower);
            assertEquals(100, positions.stream().map(p -> p.y + "," + p.z).distinct().count(),
                         "Spread over the 10 by 10 face, not piled on its edge: " + lower);
            assertEquals(0, half.step(event -> true), "Nothing has crossed after one tick: " + lower);
        }
    }

    @Test
    void anEntityThatCannotBeSentIsKept() {
        var half = half(true);
        half.spawn(10);

        for (int tick = 0; tick < 30; tick++) {
            assertEquals(0, half.step(event -> false), "Nothing departs when nothing can be sent");
        }

        assertEquals(10, half.ids().size());
    }
}
