/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static com.hellblazer.luciferase.simulation.consensus.ownership.ApplyResult.RegionSkipReason.*;
import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The rules by which regions change hands (RDR-025, "Moving a region" and "When a machine dies"), one at a time. The
 * same rules are modelled in formal/ownership. A hosts regions A1 and A2, B hosts B1, C hosts C1; P is a padding member.
 */
class RegionRulesTest {

    private static final long RUN_A = 10, RUN_B = 20, RUN_C = 30, RUN_P = 40;
    private static final UUID A1 = new UUID(0, 1), A2 = new UUID(0, 2), B1 = new UUID(0, 3), C1 = new UUID(0, 4);

    private final OwnershipMaps maps = new OwnershipMaps();
    private long height;
    private long sequence;

    @BeforeEach
    void open() {
        var seed = List.of(new PlacementEntry(A1, cell(1), A), new PlacementEntry(A2, cell(2), A),
                           new PlacementEntry(B1, cell(3), B), new PlacementEntry(C1, cell(4), C));
        open(A, RUN_A, false, seed);
        open(B, RUN_B, false, List.of());
        open(C, RUN_C, false, List.of());
        open(P, RUN_P, true, List.of());
    }

    private void open(Digest node, long run, boolean padding, List<PlacementEntry> seed) {
        apply(new Batch(Batch.FORMAT, new BatchId(node, run, 0), padding, seed, null, 0, List.of(), List.of(), 0));
    }

    private ApplyResult apply(Batch batch) {
        // Each batch comes back from its bytes, as it would from the log.
        var result = maps.apply(OwnershipCodec.decode(OwnershipCodec.encode(batch)), ++height);
        var restored = OwnershipMaps.restore(maps.checkpoint(), height);
        assertArrayEquals(maps.checkpoint(), restored.checkpoint(), "a checkpoint holds all of the maps");
        assertArrayEquals(maps.checkpoint(), maps.copy().checkpoint(), "and so does a copy");
        return result;
    }

    private ApplyResult say(Digest node, long run, RegionItems items) {
        return apply(new Batch(Batch.FORMAT, new BatchId(node, run, ++sequence), false, List.of(), null, 0, List.of(),
                               List.of(), List.of(), List.of(), List.of(), items, 0));
    }

    private ApplyResult give(Digest node, long run, Digest target, List<RegionMove.Given> regions,
                             Correction... corrections) {
        return say(node, run, new RegionItems(null, List.of(), new RegionMove(target, regions, List.of(corrections)),
                                              List.of()));
    }

    private ApplyResult arrived(Digest node, long run, UUID region, long epoch) {
        return say(node, run, new RegionItems(null, List.of(new RegionArrival(region, epoch)), null, List.of()));
    }

    private void confirm(Digest node, long run, long tick, long at) {
        say(node, run, new RegionItems(new BackupName(tick, at), List.of(), null, List.of()));
    }

    private ApplyResult take(Digest leader, long run, Takeover takeover) {
        return say(leader, run, new RegionItems(null, List.of(), null, List.of(takeover)));
    }

    private ApplyResult move(String id, long version, Digest source, long run, UUID from, UUID to) {
        return apply(new Batch(Batch.FORMAT, new BatchId(source, run, ++sequence), false, List.of(), null, 0,
                               List.of(new Move(id, version, from, hosting(from).epoch(), to, TestNode.state(1))),
                               List.of(), 0));
    }

    private void moveAndArrive(String id, long version, Digest source, long run, Digest target, long targetRun,
                               UUID region) {
        assertEquals(1, move(id, version, source, run, source.equals(B) ? B1 : A1, region).moved().size());
        apply(new Batch(Batch.FORMAT, new BatchId(target, targetRun, ++sequence), false, List.of(), null, 0, List.of(),
                        List.of(), List.of(new Arrival(id, version + 1)), List.of(), 0));
        assertTrue(maps.ownership().awaited(id).isEmpty());
    }

    private void evict(Digest node, long run) {
        long beats = maps.ownership().node(node).orElseThrow().beats();
        for (var by : List.of(new BatchId(B, RUN_B, ++sequence), new BatchId(C, RUN_C, ++sequence))) {
            apply(new Batch(Batch.FORMAT, by, false, List.of(), null, 0, List.of(), List.of(), List.of(), List.of(),
                            List.of(new Silent(node, run, beats)), 0));
        }
        assertTrue(maps.ownership().isEvicted(node));
    }

