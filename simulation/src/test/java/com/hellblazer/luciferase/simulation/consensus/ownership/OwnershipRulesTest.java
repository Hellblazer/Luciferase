/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** The five rules that apply a batch, and the placement map's rules, on hand-built batches. */
@Timeout(60)
class OwnershipRulesTest {

    @Test
    void theFirstBubbleInIdentifierOrderCoversACellThatHoldsSeveralAndACopyAgrees() {
        var maps = new OwnershipMaps();
        var cell = World.cell(1);
        maps.apply(new Batch(Batch.FORMAT, new BatchId(World.A, 1, 0), false,
                             java.util.List.of(new PlacementEntry(World.BUBBLE_B, cell, World.B),
                                               new PlacementEntry(World.BUBBLE_A, cell, World.A)), null, 0,
                             java.util.List.of(), java.util.List.of(), 0), 1);
        assertEquals(World.BUBBLE_A, maps.placement().covering(cell).orElseThrow().bubble());
        assertEquals(World.BUBBLE_A, maps.copy().placement().covering(cell).orElseThrow().bubble());
        assertEquals(1, maps.copy().height());
    }

    private static final long RUN_A = 10, RUN_B = 20, RUN_C = 30, RUN_P = 40;

    private final OwnershipMaps maps = new OwnershipMaps();
    private long height;

    private static Batch opening(Digest node, long run, boolean padding, List<PlacementEntry> seed, long seen) {
        return new Batch(Batch.FORMAT, new BatchId(node, run, 0), padding, seed, null, 0, List.of(), List.of(), seen);
    }

    private static Batch batch(Digest node, long run, long sequence, List<Move> moves, List<Removal> removals,
                               long seen) {
        return new Batch(Batch.FORMAT, new BatchId(node, run, sequence), false, List.of(), null, 0, moves, removals,
                         seen);
    }

    private static Batch moving(long sequence, Digest node, long run, Move... moves) {
        return batch(node, run, sequence, List.of(moves), List.of(), 0);
    }

    private static Move move(String id, long version, Digest source, UUID bubble) {
        return moveFrom(source, id, version, bubble, TestNode.state(1));
    }

    private static Batch arriving(long sequence, Digest node, long run, Arrival... arrivals) {
        return new Batch(Batch.FORMAT, new BatchId(node, run, sequence), false, List.of(), null, 0, List.of(),
                         List.of(), List.of(arrivals), List.of(), 0);
    }

    private static Batch releasing(long sequence, Digest node, long run, Release... releases) {
        return new Batch(Batch.FORMAT, new BatchId(node, run, sequence), false, List.of(), null, 0, List.of(),
                         List.of(), List.of(), List.of(releases), 0);
    }

    private OwnershipMap.Wait awaited(String id) {
        return maps.ownership().awaited(id).orElse(null);
    }

    private ApplyResult apply(Batch batch) {
        return maps.apply(batch, ++height);
    }

    private void open() {
        apply(opening(A, RUN_A, false, seed(), 0));
        apply(opening(B, RUN_B, false, List.of(), 0));
        apply(opening(C, RUN_C, false, List.of(), 0));
        apply(opening(P, RUN_P, true, List.of(), 0));
    }

    private static ApplyResult.SkipReason skipped(ApplyResult result) {
        assertEquals(1, result.skipped().size(), () -> result.toString());
        assertTrue(result.moved().isEmpty() && result.removed().isEmpty());
        return result.skipped().getFirst().reason();
    }

