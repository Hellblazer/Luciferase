/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.ownership.proto.BackupRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.Checkpoint;
import com.hellblazer.luciferase.lucien.ownership.proto.HostingRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.KeeperRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.OwnedRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.PlacementRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.RegionWaitRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.TombstoneRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.hellblazer.luciferase.simulation.consensus.ownership.ApplyResult.RegionSkipReason.*;
import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The rules of the log of a direct world (RDR-027, "Direct handover"): which confirmation of a backup the maps take,
 * when a region's wait ends, and what a region can be started from. Takeover, stop and restart are in
 * {@link DirectTakeoverRulesTest}. A hosts regions A1 and A2, B hosts B1, C hosts C1; D joins where a test needs a fourth member; P is a
 * padding member. Every batch goes through its bytes, and after each the maps are restored from a checkpoint and
 * copied, and both have to hold all of them.
 */
@Timeout(60)
class DirectRulesTest {

    private static final long   RUN_A = 10, RUN_B = 20, RUN_C = 30, RUN_D = 50, RUN_P = 40;
    private static final Digest D = World.digest("D");
    private static final UUID   A1 = new UUID(0, 1), A2 = new UUID(0, 2), B1 = new UUID(0, 3), C1 = new UUID(0, 4);
    private static final UUID   WORLD = new UUID(0x5eed, 1), OTHER_WORLD = new UUID(0x5eed, 2);

    private final OwnershipMaps maps = new OwnershipMaps(WorldKind.DIRECT);
    private       long          height;
    private       long          sequence;

    // The world.

    private static List<PlacementEntry> regions() {
        return List.of(new PlacementEntry(A1, cell(1), A), new PlacementEntry(A2, cell(2), A),
                       new PlacementEntry(B1, cell(3), B), new PlacementEntry(C1, cell(4), C));
    }

    /** A seeds and opens first, then the others that are named, each in its first run. */
    private void start(Digest... others) {
        open(A, RUN_A, false, regions());
        for (var node : others) {
            open(node, firstRun(node), node.equals(P), List.of());
        }
    }

    private static long firstRun(Digest node) {
        return node.equals(B) ? RUN_B : node.equals(C) ? RUN_C : node.equals(D) ? RUN_D : RUN_P;
    }

    private static Batch opening(Digest node, long run, boolean padding, List<PlacementEntry> seed) {
        return opening(node, run, padding, seed, null, seed.isEmpty() ? null : WORLD);
    }

    private static Batch opening(Digest node, long run, boolean padding, List<PlacementEntry> seed, Digest loads,
                                 UUID world) {
        return new Batch(Batch.DIRECT_FORMAT, new BatchId(node, run, 0), padding, seed, loads, null, 0, List.of(),
                         List.of(), List.of(), List.of(), List.of(), RegionItems.NONE, Batch.Mark.NONE, 0, world);
    }

    private ApplyResult open(Digest node, long run, boolean padding, List<PlacementEntry> seed) {
        return apply(opening(node, run, padding, seed));
    }

    private ApplyResult apply(Batch batch) {
        var result = maps.apply(OwnershipCodec.decode(OwnershipCodec.encode(batch), WorldKind.DIRECT), ++height);
        var restored = OwnershipMaps.restore(maps.checkpoint(), height, WorldKind.DIRECT);
        assertArrayEquals(maps.checkpoint(), restored.checkpoint(), "a checkpoint holds all of the maps");
        assertArrayEquals(maps.checkpoint(), maps.copy().checkpoint(), "and so does a copy");
        assertEquals(maps.bases(), restored.bases());
        assertEquals(maps.world(), restored.world());
        return result;
    }

    private Batch batch(Digest node, long run, RegionItems items, Silent... silent) {
        return new Batch(Batch.DIRECT_FORMAT, new BatchId(node, run, ++sequence), false, List.of(), null, 0, List.of(),
                         List.of(), List.of(), List.of(), List.of(silent), items, 0);
    }

    private ApplyResult say(Digest node, long run, RegionItems items) {
        return apply(batch(node, run, items));
    }

    private static Keepers keptBy(Digest keeper, long run) {
        return new Keepers(Map.of(keeper, run));
    }

    private static Keepers keptBy(Digest one, long runOfOne, Digest other, long runOfOther) {
        return new Keepers(Map.of(one, runOfOne, other, runOfOther));
    }

    private static RegionItems confirming(long tick, Keepers keepers, RegionArrival... arrivals) {
        return new RegionItems(new BackupName(tick, 1), keepers, List.of(arrivals), null, List.of());
    }

    private static RegionItems arriving(RegionArrival... arrivals) {
        return new RegionItems(null, Keepers.NONE, List.of(arrivals), null, List.of());
    }

    private ApplyResult confirm(Digest node, long run, long tick, Keepers keepers) {
        return say(node, run, confirming(tick, keepers));
    }

    private ApplyResult arrive(Digest node, long run, UUID region, long tick) {
        return say(node, run, arriving(new RegionArrival(region, hosting(region).epoch(), tick)));
    }

    /** A beat of the node, from which on its silent entry counts. */
    private void evict(Digest node, long run, Digest first, long firstRun, Digest second, long secondRun) {
        var silent = new Silent(node, run, maps.ownership().node(node).orElseThrow().beats());
        apply(batch(first, firstRun, RegionItems.NONE, silent));
        apply(batch(second, secondRun, RegionItems.NONE, silent));
        assertTrue(maps.ownership().isEvicted(node));
    }

    private Hosting hosting(UUID region) {
        return maps.placement().hosting(region).orElseThrow();
    }

    private static Base base(Digest node, long run, long tick, long epoch, Keepers keepers) {
        return new Base(new BaseName(node, run, new BackupName(tick, 1)), epoch, keepers);
    }

    private static void assertTaken(ApplyResult result) {
        assertEquals(ApplyResult.Status.APPLIED, result.status());
        assertEquals(List.of(), result.regionsSkipped());
    }

    private static void assertSkipped(ApplyResult result, ApplyResult.RegionSkipReason... reasons) {
        assertEquals(ApplyResult.Status.APPLIED, result.status(), "a refused item does not refuse the batch");
        assertEquals(List.of(reasons), result.regionsSkipped().stream().map(ApplyResult.RegionSkipped::reason).toList());
    }

    private void assertConfirmed(Digest node, long run, long tick, Keepers keepers) {
        var confirmation = maps.ownership().confirmation(node, run);
        assertEquals(new Confirmation(new BackupName(tick, 1), keepers), confirmation.orElse(null));
    }

    private void assertNothingConfirmed(Digest node, long run) {
        assertEquals(java.util.Optional.empty(), maps.ownership().confirmation(node, run));
    }

    // One world, one way.

