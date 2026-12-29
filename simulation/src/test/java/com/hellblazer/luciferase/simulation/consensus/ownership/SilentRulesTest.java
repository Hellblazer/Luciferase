/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Set;

import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/** The rules by which the log evicts a silent node (RDR-025, "Taking over a dead node's entities"). */
@Timeout(60)
class SilentRulesTest {

    private static final long RUN_A = 10, RUN_B = 20, RUN_C = 30;

    private final OwnershipMaps maps = new OwnershipMaps();
    private       long          height;

    @BeforeEach
    void open() {
        apply(A, RUN_A, 0);
        apply(B, RUN_B, 0);
        apply(C, RUN_C, 0);
    }

    private static Batch batch(Digest node, long run, long sequence, Silent... silent) {
        return new Batch(Batch.FORMAT, new BatchId(node, run, sequence), false, List.of(), null, 0, List.of(), List.of(),
                         List.of(), List.of(), List.of(silent), 0);
    }

    private ApplyResult apply(Digest node, long run, long sequence, Silent... silent) {
        return maps.apply(batch(node, run, sequence, silent), ++height);
    }

    private OwnershipMap.NodeRun node(Digest node) {
        return maps.ownership().node(node).orElseThrow();
    }

    @Test
    void theSecondMemberThatCallsANodeSilentEvictsItAndLeads() {
        var silent = new Silent(C, RUN_C, 1);
        assertEquals(List.of(), apply(A, RUN_A, 1, silent).evicted());
        assertEquals(A, node(C).silentBy());
        assertFalse(maps.ownership().isEvicted(C));
        assertTrue(maps.ownership().isCurrent(C, RUN_C));

        assertEquals(List.of(new ApplyResult.Evicted(C, RUN_C, B)), apply(B, RUN_B, 1, silent).evicted());
        assertEquals(B, node(C).evictedBy());
        assertNull(node(C).silentBy());
        assertTrue(maps.ownership().isEvicted(C));
        assertFalse(maps.ownership().isCurrent(C, RUN_C));
        assertTrue(maps.ownership().isClosed(C, RUN_C));

        // A third changes nothing, the leader included.
        assertEquals(List.of(), apply(A, RUN_A, 2, silent).evicted());
        assertEquals(B, node(C).evictedBy());
    }

    @Test
    void oneMemberAloneEvictsNobodyHoweverOftenItAsksAndNotAfterARestart() {
        var silent = new Silent(C, RUN_C, 1);
        apply(A, RUN_A, 1, silent, silent);
        apply(A, RUN_A, 2, silent);
        apply(A, RUN_A + 1, 0);
        apply(A, RUN_A + 1, 1, silent);
        assertFalse(maps.ownership().isEvicted(C));
        // Nor does a node's word about itself count.
        apply(C, RUN_C, 1);
        apply(A, RUN_A + 1, 2, new Silent(C, RUN_C, 2));
        apply(C, RUN_C, 2, new Silent(C, RUN_C, 2), new Silent(C, RUN_C, 3));
        assertFalse(maps.ownership().isEvicted(C));
        assertNull(node(C).silentBy());
    }

    @Test
    void aBeatClearsWhatWasSaidAndAnEntryAboutAnEarlierBeatHasNoEffect() {
        var silent = new Silent(C, RUN_C, 1);
        apply(A, RUN_A, 1, silent);
        apply(C, RUN_C, 1);
        assertNull(node(C).silentBy());
        apply(B, RUN_B, 1, silent);
        assertNull(node(C).silentBy());
        assertFalse(maps.ownership().isEvicted(C));
        // Two members have to mean the same beat.
        apply(B, RUN_B, 2, new Silent(C, RUN_C, 2));
        apply(A, RUN_A, 2, silent);
        assertFalse(maps.ownership().isEvicted(C));
        apply(A, RUN_A, 3, new Silent(C, RUN_C, 2));
        assertTrue(maps.ownership().isEvicted(C));
    }

    @Test
    void aBatchAboveAGapIsABeatAndARepeatedOneIsNot() {
        apply(C, RUN_C, 2);
        assertEquals(2, node(C).beats());
        apply(C, RUN_C, 2);
        assertEquals(2, node(C).beats());
        apply(C, RUN_C, 1);
        assertEquals(3, node(C).beats());
        assertEquals(2, node(C).appliedThrough());
    }

    @Test
    void anEntryAboutAnotherRunOrAnUnknownNodeHasNoEffect() {
        var other = new Silent(C, RUN_C + 1, 1);
        apply(A, RUN_A, 1, other, new Silent(P, 1, 1));
        apply(B, RUN_B, 1, other, new Silent(P, 1, 1));
        assertFalse(maps.ownership().isEvicted(C));
        assertTrue(maps.ownership().node(P).isEmpty());
    }

