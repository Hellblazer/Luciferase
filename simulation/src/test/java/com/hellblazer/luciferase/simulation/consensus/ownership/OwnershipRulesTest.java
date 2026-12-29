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

    private static Move move(String id, long version, Digest source, Digest target, UUID bubble) {
        return new Move(id, version, source, target, bubble, TestNode.state(1), null);
    }

    private static Batch arriving(long sequence, Digest node, long run, Arrival... arrivals) {
        return new Batch(Batch.FORMAT, new BatchId(node, run, sequence), false, List.of(), null, 0, List.of(),
                         List.of(), List.of(arrivals), List.of(), 0);
    }

    private static Batch releasing(long sequence, Digest node, long run, Release... releases) {
        return new Batch(Batch.FORMAT, new BatchId(node, run, sequence), false, List.of(), null, 0, List.of(),
                         List.of(), List.of(), List.of(releases), 0);
    }

    private static Move operators(String id, long version, Digest source, long run, Digest target, UUID bubble) {
        return new Move(id, version, source, target, bubble, TestNode.state(1), SourceRun.of(run));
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
        var moved = moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B));
        assertEquals(ApplyResult.Status.APPLIED, apply(moved).status());
        assertEquals(ApplyResult.Status.ALREADY_APPLIED, apply(moved).status());
        assertEquals(ApplyResult.Status.ALREADY_APPLIED, apply(opening(A, RUN_A, false, seed(), 0)).status());

        // A batch of a run that has not opened is not recorded: it counts once the run is open.
        var early = moving(1, A, RUN_A + 1, move("f", 0, A, B, BUBBLE_B));
        assertEquals(ApplyResult.Status.NOT_CURRENT_RUN, apply(early).status());
        assertFalse(maps.ownership().isApplied(early.id()));
        apply(opening(A, RUN_A + 1, false, List.of(), 0));
        assertTrue(maps.ownership().isClosed(A, RUN_A));
        assertEquals(ApplyResult.Status.CLOSED_RUN, apply(moving(2, A, RUN_A, move("g", 0, A, B, BUBBLE_B))).status());
        assertEquals(ApplyResult.Status.CLOSED_RUN, apply(opening(A, RUN_A, false, List.of(), 0)).status());
        assertEquals(ApplyResult.Status.APPLIED, apply(early).status());
        assertEquals(B, maps.ownership().owned("f").orElseThrow().owner());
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
        apply(moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B)));
        var entry = maps.ownership().owned("e").orElseThrow();
        assertEquals(new OwnershipMap.Owned(B, BUBBLE_B, 1, A, TestNode.state(1), new OwnershipMap.Wait(A, RUN_A, 1)), entry);
        apply(arriving(9, B, RUN_B, new Arrival("e", 1)));
        apply(moving(1, B, RUN_B, move("e", 1, B, C, BUBBLE_C)));
        entry = maps.ownership().owned("e").orElseThrow();
        assertEquals(C, entry.owner());
        assertEquals(2, entry.version());
        assertEquals(A, entry.creator());
    }

    @Test
    void ruleTwoSkipsAMoveWhoseVersionOwnerTargetOrSourceRunDoesNotHold() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B)));
        apply(arriving(9, B, RUN_B, new Arrival("e", 1)));
        assertEquals(ApplyResult.SkipReason.VERSION, skipped(apply(moving(1, B, RUN_B, move("e", 0, B, C, BUBBLE_C)))));
        assertEquals(ApplyResult.SkipReason.VERSION, skipped(apply(moving(2, B, RUN_B, move("e", 2, B, C, BUBBLE_C)))));
        assertEquals(ApplyResult.SkipReason.NOT_OWNER,
                     skipped(apply(moving(2, A, RUN_A, move("e", 1, A, C, BUBBLE_C)))));
        assertEquals(ApplyResult.SkipReason.TARGET_NOT_HOSTING,
                     skipped(apply(moving(3, B, RUN_B, move("e", 1, B, C, BUBBLE_A)))));
        assertEquals(ApplyResult.SkipReason.TARGET_NOT_HOSTING,
                     skipped(apply(moving(4, B, RUN_B, move("e", 1, B, C, new UUID(9, 9))))));
        var stale = new Move("e", 1, B, C, BUBBLE_C, TestNode.state(1), SourceRun.of(RUN_B + 1));
        assertEquals(ApplyResult.SkipReason.SOURCE_RUN_CHANGED, skipped(apply(moving(1, C, RUN_C, stale))));
        var never = new Move("e", 1, B, C, BUBBLE_C, TestNode.state(1), SourceRun.none());
        assertEquals(ApplyResult.SkipReason.SOURCE_RUN_CHANGED, skipped(apply(moving(2, C, RUN_C, never))));
        assertEquals(1, maps.ownership().version("e"));

        var current = new Move("e", 1, B, C, BUBBLE_C, TestNode.state(1), SourceRun.of(RUN_B));
        assertEquals(1, apply(moving(3, C, RUN_C, current)).moved().size());
    }

    @Test
    void aMoveMakesTheNewOwnerWaitForTheSourceAndAWithdrawalForNobody() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B), move("stays", 0, A, A, BUBBLE_A)));
        assertEquals(new OwnershipMap.Wait(A, RUN_A, 1), awaited("e"));
        assertNull(awaited("stays"));
        assertEquals(Set.of("e"), maps.ownership().waiting());
        assertEquals(Set.of("e"), maps.copy().ownership().waiting());
    }

    @Test
    void anArrivalEndsTheWaitOnTheOwnersWordAndOnlyTheOneItNames() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B)));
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
    void aReleaseEndsTheWaitOnTheWordOfTheNodeThatOwesTheStateOrAnOperators() {
        open();
        for (var id : List.of("own", "ops")) {
            apply(moving(id.equals("own") ? 1 : 2, A, RUN_A, move(id, 0, A, B, BUBBLE_B)));
        }
        assertEquals(ApplyResult.SkipReason.NOT_OWING,
                     skipped(apply(releasing(1, B, RUN_B, new Release("own", 1, null)))), "the owner is not asked");
        assertEquals(ApplyResult.SkipReason.NOT_OWING,
                     skipped(apply(releasing(1, C, RUN_C, new Release("own", 1, null)))));
        assertEquals(ApplyResult.SkipReason.NOT_AWAITED,
                     skipped(apply(releasing(3, A, RUN_A, new Release("own", 2, null)))));
        var own = apply(releasing(4, A, RUN_A, new Release("own", 1, null)));
        assertEquals(List.of(new ApplyResult.Settled("own", B, new OwnershipMap.Wait(A, RUN_A, 1), true)), own.settled());

        assertEquals(ApplyResult.SkipReason.SOURCE_RUN_CHANGED,
                     skipped(apply(releasing(2, C, RUN_C, new Release("ops", 1, SourceRun.of(RUN_A + 1))))));
        assertEquals(new OwnershipMap.Wait(A, RUN_A, 1), awaited("ops"));
        var operators = apply(releasing(3, C, RUN_C, new Release("ops", 1, SourceRun.of(RUN_A))));
        assertTrue(operators.settled().getFirst().released());
        assertTrue(maps.ownership().waiting().isEmpty());
    }

    /**
     * The node that owes the state may not have applied the move, and still run the entity. If its owner could send it
     * on, or back to itself, the next one would run it too.
     */
    @Test
    void anOwnerDoesNotMoveWhatItWaitsForUnlessTheSameBatchSaysThatItHasIt() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B)));
        var waiting = maps.ownership().owned("e").orElseThrow();
        assertEquals(ApplyResult.SkipReason.AWAITED, skipped(apply(moving(1, B, RUN_B, move("e", 1, B, C, BUBBLE_C)))));
        assertEquals(ApplyResult.SkipReason.AWAITED, skipped(apply(moving(2, B, RUN_B, move("e", 1, B, B, BUBBLE_B)))),
                     "a withdrawal too");
        assertEquals(waiting, maps.ownership().owned("e").orElseThrow());

        var both = apply(new Batch(Batch.FORMAT, new BatchId(B, RUN_B, 3), false, List.of(), null, 0,
                                   List.of(move("e", 1, B, C, BUBBLE_C)), List.of(), List.of(new Arrival("e", 1)),
                                   List.of(), 0));
        assertEquals(1, both.settled().size());
        assertEquals(1, both.moved().size());
        assertEquals(new OwnershipMap.Wait(B, RUN_B, 2), awaited("e"));
    }

    @Test
    void anOperatorsMoveHandsTheWaitOnAlsoBackToTheNodeThatOwesTheState() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B)));
        apply(moving(1, C, RUN_C, operators("e", 1, B, RUN_B, C, BUBBLE_C)));
        var entry = maps.ownership().owned("e").orElseThrow();
        assertEquals(C, entry.owner());
        assertEquals(2, entry.version());
        assertEquals(new OwnershipMap.Wait(A, RUN_A, 1), entry.awaited(), "A still owes it, for the move it made");
        apply(moving(1, B, RUN_B, operators("e", 2, C, RUN_C, A, BUBBLE_A)));
        assertEquals(A, maps.ownership().owned("e").orElseThrow().owner());
        assertEquals(new OwnershipMap.Wait(A, RUN_A, 1), awaited("e"));
        assertEquals(ApplyResult.SkipReason.NOT_OWNER, skipped(apply(arriving(2, C, RUN_C, new Arrival("e", 1)))));
        assertEquals(1, apply(arriving(2, A, RUN_A, new Arrival("e", 1))).settled().size());
        // An operator's move of one that nobody waits for makes nobody wait: its source is lost.
        apply(moving(2, B, RUN_B, operators("e", 3, A, RUN_A, C, BUBBLE_C)));
        assertNull(awaited("e"));
    }

    @Test
    void aNewRunOfEitherNodeChangesNoWaitAndARemovalEndsItWithTheEntry() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B)));
        apply(opening(A, RUN_A + 1, false, List.of(), 0));
        apply(opening(B, RUN_B + 1, false, List.of(), 0));
        assertEquals(new OwnershipMap.Wait(A, RUN_A, 1), awaited("e"));
        var result = apply(batch(B, RUN_B + 1, 1, List.of(), List.of(new Removal("e", 1)), 0));
        assertEquals(1, result.removed().size());
        assertTrue(result.settled().isEmpty(), "the wait goes with the entry");
        assertTrue(maps.ownership().waiting().isEmpty());
        assertEquals(ApplyResult.SkipReason.NOT_AWAITED,
                     skipped(apply(releasing(1, A, RUN_A + 1, new Release("e", 1, null)))));
    }

    @Test
    void ruleTwoDoesNotMoveOntoATargetWithThePaddingMark() {
        open();
        apply(opening(B, RUN_B + 1, true, List.of(), 0));
        assertEquals(ApplyResult.SkipReason.TARGET_PADDING,
                     skipped(apply(moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B)))));
        assertTrue(maps.ownership().owned("e").isEmpty());
    }

    @Test
    void ruleTwoReportsAFirstMoveOfAnIdentifierThatAnotherNodeCreated() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, C, BUBBLE_C)));
        var result = apply(moving(1, B, RUN_B, move("e", 0, B, C, BUBBLE_C)));
        assertEquals(List.of(new ApplyResult.Duplicate("e", A, B)), result.duplicates());
        assertEquals(A, maps.ownership().owned("e").orElseThrow().creator());
        // A repeat of an identifier by its creator is not one.
        assertTrue(apply(moving(2, A, RUN_A, move("e", 0, A, C, BUBBLE_C))).duplicates().isEmpty());
    }

    @Test
    void ruleThreeBuriesOnTheOwnersWordOnlyAndATombstoneHasNoOwner() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B)));
        assertEquals(ApplyResult.SkipReason.NOT_OWNER,
                     skipped(apply(batch(A, RUN_A, 2, List.of(), List.of(new Removal("e", 1)), 0))));
        assertEquals(ApplyResult.SkipReason.VERSION,
                     skipped(apply(batch(B, RUN_B, 1, List.of(), List.of(new Removal("e", 0)), 0))));
        assertEquals(ApplyResult.SkipReason.NOT_IN_MAP,
                     skipped(apply(batch(B, RUN_B, 2, List.of(), List.of(new Removal("unmoved", 0)), 0))));
        var at = height + 1;
        var result = apply(batch(B, RUN_B, 3, List.of(), List.of(new Removal("e", 1)), 0));
        assertEquals(List.of(new ApplyResult.Removed("e", B)), result.removed());
        assertEquals(new OwnershipMap.Tombstone(2, A, at), maps.ownership().tombstone("e").orElseThrow());
        assertTrue(maps.ownership().owned("e").isEmpty());
        assertEquals(ApplyResult.SkipReason.REMOVED,
                     skipped(apply(moving(4, B, RUN_B, move("e", 2, B, C, BUBBLE_C)))));
        assertEquals(ApplyResult.SkipReason.REMOVED,
                     skipped(apply(batch(B, RUN_B, 5, List.of(), List.of(new Removal("e", 2)), 0))));
    }

    @Test
    void ruleFourRecordsBatchesBeyondAGapUntilItCloses() {
        open();
        var second = moving(2, A, RUN_A, move("f", 0, A, B, BUBBLE_B));
        apply(second);
        assertTrue(maps.ownership().isApplied(second.id()));
        var run = maps.ownership().node(A).orElseThrow();
        assertEquals(0, run.appliedThrough());
        assertEquals(1, run.above().size());
        assertEquals(ApplyResult.Status.ALREADY_APPLIED, apply(second).status());
        apply(moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B)));
        run = maps.ownership().node(A).orElseThrow();
        assertEquals(2, run.appliedThrough());
        assertTrue(run.above().isEmpty());
    }

    @Test
    void ruleFiveDropsATombstoneOnlyOnceTheCreatorsRunIsPastItsHeightWithoutAGap() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B)));
        var removedAt = height + 1;
        apply(batch(B, RUN_B, 1, List.of(), List.of(new Removal("e", 1)), 0));
        // The owner's batches say nothing about what the creator may still have queued.
        apply(batch(B, RUN_B, 2, List.of(), List.of(), removedAt + 5));
        apply(batch(C, RUN_C, 1, List.of(), List.of(), removedAt + 5));
        apply(batch(A, RUN_A, 2, List.of(), List.of(), removedAt - 1));
        assertTrue(maps.ownership().tombstone("e").isPresent(), "seen below the height");
        apply(batch(A, RUN_A, 4, List.of(), List.of(), removedAt));
        assertTrue(maps.ownership().tombstone("e").isPresent(), "batch 3 of the creator is not applied");
        var result = apply(batch(A, RUN_A, 3, List.of(), List.of(), removedAt - 1));
        assertEquals(List.of("e"), result.dropped());
        assertTrue(maps.ownership().tombstone("e").isEmpty());
        assertTrue(maps.ownership().highestTombstone(A).isEmpty());
    }

    @Test
    void ruleFiveCountsANewRunsOpeningBatch() {
        open();
        apply(moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B)));
        var removedAt = height + 1;
        apply(batch(B, RUN_B, 1, List.of(), List.of(new Removal("e", 1)), 0));
        var result = apply(opening(A, RUN_A + 1, false, List.of(), removedAt));
        assertEquals(List.of("e"), result.dropped());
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
    void aReassignmentsEntryStandsOnlyWhileTheLostNodeAndTheReceiverAreAsItSays() {
        open();
        var change = new PlacementEntry.Change(B, SourceRun.of(RUN_B));
        var onto = new PlacementEntry(BUBBLE_B, cell(2), C, change);
        java.util.function.BiFunction<Long, PlacementEntry, ApplyResult> by = (sequence, entry) -> apply(
        new Batch(Batch.FORMAT, new BatchId(A, RUN_A, sequence), false, List.of(entry), null, 0, List.of(), List.of(),
                  0));
        var otherRun = new PlacementEntry(BUBBLE_B, cell(2), C,
                                          new PlacementEntry.Change(B, SourceRun.of(RUN_B + 1)));
        assertEquals(List.of(otherRun), by.apply(1L, otherRun).placementSkipped(), "run changed");
        var notThere = new PlacementEntry(BUBBLE_A, cell(1), C, change);
        assertEquals(List.of(notThere), by.apply(2L, notThere).placementSkipped(), "not placed on the lost node");
        var toPadding = new PlacementEntry(BUBBLE_B, cell(2), P, change);
        assertEquals(List.of(toPadding), by.apply(3L, toPadding).placementSkipped(), "receiver is padding");
        var toStranger = new PlacementEntry(BUBBLE_B, cell(2), World.digest("stranger"), change);
        assertEquals(List.of(toStranger), by.apply(4L, toStranger).placementSkipped(), "receiver has no run");
        assertEquals(B, maps.placement().get(BUBBLE_B).orElseThrow().node());
        assertEquals(List.of(onto), by.apply(5L, onto).placed());
        assertEquals(new PlacementEntry(BUBBLE_B, cell(2), C), maps.placement().get(BUBBLE_B).orElseThrow());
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
        var batch = moving(1, A, RUN_A, move("e", 0, A, B, BUBBLE_B));
        var next = new Batch(Batch.FORMAT + 1, batch.id(), false, List.of(), null, 0, batch.moves(), List.of(), 0);
        assertThrows(UnknownBatchFormatException.class, () -> maps.apply(next, 9));
        assertArrayEquals(before, maps.checkpoint());
    }

    @Test
    void aBatchZeroHoldsPlacementEntriesOnlyAndOnlyItMarksAPaddingMember() {
        var move = move("e", 0, A, B, BUBBLE_B);
        assertThrows(IllegalArgumentException.class, () -> moving(0, A, RUN_A, move));
        assertThrows(IllegalArgumentException.class, () -> arriving(0, A, RUN_A, new Arrival("e", 1)));
        assertThrows(IllegalArgumentException.class, () -> releasing(0, A, RUN_A, new Release("e", 1, null)));
        assertThrows(IllegalArgumentException.class,
                     () -> new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 1), true, List.of(), null, 0, List.of(),
                                     List.of(), 0));
        assertThrows(IllegalArgumentException.class,
                     () -> new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 1), false, seed(), null, 0, List.of(),
                                     List.of(), 0));
        var change = new PlacementEntry(BUBBLE_B, cell(2), C, new PlacementEntry.Change(B, SourceRun.of(1)));
        assertThrows(IllegalArgumentException.class, () -> opening(A, RUN_A, false, List.of(change), 0));
    }
}