    @Test
    void aMapOfOneKindRefusesABatchAndACheckpointOfTheOther() {
        var logged = new OwnershipMaps();
        assertEquals(WorldKind.LOGGED, logged.kind());
        assertEquals(WorldKind.DIRECT, maps.kind());

        var directOpening = opening(A, RUN_A, false, regions());
        var refused = assertThrows(UnknownBatchFormatException.class, () -> logged.apply(directOpening, 1));
        assertEquals(Batch.DIRECT_FORMAT, refused.format());
        var loggedOpening = new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 0), false, regions(), null, 0, List.of(),
                                      List.of(), 0);
        refused = assertThrows(UnknownBatchFormatException.class, () -> maps.apply(loggedOpening, 1));
        assertEquals(Batch.FORMAT, refused.format());
        assertFalse(maps.placement().isSeeded());
        assertFalse(logged.placement().isSeeded());

        start(B, C);
        logged.apply(loggedOpening, 1);
        assertThrows(UnknownBatchFormatException.class, () -> OwnershipMaps.restore(maps.checkpoint(), height));
        assertThrows(UnknownBatchFormatException.class,
                     () -> OwnershipMaps.restore(logged.checkpoint(), 1, WorldKind.DIRECT));
        assertThrows(UnknownBatchFormatException.class,
                     () -> OwnershipCodec.decode(OwnershipCodec.encode(directOpening)));
        assertThrows(UnknownBatchFormatException.class,
                     () -> OwnershipCodec.decode(OwnershipCodec.encode(loggedOpening), WorldKind.DIRECT));
        assertNotEquals(new OwnershipMaps(), new OwnershipMaps(WorldKind.DIRECT));
    }

    // The seed.

    @Test
    void aSeededRegionWaitsForItsFirstBackupAndHasNoBase() {
        start(B, C);
        for (var region : List.of(A1, A2, B1, C1)) {
            assertTrue(hosting(region).awaited().isNoBackupYet(), region.toString());
        }
        assertEquals(SourceRun.of(RUN_B), hosting(B1).run(), "B opened after the seed and got its region");
        assertTrue(hosting(B1).awaited().isNoBackupYet());
        assertEquals(Map.of(), maps.bases());
        assertEquals(List.of(), maps.placement().awaitedFrom(A, RUN_A), "such a wait is for nobody");

        // A confirmation alone is no arrival: the wait goes on, and there is still nothing to start a region from.
        assertTaken(confirm(A, RUN_A, 1, keptBy(B, RUN_B, C, RUN_C)));
        assertTrue(hosting(A1).awaited().isNoBackupYet());
        assertEquals(java.util.Optional.empty(), maps.base(A1));
        assertEquals(Map.of(), maps.bases());
    }

    /**
     * The name by which a message of another load is to be refused: a random UUID that the seed carries, so that two
     * loads of one world differ (RDR-027, "Saves and recovery"). It is a field of the maps and the checkpoint.
     */
    @Test
    void theWorldIsNamedByTheUuidInItsSeed() {
        assertEquals(java.util.Optional.empty(), maps.world());
        start(B, C);
        var world = java.util.Optional.of(WORLD);
        assertEquals(world, maps.world());
        apply(opening(B, RUN_B + 1, false, regions(), null, OTHER_WORLD));
        assertEquals(world, maps.world(), "a later seed names no other world");
        open(A, RUN_A + 1, false, regions());
        assertEquals(world, maps.world(), "nor does a later run of the node that seeded it");
        assertEquals(world, OwnershipMaps.restore(maps.checkpoint(), height, WorldKind.DIRECT).world());
        assertEquals(java.util.Optional.empty(), new OwnershipMaps().world());
    }

    @Test
    void twoWorldsSeededByBatchesOfOneIdDiffer() {
        var other = new OwnershipMaps(WorldKind.DIRECT);
        var seed = opening(A, RUN_A, false, regions(), null, WORLD);
        var again = opening(A, RUN_A, false, regions(), null, OTHER_WORLD);
        assertEquals(seed.id(), again.id());
        maps.apply(seed, 1);
        other.apply(again, 1);
        assertNotEquals(maps.world(), other.world());
        assertNotEquals(maps, other);
    }

    @Test
    void aCheckpointOfAnotherWorldIsRefused() {
        start(B, C);
        var other = new OwnershipMaps(WorldKind.DIRECT);
        other.apply(opening(A, RUN_A, false, regions(), null, OTHER_WORLD), 1);
        var unseeded = new OwnershipMaps(WorldKind.DIRECT);
        assertThrows(IllegalArgumentException.class, () -> maps.restoreOver(other.checkpoint(), 1));
        assertThrows(IllegalArgumentException.class, () -> maps.restoreOver(unseeded.checkpoint(), 1));
        assertEquals(maps, maps.restoreOver(maps.checkpoint(), height));
        assertEquals(other, unseeded.restoreOver(other.checkpoint(), 1), "maps of no world yet take any");
    }

    // The operator's marks: a direct world stands and goes on, and has no saves.

    private Batch marking(Batch.Mark mark, RegionItems items) {
        return new Batch(Batch.DIRECT_FORMAT, new BatchId(A, RUN_A, ++sequence), false, List.of(), null, null, 0,
                         List.of(), List.of(), List.of(), List.of(), List.of(), items, mark, 0);
    }

    private ApplyResult mark(Batch.Mark mark) {
        return apply(marking(mark, RegionItems.NONE));
    }

    private static void assertSaveRefused(ApplyResult result, Object what) {
        assertSkipped(result, ApplyResult.RegionSkipReason.NO_SAVE);
        assertEquals(what, result.regionsSkipped().getFirst().what());
        assertFalse(result.save(), "no node is asked for its part of the world");
    }

    @Test
    void aStopMarkMakesADirectWorldStandAndAsksNoSave() {
        start(B, C);
        var result = apply(marking(Batch.Mark.STOP, confirming(1, keptBy(B, RUN_B, C, RUN_C))));
        assertTrue(maps.isStanding());
        assertSaveRefused(result, Batch.Mark.STOP);
        assertConfirmed(A, RUN_A, 1, keptBy(B, RUN_B, C, RUN_C)); // the rest of the batch is applied
    }

    @Test
    void goOnLetsADirectWorldRunAgain() {
        start(B, C);
        mark(Batch.Mark.STOP);
        var result = mark(Batch.Mark.GO_ON);
        assertTaken(result);
        assertFalse(result.save());
        assertFalse(maps.isStanding());
    }

    @Test
    void aSaveMarkInADirectWorldIsRefusedAndChangesNothing() {
        start(B, C);
        assertSaveRefused(mark(Batch.Mark.SAVE), Batch.Mark.SAVE);
        assertFalse(maps.isStanding());
        mark(Batch.Mark.STOP);
        assertSaveRefused(mark(Batch.Mark.SAVE), Batch.Mark.SAVE);
        assertTrue(maps.isStanding(), "nor does it end a standstill");
    }

    @Test
    void theStandingOfADirectWorldComesBackFromItsCheckpoint() {
        start(B, C);
        mark(Batch.Mark.STOP);
        assertTrue(OwnershipMaps.restore(maps.checkpoint(), height, WorldKind.DIRECT).isStanding());
        assertTrue(maps.copy().isStanding());
        mark(Batch.Mark.GO_ON);
        assertFalse(OwnershipMaps.restore(maps.checkpoint(), height, WorldKind.DIRECT).isStanding());
    }

    /**
     * A load is what the empty start does not cover: a world seeded empty where a save was asked for would lose the
     * save's entities without a word. So the whole batch is refused, and nothing of it stays.
     */
    @Test
    void aSeedThatNamesASaveIsRefusedWholeAndALaterCleanSeedIsTaken() {
        var save = World.digest("save");
        var before = maps.checkpoint();
        var result = apply(opening(A, RUN_A, false, regions(), save, WORLD));
        assertEquals(ApplyResult.Status.REFUSED, result.status());
        assertEquals(List.of(new ApplyResult.RegionSkipped(save, ApplyResult.RegionSkipReason.NO_SAVE)),
                     result.regionsSkipped());
        assertEquals(List.of(), result.placed());
        assertFalse(maps.placement().isSeeded());
        assertArrayEquals(before, maps.checkpoint(), "no seed, no name for the world and no open run");

        assertTaken(open(A, RUN_A + 1, false, regions()));
        assertTrue(maps.placement().isSeeded());
        assertEquals(java.util.Optional.of(WORLD), maps.world());
    }

    // Confirmations.

    @Test
    void aConfirmationNamesTheRunsOfItsKeepers() {
        start(B, C);
        assertSkipped(confirm(A, RUN_A, 1, keptBy(B, RUN_B + 1, C, RUN_C)), KEEPER_RUN);
        assertSkipped(confirm(A, RUN_A, 1, keptBy(B, RUN_B, D, RUN_D)), KEEPER_RUN);
        assertNothingConfirmed(A, RUN_A);
        assertTaken(confirm(A, RUN_A, 1, keptBy(B, RUN_B, C, RUN_C)));
        assertConfirmed(A, RUN_A, 1, keptBy(B, RUN_B, C, RUN_C));
        assertEquals(java.util.Optional.of(new BackupName(1, 1)), maps.ownership().confirmed(A, RUN_A));
    }

    @Test
    void aBackupNamesTwoOtherNodes() {
        start(B, C, D);
        assertSkipped(confirm(A, RUN_A, 1, keptBy(B, RUN_B)), KEEPERS);
        assertSkipped(confirm(A, RUN_A, 1, new Keepers(Map.of(B, RUN_B, C, RUN_C, D, RUN_D))), KEEPERS);
        assertSkipped(confirm(A, RUN_A, 1, keptBy(A, RUN_A, B, RUN_B)), KEEPERS);
        assertSkipped(confirm(A, RUN_A, 1, Keepers.NONE), KEEPERS);
        assertNothingConfirmed(A, RUN_A);
        assertTaken(confirm(A, RUN_A, 1, keptBy(C, RUN_C, D, RUN_D)));
        assertConfirmed(A, RUN_A, 1, keptBy(C, RUN_C, D, RUN_D));
    }

    @Test
    void aPaddingMemberIsNeitherAKeeperNorCounted() {
        start(B, P);
        assertSkipped(confirm(A, RUN_A, 1, keptBy(B, RUN_B, P, RUN_P)), KEEPERS);
        assertTaken(confirm(A, RUN_A, 1, keptBy(B, RUN_B)));
        open(C, RUN_C, false, List.of());
        assertSkipped(confirm(A, RUN_A, 2, keptBy(B, RUN_B)), KEEPERS);
        // As many as are wanted, each in its open run, and one of them is the padding member.
        assertSkipped(confirm(A, RUN_A, 2, keptBy(B, RUN_B, P, RUN_P)), KEEPERS);
        assertTaken(confirm(A, RUN_A, 2, keptBy(B, RUN_B, C, RUN_C)));
    }

    /**
     * A node that is silent counts until the log has put it out. Putting it out and ending its run are one entry here.
     * One that the seed places and that has not opened is not counted yet.
     */
    @Test
    void aNodeCountsAmongTheKeepersFromItsOpeningUntilTheLogPutsItOut() {
        start(B);
        assertEquals(C, maps.placement().get(C1).orElseThrow().node());
        assertTaken(confirm(B, RUN_B, 1, keptBy(A, RUN_A)));
        open(C, RUN_C, false, List.of());
        assertSkipped(confirm(B, RUN_B, 2, keptBy(A, RUN_A)), KEEPERS);
        var silent = new Silent(C, RUN_C, maps.ownership().node(C).orElseThrow().beats());
        apply(batch(A, RUN_A, RegionItems.NONE, silent));
        assertFalse(maps.ownership().isEvicted(C));
        assertSkipped(confirm(A, RUN_A, 1, keptBy(B, RUN_B)), KEEPERS);
        apply(batch(B, RUN_B, RegionItems.NONE, silent));
        assertTrue(maps.ownership().isEvicted(C));
        assertTaken(confirm(A, RUN_A, 1, keptBy(B, RUN_B)));
        assertSkipped(confirm(A, RUN_A, 2, keptBy(B, RUN_B, C, RUN_C)), KEEPER_RUN);

        // With no other node left, nothing confirms.
        apply(batch(A, RUN_A, RegionItems.NONE, new Silent(B, RUN_B, maps.ownership().node(B).orElseThrow().beats(),
                                                           true)));
        assertTrue(maps.ownership().isEvicted(B));
        assertSkipped(confirm(A, RUN_A, 2, Keepers.NONE), KEEPERS);
        assertConfirmed(A, RUN_A, 1, keptBy(B, RUN_B));
    }

    @Test
    void anOlderBackupDoesNotReplaceALaterOne() {
        start(B, C, D);
        var later = batch(A, RUN_A, confirming(5, keptBy(C, RUN_C, D, RUN_D)));
        var older = batch(A, RUN_A, confirming(4, keptBy(B, RUN_B, C, RUN_C)));
        assertTaken(apply(later));
        assertTaken(apply(older));
        assertConfirmed(A, RUN_A, 5, keptBy(C, RUN_C, D, RUN_D));
    }

    @Test
    void theLogConfirmsOnlyBackupsOfTheRunThatItKnows() {
        start(B, C);
        var result = confirm(A, RUN_A + 1, 1, keptBy(B, RUN_B, C, RUN_C));
        assertEquals(ApplyResult.Status.NOT_CURRENT_RUN, result.status());
        assertNothingConfirmed(A, RUN_A + 1);
        open(A, RUN_A + 1, false, List.of());
        result = confirm(A, RUN_A, 1, keptBy(B, RUN_B, C, RUN_C));
        assertEquals(ApplyResult.Status.CLOSED_RUN, result.status());
        assertNothingConfirmed(A, RUN_A);
    }

    @Test
    void aNewRunCountsItsBackupsFromOne() {
        start(B, C);
        var keepers = keptBy(B, RUN_B, C, RUN_C);
        assertTaken(confirm(A, RUN_A, 9, keepers));
        arrive(A, RUN_A, A1, 9);
        open(A, RUN_A + 1, false, List.of());
        assertTaken(confirm(A, RUN_A + 1, 1, keepers));
        assertConfirmed(A, RUN_A + 1, 1, keepers);
        // A1 is still of the run before: what it can be started from is that run's backup.
        assertConfirmed(A, RUN_A, 9, keepers);
        assertEquals(base(A, RUN_A, 9, 1, keepers), maps.base(A1).orElse(null));
    }

    // Keepers that start again.

    @Test
    void aKeeperThatStartsAgainBeforeTheConfirmationMakesItRefused() {
        start(B);
        open(B, RUN_B + 1, false, List.of());
        assertSkipped(confirm(A, RUN_A, 1, keptBy(B, RUN_B)), KEEPER_RUN);
        assertNothingConfirmed(A, RUN_A);
        assertTaken(confirm(A, RUN_A, 1, keptBy(B, RUN_B + 1)));
    }

    @Test
    void aKeeperThatStartsAgainAfterTheConfirmationLeavesItStanding() {
        start(B);
        assertTaken(confirm(A, RUN_A, 1, keptBy(B, RUN_B)));
        arrive(A, RUN_A, A1, 1);
        open(B, RUN_B + 1, false, List.of());
        assertConfirmed(A, RUN_A, 1, keptBy(B, RUN_B));
        assertEquals(base(A, RUN_A, 1, 1, keptBy(B, RUN_B)), maps.base(A1).orElse(null));
        assertSkipped(confirm(A, RUN_A, 2, keptBy(B, RUN_B)), KEEPER_RUN);
        assertConfirmed(A, RUN_A, 1, keptBy(B, RUN_B));
        assertTaken(confirm(A, RUN_A, 2, keptBy(B, RUN_B + 1)));
        assertEquals(base(A, RUN_A, 2, 1, keptBy(B, RUN_B + 1)), maps.base(A1).orElse(null));
    }

    @Test
    void oneOfTwoKeepersThatStartsAgainRefusesTheNextConfirmationAndNotAnEarlierOne() {
        start(B, C);
        var before = keptBy(B, RUN_B, C, RUN_C);
        assertTaken(confirm(A, RUN_A, 1, before));
        open(B, RUN_B + 1, false, List.of());
        assertSkipped(confirm(A, RUN_A, 2, before), KEEPER_RUN);
        assertConfirmed(A, RUN_A, 1, before);
        assertTaken(confirm(A, RUN_A, 2, keptBy(B, RUN_B + 1, C, RUN_C)));
        assertConfirmed(A, RUN_A, 2, keptBy(B, RUN_B + 1, C, RUN_C));
    }

    @Test
    void bothKeepersThatStartAgainRefuseTheConfirmationThatNamesTheirEarlierRuns() {
        start(B, C);
        var before = keptBy(B, RUN_B, C, RUN_C);
        assertTaken(confirm(A, RUN_A, 1, before));
        open(B, RUN_B + 1, false, List.of());
        open(C, RUN_C + 1, false, List.of());
        assertSkipped(confirm(A, RUN_A, 2, before), KEEPER_RUN);
        assertConfirmed(A, RUN_A, 1, before);
    }

    /** The keeper still has C1 by the log, so only the opening of its new run says that its backups are gone. */
    @Test
    void aKeeperThatStartsAgainWhileItHostsRegionsRefusesByItsOpeningAlone() {
        start(B, C);
        open(C, RUN_C + 1, false, List.of());
        assertEquals(List.of(C1), maps.placement().hostedBy(C, RUN_C));
        assertTrue(maps.ownership().isClosed(C, RUN_C));
        assertSkipped(confirm(A, RUN_A, 1, keptBy(B, RUN_B, C, RUN_C)), KEEPER_RUN);
        assertNothingConfirmed(A, RUN_A);
    }

    @Test
    void theSameConfirmationAgainChangesNothingAlsoAfterAKeeperHasStartedAgain() {
        start(B, C);
        var keepers = keptBy(B, RUN_B, C, RUN_C);
        assertTaken(confirm(A, RUN_A, 1, keepers));
        arrive(A, RUN_A, A1, 1);
        assertTaken(confirm(A, RUN_A, 1, keepers));
        open(C, RUN_C + 1, false, List.of());
        var bases = maps.bases();
        assertTaken(confirm(A, RUN_A, 1, keepers));
        assertEquals(bases, maps.bases());
        assertConfirmed(A, RUN_A, 1, keepers);
    }

    // Arrivals.

    @Test
    void anArrivalEndsTheWaitOnlyForAConfirmedBackup() {
        start(B, C);
        assertSkipped(arrive(A, RUN_A, A1, 1), NOT_CONFIRMED);
        assertTrue(hosting(A1).awaited().isNoBackupYet());
        var keepers = keptBy(B, RUN_B, C, RUN_C);
        assertTaken(confirm(A, RUN_A, 1, keepers));
        var result = arrive(A, RUN_A, A1, 1);
        assertTaken(result);
        assertEquals(A1, result.regions().getFirst().region());
        assertNull(hosting(A1).awaited());
        assertEquals(base(A, RUN_A, 1, 1, keepers), maps.base(A1).orElse(null));
        assertEquals(java.util.Optional.empty(), maps.base(A2), "A2 has not arrived");
        assertSkipped(arrive(A, RUN_A, A1, 1), NOT_AWAITED);
    }

    @Test
    void anArrivalOfAnotherHostOrEpochDoesNotCount() {
        start(B, C);
        assertTaken(confirm(B, RUN_B, 1, keptBy(A, RUN_A, C, RUN_C)));
        assertSkipped(say(B, RUN_B, arriving(new RegionArrival(A1, 1, 1))), NOT_HOST);
        assertSkipped(say(B, RUN_B, arriving(new RegionArrival(B1, 2, 1))), NOT_HOST);
        assertTrue(hosting(B1).awaited().isNoBackupYet());
    }

    /**
     * The confirmation and the arrival that rests on it go into one batch; the keeper has started again, so the log
     * refuses the confirmation, and the arrival must not end the wait without it.
     */
    @Test
    void anArrivalInABatchWhoseConfirmationWasRefusedDoesNotEndTheWait() {
        start(B);
        open(B, RUN_B + 1, false, List.of());
        var result = say(A, RUN_A, confirming(1, keptBy(B, RUN_B), new RegionArrival(A1, 1, 1)));
        assertSkipped(result, KEEPER_RUN, NOT_CONFIRMED);
        assertTrue(hosting(A1).awaited().isNoBackupYet());
    }

    /** Batches of one run can be applied out of order. The arrival names its backup, so the maps can tell. */
    @Test
    void anArrivalAppliedBeforeTheBatchWithItsConfirmationDoesNotCount() {
        start(B, C);
        var confirmation = batch(A, RUN_A, confirming(3, keptBy(B, RUN_B, C, RUN_C)));
        var arrival = batch(A, RUN_A, arriving(new RegionArrival(A1, 1, 3)));
        assertSkipped(apply(arrival), NOT_CONFIRMED);
        assertTaken(apply(confirmation));
        assertTrue(hosting(A1).awaited().isNoBackupYet(), "a skipped arrival is not remembered");
        assertTaken(arrive(A, RUN_A, A1, 3));
        assertNull(hosting(A1).awaited());
    }

    @Test
    void anArrivalRestsOnItsBackupOrALaterOne() {
        start(B, C);
        assertTaken(confirm(A, RUN_A, 5, keptBy(B, RUN_B, C, RUN_C)));
        assertSkipped(arrive(A, RUN_A, A1, 6), NOT_CONFIRMED);
        assertTaken(arrive(A, RUN_A, A1, 3));
        assertTaken(arrive(A, RUN_A, A2, 5));
    }

    // What a region can be started from.

    /** What an earlier run of the host had confirmed says nothing about what its current run holds. */
    @Test
    void anArrivalCountsOnlyAgainstTheRunsOwnConfirmedBackup() throws InvalidProtocolBufferException {
        start(B, C);
        assertTaken(confirm(B, RUN_B, 7, keptBy(A, RUN_A, C, RUN_C)));
        arrive(B, RUN_B, B1, 7);
        long again = RUN_B + 1;
        open(B, again, false, List.of());
        assertConfirmed(B, RUN_B, 7, keptBy(A, RUN_A, C, RUN_C));

        open(A, RUN_A + 1, false, List.of()); // the source run is over, as after a takeover
        var taken = OwnershipMaps.restore(takenByB(Checkpoint.parseFrom(maps.checkpoint()), again).toByteArray(), height,
                                          WorldKind.DIRECT);
        var arrival = new Batch(Batch.DIRECT_FORMAT, new BatchId(B, again, 1), false, List.of(), null, 0, List.of(),
                                List.of(), List.of(), List.of(), List.of(), arriving(new RegionArrival(A1, 2, 7)), 0);
        assertSkipped(taken.apply(arrival, height + 1), NOT_CONFIRMED);

        var own = new Batch(Batch.DIRECT_FORMAT, new BatchId(B, again, 2), false, List.of(), null, 0, List.of(),
                            List.of(), List.of(), List.of(), List.of(),
                            confirming(1, keptBy(A, RUN_A + 1, C, RUN_C), new RegionArrival(A1, 2, 1)), 0);
        assertTaken(taken.apply(own, height + 2));
        assertNull(taken.placement().hosting(A1).orElseThrow().awaited());
    }

    /**
     * A region that waits for an earlier host's backup is entered with that backup, never with the last one of its
     * present host, which may not have it. The wait is written into a checkpoint here, like one that a takeover leaves.
     */
    @Test
    void aRegionThatWaitsIsEnteredWithTheBackupThatItWaitsFor() throws InvalidProtocolBufferException {
        start(B, C);
        var ofA = keptBy(B, RUN_B, C, RUN_C);
        var ofB = keptBy(A, RUN_A, C, RUN_C);
        assertTaken(confirm(A, RUN_A, 1, ofA));
        arrive(A, RUN_A, A1, 1);
        assertTaken(confirm(B, RUN_B, 7, ofB));
        arrive(B, RUN_B, B1, 7);
        assertEquals(Map.of(A1, new BaseName(A, RUN_A, new BackupName(1, 1)), B1,
                            new BaseName(B, RUN_B, new BackupName(7, 1))), maps.bases());

        open(A, RUN_A + 1, false, List.of()); // the source run is over, as after a takeover
        var written = takenByB(Checkpoint.parseFrom(maps.checkpoint())).toByteArray();
        var taken = OwnershipMaps.restore(written, height, WorldKind.DIRECT);
        assertArrayEquals(written, taken.checkpoint(), "the wait is written again as it was read");
        assertEquals(B, taken.placement().get(A1).orElseThrow().node());
        assertEquals(base(A, RUN_A, 1, 1, ofA), taken.base(A1).orElse(null));
        assertEquals(base(B, RUN_B, 7, 1, ofB), taken.base(B1).orElse(null));
        assertEquals(new BaseName(A, RUN_A, new BackupName(1, 1)), taken.bases().get(A1));

        // B's arrival ends it, and from then on B's backup is what A1 can be started from.
        var arrival = new Batch(Batch.DIRECT_FORMAT, new BatchId(B, RUN_B, 99), false, List.of(), null, 0, List.of(),
                                List.of(), List.of(), List.of(), List.of(), arriving(new RegionArrival(A1, 2, 7)), 0);
        assertEquals(List.of(), taken.apply(arrival, height + 1).regionsSkipped());
        assertEquals(base(B, RUN_B, 7, 2, ofB), taken.base(A1).orElse(null));
    }

    /** A1 given to B at epoch 2, which waits for A's confirmed backup of tick 1. */
    private static Checkpoint takenByB(Checkpoint checkpoint) {
        return takenByB(checkpoint, RUN_B);
    }

    private static Checkpoint takenByB(Checkpoint checkpoint, long run) {
        var at = indexOf(checkpoint, A1);
        var entry = checkpoint.getPlacement(at);
        var wait = RegionWaitRecord.newBuilder()
                                   .setFrom(OwnershipCodec.digest(A))
                                   .setRun(RUN_A)
                                   .setEpoch(1)
                                   .setHeight(1)
                                   .setHeld(true)
                                   .setBackup(BackupRecord.newBuilder().setTick(1).setHeight(1))
                                   .addKeepers(keeper(B, RUN_B))
                                   .addKeepers(keeper(C, RUN_C));
        var hosting = HostingRecord.newBuilder()
                                   .setRun(com.hellblazer.luciferase.lucien.ownership.proto.SourceRun.newBuilder()
                                                                                                     .setRun(run))
                                   .setEpoch(2)
                                   .setAwaited(wait);
        return checkpoint.toBuilder()
                         .setPlacement(at, entry.toBuilder().setNode(OwnershipCodec.digest(B)).setHosting(hosting))
                         .build();
    }

    private static int indexOf(Checkpoint checkpoint, UUID region) {
        return checkpoint.getPlacementList()
                         .stream()
                         .map(e -> OwnershipCodec.bubble(e.getBubble()))
                         .toList()
                         .indexOf(region);
    }

    private static KeeperRecord.Builder keeper(Digest node, long run) {
        return KeeperRecord.newBuilder().setNode(OwnershipCodec.digest(node)).setRun(run);
    }

    // What the log does with a run that is over.

    @Test
    void aLateSilentEntryAgainstANodeThatIsBackDoesNothing() {
        start(B, C);
        long beats = maps.ownership().node(C).orElseThrow().beats();
        open(C, RUN_C + 1, false, List.of());
        for (var silent : List.of(new Silent(C, RUN_C, beats), new Silent(C, RUN_C, beats, true))) {
            apply(batch(A, RUN_A, RegionItems.NONE, silent));
            apply(batch(B, RUN_B, RegionItems.NONE, silent));
        }
        assertTrue(maps.ownership().isCurrent(C, RUN_C + 1));
        assertNull(maps.ownership().node(C).orElseThrow().silentBy());
    }

    /**
     * A process of A that was started earlier and lags: its opening comes after that of the newer one and closes the
     * newer run. Nothing of the newer run counts any more, and what A confirmed before stays.
     */
    @Test
    void theOpeningOfAnOlderProcessClosesTheNewerRun() {
        start(B, C);
        var keepers = keptBy(B, RUN_B, C, RUN_C);
        assertTaken(confirm(A, RUN_A, 1, keepers));
        arrive(A, RUN_A, A1, 1);
        long older = RUN_A + 1, newer = RUN_A + 2;
        open(A, newer, false, List.of());
        open(A, older, false, List.of());
        assertTrue(maps.ownership().isCurrent(A, older));
        assertTrue(maps.ownership().isClosed(A, newer));
        assertEquals(ApplyResult.Status.CLOSED_RUN, confirm(A, newer, 1, keepers).status());
        assertNothingConfirmed(A, newer);
        assertEquals(base(A, RUN_A, 1, 1, keepers), maps.base(A1).orElse(null));
        // The newer run cannot be named as a keeper either.
        assertSkipped(confirm(B, RUN_B, 1, keptBy(A, newer, C, RUN_C)), KEEPER_RUN);
    }

    /** The mark is that of a run, and the backup names the run in which its keeper had none. */
    @Test
    void aKeeperWhoseNodeStartsAgainAsAPaddingMemberStaysNamed() {
        start(B, C);
        var keepers = keptBy(B, RUN_B, C, RUN_C);
        assertTaken(confirm(A, RUN_A, 1, keepers));
        open(B, RUN_B + 1, true, List.of()); // apply restores from the checkpoint after every batch
        assertConfirmed(A, RUN_A, 1, keepers);
        assertSkipped(confirm(A, RUN_A, 2, keptBy(B, RUN_B + 1, C, RUN_C)), KEEPERS);
    }

    // The checkpoint of a direct world.

    @Test
    void aDirectCheckpointThatNoMapsCouldHaveWrittenIsRefused() throws InvalidProtocolBufferException {
        start(B, C, D, P);
        assertTaken(confirm(A, RUN_A, 1, keptBy(B, RUN_B, C, RUN_C)));
        arrive(A, RUN_A, A1, 1);
        open(A, RUN_A + 1, false, List.of()); // the source run is over, as after a takeover
        var good = Checkpoint.parseFrom(maps.checkpoint());
        var waiting = indexOf(good, A2);
        var held = takenByB(good);
        var taken = indexOf(held, A1);
        var nodeAt = good.getNodesList()
                         .stream()
                         .map(n -> OwnershipCodec.digest(n.getNode()))
                         .toList()
                         .indexOf(A);
        var node = good.getNodes(nodeAt);
        var confirmed = node.getConfirmed(0);

        var broken = new LinkedHashMap<String, Checkpoint>();
        broken.put("a world without a name", good.toBuilder().clearWorld().build());
        broken.put("a confirmation without keepers",
                   good.toBuilder()
                       .setNodes(nodeAt, node.toBuilder().setConfirmed(0, confirmed.toBuilder().clearKeepers()))
                       .build());
        broken.put("a keeper twice",
                   good.toBuilder()
                       .setNodes(nodeAt, node.toBuilder()
                                             .setConfirmed(0, confirmed.toBuilder().addKeepers(confirmed.getKeepers(0))))
                       .build());
        broken.put("a world that was loaded", good.toBuilder().setLoaded(OwnershipCodec.digest(A)).build());
        broken.put("no backup yet and a node",
                   good.toBuilder()
                       .setPlacement(waiting, withWait(good.getPlacement(waiting),
                                                       w -> w.setFrom(OwnershipCodec.digest(A))))
                       .build());
        broken.put("no backup yet and held",
                   good.toBuilder()
                       .setPlacement(waiting, withWait(good.getPlacement(waiting), w -> w.setHeld(true)))
                       .build());
        // B has confirmed nothing, so its region cannot be one that runs.
        var bare = indexOf(good, B1);
        var running = good.getPlacement(bare);
        broken.put("a region that runs without a confirmed backup",
                   good.toBuilder()
                       .setPlacement(bare, running.toBuilder()
                                                  .setHosting(running.getHosting().toBuilder().clearAwaited()))
                       .build());
        broken.put("a wait for a node that is not held",
                   held.toBuilder()
                       .setPlacement(taken, withWait(held.getPlacement(taken), w -> w.setHeld(false).clearBackup()))
                       .build());
        broken.put("a wait without a backup",
                   held.toBuilder()
                       .setPlacement(taken, withWait(held.getPlacement(taken), w -> w.clearBackup()))
                       .build());
        broken.put("a wait without keepers",
                   held.toBuilder()
                       .setPlacement(taken, withWait(held.getPlacement(taken), w -> w.clearKeepers()))
                       .build());
        // The wait's own rule refuses this one, in a world of either kind.
        broken.put("a wait that is not held and names a backup",
                   held.toBuilder()
                       .setPlacement(taken, withWait(held.getPlacement(taken), w -> w.setHeld(false)))
                       .build());
        broken.put("a wait whose backup is kept by the node that it is for",
                   held.toBuilder()
                       .setPlacement(taken, withWait(held.getPlacement(taken),
                                                     w -> w.clearKeepers()
                                                           .addKeepers(keeper(A, RUN_A))
                                                           .addKeepers(keeper(C, RUN_C))))
                       .build());
        var stranger = World.digest("stranger");
        var keptBadly = new LinkedHashMap<String, List<KeeperRecord.Builder>>();
        keptBadly.put("by its own node", List.of(keeper(A, RUN_A), keeper(B, RUN_B)));
        keptBadly.put("by more than a backup names", List.of(keeper(B, RUN_B), keeper(C, RUN_C), keeper(D, RUN_D)));
        keptBadly.put("by a node that the maps do not know", List.of(keeper(B, RUN_B), keeper(stranger, 1)));
        keptBadly.put("in a run that its node never had", List.of(keeper(B, RUN_B), keeper(C, RUN_C + 1)));
        keptBadly.put("by a padding member", List.of(keeper(B, RUN_B), keeper(P, RUN_P)));
        keptBadly.forEach((what, keepers) -> {
            var backup = confirmed.toBuilder().clearKeepers();
            keepers.forEach(backup::addKeepers);
            broken.put("a confirmed backup kept " + what,
                       good.toBuilder().setNodes(nodeAt, node.toBuilder().setConfirmed(0, backup)).build());
            if (!what.equals("by its own node")) { // B waits for A's backup: the case above
                broken.put("a wait for a backup kept " + what,
                           held.toBuilder()
                               .setPlacement(taken, withWait(held.getPlacement(taken), w -> {
                                   w.clearKeepers();
                                   keepers.forEach(w::addKeepers);
                                   return w;
                               }))
                               .build());
            }
        });
        var entity = OwnedRecord.newBuilder()
                                .setEntityId("e")
                                .setOwner(OwnershipCodec.digest(A))
                                .setBubble(OwnershipCodec.bubble(A1))
                                .setVersion(1)
                                .setCreator(OwnershipCodec.digest(A))
                                .setState(OwnershipCodec.state(new EntityState(new Point3d(1, 2, 3), null, null, 0f, 0L,
                                                                               null, null, null)));
        broken.put("an entity", good.toBuilder().addOwned(entity).build());
        broken.put("a tombstone", good.toBuilder()
                                      .addTombstones(TombstoneRecord.newBuilder()
                                                                    .setEntityId("gone")
                                                                    .setVersion(2)
                                                                    .setCreator(OwnershipCodec.digest(A))
                                                                    .setHeight(1))
                                      .build());
        broken.put("a name without a seed",
                   Checkpoint.parseFrom(new OwnershipMaps(WorldKind.DIRECT).checkpoint())
                             .toBuilder()
                             .setWorld(good.getWorld())
                             .build());
        assertNotNull(OwnershipMaps.restore(held.toByteArray(), height, WorldKind.DIRECT));
        assertAll(broken.entrySet()
                        .stream()
                        .map(e -> () -> assertThrows(IllegalArgumentException.class, () -> OwnershipMaps.restore(
                        e.getValue().toByteArray(), height, WorldKind.DIRECT), e.getKey())));

        // And a logged world holds nothing of a direct one.
        var logged = new OwnershipMaps();
        logged.apply(new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 0), false, regions(), null, 0, List.of(), List.of(),
                               0), 1);
        logged.apply(new Batch(Batch.FORMAT, new BatchId(B, RUN_B, 0), false, List.of(), null, 0, List.of(), List.of(),
                               0), 1);
        logged.apply(new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 1), false, List.of(), null, 0, List.of(), List.of(),
                               List.of(), List.of(), List.of(), confirming(1, Keepers.NONE), 0), 1);
        var plain = Checkpoint.parseFrom(logged.checkpoint());
        assertFalse(plain.hasWorld());
        var mixed = new ArrayList<Checkpoint>();
        mixed.add(plain.toBuilder().setWorld(good.getWorld()).build());
        mixed.add(plain.toBuilder()
                       .setPlacement(waiting, plain.getPlacement(waiting)
                                                   .toBuilder()
                                                   .setHosting(good.getPlacement(waiting).getHosting()))
                       .build());
        var loggedAt = plain.getNodesList()
                            .stream()
                            .map(n -> OwnershipCodec.digest(n.getNode()))
                            .toList()
                            .indexOf(A);
        var loggedNode = plain.getNodes(loggedAt);
        mixed.add(plain.toBuilder()
                       .setNodes(loggedAt, loggedNode.toBuilder()
                                                     .setConfirmed(0, loggedNode.getConfirmed(0)
                                                                                .toBuilder()
                                                                                .addKeepers(keeper(B, RUN_B))))
                       .build());
        // The same held wait, which a logged world has without keepers.
        var heldThere = takenByB(plain);
        var bareWait = heldThere.toBuilder()
                                .setPlacement(taken, withWait(heldThere.getPlacement(taken), w -> w.clearKeepers()))
                                .build();
        assertNotNull(OwnershipMaps.restore(bareWait.toByteArray(), 1));
        mixed.add(heldThere);
        assertAll(mixed.stream()
                       .map(bytes -> () -> assertThrows(IllegalArgumentException.class,
                                                        () -> OwnershipMaps.restore(bytes.toByteArray(), 1),
                                                        bytes::toString)));
    }

    /**
     * Only the wait's own rule refuses this one in a world whose entities go through the log: nothing else there asks
     * whether a wait that names a backup is held.
     */
    @Test
    void aLoggedCheckpointWithAWaitThatIsNotHeldAndNamesABackupIsRefused() throws InvalidProtocolBufferException {
        var logged = new OwnershipMaps();
        logged.apply(new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 0), false, regions(), null, 0, List.of(), List.of(),
                               0), 1);
        logged.apply(new Batch(Batch.FORMAT, new BatchId(B, RUN_B, 0), false, List.of(), null, 0, List.of(), List.of(),
                               0), 1);
        var good = Checkpoint.parseFrom(logged.checkpoint());
        var held = takenByB(good);
        var at = indexOf(held, A1);
        var bare = held.toBuilder()
                       .setPlacement(at, withWait(held.getPlacement(at), w -> w.clearKeepers()))
                       .build();
        assertNotNull(OwnershipMaps.restore(bare.toByteArray(), 1));
        var unheld = bare.toBuilder()
                         .setPlacement(at, withWait(bare.getPlacement(at), w -> w.setHeld(false)))
                         .build();
        assertThrows(IllegalArgumentException.class, () -> OwnershipMaps.restore(unheld.toByteArray(), 1));
    }

    /** A confirmation is taken for the current run of its sender only, so no maps file one under another run. */
    @Test
    void aConfirmationFiledUnderARunThatItsNodeNeverHadIsRefused() throws InvalidProtocolBufferException {
        start(B, C);
        assertTaken(confirm(A, RUN_A, 1, keptBy(B, RUN_B, C, RUN_C)));
        var logged = new OwnershipMaps();
        logged.apply(new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 0), false, regions(), null, 0, List.of(), List.of(),
                               0), 1);
        logged.apply(new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 1), false, List.of(), null, 0, List.of(), List.of(),
                               List.of(), List.of(), List.of(), confirming(1, Keepers.NONE), 0), 1);
        for (var of : List.of(maps, logged)) {
            var good = Checkpoint.parseFrom(of.checkpoint());
            var at = good.getNodesList()
                         .stream()
                         .map(n -> OwnershipCodec.digest(n.getNode()))
                         .toList()
                         .indexOf(A);
            var node = good.getNodes(at);
            var elsewhere = good.toBuilder()
                                .setNodes(at, node.toBuilder()
                                                  .addConfirmed(node.getConfirmed(0).toBuilder().setRun(RUN_A + 99)))
                                .build();
            assertThrows(IllegalArgumentException.class,
                         () -> OwnershipMaps.restore(elsewhere.toByteArray(), height, of.kind()), of.kind().name());
        }
        // One of a run that is closed stays: a region may still be started from it.
        arrive(A, RUN_A, A1, 1);
        open(A, RUN_A + 1, false, List.of()); // apply restores from the checkpoint after every batch
        assertConfirmed(A, RUN_A, 1, keptBy(B, RUN_B, C, RUN_C));
    }

    private static PlacementRecord.Builder withWait(PlacementRecord entry,
                                                    java.util.function.UnaryOperator<RegionWaitRecord.Builder> change) {
        var hosting = entry.getHosting();
        return entry.toBuilder()
                    .setHosting(hosting.toBuilder().setAwaited(change.apply(hosting.getAwaited().toBuilder())));
    }

    // What a node of a direct world writes.

    /**
     * It does not say a confirmation that names no keepers: the log of a direct world would refuse it. What a world of
     * this kind does not hold it refuses itself, before it submits.
     */
    @Test
    void aNodeOfADirectWorldWritesItsBatchesInItsFormat() {
        var opening = decide(Outbox.start(RUN_A), regions(), false, List.of(), SubmitRule.Confirmed.NOTHING);
        var first = opening.submit().getFirst();
        assertEquals(Batch.DIRECT_FORMAT, first.format());
        assertEquals(0, first.id().sequence());
        assertEquals(WORLD, first.world(), "the caller's name for the world, not one of the node's making");
        var outbox = opening.outbox().report(first.id(), apply(first));
        assertEquals(java.util.Optional.of(WORLD), maps.world());

        var confirmed = new SubmitRule.Confirmed(new BackupName(1, 0), Map.of(A1, 1L));
        var beat = decide(outbox, List.of(), true, List.of(), confirmed);
        assertNotNull(beat.newBatch());
        assertEquals(Batch.DIRECT_FORMAT, beat.newBatch().format());
        assertEquals(RegionItems.NONE, beat.newBatch().regions());
        assertTaken(apply(beat.newBatch()));

        var takeover = new Takeover(B, RUN_B, null, List.of(new Takeover.Taken(B1, A, false)), List.of(), List.of());
        var reported = beat.outbox().report(beat.newBatch().id(), ApplyResult.ignored(ApplyResult.Status.APPLIED));
        var carried = decide(reported, List.of(), true, List.of(takeover), SubmitRule.Confirmed.NOTHING);
        assertEquals(List.of(takeover), carried.newBatch().regions().takeovers(), "and it submits a takeover");
    }

    /**
     * B has taken up A1 from A's backup, so its region states have an arrival to report. In a direct world it is not
     * said without a backup of B's own: an arrival names the one that it rests on.
     */
    @Test
    void aNodeOfADirectWorldSaysNoArrivalWithoutABackupOfItsOwn() throws InvalidProtocolBufferException {
        start(B, C);
        assertTaken(confirm(B, RUN_B, 7, keptBy(A, RUN_A, C, RUN_C)));
        arrive(B, RUN_B, B1, 7);
        open(A, RUN_A + 1, false, List.of()); // the source run is over, as after a takeover
        var taken = OwnershipMaps.restore(takenByB(Checkpoint.parseFrom(maps.checkpoint())).toByteArray(), height,
                                          WorldKind.DIRECT);
        var states = new RegionStates(B);
        var wait = taken.placement().hosting(A1).orElseThrow().awaited();
        states.receive(new Backup(A, RUN_A, new BackupName(1, 1),
                                  List.of(new RegionState(A1, wait.epoch(), List.of())), List.of(), List.of()));
        assertEquals(List.of(), states.takeUp(taken, RUN_B), "the crossing logic restores it, and starts it");
        states.started(A1, taken);
        assertEquals(List.of(new RegionArrival(A1, 2)), states.arrived(taken, RUN_B));

        var view = new RunRule.NodeView(true, B, taken, Outbox.start(RUN_B), new HandoverStates(B), states, Set.of(),
                                        true);
        var members = Set.of(A, B, C, D);
        var decision = SubmitRule.decide(
        new SubmitRule.Inputs(view, new CreatedEntities(new TestClock(1000L)).snapshot(), Map.of(), false, List.of(),
                              null, RUN_B, null, 1, List.of(), List.of(), List.of(), null, RegionsToGive.Now.NOTHING,
                              true, Batch.Mark.NONE, List.of(), Set.of(), members, members, 4, 1 << 16, null));
        assertNotNull(decision.newBatch());
        assertEquals(RegionItems.NONE, decision.newBatch().regions());
    }

    @Test
    void aNodeSeedsNoDirectWorldWithoutANameForIt() {
        assertThrows(IllegalArgumentException.class,
                     () -> decide(Outbox.start(RUN_A), regions(), null, Batch.Mark.NONE, null));
        // A node that brings no seed needs none, and writes none.
        var joining = decide(Outbox.start(RUN_A), List.of(), null, Batch.Mark.NONE, WORLD);
        assertNull(joining.submit().getFirst().world());
    }

    @Test
    void aNodeRefusesToLoadASaveIntoADirectWorld() {
        var save = World.digest("save");
        assertThrows(IllegalArgumentException.class,
                     () -> decide(Outbox.start(RUN_A), regions(), save, Batch.Mark.NONE, WORLD));
    }

    @Test
    void aNodeOfADirectWorldSubmitsTheOperatorsStop() {
        var opening = decide(Outbox.start(RUN_A), regions(), null, Batch.Mark.NONE, WORLD);
        var first = opening.submit().getFirst();
        var outbox = opening.outbox().report(first.id(), apply(first));

        var stop = decide(outbox, List.of(), null, Batch.Mark.STOP, null);
        assertEquals(Batch.Mark.STOP, stop.newBatch().mark());
        apply(stop.newBatch());
        assertTrue(maps.isStanding());
    }

    private SubmitRule.Decision decide(Outbox outbox, List<PlacementEntry> seed, Digest loads, Batch.Mark mark,
                                       UUID world) {
        return decide(outbox, seed, loads, false, List.of(), SubmitRule.Confirmed.NOTHING, mark, world);
    }

    private SubmitRule.Decision decide(Outbox outbox, List<PlacementEntry> seed, boolean beatDue,
                                       List<Takeover> takeovers, SubmitRule.Confirmed confirmed) {
        return decide(outbox, seed, null, beatDue, takeovers, confirmed, Batch.Mark.NONE, WORLD);
    }

    private SubmitRule.Decision decide(Outbox outbox, List<PlacementEntry> seed, Digest loads, boolean beatDue,
                                       List<Takeover> takeovers, SubmitRule.Confirmed confirmed, Batch.Mark mark,
                                       UUID world) {
        var view = new RunRule.NodeView(true, A, maps, outbox, new HandoverStates(A), new RegionStates(A), Set.of(),
                                        true);
        var members = Set.of(A, B, C, D);
        return SubmitRule.decide(
        new SubmitRule.Inputs(view, new CreatedEntities(new TestClock(1000L)).snapshot(), Map.of(), false, seed, loads,
                              RUN_A, null, 1, List.of(), List.of(), takeovers, confirmed, RegionsToGive.Now.NOTHING,
                              beatDue, mark, List.of(), Set.of(), members, members, 4, 1 << 16, world));
    }
}
