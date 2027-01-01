/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness.region;
import static com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers.Outcome.ACCEPTED;
import static com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers.Outcome.KNOWN;
import static com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers.Outcome.REFUSED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Courses of takeovers in a direct world, most of them those of the pure logic ({@code DirectNodeTest}), run over the
 * node code: every batch and message through its bytes, the log's rules, and backups whose confirmation each node
 * decides for itself. Four nodes with two regions each, unless a course says otherwise: regions 0 and 1 on node 0, 2 and
 * 3 on node 1, 4 and 5 on node 2, 6 and 7 on node 3. "e" is born in region 0 and is in a confirmed backup of node 0.
 */
@Timeout(60)
class DirectTakeoverCoursesTest {

    private static final UUID R0 = region(0);
    private static final UUID R1 = region(1);
    private static final UUID R2 = region(2);
    private static final UUID R4 = region(4);

    private static DirectHarness world() {
        var h = new DirectHarness(4, 2);
        h.backupAll();
        h.born(R0, "e", "e");
        backup(h, 0);
        return h;
    }

    private static void backup(DirectHarness h, int node) {
        assertTrue(h.backUpOnItsOwn(node), "node " + node + " has its backup confirmed");
    }

    private static Handover go(DirectHarness h, UUID from, String id, UUID to) {
        var departure = h.handOver(from, id, to);
        assertNull(departure.refused(), id + " may go");
        return departure.handover();
    }

    /** From the host that the log has for the region that it comes from. */
    private static RegionHandovers.Outcome take(DirectHarness h, Handover handover) {
        return h.take(h.host(handover.from()).self(), handover);
    }

    private static void cross(DirectHarness h, UUID from, UUID to) {
        assertEquals(ACCEPTED, take(h, go(h, from, "e", to)));
    }

    /** The node fails, and its regions go to these nodes. */
    private static void fail(DirectHarness h, int dead, Map<Integer, Integer> to) {
        h.evict(dead);
        h.takeOver(dead, to);
    }

    /** What the node owes of the region, as it would send it now. */
    private static List<Handover> owed(DirectHarness h, int node, UUID from) {
        return h.node(node)
                .handovers()
                .handovers(h.node(node).maps())
                .stream()
                .flatMap(s -> ((Handovers) s.message()).handovers().stream())
                .filter(o -> o.from().equals(from))
                .toList();
    }

    private static boolean runs(DirectHarness h, UUID region) {
        var host = h.host(region);
        return host.handovers().runs(region, host.maps());
    }

    /** The numbers of the regions that run with the entity in them: more than one is an entity that runs twice. */
    private static List<Integer> where(DirectHarness h, String id) {
        h.readAll();
        var in = new ArrayList<Integer>();
        for (int r = 0; r < h.regions(); r++) {
            var region = region(r);
            if (runs(h, region) && h.host(region).store(region).containsKey(id)) {
                in.add(r);
            }
        }
        return in;
    }

    /** All that is owed arrives, every region that can starts, and every node has a backup confirmed, again and again. */
    private static void settle(DirectHarness h) {
        for (int round = 0; round < 6; round++) {
            h.recover();
            for (int i = 0; i < h.size(); i++) {
                if (h.isOpen(i)) {
                    h.send(i);
                }
            }
            for (int i = 0; i < h.size(); i++) {
                if (h.isOpen(i)) {
                    backup(h, i);
                }
            }
            for (int i = 0; i < h.size(); i++) {
                if (h.isOpen(i)) {
                    h.summaries(i);
                }
            }
        }
        for (int r = 0; r < h.regions(); r++) {
            var region = region(r);
            if (!h.head().placement().hosting(region).orElseThrow().isStopped()) {
                assertTrue(runs(h, region), "region " + r + " runs");
                var records = h.host(region).handovers().records(region);
                assertEquals(Map.of(), records.owed(), "region " + r + " owes nothing");
                assertEquals(Map.of(), records.accepted(), "region " + r + " remembers nothing");
            }
        }
    }

    // What was accepted, and what died.

