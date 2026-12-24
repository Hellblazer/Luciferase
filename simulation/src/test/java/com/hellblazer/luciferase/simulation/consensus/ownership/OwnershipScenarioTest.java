/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3d;
import java.util.ArrayList;
import java.util.List;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The scripted scenarios of RDR-025's "Test Plan" that phase 2 can run, in the plan's order: on the maps, the two
 * decision functions and the scripted log. The exhaustive and the randomized one have their own classes.
 */
@Timeout(60)
class OwnershipScenarioTest {

    private static final String E = "e";

    /** The new batch of {@code node}'s tick, decided and in the log; nobody has applied it yet. */
    private static long decideNewBatch(World world, TestNode node) {
        var decision = node.tick();
        assertNotNull(decision.newBatch(), () -> node + " filled no batch");
        return world.decide(world.log.pending()
                                     .stream()
                                     .filter(s -> s.batch.id().equals(decision.newBatch().id()))
                                     .findFirst()
                                     .orElseThrow());
    }

    @Test
    void aMoveThatComesOutOfTheLogAgainAfterTheEntityWasRemovedDoesNotBringItBack() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        var move = decideNewBatch(world, world.a());
        world.deliverAll();
        world.b().remove(E);
        decideNewBatch(world, world.b());
        world.deliverAll();
        assertTrue(world.c().maps.ownership().tombstone(E).isPresent());

        world.log.repeat(move);
        world.deliverAll();
        assertNull(owner(world.c(), E), "before the tombstone is dropped");
        assertTrue(world.runners(E).isEmpty());

