/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** A world that begins from a save, stands still and goes on, as the log's rules have it (RDR-025, "Saving a world"). */
class WorldMarkTest {

    private static final long   RUN_A = 10, RUN_B = 20, RUN_C = 30;
    private static final UUID   A1    = new UUID(0, 1), A2 = new UUID(0, 2), B1 = new UUID(0, 3), C1 = new UUID(0, 4);
    private static final Digest SAVE  = digest("a save");

    private final OwnershipMaps maps = new OwnershipMaps();
    private       long          height;
    private       long          sequence;

    @BeforeEach
    void open() {
        open(A, RUN_A, seed(), SAVE);
        open(B, RUN_B, seed(), digest("another save"));
        open(C, RUN_C, List.of(), null);
    }

    private static List<PlacementEntry> seed() {
        return List.of(new PlacementEntry(A1, cell(1), A), new PlacementEntry(A2, cell(2), A),
                       new PlacementEntry(B1, cell(3), B), new PlacementEntry(C1, cell(4), C));
    }

    private void open(Digest node, long run, List<PlacementEntry> seed, Digest loads) {
        apply(new Batch(Batch.FORMAT, new BatchId(node, run, 0), false, seed, loads, null, 0, List.of(), List.of(),
                        List.of(), List.of(), List.of(), RegionItems.NONE, Batch.Mark.NONE, 0));
    }

    private ApplyResult apply(Batch batch) {
        // Each batch comes back from its bytes, as it would from the log.
        var result = maps.apply(OwnershipCodec.decode(OwnershipCodec.encode(batch)), ++height);
        for (var same : List.of(OwnershipMaps.restore(maps.checkpoint(), height), maps.copy())) {
            assertArrayEquals(maps.checkpoint(), same.checkpoint());
            assertEquals(List.of(maps.isStanding(), maps.loaded(), maps.loading()),
                         List.of(same.isStanding(), same.loaded(), same.loading()));
        }
        return result;
    }

    private ApplyResult say(Digest node, long run, RegionItems items, Batch.Mark mark, Silent... silent) {
        return apply(new Batch(Batch.FORMAT, new BatchId(node, run, ++sequence), false, List.of(), null, null, 0,
                               List.of(), List.of(), List.of(), List.of(), List.of(silent), items, mark, 0));
    }

    private void confirm(Digest node, long run, long at) {
        say(node, run, new RegionItems(new BackupName(1, at), List.of(), null, List.of()), Batch.Mark.NONE);
    }

    private ApplyResult mark(Batch.Mark mark) {
        return say(A, RUN_A, RegionItems.NONE, mark);
    }

    private void load() {
        confirm(A, RUN_A, 1);
        confirm(B, RUN_B, 1);
        confirm(C, RUN_C, 1);
        assertFalse(maps.isLoading());
    }

    @Test
    void theFirstSeedSaysWhichSaveIsLoaded() {
        assertEquals(Optional.of(SAVE), maps.loaded());
        assertEquals(Set.of(A1, A2, B1, C1), maps.loading());
    }