    @Test
    void ruleOneIgnoresARepeatAClosedRunAndARunThatIsNotCurrent() {
        open();
        var moved = moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B));
        assertEquals(ApplyResult.Status.APPLIED, apply(moved).status());
        assertEquals(ApplyResult.Status.ALREADY_APPLIED, apply(moved).status());
        assertEquals(ApplyResult.Status.ALREADY_APPLIED, apply(opening(A, RUN_A, false, seed(), 0)).status());

        // A batch of a run that has not opened is not recorded: it counts once the run is open.
        var early = moving(1, A, RUN_A + 1, move("f", 0, A, BUBBLE_B));
        assertEquals(ApplyResult.Status.NOT_CURRENT_RUN, apply(early).status());
        assertFalse(maps.ownership().isApplied(early.id()));
        apply(opening(A, RUN_A + 1, false, List.of(), 0));
        assertTrue(maps.ownership().isClosed(A, RUN_A));
        assertEquals(ApplyResult.Status.CLOSED_RUN, apply(moving(2, A, RUN_A, move("g", 0, A, BUBBLE_B))).status());
        assertEquals(ApplyResult.Status.CLOSED_RUN, apply(opening(A, RUN_A, false, List.of(), 0)).status());
        assertEquals(ApplyResult.SkipReason.NOT_HOST, skipped(apply(early)), "its region is still the closed run's");
        assertTrue(maps.ownership().owned("g").isEmpty());
    }

    @Test
    void ruleOneRecordsThePaddingMarkOfTheRunThatOpens() {
        open();
        assertTrue(maps.ownership().isPadding(P));
        assertFalse(maps.ownership().isPadding(B));
        apply(opening(B, RUN_B + 1, true, List.of(), 0));
        assertTrue(maps.ownership().isPadding(B));
        apply(opening(B, RUN_B + 2, false, List.of(), 0));
        assertFalse(maps.ownership().isPadding(B));
    }

    @Test
    void ruleTwoTakesTheFirstMoveOfAnEntityAsItsCreatorsAndAddsOneToTheVersion() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B)));
        var entry = maps.ownership().owned("e").orElseThrow();
        assertEquals(new OwnershipMap.Owned(B, BUBBLE_B, 1, A, TestNode.state(1), new OwnershipMap.Wait(A, RUN_A, 1)), entry);
        apply(arriving(9, B, RUN_B, new Arrival("e", 1)));
        apply(moving(1, B, RUN_B, move("e", 1, B, BUBBLE_C)));
        entry = maps.ownership().owned("e").orElseThrow();
        assertEquals(C, entry.owner());
        assertEquals(2, entry.version());
        assertEquals(A, entry.creator());
    }

    @Test
    void ruleTwoSkipsAMoveWhoseVersionOwnerTargetOrRegionDoesNotHold() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B)));
        apply(arriving(9, B, RUN_B, new Arrival("e", 1)));
        assertEquals(ApplyResult.SkipReason.VERSION, skipped(apply(moving(1, B, RUN_B, move("e", 0, B, BUBBLE_C)))));
        assertEquals(ApplyResult.SkipReason.VERSION, skipped(apply(moving(2, B, RUN_B, move("e", 2, B, BUBBLE_C)))));
        assertEquals(ApplyResult.SkipReason.NOT_OWNER,
                     skipped(apply(moving(2, A, RUN_A, move("e", 1, A, BUBBLE_C)))));
        assertEquals(ApplyResult.SkipReason.NO_SUCH_REGION,
                     skipped(apply(moving(3, B, RUN_B, move("e", 1, B, new UUID(9, 9))))));
        assertEquals(ApplyResult.SkipReason.NOT_HOST,
                     skipped(apply(moving(4, B, RUN_B, new Move("e", 1, BUBBLE_B, 2, BUBBLE_C, TestNode.state(1))))),
                     "another epoch");
        assertEquals(ApplyResult.SkipReason.NOT_HOST, skipped(apply(moving(5, B, RUN_B, move("e", 1, A, BUBBLE_C)))),
                     "another node's region");
        assertEquals(1, maps.ownership().version("e"));
        assertEquals(1, apply(moving(6, B, RUN_B, move("e", 1, B, BUBBLE_C))).moved().size());
    }

    @Test
    void aMoveMakesTheNewOwnerWaitForTheSourceAndAWithdrawalForNobody() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B), move("stays", 0, A, BUBBLE_A)));
        assertEquals(new OwnershipMap.Wait(A, RUN_A, 1), awaited("e"));
        assertNull(awaited("stays"));
        assertEquals(Set.of("e"), maps.ownership().waiting());
        assertEquals(Set.of("e"), maps.copy().ownership().waiting());
    }

    @Test
    void anArrivalEndsTheWaitOnTheOwnersWordAndOnlyTheOneItNames() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B)));
        var waiting = maps.ownership().owned("e").orElseThrow();
        assertEquals(ApplyResult.SkipReason.NOT_OWNER, skipped(apply(arriving(2, A, RUN_A, new Arrival("e", 1)))));
        assertEquals(ApplyResult.SkipReason.NOT_OWNER, skipped(apply(arriving(1, C, RUN_C, new Arrival("e", 1)))));
        assertEquals(ApplyResult.SkipReason.NOT_AWAITED, skipped(apply(arriving(1, B, RUN_B, new Arrival("e", 2)))));
        assertEquals(ApplyResult.SkipReason.NOT_AWAITED, skipped(apply(arriving(2, B, RUN_B, new Arrival("x", 1)))));
        assertEquals(waiting, maps.ownership().owned("e").orElseThrow());

        var result = apply(arriving(3, B, RUN_B, new Arrival("e", 1)));
        assertEquals(List.of(new ApplyResult.Settled("e", B, new OwnershipMap.Wait(A, RUN_A, 1), false)), result.settled());
        assertEquals(waiting.waitingFor(null), maps.ownership().owned("e").orElseThrow(), "nothing else changes");
        assertTrue(maps.ownership().waiting().isEmpty());
        assertEquals(ApplyResult.SkipReason.NOT_AWAITED, skipped(apply(arriving(4, B, RUN_B, new Arrival("e", 1)))));
    }

    @Test
    void aReleaseEndsTheWaitOnTheWordOfTheRunThatOwesTheState() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B)));
        assertEquals(ApplyResult.SkipReason.NOT_OWING, skipped(apply(releasing(1, B, RUN_B, new Release("e", 1)))),
                     "the owner is not asked");
        assertEquals(ApplyResult.SkipReason.NOT_OWING, skipped(apply(releasing(1, C, RUN_C, new Release("e", 1)))));
        assertEquals(ApplyResult.SkipReason.NOT_AWAITED, skipped(apply(releasing(3, A, RUN_A, new Release("e", 2)))));
        var released = apply(releasing(4, A, RUN_A, new Release("e", 1)));
        assertEquals(List.of(new ApplyResult.Settled("e", B, new OwnershipMap.Wait(A, RUN_A, 1), true)),
                     released.settled());
        assertTrue(maps.ownership().waiting().isEmpty());
    }

    /**
     * The node that owes the state may not have applied the move, and still run the entity. If its owner could send it
     * on, or back to itself, the next one would run it too.
     */
    @Test
    void anOwnerDoesNotMoveWhatItWaitsForUnlessTheSameBatchSaysThatItHasIt() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B)));
        var waiting = maps.ownership().owned("e").orElseThrow();
        assertEquals(ApplyResult.SkipReason.AWAITED, skipped(apply(moving(1, B, RUN_B, move("e", 1, B, BUBBLE_C)))));
        assertEquals(ApplyResult.SkipReason.AWAITED, skipped(apply(moving(2, B, RUN_B, move("e", 1, B, BUBBLE_B)))),
                     "a withdrawal too");
        assertEquals(waiting, maps.ownership().owned("e").orElseThrow());

        var both = apply(new Batch(Batch.FORMAT, new BatchId(B, RUN_B, 3), false, List.of(), null, 0,
                                   List.of(move("e", 1, B, BUBBLE_C)), List.of(), List.of(new Arrival("e", 1)),
                                   List.of(), 0));
        assertEquals(1, both.settled().size());
        assertEquals(1, both.moved().size());
        assertEquals(new OwnershipMap.Wait(B, RUN_B, 2), awaited("e"));
    }

    @Test
    void aNewRunOfTheSourceChangesNoWaitAndARemovalEndsItWithTheEntry() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B), move("f", 0, A, BUBBLE_B)));
        apply(opening(A, RUN_A + 1, false, List.of(), 0));
        assertEquals(new OwnershipMap.Wait(A, RUN_A, 1), awaited("e"));
        assertEquals(ApplyResult.SkipReason.NOT_OWING,
                     skipped(apply(releasing(1, A, RUN_A + 1, new Release("e", 1)))), "a takeover does that");
        var result = apply(batch(B, RUN_B, 1, List.of(), List.of(removalAt(B, "e", 1)), 0));
        assertEquals(1, result.removed().size());
        assertTrue(result.settled().isEmpty(), "the wait goes with the entry");
        assertEquals(Set.of("f"), maps.ownership().waiting());

        apply(opening(B, RUN_B + 1, false, List.of(), 0));
        assertEquals(ApplyResult.SkipReason.NOT_HOST,
                     skipped(apply(batch(B, RUN_B + 1, 1, List.of(), List.of(removalAt(B, "f", 1)), 0))),
                     "the region is still the closed run's");
        assertEquals(ApplyResult.SkipReason.NOT_HOST,
                     skipped(apply(arriving(2, B, RUN_B + 1, new Arrival("f", 1)))));
    }

    @Test
    void ruleTwoDoesNotMoveOntoATargetWithThePaddingMark() {
        open();
        apply(opening(B, RUN_B + 1, true, List.of(), 0));
        assertEquals(ApplyResult.SkipReason.TARGET_PADDING,
                     skipped(apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B)))));
        assertTrue(maps.ownership().owned("e").isEmpty());
    }

    @Test
    void ruleTwoReportsAFirstMoveOfAnIdentifierThatAnotherNodeCreated() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_C)));
        var result = apply(moving(1, B, RUN_B, move("e", 0, B, BUBBLE_C)));
        assertEquals(List.of(new ApplyResult.Duplicate("e", A, B)), result.duplicates());
        assertEquals(A, maps.ownership().owned("e").orElseThrow().creator());
        // A repeat of an identifier by its creator is not one.
        assertTrue(apply(moving(2, A, RUN_A, move("e", 0, A, BUBBLE_C))).duplicates().isEmpty());
    }

    @Test
    void ruleThreeBuriesOnTheOwnersWordOnlyAndATombstoneHasNoOwner() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B)));
        assertEquals(ApplyResult.SkipReason.NOT_OWNER,
                     skipped(apply(batch(A, RUN_A, 2, List.of(), List.of(removalAt(B, "e", 1)), 0))));
        assertEquals(ApplyResult.SkipReason.VERSION,
                     skipped(apply(batch(B, RUN_B, 1, List.of(), List.of(removalAt(B, "e", 0)), 0))));
        assertEquals(ApplyResult.SkipReason.NOT_IN_MAP,
                     skipped(apply(batch(B, RUN_B, 2, List.of(), List.of(removalAt(B, "unmoved", 0)), 0))));
        var at = height + 1;
        var result = apply(batch(B, RUN_B, 3, List.of(), List.of(removalAt(B, "e", 1)), 0));
        assertEquals(List.of(new ApplyResult.Removed("e", B)), result.removed());
        assertEquals(new OwnershipMap.Tombstone(2, A, at), maps.ownership().tombstone("e").orElseThrow());
        assertTrue(maps.ownership().owned("e").isEmpty());
        assertEquals(ApplyResult.SkipReason.REMOVED,
                     skipped(apply(moving(4, B, RUN_B, move("e", 2, B, BUBBLE_C)))));
        assertEquals(ApplyResult.SkipReason.REMOVED,
                     skipped(apply(batch(B, RUN_B, 5, List.of(), List.of(removalAt(B, "e", 2)), 0))));
    }

    @Test
    void ruleFourRecordsBatchesBeyondAGapUntilItCloses() {
        open();
        var second = moving(2, A, RUN_A, move("f", 0, A, BUBBLE_B));
        apply(second);
        assertTrue(maps.ownership().isApplied(second.id()));
        var run = maps.ownership().node(A).orElseThrow();
        assertEquals(0, run.appliedThrough());
        assertEquals(1, run.above().size());
        assertEquals(ApplyResult.Status.ALREADY_APPLIED, apply(second).status());
        apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B)));
        run = maps.ownership().node(A).orElseThrow();
        assertEquals(2, run.appliedThrough());
        assertTrue(run.above().isEmpty());
    }

    @Test
    void ruleFiveDropsATombstoneOnceEveryRunWithARegionIsPastItsHeightWithoutAGap() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B)));
        var removedAt = height + 1;
        apply(batch(B, RUN_B, 1, List.of(), List.of(removalAt(B, "e", 1)), 0));
        apply(batch(B, RUN_B, 2, List.of(), List.of(), removedAt));
        apply(batch(C, RUN_C, 1, List.of(), List.of(), removedAt + 5));
        apply(batch(A, RUN_A, 2, List.of(), List.of(), removedAt - 1));
        assertTrue(maps.ownership().tombstone("e").isPresent(), "seen below the height");
        apply(batch(A, RUN_A, 4, List.of(), List.of(), removedAt));
        assertTrue(maps.ownership().tombstone("e").isPresent(), "batch 3 of A is not applied");
        var result = apply(batch(A, RUN_A, 3, List.of(), List.of(), removedAt - 1));
        assertEquals(List.of("e"), result.dropped());
        assertTrue(maps.ownership().tombstone("e").isEmpty());
        assertTrue(maps.ownership().highestTombstone().isEmpty());
    }

    /** What the closed run's backup has from before the removal could bring the entity back. */
    @Test
    void ruleFiveWaitsForARegionOfAClosedRunUntilItsNewHostIsPastTheHeight() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B)));
        var removedAt = height + 1;
        apply(batch(B, RUN_B, 1, List.of(), List.of(removalAt(B, "e", 1)), 0));
        apply(batch(B, RUN_B, 2, List.of(), List.of(), removedAt));
        apply(batch(C, RUN_C, 1, List.of(), List.of(), removedAt));
        assertTrue(apply(opening(A, RUN_A + 1, false, List.of(), removedAt)).dropped().isEmpty());
        var back = new BackupName(3, removedAt - 1);
        var takeover = new Takeover(A, RUN_A, back, List.of(new Takeover.Taken(BUBBLE_A, A, true)), List.of(),
                                    List.of());
        assertTrue(apply(regions(1, A, RUN_A + 1, removedAt, List.of(), List.of(takeover))).dropped().isEmpty(),
                   "the region waits for a state from before the removal");
        var arrived = List.of(new RegionArrival(BUBBLE_A, 2));
        assertEquals(List.of("e"), apply(regions(2, A, RUN_A + 1, removedAt, arrived, List.of())).dropped());
    }

    private static Batch regions(long sequence, Digest node, long run, long seen, List<RegionArrival> arrivals,
                                 List<Takeover> takeovers) {
        return new Batch(Batch.FORMAT, new BatchId(node, run, sequence), false, List.of(), null, 0, List.of(),
                         List.of(), List.of(), List.of(), List.of(),
                         new RegionItems(null, arrivals, null, takeovers), seen);
    }

    @Test
    void theMapTakesTheFirstSeedAndReportsBubblesOnPaddingMembers() {
        var onPadding = List.of(new PlacementEntry(BUBBLE_A, cell(1), P));
        assertTrue(apply(opening(A, RUN_A, false, onPadding, 0)).paddingConflicts().isEmpty());
        assertEquals(List.of(new ApplyResult.PaddingConflict(BUBBLE_A, P)),
                     apply(opening(P, RUN_P, true, List.of(), 0)).paddingConflicts());
        var late = apply(opening(B, RUN_B, false, seed(), 0));
        assertTrue(late.placed().isEmpty());
        assertEquals(onPadding, List.copyOf(maps.placement().entries()));
        assertEquals(1, late.paddingConflicts().size(), "compared again at every batch 0");
    }

    @Test
    void aBubbleIsFoundByItsOwnCellAndByTheCellsItWasSplitInto() {
        var root = new Tet(0, 0, 0, (byte) 0, (byte) 0);
        var child = root.child(3);
        var grandchild = child.child(5);
        var bubble = new UUID(1, 1);
        apply(opening(A, RUN_A, false, List.of(new PlacementEntry(bubble, child.tmIndex(), A)), 0));
        var placement = maps.placement();
        assertEquals(bubble, placement.covering(child.tmIndex()).orElseThrow().bubble());
        assertEquals(bubble, placement.covering(grandchild.tmIndex()).orElseThrow().bubble());
        assertEquals(bubble, placement.covering(grandchild.child(1).tmIndex()).orElseThrow().bubble());
        assertTrue(placement.covering(root.child(2).tmIndex()).isEmpty());
        assertTrue(placement.covering((TetreeKey<?>) root.tmIndex()).isEmpty(), "an ancestor is not covered");
    }

    @Test
    void anUnknownFormatChangesNothing() {
        open();
        var before = maps.checkpoint();
        var batch = moving(1, A, RUN_A, move("e", 0, A, BUBBLE_B));
        var next = new Batch(Batch.FORMAT + 1, batch.id(), false, List.of(), null, 0, batch.moves(), List.of(), 0);
        assertThrows(UnknownBatchFormatException.class, () -> maps.apply(next, 9));
        assertArrayEquals(before, maps.checkpoint());
    }

    @Test
    void aBatchZeroHoldsPlacementEntriesOnlyAndOnlyItMarksAPaddingMember() {
        var move = move("e", 0, A, BUBBLE_B);
        assertThrows(IllegalArgumentException.class, () -> moving(0, A, RUN_A, move));
        assertThrows(IllegalArgumentException.class, () -> arriving(0, A, RUN_A, new Arrival("e", 1)));
        assertThrows(IllegalArgumentException.class, () -> releasing(0, A, RUN_A, new Release("e", 1)));
        assertThrows(IllegalArgumentException.class,
                     () -> new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 1), true, List.of(), null, 0, List.of(),
                                     List.of(), 0));
        assertThrows(IllegalArgumentException.class,
                     () -> new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 1), false, seed(), null, 0, List.of(),
                                     List.of(), 0));
    }
}
