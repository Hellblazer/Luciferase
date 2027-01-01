/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness.WORLD;
import static com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness.region;
import static com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness.state;
import static com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers.Outcome.ACCEPTED;
import static com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers.Outcome.REFUSED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The regions of a direct world after a takeover (RDR-027, "B. Reconcile on takeover"; RDR-025, "Taking over a dead
 * node's entities"). There are three nodes with one region each; node 1 dies and node 2 takes its region B over.
 * <p>
 * The reports of the other regions are not built yet, so a test starts a restored region without them.
 */
@Timeout(60)
class DirectRecoveryTest {

    private static final UUID A = region(0);
    private static final UUID B = region(1);
    private static final UUID C = region(2);

    private static DirectHarness world(int owedBytes) {
        var h = new DirectHarness(3, 1, owedBytes);
        h.backupAll();
        return h;
    }

    private static DirectHarness world() {
        return world(RegionHandovers.OWED_BYTES);
    }

    private static Handover go(DirectHarness h, UUID from, String id, UUID to) {
        var departure = h.handOver(from, id, to);
        assertNull(departure.refused(), id + " may go");
        return departure.handover();
    }

    private static RegionHandovers.Outcome take(DirectHarness h, Handover handover) {
        return h.take(h.host(handover.from()).self(), handover);
    }

    /** "e" is born in A, crosses to B, and both nodes have confirmed backups of that. */
    private static DirectHarness crossedToB() {
        var h = world();
        h.born(A, "e", "e");
        h.confirmed(0);
        assertEquals(ACCEPTED, take(h, go(h, A, "e", B)));
        h.confirmed(1);
        h.confirmed(0);
        return h;
    }

    /** {@link #crossedToB}, and B owes "g" to A: it has left, and A has not got it. */
    private static DirectHarness crossedToBWhichOwes() {
        var h = crossedToB();
        h.born(B, "g", "g");
        go(h, B, "g", A);
        h.confirmed(1);
        return h;
    }

    /** A confirmed backup of node 2, which node 0 keeps: node 1, a keeper by default, is gone. */
    private static Backup confirmedByNodeC(DirectHarness h) {
        var pending = h.backup(2, List.of(0));
        h.confirm(pending);
        h.readAll();
        return pending.backup();
    }

    /** The log puts node 1 out and gives B to node 2. */
    private static Hosting.Wait takeOverB(DirectHarness h) {
        h.evict(1);
        h.takeOver(1, 2);
        h.readAll();
        return hosting(h, B).awaited();
    }

    /** Node 2 has B's last backup and the lists of it. */
    private static void restoreB(DirectHarness h) {
        h.fetch(2, B);
        assertEquals(List.of(B), h.restore(2));
    }

    private static Hosting hosting(DirectHarness h, UUID region) {
        return h.head().placement().hosting(region).orElseThrow();
    }

    private static boolean runs(DirectHarness h, int node, UUID region) {
        return h.node(node).handovers().runs(region, h.node(node).maps());
    }

    private static List<Summary> summariesFrom(DirectHarness h, int node, UUID region) {
        return h.node(node)
                .handovers()
                .summaries(h.node(node).maps())
                .stream()
                .flatMap(s -> ((Summaries) s.message()).summaries().stream())
                .filter(s -> s.from().equals(region))
                .toList();
    }

    private static List<Handover> handoversFrom(DirectHarness h, int node, UUID region) {
        return h.node(node)
                .handovers()
                .handovers(h.node(node).maps())
                .stream()
                .flatMap(s -> ((Handovers) s.message()).handovers().stream())
                .filter(o -> o.from().equals(region))
                .toList();
    }

    // Restore.

    /**
     * An entity that came by a crossing has a handover number above 0, and a direct world's maps have no entities. Its
     * region's next host has it all the same, with the number. {@link RegionStates#takeUp} gives nothing of a region that
     * waits for a kept backup: {@link RegionHandovers} restores it.
     */
    @Test
    void aRegionThatIsTakenOverKeepsItsResidentsThatHaveCrossed() {
        var h = crossedToB();
        takeOverB(h);
        h.fetch(2, B);
        var node = h.node(2);

        assertEquals(List.of(), node.states().takeUp(node.maps(), node.run()));
        assertEquals(List.of(B), h.restore(2));
        assertEquals(List.of(), h.restore(2), "once");
        h.start(2, B);

        assertEquals(Set.of("e"), node.store(B).keySet());
        assertEquals(OptionalLong.of(1), node.handovers().numberOf(B, "e"));
    }

    /**
     * The backup that the region waits for is confirmed, so it has the region. One that lacks it, or has it at another
     * epoch, is a fault: the region is reported, not restored and not run, and it is not asked for again.
     */
    @Test
    void aBackupThatLacksItsRegionIsAFaultAndNotAnEmptyRegion() {
        var h = crossedToB();
        var wait = takeOverB(h);
        var node = h.node(2);
        var hosting = hosting(h, B);
        var name = new BaseName(wait.from(), wait.run(), wait.backup());
        assertEquals(List.of(), node.states().faults(node.maps(), node.run()), "nothing is fetched yet");
        node.states().receive(new Backup(wait.from(), wait.run(), wait.backup(),
                                         List.of(new RegionState(B, wait.epoch() + 1, List.of())), List.of(),
                                         List.of()));

        assertEquals(List.of(), node.states().takeUp(node.maps(), node.run()));
        assertEquals(List.of(), h.restore(2));
        assertThrows(IllegalStateException.class, () -> node.states().started(B, node.maps()));

        assertFalse(node.states().has(B, hosting));
        assertFalse(runs(h, 2, B));
        assertEquals(hosting, node.maps().placement().hosting(B).orElseThrow(), "the maps are as they were");
        assertEquals(List.of(), node.states().missing(node.maps(), node.run()));
        assertEquals(List.of(new RecoveryFault.LacksRegion(B, hosting.epoch(), name)),
                     node.states().faults(node.maps(), node.run()));
    }

    /** Only the backup that the wait names restores the region, not another of the same run. */
    @Test
    void anotherBackupOfTheRunRestoresNothing() {
        var h = crossedToB();
        var wait = takeOverB(h);
        var node = h.node(2);
        var later = new BackupName(wait.backup().tick() + 1, wait.backup().height());
        node.states().receive(new Backup(wait.from(), wait.run(), later,
                                         List.of(new RegionState(B, wait.epoch(), List.of())), List.of(), List.of()));

        assertEquals(List.of(), h.restore(2));
        assertEquals(List.of(wait), node.states().missing(node.maps(), node.run()), "the named one is still missing");
        assertEquals(List.of(), node.states().faults(node.maps(), node.run()));
    }

    // Before the start, and from the start to the arrival.

    /**
     * A restored region does not run: nothing is born, handed over or accepted in it, it sends neither what it owes nor
     * what its backup says, and its host's backup leaves it out, so that the host can still back up its other regions. It
     * gets no arrival by that backup.
     */
    @Test
    void aRestoredRegionDoesNothingAndIsInNoBackup() {
        var h = crossedToBWhichOwes();
        h.born(A, "f", "f");
        h.born(C, "c", "c");
        h.confirmed(2);
        var wait = takeOverB(h);
        restoreB(h);
        var node = h.node(2);

        assertFalse(runs(h, 2, B));
        assertThrows(IllegalStateException.class, () -> node.handovers().born(B, "n", node.maps()));
        assertEquals(Optional.of(RegionHandovers.Refused.NOT_RUNNING), h.mayHandOver(B, "e", A));
        assertEquals(REFUSED, take(h, go(h, A, "f", B)));
        assertEquals(List.of(), handoversFrom(h, 2, B));
        assertEquals(List.of(), summariesFrom(h, 2, B));

        var backup = confirmedByNodeC(h);
        assertEquals(List.of(C), backup.regions().stream().map(RegionState::region).toList());
        assertEquals(wait, hosting(h, B).awaited(), "no arrival");
        var crafted = new Backup(node.self(), node.run(), new BackupName(99, 99),
                                 List.of(new RegionState(B, hosting(h, B).epoch(), List.of())), List.of(), List.of());
        assertThrows(IllegalStateException.class, () -> node.handovers().annotate(crafted));
    }

    /**
     * The lists alone say when a restored region starts. A node that has told its region states that it has the region,
     * and has not started it, makes no backup with it, and an arrival that the log applies does not make it run.
     */
    @Test
    void aRestoredRegionThatWasNeverStartedDoesNotRunWhenItHasArrived() {
        var h = world();
        h.born(B, "g", "g");
        go(h, B, "g", A); // B has nobody in it, so its empty store agrees with its lists
        h.confirmed(1);
        takeOverB(h);
        restoreB(h);
        h.node(2).states().started(B, h.node(2).maps());

        var refused = assertThrows(IllegalStateException.class, () -> h.backup(2, List.of(0)));
        assertTrue(refused.getMessage().contains("has not started"), refused.getMessage());
        h.confirmAndArrive(h.backupWithoutLists(2, List.of(0)), B);
        h.readAll();

        assertNull(hosting(h, B).awaited());
        assertFalse(runs(h, 2, B));
    }

    /**
     * From its start a region runs, before its arrival: it accepts, what came before its death may go on, and what it
     * owed is sent under slots of its new epoch. Nothing that its old backup says is sent to others; that begins with its
     * host's own confirmed backup of it, which the arrival rests on.
     */
    @Test
    void aStartedRegionRunsAndSaysNothingOfItsOldBackup() {
        var h = crossedToBWhichOwes();
        h.born(A, "f", "f");
        takeOverB(h);
        restoreB(h);
        confirmedByNodeC(h); // of the host's other region: it says nothing of B
        h.start(2, B);
        var node = h.node(2);

        assertNotNull(hosting(h, B).awaited(), "the arrival is not applied");
        assertTrue(runs(h, 2, B));
        assertEquals(Optional.empty(), h.mayHandOver(B, "e", A), "its number is the confirmed one");
        assertEquals(ACCEPTED, take(h, go(h, A, "f", B)));
        var owed = handoversFrom(h, 2, B);
        assertEquals(List.of(1L), owed.stream().map(Handover::slot).toList());
        assertEquals(ACCEPTED, take(h, owed.getFirst()));
        assertEquals(List.of(), summariesFrom(h, 2, B), "its base is of an earlier epoch");

        var backup = confirmedByNodeC(h);

        assertTrue(backup.region(B, hosting(h, B).epoch()).isPresent());
        assertNull(hosting(h, B).awaited(), "it has arrived");
        assertTrue(runs(h, 2, B));
        assertEquals(node.self(), node.maps().base(B).orElseThrow().backup().node());
        var said = summariesFrom(h, 2, B);
        assertFalse(said.isEmpty());
        said.forEach(s -> assertEquals(node.self(), s.image().node()));
    }

    /**
     * The new host dies before the region has arrived: the next one starts from the same backup, and what the second did
     * with the region is gone.
     */
    @Test
    void aSecondTakeoverBeforeTheArrivalRestoresTheSameBackupAgain() {
        var h = new DirectHarness(4, 1); // two have to be left to put the second one out
        h.backupAll();
        h.born(A, "e", "e");
        h.confirmed(0);
        assertEquals(ACCEPTED, take(h, go(h, A, "e", B)));
        h.confirmed(1);
        h.confirmed(0);
        var first = takeOverB(h);
        restoreB(h);
        h.start(2, B);
        h.born(B, "n", "n");

        h.evict(2);
        h.takeOver(2, 0);
        h.readAll();

        var again = hosting(h, B).awaited();
        assertEquals(new BaseName(first.from(), first.run(), first.backup()),
                     new BaseName(again.from(), again.run(), again.backup()));
        h.fetch(0, B);
        assertEquals(List.of(B), h.restore(0));
        assertFalse(runs(h, 0, B));
        h.takeOverTheRest(0);
        h.start(0, B);
        assertEquals(Set.of("e"), h.node(0).store(B).keySet());
    }

    // What is owed.

    /**
     * The slots of the new epoch begin at one. A slot's number is part of what an owed entry weighs, so the running sum
     * that the limit reads follows.
     */
    @Test
    void theSlotsOfARestoredRegionBeginAtOneAndTheSumOfWhatIsOwedFollows() {
        var h = world();
        var ids = IntStream.range(0, 130).mapToObj(i -> "p" + i).toList();
        ids.forEach(id -> h.born(B, id, id));
        h.confirmed(1);
        ids.forEach(id -> assertEquals(ACCEPTED, take(h, go(h, B, id, A))));
        h.confirmed(0);
        h.summaries(0, 1);
        h.born(B, "x", "x");
        h.born(B, "y", "y");
        go(h, B, "x", A);
        go(h, B, "y", A);
        h.confirmed(1);
        assertEquals(List.of(131L, 132L), slots(h.records(1, B)), "two bytes each");
        takeOverB(h);
        restoreB(h);
        var node = h.node(2);
        var restored = node.handovers().owedBytes(node.maps());
        assertEquals(h.owedAfresh(2), restored);

        h.start(2, B);

        assertEquals(List.of(1L, 2L), slots(h.records(2, B)));
        assertEquals(2L, h.records(2, B).given().get(A));
        assertEquals(h.owedAfresh(2), node.handovers().owedBytes(node.maps()));
        assertEquals(restored - 2, node.handovers().owedBytes(node.maps()));
    }

    private static List<Long> slots(HandoverRecords records) {
        return records.owed().values().stream().map(HandoverRecords.Owed::slot).sorted().toList();
    }

    /** What a restored region owes is taken on without asking the limit: the node has no way to leave it. */
    @Test
    void whatARestoredRegionOwesIsTakenOnOverTheLimit() {
        var h = world(1);
        h.born(B, "x", "x");
        h.born(C, "y", "y");
        h.born(C, "z", "z");
        go(h, B, "x", A);
        go(h, C, "y", A);
        h.confirmed(1);
        h.confirmed(2);
        takeOverB(h);
        var node = h.node(2);
        var before = node.handovers().owedBytes(node.maps());

        restoreB(h);

        assertTrue(node.handovers().owedBytes(node.maps()) > before);
        assertEquals(h.owedAfresh(2), node.handovers().owedBytes(node.maps()));
        assertEquals(Optional.of(RegionHandovers.Refused.OVER_LIMIT), h.mayHandOver(C, "z", A));
    }

    // A copy that counts as lost.

    /** Six nodes. B's last backup is kept by nodes 3 and 4. Node 1 that made it is dead, and node 2 has B. */
    private static DirectHarness withTwoKeepers() {
        var h = new DirectHarness(6, 1);
        h.backupAll();
        h.born(B, "x", "x");
        var pending = h.backup(1, List.of(3, 4));
        h.confirm(pending);
        h.readAll();
        h.evict(1);
        h.takeOver(1, 2);
        h.readAll();
        return h;
    }

    /** {@link #withTwoKeepers}, and both keepers are dead too: no run in which B's backup was confirmed is open. */
    private static DirectHarness withTheKeepersGone() {
        var h = withTwoKeepers();
        h.evict(3);
        h.evict(4);
        h.readAll();
        return h;
    }

    private static BaseName baseOfB(DirectHarness h) {
        return h.head().base(B).orElseThrow().backup();
    }

    /** The node says that it has no copy, in the run that it is in. */
    private static void says(DirectHarness h, int node) {
        h.node(2).recovery().hasNoCopy(baseOfB(h), h.node(node).self(), h.node(node).run());
    }

    private static Optional<RegionStop> ask(DirectHarness h) {
        var node = h.node(2);
        return node.recovery()
                   .askToStop(B, node.maps(), node.run(), base -> node.states().fetched(base).isPresent());
    }

    /**
     * The stop is asked only when no keeper is in the run in which it confirmed, every other node has said in its run that
     * it has no copy, and the node has none itself.
     */
    @Test
    void aStopIsAskedOnlyWhenTheCopyCountsAsLost() {
        var h = withTwoKeepers();
        var node = h.node(2);
        assertEquals(Set.of(baseOfB(h)), node.recovery().wanted(node.maps(), node.run()).keySet());
        h.evict(3);
        h.readAll();
        List.of(0, 4, 5).forEach(i -> says(h, i));
        assertEquals(Optional.empty(), ask(h), "keeper 4 is in the run in which it has the backup");

        h.evict(4);
        h.readAll();
        h.node(2).recovery().hasNoCopy(baseOfB(h), h.node(5).self(), h.node(5).run() - 1);
        assertEquals(Optional.empty(), ask(h), "node 5 answered in an earlier run");
        says(h, 5);
        assertEquals(Optional.empty(),
                     node.recovery().askToStop(B, node.maps(), node.run(), base -> true), "the node has it");

        var stop = ask(h).orElseThrow();
        assertEquals(new RegionStop(B, hosting(h, B).epoch(), baseOfB(h),
                                    Map.of(h.node(0).self(), h.node(0).run(), h.node(4).self(), h.node(4).run(),
                                           h.node(5).self(), h.node(5).run())), stop);
    }

    /**
     * A host that has asked for the stop does not restore the region before it has read the log's answer, whatever comes
     * in meanwhile. It asks the same again until then, so that a request that got lost is made up for. Refused, the copy
     * that came is there.
     */
    @Test
    void aHostThatHasAskedForAStopDoesNotStartTheRegion() {
        var h = withTheKeepersGone();
        says(h, 0);
        says(h, 5);
        var stop = ask(h).orElseThrow();
        h.fetch(2, B);

        assertEquals(List.of(), h.restore(2));
        assertThrows(IllegalStateException.class, () -> h.start(2, B));
        assertEquals(Optional.of(stop), ask(h), "the same again, also now that the copy is here");

        h.restart(5); // it did not answer in the run that it is in now
        h.readAll();
        assertEquals(Optional.of(stop), ask(h), "the log has decided nothing yet");
        var result = h.submit(2, stop);
        assertEquals(List.of(ApplyResult.RegionSkipReason.UNANSWERED),
                     result.regionsSkipped().stream().map(ApplyResult.RegionSkipped::reason).toList());
        h.readAll();

        assertEquals(List.of(B), h.restore(2));
        h.takeOverTheRest(0);
        h.start(2, B);
        assertEquals(Set.of("x"), h.node(2).store(B).keySet());
    }

    /**
     * While the answer to a stop is awaited the region is not restored, and the reports for it are taken all the same. The
     * log refuses the stop, and the region may start on them as soon as it is restored.
     */
    @Test
    void theReportsThatComeWhileAStopIsAskedForAreKept() {
        var h = withTheKeepersGone();
        says(h, 0);
        says(h, 5);
        var stop = ask(h).orElseThrow();
        h.restart(5);
        h.readAll();
        h.takeOverTheRest(0);
        h.reportAll();
        assertFalse(h.submit(2, stop).regionsSkipped().isEmpty(), "node 5 has not answered in its new run");
        h.readAll();

        restoreB(h);

        assertTrue(h.mayStart(2, B));
    }

    /** One that has started the region never asks for its stop, whatever it is told. */
    @Test
    void aHostThatHasStartedTheRegionNeverAsks() {
        var h = withTheKeepersGone();
        restoreB(h);
        h.takeOverTheRest(0);
        h.start(2, B);
        says(h, 0);
        says(h, 5);

        var node = h.node(2);
        assertEquals(Optional.empty(), node.recovery().askToStop(B, node.maps(), node.run(), base -> false));
        assertTrue(node.recovery().wanted(node.maps(), node.run()).isEmpty());
    }

    /** After a refusal all are asked again: what was said before does not count for the next request. */
    @Test
    void aRefusedStopIsAskedForAgainOfAll() {
        var h = withTheKeepersGone();
        says(h, 0);
        says(h, 5);
        var stop = ask(h).orElseThrow();
        h.restart(5);
        h.readAll();
        h.submit(2, stop);
        h.readAll();

        assertEquals(Optional.empty(), ask(h));
        says(h, 5);
        assertEquals(Optional.empty(), ask(h), "what node 0 said before the refusal is gone");
        says(h, 0);
        assertTrue(ask(h).isPresent());
    }

    /**
     * The same after a stop that the log took: if the operator starts the region again on the node that had asked for the
     * stop, it asks the others anew, one of which may have come by a copy. What they said before would have the region
     * stopped again at once.
     */
    @Test
    void aRegionThatIsStartedAgainWhereItWasStoppedIsAskedForAnew() {
        var h = withTheKeepersGone();
        says(h, 0);
        says(h, 5);
        assertEquals(List.of(), h.submit(2, ask(h).orElseThrow()).regionsSkipped());
        h.readAll();
        assertTrue(hosting(h, B).isStopped());
        h.startAgain(B, 2);

        assertEquals(Optional.empty(), ask(h), "what the others said before the stop is gone");
        says(h, 0);
        assertEquals(Optional.empty(), ask(h), "node 5 may have a copy by now");
        says(h, 5);
        assertTrue(ask(h).isPresent());
    }

    /**
     * The node does not read the entry that takes the stop by itself, but only what came of it and of the operator's
     * restart on this same node. The request is over, and does not keep the region from being restored.
     */
    @Test
    void aRequestIsOverWhenItsRegionIsReadToBeAtAnotherEpoch() {
        var h = withTheKeepersGone();
        says(h, 0);
        says(h, 5);
        assertEquals(List.of(), h.submit(2, ask(h).orElseThrow()).regionsSkipped());
        var stopped = h.head().placement().hosting(B).orElseThrow();
        var again = new RegionRestart(B, stopped.epoch(), h.head().base(B).orElseThrow().backup(), h.node(2).self());
        assertEquals(List.of(), h.submit(2, again).regionsSkipped());

        h.checkpoint(2);

        assertEquals(Set.of(), h.node(2).recovery().asked());
    }

    /** A node whose run is over restores nothing, also what it has fetched and what the maps still place on it. */
    @Test
    void aNodeWhoseRunIsOverRestoresNothing() {
        var h = new DirectHarness(5, 1);
        h.backupAll();
        h.evict(1);
        h.takeOver(1, 2);
        h.readAll();
        h.fetch(2, B);
        var node = h.node(2);
        var wait = hosting(h, B).awaited();
        var backup = node.states().fetched(new BaseName(wait.from(), wait.run(), wait.backup()));
        assertTrue(backup.isPresent());
        h.evict(2);
        h.readAll();

        assertEquals(List.of(), node.handovers().restore(node.maps(), name -> backup, Set.of()));
    }

    /** What was said to a run of the node that is over is gone: the next run asks the others again. */
    @Test
    void whatWasSaidToARunThatIsOverIsGone() {
        var h = withTheKeepersGone();
        says(h, 0);
        says(h, 5);
        var node = h.node(2);

        node.recovery().applied(ApplyResult.ignored(ApplyResult.Status.APPLIED), node.maps(), node.run() + 1);

        assertEquals(Optional.empty(), ask(h));
    }

    /** A request goes with its region: another node has it before the log has seen the request. */
    @Test
    void aRequestForARegionThatHasGoneToAnotherNodeIsOver() {
        var h = withTheKeepersGone();
        says(h, 0);
        says(h, 5);
        var stop = ask(h).orElseThrow();

        h.evict(2);
        h.takeOver(2, 0);
        h.readAll();

        assertEquals(Set.of(), h.node(2).recovery().asked());
        assertEquals(Optional.empty(), ask(h));
        assertEquals(List.of(ApplyResult.RegionSkipReason.NOT_HOST),
                     h.submit(0, stop).regionsSkipped().stream().map(ApplyResult.RegionSkipped::reason).toList());
    }

    /**
     * The log takes the stop. A copy that came in the meantime serves the operator's restart, whose new host starts the
     * region from it.
     */
    @Test
    void aStopThatTheLogTakesLeavesTheCopyForTheOperator() {
        var h = withTheKeepersGone();
        says(h, 0);
        says(h, 5);
        var stop = ask(h).orElseThrow();
        h.fetch(2, B);
        assertEquals(List.of(), h.submit(2, stop).regionsSkipped());
        h.readAll();
        var node = h.node(2);

        assertTrue(hosting(h, B).isStopped());
        assertEquals(Optional.empty(), ask(h));
        assertEquals(Set.of(), node.recovery().asked());
        assertEquals(List.of(), h.restore(2));
        assertTrue(node.states().fetched(stop.base()).isPresent());

        h.submit(0, new RegionRestart(B, hosting(h, B).epoch(), stop.base(), h.node(0).self()));
        h.readAll();
        h.fetch(0, B);
        assertEquals(List.of(B), h.restore(0));
        h.takeOverTheRest(0);
        h.start(0, B);
        assertEquals(Set.of("x"), h.node(0).store(B).keySet());
    }

    // The entry that confirms a backup, built from the backup. The log cannot see what a backup holds.

    /** R's first host dies, and node 1 has R, restored from a backup that has e in it. */
    private static DirectHarness restoredOnNode1() {
        var h = new DirectHarness(5, 1);
        h.backupAll();
        h.born(0, DirectHarness.region(0), "e", "v0");
        h.confirmed(0);
        h.evict(0);
        h.takeOver(0, 1);
        h.readAll();
        h.fetch(1, DirectHarness.region(0));
        h.restore(1);
        return h;
    }

    /** What the node would say in the log, once the keepers have answered for this backup. */
    private static RegionItems confirmation(DirectHarness h, DirectHarness.Pending pending) {
        h.sendBackup(pending);
        var node = h.node(pending.node());
        return node.backups().confirmation(node.maps()).orElseThrow();
    }

    /** Node 1 dies too, and node 2 recovers all that it can. */
    private static Set<String> afterTheNextTakeover(DirectHarness h) {
        var r = DirectHarness.region(0);
        h.evict(1);
        h.takeOver(1, 2);
        h.readAll();
        assertTrue(h.recover().contains(r));
        return h.node(2).store(r).keySet();
    }

    /**
     * The backup has a region that the node has taken over and started, so the entry says its arrival. Without that the
     * next takeover would start the region from the backup before, without what was born since.
     */
    @Test
    void theEntryThatConfirmsABackupHasTheArrivalOfEachRegionOfItThatIsAwaited() {
        var r = DirectHarness.region(0);
        var h = restoredOnNode1();
        h.start(1, r);
        h.born(1, r, "x", "v0");
        var pending = h.backup(1);

        var entry = confirmation(h, pending);

        assertEquals(pending.backup().name(), entry.confirmed());
        assertEquals(List.of(new RegionArrival(r, hosting(h, r).epoch(), pending.backup().name().tick())),
                     entry.arrivals());
        h.confirm(pending);
        h.readAll();
        assertEquals(Set.of("e", "x"), afterTheNextTakeover(h));
    }

    /**
     * A backup that was made before the region started does not have it, and its entry says no arrival of it: the region
     * goes on waiting, and the next takeover starts it from the backup that does have it.
     */
    @Test
    void theEntryThatConfirmsABackupHasNoArrivalOfARegionThatItLacks() {
        var r = DirectHarness.region(0);
        var h = restoredOnNode1();
        var before = h.backup(1);
        h.start(1, r);

        var entry = confirmation(h, before);

        assertEquals(List.of(), entry.arrivals());
        h.confirm(before);
        h.readAll();
        assertNotNull(hosting(h, r).awaited());
        assertEquals(Set.of("e"), afterTheNextTakeover(h));
    }

    /**
     * No one outside the crossing logic can make the type, nothing public takes a bare backup to send, and nothing of a
     * backup is passed to what confirms one.
     */
    @Test
    void onlyABackupThatHasItsListsCanBeSentAndConfirmed() {
        assertTrue(Arrays.stream(RegionHandovers.Annotated.class.getDeclaredConstructors())
                         .allMatch(c -> Modifier.isPrivate(c.getModifiers())));
        assertTrue(Arrays.stream(DirectBackups.class.getMethods())
                         .filter(m -> m.getName().equals("made"))
                         .noneMatch(m -> Arrays.asList(m.getParameterTypes()).contains(Backup.class)));
        assertEquals(List.of(List.of(OwnershipMaps.class)),
                     Arrays.stream(DirectBackups.class.getMethods())
                           .filter(m -> m.getName().equals("confirmation"))
                           .map(m -> List.of(m.getParameterTypes()))
                           .toList());
    }

    // Who has to report.

    /** Seven nodes with one region each, none with a backup yet. Nodes 5 and 6 are there to keep the copies of A. */
    private static DirectHarness seven() {
        return new DirectHarness(7, 1);
    }

    /** The copies of A go to nodes 5 and 6, those of the others to two of nodes 1 to 4 that are still there. */
    static List<Integer> keepersOf(DirectHarness h, int node) {
        return node == 0 ? List.of(5, 6)
                         : IntStream.rangeClosed(1, 4)
                                    .filter(i -> i != node && h.head()
                                                              .ownership()
                                                              .isCurrent(h.node(i).self(), h.node(i).run()))
                                    .limit(2)
                                    .boxed()
                                    .toList();
    }

    static Backup backedUp(DirectHarness h, int node) {
        var pending = h.backup(node, keepersOf(h, node));
        h.confirm(pending);
        h.readAll();
        return pending.backup();
    }

    static void die(DirectHarness h, int dead, int target) {
        h.evict(dead);
        h.takeOver(dead, target);
        h.readAll();
    }

    /** Every other node with an open run says that it has no copy, and the host has the region stopped. */
    static void stop(DirectHarness h, UUID region) {
        var node = h.host(region);
        var base = h.head().base(region).orElseThrow().backup();
        for (int i = 0; i < h.size(); i++) {
            var other = h.node(i);
            if (other != node && h.head().ownership().isCurrent(other.self(), other.run())) {
                node.recovery().hasNoCopy(base, other.self(), other.run());
            }
        }
        var stop = node.recovery()
                       .askToStop(region, node.maps(), node.run(), b -> node.states().fetched(b).isPresent())
                       .orElseThrow();
        assertEquals(List.of(), h.submit(h.indexOf(node.self()), stop).regionsSkipped());
        h.readAll();
        assertTrue(hosting(h, region).isStopped());
    }

    /** A's node and its two keepers are gone, and A is on node {@code target}. */
    static void loseTheKeepersOfA(DirectHarness h, int target) {
        die(h, 5, 4);
        die(h, 6, 4);
        die(h, 0, target);
    }

    static void restore(DirectHarness h, int node, UUID region) {
        h.fetch(node, region);
        assertTrue(h.restore(node).contains(region));
    }

    /** Whether the region may start when just these regions have reported. */
    private static boolean mayStart(DirectHarness h, int node, UUID region, UUID... reported) {
        var in = Set.of(reported);
        return h.node(node).handovers().mayStart(region, h.node(node).maps(), in::contains);
    }

    /** Whether the region may start when every region but these has reported. */
    private static boolean mayStartWithout(DirectHarness h, int node, UUID region, UUID... silent) {
        var out = Set.of(silent);
        return h.node(node).handovers().mayStart(region, h.node(node).maps(), q -> !out.contains(q));
    }

    /** Every region that had a backup to be started from when this one was taken over has to report. */
    @Test
    void aRegionStartsOnlyOnceAllOthersHaveReported() {
        var h = seven();
        for (int i = 0; i < 5; i++) {
            backedUp(h, i);
        }
        die(h, 1, 2);
        restore(h, 2, B);

        assertFalse(mayStart(h, 2, B));
        for (var silent : List.of(A, C, region(3), region(4))) {
            assertFalse(mayStartWithout(h, 2, B, silent), "without " + silent);
        }
        assertTrue(mayStart(h, 2, B, A, C, region(3), region(4)), "regions 5 and 6 have no backup");
        var node = h.node(2);
        List.of(2, 3, 4).forEach(h::report);
        assertThrows(IllegalStateException.class, () -> node.handovers().start(B, node.maps()), "not without A");
        assertFalse(runs(h, 2, B));
        h.start(2, B);
        assertTrue(runs(h, 2, B));
    }

    /** One that had no backup owes no report, also if it gets one in the meantime. */
    @Test
    void aRegionWithoutABackupOwesNoReport() {
        var h = seven();
        backedUp(h, 1);
        backedUp(h, 2);
        backedUp(h, 3);
        die(h, 1, 2);
        restore(h, 2, B);

        assertFalse(mayStart(h, 2, B, C));
        assertTrue(mayStart(h, 2, B, C, region(3)));
        backedUp(h, 0);
        assertTrue(mayStart(h, 2, B, C, region(3)), "it accepts something only now, after the takeover");
    }

    /**
     * A is stopped. The node that had made the backup of B had read by then which backup of A is the last, so B starts
     * without A's report. Until A is stopped, its report is waited for.
     */
    @Test
    void aRegionDoesWithoutTheReportOfAStoppedOneWhoseLastBackupWasKnown() {
        var h = seven();
        backedUp(h, 0);
        backedUp(h, 1);
        backedUp(h, 2);
        die(h, 1, 3);
        loseTheKeepersOfA(h, 2);
        restore(h, 3, B);

        assertFalse(mayStart(h, 3, B, C), "A waits, and is not stopped");
        stop(h, A);

        assertTrue(mayStart(h, 3, B, C));
        assertFalse(mayStart(h, 3, B), "C still has to report");
    }

    /** The same with a backup from after the stop. The last one of the stopped region is still on record. */
    @Test
    void aBackupFromAfterTheStopDoesWithoutTheReport() {
        var h = seven();
        backedUp(h, 0);
        backedUp(h, 1);
        backedUp(h, 2);
        die(h, 1, 4);
        loseTheKeepersOfA(h, 2);
        stop(h, A);
        backedUp(h, 2);
        die(h, 2, 4);
        restore(h, 4, C);

        assertTrue(mayStart(h, 4, C, B));
        assertFalse(mayStart(h, 4, C));
    }

    /** A had no backup when that of B was made: something may have gone on by way of it since, which B would not see. */
    @Test
    void aBackupThatNamesNoneOfTheStoppedRegionIsNotEnough() {
        var h = seven();
        var ofB = backedUp(h, 1);
        assertFalse(ofB.bases().containsKey(A));
        backedUp(h, 2);
        backedUp(h, 0);
        die(h, 1, 3);
        loseTheKeepersOfA(h, 2);
        stop(h, A);
        restore(h, 3, B);

        assertFalse(mayStart(h, 3, B, C));
        assertTrue(mayStart(h, 3, B, C, A));
    }

    /** A confirmed another backup after that of B was made. */
    @Test
    void aLaterBackupOfTheStoppedRegionMakesTheOtherWait() {
        var h = seven();
        backedUp(h, 0);
        backedUp(h, 1);
        backedUp(h, 2);
        backedUp(h, 0);
        die(h, 1, 3);
        loseTheKeepersOfA(h, 2);
        stop(h, A);
        restore(h, 3, B);

        assertFalse(mayStart(h, 3, B, C));
        assertTrue(mayStart(h, 3, B, C, A));
    }

    /** What counts is what the node had read when it made the backup, not when that was confirmed. */
    @Test
    void aBackupThatWasOnlyConfirmedAfterwardsIsNotEnough() {
        var h = seven();
        backedUp(h, 2);
        var pending = h.backup(1, keepersOf(h, 1));
        backedUp(h, 0);
        h.confirm(pending);
        h.readAll();
        die(h, 1, 3);
        loseTheKeepersOfA(h, 2);
        stop(h, A);
        restore(h, 3, B);

        assertFalse(mayStart(h, 3, B, C));
    }

    /** Two regions of one new host come from different backups. What one may do without, the other may not. */
    @Test
    void eachRegionLooksAtItsOwnBackup() {
        var h = seven();
        backedUp(h, 2);
        backedUp(h, 0);
        backedUp(h, 1);
        die(h, 1, 3);
        loseTheKeepersOfA(h, 4);
        stop(h, A);
        die(h, 2, 3);
        restore(h, 3, B);
        restore(h, 3, C);

        assertTrue(mayStart(h, 3, B, C));
        assertFalse(mayStart(h, 3, C, B));
        assertTrue(mayStart(h, 3, C, B, A));
    }

    /** B goes to node 3 and on to node 4 before node 3 has confirmed a backup of it. Its base stays that of node 1. */
    @Test
    void aBackupOfAnEarlierHostCountsAsItWasMade() {
        var h = seven();
        backedUp(h, 0);
        backedUp(h, 1);
        backedUp(h, 3);
        die(h, 1, 3);
        die(h, 3, 4);
        loseTheKeepersOfA(h, 4);
        assertEquals(h.node(1).self(), h.head().base(B).orElseThrow().backup().node());
        stop(h, A);
        restore(h, 4, B);

        assertTrue(mayStart(h, 4, B, region(3)));
        assertFalse(mayStart(h, 4, B));
    }

    // A fault in the reports.

    /**
     * A region says it got two entities from B, that no confirmed backup of its own has them, and that it has neither:
     * both are missing. One of them B's backup still owes, and that one alone would stop nothing. The other it does not
     * owe, which the rules exclude. It is reported as a fault that names the region and the crossing, the region does not
     * run, and nothing of it changes.
     */
    @Test
    void aRegionWithAMissingEntityThatItDoesNotOweIsAFaultAndDoesNotRun() {
        var h = crossedToBWhichOwes();
        var wait = takeOverB(h);
        restoreB(h);
        var node = h.node(2);
        var records = h.records(2, B);
        var owed = records.owed().firstKey();
        var gone = new Crossing("never", 1);
        var arrivals = Stream.of(owed, gone).map(c -> new Report.Arrived(c, false, null, false)).toList();
        h.report(2);
        node.handovers()
            .take(h.node(0).self(),
                  new Reports(List.of(new Report(A, h.node(0).run(), hosting(h, A).epoch(), B, hosting(h, B).epoch(), 0,
                                                 1, arrivals, new TreeSet<>(List.of(owed, gone))))), node.maps());

        assertFalse(h.tryStart(2, B));

        var fault = new RecoveryFault.Contradiction(B, hosting(h, B).epoch(), A, gone);
        assertEquals(List.of(fault), node.handovers().faults());
        assertEquals(records, h.records(2, B));
        assertFalse(runs(h, 2, B));
        assertThrows(IllegalStateException.class, () -> h.start(2, B), "nothing that comes later helps");
        assertTrue(h.backup(2).backup().region(B, hosting(h, B).epoch()).isEmpty());
        assertEquals(wait, hosting(h, B).awaited());
    }

    /**
     * What a faulted region's backup owes is never sent, so it takes nothing of what its node may owe. It is not taken
     * off a second time when the region goes. Node 2, which faults, keeps no copy of B's backup, so that the log takes
     * a stop of B. No node asks for one of a region that it has restored.
     */
    @Test
    void whatAFaultedRegionOwesDoesNotCountAgainstTheNode() {
        var h = new DirectHarness(5, 1);
        h.backupAll();
        h.born(B, "g", "g");
        go(h, B, "g", A);
        h.confirm(h.backup(1, List.of(3, 4)));
        h.readAll();
        h.evict(1);
        h.takeOver(1, 2);
        h.readAll();
        restoreB(h);
        var node = h.node(2);
        assertTrue(node.handovers().owedBytes(node.maps()) > 0);
        var gone = new Crossing("never", 1);
        node.handovers()
            .take(h.node(0).self(),
                  new Reports(List.of(new Report(A, h.node(0).run(), hosting(h, A).epoch(), B, hosting(h, B).epoch(), 0,
                                                 1, List.of(new Report.Arrived(gone, false, null, false)),
                                                 new TreeSet<>(List.of(gone))))), node.maps());
        h.reportAll();

        assertFalse(h.tryStart(2, B));

        assertEquals(0, node.handovers().owedBytes(node.maps()));
        assertEquals(0, h.owedAfresh(2), "counted again");
        h.evict(3);
        h.evict(4);
        h.readAll();
        h.stop(B);
        h.readAll();
        assertTrue(hosting(h, B).isStopped());
        assertEquals(List.of(), node.handovers().faults(), "the region has gone");
        assertEquals(0, node.handovers().owedBytes(node.maps()));
    }

    /**
     * The log takes a stop of a region that its host has restored, which no node asks for. The region goes, and what it
     * owes is no longer the node's.
     */
    @Test
    void whatARegionThatGoesOwesIsNoLongerTheNodes() {
        var h = new DirectHarness(5, 1);
        h.backupAll();
        h.born(B, "g", "g");
        go(h, B, "g", A);
        h.confirm(h.backup(1, List.of(3, 4)));
        h.readAll();
        h.evict(1);
        h.takeOver(1, 2);
        h.readAll();
        restoreB(h);
        var node = h.node(2);
        assertTrue(node.handovers().owedBytes(node.maps()) > 0);

        h.evict(3);
        h.evict(4);
        h.readAll();
        h.stop(B);
        h.readAll();

        assertEquals(0, node.handovers().owedBytes(node.maps()));
    }

    // The size of one call.

    /**
     * The new host's backup has the taken-over region too. One that no call takes is not sent and is reported, so that
     * no backup of that node is confirmed until it is smaller: the confirmed tick stands, and the base of the region
     * that it had before stays what it was, until splitting, which is a later increment.
     */
    @Test
    void aBackupThatATakeoverMadeTooBigIsReported() {
        var h = world();
        IntStream.range(0, 600).forEach(i -> h.born(B, "b" + i, "x".repeat(4000)));
        IntStream.range(0, 600).forEach(i -> h.born(C, "c" + i, "x".repeat(4000)));
        h.confirmed(1);
        assertTrue(h.backUpOnItsOwn(2), "before the takeover node 2 confirms its backups");
        takeOverB(h);
        restoreB(h);
        h.start(2, B);
        var node = h.node(2);
        var tick = h.head().ownership().confirmed(node.self(), node.run());
        var baseOfC = h.head().base(C);

        assertFalse(h.backUpOnItsOwn(2));

        assertTrue(node.backups().tooBig().isPresent());
        assertEquals(tick, h.head().ownership().confirmed(node.self(), node.run()));
        assertEquals(baseOfC, h.head().base(C));
    }

    /** A backup of node 0 with {@code padding} bytes of content, in entities of at most 4000 each. */
    private static Backup backupOf(DirectHarness h, int padding) {
        int full = padding / 4000;
        var residents = new ArrayList<>(IntStream.range(0, full)
                                                 .mapToObj(i -> new RegionState.Resident("e" + i, 1,
                                                                                         state("x".repeat(4000)), false))
                                                 .toList());
        residents.add(new RegionState.Resident("last", 1, state("x".repeat(1 + padding % 4000)), false));
        return new Backup(h.node(0).self(), h.node(0).run(), new BackupName(1L << 40, 1L << 40),
                          List.of(new RegionState(A, 1, residents)), List.of(), List.of());
    }

    private static boolean isSent(DirectHarness h, Backup backup) {
        var backups = new DirectBackups(h.node(0).self(), BackupTimes.DEFAULT, new TestClock(1000L));
        var view = IntStream.range(0, h.size()).mapToObj(i -> h.node(i).self()).toList();
        return !backups.made(backup, h.node(0).maps(), view).isEmpty();
    }

    /**
     * A keeper answers a takeover with the backup inside a message that is longer than the one that brought it. The
     * largest backup that is sent to keepers can be answered back.
     */
    @Test
    void theLargestBackupThatIsSentCanBeAnsweredBack() {
        var h = new DirectHarness(3, 1);
        int sent = 3_000_000, not = DirectBackups.ONE_CALL;
        assertTrue(isSent(h, backupOf(h, sent)));
        assertFalse(isSent(h, backupOf(h, not)));
        while (not - sent > 1) {
            int half = (sent + not) / 2;
            if (isSent(h, backupOf(h, half))) {
                sent = half;
            } else {
                not = half;
            }
        }

        var largest = backupOf(h, sent);
        var ask = new BackupAsk(largest.node(), largest.run(), largest.name());
        var answer = new BackupAnswer(ask, largest, h.node(1).run());

        assertTrue(OwnershipCodec.encodeMessage(largest, WORLD).length <= DirectBackups.ONE_CALL, "the backup");
        int answered = OwnershipCodec.encodeMessage(answer, WORLD).length;
        assertTrue(answered <= DirectBackups.ONE_CALL, "the answer: " + answered);
        assertTrue(answered > DirectBackups.ONE_CALL - 64, "and it was the largest: " + answered);
    }
}