    @Test
    void aWorldWithoutASaveIsNotLoading() {
        var empty = new OwnershipMaps();
        empty.apply(new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 0), false, seed(), null, 0, List.of(), List.of(), 0),
                    1);
        assertEquals(Optional.empty(), empty.loaded());
        assertFalse(empty.isLoading());
    }

    @Test
    void aRegionIsLoadedOnceABackupOfItsHostHasIt() {
        confirm(A, RUN_A, 0);
        assertEquals(Set.of(A1, A2, B1, C1), maps.loading(), "a backup from before the regions were there");
        confirm(A, RUN_A, 1);
        assertEquals(Set.of(B1, C1), maps.loading());
        confirm(C, RUN_C, 3);
        assertEquals(Set.of(B1), maps.loading());
        confirm(B, RUN_B, 3);
        assertFalse(maps.isLoading());
        assertEquals(Optional.of(SAVE), maps.loaded(), "it stays known");
    }

    @Test
    void aRegionOfANodeThatDiedIsLoadedOnceItsNewHostHasIt() {
        long beats = maps.ownership().node(A).orElseThrow().beats();
        say(B, RUN_B, RegionItems.NONE, Batch.Mark.NONE, new Silent(A, RUN_A, beats));
        say(C, RUN_C, RegionItems.NONE, Batch.Mark.NONE, new Silent(A, RUN_A, beats));
        assertTrue(maps.ownership().isEvicted(A));
        var taken = List.of(new Takeover.Taken(A1, B, false), new Takeover.Taken(A2, C, false));
        say(B, RUN_B, new RegionItems(null, List.of(), null,
                                      List.of(new Takeover(A, RUN_A, null, taken, List.of(), List.of()))),
            Batch.Mark.NONE);
        assertEquals(B, maps.placement().get(A1).orElseThrow().node(), "precondition");

        confirm(B, RUN_B, height);
        assertEquals(Set.of(A1, A2, C1), maps.loading(), "B has not said yet that it has A1");
        say(B, RUN_B, new RegionItems(null, List.of(new RegionArrival(A1, 2)), null, List.of()), Batch.Mark.NONE);
        assertEquals(Set.of(A2, C1), maps.loading());
    }

    @Test
    void noRegionIsMovedBeforeTheWorldIsLoaded() {
        var move = new RegionItems(null, List.of(),
                                   new RegionMove(C, List.of(new RegionMove.Given(A1, 1)), List.of()), List.of());
        assertEquals(List.of(ApplyResult.RegionSkipReason.LOADING),
                     say(A, RUN_A, move, Batch.Mark.NONE).regionsSkipped().stream().map(s -> s.reason()).toList());
        load();
        assertEquals(List.of(), say(A, RUN_A, move, Batch.Mark.NONE).regionsSkipped());
    }

    @Test
    void aMarkCountsOnlyOnceTheWorldIsLoaded() {
        assertFalse(mark(Batch.Mark.STOP).save());
        assertFalse(mark(Batch.Mark.SAVE).save());
        assertFalse(maps.isStanding());
        load();
        assertTrue(mark(Batch.Mark.SAVE).save());
    }

    @Test
    void afterAStopTheWorldStandsUntilItIsSetGoing() {
        load();
        assertFalse(mark(Batch.Mark.GO_ON).save());
        assertFalse(maps.isStanding());
        assertTrue(mark(Batch.Mark.STOP).save());
        assertTrue(maps.isStanding());
        assertTrue(mark(Batch.Mark.SAVE).save());
        assertTrue(maps.isStanding(), "a save changes nothing");
        assertFalse(mark(Batch.Mark.GO_ON).save());
        assertFalse(maps.isStanding());
    }

    @Test
    void onlyASeedCanNameASave() {
        assertThrows(IllegalArgumentException.class, () -> open(A, RUN_A + 1, List.of(), SAVE));
    }

    @Test
    void whileTheWorldStandsNoEntityRunsOrChangesHands() {
        var world = World.open();
        var id = world.a().create(cell(1));
        assertEquals(RunRule.Verdict.RUN, world.a().verdict(id));
        world.b().markDue = Batch.Mark.STOP;
        world.b().tick();
        world.b().markDue = Batch.Mark.NONE;
        world.decide(world.only(B));
        world.deliverAll();

        assertEquals(RunRule.Verdict.STANDING, world.a().verdict(id));
        world.a().cross(id, BUBBLE_B);
        assertNull(world.a().tick().newBatch(), "it asks for no move");

        world.b().markDue = Batch.Mark.GO_ON;
        world.b().tick();
        world.decide(world.only(B));
        world.deliverAll();
        assertEquals(RunRule.Verdict.RUN, world.a().verdict(id));
    }
}
