/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** "What does the node submit now?": each kind of answer, and each input that changes it. */
@Timeout(60)
class SubmitRuleTest {

    private static List<String> moved(Batch batch) {
        return batch.moves().stream().map(Move::entityId).toList();
    }

    @Test
    void theFirstActOfARunIsBatchZeroWithThePaddingSettingAndTheSeed() {
        var world = World.unopened(1);
        world.a().create("e", cell(1));
        world.a().cross("e", BUBBLE_B);
        var first = world.a().tick();
        assertEquals(1, first.submit().size());
        var opening = first.submit().getFirst();
        assertEquals(new BatchId(A, world.a().outbox.run(), 0), opening.id());
        assertEquals(seed(), opening.placement());
        assertFalse(opening.padding());
        assertNull(first.newBatch(), "nothing is proposed before the run is open");

        var padding = world.p();
        padding.seed = seed();
        var mark = padding.tick().submit().getFirst();
        assertTrue(mark.padding());
        assertTrue(mark.placement().isEmpty(), "a padding member puts no seed in");

        assertTrue(world.a().tick().submit().isEmpty(), "not again while its submission lasts");
    }

    @Test
    void anUndecidedBatchIsSubmittedAgainEachTimeItsSubmissionEndsUntilItIsApplied() {
        var world = World.unopened(1);
        world.a().tick();
        var opening = world.only(A);
        for (int i = 0; i < 3; i++) {
            world.log.lose(world.log.pendingFrom(A).getFirst());
            assertEquals(List.of(opening.batch), world.a().tick().submit());
        }
        world.decide(world.only(A));
        world.a().tick();
        assertTrue(world.log.pendingFrom(A).isEmpty(), "decided, not yet applied: not submitted again");
        assertEquals(1, world.a().outbox.undecided().size());
        world.catchUp(world.a());
        assertTrue(world.a().tick().submit().isEmpty());
        assertTrue(world.a().outbox.undecided().isEmpty());
    }

    @Test
    void oneNewBatchPerTickHoldsTheCrossingsAndRemovals() {
        var world = World.open();
        world.moveToB("goes");
        world.b().create("x", cell(2));
        world.b().create("y", cell(2));
        world.b().create("unmoved", cell(2));
        world.b().cross("x", BUBBLE_A);
        world.b().cross("y", BUBBLE_C);
        world.b().remove("goes");
        world.b().remove("unmoved");
        var decision = world.b().tick();
        assertEquals(List.of(decision.newBatch()), decision.submit());
        assertEquals(List.of("x", "y"), moved(decision.newBatch()));
        assertEquals(List.of(new Removal("goes", 1)), decision.newBatch().removals());
        assertEquals(world.b().log.height(), decision.newBatch().seen());
        assertFalse(world.b().store.containsKey("unmoved"), "never moved: deleted at once, not in a batch");
        assertTrue(world.b().tick().submit().isEmpty(), "nothing to put into a batch");
    }

    @Test
    void anEntityThatIsBothRemovedAndCrossingIsOnlyRemoved() {
        var world = World.open();
        world.moveToB("e");
        world.b().cross("e", BUBBLE_C);
        world.b().remove("e");
        var batch = world.b().tick().newBatch();
        assertTrue(batch.moves().isEmpty());
        assertEquals(1, batch.removals().size());
    }

    @Test
    void aMoveIsNotProposedToAnAbsentOrAPaddingTarget() {
        var world = World.open();
        world.a().create("e", cell(1));
        world.a().cross("e", BUBBLE_B);
        world.a().view.remove(B);
        world.a().view.add(World.digest("fifth"));
        var decision = world.a().tick();
        assertNull(decision.newBatch());
        assertEquals(1, decision.refusals().targetAbsent());

        world.a().view.add(B);
        world.log.append(OwnershipCodec.encode(
        new Batch(Batch.FORMAT, new BatchId(B, 99, 0), true, List.of(), null, 0, List.of(), List.of(), 0)));
        world.catchUp(world.a());
        decision = world.a().tick();
        assertNull(decision.newBatch(), "the log would skip it, and it would be proposed again and again");
        assertEquals(1, decision.refusals().targetPadding());
        assertEquals(List.of(world.a()), world.runners("e"));
    }

    @Test
    void belowFourMembersRemovalsStillGoIntoABatch() {
        var world = World.open();
        world.moveToB("goes");
        world.b().create("stays", cell(2));
        world.log.members(List.of(A, B, C));
        world.b().cross("stays", BUBBLE_A);
        world.b().remove("goes");
        var decision = world.b().tick();
        assertTrue(decision.newBatch().moves().isEmpty());
        assertEquals(1, decision.newBatch().removals().size());
        assertEquals(1, decision.refusals().fewerThanFour());
    }

