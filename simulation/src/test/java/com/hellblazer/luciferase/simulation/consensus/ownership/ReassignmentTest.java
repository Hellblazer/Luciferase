/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** What each batch of a reassignment holds, and when the command ends. */
@Timeout(60)
class ReassignmentTest {

    /** B owns six entities that changed nodes. */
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
    void theFirstBatchHoldsEveryEntryAndTheLaterOnesMovesOnly() {
        var world = lostB();
        world.c().maxBatchBytes = 250;
        var run = world.c().maps.ownership().node(B).orElseThrow().run();
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        var first = world.c().tick().newBatch();
        assertEquals(List.of(BUBBLE_B), first.placement().stream().map(PlacementEntry::bubble).toList());
        assertFalse(first.moves().isEmpty());
        assertTrue(first.moves().size() < 6, "cut: " + first.moves().size());
        assertNull(world.c().tick().newBatch(), "nothing further until the first is applied");
        assertEquals(Reassignment.Progress.WAITING, world.c().progress);

        world.log.decideAll();
        world.catchUp(world.c());
        var moved = new ArrayList<>(first.moves().stream().map(Move::entityId).toList());
        for (var batch = world.c().tick().newBatch(); batch != null; batch = world.c().tick().newBatch()) {
            assertTrue(batch.placement().isEmpty(), "entries are in the first batch only");
            for (var move : batch.moves()) {
                assertEquals(B, move.source());
                assertEquals(C, move.target());
                assertEquals(SourceRun.of(run), move.sourceRun());
                moved.add(move.entityId());
            }
        }
        assertEquals(List.of("e0", "e1", "e2", "e3", "e4", "e5"), moved.stream().sorted().toList());
        world.settle(world.b());
        assertEquals(Reassignment.Progress.DONE, world.c().progress);
        for (var id : moved) {
            assertEquals(List.of(world.c()), world.runners(id));
        }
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
    }

    @Test
    void theCommandEndsWhenABubbleOfItsFirstBatchWasNotMoved() {
        var world = lostB();
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        world.c().tick();
        // C's own run does not open again, but C turns padding before the batch is applied: the entry is skipped.
        var submission = world.only(C);
        world.log.append(OwnershipCodec.encode(
        new Batch(Batch.FORMAT, new BatchId(World.digest("fifth"), 1, 0), false, List.of(), null, 0, List.of(),
                  List.of(), 0)));
        var padded = new Batch(Batch.FORMAT, submission.batch.id(), false,
                               submission.batch.placement()
                                               .stream()
                                               .map(e -> new PlacementEntry(e.bubble(), e.cell(), P, e.change()))
                                               .toList(), null, 0, List.of(), List.of(), 0);
        world.log.lose(submission);
        world.log.append(OwnershipCodec.encode(padded));
        world.catchUp(world.c());
        world.c().tick();
        assertEquals(Reassignment.Progress.ENTRY_SKIPPED, world.c().progress);
    }

    @Test
    void entitiesWhoseBubbleIsOnAThirdNodeAreLeftOut() {
        var world = lostB();
        var run = world.c().maps.ownership().node(B).orElseThrow().run();
        // B's bubble has already been given to A by somebody else.
        var entry = world.c().maps.placement().get(BUBBLE_B).orElseThrow();
        world.log.append(OwnershipCodec.encode(new Batch(
        Batch.FORMAT, new BatchId(A, world.c().maps.ownership().node(A).orElseThrow().run(), 77), false,
        List.of(new PlacementEntry(entry.bubble(), entry.cell(), A,
                                   new PlacementEntry.Change(B, SourceRun.of(run)))), null, 0, List.of(), List.of(),
        0)));
        world.catchUp(world.c());
        var step = Reassignment.start(B, C, world.c().maps).next(C, world.c().maps, world.c().outbox);
        assertEquals(Reassignment.Progress.DONE, step.progress());
        assertEquals(6, step.leftOut().size());
        assertTrue(step.moves().isEmpty() && step.entries().isEmpty());
    }

