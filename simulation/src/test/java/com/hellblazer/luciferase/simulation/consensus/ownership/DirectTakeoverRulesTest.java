/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.ownership.proto.BackupRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.BatchRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.BubbleId;
import com.hellblazer.luciferase.lucien.ownership.proto.Checkpoint;
import com.hellblazer.luciferase.lucien.ownership.proto.HostingRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.KeeperRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.RegionItemsRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.RegionWaitRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.hellblazer.luciferase.simulation.consensus.ownership.ApplyResult.RegionSkipReason.*;
import static com.hellblazer.luciferase.simulation.consensus.ownership.World.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Takeover, stop and restart in the log of a direct world (RDR-027, "Direct handover"). The pure logic that states the
 * same rules is {@code consensus.direct.Directory}. A hosts regions A1 and A2, B hosts B1, C hosts C1; D joins where a
 * test needs a fourth member; P is a padding member. Every batch goes through its bytes, and after each the maps are
 * restored from a checkpoint and copied, and both have to hold all of them.
 */
@Timeout(60)
class DirectTakeoverRulesTest {

    private static final long   RUN_A = 10, RUN_B = 20, RUN_C = 30, RUN_D = 50, RUN_P = 40;
    private static final Digest D = World.digest("D");
    private static final UUID   A1 = new UUID(0, 1), A2 = new UUID(0, 2), B1 = new UUID(0, 3), C1 = new UUID(0, 4);
    private static final UUID   C2 = new UUID(0, 5);
    private static final UUID   WORLD = new UUID(0x5eed, 1);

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
        return node.equals(A) ? RUN_A : node.equals(B) ? RUN_B : node.equals(C) ? RUN_C
                                                                              : node.equals(D) ? RUN_D : RUN_P;
    }

    private static Batch opening(Digest node, long run, boolean padding, List<PlacementEntry> seed) {
        return new Batch(Batch.DIRECT_FORMAT, new BatchId(node, run, 0), padding, seed, null, null, 0, List.of(),
                         List.of(), List.of(), List.of(), List.of(), RegionItems.NONE, Batch.Mark.NONE, 0,
                         seed.isEmpty() ? null : WORLD);
    }

    private ApplyResult open(Digest node, long run, boolean padding, List<PlacementEntry> seed) {
        return apply(opening(node, run, padding, seed));
    }

    private ApplyResult restartNode(Digest node) {
        return open(node, run(node) + 1, false, List.of());
    }

    private ApplyResult apply(Batch batch) {
        var result = maps.apply(OwnershipCodec.decode(OwnershipCodec.encode(batch), WorldKind.DIRECT), ++height);
        var restored = OwnershipMaps.restore(maps.checkpoint(), height, WorldKind.DIRECT);
        assertArrayEquals(maps.checkpoint(), restored.checkpoint(), "a checkpoint holds all of the maps");
        assertArrayEquals(maps.checkpoint(), maps.copy().checkpoint(), "and so does a copy");
        assertEquals(maps.bases(), restored.bases());
        assertEveryKeptBackupIsNamed();
        return result;
    }

    /**
     * A wait, also a stopped region's, is for a first backup or names the one that is kept. {@link OwnershipMaps#base}
     * and what is made of it rest on that.
     */
    private void assertEveryKeptBackupIsNamed() {
        for (var entry : maps.placement().entries()) {
            var hosting = hosting(entry.bubble());
            var wait = hosting.isStopped() ? hosting.stopped() : hosting.awaited();
            assertTrue(wait == null || wait.isNoBackupYet() || wait.backup() != null, () -> "no backup: " + wait);
            maps.base(entry.bubble()); // and so the base can be read, as the takeover of another region does
        }
    }

    private long run(Digest node) {
        return maps.ownership().node(node).orElseThrow().run();
    }

    private Batch batch(Digest node, long run, RegionItems items, Silent... silent) {
        return new Batch(Batch.DIRECT_FORMAT, new BatchId(node, run, ++sequence), false, List.of(), null, 0, List.of(),
                         List.of(), List.of(), List.of(), List.of(silent), items, 0);
    }

    private ApplyResult say(Digest node, RegionItems items) {
        return apply(batch(node, run(node), items));
    }

    private static Keepers keptBy(Digest one, long runOfOne, Digest other, long runOfOther) {
        return new Keepers(Map.of(one, runOfOne, other, runOfOther));
    }

    private static RegionItems confirming(long tick, Keepers keepers, RegionArrival... arrivals) {
        return new RegionItems(new BackupName(tick, 1), keepers, List.of(arrivals), null, List.of());
    }

    private static RegionItems taking(Takeover... takeovers) {
        return new RegionItems(null, Keepers.NONE, List.of(), null, List.of(takeovers));
    }

    private static RegionItems stopping(RegionStop... stops) {
        return new RegionItems(null, Keepers.NONE, List.of(), null, List.of(), List.of(stops), List.of());
    }

    private static RegionItems restarting(RegionRestart... restarts) {
        return new RegionItems(null, Keepers.NONE, List.of(), null, List.of(), List.of(), List.of(restarts));
    }

    /** Two other nodes with an open run, in node order, or all there are. */
    private Keepers keepersFor(Digest node) {
        var runs = new LinkedHashMap<Digest, Long>();
        maps.ownership()
            .nodes()
            .forEach((other, state) -> {
                if (runs.size() < 2 && !other.equals(node) && !state.padding()
                    && maps.ownership().isCurrent(other, state.run())) {
                    runs.put(other, state.run());
                }
            });
        return new Keepers(runs);
    }

    private ApplyResult confirm(Digest node, long tick) {
        return say(node, confirming(tick, keepersFor(node)));
    }

    private RegionArrival arrival(UUID region, long tick) {
        return new RegionArrival(region, hosting(region).epoch(), tick);
    }

    private ApplyResult arrive(Digest node, UUID region, long tick) {
        return say(node, new RegionItems(null, Keepers.NONE, List.of(arrival(region, tick)), null, List.of()));
    }

    /** The node's backup of this tick is confirmed, and it holds the regions: their waits end. */
    private void settle(Digest node, long tick, UUID... regions) {
        assertTaken(confirm(node, tick));
        for (var region : regions) {
            assertTaken(arrive(node, region, tick));
        }
    }

    /** The silent entries of two other members end the node's run. */
    private void evict(Digest node) {
        var silent = new Silent(node, run(node), maps.ownership().node(node).orElseThrow().beats());
        var witnesses = maps.ownership()
                            .nodes()
                            .keySet()
                            .stream()
                            .filter(n -> !n.equals(node) && maps.ownership().isCurrent(n, run(n)))
                            .toList();
        for (var witness : witnesses) {
            if (!maps.ownership().isEvicted(node)) {
                apply(batch(witness, run(witness), RegionItems.NONE, silent));
            }
        }
        assertTrue(maps.ownership().isEvicted(node));
    }

    /** A takeover as the maps give it now: the confirmed backup of the run, all its regions, to one target. */
    private Takeover takeover(Digest dead, long run, Digest target) {
        return Takeovers.of(new Takeovers.Due(dead, run), maps, null, List.of(target));
    }

    private static Takeover takeover(Digest dead, long run, BackupName backup, Digest target, UUID... regions) {
        return new Takeover(dead, run, backup,
                            Arrays.stream(regions).map(r -> new Takeover.Taken(r, target, false)).toList(), List.of(),
                            List.of());
    }

    private ApplyResult takeOver(Digest leader, Takeover takeover) {
        return say(leader, taking(takeover));
    }

    private Hosting hosting(UUID region) {
        return maps.placement().hosting(region).orElseThrow();
    }

    private Digest entryNode(UUID region) {
        return maps.placement().get(region).orElseThrow().node();
    }

    private static BaseName name(Digest node, long run, long tick) {
        return new BaseName(node, run, new BackupName(tick, 1));
    }

    private static Base base(Digest node, long run, long tick, long epoch, Keepers keepers) {
        return new Base(name(node, run, tick), epoch, keepers);
    }

    /** Every other node whose run is open says that it has no copy. */
    private Map<Digest, Long> noCopyAt(Digest host) {
        var answered = new LinkedHashMap<Digest, Long>();
        maps.ownership()
            .nodes()
            .forEach((node, state) -> {
                if (!node.equals(host) && maps.ownership().isCurrent(node, state.run())) {
                    answered.put(node, state.run());
                }
            });
        return answered;
    }

    /** The stop that the region's host asks for as the maps are now. */
    private RegionStop stopOf(UUID region) {
        var wait = hosting(region).awaited();
        return new RegionStop(region, hosting(region).epoch(),
                              new BaseName(wait.from(), wait.run(), wait.backup()), noCopyAt(entryNode(region)));
    }

    private static void assertTaken(ApplyResult result) {
        assertEquals(ApplyResult.Status.APPLIED, result.status());
        assertEquals(List.of(), result.regionsSkipped());
    }

    private static void assertSkipped(ApplyResult result, ApplyResult.RegionSkipReason... reasons) {
        assertEquals(ApplyResult.Status.APPLIED, result.status(), "a refused item does not refuse the batch");
        assertEquals(List.of(reasons), result.regionsSkipped().stream().map(ApplyResult.RegionSkipped::reason).toList());
    }

    /**
     * A's backup of tick 1 is confirmed, kept by B and C, with A1 and A2 in it. A is put out, and D has both regions and
     * waits for that backup.
     */
    private void takenByD() {
        start(B, C, D);
        assertTaken(say(A, confirming(1, keptBy(B, RUN_B, C, RUN_C))));
        assertTaken(arrive(A, A1, 1));
        assertTaken(arrive(A, A2, 1));
        evict(A);
        assertTaken(takeOver(B, takeover(A, RUN_A, D)));
    }

    /** And both keepers have started again: nobody has the copy. */
    private void lost() {
        takenByD();
        restartNode(B);
        restartNode(C);
    }

    private void stopped() {
        lost();
        assertTaken(say(D, stopping(stopOf(A1))));
    }

    private static Keepers byBandC() {
        return keptBy(B, RUN_B, C, RUN_C);
    }

    // Takeover.

    /** Directory: aBackupFromBeforeATakeoverIsRefused; DirectNodeTest: onlyTheConfirmedBackupIsUsed. */
    @Test
    void onlyTheConfirmedBackupIsTaken() {
        start(B, C, D);
        assertTaken(say(A, confirming(1, byBandC())));
        arrive(A, A1, 1);
        arrive(A, A2, 1);
        assertTaken(say(A, confirming(3, byBandC())));
        evict(A);

        var older = takeover(A, RUN_A, new BackupName(1, 1), D, A1, A2);
        assertSkipped(takeOver(B, older), OLD_BACKUP);
        assertSkipped(takeOver(B, takeover(A, RUN_A, null, D, A1, A2)), OLD_BACKUP);
        assertSkipped(takeOver(B, takeover(A, RUN_A, new BackupName(4, 1), D, A1, A2)), NOT_CONFIRMED);
        assertSkipped(takeOver(B, takeover(A, RUN_A, new BackupName(3, 2), D, A1, A2)), NOT_CONFIRMED);
        assertEquals(A, entryNode(A1));

        assertEquals(new BackupName(3, 1), takeover(A, RUN_A, D).backup(), "it names the one that the maps confirm");
        // What a member found of the run is not asked: the new hosts fetch each region's base by its name.
        var found = new Backup(A, RUN_A, new BackupName(9, 1), List.of(new RegionState(A1, 1, List.of())), List.of(),
                               List.of());
        assertEquals(takeover(A, RUN_A, D),
                     Takeovers.of(new Takeovers.Due(A, RUN_A), maps, found, List.of(D)));
        assertTaken(takeOver(B, takeover(A, RUN_A, new BackupName(3, 1), D, A1, A2)));
        for (var region : List.of(A1, A2)) {
            assertEquals(D, entryNode(region));
            assertEquals(2, hosting(region).epoch());
            assertEquals(SourceRun.of(RUN_D), hosting(region).run());
            var wait = hosting(region).awaited();
            assertTrue(wait.held());
            assertEquals(Optional.of(base(A, RUN_A, 3, 1, byBandC())), maps.base(region), "with its keepers");
        }
    }

    /** A backup of another run of the node is not the taken run's (DirectNodeTest: aTakeoverTakesNoBackupOfAnotherRun). */
    @Test
    void aTakeoverTakesNoBackupOfAnotherRun() {
        start(B, C, D);
        restartNode(A);
        assertTaken(say(A, confirming(2, byBandC())));
        var named = takeover(A, RUN_A, new BackupName(2, 1), D, A1, A2);
        assertSkipped(takeOver(B, named), NOT_CONFIRMED);
        assertNull(takeover(A, RUN_A, D).backup(), "the run that hosts the regions confirmed none");
        assertTaken(takeOver(B, takeover(A, RUN_A, D)));
    }

    /**
     * Nothing was ever confirmed for the regions of the dead run: they have accepted nothing, so their new host begins
     * them empty, and they owe nobody a report (RDR-027, step 3).
     */
    @Test
    void aRegionThatHadNoBaseIsGivenToStartEmpty() {
        start(B, C, D);
        evict(A);
        assertTaken(takeOver(B, takeover(A, RUN_A, D)));
        for (var region : List.of(A1, A2)) {
            assertEquals(D, entryNode(region));
            assertTrue(hosting(region).awaited().isNoBackupYet());
            assertEquals(Optional.empty(), maps.base(region));
            assertEquals(Set.of(), hosting(region).awaited().without(), "it owes and is owed no report");
        }
        settle(D, 1, A1);
        assertNull(hosting(A1).awaited());
    }

    /**
     * The new host confirms a backup before it has arrived, and then fails too. What it confirmed need not hold the
     * region: the region is still started from the old base, and a sender may forget an entity only once the base of the
     * region is the new host's own backup.
     */
    @Test
    void aHostThatFailsAfterItsConfirmationAndBeforeItsArrivalIsNotTheBase() {
        takenByD();
        var old = Optional.of(base(A, RUN_A, 1, 1, byBandC()));
        assertTaken(say(D, confirming(5, byBandC())));
        assertEquals(old, maps.base(A1), "confirmed is not arrived");
        evict(D);
        assertTaken(takeOver(B, takeover(D, RUN_D, C)));
        assertEquals(C, entryNode(A1));
        assertEquals(old, maps.base(A1));
        assertEquals(3, hosting(A1).epoch());

        settle(C, 7, A1);
        assertEquals(Optional.of(base(C, RUN_C, 7, 3, keepersFor(C))), maps.base(A1));
    }

    /**
     * A region that never had a base has none until its arrival. A host that fails between the confirmation of its
     * backup and that arrival leaves nothing to start from: the next host starts the region empty again, and no report
     * of it is owed, to this takeover or to the one after it.
     */
    @Test
    void aHostThatFailsBetweenConfirmationAndArrivalLeavesARegionWithoutABaseEmpty() {
        start(B, C, D);
        settle(A, 1, A1); // the backup is confirmed; A1 has arrived and A2 has not
        assertEquals(Optional.empty(), maps.base(A2));

        evict(A);
        assertTaken(takeOver(B, takeover(A, RUN_A, D)));
        assertTrue(hosting(A2).awaited().isNoBackupYet());
        assertEquals(Optional.empty(), maps.base(A2));
        assertEquals(Set.of(A2, B1, C1), hosting(A1).awaited().without(), "A2 owes no report");

        assertTaken(confirm(D, 3)); // and D fails too, before an arrival
        evict(D);
        assertTaken(takeOver(B, takeover(D, RUN_D, C)));
        assertEquals(C, entryNode(A2));
        assertEquals(3, hosting(A2).epoch());
        assertTrue(hosting(A2).awaited().isNoBackupYet());
        assertEquals(Optional.empty(), maps.base(A2));
        assertEquals(Set.of(A2, B1, C1), hosting(A1).awaited().without());
    }

    /** Each region has the base that it was last started from, or its host's own (Directory: "each keeps its base"). */
    @Test
    void aSecondTakeoverKeepsForEachRegionItsOwnBase() {
        takenByD();
        assertTaken(say(D, confirming(5, byBandC(), arrival(A1, 5))));
        assertEquals(Optional.of(base(D, RUN_D, 5, 2, byBandC())), maps.base(A1));
        var ofA = Optional.of(base(A, RUN_A, 1, 1, byBandC()));
        assertEquals(ofA, maps.base(A2));

        evict(D);
        assertTaken(takeOver(B, takeover(D, RUN_D, C)));
        assertEquals(Optional.of(base(D, RUN_D, 5, 2, byBandC())), maps.base(A1));
        assertEquals(ofA, maps.base(A2));
    }

    /**
     * The entry that gives a region says which regions had no base then. A later entry looks anew (Directory:
     * aRegionWithoutABackupIsTakenOver).
     */
    @Test
    void theEntryThatGivesARegionNamesTheRegionsThatHaveNoBase() {
        start(B, C, D);
        settle(A, 1, A1);
        evict(A);
        assertTaken(takeOver(B, takeover(A, RUN_A, D)));
        assertEquals(Set.of(A2, B1, C1), hosting(A1).awaited().without());

        settle(B, 1, B1);
        evict(D);
        assertTaken(takeOver(B, takeover(D, RUN_D, C)));
        assertEquals(Set.of(A2, C1), hosting(A1).awaited().without(), "B1 has a base now");
    }

    /** DirectNodeTest: aTakeoverNamesAllRegionsOfTheNode. */
    @Test
    void aTakeoverNamesAllTheRegionsOfTheRun() {
        start(B, C, D);
        settle(A, 1, A1, A2);
        evict(A);
        var backup = new BackupName(1, 1);
        assertSkipped(takeOver(B, takeover(A, RUN_A, backup, D, A1)), OTHER_REGIONS);
        assertSkipped(takeOver(B, takeover(A, RUN_A, backup, D, A1, A2, B1)), OTHER_REGIONS);
        assertTaken(takeOver(B, takeover(A, RUN_A, backup, D, A1, A2)));
    }

    /**
     * r of k goes to h, k is back, h fails, r goes back to k, and then the first takeover of k's first run comes once
     * more (the course of the review of PR 559). That run hosts nothing now.
     */
    @Test
    void aLateTakeoverOfAnEarlierRunFindsNothingOfIt() {
        start(B, C, D);
        settle(A, 1, A1, A2);
        evict(A);
        var first = takeover(A, RUN_A, D);
        assertTaken(takeOver(B, first));
        open(A, RUN_A + 1, false, List.of());
        settle(D, 2, A1, A2);
        evict(D);
        assertTaken(takeOver(B, takeover(D, RUN_D, A)));
        assertSkipped(takeOver(B, first), OTHER_REGIONS);
        assertEquals(A, entryNode(A1));
        assertEquals(SourceRun.of(RUN_A + 1), hosting(A1).run());
        assertEquals(3, hosting(A1).epoch());
    }

    /** It is due as long as the maps name the run, so the leader makes it again, also the next leader. */
    @Test
    void aRefusedTakeoverIsMadeAgainAlsoByTheNextLeader() {
        start(B, C, D);
        settle(A, 1, A1, A2);
        evict(A);
        var due = new Takeovers.Due(A, RUN_A);
        var leader = leaderOf(due);
        assertSkipped(takeOver(leader, takeover(A, RUN_A, null, leader, A1, A2)), OLD_BACKUP);
        assertEquals(List.of(due), Takeovers.due(leader, maps));

        evict(leader);
        var next = leaderOf(due);
        assertNotEquals(leader, next);
        assertTaken(takeOver(next, takeover(A, RUN_A, next)));
        assertEquals(List.of(), Takeovers.due(next, maps).stream().filter(due::equals).toList());
    }

    private Digest leaderOf(Takeovers.Due due) {
        var leaders = maps.ownership()
                          .nodes()
                          .keySet()
                          .stream()
                          .filter(n -> Takeovers.due(n, maps).contains(due))
                          .toList();
        assertEquals(1, leaders.size(), leaders.toString());
        return leaders.getFirst();
    }

    /** A direct world has no states and no corrections, and its new host has nothing of the region yet. */
    @Test
    void aTakeoverOfADirectWorldCarriesNothingOfTheLoggedWay() {
        start(B, C);
        var backup = new BackupName(1, 1);
        var taken = List.of(new Takeover.Taken(A1, B, false));
        var broken = new LinkedHashMap<String, Takeover>();
        broken.put("arrived", new Takeover(A, RUN_A, backup, List.of(new Takeover.Taken(A1, B, true)), List.of(),
                                           List.of()));
        broken.put("a correction", new Takeover(A, RUN_A, backup, taken, List.of(new Correction("e", 1, A1)),
                                                List.of()));
        broken.put("a state", new Takeover(A, RUN_A, backup, taken, List.of(),
                                           List.of(new Takeover.Owed("e", 1, new EntityState(new Point3d(1, 2, 3), null, null, 0f, 0L, null, null, null)))));
        var before = maps.checkpoint();
        broken.forEach((what, takeover) -> {
            var batch = batch(B, RUN_B, taking(takeover));
            var bytes = OwnershipCodec.encode(batch);
            assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(bytes, WorldKind.DIRECT), what);
            assertThrows(IllegalArgumentException.class, () -> maps.apply(batch, height + 1), what);
            assertArrayEquals(before, maps.checkpoint(), what);
        });
    }

    // Stop.

    /**
     * The new host asks, and every run that could have a copy is over or has said no (Directory:
     * aRegionIsStoppedOnlyIfItsBackupCountsAsLost). The stop takes the host, the run and the wait, and keeps the epoch,
     * the base with its keepers, and the epoch at which the base's run had the region.
     */
    /**
     * Placement is fixed in a direct world (RDR-027): a batch with a region move is not one of its log. Taken, it would
     * leave a wait that names no backup.
     */
    @Test
    void aRegionDoesNotMoveInADirectWorld() {
        start(B, C);
        settle(B, 7, B1);
        var before = maps.checkpoint();
        var move = batch(B, run(B), new RegionItems(null, Keepers.NONE, List.of(),
                                                    new RegionMove(C, List.of(new RegionMove.Given(
                                                    B1, hosting(B1).epoch())), List.of()), List.of()));

        assertThrows(IllegalArgumentException.class, () -> maps.apply(move, height + 1));
        assertThrows(IllegalArgumentException.class,
                     () -> OwnershipCodec.decode(OwnershipCodec.encode(move), WorldKind.DIRECT));

        assertArrayEquals(before, maps.checkpoint());
        assertEveryKeptBackupIsNamed();
    }

    @Test
    void aStopTakesHostRunAndWaitAndKeepsTheBase() {
        lost();
        var was = hosting(A1);
        var result = say(D, stopping(stopOf(A1)));
        assertTaken(result);
        var now = hosting(A1);
        assertTrue(now.isStopped());
        assertEquals(SourceRun.none(), now.run());
        assertNull(now.awaited());
        assertEquals(was.epoch(), now.epoch());
        assertEquals(new Hosting.Wait(A, RUN_A, 1, 1, true, new BackupName(1, 1), byBandC()), now.stopped());
        assertEquals(Optional.of(base(A, RUN_A, 1, 1, byBandC())), maps.base(A1));
        assertEquals(name(A, RUN_A, 1), maps.bases().get(A1));
        assertEquals(List.of(new ApplyResult.RegionChange(A1, D, was, D, now)), result.regions());

        assertEquals(List.of(A1), maps.placement().stopped());
        assertEquals(List.of(A1), maps.placement().stoppedFrom(A, RUN_A));
        assertEquals(List.of(), maps.placement().stoppedFrom(A, RUN_A + 1));
        assertEquals(List.of(A2), maps.placement().hostedBy(D, RUN_D));
        assertEquals(List.of(A2), maps.placement().placedOn(D).stream().map(PlacementEntry::bubble).toList());
        assertEquals(List.of(A2), maps.placement().awaitedFrom(A, RUN_A));
        assertEquals(List.of(), maps.placement().unopened());
    }

    /** The base of a stopped region stays named, so its keepers go on keeping it and the maps keep its confirmation. */
    @Test
    void theBaseOfAStoppedRegionStaysNamed() {
        lost();
        assertTaken(say(D, stopping(stopOf(A1))));
        assertTaken(say(D, stopping(stopOf(A2))));
        assertEquals(List.of(), maps.placement().hostedBy(A, RUN_A));
        assertEquals(List.of(), maps.placement().awaitedFrom(A, RUN_A));
        assertTrue(maps.names(A, RUN_A));
        assertEquals(Optional.of(new BackupName(1, 1)), maps.ownership().confirmed(A, RUN_A));
    }

    @Test
    void onlyTheHostInItsRunThatStillWaitsForThatBaseMayAsk() {
        lost();
        var good = stopOf(A1);
        assertSkipped(say(B, stopping(good)), NOT_HOST);
        assertSkipped(say(D, stopping(new RegionStop(A1, 3, good.base(), good.answered()))), NOT_HOST);
        assertSkipped(say(D, stopping(new RegionStop(A1, 2, name(A, RUN_A, 2), good.answered()))), OTHER_BASE);
        assertSkipped(say(D, stopping(new RegionStop(A1, 2, name(C, RUN_A, 1), good.answered()))), OTHER_BASE);
        assertSkipped(say(D, stopping(new RegionStop(A1, 2, name(A, RUN_A + 1, 1), good.answered()))), OTHER_BASE);
        assertSkipped(say(D, stopping(new RegionStop(new UUID(0, 9), 2, good.base(), good.answered()))), NOT_HOST);
        assertSkipped(say(B, stopping(new RegionStop(B1, hosting(B1).epoch(), good.base(), good.answered()))), NOT_HOST);
        assertSkipped(say(C, stopping(new RegionStop(C1, 1, good.base(), Map.of()))), NOT_HOST);

        // The host is another run of D: it does not host the region.
        restartNode(D);
        assertSkipped(say(D, stopping(new RegionStop(A1, 2, good.base(), noCopyAt(D)))), NOT_HOST);
        assertFalse(hosting(A1).isStopped());
    }

    @Test
    void aRegionThatHasArrivedIsNotStopped() {
        lost();
        var stop = stopOf(A1);
        assertTaken(say(D, confirming(2, keepersFor(D), arrival(A1, 2))));
        assertSkipped(say(D, stopping(stop)), NOT_AWAITED);
        assertFalse(hosting(A1).isStopped());
    }

    @Test
    void aRegionThatWaitsForItsFirstBackupIsNotStopped() {
        start(B, C);
        assertSkipped(say(B, stopping(new RegionStop(B1, 1, name(B, RUN_B, 1), noCopyAt(B)))), NOT_AWAITED);
    }

    /** A node with an open run that has not said no may have a copy. */
    @Test
    void aStopNamesEveryOtherNodeWithAnOpenRun() {
        lost();
        var good = stopOf(A1);
        assertEquals(Map.of(B, RUN_B + 1, C, RUN_C + 1), good.answered(), "D asks, and A is out");
        var without = new LinkedHashMap<>(good.answered());
        without.remove(C);
        assertSkipped(say(D, stopping(new RegionStop(A1, 2, good.base(), without))), UNANSWERED);
        without.put(C, RUN_C);
        assertSkipped(say(D, stopping(new RegionStop(A1, 2, good.base(), without))), UNANSWERED);

        // A padding member has an open run too.
        open(P, RUN_P, true, List.of());
        assertSkipped(say(D, stopping(good)), UNANSWERED);
        assertTaken(say(D, stopping(stopOf(A1))));
    }

    /** A keeper whose run is open has the copy, so the host has to go on asking it (RDR-027, step 3). */
    @Test
    void thereIsNoStopWhileANamedKeeperHasItsRun() {
        takenByD();
        assertSkipped(say(D, stopping(stopOf(A1))), KEEPER_OPEN);
        restartNode(B);
        assertSkipped(say(D, stopping(stopOf(A1))), KEEPER_OPEN);
        evict(C);
        assertTaken(say(D, stopping(stopOf(A1))));
    }

    /** The new host was a keeper of the dead node, as the second of two nodes often is. It has the copy itself. */
    @Test
    void aHostThatIsANamedKeeperInThisRunDoesNotStopTheRegion() {
        start(B, C, D);
        settle(A, 1, A1, A2);
        evict(A);
        var keepers = maps.ownership().confirmation(A, RUN_A).orElseThrow().keepers().runs().keySet();
        var keeper = keepers.iterator().next();
        assertTaken(takeOver(keepers.stream().reduce((a, b) -> b).orElseThrow(), takeover(A, RUN_A, keeper)));
        keepers.stream().filter(k -> !k.equals(keeper)).forEach(this::restartNode);
        assertEquals(keeper, entryNode(A1));
        assertSkipped(say(keeper, stopping(stopOf(A1))), KEEPER_OPEN);
    }

    /** The log decides each batch once, so a request counts once (Directory: aRequestIsDecidedOnce). */
    @Test
    void aStopIsDecidedOnce() {
        lost();
        var stop = batch(D, RUN_D, stopping(stopOf(A1)));
        assertTaken(apply(stop));
        assertEquals(ApplyResult.Status.ALREADY_APPLIED, apply(stop).status());
        assertTrue(hosting(A1).isStopped());
        assertSkipped(say(D, stopping(new RegionStop(A1, 2, name(A, RUN_A, 1), noCopyAt(D)))), NOT_HOST);
    }

    @Test
    void aRefusedStopDoesNotCountLater() {
        takenByD();
        restartNode(B);
        var early = batch(D, RUN_D, stopping(new RegionStop(A1, 2, name(A, RUN_A, 1), noCopyAt(D))));
        assertSkipped(apply(early), KEEPER_OPEN);
        evict(C);
        // Now the same words would be taken, but not the same batch.
        assertEquals(ApplyResult.Status.ALREADY_APPLIED, apply(early).status());
        assertFalse(hosting(A1).isStopped());
        assertTaken(say(D, stopping(stopOf(A1))));
    }

    /** A host that has read the refusal may start the region; a copy of its request that comes late changes nothing. */
    @Test
    void aSecondCopyOfARefusedStopAfterTheStartChangesNothing() {
        takenByD();
        var refused = batch(D, RUN_D, stopping(stopOf(A1)));
        assertSkipped(apply(refused), KEEPER_OPEN);
        settle(D, 2, A1);
        restartNode(B);
        restartNode(C);
        assertEquals(ApplyResult.Status.ALREADY_APPLIED, apply(refused).status());
        assertFalse(hosting(A1).isStopped());
        assertEquals(D, entryNode(A1));
    }

    @Test
    void aRefusedStopSkipsOnlyItself() {
        takenByD();
        var result = say(D, new RegionItems(new BackupName(2, 1), keepersFor(D), List.of(arrival(A2, 2)), null,
                                            List.of(), List.of(stopOf(A1)), List.of()));
        assertSkipped(result, KEEPER_OPEN);
        assertEquals(Optional.of(new BackupName(2, 1)), maps.ownership().confirmed(D, RUN_D));
        assertNull(hosting(A2).awaited());
    }

    /** An arrival in the batch that asks for a stop of the same region counts first: the region has it. */
    @Test
    void anArrivalInTheSameBatchComesBeforeAStop() {
        lost();
        var result = say(D, new RegionItems(new BackupName(2, 1), keepersFor(D), List.of(arrival(A1, 2)), null,
                                            List.of(), List.of(stopOf(A1)), List.of()));
        assertSkipped(result, NOT_AWAITED);
        assertFalse(hosting(A1).isStopped());
        assertNull(hosting(A1).awaited());
    }

    /** A batch of a run that is closed when it comes is refused whole (the addenda's red test). */
    @Test
    void aBatchOfAClosedRunIsRefusedWhole() {
        lost();
        var late = batch(D, RUN_D, new RegionItems(new BackupName(2, 1), keepersFor(D), List.of(arrival(A2, 2)), null,
                                                   List.of(), List.of(stopOf(A1)), List.of()));
        restartNode(D);
        var before = maps.checkpoint();
        assertEquals(ApplyResult.Status.CLOSED_RUN, apply(late).status());
        assertArrayEquals(before, maps.checkpoint());
        var unopened = batch(D, RUN_D + 7, stopping(stopOf(A1)));
        assertEquals(ApplyResult.Status.NOT_CURRENT_RUN, apply(unopened).status());
    }

    /**
     * A stopped region has no host: the opening of its last one does not take it back, no takeover names it, and a run
     * of which only stopped regions are left has nothing to take over (Directory: aTakeoverLeavesAStoppedRegionOut).
     */
    @Test
    void aStoppedRegionIsAdoptedByNoOpeningAndTakenOverByNobody() {
        stopped();
        restartNode(D);
        assertTrue(hosting(A1).isStopped());
        assertEquals(SourceRun.none(), hosting(A1).run());

        var backup = maps.ownership().confirmed(D, RUN_D).orElse(null);
        assertSkipped(takeOver(B, takeover(D, RUN_D, backup, B, A1, A2)), OTHER_REGIONS);
        assertTaken(takeOver(B, takeover(D, RUN_D, backup, B, A2)));
        assertTrue(hosting(A1).isStopped());
    }

    @Test
    void aRunOfWhichOnlyStoppedRegionsAreLeftIsNotDue() {
        lost();
        assertTaken(say(D, stopping(stopOf(A1), stopOf(A2))));
        evict(D);
        for (var node : List.of(B, C)) {
            assertTrue(Takeovers.due(node, maps).stream().noneMatch(d -> d.node().equals(D) || d.node().equals(A)));
        }
    }

    /** A stopped region weighs nothing on its last host when a takeover shares out regions. */
    @Test
    void aStoppedRegionIsNoLoadOfItsLastHost() {
        lost();
        assertTaken(say(D, stopping(stopOf(A1), stopOf(A2))));
        // D is the last host of two stopped regions and hosts none; B's entry names it for one.
        assertEquals(Map.of(C1, D), Takeovers.share(List.of(C1), maps, List.of(B, D)));
    }

    /** The stopped region's last host may not be a member that hosts: nothing is reported for it. */
    @Test
    void aStoppedRegionMakesNoPaddingConflict() {
        stopped();
        var result = open(D, RUN_D + 1, true, List.of());
        assertEquals(List.of(A2), result.paddingConflicts().stream().map(ApplyResult.PaddingConflict::bubble).toList());
    }

    // What a node of the world has.

    /** A state for a stopped region goes nowhere, and the node has nothing of it to run. */
    @Test
    void theRegionStatesOfANodeTakeNothingForAStoppedRegion() {
        stopped();
        var states = new RegionStates(B);
        assertFalse(states.has(A1, hosting(A1)));
        assertFalse(states.receive(C, run(C), new RegionState(A1, hosting(A1).epoch(), List.of()), maps));
    }

    /** A copy of the base that a node has fetched stays with it while the region is stopped, for a restart. */
    @Test
    void aFetchedBaseOfAStoppedRegionStaysForARestart() {
        stopped();
        assertTaken(say(D, stopping(stopOf(A2))));
        var states = new RegionStates(B);
        states.receive(new Backup(A, RUN_A, new BackupName(1, 1), List.of(), List.of(), List.of()));
        states.applied(say(B, RegionItems.NONE), maps, run(B), r -> List.of(), new HandoverStates(B));
        var restart = new RegionRestart(A1, 2, name(A, RUN_A, 1), B);
        assertTaken(say(C, restarting(restart)));
        assertEquals(List.of(), states.missing(maps, run(B)));
    }

    // Restart.

    /** Directory: anOperatorStartsAStoppedRegionOnce. */
    @Test
    void aStoppedRegionStartsAgainOnceFromTheBaseThatItWasStoppedOn() {
        stopped();
        var restart = new RegionRestart(A1, 2, name(A, RUN_A, 1), C);
        var result = say(B, restarting(restart));
        assertTaken(result);
        var now = hosting(A1);
        assertFalse(now.isStopped());
        assertEquals(C, entryNode(A1));
        assertEquals(SourceRun.of(RUN_C + 1), now.run());
        assertEquals(3, now.epoch());
        var wait = now.awaited();
        assertTrue(wait.held());
        assertEquals(Optional.of(base(A, RUN_A, 1, 1, byBandC())), maps.base(A1));
        assertEquals(List.of(A1), result.regions().stream().map(ApplyResult.RegionChange::region).toList());
        assertEquals(List.of(), maps.placement().stopped());
        assertSkipped(say(B, restarting(restart)), NOT_STOPPED);
    }

    /** One that comes before the stop, or names another stop of the region, does not count. */
    @Test
    void aRestartNamesTheStopThatItIsFor() {
        lost();
        var early = new RegionRestart(A1, 2, name(A, RUN_A, 1), C);
        assertSkipped(say(B, restarting(early)), NOT_STOPPED);
        assertSkipped(say(B, restarting(new RegionRestart(new UUID(0, 9), 2, name(A, RUN_A, 1), C))), NOT_STOPPED);
        assertTaken(say(D, stopping(stopOf(A1))));
        assertSkipped(say(B, restarting(new RegionRestart(A1, 2, name(A, RUN_A, 2), C))), OTHER_BASE);
        assertSkipped(say(B, restarting(new RegionRestart(A1, 2, name(C, RUN_A, 1), C))), OTHER_BASE);
        assertSkipped(say(B, restarting(new RegionRestart(A1, 2, name(A, RUN_A + 1, 1), C))), OTHER_BASE);
        assertSkipped(say(B, restarting(new RegionRestart(A1, 1, name(A, RUN_A, 1), C))), NOT_STOPPED);
        assertTaken(say(B, restarting(early)));

        // C has no copy either and stops it again, with the new epoch and the same base.
        assertTaken(say(C, stopping(stopOf(A1))));
        assertEquals(3, hosting(A1).epoch());
        assertSkipped(say(B, restarting(early)), NOT_STOPPED);
        assertTaken(say(B, restarting(new RegionRestart(A1, 3, name(A, RUN_A, 1), B))));
        assertEquals(4, hosting(A1).epoch());
        assertEquals(Optional.of(base(A, RUN_A, 1, 1, byBandC())), maps.base(A1));
    }

    @Test
    void aStoppedRegionStartsOnlyAtANodeThatMayHost() {
        stopped();
        open(P, RUN_P, true, List.of());
        for (var target : List.of(A, P, World.digest("E"))) {
            assertSkipped(say(B, restarting(new RegionRestart(A1, 2, name(A, RUN_A, 1), target))), TARGET_NOT_OPEN);
        }
        assertTrue(hosting(A1).isStopped());
    }

    /** What a region has accepted since the takeover counts: the restart looks anew at who has no base. */
    @Test
    void aRestartLooksAnewAtWhoHasABase() {
        lost();
        assertEquals(Set.of(B1, C1), hosting(A1).awaited().without());
        assertTaken(say(D, stopping(stopOf(A1))));
        assertTaken(takeOver(B, takeover(B, RUN_B, D)));
        settle(D, 3, B1);
        assertTaken(say(C, restarting(new RegionRestart(A1, 2, name(A, RUN_A, 1), C))));
        assertEquals(Set.of(C1), hosting(A1).awaited().without(), "A2 has its base from A, B1 has one of D now");
    }

    /** The maps apply a batch's stops before its restarts ({@link RegionItems}). */
    @Test
    void aRestartMayFollowItsStopInOneBatch() {
        lost();
        var stop = stopOf(A1);
        var restart = new RegionRestart(A1, 2, stop.base(), C);
        assertTaken(say(D, new RegionItems(null, Keepers.NONE, List.of(), null, List.of(), List.of(stop),
                                           List.of(restart))));
        assertFalse(hosting(A1).isStopped());
        assertEquals(C, entryNode(A1));
        assertEquals(3, hosting(A1).epoch());
        assertEquals(SourceRun.of(run(C)), hosting(A1).run());
        assertEquals(Optional.of(base(A, RUN_A, 1, 1, byBandC())), maps.base(A1));
    }

    /**
     * Between the confirmation of the host's backup and the arrival that rests on it the maps still wait for the old
     * backup, so the log takes a stop: a confirmation names no regions, and the log cannot tell whether the new backup
     * holds this one. The log loses nothing: the region stays stopped on the old backup, and the arrival that comes
     * late is refused. A node must not ask at that point, since it holds the state. The log cannot see that, so keeping
     * the rule is the node's, which a later increment builds.
     */
    @Test
    void aStopBetweenTheHostsConfirmationAndItsArrivalIsTaken() {
        lost();
        var old = maps.base(A1);
        assertTaken(confirm(D, 5));
        var late = new RegionItems(null, Keepers.NONE, List.of(arrival(A1, 5)), null, List.of());
        assertTaken(say(D, stopping(stopOf(A1))));
        assertTrue(hosting(A1).isStopped());
        assertEquals(old, maps.base(A1));
        assertSkipped(say(D, late), NOT_HOST);
        assertTrue(hosting(A1).isStopped());
        assertEquals(old, maps.base(A1));
    }

    /**
     * The wait that a takeover gives an arrived region is for its host's backup: nothing in that backup is older than the
     * height that it names, and the log takes no backup to be from above its own height.
     */
    @Test
    void theWaitForAnArrivedRegionIsAsOldAsItsBackupAndNoNewerThanTheLog() {
        start(B, C, D);
        settle(A, 1, A1);
        assertTaken(say(B, new RegionItems(new BackupName(1, 1_000_000), keepersFor(B), List.of(arrival(B1, 1)), null,
                                           List.of())));
        evict(A);
        assertTaken(takeOver(C, takeover(A, RUN_A, D)));
        assertEquals(1, hosting(A1).awaited().height(), "the backup's, which is below the log's");
        evict(B);
        assertTaken(takeOver(C, takeover(B, RUN_B, D)));
        assertEquals(height, hosting(B1).awaited().height(), "the log's: the backup claims to be from above it");
    }

    // A node that never began.

    /**
     * A node that the seed places and that never opens a run cannot be put out, and a takeover of a closed run cannot
     * name its regions. The maps say which those are, and the operator's items below name them (RDR-027, "Takeover
     * before a node opens its first run").
     */
    @Test
    void theRegionsOfANodeThatNeverOpenedAreSaidAndTakenOverByNobody() {
        start(B);
        assertEquals(List.of(C1), maps.placement().unopened());
        assertEquals(List.of(), Takeovers.due(A, maps));
        assertEquals(List.of(), Takeovers.due(B, maps));
        var take = takeover(C, RUN_C, null, B, C1);
        assertSkipped(takeOver(B, take), RUN_OPEN);
        open(C, RUN_C, false, List.of());
        assertEquals(List.of(), maps.placement().unopened());
    }

    /** C never opens: the seed gives it C1 and C2. A seeds and opens first, then the others that are named. */
    private void startWithoutC(Digest... others) {
        var seed = new ArrayList<>(regions());
        seed.add(new PlacementEntry(C2, cell(5), C));
        open(A, RUN_A, false, seed);
        for (var node : others) {
            open(node, firstRun(node), node.equals(P), List.of());
        }
    }

    private static RegionItems givingAway(UnopenedTakeover... items) {
        return new RegionItems(null, Keepers.NONE, List.of(), null, List.of(), List.of(), List.of(), List.of(items));
    }

    /** The item of the region that C never took up, as the maps have it now. */
    private UnopenedTakeover ofC(UUID region, Digest target) {
        return new UnopenedTakeover(region, C, hosting(region).epoch(), target);
    }

    private RunRule.NodeView view(Digest node) {
        long run = maps.ownership().node(node).map(n -> n.run()).orElse(0L);
        return new RunRule.NodeView(true, node, maps,
                                    new Outbox(run, 1, maps.applications(), List.of(), List.of()),
                                    new HandoverStates(node), new RegionStates(node), Set.of(), true);
    }

    /** The nodes that may run the region, by what the maps hold alone. */
    private List<Digest> runners(UUID region) {
        return Stream.of(A, B, C, D, P)
                                      .filter(node -> RunRule.hosts(region, view(node))
                                                      && view(node).regions().has(region, hosting(region)))
                                      .toList();
    }

    private void assertAwaitsFirstBackupAt(UUID region, Digest host, long epoch) {
        assertEquals(host, entryNode(region));
        assertEquals(epoch, hosting(region).epoch());
        assertEquals(SourceRun.of(run(host)), hosting(region).run());
        assertTrue(hosting(region).awaited().isNoBackupYet());
        assertEquals(Optional.empty(), maps.base(region));
        assertEquals(List.of(), runners(region), "nothing runs there before its arrival");
    }

    private void assertStillOfC(UUID region) {
        assertEquals(C, entryNode(region));
        assertEquals(1, hosting(region).epoch());
    }

    @Test
    void silenceAloneDoesNotTakeAnythingFromANodeThatNeverOpened() {
        startWithoutC(B, D);
        var silent = new Silent(C, RUN_C, 1);
        apply(batch(A, RUN_A, RegionItems.NONE, silent));
        apply(batch(B, RUN_B, RegionItems.NONE, silent));
        apply(batch(D, RUN_D, RegionItems.NONE, new Silent(C, RUN_C, 1, true)));
        assertFalse(maps.ownership().isEvicted(C));
        for (var region : List.of(C1, C2)) {
            assertStillOfC(region);
            assertTrue(hosting(region).run().run().isEmpty());
        }
        assertEquals(List.of(), Takeovers.due(A, maps));
        assertNull(command(B, opened(B), List.of(), Set.of()).newBatch(), "no item unless commanded");
    }

    @Test
    void theOperatorsItemsGiveEachRegionToItsNewHostWhichAwaitsItsFirstBackup() {
        startWithoutC(B, D);
        var result = say(A, givingAway(ofC(C1, B), ofC(C2, D)));
        assertTaken(result);
        assertEquals(List.of(C1, C2), result.regions().stream().map(ApplyResult.RegionChange::region).toList());
        assertAwaitsFirstBackupAt(C1, B, 2);
        assertAwaitsFirstBackupAt(C2, D, 2);
        assertEquals(List.of(), maps.placement().unopened());

        settle(B, 1, C1);
        assertEquals(List.of(B), runners(C1), "its new host, and no other");
        assertEquals(List.of(), runners(C2));
    }

    @Test
    void anOpeningBeforeTheItemsKeepsTheRegions() {
        startWithoutC(B, D);
        var items = givingAway(ofC(C1, B), ofC(C2, D));
        open(C, RUN_C, false, List.of());
        assertSkipped(say(A, items), NOT_UNOPENED, NOT_UNOPENED);
        for (var region : List.of(C1, C2)) {
            assertStillOfC(region);
            assertEquals(SourceRun.of(RUN_C), hosting(region).run());
        }
    }

    @Test
    void anOpeningAfterTheItemsHasNoneOfTheRegionsAndCanStillBeGivenOne() {
        startWithoutC(B, D);
        assertTaken(say(A, givingAway(ofC(C1, B), ofC(C2, D))));
        var seed = new ArrayList<>(regions());
        seed.add(new PlacementEntry(C2, cell(5), C));
        open(C, RUN_C, false, seed); // it carries the seed as it did before; the maps count and not the seed
        assertEquals(List.of(), maps.placement().placedOn(C));
        assertAwaitsFirstBackupAt(C1, B, 2);
        assertAwaitsFirstBackupAt(C2, D, 2);

        evict(D);
        assertTaken(takeOver(A, takeover(D, RUN_D, C)));
        assertAwaitsFirstBackupAt(C2, C, 3);
    }

    @Test
    void anOpeningBetweenTwoBatchesKeepsWhatIsLeftAndGetsNothingBack() {
        startWithoutC(B, D);
        var second = ofC(C2, D);
        assertTaken(say(A, givingAway(ofC(C1, B))));
        open(C, RUN_C, false, List.of());
        assertSkipped(say(A, givingAway(second)), NOT_UNOPENED);
        assertAwaitsFirstBackupAt(C1, B, 2);
        assertStillOfC(C2);
        assertEquals(SourceRun.of(RUN_C), hosting(C2).run());
        assertEquals(List.of(C2), maps.placement().placedOn(C).stream().map(PlacementEntry::bubble).toList());
    }

    @Test
    void aRefusedItemSkipsOnlyItself() {
        startWithoutC(B, D);
        var good = ofC(C1, B);
        var unknown = new UnopenedTakeover(new UUID(0, 9), C, 1, B);
        var stale = new UnopenedTakeover(C2, C, 2, B);
        var ofAnother = new UnopenedTakeover(C2, World.digest("E"), 1, B);
        var result = say(A, givingAway(unknown, stale, good, ofAnother));
        assertEquals(List.of(new ApplyResult.RegionSkipped(unknown, NOT_HOST),
                             new ApplyResult.RegionSkipped(stale, NOT_HOST),
                             new ApplyResult.RegionSkipped(ofAnother, NOT_HOST)), result.regionsSkipped());
        assertEquals(List.of(C1), result.regions().stream().map(ApplyResult.RegionChange::region).toList());
        assertAwaitsFirstBackupAt(C1, B, 2);
        assertStillOfC(C2);
    }

    @Test
    void aRepeatOfAnItemFailsAlsoThroughAnotherNode() {
        startWithoutC(B, D);
        var item = ofC(C1, B);
        assertTaken(say(A, givingAway(item)));
        assertSkipped(say(D, givingAway(item)), NOT_HOST);
        assertAwaitsFirstBackupAt(C1, B, 2);
    }

    /** The submitter gets the region of a target that is not fit, and only if it is fit itself. */
    @Test
    void anItemWithATargetThatIsNotFitGoesToTheSubmitterIfThatOneIs() {
        startWithoutC(B, D, P);
        assertTaken(say(B, givingAway(ofC(C1, P))));
        assertAwaitsFirstBackupAt(C1, B, 2);

        evict(D);
        assertSkipped(say(P, givingAway(ofC(C2, D))), TARGET_NOT_OPEN);
        assertSkipped(say(P, givingAway(ofC(C2, C))), TARGET_NOT_OPEN);
        assertStillOfC(C2);
        assertTaken(say(A, givingAway(ofC(C2, C))));
        assertAwaitsFirstBackupAt(C2, A, 2);
    }

    /**
     * A new host that fails before its first confirmation left nothing: the region starts empty at the next one, and it
     * owes no report to that takeover, which names it among those without a base.
     */
    @Test
    void theNewHostMayFailBeforeItsFirstConfirmation() {
        startWithoutC(B, D);
        assertTaken(say(A, confirming(1, keptBy(B, RUN_B, D, RUN_D))));
        assertTaken(arrive(A, A1, 1));
        assertTaken(arrive(A, A2, 1));
        assertTaken(say(A, givingAway(ofC(C1, A))));
        evict(A);
        assertTaken(takeOver(B, takeover(A, RUN_A, D)));
        assertAwaitsFirstBackupAt(C1, D, 3);
        assertEquals(Set.of(B1, C1, C2), hosting(A1).awaited().without(),
                     "C1, which was given away and never confirmed, owes no report like the others without a base");
    }

    /** A region that was taken over or stopped has a base: no such item takes it, whatever node it names. */
    @Test
    void anItemTakesNoRegionThatHasABase() {
        takenByD();
        var held = new UnopenedTakeover(A1, D, hosting(A1).epoch(), B);
        assertSkipped(say(B, givingAway(held)), NOT_UNOPENED);
        restartNode(B);
        restartNode(C);
        assertTaken(say(D, stopping(stopOf(A1))));
        var before = hosting(A1);
        var stopped = new UnopenedTakeover(A1, D, hosting(A1).epoch(), B);
        assertSkipped(say(B, givingAway(stopped)), NOT_UNOPENED);
        assertEquals(before, hosting(A1), "it stays stopped on its backup");
    }

    /** A direct world is loaded from no save: a seed that names one is refused whole, so no item meets a load. */
    @Test
    void thereIsNoLoadForAnItemToMeet() {
        var seed = opening(A, RUN_A, false, regions());
        var loading = new Batch(Batch.DIRECT_FORMAT, seed.id(), false, seed.placement(), World.digest("save"), null, 0,
                                List.of(), List.of(), List.of(), List.of(), List.of(), RegionItems.NONE,
                                Batch.Mark.NONE, 0, WORLD);
        assertEquals(ApplyResult.Status.REFUSED, apply(loading).status());
        assertFalse(maps.isLoading());
        assertFalse(maps.placement().isSeeded());
    }

    private Batch givingAwayBoth() {
        return batch(A, RUN_A, givingAway(new UnopenedTakeover(C1, C, 1, B), new UnopenedTakeover(C2, C, 1, D)));
    }

    @Test
    void theItemsOfANodeThatNeverOpenedComeBackFromTheirBytes() {
        var batch = givingAwayBoth();
        assertEquals(batch, OwnershipCodec.decode(OwnershipCodec.encode(batch), WorldKind.DIRECT));
    }

    @Test
    void anItemThatIsNotWholeDoesNotDecode() throws InvalidProtocolBufferException {
        var batch = givingAwayBoth();
        var item = BatchRecord.parseFrom(OwnershipCodec.encode(batch)).getRegions().getUnopened(0);
        var broken = new LinkedHashMap<String, UnaryOperator<RegionItemsRecord.Builder>>();
        broken.put("of no region", r -> r.setUnopened(0, item.toBuilder().clearRegion()));
        broken.put("of no absent node", r -> r.setUnopened(0, item.toBuilder().clearAbsent()));
        broken.put("to no node", r -> r.setUnopened(0, item.toBuilder().clearTarget()));
        for (var one : broken.entrySet()) {
            var bytes = regionsChanged(batch, one.getValue());
            assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(bytes, WorldKind.DIRECT),
                         one.getKey());
        }
    }

    @Test
    void noOpeningBatchAndNoLoggedBatchHoldsSuchAnItem() throws InvalidProtocolBufferException {
        var batch = givingAwayBoth();
        var record = BatchRecord.parseFrom(OwnershipCodec.encode(batch));
        var first = record.toBuilder().setSequence(0).build().toByteArray();
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(first, WorldKind.DIRECT));
        var logged = new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 1), false, List.of(), null, 0, List.of(), List.of(),
                               List.of(), List.of(), List.of(), batch.regions(), 0);
        var bytes = OwnershipCodec.encode(logged);
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(bytes));
        assertThrows(IllegalArgumentException.class, () -> new OwnershipMaps().apply(logged, 1));
    }

    // What a node submits on the operator's command.

    private SubmitRule.Decision command(Digest node, Outbox outbox, List<Digest> absent, Set<BatchId> ended) {
        return command(node, outbox, absent, ended, Set.of(A, B, C, D, P), 4);
    }

    private SubmitRule.Decision command(Digest node, Outbox outbox, List<Digest> absent, Set<BatchId> ended,
                                        Set<Digest> members, int maxUndecided) {
        var reporting = new Outbox(outbox.run(), outbox.nextSequence(), maps.applications(), outbox.undecided(),
                                   outbox.heldRemovals());
        var view = new RunRule.NodeView(true, node, maps, reporting, new HandoverStates(node), new RegionStates(node),
                                        Set.of(), true);
        return SubmitRule.decide(
        new SubmitRule.Inputs(view, new CreatedEntities(new TestClock(1000L)).snapshot(), Map.of(), false, List.of(),
                              null, outbox.run(), null, 1, List.of(), List.of(), new ArrayList<>(), null,
                              RegionsToGive.Now.NOTHING, false, Batch.Mark.NONE, List.of(), ended, members, members,
                              maxUndecided, 1, null, List.of(), List.of(), absent));
    }

    private static List<UnopenedTakeover> itemsOf(SubmitRule.Decision decision) {
        return decision.newBatch().regions().unopened();
    }

    /** One batch, however small the size limit, as with a takeover; the new hosts are shared out as in one. */
    @Test
    void aNodeThatIsToldSubmitsOneItemForEachRegionStillPlacedOnTheAbsentNode() {
        startWithoutC(B, D, P);
        var decision = command(A, opened(A), List.of(C, C), Set.of());
        var items = itemsOf(decision);
        assertEquals(Set.of(C1, C2), items.stream().map(UnopenedTakeover::region).collect(Collectors.toSet()));
        assertEquals(2, items.size());
        assertTrue(items.stream().allMatch(i -> i.absent().equals(C) && i.epoch() == 1));
        // A has two regions, B one, D none; P is a padding member and C has no run.
        assertTrue(items.stream().allMatch(i -> i.target().equals(B) || i.target().equals(D)), items.toString());
        assertTaken(apply(decision.newBatch()));
        assertEquals(List.of(), maps.placement().unopened());
        var held = Stream.of(A, B, D).mapToInt(node -> maps.placement().placedOn(node).size()).summaryStatistics();
        assertEquals(5, held.getSum());
        assertTrue(held.getMax() - held.getMin() <= 1, "as close to the same number as they can come: " + held);
    }

    @Test
    void aNodeSharesTheRegionsOnlyAmongNodesThatItSees() {
        startWithoutC(B, D);
        var seen = Set.of(A, B, C);
        var items = itemsOf(command(A, opened(A), List.of(C), Set.of(), seen, 4));
        assertEquals(2, items.size());
        assertTrue(items.stream().allMatch(i -> seen.contains(i.target()) && !i.target().equals(C)));

        assertNull(command(A, opened(A), List.of(C), Set.of(), Set.of(C), 4).newBatch(), "nobody to give them to");
    }

    @Test
    void anItemIsSubmittedOnceForARegionUntilTheLogHasDecidedIt() {
        startWithoutC(B, D);
        var first = command(A, opened(A), List.of(C), Set.of());
        var again = command(A, first.outbox(), List.of(C), Set.of(first.newBatch().id()));
        assertNull(again.newBatch());
        assertEquals(List.of(first.newBatch()), again.submit(), "the same batch, not another");

        // One region that a node of another run has given away meanwhile is not named again.
        assertTaken(say(B, givingAway(ofC(C1, B))));
        var later = command(D, opened(D), List.of(C), Set.of());
        assertEquals(List.of(C2), itemsOf(later).stream().map(UnopenedTakeover::region).toList());
    }

    @Test
    void thereIsNothingToSubmitForANodeThatHasOpenedOrAtTheLimit() {
        startWithoutC(B, D);
        var full = command(A, opened(A), List.of(C), Set.of(), Set.of(A, B, D), 0);
        assertNull(full.newBatch());
        assertEquals(2, full.refusals().atLimit());
        assertNull(command(A, opened(A), List.of(B, D), Set.of()).newBatch(), "their regions have a run");
        open(C, RUN_C, false, List.of());
        assertNull(command(A, opened(A), List.of(C), Set.of()).newBatch());
    }

    // What no maps write.

    private static HostingRecord.Builder hostingIn(Checkpoint checkpoint, UUID region) {
        return checkpoint.getPlacement(indexOf(checkpoint, region)).getHosting().toBuilder();
    }

    private static int indexOf(Checkpoint checkpoint, UUID region) {
        return checkpoint.getPlacementList()
                         .stream()
                         .map(e -> OwnershipCodec.bubble(e.getBubble()))
                         .toList()
                         .indexOf(region);
    }

    private static Checkpoint with(Checkpoint checkpoint, UUID region, HostingRecord.Builder hosting) {
        var at = indexOf(checkpoint, region);
        return checkpoint.toBuilder()
                         .setPlacement(at, checkpoint.getPlacement(at).toBuilder().setHosting(hosting))
                         .build();
    }

    private static Checkpoint withStopped(Checkpoint checkpoint, UUID region,
                                          UnaryOperator<RegionWaitRecord.Builder> change) {
        var hosting = hostingIn(checkpoint, region);
        return with(checkpoint, region, hosting.setStopped(change.apply(hosting.getStopped().toBuilder())));
    }

    private static Checkpoint withWait(Checkpoint checkpoint, UUID region,
                                       UnaryOperator<RegionWaitRecord.Builder> change) {
        var hosting = hostingIn(checkpoint, region);
        return with(checkpoint, region, hosting.setAwaited(change.apply(hosting.getAwaited().toBuilder())));
    }

    private static KeeperRecord.Builder keeper(Digest node, long run) {
        return KeeperRecord.newBuilder().setNode(OwnershipCodec.digest(node)).setRun(run);
    }

    private static BubbleId bubble(UUID region) {
        return OwnershipCodec.bubble(region);
    }

    @Test
    void aCheckpointWithAStoppedRegionThatNoMapsCouldHaveWrittenIsRefused() throws InvalidProtocolBufferException {
        stopped();
        open(P, RUN_P, true, List.of());
        var good = Checkpoint.parseFrom(maps.checkpoint());
        var run = com.hellblazer.luciferase.lucien.ownership.proto.SourceRun.newBuilder().setRun(RUN_D);
        var broken = new LinkedHashMap<String, Checkpoint>();
        broken.put("a run", with(good, A1, hostingIn(good, A1).setRun(run)));
        broken.put("a wait too", with(good, A1, hostingIn(good, A1).setAwaited(hostingIn(good, A2).getAwaited())));
        broken.put("no backup", withStopped(good, A1, w -> w.clearBackup().clearKeepers()));
        broken.put("no keepers", withStopped(good, A1, RegionWaitRecord.Builder::clearKeepers));
        broken.put("a list of who owes no report", withStopped(good, A1, w -> w.addWithout(bubble(B1))));
        broken.put("its own node as keeper",
                   withStopped(good, A1, w -> w.clearKeepers().addKeepers(keeper(A, RUN_A))));
        broken.put("a keeper in a run that it never had",
                   withStopped(good, A1, w -> w.clearKeepers().addKeepers(keeper(B, RUN_B + 9))));
        broken.put("a padding keeper",
                   withStopped(good, A1, w -> w.clearKeepers().addKeepers(keeper(P, RUN_P))));
        broken.put("a base of the epoch that the region has now", withStopped(good, A1, w -> w.setEpoch(2)));
        broken.put("a held wait that names itself", withWait(good, A2, w -> w.addWithout(bubble(A2))));
        broken.put("a held wait that names no region",
                   withWait(good, A2, w -> w.addWithout(bubble(new UUID(0, 9)))));
        broken.put("a held wait of the region's own epoch", withWait(good, A2, w -> w.setEpoch(2)));
        broken.put("a held wait with no run", with(good, A2, hostingIn(good, A2).clearRun()));
        var stranger = OwnershipCodec.digest(World.digest("Z"));
        broken.put("a keeper whose run is open, beside one whose run is over",
                   withStopped(good, A1, w -> w.clearKeepers()
                                               .addKeepers(keeper(B, run(B)))
                                               .addKeepers(keeper(C, RUN_C))));
        broken.put("a backup of a run that its node never had", withStopped(good, A1, w -> w.setRun(RUN_A + 99)));
        broken.put("a backup of a node that the maps do not have", withStopped(good, A1, w -> w.setFrom(stranger)));
        broken.put("a backup of a run that is still open",
                   withStopped(good, A1, w -> w.setFrom(OwnershipCodec.digest(D)).setRun(run(D))));
        broken.put("no backup, it says", withStopped(good, A1, w -> w.setNoBackup(true)));
        broken.put("a held wait of a run that its node never had", withWait(good, A2, w -> w.setRun(RUN_A + 99)));
        broken.put("a held wait of a node that the maps do not have", withWait(good, A2, w -> w.setFrom(stranger)));
        broken.put("a held wait on a run that is still open",
                   withWait(good, A2, w -> w.setFrom(OwnershipCodec.digest(D)).setRun(run(D))));
        var at = good.getPlacementList().stream().map(e -> OwnershipCodec.bubble(e.getBubble())).toList().indexOf(A1);
        broken.put("a stopped region of a node that the maps do not have",
                   good.toBuilder().setPlacement(at, good.getPlacement(at).toBuilder().setNode(stranger)).build());
        assertNotNull(OwnershipMaps.restore(good.toByteArray(), height, WorldKind.DIRECT));
        assertAll(broken.entrySet()
                        .stream()
                        .map(e -> () -> assertThrows(IllegalArgumentException.class,
                                                     () -> OwnershipMaps.restore(e.getValue().toByteArray(), height,
                                                                                 WorldKind.DIRECT), e.getKey())));
    }

    @Test
    void aStoppedRegionHasABackup() {
        var none = new Hosting.Wait(A, RUN_A, 1, 1, true, null);
        assertThrows(IllegalArgumentException.class, () -> new Hosting(SourceRun.none(), 2, null, none));
    }

    /** A world whose entities go through the log stops no region, and its waits name nobody that owes no report. */
    @Test
    void aLoggedCheckpointWithAStoppedRegionOrSuchAListIsRefused() throws InvalidProtocolBufferException {
        var logged = new OwnershipMaps();
        logged.apply(new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 0), false, regions(), null, 0, List.of(), List.of(),
                               0), 1);
        logged.apply(new Batch(Batch.FORMAT, new BatchId(B, RUN_B, 0), false, List.of(), null, 0, List.of(), List.of(),
                               0), 1);
        for (var node : List.of(A, B)) {
            logged.apply(new Batch(Batch.FORMAT, new BatchId(node, firstRun(node) + 1, 0), false, List.of(), null, 0,
                                   List.of(), List.of(), 0), 2);
        }
        var good = Checkpoint.parseFrom(logged.checkpoint());
        var base = RegionWaitRecord.newBuilder()
                                   .setFrom(OwnershipCodec.digest(A))
                                   .setRun(RUN_A)
                                   .setEpoch(1)
                                   .setHeight(1)
                                   .setHeld(true)
                                   .setBackup(BackupRecord.newBuilder().setTick(1).setHeight(1));
        var stopped = with(good, A1, hostingIn(good, A1).clearRun().setEpoch(2).setStopped(base));
        assertThrows(IllegalArgumentException.class, () -> OwnershipMaps.restore(stopped.toByteArray(), 1));
        // With a keeper it is a record that a direct world could write; only the kind of the world refuses it.
        var kept = base.clone().addKeepers(keeper(B, RUN_B));
        var whole = with(good, A1, hostingIn(good, A1).clearRun().setEpoch(2).setStopped(kept));
        assertThrows(IllegalArgumentException.class, () -> OwnershipMaps.restore(whole.toByteArray(), 1));
        var named = with(good, A1, hostingIn(good, A1).setEpoch(2).setAwaited(base.addWithout(bubble(B1))));
        assertThrows(IllegalArgumentException.class, () -> OwnershipMaps.restore(named.toByteArray(), 1));
    }

    // Bytes.

    private Batch asking() {
        var base = name(A, RUN_A, 1);
        return batch(B, RUN_B, new RegionItems(null, Keepers.NONE, List.of(), null, List.of(),
                                               List.of(new RegionStop(A1, 2, base, Map.of(C, RUN_C, D, RUN_D))),
                                               List.of(new RegionRestart(A2, 3, base, C))));
    }

    @Test
    void aStopAndARestartComeBackFromTheirBytes() {
        var batch = asking();
        assertEquals(batch, OwnershipCodec.decode(OwnershipCodec.encode(batch), WorldKind.DIRECT));
    }

    private static byte[] regionsChanged(Batch batch, UnaryOperator<RegionItemsRecord.Builder> change)
    throws InvalidProtocolBufferException {
        var record = BatchRecord.parseFrom(OwnershipCodec.encode(batch));
        return record.toBuilder().setRegions(change.apply(record.getRegions().toBuilder())).build().toByteArray();
    }

    @Test
    void aStopOrARestartThatIsNotWholeDoesNotDecode() throws InvalidProtocolBufferException {
        var batch = asking();
        var stop = BatchRecord.parseFrom(OwnershipCodec.encode(batch)).getRegions().getStops(0);
        var restart = BatchRecord.parseFrom(OwnershipCodec.encode(batch)).getRegions().getRestarts(0);
        var broken = new LinkedHashMap<String, UnaryOperator<RegionItemsRecord.Builder>>();
        broken.put("a stop of no region", r -> r.setStops(0, stop.toBuilder().clearRegion()));
        broken.put("a stop on no backup", r -> r.setStops(0, stop.toBuilder().clearBase()));
        broken.put("a base of no node",
                   r -> r.setStops(0, stop.toBuilder().setBase(stop.getBase().toBuilder().clearNode())));
        broken.put("a base without the backup",
                   r -> r.setStops(0, stop.toBuilder().setBase(stop.getBase().toBuilder().clearBackup())));
        broken.put("an answer of no node",
                   r -> r.setStops(0, stop.toBuilder().setAnswered(0, stop.getAnswered(0).toBuilder().clearNode())));
        broken.put("a node that answered twice",
                   r -> r.setStops(0, stop.toBuilder().addAnswered(stop.getAnswered(0))));
        broken.put("a restart of no region", r -> r.setRestarts(0, restart.toBuilder().clearRegion()));
        broken.put("a restart from no backup", r -> r.setRestarts(0, restart.toBuilder().clearBase()));
        broken.put("a restart at no node", r -> r.setRestarts(0, restart.toBuilder().clearTarget()));
        for (var one : broken.entrySet()) {
            var bytes = regionsChanged(batch, one.getValue());
            assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(bytes, WorldKind.DIRECT),
                         one.getKey());
        }
    }

    /** A run opens with batch 0, which holds placement entries only; and the log of the other kind has neither. */
    @Test
    void noOpeningBatchAndNoLoggedBatchHoldsAStopOrARestart() throws InvalidProtocolBufferException {
        var batch = asking();
        var record = BatchRecord.parseFrom(OwnershipCodec.encode(batch));
        var opening = record.toBuilder().setSequence(0).build().toByteArray();
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(opening, WorldKind.DIRECT));
        for (var items : List.of(stopping(batch.regions().stops().getFirst()),
                                 restarting(batch.regions().restarts().getFirst()))) {
            var logged = new Batch(Batch.FORMAT, new BatchId(A, RUN_A, 1), false, List.of(), null, 0, List.of(),
                                   List.of(), List.of(), List.of(), List.of(), items, 0);
            var bytes = OwnershipCodec.encode(logged);
            assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.decode(bytes));
            var there = new OwnershipMaps();
            assertThrows(IllegalArgumentException.class, () -> there.apply(logged, 1));
        }
    }

    /** A list of who owes no report names each region once, and a wait for the first backup has none. */
    @Test
    void aCheckpointWithSuchAListThatDoesNotDecodeIsRefused() throws InvalidProtocolBufferException {
        lost();
        var good = Checkpoint.parseFrom(maps.checkpoint());
        var twice = withWait(good, A1, w -> w.addWithout(w.getWithout(0)));
        assertThrows(IllegalArgumentException.class,
                     () -> OwnershipMaps.restore(twice.toByteArray(), height, WorldKind.DIRECT));
        var first = withWait(good, B1, w -> w.addWithout(bubble(C1)));
        assertThrows(IllegalArgumentException.class,
                     () -> OwnershipMaps.restore(first.toByteArray(), height, WorldKind.DIRECT));
    }

    // What a node submits.

    @Test
    void aNodeAsksForOneStopOfARegionAtATimeAndSubmitsTheSameBatchAgain() {
        lost();
        var stop = stopOf(A1);
        var other = stopOf(A2);
        var outbox = opened(D);
        var first = decide(D, outbox, List.of(stop, stop), List.of(), Set.of());
        assertEquals(List.of(stop), first.newBatch().regions().stops());

        var again = decide(D, first.outbox(), List.of(stop, other), List.of(), Set.of(first.newBatch().id()));
        assertEquals(List.of(first.newBatch(), again.newBatch()), again.submit(), "the same batch, not another");
        assertEquals(List.of(other), again.newBatch().regions().stops());

        var third = decide(D, again.outbox(), List.of(stop, other), List.of(), Set.of());
        assertNull(third.newBatch());

        // Once the log has decided it, one may be asked again.
        var result = apply(first.newBatch());
        assertTaken(result);
        var reported = third.outbox().report(first.newBatch().id(), result);
        var later = decide(D, reported, List.of(stop), List.of(), Set.of());
        assertNotNull(later.newBatch());
    }

    @Test
    void aNodeSubmitsTheOperatorsRestartOnce() {
        stopped();
        var restart = new RegionRestart(A1, 2, name(A, RUN_A, 1), C);
        var outbox = opened(B);
        var first = decide(B, outbox, List.of(), List.of(restart, restart), Set.of());
        assertEquals(List.of(restart), first.newBatch().regions().restarts());
        assertNull(decide(B, first.outbox(), List.of(), List.of(restart), Set.of()).newBatch());
        assertTaken(apply(first.newBatch()));
        assertEquals(C, entryNode(A1));
    }

    @Test
    void stopsAndRestartsThatWaitForRoomAreCounted() {
        lost();
        var restarts = List.of(new RegionRestart(A2, 2, name(A, RUN_A, 1), C),
                               new RegionRestart(B1, 1, name(A, RUN_A, 1), C));
        var full = decide(D, opened(D), List.of(stopOf(A1)), restarts, Set.of(), 0);
        assertNull(full.newBatch());
        assertEquals(3, full.refusals().atLimit());
    }

    /** An outbox of the node's present run that has had a report for each batch that the maps have applied. */
    private Outbox opened(Digest node) {
        return new Outbox(run(node), ++sequence + 100, maps.applications(), List.of(), List.of());
    }

    private SubmitRule.Decision decide(Digest node, Outbox outbox, List<RegionStop> stops,
                                       List<RegionRestart> restarts, Set<BatchId> ended) {
        return decide(node, outbox, stops, restarts, ended, 4);
    }

    private SubmitRule.Decision decide(Digest node, Outbox outbox, List<RegionStop> stops,
                                       List<RegionRestart> restarts, Set<BatchId> ended, int maxUndecided) {
        var reporting = new Outbox(outbox.run(), outbox.nextSequence(), maps.applications(), outbox.undecided(),
                                   outbox.heldRemovals());
        var view = new RunRule.NodeView(true, node, maps, reporting, new HandoverStates(node), new RegionStates(node),
                                        Set.of(), true);
        var members = Set.of(A, B, C, D);
        return SubmitRule.decide(
        new SubmitRule.Inputs(view, new CreatedEntities(new TestClock(1000L)).snapshot(), Map.of(), false, List.of(),
                              null, outbox.run(), null, 1, List.of(), List.of(), new ArrayList<>(), null,
                              RegionsToGive.Now.NOTHING, false, Batch.Mark.NONE, List.of(), ended, members, members,
                              maxUndecided, 1 << 16, null, stops, restarts));
    }
}