    @Test
    void anEvictedNodesBatchesHaveNoEffectUntilItOpensANewRun() {
        var silent = new Silent(C, RUN_C, 1);
        apply(A, RUN_A, 1, silent);
        apply(B, RUN_B, 1, silent);
        assertEquals(ApplyResult.Status.CLOSED_RUN, apply(C, RUN_C, 1, new Silent(A, RUN_A, 2)).status());
        assertNull(node(A).silentBy());
        assertEquals(1, node(C).beats());
        assertTrue(maps.ownership().matches(C, SourceRun.of(RUN_C)), "a takeover names the evicted run");

        assertEquals(ApplyResult.Status.APPLIED, apply(C, RUN_C + 1, 0).status());
        assertFalse(maps.ownership().isEvicted(C));
        assertTrue(maps.ownership().isCurrent(C, RUN_C + 1));
        assertTrue(maps.ownership().isClosed(C, RUN_C));
        assertFalse(maps.ownership().matches(C, SourceRun.of(RUN_C)), "what is left of the takeover is skipped");
    }

    @Test
    void aCheckpointKeepsWhatWasSaidAndWhoWasEvicted() {
        apply(A, RUN_A, 1, new Silent(C, RUN_C, 1), new Silent(B, RUN_B, 1));
        apply(B, RUN_B, 1, new Silent(C, RUN_C, 1));
        apply(A, RUN_A, 2, new Silent(B, RUN_B, 2));
        var restored = OwnershipMaps.restore(maps.checkpoint(), height);
        assertEquals(maps, restored);
        assertEquals(B, restored.ownership().node(C).orElseThrow().evictedBy());
        assertEquals(A, restored.ownership().node(B).orElseThrow().silentBy());
        assertTrue(restored.ownership().isClosed(C, RUN_C));
        assertNotEquals(maps, new OwnershipMaps());
        // The next entry has the same effect on both.
        var next = batch(C, RUN_C + 1, 0);
        restored.apply(next, height + 1);
        restored.apply(batch(C, RUN_C + 1, 1, new Silent(B, RUN_B, 2)), height + 2);
        assertTrue(restored.ownership().isEvicted(B));
    }

    @Test
    void anEntryComesBackFromItsBytesAndAnOpeningBatchHoldsNone() {
        var batch = batch(A, RUN_A, 1, new Silent(C, -5, 7), new Silent(B, RUN_B, 1));
        assertEquals(batch, OwnershipCodec.decode(OwnershipCodec.encode(batch)));
        assertThrows(IllegalArgumentException.class, () -> batch(A, RUN_A, 0, new Silent(C, RUN_C, 1)));
        assertThrows(IllegalArgumentException.class, () -> new Silent(C, RUN_C, 0));
    }

    @Test
    void aNodeWithoutItsLeaseRunsNothingUntilItIsBack() {
        var world = World.open();
        world.moveToB("e");
        assertEquals(RunRule.Verdict.RUN, world.b().verdict("e"));
        world.b().leased = false;
        assertEquals(RunRule.Verdict.NO_LEASE, world.b().verdict("e"));
        assertEquals(Set.of(), world.b().running());
        world.b().leased = true;
        assertEquals(Set.of("e"), world.b().running());
    }

    @Test
    void aBeatIsAnEmptyBatchAndASilentEntryIsSaidOnce() {
        var in = new Decider(A, maps);
        assertNull(in.decide(false, List.of()).newBatch(), "nothing to say");
        var beat = in.decide(true, List.of()).newBatch();
        assertEquals(new Batch(Batch.FORMAT, beat.id(), false, List.of(), null, 0, List.of(), List.of(), height), beat);

        var silent = List.of(new Silent(C, RUN_C, 1));
        assertEquals(silent, in.decide(false, silent).newBatch().silent());
        assertNull(in.decide(false, silent).newBatch(), "an undecided batch says it");
    }

    /** The submit rule for a node that holds no entity. */
    private static final class Decider {
        private final Digest        self;
        private final OwnershipMaps maps;
        private       Outbox        outbox;

        Decider(Digest self, OwnershipMaps maps) {
            this.self = self;
            this.maps = maps;
            outbox = new Outbox(RUN_A, 1, maps.applications(), List.of(), List.of(), List.of());
        }

        SubmitRule.Decision decide(boolean beatDue, List<Silent> silent) {
            var decision = LeaseScheduleTest.decide(self, maps, outbox, true, 99, beatDue, silent, Set.of());
            outbox = decision.outbox();
            return decision;
        }
    }
}