    /** "e" goes on from where it arrived and dies there. The report of the region that it arrived in still says so. */
    @Test
    void whatWasAcceptedIsReportedAfterTheEntityHasLeftAndDied() {
        var h = world();
        cross(h, R0, R2);
        backup(h, 1);
        cross(h, R2, R4);
        assertTrue(h.remove(R4, "e").removed());
        fail(h, 0, Map.of(0, 3, 1, 3));

        h.recover();

        assertEquals(List.of(), where(h, "e"), "node 0's backup has e, and it does not come back");
        settle(h);
        assertEquals(List.of(), where(h, "e"));
    }

    /** "e" dies where it arrived, of which no backup knows. The death takes the place of the entity on its way. */
    @Test
    void aDeathThatIsOwedAgainStaysADeath() {
        var h = world();
        cross(h, R0, R2);
        assertTrue(h.remove(R2, "e").removed());
        fail(h, 0, Map.of(0, 3, 1, 3));
        h.recover();
        assertTrue(owed(h, 3, R0).getFirst().dead());

        fail(h, 1, Map.of(2, 2, 3, 2));
        h.recover();

        assertEquals(ACCEPTED, take(h, owed(h, 3, R0).getFirst()));
        assertEquals(List.of(), where(h, "e"));
        settle(h);
        assertEquals(List.of(), where(h, "e"));
    }

    @Test
    void aCrossingThatNobodyHasGotIsTakenBack() {
        var h = world();
        go(h, R0, "e", R2);
        fail(h, 0, Map.of(0, 1, 1, 2));

        h.recover();

        assertEquals(List.of(0), where(h, "e"));
        settle(h);
        assertEquals(List.of(0), where(h, "e"));
    }

    // Takeovers.

    /** One copy of a report is late, and comes after the next takeover of the same region, at its new host. */
    @Test
    void aReportForAnEarlierTakeoverDoesNotCount() {
        var h = world();
        cross(h, R0, R2);
        backup(h, 1);
        fail(h, 0, Map.of(0, 3, 1, 3));
        h.fetch(3, R0);
        h.restore(3);
        var late = h.reports(1);
        fail(h, 3, Map.of(0, 2, 1, 2, 6, 2, 7, 2));
        for (int r : List.of(0, 1, 6, 7)) {
            h.fetch(2, region(r));
        }
        h.restore(2);

        late.forEach(s -> h.node(2).handovers().take(h.node(1).self(), (Reports) s.message(), h.node(2).maps()));

        h.report(2);
        assertFalse(h.node(2).handovers().mayStart(R0, h.node(2).maps()),
                    "the late report of node 1 is of the takeover before");
        h.report(1);
        assertTrue(h.node(2).handovers().mayStart(R0, h.node(2).maps()));
        h.recover();
        assertEquals(List.of(2), where(h, "e"));
    }

    /**
     * The regions of a dead node go to two nodes. One of these confirms a backup without "e", and the other fails before
     * it has any of its own, so that the first backup is used once more.
     */
    @Test
    void theSameBackupUsedTwiceBringsNothingBack() {
        var h = world();
        cross(h, R0, R1);
        backup(h, 0);
        cross(h, R1, R2);
        backup(h, 1);
        fail(h, 0, Map.of(0, 3, 1, 2));
        h.recover();
        backup(h, 3);
        h.summaries(3);

        fail(h, 2, Map.of(1, 3, 4, 1, 5, 1));
        h.recover();

        assertEquals(List.of(2), where(h, "e"));
        settle(h);
        assertEquals(List.of(2), where(h, "e"));
    }

    /** The receiver reports "e" and fails before any backup has it. The new host of the sender owes it again. */
    @Test
    void theNewHostOwesWhatAReporterLosesLater() {
        var h = world();
        cross(h, R0, R2);
        fail(h, 0, Map.of(0, 3, 1, 3));
        h.recover();
        assertEquals(1, owed(h, 3, R0).size());

        fail(h, 1, Map.of(2, 2, 3, 2));
        h.recover();

        assertEquals(List.of(), where(h, "e"), "on its way");
        h.send(3);
        assertEquals(List.of(2), where(h, "e"));
        settle(h);
        assertEquals(List.of(2), where(h, "e"));
    }

