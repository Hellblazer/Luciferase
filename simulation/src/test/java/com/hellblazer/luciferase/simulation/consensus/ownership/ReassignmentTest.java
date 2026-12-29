/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** The operator's command: what its batches hold, who gets the regions, and when it ends. */
@Timeout(60)
class ReassignmentTest {

    /** B owns six entities that changed nodes, and has stopped. */
    private static World lostB() {
        var world = World.open();
        for (int i = 0; i < 6; i++) {
            world.a().createPastTheMinter("e" + i, cell(1));
            world.a().cross("e" + i, BUBBLE_B);
        }
        world.settle();
        world.b().crash();
        return world;
    }

    @Test
    void theCommandEvictsTheNodeByItselfAndThenGivesItsRegionsToTheReceiver() {
        var world = lostB();
        var run = world.c().maps.ownership().node(B).orElseThrow().run();
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        var first = world.c().tick().newBatch();
        assertEquals(List.of(new Silent(B, run, world.c().maps.ownership().node(B).orElseThrow().beats(), true)),
                     first.silent());
        assertEquals(List.of(), first.regions().takeovers(), "not before the run is closed");
        assertEquals(Reassignment.Progress.CONTINUE, world.c().progress);

        world.log.decideAll();
        world.deliverAll();
        assertEquals(C, world.a().maps.ownership().node(B).orElseThrow().evictedBy());
        var second = world.c().tick().newBatch();
        assertEquals(List.of(), second.silent());
        assertEquals(List.of(new Takeover(B, run, null, List.of(new Takeover.Taken(BUBBLE_B, C, false)), List.of(),
                                          List.of())), second.regions().takeovers());
        assertNull(world.a().tick().newBatch(), "only the member that took the command leads it");

        world.settle(world.b());
        assertEquals(Reassignment.Progress.DONE, world.c().progress);
        assertNull(world.c().reassignment);
        for (int i = 0; i < 6; i++) {
            assertEquals(List.of(world.c()), world.runners("e" + i));
        }
    }

    @Test
    void theReceiverMayBeAnotherNodeThanTheOneThatTakesTheCommand() {
        var world = lostB();
        world.c().reassignment = Reassignment.start(B, A, world.c().maps);
        world.settle(world.b());
        assertEquals(A, world.c().maps.placement().get(BUBBLE_B).orElseThrow().node());
        for (int i = 0; i < 6; i++) {
            assertEquals(List.of(world.a()), world.runners("e" + i));
        }
        world.assertMapsEqual();
    }

    @Test
    void theCommandEndsWhenTheLostNodeOpensAnotherRun() {
        var world = lostB();
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        world.b().restart();
        world.b().tick();
        world.log.decideAll();
        world.catchUp(world.c());
        assertNull(world.c().tick().newBatch());
        assertEquals(Reassignment.Progress.LOST_NODE_RETURNED, world.c().progress);
        world.settle();
        for (int i = 0; i < 6; i++) {
            assertEquals(List.of(world.b()), world.runners("e" + i));
        }
    }

    /** The node's run was opened again after the command was decided on: its entry names the run before. */
    @Test
    void aCommandDecidedAfterTheLostNodeHasOpenedAnotherRunDoesNothing() {
        var world = lostB();
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        world.c().tick();
        var command = world.only(C);
        world.queued.add(command);
        world.b().restart();
        world.b().tick();
        world.decide(world.only(B));
        world.queued.clear();
        world.decide(command);
        world.settle();
        assertEquals(Reassignment.Progress.LOST_NODE_RETURNED, world.c().progress);
        assertFalse(world.c().maps.ownership().isEvicted(B));
        assertEquals(B, world.c().maps.placement().get(BUBBLE_B).orElseThrow().node());
        for (int i = 0; i < 6; i++) {
            assertEquals(List.of(world.b()), world.runners("e" + i));
        }
    }

    @Test
    void aNodeThatNeverOpenedARunCannotBeNamed() {
        var world = World.open();
        var stranger = World.digest("stranger");
        assertThrows(IllegalArgumentException.class, () -> Reassignment.start(stranger, C, world.c().maps));
        assertThrows(IllegalArgumentException.class, () -> Reassignment.start(C, C, world.c().maps));
    }

    /** The takeover is led by the member that evicted, in its new run too. */
    @Test
    void aTakeoverThatDiesWithTheSubmittersRunIsSaidAgain() {
        var world = lostB();
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        world.c().tick();
        world.log.decideAll();
        world.deliverAll();
        var first = world.c().tick().newBatch();
        var dying = world.only(C);
        assertEquals(1, first.regions().takeovers().size());
        world.closeRun(C);
        world.decide(dying);
        world.catchUp(world.c());
        assertEquals(B, world.c().maps.placement().get(BUBBLE_B).orElseThrow().node(), "the dead batch did nothing");

        world.settle(world.b());
        assertEquals(C, world.c().maps.placement().get(BUBBLE_B).orElseThrow().node());
        assertEquals(Reassignment.Progress.DONE, world.c().progress);
        for (int i = 0; i < 6; i++) {
            assertEquals(List.of(world.c()), world.runners("e" + i));
        }
    }
}