    private static RegionMove.Given given(UUID region, long epoch) {
        return new RegionMove.Given(region, epoch);
    }

    private static Takeover.Taken to(UUID region, Digest target, boolean arrived) {
        return new Takeover.Taken(region, target, arrived);
    }

    private static Takeover takeover(BackupName backup, Takeover.Taken... regions) {
        return new Takeover(A, RUN_A, backup, List.of(regions), List.of(), List.of());
    }

    private Digest host(UUID region) {
        return maps.placement().get(region).orElseThrow().node();
    }

    private Hosting hosting(UUID region) {
        return maps.placement().hosting(region).orElseThrow();
    }

    private OwnershipMap.Owned owned(String id) {
        return maps.ownership().owned(id).orElseThrow();
    }

    private void assertSkipped(ApplyResult.RegionSkipReason reason, ApplyResult result) {
        assertEquals(List.of(reason), result.regionsSkipped().stream().map(s -> s.reason()).toList());
        assertEquals(List.of(), result.regions());
    }

    @Test
    void aSeededRegionBelongsToTheFirstRunOfItsNode() {
        assertEquals(new Hosting(SourceRun.of(RUN_A), 1, null), hosting(A1));
        assertEquals(new Hosting(SourceRun.of(RUN_B), 1, null), hosting(B1), "B opened after the seed");
        open(B, RUN_B + 1, false, List.of());
        assertEquals(SourceRun.of(RUN_B), hosting(B1).run(), "the next run has to take it over");
    }

    @Test
    void aRegionTakesItsEntitiesAlong() {
        moveAndArrive("in1", 0, B, RUN_B, A, RUN_A, A1);
        moveAndArrive("in2", 0, B, RUN_B, A, RUN_A, A2);
        var result = give(A, RUN_A, C, List.of(given(A1, 1)));
        assertEquals(List.of(), result.regionsSkipped());
        assertTrue(result.regions().getFirst().moved());
        assertEquals(C, host(A1));
        assertEquals(new Hosting(SourceRun.of(RUN_C), 2, new Hosting.Wait(A, RUN_A, 1, height, false, null)),
                     hosting(A1));
        assertEquals(C, owned("in1").owner());
        assertEquals(1, owned("in1").version(), "a region move is no move of the entity");
        assertEquals(A, owned("in2").owner());
        assertEquals(A, host(A2));
    }

    @Test
    void aCorrectionPutsAnEntityWhereItIs() {
        moveAndArrive("out", 0, B, RUN_B, A, RUN_A, A1);
        moveAndArrive("in", 0, B, RUN_B, A, RUN_A, A2);
        give(A, RUN_A, C, List.of(given(A1, 1)), new Correction("out", 1, A2), new Correction("in", 1, A1));
        assertEquals(A2, owned("out").bubble());
        assertEquals(A, owned("out").owner());
        assertEquals(A1, owned("in").bubble());
        assertEquals(C, owned("in").owner());
    }

    @Test
    void aRegionMoveCountsAsAWholeOrNotAtAll() {
        moveAndArrive("e", 0, B, RUN_B, A, RUN_A, A1);
        var before = List.copyOf(maps.placement().entries());
        assertSkipped(NOT_HOST, give(A, RUN_A, C, List.of(given(A1, 1), given(A2, 2))));
        assertSkipped(NOT_HOST, give(A, RUN_A, C, List.of(given(A1, 1), given(B1, 1))));
        assertSkipped(CORRECTION, give(A, RUN_A, C, List.of(given(A1, 1)), new Correction("e", 2, A2)));
        assertSkipped(CORRECTION, give(A, RUN_A, C, List.of(given(A1, 1)), new Correction("e", 1, B1)));
        assertSkipped(CORRECTION, give(A, RUN_A, C, List.of(given(A1, 1)), new Correction("none", 1, A2)));
        assertSkipped(TARGET_NOT_OPEN, give(A, RUN_A, P, List.of(given(A1, 1))));
        assertEquals(before, List.copyOf(maps.placement().entries()));
        assertEquals(A1, owned("e").bubble());
    }

