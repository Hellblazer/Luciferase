/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Set;

import static com.hellblazer.luciferase.simulation.consensus.ownership.RunRule.Verdict.*;
import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** "May the node run this entity, and if not, why?": each answer, from the maps and the outbox. */
@Timeout(60)
class RunRuleTest {

    private static RunRule.Verdict ask(World world, TestNode node, String id, boolean createdHere, int cell) {
        return RunRule.mayRun(id, createdHere, cell(cell), node.nodeView());
    }

    @Test
    void aWorldWithoutALogRunsWhatItsConfigurationGivesIt() {
        var view = new RunRule.NodeView(false, A, new OwnershipMaps(), Outbox.start(1), Set.of("e"));
        assertEquals(RUN, RunRule.mayRun("e", false, cell(2), view));
    }

    @Test
    void nothingRunsBeforeTheFirstBatchIsApplied() {
        var world = World.unopened(1);
        assertEquals(NOT_OPENED, ask(world, world.a(), "e", true, 1));
        world.a().tick();
        assertEquals(NOT_OPENED, ask(world, world.a(), "e", true, 1));
        world.log.decideAll();
        world.deliverAll();
        assertEquals(RUN, ask(world, world.a(), "e", true, 1), "the map has the run before the node has looked");
    }

    @Test
    void anEntityOutsideTheMapRunsOnItsCreatorOnly() {
        var world = World.open();
        assertEquals(RUN, ask(world, world.a(), "e", true, 1));
        assertEquals(OTHER_OWNER, ask(world, world.a(), "e", false, 1));
        world.a().rejected.add("e");
        assertEquals(REJECTED_IDENTIFIER, ask(world, world.a(), "e", true, 1));
    }

    @Test
    void theMapsOwnerRunsItAndNobodyElse() {
        var world = World.open();
        world.moveToB("e");
        assertEquals(RUN, ask(world, world.b(), "e", false, 2));
        assertEquals(OTHER_OWNER, ask(world, world.c(), "e", false, 3));
        assertEquals(OTHER_OWNER, ask(world, world.a(), "e", true, 1), "its creator, after it moved");
        assertEquals(REJECTED_IDENTIFIER, ask(world, world.c(), "e", true, 3), "another node created it");
        world.b().rejected.add("e");
        assertEquals(RUN, ask(world, world.b(), "e", true, 2), "the map's entity is run, not a rejected duplicate");
    }

    @Test
    void aTombstoneHasNoOwner() {
        var world = World.open();
        world.moveToB("e");
        world.b().remove("e");
        world.b().tick();
        world.log.decideAll();
        world.catchUp(world.b());
        world.catchUp(world.a());
        assertEquals(REMOVED, ask(world, world.b(), "e", false, 2));
        assertEquals(REMOVED, ask(world, world.a(), "e", true, 1), "its own creator");
        assertEquals(REJECTED_IDENTIFIER, ask(world, world.c(), "e", true, 3));
    }

    @Test
    void anUndecidedMoveOrRemovalAtTheCurrentVersionFreezes() {
        var world = World.open();
        world.a().createPastTheMinter("moves", cell(1));
        world.a().cross("moves", BUBBLE_B);
        world.a().tick();
        assertEquals(UNDECIDED, ask(world, world.a(), "moves", true, 1));
        assertEquals(RUN, ask(world, world.a(), "other", true, 1));
        world.log.decideAll();
        world.deliverAll();
        world.b().remove("moves");
        world.b().tick();
        assertEquals(UNDECIDED, ask(world, world.b(), "moves", false, 2));
    }

    @Test
    void anAppliedBatchFreezesNothingEvenIfItsMoveWasSkipped() {
        var world = World.open();
        world.a().createPastTheMinter("e", cell(1));
        world.a().cross("e", BUBBLE_B);
        world.a().tick();
        var batch = world.only(A).batch;
        // B opens a new run that marks it as padding, so the move is skipped at its current version.
        world.log.append(OwnershipCodec.encode(
        new Batch(Batch.FORMAT, new BatchId(B, 99, 0), true, List.of(), null, 0, List.of(), List.of(), 0)));
        world.log.decideAll();
        var before = world.a().outbox;
        world.catchUp(world.a());
        assertEquals(true, world.a().maps.ownership().isApplied(batch.id()));
        // The node has told its outbox, which dropped the batch; one that still lists it freezes nothing either.
        assertTrue(world.a().outbox.undecided().isEmpty());
        assertEquals(RUN, ask(world, world.a(), "e", true, 1));
        assertEquals(1, before.undecided().size());
        assertFalse(before.freezes("e", 0, world.a().maps));
    }

    @Test
    void anEntityInABubblePlacedElsewhereOrNowhereDoesNotRun() {
        var world = World.open();
        assertEquals(PLACED_ELSEWHERE, ask(world, world.a(), "e", true, 2));
        assertEquals(PLACED_ELSEWHERE, ask(world, world.a(), "e", true, 5), "no entry covers the cell");
    }

    @Test
    void aPaddingMemberRunsNothing() {
        var world = World.open();
        assertEquals(PADDING, ask(world, world.p(), "e", true, 1));
    }
}
