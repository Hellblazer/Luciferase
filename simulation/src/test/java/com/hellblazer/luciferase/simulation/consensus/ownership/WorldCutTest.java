/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** The save mark in the log, and what the nodes' parts give together. {@link OwnershipRandomScheduleTest} has the rest. */
class WorldCutTest {

    private final World world = World.open();

    private static List<Backup> parts(TestNode... nodes) {
        return Stream.of(nodes).map(TestNode::part).toList();
    }

    private WorldCut cut() {
        world.deliverAll();
        return WorldCut.of(world.a().maps, parts(world.a(), world.b(), world.c()));
    }

    /** A gives a new entity to B, and the log has decided it. Its state stays on the way. */
    private String onItsWay() {
        world.holdMail = true;
        var id = world.a().create(cell(1), TestNode.state(7));
        world.a().cross(id, BUBBLE_B);
        world.a().tick();
        world.decide(world.only(A));
        return id;
    }

    @Test
    void aMarkGoesIntoTheNextBatchOnceAndReachesEveryNode() {
        var a = world.a();
        a.markDue = Batch.Mark.SAVE;
        var batch = a.tick().newBatch();
        assertTrue(batch.mark().saves());
        assertNull(a.tick().newBatch(), "one is undecided");
        a.markDue = Batch.Mark.NONE;

        var before = a.maps.copy();
        world.decide(world.only(A));
        world.deliverAll();

        for (var node : world.nodes.values()) {
            assertTrue(node.applied.getLast().save(), () -> node + " is not told");
        }
        before.apply(new Batch(Batch.FORMAT, batch.id(), false, List.of(), null, 0, List.of(), List.of(), batch.seen()),
                     a.maps.height());
        assertArrayEquals(before.checkpoint(), a.maps.checkpoint(), "a mark changes no map");
        a.markDue = Batch.Mark.SAVE;
        assertTrue(a.tick().newBatch().mark().saves(), "the next save");
    }

    @Test
    void aMarkThatComesAgainOutOfTheLogIsNone() {
        world.a().markDue = Batch.Mark.SAVE;
        world.a().tick();
        var height = world.decide(world.only(A));
        world.log.repeat(height);
        world.deliverAll();

        assertEquals(1, world.b().applied.stream().filter(ApplyResult::save).count());
    }

    @Test
    void aMarkCrossesTheWireAndIsNotInABatchThatOpensARun() {
        var mark = new Batch(Batch.FORMAT, new BatchId(A, 1, 1), false, List.of(), null, null, 0, List.of(), List.of(),
                             List.of(), List.of(), List.of(), RegionItems.NONE, Batch.Mark.SAVE, 3);
        assertEquals(mark, OwnershipCodec.decode(OwnershipCodec.encode(mark)));
        assertThrows(IllegalArgumentException.class,
                     () -> new Batch(Batch.FORMAT, new BatchId(A, 1, 0), false, List.of(), null, null, 0, List.of(),
                                     List.of(), List.of(), List.of(), List.of(), RegionItems.NONE, Batch.Mark.SAVE, 3));
    }

    @Test
    void anEntityThatNeverMovedAndOneThatDidAreSavedByTheNodesThatRunThem() {
        var moved = world.moveToB();
        var stays = world.c().create(cell(3), TestNode.state(5));

        var cut = cut();

        assertTrue(cut.isComplete());
        assertEquals(Set.of(moved, stays), cut.entities().keySet());
        assertEquals(new WorldCut.Saved(BUBBLE_C, 0, TestNode.state(5)), cut.entities().get(stays));
        assertEquals(BUBBLE_B, cut.entities().get(moved).region());
        assertEquals(1, cut.entities().get(moved).version());
        assertEquals(world.a().maps.height(), cut.height());
    }

    @Test
    void anEntityOnItsWayIsSavedByTheNodeThatGaveItAway() {
        var id = onItsWay();
        // A runs it on until it applies the move.
        world.a().hold(id, cell(1), TestNode.state(8));

        assertEquals(new WorldCut.Saved(BUBBLE_B, 1, TestNode.state(8)), cut().entities().get(id));

        var without = WorldCut.of(world.a().maps, parts(world.b(), world.c()));
        assertEquals(Set.of(new WorldCut.Missing(BUBBLE_A, null, A), new WorldCut.Missing(BUBBLE_B, id, A)),
                     Set.copyOf(without.incomplete()));
    }

    @Test
    void aNewOwnerThatRunsTheEntityAlreadyGoesBeforeTheNodeThatGaveItAway() {
        var id = onItsWay();
        world.deliverAll();
        List.copyOf(world.mail).forEach(world::hand);
        world.b().hold(id, cell(2), TestNode.state(9));

        assertEquals(TestNode.state(9), cut().entities().get(id).state());
    }