        world.settle();
        world.nodes.values()
                   .forEach(n -> assertTrue(n.maps.ownership().tombstone(E).isEmpty(), n + " kept the tombstone"));
        world.log.repeat(move);
        world.deliverAll();
        world.settle();
        assertNull(owner(world.c(), E), "after the tombstone is dropped");
        assertTrue(world.runners(E).isEmpty());
        world.assertMapsEqual();
    }

    @Test
    void aRemovalDecidedWhileABatchOfTheCreatorIsUndecidedKeepsItsTombstone() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        var first = world.only(A);
        world.a().view.remove(B);
        world.a().tick();
        var withdrawal = world.log.pendingFrom(A).get(1);
        world.decide(withdrawal);
        world.deliverAll();
        assertEquals(List.of(world.a()), world.runners(E));
        world.a().crossing.clear();

        world.a().remove(E);
        var removal = decideNewBatch(world, world.a());
        world.deliverAll();
        // A now sends a batch whose seen is at or above the removal; it is decided before the first one.
        var empty = world.a().tick().newBatch();
        assertTrue(empty.moves().isEmpty() && empty.removals().isEmpty() && empty.seen() >= removal);
        world.decide(world.log.pendingFrom(A).getLast());
        world.deliverAll();
        assertTrue(world.c().maps.ownership().tombstone(E).isPresent(), "an earlier batch of A is still undecided");

        world.decide(first);
        world.deliverAll();
        assertNull(owner(world.c(), E));
        assertTrue(world.runners(E).isEmpty());
        assertTrue(world.c().maps.ownership().tombstone(E).isEmpty(), "every batch up to the empty one is applied");
        world.assertMapsEqual();
    }

    @Test
    void anEntityItsNewOwnerRemovedDoesNotReturnWithTheLostNodesBatch() {
        for (boolean lostNodeCreated : new boolean[] { false, true }) {
            for (boolean lostBatchRemoves : new boolean[] { false, true }) {
                var world = World.open();
                if (lostNodeCreated) {
                    world.b().create(E, cell(2));
                    world.b().cross(E, BUBBLE_A);
                    world.settle();
                    world.a().cross(E, BUBBLE_B);
                    world.settle();
                } else {
                    world.moveToB(E);
                }
                assertEquals(List.of(world.b()), world.runners(E));
                if (lostBatchRemoves) {
                    world.b().remove(E);
                } else {
                    world.b().cross(E, BUBBLE_A);
                }
                world.b().tick();
                var stale = world.only(B);

                world.c().reassignment = Reassignment.start(B, C, world.c().maps);
                world.settle(world.b());
                assertEquals(C, owner(world.c(), E));
                assertEquals(List.of(world.c()), world.runners(E).stream().filter(n -> n != world.b()).toList());
                world.c().remove(E);
                world.settle(world.b());
                assertNull(owner(world.c(), E));

                world.decide(stale);
                world.settle();
                for (var node : world.nodes.values()) {
                    assertNull(owner(node, E), () -> node + " has it back");
                }
                assertTrue(world.runners(E).isEmpty());
                world.assertMapsEqual();
            }
        }
    }

    @Test
    void aRemovalAndAReassignmentUndecidedTogetherDecideInLogOrder() {
        for (boolean removalFirst : new boolean[] { true, false }) {
            var world = World.open();
            world.moveToB(E);
            world.b().remove(E);
            world.b().tick();
            var removal = world.only(B);
            world.c().reassignment = Reassignment.start(B, C, world.c().maps);
            world.c().tick();
            var reassignment = world.only(C);
            assertTrue(world.runners(E).isEmpty(), "nobody runs it while both are undecided");

            world.decide(removalFirst ? removal : reassignment);
            world.deliverAll();
            world.decide(removalFirst ? reassignment : removal);
            world.deliverAll();
            world.settle();
            if (removalFirst) {
                assertNull(owner(world.a(), E));
                assertTrue(world.runners(E).isEmpty());
            } else {
                assertEquals(C, owner(world.a(), E));
                assertEquals(List.of(world.c()), world.runners(E));
            }
            world.assertMapsEqual();
        }
    }

    @Test
    void tombstonesAreDroppedExceptThoseOfACreatorThatStopped() {
        var world = World.open();
        var creators = List.of(world.a(), world.b(), world.c());
        var bubbles = List.of(BUBBLE_A, BUBBLE_B, BUBBLE_C);
        int created = 0;
        for (int round = 0; round < 30; round++) {
            boolean cStopped = round >= 10;
            int i = round % (cStopped ? 2 : 3);
            var creator = creators.get(i);
            var other = creators.get((i + 1) % (cStopped ? 2 : 3));
            var id = "e" + round;
            if (creator == world.c()) {
                created++;
            }
            creator.create(id, cell(i + 1));
            creator.cross(id, bubbles.get((i + 1) % (cStopped ? 2 : 3)));
            if (cStopped) {
                world.settle(world.c());
            } else {
                world.settle();
            }
            other.remove(id);
            if (cStopped) {
                world.settle(world.c());
            } else {
                world.settle();
            }
            if (round == 9) {
                // C's last entities are removed only after it has stopped.
                for (int k = 0; k < 3; k++) {
                    var late = "late" + k;
                    created++;
                    world.c().create(late, cell(3));
                    world.c().cross(late, BUBBLE_A);
                }
                world.settle();
            }
        }
        for (int k = 0; k < 3; k++) {
            world.a().remove("late" + k);
        }
        world.settle(world.c());
        var tombstones = world.a().maps.ownership().tombstones();
        assertFalse(tombstones.isEmpty(), "the stopped creator's stay");
        assertTrue(tombstones.values().stream().allMatch(t -> t.creator().equals(C)), () -> tombstones.toString());
        assertTrue(tombstones.size() <= created);
        assertEquals(3, tombstones.size());

        // A creator with nothing to send and no decision: one empty batch per block with a removal, not one per tick.
        for (int i = 0; i < 3; i++) {
            world.a().create("x" + i, cell(1));
            world.a().cross("x" + i, BUBBLE_B);
        }
        world.settle(world.c());
        assertTrue(world.log.pendingFrom(A).isEmpty());
        for (int i = 0; i < 3; i++) {
            world.b().remove("x" + i);
            var removal = decideNewBatch(world, world.b());
            world.catchUp(world.a());
            world.catchUp(world.b());
            for (int tick = 0; tick < 20; tick++) {
                world.a().tick();
            }
            var pending = world.log.pendingFrom(A);
            assertEquals(i + 1, pending.size(), () -> pending.toString());
            var newest = pending.getLast().batch;
            assertTrue(newest.moves().isEmpty() && newest.removals().isEmpty() && newest.seen() >= removal);
        }
        // A block without a removal calls for none.
        world.b().create("y", cell(2));
        world.b().cross("y", BUBBLE_A);
        decideNewBatch(world, world.b());
        world.catchUp(world.a());
        for (int tick = 0; tick < 20; tick++) {
            world.a().tick();
        }
        assertEquals(3, world.log.pendingFrom(A).size());
    }

    @Test
    void aCancelledSubmissionLeavesTheEntityFrozenUntilTheBatchIsDecided() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        var first = world.only(A);
        world.log.cancel(first);
        for (int tick = 0; tick < 5; tick++) {
            world.tickAll();
            assertTrue(world.runners(E).isEmpty(), "no timer gives the entity back");
        }
        var again = world.log.pendingFrom(A);
        assertEquals(2, again.size(), "the same batch is submitted again once");
        assertEquals(first.batch, again.get(1).batch);
        world.log.lose(again.get(1));
        world.a().tick();
        world.decide(first);
        world.deliverAll();
        assertEquals(List.of(world.b()), world.runners(E));
        world.settle();
        assertEquals(List.of(world.b()), world.runners(E));
        world.assertMapsEqual();
    }

    @Test
    void aTargetThatLeavesWhileTheBatchIsUndecidedLeavesOneOwner() {
        for (boolean moveFirst : new boolean[] { true, false }) {
            var world = World.open();
            world.a().create(E, cell(1));
            world.a().cross(E, BUBBLE_B);
            world.a().tick();
            var move = world.only(A);
            world.a().view.remove(B);
            world.a().tick();
            var withdrawal = world.log.pendingFrom(A).get(1);
            assertEquals(A, withdrawal.batch.moves().getFirst().target());
            assertEquals(move.batch.moves().getFirst().version(), withdrawal.batch.moves().getFirst().version());
            assertEquals(1, world.log.pendingFrom(A).stream().skip(1).count(), "one withdrawal, not one per tick");
            world.a().tick();
            assertEquals(2, world.log.pendingFrom(A).size());

            world.decide(moveFirst ? move : withdrawal);
            world.deliverAll();
            world.decide(moveFirst ? withdrawal : move);
            world.deliverAll();
            var expected = moveFirst ? B : A;
            for (var node : world.nodes.values()) {
                assertEquals(expected, owner(node, E), () -> node.toString());
            }
            assertEquals(List.of(world.node(expected)), world.runners(E));
            world.assertMapsEqual();
        }
    }

    @Test
    void theTargetMayApplyTheBlockLongBeforeTheSourceAndTheReverse() {
        for (boolean targetFirst : new boolean[] { true, false }) {
            var world = World.open();
            world.a().create(E, cell(1));
            world.a().cross(E, BUBBLE_B);
            decideNewBatch(world, world.a());
            var early = targetFirst ? world.b() : world.a();
            var late = targetFirst ? world.a() : world.b();
            world.deliver(early);
            for (int tick = 0; tick < 20; tick++) {
                world.tickAll();
                assertEquals(targetFirst ? List.of(world.b()) : List.of(), world.runners(E), "tick " + tick);
            }
            world.deliver(late);
            assertEquals(List.of(world.b()), world.runners(E));
        }
    }

    @Test
    void aNodeThatRestartsInTheMiddleOfALongLogDoesNotRunWhatALaterBlockGivesAway() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.settle();
        for (int i = 0; i < 5; i++) {
            world.a().create("filler" + i, cell(1));
            world.a().cross("filler" + i, BUBBLE_C);
            world.settle();
        }
        world.b().cross(E, BUBBLE_C);
        decideNewBatch(world, world.b());
        world.catchUp(world.c());
        assertEquals(List.of(world.c()), world.runners(E));

        world.b().crash();
        world.b().restart();
        world.b().tick();
        var opening = world.only(B);
        world.decide(opening);
        while (world.b().log.behind()) {
            world.deliver(world.b());
            world.b().tick();
            world.check();
            assertFalse(world.b().running().contains(E), "at height " + world.b().log.height());
        }
        world.settle();
        assertEquals(List.of(world.c()), world.runners(E));
        world.assertMapsEqual();
    }

    @Test
    void aQueuedBatchOfACrashedSourceCountsOnlyIfItComesBeforeTheNewRunOpens() {
        for (boolean batchFirst : new boolean[] { true, false }) {
            var world = World.open();
            world.moveToB(E);
            world.b().cross(E, BUBBLE_C);
            world.b().tick();
            var queued = world.only(B);
            world.b().crash();
            world.b().restart();
            world.catchUp(world.b());
            world.b().tick();
            var opening = world.log.pendingFrom(B).getLast();

            world.decide(batchFirst ? queued : opening);
            world.deliverAll();
            world.decide(batchFirst ? opening : queued);
            world.deliverAll();
            world.settle();
            var expected = batchFirst ? world.c() : world.b();
            assertEquals(List.of(expected), world.runners(E));
            assertEquals(expected.self, owner(world.a(), E));
            if (!batchFirst) {
                assertEquals(ApplyResult.Status.CLOSED_RUN,
                             world.a().applied.stream()
                                              .map(ApplyResult::status)
                                              .filter(s -> s == ApplyResult.Status.CLOSED_RUN)
                                              .findFirst()
                                              .orElse(null));
            }
            world.assertMapsEqual();
        }
    }

    @Test
    void aFirstBatchThatComesLastAfterAWithdrawalAMoveAndARemovalChangesNothing() {
        for (boolean fromCreator : new boolean[] { true, false }) {
            var world = World.open();
            if (fromCreator) {
                world.a().create(E, cell(1));
            } else {
                world.c().create(E, cell(3));
                world.c().cross(E, BUBBLE_A);
                world.settle();
            }
            world.a().cross(E, BUBBLE_B);
            world.a().tick();
            var first = world.only(A);
            world.a().view.remove(B);
            world.a().tick();
            world.decide(world.log.pendingFrom(A).get(1));
            world.deliverAll();
            assertEquals(List.of(world.a()), world.runners(E));
            world.a().view.add(B);

            world.a().cross(E, BUBBLE_C);
            decideNewBatch(world, world.a());
            world.deliverAll();
            assertEquals(List.of(world.c()), world.runners(E));
            world.c().remove(E);
            decideNewBatch(world, world.c());
            world.deliverAll();
            // Whatever the creator may send to drop the tombstone is decided before the first batch comes out.
            var creator = fromCreator ? world.a() : world.c();
            creator.tick();
            world.log.pending().stream().filter(s -> s != first && !s.batch.equals(first.batch)).toList()
                     .forEach(world.log::decide);
            world.deliverAll();
            if (!fromCreator) {
                assertTrue(world.b().maps.ownership().tombstone(E).isEmpty(), "dropped before the first batch");
            }

            world.decide(first);
            world.deliverAll();
            world.settle();
            for (var node : world.nodes.values()) {
                assertNull(owner(node, E), () -> node + " has it back");
            }
            assertTrue(world.runners(E).isEmpty());
            world.assertMapsEqual();
        }
    }

    @Test
    void whenTheLogStopsDecidingNoNewBatchIsMadeAtTheLimitAndTheOthersKeepRunning() {
        var world = World.open();
        world.a().maxUndecided = 3;
        for (int i = 0; i < 10; i++) {
            world.a().create("e" + i, cell(1));
        }
        world.a().create("stays", cell(1));
        for (int i = 0; i < 10; i++) {
            world.a().cross("e" + i, BUBBLE_B);
            var refused = world.a().refusals.atLimit();
            world.tickAll();
            assertEquals(Math.min(i + 1, 3), world.a().outbox.undecided().size());
            if (i >= 3) {
                assertTrue(world.a().refusals.atLimit() > refused, "tick " + i);
                assertEquals(List.of(world.a()), world.runners("e" + i), "not proposed, so it keeps running");
            } else {
                assertTrue(world.runners("e" + i).isEmpty());
            }
        }
        assertEquals(List.of(world.a()), world.runners("stays"));
        assertEquals(3, world.log.pendingFrom(A).size());
    }

    @Test
    void belowFourMembersNoNewMoveIsMadeAndUndecidedEntitiesStayFrozen() {
        for (int members : new int[] { 2, 3 }) {
            var world = World.open();
            var present = List.of(A, B, C, P).subList(0, members);
            world.log.members(present);
            world.a().view.retainAll(present);
            world.a().create(E, cell(1));
            world.a().cross(E, BUBBLE_B);
            var decision = world.a().tick();
            assertNull(decision.newBatch(), members + " members");
            assertEquals(1, decision.refusals().fewerThanFour());
            assertEquals(List.of(world.a()), world.runners(E));
            assertTrue(world.log.pending().isEmpty());
        }
        // Each of the two counts alone refuses.
        for (boolean choam : new boolean[] { true, false }) {
            var world = World.open();
            if (choam) {
                world.log.members(List.of(A, B, C));
            } else {
                world.a().view.remove(P);
            }
            world.a().create(E, cell(1));
            world.a().cross(E, BUBBLE_B);
            assertNull(world.a().tick().newBatch());
            assertEquals(1, world.a().refusals.fewerThanFour());
        }
        // Four, of which one leaves while a batch is undecided.
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().create("other", cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        world.a().view.remove(P);
        world.a().cross("other", BUBBLE_B);
        var decision = world.a().tick();
        assertNull(decision.newBatch());
        assertEquals(1, decision.refusals().fewerThanFour());
        assertEquals(RunRule.Verdict.UNDECIDED, world.a().verdict(E));
        assertEquals(RunRule.Verdict.RUN, world.a().verdict("other"));
        assertEquals(1, world.a().outbox.undecided().size(), "it is what the operator is told about");
    }

    @Test
    void aNodeThatIsCutOffAndStillRunningStopsWhenItAppliesTheReassignment() {
        var world = World.open();
        world.moveToB(E);
        world.cutOff.add(B);
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        decideNewBatch(world, world.c());
        world.catchUp(world.c());
        // The stated limit: two nodes run it until the cut-off node sees the log again.
        assertTrue(world.b().running().contains(E));
        assertTrue(world.c().running().contains(E));
        world.catchUp(world.b());
        assertEquals(List.of(world.c()), world.runners(E));
        assertFalse(world.b().store.containsKey(E));
        world.cutOff.clear();
        world.settle();
        world.assertMapsEqual();
    }

    @Test
    void theFirstOfTwoDifferentSeedsIsTheOneEveryMapHolds() {
        var world = World.unopened(3);
        var other = List.of(new PlacementEntry(BUBBLE_A, cell(1), C), new PlacementEntry(BUBBLE_B, cell(2), A),
                            new PlacementEntry(BUBBLE_C, cell(3), B));
        world.b().seed = other;
        world.c().seed = null;
        world.a().tick();
        world.b().tick();
        world.decide(world.only(A));
        world.decide(world.only(B));
        world.catchUp(world.a());
        world.catchUp(world.b());
        world.settle();
        for (var node : world.nodes.values()) {
            assertEquals(seed(), List.copyOf(node.maps.placement().entries()), () -> node.toString());
            assertTrue(node.maps.placement().placedOn(P).isEmpty());
        }
        world.assertMapsEqual();
    }

    @Test
    void aBubbleSeededOntoAPaddingMemberIsReportedAndRunByNobody() {
        var bubble = BUBBLE_C;
        var onPadding = List.of(new PlacementEntry(BUBBLE_A, cell(1), A), new PlacementEntry(BUBBLE_B, cell(2), B),
                                new PlacementEntry(bubble, cell(3), P));
        for (boolean seedFirst : new boolean[] { true, false }) {
            var world = World.unopened(4);
            world.a().seed = onPadding;
            world.b().seed = null;
            world.c().seed = null;
            world.a().tick();
            world.p().tick();
            var seeded = world.only(A);
            var marked = world.only(P);
            world.decide(seedFirst ? seeded : marked);
            world.decide(seedFirst ? marked : seeded);
            world.settle();
            for (var node : world.nodes.values()) {
                assertTrue(node.reports.contains("padding " + bubble), () -> node + " says " + node.reports);
                assertEquals(1, node.maps.paddingConflicts().size());
            }
            world.p().create(E, cell(3));
            assertEquals(RunRule.Verdict.PADDING, world.p().verdict(E));
            world.a().create("f", cell(3));
            assertEquals(RunRule.Verdict.PLACED_ELSEWHERE, world.a().verdict("f"));
            assertTrue(world.runners(E).isEmpty());

            // Once from a checkpoint.
            var checkpoint = world.a().maps.checkpoint();
            var height = world.a().log.height();
            world.c().crash();
            world.c().reports.clear();
            world.c().restartFrom(checkpoint, height);
            assertTrue(world.c().reports.contains("padding " + bubble));
        }
    }

    @Test
    void aBubbleReassignedWhileAMoveIntoItIsUndecidedEndsWithOneRunner() {
        for (boolean moveFirst : new boolean[] { true, false }) {
            var world = World.open();
            world.a().create(E, cell(1));
            world.a().cross(E, BUBBLE_B);
            world.a().tick();
            var move = world.only(A);
            world.c().reassignment = Reassignment.start(B, C, world.c().maps);
            world.c().tick();
            var reassignment = world.only(C);
            world.decide(moveFirst ? move : reassignment);
            world.deliverAll();
            world.decide(moveFirst ? reassignment : move);
            world.deliverAll();
            world.settle(world.b());
            assertEquals(C, owner(world.a(), E));
            assertEquals(List.of(world.c()), world.runners(E).stream().filter(n -> n != world.b()).toList());
            world.settle();
            assertEquals(List.of(world.c()), world.runners(E));
            world.assertMapsEqual();
        }
    }

    @Test
    void aLateOpeningOfAnOlderRunMakesTheNodeProposeItsUndecidedContentsAgain() {
        var world = World.open();
        // B restarts twice; the opening of the middle run stays queued.
        world.b().crash();
        world.b().restart();
        world.catchUp(world.b());
        world.b().tick();
        var older = world.only(B);
        world.queued.add(older);
        world.b().crash();
        world.b().restart();
        world.settle();
        assertEquals(List.of(older), world.log.pendingFrom(B));
        world.moveToB("moves");
        world.a().create("goes", cell(1));
        world.a().cross("goes", BUBBLE_B);
        world.settle();
        world.b().create("idle", cell(2));

        world.b().cross("moves", BUBBLE_C);
        world.b().remove("goes");
        world.b().tick();
        var undecided = world.log.pendingFrom(B).stream().filter(s -> s != older).findFirst().orElseThrow();
        var oldRun = world.b().outbox.run();
        world.decide(older);
        world.deliverAll();
        assertTrue(world.a().maps.ownership().isClosed(B, oldRun));
        assertStopped(world.b(), "moves", "goes", "idle");

        world.b().tick();
        var opening = world.log.pendingFrom(B).getLast();
        assertNotEquals(oldRun, opening.batch.id().run());
        assertTrue(opening.batch.opens());
        world.log.cancel(undecided);
        world.b().tick();
        assertEquals(2, world.log.pendingFrom(B).size(), "a closed run's batch is not submitted again");
        world.log.lose(undecided);
        assertStopped(world.b(), "moves", "goes", "idle");

        world.decide(opening);
        world.deliverAll();
        assertEquals(List.of(world.b()), world.runners("idle"), "it runs again");
        assertEquals(RunRule.Verdict.UNDECIDED, world.b().verdict("moves"), "held for the new run");
        assertEquals(RunRule.Verdict.UNDECIDED, world.b().verdict("goes"), "held for the new run");
        var again = world.b().tick().newBatch();
        assertEquals("moves", again.moves().getFirst().entityId());
        assertEquals("goes", again.removals().getFirst().entityId());
        assertTrue(world.b().outbox.undecided().stream().allMatch(x -> x.id().run() == opening.batch.id().run()));
        world.settle();
        assertEquals(C, owner(world.a(), "moves"));
        assertNull(owner(world.a(), "goes"));
        assertEquals(List.of(world.c()), world.runners("moves"));
        world.assertMapsEqual();
    }

    @Test
    void oneOfTwoEntitiesWithTheSameIdentifierIsRunAndTheOtherReported() {
        for (boolean aFirst : new boolean[] { true, false }) {
            var world = World.open();
            world.a().create(E, cell(1));
            world.b().create(E, cell(2));
            world.a().cross(E, BUBBLE_C);
            world.b().cross(E, BUBBLE_C);
            // Both exist and are not yet in a map: the one case in which two nodes run one identifier.
            world.a().tick();
            world.b().tick();
            var fromA = world.only(A);
            var fromB = world.only(B);
            world.decide(aFirst ? fromA : fromB);
            world.decide(aFirst ? fromB : fromA);
            world.deliverAll();
            world.settle();
            var loser = aFirst ? world.b() : world.a();
            assertEquals(List.of(world.c()), world.runners(E));
            assertTrue(loser.rejected.contains(E), () -> loser + " rejected " + loser.rejected);
            assertEquals(RunRule.Verdict.REJECTED_IDENTIFIER, loser.verdict(E));
            assertTrue(world.c().reports.stream().anyMatch(r -> r.startsWith("duplicate " + E)));
            world.assertMapsEqual();
        }
        // With a tombstone in place of the first entity.
        var world = World.open();
        world.a().create(E, cell(1));
        world.b().create(E, cell(2));
        world.a().cross(E, BUBBLE_C);
        world.settle(world.b());
        world.c().remove(E);
        world.settle(world.b());
        assertTrue(world.a().maps.ownership().tombstones().isEmpty(), "dropped before B has seen it");
        world.b().cross(E, BUBBLE_C);
        while (world.b().log.behind()) {
            world.deliver(world.b());
        }
        assertEquals(RunRule.Verdict.REJECTED_IDENTIFIER, world.b().verdict(E));
        world.settle();
        assertTrue(world.runners(E).isEmpty(), "no entity is run under it, also after the tombstone is dropped");
        assertTrue(world.b().rejected.contains(E));
        world.assertMapsEqual();
    }

    @Test
    void aNodeThatRestoresACheckpointWithItsOwnOpeningBatchStartsAndDoesNotSubmitItAgain() {
        var world = World.open();
        world.moveToB(E);
        world.b().crash();
        world.b().restart();
        world.b().tick();
        var opening = world.only(B);
        world.decide(opening);
        world.catchUp(world.a());
        var checkpoint = world.a().maps.checkpoint();
        var height = world.a().log.height();

        world.b().restartFrom(checkpoint, height);
        var decision = world.b().tick();
        assertTrue(decision.submit().isEmpty(), () -> "submitted " + decision.submit());
        assertTrue(world.b().outbox.undecided().isEmpty());
        assertTrue(world.log.pendingFrom(B).isEmpty());
        assertEquals(List.of(world.b()), world.runners(E));
    }

    @Test
    void aWithdrawalGoesToTheNodeThatNowHoldsTheSourcesBubble() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        var move = world.only(A);
        // A's own bubble is placed on C while the move is undecided, and then B leaves A's view.
        world.c().reassignment = Reassignment.start(A, C, world.c().maps);
        decideNewBatch(world, world.c());
        world.deliverAll();
        // B leaves; a fifth member keeps the view at four, below which nothing new goes to another node.
        world.a().view.remove(B);
        world.a().view.add(World.digest("fifth"));
        world.a().tick();
        var withdrawal = world.log.pendingFrom(A).getLast();
        assertNotEquals(move.batch.id(), withdrawal.batch.id());
        var back = withdrawal.batch.moves().getFirst();
        assertEquals(C, back.target(), "the third node, not the source");
        assertEquals(BUBBLE_A, back.targetBubble());
        assertEquals(move.batch.moves().getFirst().version(), back.version());

        world.decide(withdrawal);
        world.deliverAll();
        world.decide(move);
        world.deliverAll();
        world.settle();
        assertEquals(C, owner(world.a(), E));
        assertEquals(List.of(world.c()), world.runners(E));
        world.assertMapsEqual();
    }

    @Test
    void belowFourMembersAnUndecidedBatchIsStillSubmittedAgainAndWithdrawn() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        var move = world.only(A);
        world.log.members(List.of(A, B, C));
        world.a().view.remove(P);
        world.log.lose(move);
        world.a().tick();
        var again = world.only(A);
        assertEquals(move.batch, again.batch);

        world.a().view.remove(B);
        world.a().tick();
        var withdrawal = world.log.pendingFrom(A).getLast();
        assertEquals(2, world.log.pendingFrom(A).size());
        assertEquals(A, withdrawal.batch.moves().getFirst().target());
        world.decide(withdrawal);
        world.deliverAll();
        assertEquals(List.of(world.a()), world.runners(E));
    }

    /**
     * A limit the owner has accepted (2026-12-23), to be stated in RDR-025. Rule 2 refuses a move of a tombstoned
     * identifier while the tombstone is there, and rule 5 drops it once a batch of its creator has seen the removal
     * (lines 601-603): that accounts for the creator's version-0 moves. A second node that made the same identifier has a
     * version-0 move of its own and nothing waits for it, so one decided afterwards is applied and the entity runs,
     * although the "Test Plan" (lines 1795-1799) says that with the tombstone no entity is run under the identifier.
     */
    @Test
    void anAcceptedLimitADuplicatesQueuedMoveDecidedAfterTheTombstoneIsDroppedIsRun() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.b().create(E, cell(2));
        world.a().cross(E, BUBBLE_C);
        world.b().cross(E, BUBBLE_C);
        world.b().tick();
        var queued = world.only(B);
        world.queued.add(queued);
        world.settle(world.b());
        world.c().remove(E);
        world.settle(world.b());
        assertTrue(world.a().maps.ownership().tombstones().isEmpty(), "dropped, and B's move is still queued");

        world.decide(queued);
        world.settle();
        assertEquals(C, owner(world.a(), E));
        assertEquals(B, world.a().maps.ownership().creator(E).orElseThrow());
        assertEquals(List.of(world.c()), world.runners(E));
        world.assertMapsEqual();
    }

    /** Decides the pending batch 0 of {@code node}'s new run and lets the node apply it. */
    private static void openTheNewRun(World world, TestNode node) {
        node.tick();
        var opening = world.log.pendingFrom(node.self).stream().filter(s -> s.batch.opens()).findFirst().orElseThrow();
        world.decide(opening);
        world.catchUp(node);
    }

    @Test
    void aRemovedEntityStaysRemovedWhenItsCreatorAppliedSeveralBlocksBetweenTwoTicks() {
        var world = World.open();
        // A restarts twice; the opening of the middle run stays queued in a committee member.
        world.a().crash();
        world.a().restart();
        world.catchUp(world.a());
        world.a().tick();
        var older = world.only(A);
        world.queued.add(older);
        world.a().crash();
        world.a().restart();
        world.settle();

        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        var move = world.log.pendingFrom(A).stream().filter(s -> s != older).findFirst().orElseThrow();
        world.decide(move);
        world.decide(older);
        world.catchUp(world.b());
        assertEquals(List.of(world.b()), world.runners(E));
        world.b().remove(E);
        decideNewBatch(world, world.b());
        world.catchUp(world.b());

        // A applies the move, the late opening and the removal before it ticks again.
        world.catchUp(world.a());
        world.settle();
        assertNull(owner(world.a(), E), "it came back");
        assertTrue(world.runners(E).isEmpty(), () -> "a removed entity is run by " + world.runners(E));
        world.assertMapsEqual();
    }

    @Test
    void aHeldMoveThatCannotBeProposedIsGivenUpAndTheEntityRunsAgain() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().create("idle", cell(1));
        world.a().tick();
        world.log.lose(world.only(A));
        world.closeRun(A);
        world.catchUp(world.a());
        assertStopped(world.a(), E, "idle");
        openTheNewRun(world, world.a());
        assertEquals(List.of(world.a()), world.runners("idle"));
        assertTrue(world.runners(E).isEmpty(), "its move is held until the node ticks");
        world.a().view.remove(B);
        assertNull(world.a().tick().newBatch());
        assertTrue(world.a().outbox.heldMoves().isEmpty());
        assertEquals(List.of(world.a()), world.runners(E));

        world.a().crossing.clear();
        world.a().view.add(B);
        assertNull(world.a().tick().newBatch(), "given up, not waiting");
        assertEquals(List.of(world.a()), world.runners(E));
    }

    /** Asked while the node ran the entity, and not yet passed to the decision rule when the closing block came. */
    @Test
    void aRemovalNotTakenUpWhenTheRunClosesIsRefusedAndAskedAgain() {
        var world = World.open();
        world.moveToB(E);
        world.closeRun(B);
        world.b().remove(E);
        world.catchUp(world.b());
        assertStopped(world.b(), E);
        openTheNewRun(world, world.b());
        assertEquals(1, world.b().refusals.mayNotRun());
        assertEquals(List.of(world.b()), world.runners(E), "refused, so B keeps it");
        assertNull(world.b().tick().newBatch());

        world.b().remove(E);
        assertEquals(List.of(new Removal(E, 1)), world.b().tick().newBatch().removals());
        world.settle();
        assertNull(owner(world.a(), E));
    }

    @Test
    void aRemovalAskedAfterTheClosingBlockAndBeforeTheFirstDecisionIsRefused() {
        var world = World.open();
        world.moveToB(E);
        world.closeRun(B);
        // The late opening has reached B, which has not decided since: it runs nothing from here on.
        world.catchUp(world.b());
        assertTrue(world.runners(E).isEmpty());
        world.b().remove(E);
        var decision = world.b().tick();
        assertEquals(1, decision.refusals().mayNotRun());
        assertTrue(decision.outbox().heldRemovals().isEmpty(),
                   () -> "held though nothing ran it: " + decision.outbox().heldRemovals());
        openTheNewRun(world, world.b());
        assertEquals(List.of(world.b()), world.runners(E));
        assertNull(world.b().tick().newBatch());
    }

    /** Taken up while the run was open and held at the batch limit: the closure does not turn it into a refusal. */
    @Test
    void aRemovalHeldAtTheLimitWhenTheRunClosesGoesIntoTheNewRun() {
        var world = World.open();
        world.moveToB("goes");
        world.b().maxUndecided = 1;
        world.b().create("x", cell(2));
        world.b().cross("x", BUBBLE_A);
        world.b().tick();
        var first = world.only(B);
        world.b().remove("goes");
        assertNull(world.b().tick().newBatch());
        assertEquals(List.of(new Removal("goes", 1)), world.b().outbox.heldRemovals());

        world.log.lose(first);
        world.closeRun(B);
        world.catchUp(world.b());
        openTheNewRun(world, world.b());
        var batch = world.b().tick().newBatch();
        assertEquals(world.b().outbox.run(), batch.id().run());
        assertEquals(List.of(new Removal("goes", 1)), batch.removals());
        world.settle();
        assertNull(owner(world.a(), "goes"));
        assertEquals(0, world.b().refusals.overtaken());
    }

    @Test
    void aRemovalCutForSizeWhenTheRunClosesGoesIntoTheNewRun() {
        var world = World.open();
        world.moveToB("r1");
        world.moveToB("r2");
        world.b().maxBatchBytes = 1;
        world.b().remove("r1");
        world.b().remove("r2");
        assertEquals(List.of(new Removal("r1", 1)), world.b().tick().newBatch().removals());
        assertEquals(List.of(new Removal("r2", 1)), world.b().outbox.heldRemovals());

        world.log.lose(world.only(B));
        world.closeRun(B);
        world.catchUp(world.b());
        openTheNewRun(world, world.b());
        var again = new ArrayList<Removal>();
        for (var batch = world.b().tick().newBatch(); batch != null; batch = world.b().tick().newBatch()) {
            assertEquals(world.b().outbox.run(), batch.id().run());
            again.addAll(batch.removals());
        }
        // The one that was held first, then the one of the dead batch.
        assertEquals(List.of(new Removal("r2", 1), new Removal("r1", 1)), again);
        world.settle();
        assertNull(owner(world.a(), "r1"));
        assertNull(owner(world.a(), "r2"));
        assertEquals(0, world.b().refusals.overtaken());
    }

    /** A removal the node took up while its run was open is not refused: its batch is dead, so it goes again. */
    @Test
    void aRemovalInAnUnappliedBatchWhenTheRunClosesIsProposedAgain() {
        var world = World.open();
        world.moveToB(E);
        world.b().remove(E);
        world.b().tick();
        world.log.lose(world.only(B));
        world.closeRun(B);
        world.catchUp(world.b());
        assertStopped(world.b(), E);
        openTheNewRun(world, world.b());
        assertTrue(world.runners(E).isEmpty(), "its removal still waits");
        assertEquals(List.of(new Removal(E, 1)), world.b().tick().newBatch().removals());
        assertEquals(0, world.b().refusals.mayNotRun());
        world.settle();
        assertNull(owner(world.a(), E));
    }

    @Test
    void aRemovalAskedOfAStoppedNodeIsRefused() {
        var world = World.open();
        world.moveToB(E);
        world.closeRun(B);
        world.catchUp(world.b());
        world.b().tick();
        world.b().remove(E);
        openTheNewRun(world, world.b());
        assertEquals(1, world.b().refusals.mayNotRun());
        assertEquals(List.of(world.b()), world.runners(E));
        assertNull(world.b().tick().newBatch());
        assertEquals(List.of(world.b()), world.runners(E));
    }

    @Test
    void whatAClosedRunHeldIsCutAtTheSizeLimitAndTheRestFollows() {
        var world = World.open();
        for (int i = 0; i < 6; i++) {
            world.a().create("e" + i, cell(1));
            world.a().cross("e" + i, BUBBLE_B);
        }
        world.a().tick();
        world.log.lose(world.only(A));
        world.closeRun(A);
        world.catchUp(world.a());
        openTheNewRun(world, world.a());
        world.a().crossing.clear();
        world.a().maxBatchBytes = 300;
        var proposed = new ArrayList<String>();
        int batches = 0;
        for (var batch = world.a().tick().newBatch(); batch != null; batch = world.a().tick().newBatch()) {
            batch.moves().forEach(m -> proposed.add(m.entityId()));
            batches++;
        }
        assertEquals(List.of("e0", "e1", "e2", "e3", "e4", "e5"), proposed.stream().sorted().toList());
        assertTrue(batches > 1, "cut into " + batches);
    }

    @Test
    void aHeldMoveIsNotProposedOnceTheEntityHasMovedOn() {
        for (boolean comesBack : new boolean[] { false, true }) {
            var world = World.open();
            world.c().create(E, cell(3));
            world.c().cross(E, BUBBLE_A);
            world.settle();
            world.a().cross(E, BUBBLE_B);
            world.a().tick();
            world.log.lose(world.only(A));
            world.closeRun(A);
            world.catchUp(world.c());
            // Somebody else moves the entity to C, and in one row back to A, before A has opened its new run.
            var run = world.c().maps.ownership().node(A).orElseThrow().run();
            var state = world.c().maps.ownership().owned(E).orElseThrow().state();
            appendMove(world, C, 101, new Move(E, 1, A, C, BUBBLE_C, state, SourceRun.of(run)));
            if (comesBack) {
                appendMove(world, P, 102, new Move(E, 2, C, A, BUBBLE_A, state, null));
            }
            world.catchUp(world.a());
            world.a().crossing.clear();
            openTheNewRun(world, world.a());
            var decision = world.a().tick();
            assertNull(decision.newBatch(), () -> "proposed again: " + decision.newBatch().moves());
            assertTrue(world.a().outbox.heldMoves().isEmpty());
            assertEquals(comesBack ? A : C, owner(world.a(), E));
        }
    }

    /** A batch of {@code node}'s current run, as the log would hold it, with one move. */
    private static void appendMove(World world, Digest node, long sequence, Move move) {
        world.catchUp(world.p());
        var run = world.p().maps.ownership().node(node).orElseThrow().run();
        world.log.append(OwnershipCodec.encode(new Batch(Batch.FORMAT, new BatchId(node, run, sequence), false,
                                                         List.of(), null, 0, List.of(move), List.of(), 0)));
    }

    @Test
    void aHeldMoveOfAnIdentifierTheNodeHasRejectedSinceIsGivenUp() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        world.log.lose(world.only(A));
        world.closeRun(A);
        // Meanwhile C makes the same identifier, moves it, and it is removed and forgotten. A sees none of it yet.
        world.c().create(E, cell(3));
        world.c().cross(E, BUBBLE_B);
        world.settle(world.a());
        world.b().remove(E);
        world.settle(world.a());
        assertTrue(world.b().maps.ownership().tombstones().isEmpty());

        world.catchUp(world.a());
        assertTrue(world.a().rejected.contains(E));
        openTheNewRun(world, world.a());
        var decision = world.a().tick();
        assertNull(decision.newBatch(), () -> "proposed again: " + decision.newBatch().moves());
        world.settle();
        assertNull(owner(world.a(), E));
        assertTrue(world.runners(E).isEmpty());
    }

    /** Appends a placement change, as a reassignment from {@code from} to {@code to} would, and lets everyone apply. */
    private static void place(World world, java.util.UUID bubble, Digest from, Digest to, long sequence) {
        world.catchUp(world.p());
        var maps = world.p().maps;
        var entry = maps.placement().get(bubble).orElseThrow();
        var change = new PlacementEntry.Change(from, SourceRun.of(maps.ownership().node(from).orElseThrow().run()));
        world.log.append(OwnershipCodec.encode(new Batch(
        Batch.FORMAT, new BatchId(P, maps.ownership().node(P).orElseThrow().run(), sequence), false,
        List.of(new PlacementEntry(bubble, entry.cell(), to, change)), null, 0, List.of(), List.of(), 0)));
        world.deliverAll();
        assertEquals(to, world.p().maps.placement().get(bubble).orElseThrow().node());
    }

    /** A moves E to B, B removes it, and {@code stuck} batches of A's stay undecided below all that follows. */
    private static List<ScriptedLog.Submission> aRemovalBehindStuckBatches(World world, int stuck) {
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.settle();
        for (int i = 0; i < stuck; i++) {
            world.a().create("stuck" + i, cell(1));
            world.a().cross("stuck" + i, BUBBLE_B);
            world.a().tick();
            world.queued.add(world.log.pendingFrom(A).getLast());
        }
        var held = world.log.pendingFrom(A);
        assertEquals(stuck, held.size());
        world.b().remove(E);
        decideNewBatch(world, world.b());
        world.deliverAll();
        return held;
    }

    /** RDR-025 lines 603-605 and 867-868: an empty batch only while none of the node's batches will release it. */
    @Test
    void oneEmptyBatchWaitsAboveAStuckOneHoweverManyTicksPass() {
        var world = World.open();
        var stuck = aRemovalBehindStuckBatches(world, 1).getFirst();
        int empties = 0;
        for (int round = 0; round < 500; round++) {
            var batch = world.a().tick().newBatch();
            if (batch != null) {
                empties++;
                assertTrue(batch.moves().isEmpty() && batch.removals().isEmpty());
                world.decide(world.log.pendingFrom(A).getLast());
                world.deliverAll();
            }
        }
        assertEquals(1, empties);
        assertEquals(1, world.a().maps.ownership().node(A).orElseThrow().above().size());
        assertTrue(world.a().maps.ownership().tombstone(E).isPresent());

        world.decide(stuck);
        world.settle();
        world.nodes.values().forEach(n -> assertTrue(n.maps.ownership().tombstone(E).isEmpty(), n + " kept it"));
    }

    @Test
    void theTombstoneIsReleasedWhenEveryBatchInTheGapIsSubmittedAgain() {
        var world = World.open();
        var stuck = aRemovalBehindStuckBatches(world, 2);
        decideNewBatch(world, world.a());
        world.deliverAll();
        assertNull(world.a().tick().newBatch());

        stuck.forEach(world.log::lose);
        world.queued.clear();
        var again = world.a().tick();
        assertNull(again.newBatch());
        assertEquals(stuck.stream().map(s -> s.batch.id()).toList(), again.submit().stream().map(Batch::id).toList());
        world.settle();
        world.nodes.values().forEach(n -> assertTrue(n.maps.ownership().tombstone(E).isEmpty(), n + " kept it"));
        assertTrue(world.a().outbox.undecided().isEmpty());
    }

    @Test
    void contentIsCarriedUnchangedByAMoveAndByASecondOne() {
        var world = World.open();
        var state = new EntityState(new Point3d(1, 1, 1), null, EntityType.PREY, 0.1f, 1L, null,
                                    EntityState.ContentKind.STRING, "cargo");
        world.a().create(E, cell(1), state);
        world.a().cross(E, BUBBLE_B);
        world.settle();
        assertEquals(state, world.b().store.get(E).state());
        world.b().cross(E, BUBBLE_C);
        world.settle();
        assertEquals(List.of(world.c()), world.runners(E));
        assertEquals(state, world.c().store.get(E).state());
        assertEquals(state, world.p().maps.ownership().owned(E).orElseThrow().state());
    }

    /**
     * Two operator commands that overlap (lost nodes still running, D10): B's bubbles go to C, C's own go to A. C walks
     * E, which the first brought it on B's bubble, into its own bubble before it hears of the second. The map names a
     * bubble of C's for E and C holds it in one placed on A, so C proposes a move to itself.
     */
    @Test
    void twoOverlappingReassignmentsThatSplitANodesBubblesLeaveNothingFrozen() {
        var world = twoCommands(true);
        assertEquals(C, world.p().maps.placement().get(BUBBLE_B).orElseThrow().node());
        assertEquals(A, world.p().maps.placement().get(BUBBLE_C).orElseThrow().node());
        assertEquals(C, owner(world.p(), E));
        assertEquals(List.of(world.c()), world.runners(E));
        assertEquals(cell(2), world.c().store.get(E).cell());
        assertNothingFrozen(world);
    }

    @Test
    void twoOverlappingReassignmentsDecidedInTheOtherOrderLeaveNothingFrozen() {
        var world = twoCommands(false);
        assertEquals(C, world.p().maps.placement().get(BUBBLE_B).orElseThrow().node());
        assertEquals(A, world.p().maps.placement().get(BUBBLE_C).orElseThrow().node());
        assertNothingFrozen(world);
    }

    private static World twoCommands(boolean bsBubblesFirst) {
        var world = World.open();
        // E and F changed nodes, to B and to C; G and H never moved and are on B and C.
        world.moveToB(E);
        world.a().create("f", cell(1));
        world.a().cross("f", BUBBLE_C);
        world.settle();
        world.b().create("g", cell(2));
        world.c().create("h", cell(3));
        // The lost nodes still run while their entities are taken: I1 allows that (D10).
        world.cutOff.add(B);
        world.cutOff.add(C);
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        world.a().reassignment = Reassignment.start(C, A, world.a().maps);
        world.c().tick();
        world.a().tick();
        var bsToC = world.only(C);
        var csToA = world.only(A);
        world.decide(bsBubblesFirst ? bsToC : csToA);
        world.decide(bsBubblesFirst ? csToA : bsToC);
        if (bsBubblesFirst) {
            world.deliver(world.c());
            world.c().hold(E, cell(3));
        }
        world.settle();
        assertNull(world.c().reassignment);
        assertNull(world.a().reassignment);
        world.cutOff.clear();
        world.check();
        return world;
    }

    /** I3: every batch is applied or belongs to a closed run, and no entity stays frozen; each is run once. */
    private static void assertNothingFrozen(World world) {
        assertTrue(world.log.pending().isEmpty(), () -> "pending " + world.log.pending());
        for (var node : world.nodes.values()) {
            assertTrue(node.outbox.undecided().isEmpty(), () -> node + " has " + node.outbox.undecided());
            for (var id : node.store.keySet()) {
                assertEquals(RunRule.Verdict.RUN, node.verdict(id), () -> id + " on " + node);
            }
        }
        for (var id : List.of(E, "f", "g", "h")) {
            assertEquals(1, world.runners(id).size(), () -> id + " runs on " + world.runners(id));
        }
    }

    /** The bubble the map names is the node's own; it holds the entity in one placed elsewhere (RDR lines 734-736). */
    @Test
    void anEntityHeldInABubblePlacedElsewhereIsProposedIntoTheBubbleTheMapNames() {
        var world = World.open();
        place(world, BUBBLE_C, C, B, 201);
        world.moveToB(E);
        world.b().hold(E, cell(3));
        place(world, BUBBLE_C, B, A, 202);
        assertEquals(RunRule.Verdict.PLACED_ELSEWHERE, world.b().verdict(E));

        var batch = world.b().tick().newBatch();
        assertNotNull(batch, "B proposes nothing");
        var move = batch.moves().getFirst();
        assertEquals(List.of(B, B, BUBBLE_B), List.of(move.source(), move.target(), move.targetBubble()));
        world.settle();
        assertEquals(List.of(world.b()), world.runners(E));
        assertEquals(cell(2), world.b().store.get(E).cell());
        assertEquals(2, world.b().maps.ownership().owned(E).orElseThrow().version());
    }

    /** A move to the node itself goes to no other node, so it is proposed with three members. */
    @Test
    void aMoveToItselfNeedsNoFourMembers() {
        var world = World.open();
        place(world, BUBBLE_C, C, B, 201);
        world.moveToB(E);
        world.b().hold(E, cell(3));
        place(world, BUBBLE_C, B, A, 202);
        world.b().view.remove(P);
        world.log.members(List.of(A, B, C));
        assertEquals(RunRule.Verdict.PLACED_ELSEWHERE, world.b().verdict(E));

        var batch = world.b().tick().newBatch();
        assertNotNull(batch, "B proposes nothing");
        assertEquals(B, batch.moves().getFirst().target());
        assertEquals(0, world.b().refusals.fewerThanFour());
        world.settle();
        assertEquals(List.of(world.b()), world.runners(E));
    }

    /** The harness: what a node does not run for a change of placement it has not caught up with is no violation. */
    @Test
    void theInvariantsAllowANodeThatHasNotSeenItsBubbleComeBack() {
        var world = World.open();
        world.c().create(E, cell(3));
        place(world, BUBBLE_C, C, B, 201);
        assertEquals(RunRule.Verdict.PLACED_ELSEWHERE, world.c().verdict(E));
        world.catchUp(world.p());
        var maps = world.p().maps;
        var back = new PlacementEntry(BUBBLE_C, cell(3), C,
                                      new PlacementEntry.Change(B, SourceRun.of(maps.ownership()
                                                                                    .node(B)
                                                                                    .orElseThrow()
                                                                                    .run())));
        world.log.append(OwnershipCodec.encode(new Batch(
        Batch.FORMAT, new BatchId(P, maps.ownership().node(P).orElseThrow().run(), 202), false, List.of(back), null, 0,
        List.of(), List.of(), 0)));
        world.deliver(world.p());
        assertTrue(world.c().log.behind());
        world.check();
    }

    /** The harness: after the tombstone is dropped, the log shows nothing of an entity made under the identifier again. */
    @Test
    void theInvariantsForgetAnIdentifierWhoseTombstoneIsDropped() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_C);
        world.settle();
        world.c().remove(E);
        world.settle();
        assertTrue(world.a().maps.ownership().tombstones().isEmpty());
        world.a().create(E, cell(1));
        world.b().create(E, cell(2));
        world.check();
        assertEquals(List.of(world.a(), world.b()), world.runners(E));
    }

    /** CHOAM numbers every block: a new world's genesis and first checkpoint hold no batch. */
    @Test
    void theFirstBatchOfANewWorldFollowsBlocksThatHoldNone() {
        var world = World.unopened(1);
        world.a().tick();
        world.log.appendEmpty();
        world.log.appendEmpty();
        world.settle();
        for (var node : world.nodes.values()) {
            assertNull(node.failure, () -> node + " failed: " + node.failure);
            assertTrue(node.outbox.isOpen(node.self, node.maps), () -> node + " is not open");
        }
    }

    @Test
    void aBlockWithTwoBatchesOfWhichOneIsNotReportedIsCaughtAtTheNextDecision() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        world.b().create("f", cell(2));
        world.b().cross("f", BUBBLE_A);
        world.b().tick();
        var mine = world.only(A);
        var theirs = world.only(B);
        world.a().unreported.add(theirs.batch.id());
        world.log.decideTogether(List.of(mine, theirs));
        world.deliver(world.a());
        assertNull(world.a().failure);
        assertThrows(IllegalStateException.class, () -> world.a().tick());
    }

    @Test
    void aNodeThatRestoresACheckpointGoesOnThroughTheCheckpointsOwnBlock() {
        var world = World.open();
        world.moveToB(E);
        var checkpoint = world.a().maps.checkpoint();
        var height = world.a().log.height();
        world.b().crash();
        world.b().restart();
        world.b().restartFrom(checkpoint, height);
        // The block that names the checkpoint follows the last one it covers, and holds no batch.
        world.log.appendEmpty();
        world.b().tick();
        world.settle();
        assertNull(world.b().failure);
        assertEquals(List.of(world.b()), world.runners(E));
        world.assertMapsEqual();
    }

    /** A node that runs nothing: its run is not open. */
    private static void assertStopped(TestNode node, String... entities) {
        for (var id : entities) {
            assertEquals(RunRule.Verdict.NOT_OPENED, node.verdict(id), () -> id + " on " + node);
        }
        assertEquals(java.util.Set.of(), node.running(), node::toString);
    }

    /** A checkpoint does not say which batches were applied: the creator has only its own store to go by. */
    @Test
    void aRemovedEntityStaysRemovedWhenItsCreatorLearnsOfTheBlocksFromACheckpoint() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        world.decide(world.only(A));
        world.closeRun(A);
        world.catchUp(world.b());
        world.b().remove(E);
        decideNewBatch(world, world.b());
        world.catchUp(world.b());

        // A takes B's maps in place of the three blocks, and drops from its store what they took away.
        world.a().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        world.settle();
        assertNull(owner(world.a(), E), "it came back");
        assertTrue(world.runners(E).isEmpty());
    }

    /**
     * Once a removed entity is forgotten the maps do not tell it from one of its creator's that never moved. A creator
     * that takes a checkpoint in place of the removal still finds the tombstone there, whatever it has put into the log
     * meanwhile: rule 5 waits for a batch it filled after applying the removal.
     */
    @Test
    void aLaggingCreatorStillFindsTheTombstoneInACheckpointHoweverManyBatchesItHasSent() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        world.decide(world.only(A));
        world.catchUp(world.b());
        world.b().remove(E);
        decideNewBatch(world, world.b());
        world.catchUp(world.b());
        for (var other : List.of("f", "g", "h")) {
            world.a().create(other, cell(3));
            world.a().cross(other, BUBBLE_B);
            decideNewBatch(world, world.a());
            world.catchUp(world.b());
            assertTrue(world.b().maps.ownership().tombstone(E).isPresent(), () -> "forgotten after " + other);
        }

        world.a().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        assertTrue(world.a().maps.ownership().tombstone(E).isPresent());
        world.settle();
        // The batch that releases it is one filled after the checkpoint, when A holds the entity no more.
        assertTrue(world.a().maps.ownership().creator(E).isEmpty(), "the tombstone is still there");
        assertFalse(world.a().store.containsKey(E));
        for (int i = 0; i < 3; i++) {
            world.settle();
            assertTrue(world.runners(E).isEmpty(), "it came back");
        }
    }

    @Test
    void anEntityThatLeftAndCameBackUnderACheckpointIsBuiltFromTheMapsSnapshot() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        world.decide(world.only(A));
        world.catchUp(world.b());
        // B runs it on and sends it back. A, which has applied neither move, still holds it as it left.
        world.b().store.put(E, new TestNode.Resident(cell(2), TestNode.state(99)));
        world.b().cross(E, BUBBLE_A);
        decideNewBatch(world, world.b());
        world.catchUp(world.b());

        world.a().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        assertEquals(TestNode.state(99), world.a().store.get(E).state());
        world.settle();
        assertEquals(List.of(world.a()), world.runners(E));
    }

    /**
     * Once a tombstone is dropped the identifier may be made again, and its version starts over: a store that went by
     * the version would keep the first life's state.
     */
    @Test
    void anIdentifierMadeAgainUnderACheckpointIsBuiltFromTheMapsSnapshot() {
        var world = World.open();
        world.c().create(E, cell(3));
        world.c().cross(E, BUBBLE_A);
        world.settle();
        assertEquals(List.of(world.a()), world.runners(E));
        // A removes it, and applies nothing more.
        world.a().remove(E);
        decideNewBatch(world, world.a());
        world.catchUp(world.b());
        world.catchUp(world.c());
        // C, which made it, sends the batch that releases the tombstone, and makes the identifier again.
        decideNewBatch(world, world.c());
        world.catchUp(world.b());
        world.catchUp(world.c());
        assertTrue(world.c().maps.ownership().creator(E).isEmpty(), "the tombstone is still there");
        world.c().create(E, cell(3), TestNode.state(99));
        world.c().cross(E, BUBBLE_A);
        decideNewBatch(world, world.c());
        world.catchUp(world.b());
        assertEquals(world.a().maps.ownership().version(E), world.b().maps.ownership().version(E));

        world.a().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        assertEquals(TestNode.state(99), world.a().store.get(E).state());
        world.settle();
        assertEquals(List.of(world.a()), world.runners(E));
    }

    /*
     * An identifier made again (Luciferase-ut59r). C makes E and it moves to A: the first life. A takes up a removal or
     * a move of it, which never counts for A or counts unseen, and before A uses it again the first life ends, its
     * tombstone is dropped, and C makes E again and moves it to A. The second life has the version, the owner, the
     * bubble and the creator of the first.
     */

    private static World cMadeItAndARunsIt() {
        var world = World.open();
        world.c().create(E, cell(3));
        world.c().cross(E, BUBBLE_A);
        world.settle();
        assertEquals(List.of(world.a()), world.runners(E));
        return world;
    }

    /** The log applies the batch A submits this tick and then closes A's run; A sees neither. */
    private static void decideThenClose(World world) {
        world.a().tick();
        world.decide(world.only(A));
        world.closeRun(A);
        world.catchUp(world.b());
        world.catchUp(world.c());
    }

    /** C releases the tombstone, makes E again with {@code state} and moves it to A, which applies none of it. */
    private static void makeAgainAndMoveToA(World world, EntityState state) {
        decideNewBatch(world, world.c());
        world.catchUp(world.b());
        world.catchUp(world.c());
        assertTrue(world.c().maps.ownership().creator(E).isEmpty(), "the tombstone is still there");
        world.c().create(E, cell(3), state);
        world.c().cross(E, BUBBLE_A);
        decideNewBatch(world, world.c());
        world.catchUp(world.b());
        assertEquals(A, owner(world.b(), E));
        assertEquals(1, world.b().maps.ownership().version(E));
    }

    private static void assertTheNextLifeStandsOnA(World world, EntityState state) {
        assertEquals(A, owner(world.a(), E), "the first life's item acted on the second");
        assertEquals(List.of(world.a()), world.runners(E));
        assertEquals(state, world.a().store.get(E).state());
        assertEquals(1, world.a().refusals.overtaken(), "the first life's item is given up and counted, once");
        world.assertMapsEqual();
    }

    @Test
    void aRemovalOfAClosedRunDoesNotRemoveTheIdentifiersNextLifeAfterARestore() {
        var world = cMadeItAndARunsIt();
        world.a().remove(E);
        decideThenClose(world);
        makeAgainAndMoveToA(world, TestNode.state(99));

        world.a().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        world.settle();
        assertTheNextLifeStandsOnA(world, TestNode.state(99));
    }

    @Test
    void aMoveOfAClosedRunDoesNotMoveTheIdentifiersNextLifeAfterARestore() {
        var world = cMadeItAndARunsIt();
        world.a().cross(E, BUBBLE_B);
        decideThenClose(world);
        world.b().tick();
        world.b().remove(E);
        decideNewBatch(world, world.b());
        world.catchUp(world.b());
        world.catchUp(world.c());
        makeAgainAndMoveToA(world, TestNode.state(99));

        world.a().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        world.settle();
        assertTheNextLifeStandsOnA(world, TestNode.state(99));
    }

    /** {@code submitter} reassigns {@code lost}'s bubbles and entities to {@code receiver}; A applies nothing. */
    private static void reassignWithoutA(World world, TestNode submitter, Digest lost, Digest receiver) {
        submitter.reassignment = Reassignment.start(lost, receiver, submitter.maps);
        world.settle(world.a());
    }

    /**
     * Without a restore: A applies every block, but none between the ones that end the first life and the one that
     * brings the second. An operator gives A's bubbles and entities to B, B removes E, C releases the tombstone, B's
     * bubbles go to A, and C makes E again, with the same state, and moves it to A: the two lives leave the same entry.
     */
    private static void endTheLifeAndBringTheNextBack(World world) {
        endTheLifeAndBringTheNextBack(world, TestNode.state(E.hashCode() & 0xff));
    }

    /** The same, with the second life made with {@code state}. */
    private static void endTheLifeAndBringTheNextBack(World world, EntityState state) {
        world.settle(world.a());
        reassignWithoutA(world, world.b(), A, B);
        assertEquals(B, owner(world.b(), E));
        world.b().remove(E);
        world.settle(world.a());
        assertTrue(world.b().maps.ownership().creator(E).isEmpty(), "the tombstone is still there");
        reassignWithoutA(world, world.c(), B, A);
        world.c().create(E, cell(3), state);
        world.c().cross(E, BUBBLE_A);
        world.settle(world.a());
        assertEquals(A, owner(world.b(), E));
        assertEquals(1, world.b().maps.ownership().version(E));
    }

    @Test
    void aRemovalOfAClosedRunDoesNotRemoveALaterLifeThatComesBackToTheNode() {
        var world = cMadeItAndARunsIt();
        var first = world.a().maps.ownership().owned(E).orElseThrow();
        world.a().remove(E);
        world.a().tick();
        world.log.lose(world.only(A));
        world.closeRun(A);
        endTheLifeAndBringTheNextBack(world);
        assertEquals(first, world.b().maps.ownership().owned(E).orElseThrow(), "the entry does not tell the lives");

        world.catchUp(world.a());
        world.settle();
        assertTheNextLifeStandsOnA(world, first.state());
    }

    @Test
    void aMoveOfAClosedRunDoesNotMoveALaterLifeThatComesBackToTheNode() {
        var world = cMadeItAndARunsIt();
        var first = world.a().maps.ownership().owned(E).orElseThrow();
        world.a().cross(E, BUBBLE_C);
        world.a().tick();
        world.log.lose(world.only(A));
        world.closeRun(A);
        endTheLifeAndBringTheNextBack(world);

        world.catchUp(world.a());
        world.settle();
        assertTheNextLifeStandsOnA(world, first.state());
    }

    /** The run stays open: the removal is held at the batch limit, not taken out of a closed run. */
    @Test
    void aRemovalHeldAtTheLimitDoesNotRemoveALaterLifeThatComesBackToTheNode() {
        var world = cMadeItAndARunsIt();
        var first = world.a().maps.ownership().owned(E).orElseThrow();
        world.a().maxUndecided = 1;
        world.a().create("x", cell(1));
        world.a().cross("x", BUBBLE_B);
        world.a().tick();
        var filler = world.only(A);
        world.queued.add(filler);
        world.a().remove(E);
        assertNull(world.a().tick().newBatch());
        assertEquals(List.of(new Removal(E, 1)), world.a().outbox.heldRemovals());
        endTheLifeAndBringTheNextBack(world);

        world.catchUp(world.a());
        world.queued.remove(filler);
        world.settle();
        assertTheNextLifeStandsOnA(world, first.state());
    }

    /** The move is taken out of a closed run's batch and held at the limit of the new run. */
    @Test
    void aMoveHeldAtTheLimitDoesNotMoveALaterLifeThatComesBackToTheNode() {
        var world = cMadeItAndARunsIt();
        var first = world.a().maps.ownership().owned(E).orElseThrow();
        world.a().maxUndecided = 1;
        world.a().cross(E, BUBBLE_C);
        world.a().tick();
        world.log.lose(world.only(A));
        world.closeRun(A);
        world.catchUp(world.a());
        world.catchUp(world.b());
        world.catchUp(world.c());
        world.a().crossing.clear();
        world.a().tick();                                   // opens the new run; its batch 0 is undecided
        var opening = world.only(A);
        world.queued.add(opening);
        world.decide(opening);
        world.queued.remove(opening);
        world.catchUp(world.a());
        world.a().create("x", cell(1));
        world.a().cross("x", BUBBLE_B);
        world.a().maxUndecided = 0;                         // at the limit: the move is taken out and held
        assertNull(world.a().tick().newBatch());
        assertEquals(List.of(E), world.a().outbox.heldMoves().stream().map(Move::entityId).toList());
        world.a().crossing.clear();
        endTheLifeAndBringTheNextBack(world);
        assertEquals(first, world.b().maps.ownership().owned(E).orElseThrow(), "the entry does not tell the lives");

        world.a().maxUndecided = 16;
        world.catchUp(world.a());
        world.settle();
        assertTheNextLifeStandsOnA(world, first.state());
    }

    /**
     * A stated limit, not wanted behaviour (RDR-025 does not cover it; {@link SubmitRule}). The batch with A's move is
     * still in flight when the identifier's next entity reaches A at the version it names, and the move's target has
     * left A's view. A makes no withdrawal for the later entity, so the batch, once decided, takes that entity to the
     * departed node with the earlier one's snapshot.
     */
    @Test
    void limitAnEarlierLifesMoveInFlightTakesTheNextLifeToItsDepartedTargetUnwithdrawn() {
        var world = cMadeItAndARunsIt();
        var first = world.a().maps.ownership().owned(E).orElseThrow();
        world.a().cross(E, BUBBLE_C);
        world.a().tick();
        var move = world.only(A);
        world.queued.add(move);
        endTheLifeAndBringTheNextBack(world, TestNode.state(99));

        world.catchUp(world.a());
        world.a().view.remove(C);
        world.a().view.add(World.digest("fifth"));
        var decision = world.a().tick();
        assertEquals(List.of(), decision.submit(), "a withdrawal of the first life's move");
        assertEquals(0, decision.refusals().overtaken(), "its batch is still in flight: nothing is given up yet");

        world.queued.remove(move);
        world.decide(move);
        world.settle();
        var later = world.b().maps.ownership().owned(E).orElseThrow();
        assertEquals(C, later.owner(), "the limit: the later entity goes to the departed target");
        assertEquals(first.state(), later.state(), "the limit: with the earlier entity's snapshot, not its own");
        assertEquals(List.of(world.c()), world.runners(E));
        assertEquals(0, world.a().refusals.overtaken(), "a batch that is decided is not counted");
        world.assertMapsEqual();
    }

    /**
     * The same limit with no operator. A's move to B is still in a committee member's queue when B leaves A's view, and
     * A's withdrawal is decided first. A removes the entity, C releases the tombstone, makes the identifier again and
     * moves it to A, and the queued batch is decided: the later entity goes to B with the earlier one's snapshot, and no
     * refusal is counted.
     */
    @Test
    void limitAMoveOutlivedByItsWithdrawalTakesTheNextLifeToTheDepartedTarget() {
        var world = cMadeItAndARunsIt();
        var first = world.a().maps.ownership().owned(E).orElseThrow();
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        var move = world.only(A);
        world.queued.add(move);
        world.a().view.remove(B);
        world.a().view.add(World.digest("fifth"));
        world.settle();
        assertEquals(2, world.a().maps.ownership().version(E), "the withdrawal was not decided first");
        assertEquals(List.of(world.a()), world.runners(E));
        world.a().remove(E);
        world.settle();
        assertTrue(world.c().maps.ownership().creator(E).isEmpty(), "the tombstone is still there");
        world.c().create(E, cell(3), TestNode.state(99));
        world.c().cross(E, BUBBLE_A);
        world.settle();
        assertEquals(A, owner(world.a(), E));
        assertEquals(1, world.a().maps.ownership().version(E));
        assertEquals(List.of(), world.a().tick().submit(), "a withdrawal for the later entity");

        world.queued.remove(move);
        world.decide(move);
        world.settle();
        var later = world.b().maps.ownership().owned(E).orElseThrow();
        assertEquals(B, later.owner(), "the limit: the later entity goes to the departed target");
        assertEquals(first.state(), later.state(), "the limit: with the earlier entity's snapshot, not its own");
        assertEquals(List.of(world.b()), world.runners(E));
        assertEquals(SubmitRule.Refusals.NONE, world.a().refusals);
        world.assertMapsEqual();
    }

    /**
     * A first move names version 0, which every identifier that no map holds has. A's move of the entity it made is
     * applied unseen, B removes the entity, and A takes a checkpoint, releases the tombstone with the batch that opens
     * its new run and makes the identifier again before it decides.
     */
    @Test
    void aFirstMoveOfAClosedRunIsNotProposedForAnEntityItsCreatorMadeAgain() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        decideThenClose(world);
        world.b().tick();
        world.b().remove(E);
        decideNewBatch(world, world.b());
        world.catchUp(world.b());
        world.catchUp(world.c());

        world.a().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        assertFalse(world.a().store.containsKey(E));
        world.a().tick();
        world.decide(world.only(A));
        world.catchUp(world.a());
        world.catchUp(world.b());
        assertTrue(world.a().maps.ownership().creator(E).isEmpty(), "the tombstone is still there");
        world.a().create(E, cell(1), TestNode.state(99));
        world.settle();
        assertNull(owner(world.a(), E), "the first life's move took the second to B");
        assertEquals(List.of(world.a()), world.runners(E));
        assertEquals(TestNode.state(99), world.a().store.get(E).state());
        assertEquals(1, world.a().refusals.overtaken());
    }

    /** The same checkpoint restore, with entries that it does not change: what was taken up goes into the new run. */
    @Test
    void whatAClosedRunHeldGoesIntoTheNewRunAfterARestoreThatLeavesItsEntriesAsTheyWere() {
        var world = World.open();
        world.moveToB("goes");
        world.moveToB("moves");
        world.b().remove("goes");
        world.b().cross("moves", BUBBLE_C);
        world.b().tick();
        world.log.lose(world.only(B));
        world.closeRun(B);
        world.catchUp(world.a());

        world.b().restartFrom(world.a().maps.checkpoint(), world.a().log.height());
        world.b().cross("moves", BUBBLE_C);
        openTheNewRun(world, world.b());
        world.b().crossing.clear();
        var batch = world.b().tick().newBatch();
        assertEquals(List.of(new Removal("goes", 1)), batch.removals());
        assertEquals(List.of("moves"), batch.moves().stream().map(Move::entityId).toList());
        world.settle();
        assertNull(owner(world.a(), "goes"));
        assertEquals(C, owner(world.a(), "moves"));
        assertEquals(0, world.b().refusals.overtaken());
    }

    @Test
    void anEntityStillHeldAtTheSameVersionKeepsItsStateThroughARestore() {
        var world = World.open();
        world.moveToB(E);
        // B has run it on since it arrived: its store is newer than the map's snapshot.
        world.b().store.put(E, new TestNode.Resident(cell(2), TestNode.state(7)));
        world.b().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        assertEquals(TestNode.state(7), world.b().store.get(E).state());
        assertEquals(List.of(world.b()), world.runners(E));
    }

    @Test
    void aMoveThatABlockSkippedIsNotProposedAgainWhenTheRunClosesBeforeTheNextTick() {
        var world = World.open();
        world.a().create(E, cell(1));
        world.a().cross(E, BUBBLE_B);
        world.a().tick();
        var move = world.only(A);
        // B's bubble goes to C before the move is decided, so the block records the batch and skips the move.
        place(world, BUBBLE_B, B, C, 203);
        world.decide(move);
        world.closeRun(A);
        world.catchUp(world.a());
        world.a().crossing.clear();
        openTheNewRun(world, world.a());
        var decision = world.a().tick();
        assertNull(decision.newBatch(), () -> "proposed again: " + decision.newBatch().moves());
        assertEquals(List.of(world.a()), world.runners(E));
    }
}
