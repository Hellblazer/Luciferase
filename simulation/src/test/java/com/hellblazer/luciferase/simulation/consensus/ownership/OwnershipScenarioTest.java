/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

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
        world.a().create("x", cell(1));
        world.a().cross("x", BUBBLE_B);
        world.settle(world.c());
        world.b().remove("x");
        decideNewBatch(world, world.b());
        world.catchUp(world.a());
        world.catchUp(world.b());
        var before = world.log.pendingFrom(A).size();
        for (int tick = 0; tick < 20; tick++) {
            world.a().tick();
        }
        assertEquals(before + 1, world.log.pendingFrom(A).size(), () -> world.log.pendingFrom(A).toString());
        world.b().create("y", cell(2));
        world.b().cross("y", BUBBLE_A);
        world.settle(world.a(), world.c());
        world.b().remove("x");
        assertEquals(before + 1, world.log.pendingFrom(A).size());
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

        world.b().cross("moves", BUBBLE_C);
        world.b().remove("goes");
        world.b().tick();
        var undecided = world.log.pendingFrom(B).stream().filter(s -> s != older).findFirst().orElseThrow();
        var oldRun = world.b().outbox.run();
        world.decide(older);
        world.deliverAll();
        assertTrue(world.a().maps.ownership().isClosed(B, oldRun));
        assertEquals(RunRule.Verdict.UNDECIDED, world.b().verdict("moves"), "frozen until the new run opens");

        world.b().tick();
        var opening = world.log.pendingFrom(B).getLast();
        assertNotEquals(oldRun, opening.batch.id().run());
        assertTrue(opening.batch.opens());
        world.log.cancel(undecided);
        world.b().tick();
        assertEquals(2, world.log.pendingFrom(B).size(), "a closed run's batch is not submitted again");
        world.log.lose(undecided);
        assertEquals(RunRule.Verdict.UNDECIDED, world.b().verdict("moves"));
        assertEquals(RunRule.Verdict.UNDECIDED, world.b().verdict("goes"));

        world.decide(opening);
        world.deliverAll();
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
            world.repeatedIds.add(E);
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
        world.repeatedIds.add(E);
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
}