    /** The receiver reports "e" and fails before the sender's region has started with the report. It is owed all the same. */
    @Test
    void aReporterDiesAfterItHasReportedAnArrivalThatNoBackupHas() {
        var h = world();
        cross(h, R0, R2);
        h.host(R2).store(R2).put("e", DirectHarness.state("changed"));
        fail(h, 0, Map.of(0, 3, 1, 3));
        h.fetch(3, R0);
        h.fetch(3, R1);
        h.restore(3);
        h.reportAll();

        fail(h, 1, Map.of(2, 2, 3, 2));
        h.recover();

        assertEquals(DirectHarness.state("changed"), owed(h, 3, R0).getFirst().state(), "as the report had it");
        h.send(3);
        assertEquals(List.of(2), where(h, "e"));
        settle(h);
        assertEquals(List.of(2), where(h, "e"));
    }

    @Test
    void oneEntryRefusesAllLateMessagesOfADeadNode() {
        var h = world();
        h.born(R1, "f", "f");
        var fromZero = go(h, R0, "e", R2);
        var fromOne = go(h, R1, "f", R4);
        var old = h.node(0).self();
        fail(h, 0, Map.of(0, 1, 1, 3));

        assertEquals(REFUSED, h.take(old, fromZero));
        assertEquals(REFUSED, h.take(old, fromOne));

        h.recover();
        assertEquals(List.of(0), where(h, "e"));
        // f was born after the last backup of node 0, and nobody else has got it: it is lost with that node
        assertEquals(List.of(), where(h, "f"));
        settle(h);
        assertEquals(List.of(0), where(h, "e"));
    }

    /** "e" gets the same number twice, for different regions. The first message comes last. */
    @Test
    void aNumberThatIsUsedAgainAfterATakeoverIsNoOther() {
        var h = world();
        var first = go(h, R0, "e", R2);
        var old = h.node(0).self();
        fail(h, 0, Map.of(0, 3, 1, 3));
        h.recover();

        var second = go(h, R0, "e", R4);

        assertEquals(first.crossing(), second.crossing());
        assertEquals(ACCEPTED, take(h, second));
        assertEquals(REFUSED, h.take(old, first));
        assertEquals(List.of(4), where(h, "e"));
        settle(h);
        assertEquals(List.of(4), where(h, "e"));
    }

    /**
     * The sender's new host sends "e" again, and fails while that message is on the way. A receiver that has read of it
     * refuses the message. One that has not takes it, reports it to the next host once it has read, and knows "e" when
     * that one sends it.
     */
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void theSenderFailsWhileAHandoverOfItsLaterEpochIsOnTheWay(boolean receiverIsBehind) {
        var h = world();
        go(h, R0, "e", R2);
        backup(h, 0); // it owes e
        fail(h, 0, Map.of(0, 3, 1, 3));
        h.recover();
        var second = owed(h, 3, R0).getFirst();
        var third = h.node(3).self();
        h.evict(3);
        h.submitTakeover(3, Map.of(0, 2, 1, 2, 6, 2, 7, 2));
        h.readAllBut(2, 0);
        h.readAllBut(1, receiverIsBehind ? h.logSize() : 0);

        assertEquals(receiverIsBehind ? ACCEPTED : REFUSED, h.take(third, second));
        h.readAll();
        h.recover();
        h.send(2);

        assertEquals(List.of(2), where(h, "e"));
        settle(h);
        assertEquals(List.of(2), where(h, "e"));
    }

    // Closing slots.

    /**
     * Before a takeover "e" comes under one slot, and after it again under another that is delayed. Meanwhile both sides
     * have forgotten the crossing.
     */
    private static Handover forgottenRetry(DirectHarness h) {
        cross(h, R0, R2);
        fail(h, 0, Map.of(0, 3, 1, 3));
        h.recover();
        var late = owed(h, 3, R0).getFirst();
        backup(h, 1);
        h.summaries(1, 3);
        assertEquals(List.of(), owed(h, 3, R0));
        backup(h, 3);
        h.summaries(3, 1);
        assertEquals(Map.of(), h.records(1, R2).accepted());
        return late;
    }

    @Test
    void aLateRetryIsKnownAfterItsCrossingIsForgotten() {
        var h = world();
        var late = forgottenRetry(h);
        assertTrue(h.remove(R2, "e").removed());

        assertEquals(KNOWN, take(h, late));

        assertEquals(List.of(), where(h, "e"));
    }