    @Test
    void atTheLimitARemovalIsHeldAndGoesIntoTheFirstBatchAfterIt() {
        var world = World.open();
        world.moveToB("goes");
        world.b().maxUndecided = 1;
        world.b().create("x", cell(2));
        world.b().cross("x", BUBBLE_A);
        world.b().tick();
        var first = world.only(B);
        world.b().remove("goes");
        var decision = world.b().tick();
        assertNull(decision.newBatch());
        assertEquals(1, decision.refusals().atLimit());
        assertEquals(List.of(new Removal("goes", 1)), world.b().outbox.heldRemovals());
        assertEquals(RunRule.Verdict.UNDECIDED, world.b().verdict("goes"), "removed, so it does not run");
        assertNull(world.b().tick().newBatch());

        world.decide(first);
        world.catchUp(world.b());
        decision = world.b().tick();
        assertEquals(List.of(new Removal("goes", 1)), decision.newBatch().removals());
        assertTrue(world.b().outbox.heldRemovals().isEmpty());
    }

    @Test
    void aBatchIsCutAtTheSizeLimitAndTheRestGoesIntoTheNext() {
        var world = World.open();
        var ids = new ArrayList<String>();
        for (int i = 0; i < 20; i++) {
            ids.add("e" + (100 + i));
            world.a().create(ids.getLast(), cell(1));
            world.a().cross(ids.getLast(), BUBBLE_B);
        }
        world.a().maxBatchBytes = 1000;
        var proposed = new ArrayList<String>();
        int batches = 0;
        for (var decision = world.a().tick(); decision.newBatch() != null; decision = world.a().tick()) {
            var batch = decision.newBatch();
            assertTrue(OwnershipCodec.encode(batch).length < 1100);
            proposed.addAll(moved(batch));
            batches++;
        }
        assertEquals(ids, proposed, "each once, in order");
        assertTrue(batches > 1, "cut into " + batches);
    }

    @Test
    void anEntityFrozenForPlacementIsProposedToTheNodeItsBubbleIsPlacedOn() {
        var world = World.open();
        world.moveToB("moved");
        world.b().create("unmoved", cell(2));
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        world.c().tick();
        // Only the entries: B's bubble goes to C while B still holds its entities.
        var withEntries = world.only(C).batch;
        world.log.lose(world.only(C));
        world.log.append(OwnershipCodec.encode(
        new Batch(Batch.FORMAT, withEntries.id(), false, withEntries.placement(), null, 0, List.of(), List.of(), 0)));
        world.catchUp(world.b());
        assertEquals(RunRule.Verdict.PLACED_ELSEWHERE, world.b().verdict("moved"));
        assertEquals(RunRule.Verdict.PLACED_ELSEWHERE, world.b().verdict("unmoved"));

        world.b().view.remove(C);
        world.b().view.add(World.digest("fifth"));
        assertNull(world.b().tick().newBatch(), "it calls for a batch only when it may be proposed");
        world.b().view.add(C);
        var batch = world.b().tick().newBatch();
        assertEquals(List.of("moved", "unmoved"), moved(batch));
        batch.moves().forEach(m -> {
            assertEquals(C, m.target());
            assertEquals(BUBBLE_B, m.targetBubble());
        });
        assertNull(world.b().tick().newBatch(), "not while it is in an undecided batch");
    }

    @Test
    void aTombstoneThatWaitsGetsAnEmptyBatchUnlessAnUndecidedOneWillReleaseIt() {
        var world = World.open();
        world.moveToB("e");
        world.b().remove("e");
        world.b().tick();
        world.log.decideAll();
        world.catchUp(world.a());
        world.catchUp(world.b());
        var removedAt = world.a().maps.ownership().tombstone("e").orElseThrow().height();
        var empty = world.a().tick().newBatch();
        assertTrue(empty.moves().isEmpty() && empty.removals().isEmpty() && empty.placement().isEmpty());
        assertTrue(empty.seen() >= removedAt);
        assertNull(world.a().tick().newBatch(), "that one will release it");
        assertNull(world.b().tick().newBatch(), "B did not create it");
    }

    @Test
    void anUndecidedBatchThatWasFilledAfterTheRemovalServesAsTheRelease() {
        var world = World.open();
        world.moveToB("e");
        world.b().remove("e");
        world.b().tick();
        world.log.decideAll();
        world.catchUp(world.a());
        world.a().create("f", cell(1));
        world.a().cross("f", BUBBLE_B);
        assertFalse(world.a().tick().newBatch().moves().isEmpty());
        assertNull(world.a().tick().newBatch());
    }
}
