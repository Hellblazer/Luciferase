/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import org.junit.jupiter.api.Test;
import javax.vecmath.Point3d;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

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
        world.a().createPastTheMinter("e", cell(1));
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
        world.b().createPastTheMinter("x", cell(2));
        world.b().createPastTheMinter("y", cell(2));
        world.b().createPastTheMinter("unmoved", cell(2));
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
        world.a().createPastTheMinter("e", cell(1));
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
        world.b().createPastTheMinter("stays", cell(2));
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
        world.b().createPastTheMinter("x", cell(2));
        world.b().cross("x", BUBBLE_A);
        world.b().tick();
        var first = world.only(B);
        world.b().remove("goes");
        var decision = world.b().tick();
        assertNull(decision.newBatch());
        assertEquals(1, decision.refusals().atLimit());
        assertEquals(List.of(new Removal("goes", 1)), world.b().outbox.heldRemovals());
        assertEquals(RunRule.Verdict.REMOVING, world.b().verdict("goes"), "removed, so it does not run");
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
            world.a().createPastTheMinter(ids.getLast(), cell(1));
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
        world.b().createPastTheMinter("unmoved", cell(2));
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

    /** C reassigns B's bubble to itself, and the log gets the placement entries without the moves. */
    private static void placeBsBubbleOnC(World world) {
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        world.c().tick();
        var submission = world.log.pendingFrom(C).getFirst();
        var whole = submission.batch;
        world.log.lose(submission);
        world.log.append(OwnershipCodec.encode(
        new Batch(Batch.FORMAT, whole.id(), false, whole.placement(), null, 0, List.of(), List.of(), 0)));
        world.c().reassignment = null;
        world.catchUp(world.b());
    }

    @Test
    void aRemovalWaitsForAnUndecidedMoveAndIsRefusedForAnEntityPlacedElsewhere() {
        var world = World.open();
        world.moveToB("moving");
        world.moveToB("placed");
        world.b().cross("moving", BUBBLE_C);
        world.b().tick();
        world.b().remove("moving");
        assertNull(world.b().tick().newBatch(), "decided after the move, it would be skipped");
        assertEquals(List.of(new Removal("moving", 1)), world.b().outbox.heldRemovals());
        assertEquals(RunRule.Verdict.REMOVING, world.b().verdict("moving"));
        assertEquals(0, world.b().refusals.mayNotRun());
        world.b().remove("moving");
        assertNull(world.b().tick().newBatch());
        assertEquals(1, world.b().outbox.heldRemovals().size(), "asked twice, held once");
        assertEquals(0, world.b().refusals.mayNotRun());

        placeBsBubbleOnC(world);
        assertEquals(RunRule.Verdict.PLACED_ELSEWHERE, world.b().verdict("placed"));
        world.b().remove("placed");
        var batch = world.b().tick().newBatch();
        assertTrue(batch.removals().isEmpty(), () -> "removed while frozen for placement: " + batch.removals());
        assertEquals(List.of("placed"), moved(batch));
        assertEquals(List.of(new Removal("moving", 1)), world.b().outbox.heldRemovals(), "the refused one is not held");
    }

    @Test
    void anEntityFrozenForPlacementStaysFrozenAtTheLimitAndGoesIntoTheFirstBatchAfterIt() {
        var world = World.open();
        world.b().maxUndecided = 1;
        world.b().createPastTheMinter("x", cell(2));
        world.b().cross("x", BUBBLE_A);
        world.b().tick();
        var first = world.only(B);
        world.b().createPastTheMinter("held", cell(2));
        placeBsBubbleOnC(world);

        for (int tick = 0; tick < 3; tick++) {
            var decision = world.b().tick();
            assertNull(decision.newBatch());
            assertEquals(1, decision.refusals().atLimit());
            assertEquals(RunRule.Verdict.PLACED_ELSEWHERE, world.b().verdict("held"));
        }
        world.decide(first);
        world.catchUp(world.b());
        var batch = world.b().tick().newBatch();
        assertEquals(List.of("held"), moved(batch));
        assertEquals(C, batch.moves().getFirst().target());
    }

    @Test
    void aCrossingRefusedAtTheLimitEntersALaterBatch() {
        var world = World.open();
        world.a().maxUndecided = 1;
        world.a().createPastTheMinter("x", cell(1));
        world.a().createPastTheMinter("y", cell(1));
        world.a().cross("x", BUBBLE_B);
        world.a().tick();
        var first = world.only(A);
        world.a().cross("y", BUBBLE_B);
        var refused = world.a().tick();
        assertNull(refused.newBatch());
        assertEquals(1, refused.refusals().atLimit());
        assertEquals(List.of(world.a()), world.runners("y"));
        assertTrue(world.a().outbox.heldMoves().isEmpty(), "not held: the caller reports it again");

        world.decide(first);
        world.catchUp(world.a());
        assertEquals(List.of("y"), moved(world.a().tick().newBatch()));
    }

    @Test
    void aCrossingReportedAgainAfterARefusalIsProposed() {
        var world = World.open();
        world.a().createPastTheMinter("e", cell(1));
        world.a().cross("e", BUBBLE_B);
        world.a().view.remove(B);
        world.a().view.add(World.digest("fifth"));
        assertEquals(1, world.a().tick().refusals().targetAbsent());
        assertTrue(world.a().outbox.heldMoves().isEmpty());
        world.a().view.add(B);
        assertEquals(List.of("e"), moved(world.a().tick().newBatch()));
    }

    @Test
    void anEntityHeldInAnotherBubbleIsProposedToTheOneTheOwnershipMapNames() {
        var world = World.open();
        world.moveToB("e");
        placeBsBubbleOnC(world);
        // B holds it in the cell of A's bubble; its ownership entry names BUBBLE_B, which is C's now.
        world.b().hold("e", cell(1));
        var move = world.b().tick().newBatch().moves().getFirst();
        assertEquals(C, move.target());
        assertEquals(BUBBLE_B, move.targetBubble());
    }

    @Test
    void aRemovalCutAtTheSizeLimitGoesIntoTheNextBatch() {
        var world = World.open();
        world.moveToB("r1");
        world.moveToB("r2");
        world.b().maxBatchBytes = 1;
        world.b().remove("r1");
        world.b().remove("r2");
        assertEquals(List.of(new Removal("r1", 1)), world.b().tick().newBatch().removals());
        assertEquals(List.of(new Removal("r2", 1)), world.b().outbox.heldRemovals());
        assertEquals(List.of(new Removal("r2", 1)), world.b().tick().newBatch().removals());
    }

    @Test
    void theSizeLimitCountsAnEntitysContent() {
        var world = World.open();
        for (var id : List.of("c1", "c2")) {
            world.a().createPastTheMinter(id, cell(1), new EntityState(new Point3d(1, 1, 1), null, null, 0.1f, 1L, null,
                                                          EntityState.ContentKind.STRING, "x".repeat(4000)));
            world.a().cross(id, BUBBLE_B);
        }
        // Both moves would fit a thousand times over without their content.
        world.a().maxBatchBytes = 6000;
        assertEquals(1, world.a().tick().newBatch().moves().size());
        assertEquals(1, world.a().tick().newBatch().moves().size());
    }

    @Test
    void aWithdrawalIsCutAtTheSizeLimitAndTheRestIsWithdrawnAfterIt() {
        var world = World.open();
        for (int i = 0; i < 6; i++) {
            world.a().createPastTheMinter("e" + i, cell(1));
            world.a().cross("e" + i, BUBBLE_B);
        }
        world.a().tick();
        world.a().crossing.clear();
        world.a().view.remove(B);
        world.a().maxBatchBytes = 300;
        var withdrawn = new ArrayList<String>();
        int batches = 0;
        for (var decision = world.a().tick(); !decision.submit().isEmpty(); decision = world.a().tick()) {
            var batch = decision.submit().getFirst();
            assertTrue(batch.moves().stream().allMatch(m -> m.target().equals(A)));
            withdrawn.addAll(moved(batch));
            batches++;
        }
        assertEquals(List.of("e0", "e1", "e2", "e3", "e4", "e5"), withdrawn.stream().sorted().toList());
        assertTrue(batches > 1, "cut into " + batches);
    }

    @Test
    void theOpeningBatchNamesTheHeightItWasFilledAt() {
        var world = World.open();
        world.a().crash();
        world.a().restart();
        world.catchUp(world.a());
        var opening = world.a().tick().submit().getFirst();
        assertTrue(opening.opens());
        assertTrue(world.log.height() > 0);
        assertEquals(world.log.height(), opening.seen());
    }

    @Test
    void aRunThatWasOpenedAndClosedBetweenTwoTicksIsNotOpen() {
        var world = World.unopened(1);
        world.a().tick();
        world.decide(world.only(A));
        world.closeRun(A);
        world.catchUp(world.a());
        assertFalse(world.a().outbox.isOpen(A, world.a().maps));
        world.a().createPastTheMinter("e", cell(1));
        assertEquals(RunRule.Verdict.NOT_OPENED, world.a().verdict("e"));
    }

    @Test
    void aDecisionIsRefusedWhenABatchWasAppliedAndNotReported() {
        var world = World.open();
        world.a().createPastTheMinter("e", cell(1));
        world.a().cross("e", BUBBLE_B);
        world.a().tick();
        var batch = world.a().outbox.undecided().getFirst().id();
        world.decide(world.only(A));
        var height = world.log.height();
        var result = world.a().maps.apply(world.log.block(height), height);
        assertThrows(IllegalStateException.class, () -> world.a().tick());
        world.a().outbox = world.a().outbox.report(batch, result);
        assertTrue(world.a().outbox.undecided().isEmpty());
        world.a().tick();
    }

    @Test
    void aDecisionThatABlockOverlapsIsRefused() {
        var world = World.open();
        world.a().createPastTheMinter("e", cell(1));
        world.a().cross("e", BUBBLE_B);
        var opening = new Batch(Batch.FORMAT, new BatchId(P, 909, 0), true, List.of(), null, 0, List.of(), List.of(),
                                0);
        var refused = assertThrows(IllegalStateException.class, () -> decideOnTheLiveMaps(world, () -> {
            var result = world.a().maps.apply(opening, world.log.height() + 1);
            world.a().outbox = world.a().outbox.report(opening.id(), result);
        }));
        assertTrue(refused.getMessage().contains("while the node was deciding"), refused::getMessage);
    }

    /** The second batch of a block leaves the maps' height as the first left it. */
    @Test
    void aSecondBatchOfABlockAppliedDuringADecisionIsRefused() {
        var world = World.open();
        world.a().createPastTheMinter("e", cell(1));
        world.a().createPastTheMinter("x", cell(1));
        world.a().cross("x", BUBBLE_B);
        world.a().tick();
        world.b().createPastTheMinter("f", cell(2));
        world.b().cross("f", BUBBLE_A);
        world.b().tick();
        var mine = world.only(A);
        var theirs = world.only(B);
        var height = world.log.decideTogether(List.of(theirs, mine));
        var first = world.a().maps.apply(theirs.batch, height);
        world.a().outbox = world.a().outbox.report(theirs.batch.id(), first);
        var refused = assertThrows(IllegalStateException.class, () -> decideOnTheLiveMaps(world, () -> {
            var result = world.a().maps.apply(mine.batch, height);
            world.a().outbox = world.a().outbox.report(mine.batch.id(), result);
        }));
        assertTrue(refused.getMessage().contains("while the node was deciding"), refused::getMessage);
    }

    /**
     * A decides on its live maps, not on a copy, and {@code during} runs once while it does: as it asks the view how
     * many members there are, for the move of "e", which A must have created.
     */
    private static SubmitRule.Decision decideOnTheLiveMaps(World world, Runnable during) {
        var a = world.a();
        var view = new TreeSet<Digest>(OwnershipMap.NODE_ORDER) {
            private boolean ran;

            @Override
            public int size() {
                if (!ran) {
                    ran = true;
                    during.run();
                }
                return super.size();
            }
        };
        view.addAll(a.view);
        return SubmitRule.decide(new SubmitRule.Inputs(
        new RunRule.NodeView(true, A, a.maps, a.outbox, a.states, Set.of(), true), a.creations.snapshot(),
        Map.of("e", cell(1)),
        false,
        List.of(),
        1, null, 1, List.of(new SubmitRule.Crossing("e", BUBBLE_B, TestNode.state(1))), List.of(), List.of(), List.of(),
        List.of(), List.of(), false, List.of(), Set.of(), view, view, 16, 1 << 20));
    }

    @Test
    void aRefusedRemovalIsCountedOnAnOpenNodeAndOnTheOneThatStops() {
        for (boolean stopped : new boolean[] { false, true }) {
            var world = World.open();
            // One whose state is still on its way.
            world.holdMail = true;
            world.a().createPastTheMinter("waits", cell(1));
            world.a().cross("waits", BUBBLE_B);
            world.a().tick();
            world.log.decideAll();
            world.deliverAll();
            assertEquals(RunRule.Verdict.AWAITED, world.b().verdict("waits"));
            if (stopped) {
                world.closeRun(B);
                world.catchUp(world.b());
            }
            world.b().remove("waits");
            var decision = world.b().tick();
            assertEquals(1, decision.refusals().mayNotRun(), () -> "stopped: " + stopped);
            assertTrue(decision.outbox().heldRemovals().isEmpty());
        }
    }

    /**
     * A held item whose entry has not changed, and that is not the node's to propose: here the entity is B's, and A
     * holds neither. The reports and a restore give up only what has changed, so this is the decision's to give up.
     */
    @Test
    void aHeldItemThatIsNotTheNodesIsGivenUpAndCounted() {
        var world = World.open();
        world.moveToB("e");
        world.moveToB("f");
        var a = world.a();
        var move = new Move("e", 1, A, C, BUBBLE_C, TestNode.state(1), null);
        a.outbox = new Outbox(a.outbox.run(), a.outbox.nextSequence(), a.outbox.reports(), a.outbox.undecided(),
                              List.of(move), List.of(new Removal("f", 1)));
        var decision = a.tick();
        assertNull(decision.newBatch());
        assertTrue(decision.outbox().heldMoves().isEmpty() && decision.outbox().heldRemovals().isEmpty());
        assertEquals(2, decision.refusals().overtaken());
    }

    /** A report queued before a restore and passed after it counts against the new maps, which did not apply it. */
    @Test
    void aReportPassedAfterTheRestoreItWasQueuedBeforeMakesDecisionsThrowUntilAnotherRestore() {
        var world = World.open();
        var a = world.a();
        var queued = new BatchId(B, 909, 0);
        var checkpoint = a.maps.checkpoint();
        a.restartFrom(checkpoint, a.log.height());
        a.tick();
        a.outbox = a.outbox.report(queued, ApplyResult.ignored(ApplyResult.Status.APPLIED));
        assertThrows(IllegalStateException.class, a::tick);
        // Later blocks count on both sides, so the difference stays.
        world.b().createPastTheMinter("f", cell(2));
        world.b().cross("f", BUBBLE_A);
        world.b().tick();
        world.decide(world.only(B));
        world.catchUp(a);
        assertNull(a.failure);
        assertThrows(IllegalStateException.class, a::tick);
        // Another restore starts both counts again.
        a.restartFrom(a.maps.checkpoint(), a.log.height());
        a.tick();
    }

    @Test
    void anInputThatIsMissingIsRefused() {
        var world = World.open();
        var node = world.a().nodeView();
        var none = world.a().creations.snapshot();
        assertThrows(NullPointerException.class, () -> new SubmitRule.Inputs(
        null, none, Map.of(), false, List.of(), 1, null, 1, List.of(), List.of(), List.of(), List.of(), List.of(),
        List.of(), false, List.of(), Set.of(), Set.of(), Set.of(), 1, 1));
        assertThrows(NullPointerException.class, () -> new SubmitRule.Inputs(
        node, none, Map.of(), false, List.of(), 1, null, 1, List.of(), List.of(), List.of(), List.of(), List.of(),
        List.of(), false, List.of(), null, Set.of(), Set.of(), 1, 1));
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
        world.a().createPastTheMinter("f", cell(1));
        world.a().cross("f", BUBBLE_B);
        assertFalse(world.a().tick().newBatch().moves().isEmpty());
        assertNull(world.a().tick().newBatch());
    }
}