    /** The receiver fails before a backup has the closed slot. Then the backup has the crossing itself. */
    @Test
    void theReceiverFailsBeforeAClosedSlotIsSaved() {
        var h = world();
        var late = forgottenRetry(h);
        fail(h, 1, Map.of(2, 2, 3, 2));
        h.recover();
        assertEquals(List.of(2), where(h, "e"));

        assertEquals(KNOWN, take(h, late));

        settle(h);
        assertEquals(List.of(2), where(h, "e"));
    }

    /** A summary made before a takeover, of the last confirmed backup of the region still, changes nothing afterwards. */
    @Test
    void aSummaryFromBeforeATakeoverChangesNothing() {
        var h = world();
        cross(h, R0, R2);
        backup(h, 1);
        h.summaries(1, 0);
        backup(h, 0); // it owes e no more
        var earlier = h.node(0)
                       .handovers()
                       .summaries(h.node(0).maps())
                       .stream()
                       .filter(s -> s.target().equals(h.node(1).self()))
                       .toList();
        fail(h, 0, Map.of(0, 2, 1, 3));
        h.recover();
        h.born(R0, "child", "child");
        assertEquals(ACCEPTED, take(h, go(h, R0, "child", R2)));
        var before = h.records(1, R2);
        var got = before.got().get(R0);
        assertEquals(2, got.epoch());

        earlier.forEach(s -> h.deliver(0, s));

        assertEquals(before, h.records(1, R2));
    }

    // One of the two keepers.

    /** The node that made the backup and one of its keepers are lost. The other one's copy is all that is needed. */
    @Test
    void theOtherKeeperHasTheWholeBackup() {
        var h = world();
        cross(h, R0, R2);
        backup(h, 1);
        var keepers = h.head().base(R2).orElseThrow().keepers().runs().keySet().stream().map(h::indexOf).toList();
        assertEquals(2, keepers.size());
        var lost = keepers.getFirst();
        var left = keepers.getLast();
        var host = List.of(0, 1, 2, 3).stream().filter(i -> i != 1 && i != lost && i != left).findFirst().orElseThrow();
        h.evict(lost);
        h.evict(1);
        h.takeOver(1, Map.of(2, host, 3, host));

        h.fetchFrom(left, host, R2);
        h.restore(host);
        h.takeOverTheRest(left);
        h.recover();

        assertEquals(List.of(2), where(h, "e"));
    }

    // Two regions at once, and a second failure.

    /** Two regions are taken over, and each starts only with what the other's restored backup says. */
    @Test
    void twoRegionsThatAreBeingRecoveredReportToEachOther() {
        var h = world();
        cross(h, R0, R2);
        backup(h, 1);
        fail(h, 0, Map.of(0, 3, 1, 3));
        fail(h, 1, Map.of(2, 2, 3, 2));

        var started = h.recover();

        assertTrue(started.containsAll(List.of(R0, R2)), started.toString());
        assertEquals(List.of(2), where(h, "e"));
        settle(h);
        assertEquals(List.of(2), where(h, "e"));
    }

    /**
     * RDR-027's case: a node has X from one backup and takes Y from another's, and fails before it has confirmed a backup
     * of both. The two go to different nodes, and each is restored from its own backup again. "e" had gone from Y to X,
     * and Y's backup is from before that.
     */
    @Test
    void bothBasesAreUsedAgainAfterASecondFailure() {
        var h = new DirectHarness(5, 1);
        h.backupAll();
        var x = region(0);
        var y = region(1);
        h.born(y, "e", "e");
        backup(h, 1); // Y's: e is there
        assertEquals(ACCEPTED, take(h, go(h, y, "e", x)));
        backup(h, 0); // X's: e has arrived
        fail(h, 0, Map.of(0, 2));
        fail(h, 1, Map.of(1, 2));
        h.recover();
        assertEquals(List.of(0), where(h, "e"));

        fail(h, 2, Map.of(0, 3, 1, 4, 2, 3));
        h.recover();

        assertEquals(List.of(0), where(h, "e"));
        settle(h);
        assertEquals(List.of(0), where(h, "e"));
    }

    // Stopped regions, and the operator's restart.