    @Test
    void anEntityThatItsSourceHasLostIsSavedAsTheMapHasIt() {
        var id = onItsWay();
        world.a().hold(id, cell(1), TestNode.state(8));
        world.deliverAll();
        world.a().states.clear();

        var cut = cut();

        assertTrue(cut.isComplete());
        assertEquals(Set.of(id), cut.fromMap());
        assertEquals(TestNode.state(7), cut.entities().get(id).state());
    }

    @Test
    void anEntityThatIsToLeaveTheWorldIsLeftOutAtItsNodeAndOnItsWay() {
        var here = world.moveToB();
        world.b().remove(here);
        world.b().tick();
        world.holdMail = true;
        var underWay = world.a().create(cell(1));
        world.a().cross(underWay, BUBBLE_B);
        world.a().tick();
        world.a().remove(underWay);
        world.a().tick();
        world.decide(world.only(A));

        var cut = cut();

        assertTrue(cut.isComplete());
        assertEquals(Set.of(), cut.entities().keySet());
        assertEquals(Set.of(here, underWay), cut.leaving());
    }

    @Test
    void aRegionOnItsWayIsSavedByTheNodeThatGaveItAway() {
        var id = world.a().create(cell(1), TestNode.state(7));
        var sequence = world.a().outbox.nextSequence();
        world.give(BUBBLE_A, world.a(), B, sequence);
        world.b().alive = false; // A's messages do not reach it
        world.deliverAll();
        world.b().alive = true;
        // The block at B, with nothing that A sent.
        world.catchUp(world.b());
        assertTrue(world.b().part().regions().stream().noneMatch(r -> r.region().equals(BUBBLE_A)),
                   "precondition: B does not have the region");

        var cut = cut();

        assertTrue(cut.isComplete());
        assertEquals(new WorldCut.Saved(BUBBLE_A, 0, TestNode.state(7)), cut.entities().get(id));
        assertEquals(Set.of(A, B, C), WorldCut.writers(world.a().maps));
        assertEquals(List.of(new WorldCut.Missing(BUBBLE_A, null, A)),
                     WorldCut.of(world.a().maps, parts(world.b(), world.c())).incomplete());
    }

    @Test
    void aNodeWhoseRunHasEndedIsMissingUntilAnotherTakesOver() {
        world.b().create(cell(2));
        world.closeRun(B);
        world.catchUp(world.a());
        world.catchUp(world.c());

        var cut = WorldCut.of(world.a().maps, parts(world.a(), world.c()));

        assertFalse(cut.isComplete());
        assertEquals(List.of(new WorldCut.Missing(BUBBLE_B, null, B)), cut.incomplete());
        assertTrue(WorldCut.writers(world.a().maps).contains(B));
    }

    @Test
    void twoEntitiesUnderOneIdentifierAreReported() {
        world.a().createPastTheMinter("e", cell(1));
        world.b().createPastTheMinter("e", cell(2));

        var cut = cut();

        assertEquals(Set.of("e"), cut.repeated());
        assertEquals(1, cut.entities().size());
    }

    /** What the map says at the mark decides, as it does for a new host of the region. */
    @Test
    void whatAPartHasOfAnotherVersionOrOfARemovedEntityIsLeftOut() {
        var moved = world.moveToB();
        var gone = world.moveToB();
        world.b().remove(gone);
        world.b().tick();
        world.decide(world.only(B));
        world.deliverAll();
        assertTrue(world.a().maps.ownership().tombstone(gone).isPresent(), "precondition");
        var part = world.b().part();
        var stale = new Backup(part.node(), part.run(), part.name(),
                               List.of(new RegionState(BUBBLE_B, part.regions().getFirst().epoch(), List.of(
                               new RegionState.Resident(moved, 0, TestNode.state(99), false),
                               new RegionState.Resident(gone, 0, TestNode.state(99), false)))),
                               part.given(), part.states());

        var cut = WorldCut.of(world.a().maps, List.of(world.a().part(), stale, world.c().part()));

        assertEquals(Set.of(moved), cut.entities().keySet());
        assertNotEquals(TestNode.state(99), cut.entities().get(moved).state());
        assertEquals(Set.of(moved), cut.fromMap());
    }

    @Test
    void partsOfAnotherPlaceInTheLogAndTwoPartsOfOneNodeAreRefused() {
        var early = world.a().part();
        world.moveToB();
        assertThrows(IllegalArgumentException.class, () -> WorldCut.of(world.a().maps, List.of(early)));
        assertThrows(IllegalArgumentException.class,
                     () -> WorldCut.of(world.a().maps, parts(world.a(), world.a())));
    }
}