    @Test
    void aNodeThatNeverOpenedARunIsNamedByTheEmptyRun() {
        var world = World.open();
        var stranger = World.digest("stranger");
        var command = Reassignment.start(stranger, C, world.c().maps);
        assertEquals(SourceRun.none(), command.sourceRun());
        assertEquals(Reassignment.Progress.DONE, command.next(C, world.c().maps, world.c().outbox).progress());
    }

    @Test
    void aFirstBatchThatDiesWithTheSubmittersRunIsEnteredAgain() {
        var world = lostB();
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        var first = world.c().tick().newBatch();
        var dying = world.only(C);
        // A late opening of another run of C closes the run the first batch is in.
        world.log.append(OwnershipCodec.encode(
        new Batch(Batch.FORMAT, new BatchId(C, 12345, 0), false, List.of(), null, 0, List.of(), List.of(), 0)));
        world.catchUp(world.c());
        world.c().tick();
        var opening = world.log.pendingFrom(C).getLast();
        assertTrue(opening.batch.opens());
        world.decide(dying);
        world.decide(opening);
        world.catchUp(world.c());
        assertEquals(B, world.c().maps.placement().get(BUBBLE_B).orElseThrow().node(), "the dead batch did nothing");

        var again = world.c().tick().newBatch();
        assertEquals(first.placement(), again.placement());
        assertEquals(opening.batch.id().run(), again.id().run());
        world.settle(world.b());
        assertEquals(Reassignment.Progress.DONE, world.c().progress);
        for (int i = 0; i < 6; i++) {
            assertEquals(List.of(world.c()), world.runners("e" + i));
        }
    }

    /** Appends a placement change, as another reassignment from {@code from} to {@code to} would. */
    private static void place(World world, UUID bubble, Digest from, Digest to, long sequence) {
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

    @Test
    void anEntityOnABubbleThatReachesTheLostNodeAfterTheFirstBatchIsLeftOut() {
        var world = World.open();
        for (int i = 0; i < 6; i++) {
            world.a().createPastTheMinter("e" + i, cell(1));
            world.a().cross("e" + i, BUBBLE_B);
        }
        world.settle();
        // B also owns an entity of a bubble that is on another node when the command starts.
        place(world, BUBBLE_A, A, B, 301);
        world.c().createPastTheMinter("stray", cell(3));
        world.c().cross("stray", BUBBLE_A);
        world.settle();
        world.b().crash();
        place(world, BUBBLE_A, B, A, 302);

        world.c().maxBatchBytes = 250;
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        world.c().tick();
        world.log.decideAll();
        world.catchUp(world.c());
        place(world, BUBBLE_A, A, B, 303);

        for (int round = 0; round < 10 && world.c().reassignment != null; round++) {
            var batch = world.c().tick().newBatch();
            if (batch != null) {
                assertTrue(batch.moves().stream().noneMatch(m -> m.entityId().equals("stray")),
                           () -> "the log would skip it, batch after batch: " + batch.moves());
            }
            world.log.decideAll();
            world.catchUp(world.c());
        }
        assertEquals(Reassignment.Progress.DONE, world.c().progress);
        assertEquals(B, World.owner(world.c(), "stray"));
    }

    @Test
    void theCommandWaitsWhileABatchOfItsOwnIsUndecided() {
        var world = lostB();
        world.c().maxBatchBytes = 250;
        world.c().reassignment = Reassignment.start(B, C, world.c().maps);
        world.c().tick();
        world.log.decideAll();
        world.catchUp(world.c());
        // Fill batches until every entity that is left is in an undecided one.
        for (var batch = world.c().tick().newBatch(); batch != null; batch = world.c().tick().newBatch()) {
            assertFalse(batch.moves().isEmpty());
        }
        assertEquals(Reassignment.Progress.WAITING, world.c().progress, "not done: nothing of it is decided");
        assertNotNull(world.c().reassignment);
    }
}