    @Test
    void aRegionGoesOnOnlyWithItsStateAndNeverByAnOldEntry() {
        give(A, RUN_A, C, List.of(given(A1, 1)));
        assertSkipped(NOT_HOST, give(A, RUN_A, B, List.of(given(A1, 1))));
        assertSkipped(AWAITED, give(C, RUN_C, B, List.of(given(A1, 2))));
        assertSkipped(NOT_HOST, arrived(C, RUN_C, A1, 1));
        assertSkipped(NOT_HOST, arrived(B, RUN_B, A1, 2));
        var result = arrived(C, RUN_C, A1, 2);
        assertFalse(result.regions().getFirst().moved());
        assertNull(hosting(A1).awaited());
        assertSkipped(NOT_AWAITED, arrived(C, RUN_C, A1, 2));
        give(C, RUN_C, A, List.of(given(A1, 2)));
        arrived(A, RUN_A, A1, 3);
        assertSkipped(NOT_HOST, give(A, RUN_A, B, List.of(given(A1, 1))));
        assertEquals(A, host(A1));
    }

    @Test
    void theSurvivorsShareTheRegionsOfADeadNode() {
        moveAndArrive("e", 0, B, RUN_B, A, RUN_A, A1);
        moveAndArrive("f", 0, B, RUN_B, A, RUN_A, A1);
        confirm(A, RUN_A, 5, 3);
        assertSkipped(RUN_OPEN, take(B, RUN_B, takeover(new BackupName(5, 3), to(A1, B, true), to(A2, C, true))));
        evict(A, RUN_A);
        var backup = new BackupName(6, 4);
        var result = take(B, RUN_B, new Takeover(A, RUN_A, backup, List.of(to(A1, B, true), to(A2, C, true)),
                                                 List.of(new Correction("f", 1, A2), new Correction("e", 9, A2)),
                                                 List.of()));
        assertEquals(List.of(CORRECTION), result.regionsSkipped().stream().map(s -> s.reason()).toList(),
                     "the backup has another version of e than the map");
        assertEquals(new Hosting(SourceRun.of(RUN_B), 2, new Hosting.Wait(A, RUN_A, 1, 4, true, backup)), hosting(A1));
        assertEquals(new Hosting(SourceRun.of(RUN_C), 2, new Hosting.Wait(A, RUN_A, 1, 4, true, backup)), hosting(A2));
        assertEquals(B, owned("e").owner());
        assertEquals(A2, owned("f").bubble(), "it was in A2 in the backup");
        assertEquals(C, owned("f").owner());
        assertSkipped(OTHER_REGIONS, take(C, RUN_C, takeover(backup)));
    }

    @Test
    void aTakeoverNamesEveryRegionOfTheRunAndNoOldBackup() {
        confirm(A, RUN_A, 5, 3);
        confirm(A, RUN_A, 4, 2); // out of order: the newer one still counts
        evict(A, RUN_A);
        assertSkipped(OTHER_REGIONS, take(B, RUN_B, takeover(new BackupName(5, 3), to(A1, B, true))));
        assertSkipped(OTHER_REGIONS, take(B, RUN_B, takeover(new BackupName(5, 3), to(A1, B, true), to(A2, B, true),
                                                             to(C1, B, true))));
        assertSkipped(OLD_BACKUP, take(B, RUN_B, takeover(new BackupName(4, 2), to(A1, B, true), to(A2, B, true))));
        assertEquals(2, take(B, RUN_B, takeover(new BackupName(5, 3), to(A1, B, true), to(A2, B, true))).regions()
                                                                                                        .size());
    }

    @Test
    void withoutABackupTheNewHostsGoOnFromTheMaps() {
        confirm(A, RUN_A, 5, 3);
        evict(A, RUN_A);
        take(B, RUN_B, takeover(null, to(A1, B, false), to(A2, P, false)));
        assertEquals(new Hosting.Wait(A, RUN_A, 1, height, true, null), hosting(A1).awaited());
        assertEquals(B, host(A2), "the leader takes what the receiver named cannot");
    }

    @Test
    void aWaitForAThirdNodeGoesOnUnlessTheBackupShowsTheState() {
        give(B, RUN_B, A, List.of(given(B1, 1)));
        long moved = height;
        give(C, RUN_C, A, List.of(given(C1, 1)));
        evict(A, RUN_A);
        var backup = new BackupName(7, height - 1);
        take(B, RUN_B, takeover(backup, to(A1, B, true), to(A2, B, true), to(B1, C, false), to(C1, B, true)));
        assertEquals(new Hosting(SourceRun.of(RUN_C), 3, new Hosting.Wait(B, RUN_B, 1, moved, false, null)),
                     hosting(B1));
        assertEquals(new Hosting.Wait(A, RUN_A, 2, backup.height(), true, backup), hosting(C1).awaited());
    }