    /** Seven nodes with one region each; region 0's backup is kept by nodes 5 and 6, which are lost with its host. */
    private static DirectHarness stopped(int host) {
        var h = new DirectHarness(7, 1);
        DirectRecoveryTest.backedUp(h, 0);
        h.born(R0, "e", "e");
        for (int i = 0; i < 5; i++) {
            DirectRecoveryTest.backedUp(h, i);
        }
        DirectRecoveryTest.loseTheKeepersOfA(h, host);
        DirectRecoveryTest.stop(h, R0);
        return h;
    }

    /** A stopped region starts again from the backup that it was stopped on, once somebody has a copy after all. */
    @Test
    void aStoppedRegionStartsAgainFromItsLastBackup() {
        var h = stopped(2);

        h.startAgain(R0, 3);
        var started = h.recover();

        assertEquals(List.of(R0), started);
        assertEquals(List.of(0), where(h, "e"));
    }

    /** A copy that turns up does nothing by itself: a stopped region waits for the operator. */
    @Test
    void aCopyThatTurnsUpStartsNothingByItself() {
        var h = stopped(2);

        var started = h.recover();

        assertEquals(List.of(), started);
        assertEquals(List.of(), h.restore(2));
        assertEquals(List.of(), where(h, "e"));
        assertTrue(h.head().placement().hosting(R0).orElseThrow().isStopped());
    }

    /**
     * Two regions are stopped, and "e" had gone from one to the other. Once both are to start again, each reports from its
     * backup, so that neither waits for good, and "e" is only where it had gone.
     */
    @Test
    void stoppedRegionsDoNotWaitForEachOther() {
        var h = new DirectHarness(7, 1);
        for (int i = 0; i < 2; i++) {
            h.confirm(h.backup(i, List.of(5, 6)));
        }
        h.readAll();
        h.born(R0, "e", "e");
        h.confirm(h.backup(0, List.of(5, 6)));
        h.readAll();
        assertEquals(ACCEPTED, take(h, go(h, R0, "e", R1)));
        h.confirm(h.backup(1, List.of(5, 6)));
        h.readAll();
        for (int i = 2; i < 5; i++) {
            DirectRecoveryTest.backedUp(h, i);
        }
        DirectRecoveryTest.loseTheKeepersOfA(h, 2);
        DirectRecoveryTest.die(h, 1, 3);
        DirectRecoveryTest.stop(h, R0);
        DirectRecoveryTest.stop(h, R1);

        h.startAgain(R0, 4);
        h.startAgain(R1, 4);
        var started = h.recover();

        assertTrue(started.containsAll(List.of(R0, R1)), started.toString());
        assertEquals(List.of(1), where(h, "e"));
    }

    /** The step of the restart at which the new host dies. */
    private enum Step {
        BEFORE_IT_RESTORES, BEFORE_IT_STARTS, BEFORE_ITS_BACKUP
    }

    @ParameterizedTest
    @EnumSource(Step.class)
    void theNewHostOfARestartedRegionDies(Step step) {
        var h = stopped(2);
        h.startAgain(R0, 3);
        if (step != Step.BEFORE_IT_RESTORES) {
            h.fetch(3, R0);
            h.restore(3);
        }
        if (step == Step.BEFORE_ITS_BACKUP) {
            assertEquals(List.of(R0), h.recover());
        }

        h.evict(3);
        h.takeOver(3, Map.of(0, 4, 3, 4));
        h.recover();

        assertEquals(List.of(0), where(h, "e"));
    }

    // Regions without a first backup.

    /** Its new host waits for nobody, but for its own first backup, and begins empty. */
    @Test
    void aRegionThatNeverHadABackupBeginsEmptyWithItsNewHost() {
        var h = new DirectHarness(4, 1);
        for (int i = 1; i < 4; i++) {
            backup(h, i);
        }
        fail(h, 0, Map.of(0, 1));

        assertEquals(Map.of(), h.node(1).recovery().wanted(h.node(1).maps(), h.node(1).run()));
        assertFalse(runs(h, R0));
        assertThrows(IllegalStateException.class, () -> h.born(R0, "x", "x"));
        backup(h, 1);

        assertTrue(runs(h, R0));
        h.born(R0, "x", "x");
        assertEquals(List.of(0), where(h, "x"));
    }
}
