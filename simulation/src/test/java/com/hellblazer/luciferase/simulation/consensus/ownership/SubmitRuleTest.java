/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import javax.vecmath.Point3d;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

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
        assertEquals(List.of(removalAt(B, "goes", 1)), decision.newBatch().removals());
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
        assertEquals(List.of(removalAt(B, "goes", 1)), world.b().outbox.heldRemovals());
        assertEquals(RunRule.Verdict.REMOVING, world.b().verdict("goes"), "removed, so it does not run");
        assertNull(world.b().tick().newBatch());

        world.decide(first);
        world.catchUp(world.b());
        decision = world.b().tick();
        assertEquals(List.of(removalAt(B, "goes", 1)), decision.newBatch().removals());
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
    void aRemovalWaitsForAnUndecidedMoveAndGoesWithTheRegion() {
        var world = World.open();
        world.moveToB("moving");
        world.moveToB("placed");
        world.b().cross("moving", BUBBLE_C);
        world.b().tick();
        world.b().remove("moving");
        assertNull(world.b().tick().newBatch(), "decided after the move, it would be skipped");
        assertEquals(List.of("moving"), world.b().outbox.heldRemovals().stream().map(Removal::entityId).toList());
        assertEquals(RunRule.Verdict.REMOVING, world.b().verdict("moving"));
        assertEquals(0, world.b().refusals.mayNotRun());
        world.b().remove("moving");
        assertNull(world.b().tick().newBatch());
        assertEquals(1, world.b().outbox.heldRemovals().size(), "asked twice, held once");
        assertEquals(0, world.b().refusals.mayNotRun());

        world.give(BUBBLE_B, world.b(), C, 101);
        world.catchUp(world.b());
        world.b().remove("placed");
        world.b().tick();
        assertEquals(1, world.b().refusals.mayNotRun(), "it went with its region");
        assertTrue(world.b().outbox.heldRemovals().isEmpty(), "and so did the one held: its state says so");
        world.log.decideAll();
        world.settle();
        assertNull(World.owner(world.a(), "moving"));
        assertEquals(List.of(world.c()), world.runners("placed"));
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
        world.a().view.add(B);
        assertEquals(List.of("e"), moved(world.a().tick().newBatch()));
    }

    @Test
    void aRemovalCutAtTheSizeLimitGoesIntoTheNextBatch() {
        var world = World.open();
        world.moveToB("r1");
        world.moveToB("r2");
        world.b().maxBatchBytes = 1;
        world.b().remove("r1");
        world.b().remove("r2");
        assertEquals(List.of(removalAt(B, "r1", 1)), world.b().tick().newBatch().removals());
        assertEquals(List.of(removalAt(B, "r2", 1)), world.b().outbox.heldRemovals());
        assertEquals(List.of(removalAt(B, "r2", 1)), world.b().tick().newBatch().removals());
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
            assertTrue(batch.moves().stream().allMatch(m -> m.targetBubble().equals(BUBBLE_A)));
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
        new RunRule.NodeView(true, A, a.maps, a.outbox, a.states, a.regions, Set.of(), true), a.creations.snapshot(),
        Map.of("e", cell(1)),
        false,
        List.of(),
        1, null, 1, List.of(new SubmitRule.Crossing("e", BUBBLE_B, TestNode.state(1))), List.of(), List.of(), null, false,
        List.of(), Set.of(), view, view, 16, 1 << 20));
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
        var a = world.a();
        a.outbox = new Outbox(a.outbox.run(), a.outbox.nextSequence(), a.outbox.reports(), a.outbox.undecided(),
                              List.of(removalAt(A, "e", 1)));
        var decision = a.tick();
        assertNull(decision.newBatch());
        assertTrue(decision.outbox().heldRemovals().isEmpty());
        assertEquals(1, decision.refusals().overtaken());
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

    /** With backups a node says that it has a region once a backup that has it is confirmed, and names that height. */
    @Test
    void aRegionIsReportedOnceAConfirmedBackupHasIt() {
        var world = World.open();
        world.give(BUBBLE_C, world.c(), A, 101);
        world.deliverAll();
        var a = world.a();
        var at = new BackupName(5, 2);
        for (var confirmed : new SubmitRule.Confirmed[] { SubmitRule.Confirmed.NOTHING,
                                                          new SubmitRule.Confirmed(at, Map.of(BUBBLE_A, 1L)),
                                                          new SubmitRule.Confirmed(at, Map.of(BUBBLE_C, 1L)) }) {
            assertEquals(List.of(), regionArrivals(world, confirmed), confirmed::toString);
        }
        var arrived = List.of(new RegionArrival(BUBBLE_C, 2));
        assertEquals(arrived, regionArrivals(world, new SubmitRule.Confirmed(at, Map.of(BUBBLE_C, 2L))));
        assertEquals(arrived, regionArrivals(world, null), "a node that makes no backups does not wait for one");
        assertEquals(2, batchWith(world, new SubmitRule.Confirmed(at, Map.of())).seen());
        assertEquals(at, batchWith(world, new SubmitRule.Confirmed(at, Map.of())).regions().confirmed());
        assertEquals(a.maps.height(), batchWith(world, null).seen());
        assertEquals(0, batchWith(world, SubmitRule.Confirmed.NOTHING).seen());
    }

    /**
     * In one batch the log moves the entity before its target region. The state that goes with the region is without the
     * entity, so the two may not go together.
     */
    @Test
    void anEntityDoesNotGoIntoARegionInTheBatchThatGivesItAway() {
        var world = World.open();
        var a = world.a();
        a.createPastTheMinter("in", cell(1));
        a.createPastTheMinter("out", cell(1));
        var given = new RegionMove(B, List.of(new RegionMove.Given(BUBBLE_B, 1)), List.of());
        var batch = decide(world, List.of(crossing("in", BUBBLE_B), crossing("out", BUBBLE_C)),
                           new RegionsToGive.Now(Set.of(BUBBLE_B), given)).newBatch();
        assertEquals(given, batch.regions().move());
        assertEquals(List.of("out"), moved(batch));
        assertEquals(List.of("in"), moved(decide(world, List.of(crossing("in", BUBBLE_B)),
                                                 RegionsToGive.Now.NOTHING).newBatch()));
    }

    /** A crossing between two regions of the node needs no log, but for one whose border is closed. */
    @Test
    void anEntityCrossesAClosedBorderInTheNodeThroughTheLog() {
        var world = World.open();
        world.give(BUBBLE_C, world.c(), A, 101);
        world.deliverAll();
        world.a().createPastTheMinter("e", cell(1));
        var crossing = List.of(crossing("e", BUBBLE_C));
        for (var closed : List.of(BUBBLE_A, BUBBLE_C)) {
            assertEquals(List.of("e"), moved(decide(world, crossing, new RegionsToGive.Now(Set.of(closed), null)).newBatch()));
        }
        for (var now : List.of(RegionsToGive.Now.NOTHING, new RegionsToGive.Now(Set.of(BUBBLE_B), null))) {
            var batch = decide(world, crossing, now).newBatch();
            assertTrue(batch == null || batch.moves().isEmpty(), now::toString);
        }
    }

    private static SubmitRule.Crossing crossing(String id, UUID target) {
        return new SubmitRule.Crossing(id, target, TestNode.state(1));
    }

    private static SubmitRule.Decision decide(World world, List<SubmitRule.Crossing> crossings, RegionsToGive.Now giving) {
        var a = world.a();
        var cells = crossings.stream().collect(Collectors.<SubmitRule.Crossing, String, TetreeKey<?>>toMap(
        SubmitRule.Crossing::entityId, c -> cell(1)));
        return SubmitRule.decide(new SubmitRule.Inputs(a.nodeView(), a.creations.snapshot(), cells, false, List.of(), null,
                                                       1, null, 1, crossings, List.of(), List.of(), null, giving, false,
                                                       Batch.Mark.NONE, List.of(), Set.of(), a.view, a.view, 16, 1 << 20));
    }

    private static List<RegionArrival> regionArrivals(World world, SubmitRule.Confirmed confirmed) {
        return batchWith(world, confirmed).regions().arrivals();
    }

    private static Batch batchWith(World world, SubmitRule.Confirmed confirmed) {
        var a = world.a();
        return SubmitRule.decide(new SubmitRule.Inputs(a.nodeView(), a.creations.snapshot(), Map.of(), false, List.of(),
                                                       1, null, 1, List.of(), List.of(), List.of(), confirmed, true,
                                                       List.of(), Set.of(), a.view, a.view, 16, 1 << 20)).newBatch();
    }

    @Test
    void anInputThatIsMissingIsRefused() {
        var world = World.open();
        var node = world.a().nodeView();
        var none = world.a().creations.snapshot();
        assertThrows(NullPointerException.class, () -> new SubmitRule.Inputs(
        null, none, Map.of(), false, List.of(), 1, null, 1, List.of(), List.of(), List.of(), null, false,
        List.of(), Set.of(), Set.of(), Set.of(), 1, 1));
        assertThrows(NullPointerException.class, () -> new SubmitRule.Inputs(
        node, none, Map.of(), false, List.of(), 1, null, 1, List.of(), List.of(), List.of(), null, false,
        List.of(), null, Set.of(), Set.of(), 1, 1));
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
        for (var node : List.of(world.a(), world.b())) {
            var empty = node.tick().newBatch();
            assertTrue(empty.moves().isEmpty() && empty.removals().isEmpty() && empty.placement().isEmpty());
            assertTrue(empty.seen() >= removedAt);
            assertNull(node.tick().newBatch(), "that one will release it");
        }
        world.catchUp(world.p());
        assertNull(world.p().tick().newBatch(), "it hosts no region");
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