    @Test
    void aStateThatTheDeadNodeOwedComesFromItsBackup() {
        give(A, RUN_A, C, List.of(given(A1, 1)));
        long moved = height;
        move("e", 0, A, RUN_A, A2, B1);
        move("f", 0, A, RUN_A, A2, B1);
        evict(A, RUN_A);
        var backup = new BackupName(7, height - 1);
        var result = take(B, RUN_B, new Takeover(A, RUN_A, backup, List.of(to(A2, B, true)), List.of(),
                                                 List.of(new Takeover.Owed("e", 1, TestNode.state(8)))));
        assertEquals(new Hosting(SourceRun.of(RUN_C), 2, new Hosting.Wait(A, RUN_A, 1, moved, true, backup)),
                     hosting(A1), "C keeps the region, and has its state from the backup");
        assertEquals(TestNode.state(8), owned("e").state());
        assertEquals(TestNode.state(1), owned("f").state(), "the backup does not have it: the snapshot serves");
        assertEquals(2, result.settled().size());
        assertTrue(maps.ownership().waiting().isEmpty());
    }

    @Test
    void aBackupIsNamedUntilEveryNewHostHasTheState() {
        confirm(A, RUN_A, 5, 3);
        evict(A, RUN_A);
        var backup = new BackupName(5, 3);
        take(B, RUN_B, takeover(backup, to(A1, B, true), to(A2, C, true)));
        assertTrue(maps.names(A, RUN_A));
        arrived(B, RUN_B, A1, 2);
        assertTrue(maps.names(A, RUN_A));
        assertEquals(backup, maps.ownership().confirmed(A, RUN_A).orElseThrow());
        arrived(C, RUN_C, A2, 2);
        assertFalse(maps.names(A, RUN_A));
        assertTrue(maps.ownership().confirmed(A, RUN_A).isEmpty());
    }

    @Test
    void ifANewHostDiesTooTheNextOneStartsFromTheSameBackup() {
        evict(A, RUN_A);
        var backup = new BackupName(5, 3);
        take(B, RUN_B, takeover(backup, to(A1, C, true), to(A2, B, true)));
        var wait = hosting(A1).awaited();
        open(C, RUN_C + 1, false, List.of());
        take(B, RUN_B, new Takeover(C, RUN_C, new BackupName(9, height), List.of(to(A1, B, false), to(C1, B, true)),
                                    List.of(), List.of()));
        assertEquals(new Hosting(SourceRun.of(RUN_B), 3, wait), hosting(A1));
        assertTrue(maps.names(A, RUN_A));
    }

    @Test
    void aNodeThatComesBackTakesOverItsOwnRegionsRunByRun() {
        moveAndArrive("e", 0, B, RUN_B, A, RUN_A, A1);
        confirm(A, RUN_A, 5, 3);
        open(A, RUN_A + 1, false, List.of());
        // It dies again before it has them back: the regions are still those of the first run.
        open(A, RUN_A + 2, false, List.of());
        assertSkipped(OTHER_REGIONS, take(A, RUN_A + 2, new Takeover(A, RUN_A + 1, new BackupName(9, 9), List.of(),
                                                                     List.of(), List.of())));
        var backup = new BackupName(5, 3);
        take(A, RUN_A + 2, takeover(backup, to(A1, A, true), to(A2, A, true)));
        assertEquals(new Hosting(SourceRun.of(RUN_A + 2), 2, new Hosting.Wait(A, RUN_A, 1, 3, true, backup)),
                     hosting(A1));
        assertEquals(A, owned("e").owner());
    }

