/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-025, "Minimum Viable Validation": two source nodes, one target and a padding member on one scripted log. The
 * test chooses the order of batches, repeats them, loses submissions, delays a node's view of the log and restarts
 * nodes. {@link World#check} holds I1 after every delivery and every tick.
 */
@Timeout(60)
class MinimumViableValidationTest {

    @Test
    void twoSourcesOneTargetAndAPaddingMemberAgreeOnEveryOwner() {
        var world = World.open();
        var a = world.a();
        var b = world.b();
        var c = world.c();
        a.createPastTheMinter("from-a", cell(1));
        b.createPastTheMinter("from-b", cell(2));
        a.createPastTheMinter("stays-a", cell(1));
        b.createPastTheMinter("lost-with-b", cell(2));

        a.cross("from-a", BUBBLE_C);
        b.cross("from-b", BUBBLE_C);
        world.tickAll();
        // Lose A's submission; B's is decided first and twice; C sees the log late.
        world.log.lose(world.only(A));
        var fromB = world.decide(world.only(B));
        world.log.repeat(fromB);
        world.deliver(a);
        world.deliver(a);
        world.deliver(b);
        world.deliver(b);
        world.tickAll();
        world.decide(world.only(A));
        world.deliver(b);
        world.tickAll();

        // B crashes before C has applied anything, and comes back.
        b.crash();
        world.tickAll();
        b.restart();
        world.catchUp(b);
        world.tickAll();
        assertFalse(b.running().contains("lost-with-b"), "an entity that never moved is gone with its node (D6)");
        world.catchUp(c);
        world.tickAll();
        world.settle();

        // And on to the other source: a move between nodes in each direction.
        c.cross("from-a", BUBBLE_A);
        world.settle();
        world.log.repeat(fromB);
        world.settle();

        world.assertMapsEqual();
        var entities = a.maps.ownership().entities();
        assertEquals(2, entities.size(), () -> entities.keySet().toString());
        entities.forEach((id, entry) -> assertEquals(java.util.List.of(world.node(entry.owner())), world.runners(id),
                                                     () -> id + " is not run by its owner"));
        assertEquals(A, owner(c, "from-a"));
        assertEquals(C, owner(c, "from-b"));
        assertEquals(java.util.List.of(a), world.runners("stays-a"));
        assertTrue(world.runners("lost-with-b").isEmpty());
        var moves = c.applied.stream().flatMap(r -> r.moved().stream())
                             .filter(m -> !m.move().source().equals(m.move().target()))
                             .count();
        assertEquals(3, moves, "moves between nodes applied");
    }
}
