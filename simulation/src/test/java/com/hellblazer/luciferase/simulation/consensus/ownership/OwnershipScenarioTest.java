/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3d;
import java.nio.charset.StandardCharsets;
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

    /** The identifier a test is mostly about, as the node that made it first minted it. */
    private String entity;
    /** The three that {@link #twoCommands} makes beside it. */
    private String f;
    private String g;
    private String h;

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

    /**
     * A is cut off, and still runs what the log has moved away from it. An operator names it as lost: C gets its bubbles
     * and entities and releases what it owes, so that the others go on without A's state. Then they give the bubbles
     * back.
     */
    private static void goOnWithoutTheStateThatAOwes(World world) {
        world.cutOff.add(A);
        world.settle(world.a());
        reassignWithoutA(world, world.c(), A, C);
        assertTrue(world.c().maps.ownership().waiting().isEmpty(), "released");
        reassignWithoutA(world, world.b(), C, A);
    }

    @Test
    void aMoveThatComesOutOfTheLogAgainAfterTheEntityWasRemovedDoesNotBringItBack() {
        var world = World.open();
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        var move = decideNewBatch(world, world.a());
        world.deliverAll();
        world.b().remove(entity);
        decideNewBatch(world, world.b());
        world.deliverAll();
        assertTrue(world.c().maps.ownership().tombstone(entity).isPresent());

        world.log.repeat(move);
        world.deliverAll();
        assertNull(owner(world.c(), entity), "before the tombstone is dropped");
        assertTrue(world.runners(entity).isEmpty());

        world.settle();
        world.nodes.values()
                   .forEach(n -> assertTrue(n.maps.ownership().tombstone(entity).isEmpty(), n + " kept the tombstone"));
        world.log.repeat(move);
        world.deliverAll();
        world.settle();
        assertNull(owner(world.c(), entity), "after the tombstone is dropped");
        assertTrue(world.runners(entity).isEmpty());
        world.assertMapsEqual();
    }

    @Test
    void aRemovalDecidedWhileABatchOfTheCreatorIsUndecidedKeepsItsTombstone() {
        var world = World.open();
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        var first = world.only(A);
        world.a().view.remove(B);
        world.a().tick();
        var withdrawal = world.log.pendingFrom(A).get(1);
        world.decide(withdrawal);
        world.deliverAll();
        assertEquals(List.of(world.a()), world.runners(entity));
        world.a().crossing.clear();

        world.a().remove(entity);
        var removal = decideNewBatch(world, world.a());
        world.deliverAll();
        // A now sends a batch whose seen is at or above the removal; it is decided before the first one.
        var empty = world.a().tick().newBatch();
        assertTrue(empty.moves().isEmpty() && empty.removals().isEmpty() && empty.seen() >= removal);
        world.decide(world.log.pendingFrom(A).getLast());
        world.deliverAll();
        assertTrue(world.c().maps.ownership().tombstone(entity).isPresent(), "an earlier batch of A is still undecided");

        world.decide(first);
        world.settle();
        assertNull(owner(world.c(), entity));
        assertTrue(world.runners(entity).isEmpty());
        assertTrue(world.c().maps.ownership().tombstone(entity).isEmpty(), "every batch up to the empty ones is applied");
        world.assertMapsEqual();
    }

    @Test
    void anEntityItsNewOwnerRemovedDoesNotReturnWithTheLostNodesBatch() {
        for (boolean lostNodeCreated : new boolean[] { false, true }) {
            for (boolean lostBatchRemoves : new boolean[] { false, true }) {
                var world = World.open();
                if (lostNodeCreated) {
                    entity = world.b().create(cell(2));
                    world.b().cross(entity, BUBBLE_A);
                    world.settle();
                    world.a().cross(entity, BUBBLE_B);
                    world.settle();
                } else {
                    entity = world.moveToB();
                }
                assertEquals(List.of(world.b()), world.runners(entity));
                if (lostBatchRemoves) {
                    world.b().remove(entity);
                } else {
                    world.b().cross(entity, BUBBLE_A);
                    world.cutOff.add(B);        // it goes on running the entity: its move is undecided
                }
                world.b().tick();
                var stale = world.only(B);

                world.c().reassignment = Reassignment.start(B, C, world.c().maps);
                world.settle(world.b());
                assertEquals(C, owner(world.c(), entity));
                assertEquals(List.of(world.c()), world.runners(entity).stream().filter(n -> n != world.b()).toList());
                world.c().remove(entity);
                world.settle(world.b());
                assertNull(owner(world.c(), entity));

                world.decide(stale);
                world.settle();
                for (var node : world.nodes.values()) {
                    assertNull(owner(node, entity), () -> node + " has it back");
                }
                assertTrue(world.runners(entity).isEmpty());
                world.assertMapsEqual();
            }
        }
    }

    @Test
    void aRemovalAndAReassignmentUndecidedTogetherDecideInLogOrder() {
        for (boolean removalFirst : new boolean[] { true, false }) {
            var world = World.open();
            entity = world.moveToB();
            world.b().remove(entity);
            world.b().tick();
            var removal = world.only(B);
            world.c().reassignment = Reassignment.start(B, C, world.c().maps);
            world.c().tick();
            var reassignment = world.only(C);
            assertTrue(world.runners(entity).isEmpty(), "nobody runs it while both are undecided");

            world.decide(removalFirst ? removal : reassignment);
            world.deliverAll();
            world.decide(removalFirst ? reassignment : removal);
            world.deliverAll();
            world.settle();
            if (removalFirst) {
                assertNull(owner(world.a(), entity));
                assertTrue(world.runners(entity).isEmpty());
            } else {
                assertEquals(C, owner(world.a(), entity));
                assertEquals(List.of(world.c()), world.runners(entity));
            }
            world.assertMapsEqual();
        }
    }

    /** Any host can bring back what it had, so its regions have to be safe first; who made the entity does not matter. */
    @Test
    void tombstonesWaitForAStoppedHostUntilItsRegionsAreTakenOver() {
        var world = World.open();
        var hosts = List.of(world.a(), world.b(), world.c());
        for (int round = 0; round < 30; round++) {
            if (round == 10) {
                assertTrue(world.a().maps.ownership().tombstones().isEmpty());
                world.c().crash();
            }
            int running = round < 10 ? 3 : 2;
            var target = (round + 1) % running;
            var id = hosts.get(round % running).create(cell(round % running + 1));
            hosts.get(round % running).cross(id, List.of(BUBBLE_A, BUBBLE_B, BUBBLE_C).get(target));
            world.settle();
            hosts.get(target).remove(id);
            world.settle();
        }
        assertEquals(20, world.a().maps.ownership().tombstones().size());

        world.a().reassignment = Reassignment.start(C, B, world.a().maps);
        world.settle();
        assertEquals(java.util.Map.of(), world.a().maps.ownership().tombstones());
        world.assertMapsEqual();
    }

    /** With nothing to send and no decision: one empty batch per block with a removal, not one per tick. */
    @Test
    void aHostMakesOneEmptyBatchForEachBlockWithARemoval() {
        var world = World.open();
        var xs = new ArrayList<String>();
        for (int i = 0; i < 3; i++) {
            xs.add(world.a().create(cell(1)));
            world.a().cross(xs.get(i), BUBBLE_B);
        }
        world.settle();
        assertTrue(world.log.pendingFrom(A).isEmpty());
        for (int i = 0; i < 3; i++) {
            world.b().remove(xs.get(i));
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
        var y = world.b().create(cell(2));
        world.b().cross(y, BUBBLE_A);
        world.b().tick();
        world.decide(world.log.pendingFrom(B).getLast());
        world.catchUp(world.a());
        for (int tick = 0; tick < 20; tick++) {
            world.a().tick();
        }
        assertEquals(3, world.log.pendingFrom(A).size());
    }

    @Test
    void aCancelledSubmissionLeavesTheEntityWithItsSourceUntilTheBatchIsDecided() {
        var world = World.open();
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        var first = world.only(A);
        world.log.cancel(first);
        for (int tick = 0; tick < 5; tick++) {
            world.tickAll();
            assertEquals(List.of(world.a()), world.runners(entity), "undecided: it stays with its source");
        }
        var again = world.log.pendingFrom(A);
        assertEquals(2, again.size(), "the same batch is submitted again once");
        assertEquals(first.batch, again.get(1).batch);
        world.log.lose(again.get(1));
        world.a().tick();
        world.decide(first);
        world.deliverAll();
        assertEquals(List.of(world.b()), world.runners(entity));
        world.settle();
        assertEquals(List.of(world.b()), world.runners(entity));
        world.assertMapsEqual();
    }

    @Test
    void aTargetThatLeavesWhileTheBatchIsUndecidedLeavesOneOwner() {
        for (boolean moveFirst : new boolean[] { true, false }) {
            var world = World.open();
            entity = world.a().create(cell(1));
            world.a().cross(entity, BUBBLE_B);
            world.a().tick();
            var move = world.only(A);
            world.a().view.remove(B);
            world.a().tick();
            var withdrawal = world.log.pendingFrom(A).get(1);
            assertEquals(BUBBLE_A, withdrawal.batch.moves().getFirst().targetBubble());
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
                assertEquals(expected, owner(node, entity), () -> node.toString());
            }
            assertEquals(List.of(world.node(expected)), world.runners(entity));
            world.assertMapsEqual();
        }
    }

    @Test
    void theTargetMayApplyTheBlockLongBeforeTheSourceAndTheReverse() {
        for (boolean targetFirst : new boolean[] { true, false }) {
            var world = World.open();
            entity = world.a().create(cell(1));
            world.a().cross(entity, BUBBLE_B);
            decideNewBatch(world, world.a());
            var early = targetFirst ? world.b() : world.a();
            var late = targetFirst ? world.a() : world.b();
            world.deliver(early);
            for (int tick = 0; tick < 20; tick++) {
                world.tickAll();
                assertEquals(targetFirst ? List.of(world.a()) : List.of(), world.runners(entity), "tick " + tick);
            }
            world.deliver(late);
            assertEquals(List.of(world.b()), world.runners(entity));
        }
    }

    @Test
    void aNodeThatRestartsInTheMiddleOfALongLogDoesNotRunWhatALaterBlockGivesAway() {
        var world = World.open();
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.settle();
        for (int i = 0; i < 5; i++) {
            var filler = world.a().create(cell(1));
            world.a().cross(filler, BUBBLE_C);
            world.settle();
        }
        world.b().cross(entity, BUBBLE_C);
        decideNewBatch(world, world.b());
        world.catchUp(world.c());
        assertEquals(List.of(world.b()), world.runners(entity), "B has not applied the move, and C waits for its state");

        world.b().crash();
        world.b().restart();
        world.b().tick();
        var opening = world.only(B);
        world.decide(opening);
        while (world.b().log.behind()) {
            world.deliver(world.b());
            world.b().tick();
            world.check();
            assertFalse(world.b().running().contains(entity), "at height " + world.b().log.height());
        }
        world.settle();
        assertEquals(List.of(world.c()), world.runners(entity));
        world.assertMapsEqual();
    }

    @Test
    void aQueuedBatchOfACrashedSourceCountsOnlyIfItComesBeforeTheNewRunOpens() {
        for (boolean batchFirst : new boolean[] { true, false }) {
            var world = World.open();
            entity = world.moveToB();
            world.b().cross(entity, BUBBLE_C);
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
            assertEquals(List.of(expected), world.runners(entity));
            assertEquals(expected.self, owner(world.a(), entity));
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
                entity = world.a().create(cell(1));
            } else {
                entity = world.c().create(cell(3));
                world.c().cross(entity, BUBBLE_A);
                world.settle();
            }
            world.a().cross(entity, BUBBLE_B);
            world.a().tick();
            var first = world.only(A);
            world.a().view.remove(B);
            world.a().tick();
            world.decide(world.log.pendingFrom(A).get(1));
            world.deliverAll();
            assertEquals(List.of(world.a()), world.runners(entity));
            world.a().view.add(B);

            world.a().cross(entity, BUBBLE_C);
            decideNewBatch(world, world.a());
            world.deliverAll();
            assertEquals(List.of(world.c()), world.runners(entity));
            world.c().remove(entity);
            decideNewBatch(world, world.c());
            world.deliverAll();
            // Whatever the creator may send to drop the tombstone is decided before the first batch comes out.
            var creator = fromCreator ? world.a() : world.c();
            creator.tick();
            world.log.pending().stream().filter(s -> s != first && !s.batch.equals(first.batch)).toList()
                     .forEach(world.log::decide);
            world.deliverAll();
            assertTrue(world.b().maps.ownership().tombstone(entity).isPresent(), "dropped before the first batch");

            world.decide(first);
            world.deliverAll();
            world.settle();
            for (var node : world.nodes.values()) {
                assertNull(owner(node, entity), () -> node + " has it back");
            }
            assertTrue(world.runners(entity).isEmpty());
            world.assertMapsEqual();
        }
    }

    @Test
    void whenTheLogStopsDecidingNoNewBatchIsMadeAtTheLimitAndAllKeepRunning() {
        var world = World.open();
        world.a().maxUndecided = 3;
        var es = new ArrayList<String>();
        for (int i = 0; i < 10; i++) {
            es.add(world.a().create(cell(1)));
        }
        var stays = world.a().create(cell(1));
        for (int i = 0; i < 10; i++) {
            world.a().cross(es.get(i), BUBBLE_B);
            var refused = world.a().refusals.atLimit();
            world.tickAll();
            assertEquals(Math.min(i + 1, 3), world.a().outbox.undecided().size());
            if (i >= 3) {
                assertTrue(world.a().refusals.atLimit() > refused, "tick " + i);
            }
            assertEquals(List.of(world.a()), world.runners(es.get(i)), "proposed or not, it keeps running");
        }
        assertEquals(List.of(world.a()), world.runners(stays));
        // Only a proposed one that has come to the distance limit stops there.
        world.a().atLimit.addAll(List.of(es.get(0), es.get(9), stays));
        assertEquals(RunRule.Verdict.AT_LIMIT, world.a().verdict(es.get(0)));
        assertEquals(RunRule.Verdict.RUN, world.a().verdict(es.get(9)));
        assertEquals(RunRule.Verdict.RUN, world.a().verdict(stays));
        assertEquals(3, world.log.pendingFrom(A).size());
    }

    @Test
    void belowFourMembersNoNewMoveIsMadeAndAnUndecidedOneStaysUndecided() {
        for (int members : new int[] { 2, 3 }) {
            var world = World.open();
            var present = List.of(A, B, C, P).subList(0, members);
            world.log.members(present);
            world.a().view.retainAll(present);
            entity = world.a().create(cell(1));
            world.a().cross(entity, BUBBLE_B);
            var decision = world.a().tick();
            assertNull(decision.newBatch(), members + " members");
            assertEquals(1, decision.refusals().fewerThanFour());
            assertEquals(List.of(world.a()), world.runners(entity));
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
            entity = world.a().create(cell(1));
            world.a().cross(entity, BUBBLE_B);
            assertNull(world.a().tick().newBatch());
            assertEquals(1, world.a().refusals.fewerThanFour());
        }
        // Four, of which one leaves while a batch is undecided.
        var world = World.open();
        entity = world.a().create(cell(1));
        var other = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        world.a().view.remove(P);
        world.a().cross(other, BUBBLE_B);
        var decision = world.a().tick();
        assertNull(decision.newBatch());
        assertEquals(1, decision.refusals().fewerThanFour());
        assertEquals(RunRule.Verdict.RUN, world.a().verdict(entity));
        assertEquals(RunRule.Verdict.RUN, world.a().verdict(other));
        assertEquals(1, world.a().outbox.undecided().size(), "it is what the operator is told about");
    }

    @Test
    void aNodeThatIsCutOffAndStillRunningStopsWhenItAppliesTheReassignment() {
        var world = World.open();
        entity = world.moveToB();
        world.cutOff.add(B);
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        world.settle(world.b());
        // The stated limit: two nodes run it until the cut-off node sees the log again.
        assertTrue(world.b().running().contains(entity));
        assertTrue(world.c().running().contains(entity));
        world.catchUp(world.b());
        assertEquals(List.of(world.c()), world.runners(entity));
        assertFalse(world.b().store.containsKey(entity));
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
            entity = world.p().create(cell(3));
            assertEquals(RunRule.Verdict.PADDING, world.p().verdict(entity));
            var f = world.a().create(cell(3));
            assertEquals(RunRule.Verdict.NOT_HOST, world.a().verdict(f));
            assertTrue(world.runners(entity).isEmpty());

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
            entity = world.a().create(cell(1));
            world.a().cross(entity, BUBBLE_B);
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
            assertEquals(C, owner(world.a(), entity));
            assertEquals(List.of(world.c()), world.runners(entity).stream().filter(n -> n != world.b()).toList());
            world.settle();
            assertEquals(List.of(world.c()), world.runners(entity));
            world.assertMapsEqual();
        }
    }

    @Test
    void aLateOpeningOfAnOlderRunSendsTheNodeBackToItsLastBackup() {
        var world = World.open();
        world.backups = true;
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
        var moves = world.moveToB();
        var goes = world.moveToB();
        var idle = world.b().create(cell(2));

        world.b().cross(moves, BUBBLE_C);
        world.b().remove(goes);
        world.b().tick();
        world.b().tick(); // its backup has what the first tick took up
        world.b().crossing.clear();
        var undecided = world.log.pendingFrom(B).stream().filter(s -> s != older).findFirst().orElseThrow();
        var oldRun = world.b().outbox.run();
        world.queued.clear();
        world.decide(older);
        world.deliverAll();
        assertTrue(world.a().maps.ownership().isClosed(B, oldRun));
        assertTrue(world.b().store.isEmpty());

        world.b().tick();
        assertEquals(2, world.b().refusals.overtaken(), "the move and the removal, given up with the run");
        var opening = world.log.pendingFrom(B).getLast();
        assertTrue(opening.batch.opens());
        world.log.cancel(undecided);
        world.b().tick();
        assertEquals(2, world.log.pendingFrom(B).size(), "a closed run's batch is not submitted again");
        world.log.lose(undecided);

        world.settle();
        assertNotEquals(oldRun, world.b().outbox.run());
        assertEquals(List.of(world.b()), world.runners(idle), "it is in no map, and came out of the backup");
        assertEquals(List.of(world.b()), world.runners(moves), "it crosses again if it still wants to");
        assertNull(owner(world.a(), goes), "the backup says that it was to leave the world");
        assertTrue(world.runners(goes).isEmpty());
        world.assertMapsEqual();
    }

    @Test
    void oneOfTwoEntitiesWithTheSameIdentifierIsRunAndTheOtherReported() {
        for (boolean aFirst : new boolean[] { true, false }) {
            var world = World.open();
            entity = world.a().create(cell(1));
            world.b().createPastTheMinter(entity, cell(2));
            world.a().cross(entity, BUBBLE_C);
            world.b().cross(entity, BUBBLE_C);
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
            assertEquals(List.of(world.c()), world.runners(entity));
            assertTrue(loser.rejected.contains(entity), () -> loser + " rejected " + loser.rejected);
            assertEquals(RunRule.Verdict.REJECTED_IDENTIFIER, loser.verdict(entity));
            assertTrue(world.c().reports.stream().anyMatch(r -> r.startsWith("duplicate " + entity)));
            world.assertMapsEqual();
        }
        // With a tombstone in place of the first entity.
        var world = World.open();
        entity = world.a().create(cell(1));
        world.b().createPastTheMinter(entity, cell(2));
        world.a().cross(entity, BUBBLE_C);
        world.settle(world.b());
        world.c().remove(entity);
        world.settle(world.b());
        assertFalse(world.a().maps.ownership().tombstones().isEmpty(), "dropped before B has seen it");
        world.b().cross(entity, BUBBLE_C);
        while (world.b().log.behind()) {
            world.deliver(world.b());
        }
        assertEquals(RunRule.Verdict.REJECTED_IDENTIFIER, world.b().verdict(entity));
        world.settle();
        assertTrue(world.runners(entity).isEmpty(), "no entity is run under it, also after the tombstone is dropped");
        assertTrue(world.b().rejected.contains(entity));
        world.assertMapsEqual();
    }

    @Test
    void aNodeThatRestoresACheckpointWithItsOwnOpeningBatchStartsAndDoesNotSubmitItAgain() {
        var world = World.open();
        entity = world.moveToB();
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
        assertEquals(1, decision.submit().size(), () -> "submitted " + decision.submit());
        assertEquals(1, decision.newBatch().id().sequence(), "it goes on with its region of the run before");
        assertEquals(List.of(BUBBLE_B), decision.newBatch()
                                                .regions()
                                                .takeovers()
                                                .stream()
                                                .flatMap(t -> t.regions().stream())
                                                .map(Takeover.Taken::region)
                                                .toList());
        world.settle();
        assertEquals(List.of(world.b()), world.runners(entity));
    }

    @Test
    void belowFourMembersAnUndecidedBatchIsStillSubmittedAgainAndWithdrawn() {
        var world = World.open();
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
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
        assertEquals(BUBBLE_A, withdrawal.batch.moves().getFirst().targetBubble());
        world.decide(withdrawal);
        world.deliverAll();
        assertEquals(List.of(world.a()), world.runners(entity));
    }

    /** Two nodes made one identifier, and one of the entities is over: a queued move of the other finds the tombstone. */
    @Test
    void aDuplicatesQueuedMoveFindsTheTombstoneHoweverLateItIs() {
        var world = World.open();
        entity = world.a().create(cell(1));
        world.b().createPastTheMinter(entity, cell(2));
        world.a().cross(entity, BUBBLE_C);
        world.b().cross(entity, BUBBLE_C);
        world.b().tick();
        var queued = world.only(B);
        world.queued.add(queued);
        world.settle(world.b());
        world.c().remove(entity);
        world.settle(world.b());
        assertTrue(world.a().maps.ownership().tombstone(entity).isPresent(), "dropped with B's move still queued");

        world.queued.clear();
        world.decide(queued);
        world.settle();
        assertNull(owner(world.a(), entity));
        assertTrue(world.runners(entity).isEmpty());
        assertTrue(world.a().maps.ownership().tombstones().isEmpty());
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

        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        var move = world.log.pendingFrom(A).stream().filter(s -> s != older).findFirst().orElseThrow();
        world.decide(move);
        world.decide(older);
        world.catchUp(world.b());
        assertEquals(List.of(world.a()), world.runners(entity));
        world.deliver(world.a());
        assertEquals(List.of(world.b()), world.runners(entity), "A applied the move and sent the state");
        world.b().remove(entity);
        decideNewBatch(world, world.b());
        world.catchUp(world.b());

        // A applies the late opening and the removal before it ticks again.
        world.catchUp(world.a());
        world.settle();
        assertNull(owner(world.a(), entity), "it came back");
        assertTrue(world.runners(entity).isEmpty(), () -> "a removed entity is run by " + world.runners(entity));
        world.assertMapsEqual();
    }

    /** The node forgets what its closed run had, and gets its region back in the new run. */
    @Test
    void aRemovalAskedOfANodeWhoseRunIsClosedIsRefusedAndCanBeAskedAgain() {
        for (boolean beforeTheClosingBlock : new boolean[] { true, false }) {
            var world = World.open();
            entity = world.moveToB();
            world.closeRun(B);
            if (beforeTheClosingBlock) {
                world.b().remove(entity);
            }
            world.catchUp(world.b());
            assertTrue(world.b().store.isEmpty());
            if (!beforeTheClosingBlock) {
                world.b().remove(entity);
            }
            openTheNewRun(world, world.b());
            assertEquals(1, world.b().refusals.mayNotRun());
            assertTrue(world.b().outbox.heldRemovals().isEmpty());
            world.settle();
            assertEquals(List.of(world.b()), world.runners(entity), "from the map's snapshot");

            world.b().remove(entity);
            world.settle();
            assertNull(owner(world.a(), entity));
        }
    }

    /** {@code from} gives the region to {@code to}, and everyone applies it; the state goes with the next tick. */
    private static void place(World world, java.util.UUID bubble, Digest from, Digest to, long sequence) {
        world.catchUp(world.node(from));
        world.give(bubble, world.node(from), to, sequence);
        world.deliverAll();
        assertEquals(to, world.p().maps.placement().get(bubble).orElseThrow().node());
    }

    /** A moves E to B, B removes it, and {@code stuck} batches of A's stay undecided below all that follows. */
    private List<ScriptedLog.Submission> aRemovalBehindStuckBatches(World world, int stuck) {
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.settle();
        for (int i = 0; i < stuck; i++) {
            var below = world.a().create(cell(1));
            world.a().cross(below, BUBBLE_B);
            world.a().tick();
            world.queued.add(world.log.pendingFrom(A).getLast());
        }
        var held = world.log.pendingFrom(A);
        assertEquals(stuck, held.size());
        world.b().remove(entity);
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
        assertTrue(world.a().maps.ownership().tombstone(entity).isPresent());

        world.decide(stuck);
        world.settle();
        world.nodes.values().forEach(n -> assertTrue(n.maps.ownership().tombstone(entity).isEmpty(), n + " kept it"));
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
        world.nodes.values().forEach(n -> assertTrue(n.maps.ownership().tombstone(entity).isEmpty(), n + " kept it"));
        assertTrue(world.a().outbox.undecided().isEmpty());
    }

    @Test
    void contentIsCarriedUnchangedByAMoveAndByASecondOne() {
        var world = World.open();
        var state = new EntityState(new Point3d(1, 1, 1), null, EntityType.PREY, 0.1f, 1L, null,
                                    EntityState.ContentKind.STRING, "cargo");
        entity = world.a().create(cell(1), state);
        world.a().cross(entity, BUBBLE_B);
        world.settle();
        assertEquals(state, world.b().store.get(entity).state());
        world.b().cross(entity, BUBBLE_C);
        world.settle();
        assertEquals(List.of(world.c()), world.runners(entity));
        assertEquals(state, world.c().store.get(entity).state());
        assertEquals(state, world.p().maps.ownership().owned(entity).orElseThrow().state());
    }

    /** The harness: what a node does not run for a change of placement it has not caught up with is no violation. */
    @Test
    void theInvariantsAllowANodeThatHasNotSeenItsBubbleComeBack() {
        var world = World.open();
        entity = world.c().create(cell(3));
        place(world, BUBBLE_C, C, B, 201);
        assertFalse(world.c().store.containsKey(entity), "it went with its region");
        world.give(BUBBLE_C, world.b(), C, 202);
        world.catchUp(world.p());
        assertTrue(world.c().log.behind());
        world.check();
    }

    /** The harness: after the tombstone is dropped, the log shows nothing of an entity made under the identifier again. */
    @Test
    void theInvariantsForgetAnIdentifierWhoseTombstoneIsDropped() {
        var world = World.open();
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_C);
        world.settle();
        world.c().remove(entity);
        world.settle();
        assertTrue(world.a().maps.ownership().tombstones().isEmpty());
        world.a().createPastTheMinter(entity, cell(1));
        world.b().createPastTheMinter(entity, cell(2));
        world.check();
        assertEquals(List.of(world.a(), world.b()), world.runners(entity));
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
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        var f = world.b().create(cell(2));
        world.b().cross(f, BUBBLE_A);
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
        entity = world.moveToB();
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
        assertEquals(List.of(world.b()), world.runners(entity));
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
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        world.decide(world.only(A));
        world.closeRun(A);
        goOnWithoutTheStateThatAOwes(world);
        assertTrue(world.a().store.containsKey(entity));
        world.b().remove(entity);
        decideNewBatch(world, world.b());
        world.catchUp(world.b());

        // A takes B's maps in place of the blocks it missed, and drops from its store what they took away.
        world.a().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        world.settle();
        assertNull(owner(world.a(), entity), "it came back");
        assertTrue(world.runners(entity).isEmpty());
    }

    /**
     * Once a removed entity is forgotten the maps do not tell it from one of its creator's that never moved. A creator
     * that takes a checkpoint in place of the removal still finds the tombstone there, whatever it has put into the log
     * meanwhile: rule 5 waits for a batch it filled after applying the removal.
     */
    @Test
    void aLaggingCreatorStillFindsTheTombstoneInACheckpointHoweverManyBatchesItHasSent() {
        var world = World.open();
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.settle();
        world.b().remove(entity);
        decideNewBatch(world, world.b());
        world.catchUp(world.b());
        for (int i = 0; i < 3; i++) {
            var other = world.a().create(cell(1));
            world.a().cross(other, BUBBLE_B);
            decideNewBatch(world, world.a());
            world.catchUp(world.b());
            assertTrue(world.b().maps.ownership().tombstone(entity).isPresent(), () -> "forgotten after " + other);
        }

        world.a().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        assertTrue(world.a().maps.ownership().tombstone(entity).isPresent());
        world.settle();
        // The batch that releases it is one filled after the checkpoint, when A holds the entity no more.
        assertTrue(world.a().maps.ownership().creator(entity).isEmpty(), "the tombstone is still there");
        assertFalse(world.a().store.containsKey(entity));
        for (int i = 0; i < 3; i++) {
            world.settle();
            assertTrue(world.runners(entity).isEmpty(), "it came back");
        }
    }

    @Test
    void anEntityThatLeftAndCameBackUnderACheckpointIsBuiltFromTheMapsSnapshot() {
        var world = World.open();
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.settle();
        // B runs it on and sends it back, which A has not applied.
        world.b().store.put(entity, new TestNode.Resident(cell(2), TestNode.state(99)));
        world.b().cross(entity, BUBBLE_A);
        decideNewBatch(world, world.b());
        world.catchUp(world.b());

        world.a().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        assertEquals(TestNode.state(99), world.a().store.get(entity).state());
        world.settle();
        assertEquals(List.of(world.a()), world.runners(entity));
    }

    private World cMadeItAndARunsIt() {
        var world = World.open();
        entity = world.c().create(cell(3));
        world.c().cross(entity, BUBBLE_A);
        world.settle();
        assertEquals(List.of(world.a()), world.runners(entity));
        return world;
    }

    /** {@code submitter} reassigns {@code lost}'s bubbles and entities to {@code receiver}; A applies nothing. */
    private static void reassignWithoutA(World world, TestNode submitter, Digest lost, Digest receiver) {
        submitter.reassignment = Reassignment.start(lost, receiver, submitter.maps);
        world.settle(world.a());
    }

    /** An identifier can be used again only once every batch about its earlier life belongs to a closed run. */
    @Test
    void whatALostNodeAskedForAnEarlierLifeDoesNothingToTheNext() {
        for (boolean removes : new boolean[] { true, false }) {
            var world = cMadeItAndARunsIt();
            if (removes) {
                world.a().remove(entity);
            } else {
                world.a().cross(entity, BUBBLE_C);
            }
            world.a().tick();
            var stale = world.only(A);
            world.queued.add(stale);
            world.cutOff.add(A);
            world.b().reassignment = Reassignment.start(A, B, world.b().maps);
            world.settle(world.a());
            assertEquals(B, owner(world.b(), entity));
            world.b().remove(entity);
            world.settle(world.a());
            assertTrue(world.b().maps.ownership().creator(entity).isEmpty(), "the tombstone is still there");
            world.c().createPastTheMinter(entity, cell(3), TestNode.state(99));
            world.c().cross(entity, BUBBLE_A);
            world.settle(world.a());

            world.queued.clear();
            world.decide(stale);
            world.settle();
            world.cutOff.clear();
            world.settle();
            assertEquals(List.of(world.b()), world.runners(entity));
            assertEquals(TestNode.state(99), world.b().store.get(entity).state());
            assertEquals(1, world.a().refusals.overtaken(), "given up and counted, once");
            world.assertMapsEqual();
        }
    }

    /**
     * Why a plain counter is not used for a node's identifiers: the maps keep no highest identifier for a restarted
     * node to go on from. An entity that never moved is in no map. Of one that moved and was removed, the tombstone is
     * all that is left, and once it is dropped the maps, and so a checkpoint, hold nothing of the identifier. The maps
     * do keep each node's closed runs, which could qualify a counter; RDR-025 D18 chooses random UUIDs.
     */
    @Test
    void theMapsKeepNoTraceOfAnEntityThatNeverMovedOrWhoseTombstoneIsDropped() {
        var world = World.open();
        var stayed = world.a().create(cell(1));
        entity = world.moveToB();
        world.b().remove(entity);
        decideNewBatch(world, world.b());
        world.catchUp(world.a());
        world.catchUp(world.b());
        assertTrue(inCheckpoint(world.a(), entity), "the tombstone names it");

        world.settle();
        for (var node : world.nodes.values()) {
            assertTrue(node.maps.ownership().creator(entity).isEmpty(), () -> node + " still has " + entity);
            assertFalse(inCheckpoint(node, entity), () -> node + " writes it");
            assertFalse(inCheckpoint(node, stayed), () -> node + " writes one that never moved");
        }
    }

    private static boolean inCheckpoint(TestNode node, String entityId) {
        return new String(node.maps.checkpoint(), StandardCharsets.ISO_8859_1).contains(entityId);
    }

    /**
     * A move and its withdrawal are both on their way, and one is decided long after the other: whichever it is, a host
     * that has a batch undecided keeps the tombstones, so the late one finds that the entity has left the world.
     */
    @Test
    void theLoserOfAMoveAndItsWithdrawalFindsTheTombstoneHoweverLateItIs() {
        for (boolean moveFirst : new boolean[] { true, false }) {
            var world = cMadeItAndARunsIt();
            world.a().cross(entity, BUBBLE_B);
            world.a().tick();
            var move = world.only(A);
            world.a().view.remove(B);
            world.a().view.add(World.digest("fifth"));
            world.a().tick();
            var withdrawal = world.log.pendingFrom(A).getLast();
            assertEquals(List.of(BUBBLE_A),
                         withdrawal.batch.moves().stream().map(Move::targetBubble).toList(), "no withdrawal");
            var late = moveFirst ? withdrawal : move;
            world.queued.add(late);
            world.settle();
            var owner = moveFirst ? world.b() : world.a();
            assertEquals(List.of(owner), world.runners(entity));
            owner.remove(entity);
            world.settle();
            assertTrue(world.c().maps.ownership().tombstone(entity).isPresent(), "dropped too early");

            world.queued.clear();
            world.decide(late);
            world.settle();
            assertNull(owner(world.b(), entity));
            assertTrue(world.runners(entity).isEmpty());
            assertTrue(world.c().maps.ownership().tombstone(entity).isEmpty(), "nothing can come any more");
            world.assertMapsEqual();
        }
    }

    @Test
    void anEntityStillHeldAtTheSameVersionKeepsItsStateThroughARestore() {
        var world = World.open();
        entity = world.moveToB();
        // B has run it on since it arrived: its store is newer than the map's snapshot.
        world.b().store.put(entity, new TestNode.Resident(cell(2), TestNode.state(7)));
        world.b().restartFrom(world.b().maps.checkpoint(), world.b().log.height());
        assertEquals(TestNode.state(7), world.b().store.get(entity).state());
        assertEquals(List.of(world.b()), world.runners(entity));
    }

    /** A move names the region and not the node, so it counts whoever hosts that by then. */
    @Test
    void aMoveDecidedAfterItsTargetRegionWentToAnotherHostGoesThere() {
        var world = World.open();
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        var move = world.only(A);
        place(world, BUBBLE_B, B, C, 203);
        world.decide(move);
        world.settle();
        assertEquals(C, owner(world.a(), entity));
        assertEquals(List.of(world.c()), world.runners(entity));
        world.assertMapsEqual();
    }

    /** The other way about: what leaves a region that has gone to another host is that host's to move. */
    @Test
    void aMoveDecidedAfterItsOwnRegionWentToAnotherHostIsSkippedAndTheEntityIsThere() {
        var world = World.open();
        entity = world.a().create(cell(1));
        world.a().cross(entity, BUBBLE_B);
        world.a().tick();
        var move = world.only(A);
        place(world, BUBBLE_A, A, C, 203);
        world.decide(move);
        world.settle();
        assertNull(owner(world.a(), entity), "it never moved");
        assertEquals(List.of(world.c()), world.runners(entity));
        world.c().cross(entity, BUBBLE_B);
        world.settle();
        assertEquals(List.of(world.b()), world.runners(entity));
        world.assertMapsEqual();
    }

    /** The check keeps what it has serialised of a node's maps: a batch applied since must be seen. */
    @Test
    void theCheckSeesMapsThatLeftTheLogAfterItFoundThemEqualToIt() {
        var world = World.open();
        world.check();
        world.a().maps.apply(new Batch(Batch.FORMAT, new BatchId(A, 777, 0), false, List.of(), null, 0, List.of(),
                                       List.of(), 0), world.log.height() + 1);

        var failure = assertThrows(AssertionError.class, world::check);
        assertTrue(failure.getMessage().startsWith("I5: "), failure.getMessage());
    }
}