    /**
     * Flocks fly into the regions of a node that has died with no entity of its own, before it is evicted and after. The
     * regions change hands all the same, and what waited for it goes to the new host, from the nodes that still hold it.
     */
    @Test
    void whatWaitsForADeadNodeThatHeldNoEntityGoesToTheNewHost() {
        var atB = new HandoverStates(B);
        var atC = new HandoverStates(C);
        var outboxB = Outbox.start(RUN_B);
        atB.applied(new BatchId(B, RUN_B, 0), opened(), outboxB, id -> null);
        moveInto(atB, outboxB, "before");
        evict(A, RUN_A);
        moveInto(atB, outboxB, "after");
        assertEquals(List.of(A, A), atB.toSend(maps).stream().map(HandoverStates.Send::target).toList());

        assertEquals(List.of(), take(C, RUN_C, takeover(null, to(A1, C, false), to(A2, B, false))).regionsSkipped());
        assertEquals(C, host(A1));
        for (var id : List.of("before", "after")) {
            assertEquals(C, owned(id).owner());
            assertEquals(new OwnershipMap.Wait(B, RUN_B, 1), owned(id).awaited(), "B still owes it");
        }
        var sends = atB.toSend(maps);
        assertEquals(List.of(C, C), sends.stream().map(HandoverStates.Send::target).toList());
        sends.forEach(send -> assertTrue(atC.receive(B, send.message(), maps)));
        assertEquals(List.of("after", "before"), atC.takeUp(maps).stream().map(HandoverState::entityId).toList());
    }

    /** A flock flies on while its target changes hands: the move names the region, so it goes to the new host. */
    @Test
    void aMoveDecidedAfterTheTakeoverOfItsTargetGoesToTheNewHost() {
        evict(A, RUN_A);
        take(B, RUN_B, takeover(null, to(A1, C, false), to(A2, B, false)));
        var result = move("e", 0, B, RUN_B, B1, A1);
        assertEquals(List.of(), result.skipped());
        assertEquals(C, owned("e").owner());
        assertEquals(new OwnershipMap.Wait(B, RUN_B, 1), owned("e").awaited());
        assertNull(move("f", 0, B, RUN_B, B1, A2).moved().getFirst().now().awaited(), "B has the region itself now");
    }

    @Test
    void anOldHostCannotMoveOrRemoveWhatWentWithItsRegion() {
        moveAndArrive("e", 0, B, RUN_B, A, RUN_A, A1);
        give(A, RUN_A, C, List.of(given(A1, 1)));
        arrived(C, RUN_C, A1, 2);
        give(C, RUN_C, A, List.of(given(A1, 2)));
        for (long epoch : new long[] { 1, 2 }) {
            var batch = new Batch(Batch.FORMAT, new BatchId(A, RUN_A, ++sequence), false, List.of(), null, 0,
                                  List.of(new Move("e", 1, A1, epoch, C1, TestNode.state(1)),
                                          new Move("new", 0, A1, epoch, C1, TestNode.state(1))),
                                  List.of(new Removal("e", 1, A1, epoch)), 0);
            assertEquals(List.of(ApplyResult.SkipReason.NOT_HOST, ApplyResult.SkipReason.NOT_HOST,
                                 ApplyResult.SkipReason.NOT_HOST),
                         apply(batch).skipped().stream().map(ApplyResult.Skipped::reason).toList());
        }
        assertEquals(A, owned("e").owner());
    }

    @Test
    void anOperatorsEntryEvictsAtOnceWhateverTheBeatsSay() {
        var result = apply(new Batch(Batch.FORMAT, new BatchId(C, RUN_C, ++sequence), false, List.of(), null, 0,
                                     List.of(), List.of(), List.of(), List.of(),
                                     List.of(new Silent(A, RUN_A, 99, true)), 0));
        assertEquals(List.of(new ApplyResult.Evicted(A, RUN_A, C)), result.evicted());
        assertTrue(maps.ownership().isEvicted(A));
        assertTrue(apply(new Batch(Batch.FORMAT, new BatchId(C, RUN_C, ++sequence), false, List.of(), null, 0,
                                   List.of(), List.of(), List.of(), List.of(),
                                   List.of(new Silent(B, RUN_B + 1, 1, true)), 0)).evicted().isEmpty(), "another run");
        assertFalse(maps.ownership().isEvicted(B));
    }

    private static ApplyResult opened() {
        return ApplyResult.ignored(ApplyResult.Status.APPLIED);
    }

    private void moveInto(HandoverStates source, Outbox outbox, String id) {
        var result = move(id, 0, B, RUN_B, B1, A1);
        assertEquals(1, result.moved().size());
        source.applied(new BatchId(B, RUN_B, sequence), result, outbox, e -> TestNode.state(2));
    }
}
