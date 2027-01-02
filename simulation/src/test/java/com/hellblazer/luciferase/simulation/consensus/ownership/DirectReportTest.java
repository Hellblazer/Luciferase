/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The reports of a takeover in a direct world, and what the start of the taken-over region makes of them (RDR-027, "B.
 * Reconcile on takeover"). Five nodes with one region each, A to E on nodes 0 to 4, all backed up. In most courses B
 * gives entities to C and node 1 dies, and node 3 has B from then on. The states of the entities change between the
 * steps, so that it shows which one a report has.
 */
@Timeout(60)
class DirectReportTest {

    private static final UUID A = DirectHarness.region(0);
    private static final UUID B = DirectHarness.region(1);
    private static final UUID C = DirectHarness.region(2);
    /** Small enough that a report of {@link #MANY} handovers goes in parts, also when no states go along. */
    private static final int  SMALL = 320;

    private static final String[] MANY = IntStream.range(0, 12).mapToObj(i -> "x" + i).toArray(String[]::new);

    private static DirectHarness world() {
        return world(DirectBackups.ONE_CALL);
    }

    private static DirectHarness world(int messageLimit) {
        var h = new DirectHarness(5, 1, RegionHandovers.OWED_BYTES, messageLimit);
        h.backupAll();
        return h;
    }

    /** Born in B, in a confirmed backup of B's, and then handed to C, which accepts it. */
    private static void crossToC(DirectHarness h, String... ids) {
        for (var id : ids) {
            h.born(B, id, "born");
        }
        h.confirmed(1);
        for (var id : ids) {
            assertEquals(RegionHandovers.Outcome.ACCEPTED,
                         h.take(h.node(1).self(), h.handOver(B, id, C).handover()));
        }
    }

    /** The node dies, and the target has its regions, restored. */
    private static void fail(DirectHarness h, int dead, int target) {
        h.evict(dead);
        h.takeOverTheRest(target);
    }

    /** C's state of the entity changes. */
    private static void move(DirectHarness h, String id, String to) {
        var store = h.host(C).store(C);
        assertNotNull(store.get(id), id + " is not in C");
        store.put(id, DirectHarness.state(to));
    }

    private static List<Report> reportsIn(List<Backups.Send> sends, UUID from, UUID to) {
        return sends.stream()
                    .flatMap(s -> ((Reports) s.message()).reports().stream())
                    .filter(r -> r.from().equals(from) && r.to().equals(to))
                    .toList();
    }

    /** The parts of what C has for B, as the node that has C would send them now: one message each. */
    private static List<Backups.Send> partsOfC(DirectHarness h) {
        var node = h.hostIndex(C);
        var host = h.host(B).self();
        return reportsIn(h.reports(node), C, B).stream()
                                               .map(r -> new Backups.Send(host, new Reports(List.of(r))))
                                               .toList();
    }

    private static List<String> bytes(List<Backups.Send> sends) {
        return sends.stream()
                    .map(s -> s.target() + Arrays.toString(OwnershipCodec.encodeMessage(s.message(),
                                                                                       DirectHarness.WORLD)))
                    .toList();
    }

    /** Every report but those of these regions. */
    private static void reportAllBut(DirectHarness h, UUID... withheld) {
        var out = Set.of(withheld);
        for (int i = 0; i < h.size(); i++) {
            if (!h.head().ownership().isCurrent(h.node(i).self(), h.node(i).run())) {
                continue;
            }
            for (var send : h.reports(i)) {
                var some = ((Reports) send.message()).reports().stream().filter(r -> !out.contains(r.from())).toList();
                h.deliver(i, new Backups.Send(send.target(), new Reports(some)));
            }
        }
    }

    private static boolean mayStart(DirectHarness h) {
        var node = h.host(B);
        return node.handovers().mayStart(B, node.maps());
    }

    private static void startB(DirectHarness h) {
        assertTrue(h.tryStart(h.hostIndex(B), B), "no fault");
    }

    private static Map<Crossing, HandoverRecords.Owed> owedByB(DirectHarness h) {
        return h.records(h.hostIndex(B), B).owed();
    }

    private static HandoverRecords.Owed owes(UUID to, long slot, String state) {
        return new HandoverRecords.Owed(to, slot, state == null ? null : DirectHarness.state(state), state == null);
    }

    private static Crossing first(String id) {
        return new Crossing(id, 1);
    }

    // What a report says, and when it says it.

    /**
     * x goes from B to C, and changes there. B's host dies. C makes its report once it has read the takeover: it has x
     * with the state of that moment, not with the one that it came with. B starts and owes x to C with that state.
     */
    @Test
    void aReportHasTheStateAsItIsWhenItIsMade() {
        var h = world();
        crossToC(h, "x");
        move(h, "x", "a while in C");
        fail(h, 1, 3);
        move(h, "x", "when the report is made");

        var report = reportsIn(h.reports(2), C, B).getFirst();

        assertEquals(List.of(new Report.Arrived(first("x"), false, DirectHarness.state("when the report is made"),
                                                false)), report.arrivals());
        assertEquals(new TreeSet<>(List.of(first("x"))), report.accepted());
        h.reportAll();
        startB(h);
        assertEquals(Map.of(first("x"), owes(C, 1, "when the report is made")), owedByB(h));
        assertTrue(h.node(3).store(B).isEmpty(), "x, which B's backup still had, is taken out of B");
    }

    /**
     * Twelve entities go from B to C, and B's host dies. C's report goes in parts. Then the states change in C, and one more
     * entity comes to C from A. What C sends again is the first report, byte for byte, its parts and their division
     * included.
     */
    @Test
    void aRepeatIsTheFirstReportByteForByte() {
        var h = world(SMALL);
        crossToC(h, MANY);
        fail(h, 1, 3);
        var first = bytes(partsOfC(h));
        assertTrue(first.size() > 2, "the report is split: " + first.size());

        Arrays.stream(MANY).forEach(id -> move(h, id, "later"));
        h.born(A, "y", "born");
        assertEquals(RegionHandovers.Outcome.ACCEPTED, h.take(h.node(0).self(), h.handOver(A, "y", C).handover()));

        assertEquals(first, bytes(partsOfC(h)));
    }

    /**
     * B's host dies. Of C's report, which has two parts or more, one reaches B's new host, and then C's host dies too.
     * The part is of a report that will never be whole. C's new host makes a report of its own from C's backup, and that
     * one counts.
     */
    @Test
    void aReportThatIsNotWholeWhenItsRegionIsTakenOverIsDroppedAndTheSuccessorsCounts() {
        var h = world(SMALL);
        crossToC(h, MANY);
        h.confirmed(2);
        fail(h, 1, 3);
        var parts = partsOfC(h);
        h.deliver(2, parts.getFirst());
        reportAllBut(h, C);
        assertFalse(mayStart(h));

        fail(h, 2, 4);
        assertFalse(mayStart(h), "the part that came does not count");
        h.report(4);

        startB(h);
        assertEquals(Map.of(), owedByB(h), "C's backup has all of them, so that B owes nothing");
        assertTrue(h.node(3).store(B).isEmpty());
    }

    /**
     * x and y go from B to C, which removes y again. C's whole report reaches B's new host, and then C's host dies before
     * any backup of C's. The report stays. B starts, and owes C's successor x as the report has it and the removal of y:
     * the successor accepts y as one that has died, which it never had alive.
     */
    @Test
    void aWholeReportStaysWhenItsRegionIsTakenOver() {
        var h = world();
        crossToC(h, "x", "y");
        assertTrue(h.remove(C, "y").removed());
        move(h, "x", "in the report");
        fail(h, 1, 3);
        h.reportAll();

        fail(h, 2, 4);
        h.report(4);
        startB(h);

        assertEquals(Map.of(first("x"), owes(C, 1, "in the report"), first("y"), owes(C, 2, null)), owedByB(h));
        h.start(4, C);
        assertEquals(List.of(RegionHandovers.Outcome.ACCEPTED, RegionHandovers.Outcome.ACCEPTED), h.send(3));
        assertEquals(Map.of("x", DirectHarness.state("in the report")), h.node(4).store(C));
        assertEquals(Set.of("y"), h.records(4, C).died());
    }

    /**
     * C reports x as there. Then x is removed in C, and C's host dies before a confirmed backup has the removal. B owes x
     * as the report has it, and C's successor takes it: x is back. That is the cost of freezing the report, and the same
     * loss as that of any removal which no confirmed backup has.
     */
    @Test
    void anEntityThatIsRemovedAfterTheReportComesBackIfTheRemovalIsInNoBackup() {
        var h = world();
        crossToC(h, "x");
        move(h, "x", "in the report");
        fail(h, 1, 3);
        h.reportAll();
        assertTrue(h.remove(C, "x").removed());

        fail(h, 2, 4);
        startB(h);
        h.start(4, C);
        h.send(3);

        assertEquals(Map.of("x", DirectHarness.state("in the report")), h.node(4).store(C), "x is alive again");
    }

    // Whose part counts.

    /**
     * A part counts only from the host that B's new host has for C by its own log. One from another node is dropped. So is
     * one from C's new host while B's host has not read that C was taken over: it is not kept for later, and the next
     * repeat counts.
     */
    @Test
    void aPartCountsOnlyFromTheHostThatTheReceiverHasForTheRegion() {
        var h = world();
        crossToC(h, "x");
        h.confirmed(2);
        fail(h, 1, 3);
        reportAllBut(h, C);
        var real = partsOfC(h).getFirst();
        h.deliver(0, real);
        assertFalse(mayStart(h), "node 0 does not have C");

        var read = h.logSize();
        h.evict(2);
        h.takeOver(2, 4);
        h.readAllBut(4, 0);
        h.fetch(4, C);
        h.restore(4);
        h.report(4);
        h.readAll();
        assertTrue(h.logSize() > read);
        assertFalse(mayStart(h), "what came while node 3 was behind is not kept");

        h.report(4);
        assertTrue(mayStart(h));
    }

    /**
     * The epoch and the run that a report names for C both have to be what B's new host has for it. The run follows from
     * the epoch, so that only a fault in the code could give another.
     */
    @Test
    void aPartThatNamesAnotherEpochOrRunOfItsRegionIsDropped() {
        var h = world();
        crossToC(h, "x");
        fail(h, 1, 3);
        reportAllBut(h, C);
        var real = reportsIn(h.reports(2), C, B).getFirst();
        for (var other : List.of(new Report(C, real.run() + 1, real.fromEpoch(), B, real.epoch(), 0, 1, real.arrivals(),
                                            real.accepted()),
                                 new Report(C, real.run(), real.fromEpoch() + 1, B, real.epoch(), 0, 1,
                                            real.arrivals(), real.accepted()),
                                 new Report(C, real.run(), real.fromEpoch(), B, real.epoch() + 1, 0, 1,
                                            real.arrivals(), real.accepted()))) {
            h.deliver(2, new Backups.Send(h.host(B).self(), new Reports(List.of(other))));
            assertFalse(mayStart(h), other.toString());
        }
        h.deliver(2, new Backups.Send(h.host(B).self(), new Reports(List.of(real))));
        assertTrue(mayStart(h));
    }

    /**
     * Parts add up only if they are of one report. C is taken over between them: a part of the old host's and one of the
     * new host's make none. Then B is taken over again: a part that was made for the takeover before does not count for
     * this one.
     */
    @Test
    void aRegionNeverStartsOnPartsOfTwoReports() {
        var h = world(SMALL);
        crossToC(h, MANY);
        h.confirmed(2);
        fail(h, 1, 3);
        reportAllBut(h, C);
        var old = partsOfC(h);
        h.deliver(2, old.getFirst());

        fail(h, 2, 4);
        var successor = partsOfC(h);
        assertTrue(successor.size() > 1);
        successor.stream().skip(1).forEach(p -> h.deliver(4, p));
        assertFalse(mayStart(h), "a part of the old report does not stand in for one of the new");
        h.deliver(4, successor.getFirst());
        assertTrue(mayStart(h));

        // B's host dies before it has started B: the parts for its takeover are of no use to the next.
        var forTheFirstTakeover = reportsIn(h.reports(4), C, B);
        fail(h, 3, 0);
        reportAllBut(h, C);
        var now = partsOfC(h);
        now.stream().skip(1).forEach(p -> h.deliver(4, p));
        h.deliver(4, new Backups.Send(h.host(B).self(), new Reports(List.of(forTheFirstTakeover.getFirst()))));
        assertFalse(mayStart(h));
        h.deliver(4, now.getFirst());
        assertTrue(mayStart(h));
    }

    // Reports that come before the region is restored.

    /**
     * B's host dies, and C reports before B's new host has B's backup. The report is kept: B starts on it once the backup
     * has come, with no repeat.
     */
    @Test
    void aReportThatComesBeforeTheBackupCounts() {
        var h = world();
        crossToC(h, "x");
        move(h, "x", "in the report");
        h.evict(1);
        h.takeOver(1, 3);
        h.readAll();
        h.reportAll();
        assertFalse(mayStart(h), "B is not restored");

        h.fetch(3, B);
        assertEquals(List.of(B), h.restore(3));

        assertTrue(mayStart(h), "nothing has to be sent again");
        startB(h);
        assertEquals(Map.of(first("x"), owes(C, 1, "in the report")), owedByB(h));
        assertTrue(h.node(3).store(B).isEmpty());
    }

    /**
     * Seven nodes. R's host dies and node 4 has R, without its backup yet. Q's report comes, and then Q's host dies with
     * both keepers of Q's backup, so that Q is stopped. Q's confirmed backup is newer than the one that R's backup names,
     * so that R can't do without a report of Q's: the one that came before R was restored is the one.
     */
    @Test
    void aRegionWhoseReporterIsLostBeforeTheBackupComesStartsOnTheReportThatCame() {
        var h = new DirectHarness(7, 1);
        h.backupAll();
        var r = DirectHarness.region(0);
        var q = DirectHarness.region(1);
        h.born(0, r, "e", "v0");
        h.confirm(h.backup(0, List.of(5, 6)));
        h.readAll();
        h.confirm(h.backup(1, List.of(2, 3)));
        h.readAll();
        h.evict(0);
        h.takeOver(0, 4);
        h.readAll();
        h.report(1);

        h.fetch(4, r);
        h.restore(4);
        for (int i : new int[] { 2, 3, 4, 5, 6 }) {
            h.report(i);
        }
        h.evict(2);
        h.evict(3);
        h.evict(1);
        h.takeOver(1, 5);
        h.readAll();
        h.stop(q);
        h.readAll();
        h.reportAll();

        assertTrue(h.mayStart(4, r));
        assertTrue(h.tryStart(4, r));
    }

    /** B's host dies, node 3 has B without its backup, and all others report. Nodes 0 and 4 keep that backup. */
    private static DirectHarness reportedEarly() {
        var h = world();
        crossToC(h, "x");
        h.confirm(h.backup(1, List.of(0, 4)));
        h.readAll();
        h.evict(1);
        h.takeOver(1, 3);
        h.readAll();
        h.reportAll();
        assertEquals(Set.of(A, C, DirectHarness.region(3), DirectHarness.region(4)), held(h, 3));
        return h;
    }

    private static Set<UUID> held(DirectHarness h, int node) {
        return h.node(node).handovers().reportersHeld(B);
    }

    /** The keepers of B's backup die too, and B is stopped. */
    private static void stopB(DirectHarness h) {
        h.evict(0);
        h.evict(4);
        h.readAll();
        h.stop(B);
    }

    private static RegionRestart restartOfB(DirectHarness h, int target) {
        var stopped = h.head().placement().hosting(B).orElseThrow();
        return new RegionRestart(B, stopped.epoch(), h.head().base(B).orElseThrow().backup(), h.node(target).self());
    }

    @Test
    void whatCameForARegionGoesWhenItIsStopped() {
        var h = reportedEarly();

        stopB(h);
        h.readAll();

        assertEquals(Set.of(), held(h, 3));
    }

    /** Stopped and started again on the same node, which reads both at once. Nothing from before counts. */
    @Test
    void whatCameForARegionGoesWithItsEpoch() {
        var h = reportedEarly();
        stopB(h);
        h.submit(2, restartOfB(h, 3));

        h.readAsOne(3);

        assertEquals(Set.of(), held(h, 3));
        h.fetch(3, B);
        assertEquals(List.of(B), h.restore(3));
        assertFalse(mayStart(h), "the reports were for the epoch before");
        h.takeOverTheRest(2); // the regions of the keepers
        h.reportAll();
        assertTrue(mayStart(h));
    }

    @Test
    void whatCameForARegionGoesWhenAnotherNodeHasIt() {
        var h = reportedEarly();
        stopB(h);
        h.submit(2, restartOfB(h, 2));

        h.readAsOne(3);

        assertEquals(Set.of(), held(h, 3));
    }

    /** Neither by the run that is over, nor for a report that comes to it afterwards. */
    @Test
    void aNodeWhoseRunIsOverHoldsNoReports() {
        var h = reportedEarly();
        var late = h.reports(2);

        h.evict(3);
        h.read(3);
        while (h.read(3)) {
            // to the end
        }
        assertEquals(Set.of(), held(h, 3));
        late.stream().filter(s -> s.target().equals(h.node(3).self())).forEach(s -> h.deliver(2, s));
        assertEquals(Set.of(), held(h, 3));
    }

    /**
     * Once B has started nothing is held for it, and nothing more is taken, also while the maps still show it waiting. A
     * report to a node that does not have the region is not taken either.
     */
    @Test
    void nothingIsHeldForARegionThatHasStartedOrIsElsewhere() {
        var h = world();
        crossToC(h, "x");
        fail(h, 1, 3);
        var toB = reportsIn(h.reports(2), C, B).getFirst();
        h.deliver(2, new Backups.Send(h.node(0).self(), new Reports(List.of(toB))));
        assertEquals(Set.of(), held(h, 0), "node 0 does not have B");
        h.reportAll();
        assertFalse(held(h, 3).isEmpty());

        startB(h);

        assertEquals(Set.of(), held(h, 3));
        h.reportAll();
        assertEquals(Set.of(), held(h, 3));
    }

    /** Made up: a node makes the parts of a report once, so that all of them say in how many they are. */
    @Test
    void partsThatDoNotAgreeOnTheirNumberMakeNoReport() {
        var h = world();
        fail(h, 1, 3);
        reportAllBut(h, C);

        craftFromC(h, 0, 2);
        craftFromC(h, 1, 3);
        assertFalse(mayStart(h));

        craftFromC(h, 1, 2);
        assertTrue(mayStart(h));
    }

    private static void craftFromC(DirectHarness h, int part, int parts) {
        var node = h.node(3);
        var from = h.head().placement().hosting(C).orElseThrow();
        var to = h.head().placement().hosting(B).orElseThrow();
        var report = new Report(C, h.host(C).run(), from.epoch(), B, to.epoch(), part, parts, List.of(), new TreeSet<>());
        node.handovers().take(h.node(2).self(), new Reports(List.of(report)), node.maps());
    }

    /** Made up: a region makes no report for itself. */
    @Test
    void aRegionsReportForItselfIsNotTaken() {
        var h = world();
        h.born(B, "x", "born");
        h.confirmed(1);
        fail(h, 1, 3);
        var node = h.node(3);
        var epoch = h.head().placement().hosting(B).orElseThrow().epoch();
        var report = new Report(B, node.run(), epoch, B, epoch, 0, 1, List.of(),
                                new TreeSet<>(List.of(new Crossing("x", 1))));
        node.handovers().take(node.self(), new Reports(List.of(report)), node.maps());
        h.reportAll();

        startB(h);

        assertEquals(Set.of("x"), node.store(B).keySet());
    }

    /**
     * A report is kept as it was made while it counts. It goes with the region that it is from and with the arrival of
     * the region that it is for, and a region that is stopped and restored again here reports anew, under its new epoch.
     */
    @Test
    void aReportThatNoLongerCountsIsMadeAnewOrNotKept() {
        var h = new DirectHarness(7, 1);
        h.backupAll();
        var r = DirectHarness.region(0);
        var q = DirectHarness.region(1);
        h.confirm(h.backup(0, List.of(5, 6)));
        h.readAll();
        h.confirm(h.backup(1, List.of(2, 3)));
        h.readAll();
        h.evict(0);
        h.takeOver(0, 4);
        h.readAll();
        h.fetch(4, r);
        h.restore(4);
        h.evict(1);
        h.takeOver(1, 5);
        h.readAll();
        h.fetch(5, q);
        h.restore(5);
        var node = h.node(5);
        assertFalse(reportsOf(node, q, r).isEmpty()); // made, and not sent
        assertTrue(node.handovers().reportsKept(q).contains(r));

        h.report(2); // while they live: their regions report for r
        h.report(3);
        h.evict(2);
        h.evict(3);
        h.readAll();
        h.stop(q);
        h.readAll();
        assertEquals(Set.of(), node.handovers().reportsKept(q), "the region has gone");

        h.startAgain(q, 5);
        h.fetch(5, q);
        assertEquals(List.of(q), h.restore(5));
        var epoch = h.head().placement().hosting(q).orElseThrow().epoch();
        var anew = reportsOf(node, q, r);
        assertFalse(anew.isEmpty());
        anew.forEach(report -> assertEquals(epoch, report.fromEpoch()));

        h.reportAll();
        assertTrue(h.tryStart(4, r));
        h.confirm(h.backup(4, List.of(5, 6)));
        h.readAll();
        assertFalse(node.handovers().reportsKept(q).contains(r), "r has arrived");
    }

    private static List<Report> reportsOf(DirectHarness.Node node, UUID from, UUID to) {
        return reportsIn(node.handovers().reports(node.maps(), (region, id) -> node.store(region).get(id)), from, to);
    }

    // On whom a region waits.

    /** What the class logs as an error while the action runs. */
    private static List<String> errorsOf(Class<?> by, Runnable action) {
        return logged(Level.ERROR, by, action);
    }

    /** What the class logs at that level while the action runs. */
    private static List<String> logged(Level level, Class<?> by, Runnable action) {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(by);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        var was = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        logger.addAppender(events);
        try {
            action.run();
        } finally {
            logger.detachAppender(events);
            logger.setLevel(was);
        }
        return events.list.stream()
                          .filter(e -> e.getLevel() == level)
                          .map(ILoggingEvent::getFormattedMessage)
                          .toList();
    }

    private static List<RegionHandovers.MissingReport> missing(DirectHarness h, UUID region) {
        var node = h.host(region);
        return node.handovers().missingReports(region, node.maps());
    }

    private static RegionHandovers.MissingReport missing(UUID region, RegionHandovers.Cause cause) {
        return new RegionHandovers.MissingReport(region, cause);
    }

    /**
     * B waits at mayStart, and says on whom: every region whose report is not in. It says it once, and again when that
     * changes. Reports that have only not come yet are the normal wait after a takeover, and no error.
     */
    @Test
    void aRegionThatWaitsSaysOnWhom() {
        var h = world();
        crossToC(h, "x");
        fail(h, 1, 3);
        var d = DirectHarness.region(3);
        var e = DirectHarness.region(4);
        var all = List.of(missing(A, RegionHandovers.Cause.NOT_HEARD), missing(C, RegionHandovers.Cause.NOT_HEARD),
                          missing(d, RegionHandovers.Cause.NOT_HEARD), missing(e, RegionHandovers.Cause.NOT_HEARD));
        assertEquals(all, missing(h, B));
        assertEquals(List.of(), missing(h, C), "C was not taken over");

        Runnable twice = () -> {
            assertFalse(mayStart(h));
            assertFalse(mayStart(h));
        };
        var first = new ArrayList<String>();
        assertEquals(List.of(), errorsOf(RegionHandovers.class,
                                         () -> first.addAll(logged(Level.DEBUG, RegionHandovers.class, twice))));
        assertEquals(1, first.size(), first.toString());
        assertTrue(first.getFirst().contains(B.toString()) && first.getFirst().contains(C.toString()), first.getFirst());

        h.report(2);
        var second = logged(Level.DEBUG, RegionHandovers.class, twice);
        assertEquals(1, second.size(), second.toString());
        assertFalse(second.getFirst().contains(C.toString()), second.getFirst());

        h.reportAll();
        assertEquals(List.of(), errorsOf(RegionHandovers.class, () -> assertTrue(mayStart(h))));
        assertEquals(List.of(), missing(h, B));
        startB(h);
        assertEquals(List.of(), missing(h, B));
    }

    /** As in {@link #aRegionWhoseReporterIsLostBeforeTheBackupComesStartsOnTheReportThatCame}, with no early report. */
    @Test
    void aStoppedRegionThatIsWaitedForIsNamedAsStopped() {
        var h = new DirectHarness(7, 1);
        h.backupAll();
        var r = DirectHarness.region(0);
        var q = DirectHarness.region(1);
        h.born(0, r, "e", "v0");
        h.confirm(h.backup(0, List.of(5, 6)));
        h.readAll();
        h.confirm(h.backup(1, List.of(2, 3)));
        h.readAll();
        h.evict(0);
        h.takeOver(0, 4);
        h.readAll();
        h.fetch(4, r);
        h.restore(4);
        h.report(2);
        h.report(3);
        h.evict(2);
        h.evict(3);
        h.evict(1);
        h.takeOver(1, 5);
        h.readAll();
        h.stop(q);
        h.readAll();

        var errors = errorsOf(RegionHandovers.class, () -> {
            assertFalse(h.mayStart(4, r));
            assertFalse(h.mayStart(4, r));
        });
        assertEquals(1, errors.size(), "a stopped region is an error: " + errors);
        assertTrue(errors.getFirst().contains(q.toString()), errors.getFirst());
        assertTrue(missing(h, r).size() > 1, "others have not reported yet");
        assertFalse(errors.getFirst().contains(DirectHarness.region(5).toString()), "those it only waits for: " + errors);

        h.reportAll();
        assertEquals(List.of(), errorsOf(RegionHandovers.class, () -> assertFalse(h.mayStart(4, r))),
                     "the same region is stopped: said already");
        assertEquals(List.of(missing(q, RegionHandovers.Cause.STOPPED)), missing(h, r));
    }

    /**
     * B's backup, as node 4 has it, lacks B, so that B never has lists and never reports. A is taken over after B and
     * waits for it. The fault report of B says that it will not report, and A names it.
     */
    @Test
    void aRegionWhoseBackupLacksItIsNamedAsFaultedHere() {
        var h = new DirectHarness(7, 1);
        h.backupAll();
        h.evict(1);
        h.takeOver(1, 4);
        h.readAll();
        var node = h.node(4);
        var wait = node.maps().placement().hosting(B).orElseThrow().awaited();
        node.states().receive(new Backup(wait.from(), wait.run(), wait.backup(), List.of(), List.of(), List.of()));
        var reported = errorsOf(RegionStates.class, () -> node.states().takeUp(node.maps(), node.run()));
        assertTrue(reported.stream().anyMatch(m -> m.contains(B.toString()) && m.contains("will never report")),
                   reported.toString());

        h.evict(0);
        h.takeOver(0, 4);
        h.readAll();
        h.fetch(4, A);
        assertEquals(List.of(A), h.restore(4));
        h.reportAll();

        var errors = errorsOf(RegionHandovers.class, () -> assertFalse(h.mayStart(4, A)));
        assertEquals(1, errors.size(), "a region that will not report is an error: " + errors);
        assertEquals(List.of(missing(B, RegionHandovers.Cause.LACKED_BY_ITS_BACKUP)), missing(h, A));

        // B is stopped and started again on node 5. Only the node that hosts it can tell that its backup lacks it.
        h.evict(2); // the keepers of B's backup, so that the log takes a stop
        h.evict(3);
        h.stop(B);
        h.startAgain(B, 5);
        assertEquals(List.of(missing(B, RegionHandovers.Cause.NOT_HEARD)), missing(h, A));
    }

    /**
     * D, which node 3 hosts, has from B an entity that has grown too big for a message. Its report for B cannot be sent,
     * which is logged, and B names D as one that will not report.
     */
    @Test
    void aRegionWhoseReportCannotBeSentIsNamedAsFaultedHere() {
        var h = world(SMALL);
        var d = DirectHarness.region(3);
        h.born(B, "x", "born");
        h.confirmed(1);
        assertEquals(RegionHandovers.Outcome.ACCEPTED, h.take(h.node(1).self(), h.handOver(B, "x", d).handover()));
        h.host(d).store(d).put("x", DirectHarness.state("x".repeat(2 * SMALL)));
        fail(h, 1, 3);

        var logged = errorsOf(RegionHandovers.class, h::reportAll);

        assertTrue(logged.stream().anyMatch(m -> m.contains("the report of " + d) && m.contains("too big")),
                   logged.toString());
        assertFalse(mayStart(h));
        assertEquals(List.of(missing(d, RegionHandovers.Cause.TOO_BIG_TO_REPORT)), missing(h, B));
    }

    /**
     * D's report for B cannot be sent, because what it has from B has grown too big for a message. It stays as it was made
     * while the two regions keep their epochs, also when the state is smaller again. A new epoch of B makes it anew, from
     * the state as it is then; and so does a new epoch of D, whose new host has the state of D's last confirmed backup.
     */
    @Test
    void aNewEpochOfEitherRegionMakesTheReportAnew() {
        var h = world(SMALL);
        var d = DirectHarness.region(3);
        h.born(B, "x", "born");
        h.confirmed(1);
        assertEquals(RegionHandovers.Outcome.ACCEPTED, h.take(h.node(1).self(), h.handOver(B, "x", d).handover()));
        var store = h.host(d).store(d);
        store.put("x", DirectHarness.state("x".repeat(2 * SMALL)));
        fail(h, 1, 4); // D stays on node 3
        h.reportAll();
        var node = h.node(3);
        store.put("x", DirectHarness.state("smaller again"));
        assertTrue(reportsOf(node, d, B).isEmpty(), "the one that was made");

        fail(h, 4, 0); // a new epoch of B
        var anew = reportsOf(node, d, B);
        assertFalse(anew.isEmpty());
        assertEquals(h.head().placement().hosting(B).orElseThrow().epoch(), anew.getFirst().epoch());
        assertEquals(DirectHarness.state("smaller again"), anew.getFirst().arrivals().getFirst().state());

        h.confirm(h.backup(3, List.of(0, 2))); // nodes 1 and 4 are gone
        h.readAll();
        var before = h.head().placement().hosting(d).orElseThrow().epoch();
        fail(h, 3, 2); // and one of D
        assertTrue(h.node(2).handovers().hasLists(d), "restored");
        var restored = reportsOf(h.node(2), d, B);
        assertFalse(restored.isEmpty());
        assertTrue(restored.getFirst().fromEpoch() > before);
        assertTrue(restored.getFirst().arrivals().getFirst().confirmed(), "D's backup has x");
    }

    // What the start makes of the reports.

    /**
     * B's backup still owes x, and C has x with a confirmed backup of the arrival, which B's host had not heard of. The
     * report says so, and B owes nothing.
     */
    @Test
    void whatAReportHasConfirmedIsNoLongerOwed() {
        var h = world();
        h.born(B, "x", "born");
        h.confirmed(1);
        var departure = h.handOver(B, "x", C);
        h.confirmed(1);
        h.take(h.node(1).self(), departure.handover());
        h.confirmed(2);
        move(h, "x", "in C");
        fail(h, 1, 3);
        assertEquals(Set.of(first("x")), h.records(3, B).owed().keySet(), "B's backup owes it");

        h.reportAll();
        assertEquals(List.of(new Report.Arrived(first("x"), true, null, false)),
                     reportsIn(h.reports(2), C, B).getFirst().arrivals());
        startB(h);

        assertEquals(Map.of(), owedByB(h));
        assertEquals(0, h.node(3).handovers().owedBytes(h.node(3).maps()));
    }

    /**
     * B's backup owes x, and C has accepted it without a confirmed backup, and has changed it, or removed it. B goes on
     * owing x alive with the state of its backup. C, if it keeps running, knows the crossing and does not take it again.
     */
    @Test
    void whatTheBackupStillOwesKeepsItsOwnStateWhateverTheReportSaysOfIt() {
        var h = world();
        h.born(B, "x", "born");
        h.born(B, "y", "born");
        h.confirmed(1);
        var x = h.handOver(B, "x", C);
        var y = h.handOver(B, "y", C);
        h.confirmed(1);
        h.take(h.node(1).self(), x.handover());
        h.take(h.node(1).self(), y.handover());
        move(h, "x", "changed in C");
        assertTrue(h.remove(C, "y").removed());
        fail(h, 1, 3);

        h.reportAll();
        startB(h);

        assertEquals(Map.of(first("x"), owes(C, 1, "born"), first("y"), owes(C, 2, "born")), owedByB(h));
        assertEquals(List.of(RegionHandovers.Outcome.KNOWN, RegionHandovers.Outcome.KNOWN), h.send(3));
        assertEquals(Map.of("x", DirectHarness.state("changed in C")), h.node(2).store(C));
    }

    /**
     * A report has x as accepted under a higher number than B's backup has it under, and says nothing of it as an arrival
     * from B. x has left B since the backup, by way of some region, and B starts without it. With peers that keep to the
     * rules another report says so too (see {@link RegionHandovers#start}), so this one is made up.
     */
    @Test
    void aResidentThatAnyRegionHasAcceptedUnderAHigherNumberDoesNotStart() {
        var h = world();
        h.born(B, "x", "born");
        h.confirmed(1);
        fail(h, 1, 3);
        reportAllBut(h, C);
        var hosting = h.head().placement().hosting(C).orElseThrow();
        var report = new Report(C, h.host(C).run(), hosting.epoch(), B, h.head().placement().hosting(B).orElseThrow()
                                                                         .epoch(), 0, 1, List.of(),
                                new TreeSet<>(List.of(new Crossing("x", 1))));
        h.node(3).handovers().take(h.node(2).self(), new Reports(List.of(report)), h.node(3).maps());

        startB(h);

        assertTrue(h.node(3).store(B).isEmpty());
        assertTrue(h.node(3).handovers().numberOf(B, "x").isEmpty());
    }

    /**
     * A report that names one as missing stops nothing if B's backup owes it: there is a state to go on with. No rule
     * allows such a report here, so it is made up.
     */
    @Test
    void aMissingEntityThatTheBackupOwesStopsNothing() {
        var h = world();
        h.born(B, "x", "born");
        h.confirmed(1);
        h.handOver(B, "x", C);
        h.confirmed(1);
        fail(h, 1, 3);
        reportAllBut(h, C);
        h.node(3).handovers()
         .take(h.node(2).self(), new Reports(List.of(report(h, new Report.Arrived(first("x"), false, null, false)))),
               h.node(3).maps());

        startB(h);

        assertEquals(List.of(), h.node(3).handovers().faults());
        assertEquals(Map.of(first("x"), owes(C, 1, "born")), owedByB(h));
    }

    /** What C would report for B now, with these arrivals in place of its own. */
    private static Report report(DirectHarness h, Report.Arrived... arrivals) {
        var accepted = Arrays.stream(arrivals).map(Report.Arrived::crossing).toList();
        var hosting = h.head().placement().hosting(C).orElseThrow();
        return new Report(C, h.host(C).run(), hosting.epoch(), B, h.head().placement().hosting(B).orElseThrow().epoch(),
                          0, 1, List.of(arrivals), new TreeSet<>(accepted));
    }

    /**
     * B owes C a removal, which it has from the report of C's first host; C's second host takes it, as one that arrives
     * dead. B's host dies again before any backup of its own, and C reports: x never lived there, and it is not missing.
     * B starts and owes the removal.
     */
    @Test
    void aRemovalThatArrivedDeadIsReportedAsRemovedAndNotAsMissing() {
        var h = world();
        crossToC(h, "x");
        assertTrue(h.remove(C, "x").removed());
        fail(h, 1, 3);
        h.reportAll();
        fail(h, 2, 4);
        startB(h);
        h.start(4, C);
        assertEquals(List.of(RegionHandovers.Outcome.ACCEPTED), h.send(3), "C takes the removal");
        assertTrue(h.node(4).store(C).isEmpty());

        fail(h, 3, 0);
        assertEquals(List.of(new Report.Arrived(first("x"), false, null, true)),
                     reportsIn(h.reports(4), C, B).getFirst().arrivals());
        h.reportAll();
        startB(h);

        assertEquals(Map.of(first("x"), owes(C, 1, null)), owedByB(h));
        assertTrue(h.node(0).store(B).isEmpty(), "x does not come back to B");
    }

    /** A report comes back from its bytes, and one that says two things of one arrival is none. */
    @Test
    void aReportComesBackFromItsBytes() {
        var arrivals = List.of(new Report.Arrived(first("a"), true, null, false),
                               new Report.Arrived(first("b"), false, DirectHarness.state("here"), false),
                               new Report.Arrived(first("c"), false, null, true),
                               new Report.Arrived(first("d"), false, null, false));
        var sent = new Reports(List.of(new Report(C, 102, 3, B, 1, 1, 2, arrivals,
                                                  new TreeSet<>(List.of(first("a"), first("z"))))));

        assertEquals(sent, DirectHarness.wire(sent));
        assertThrows(IllegalArgumentException.class, () -> OwnershipCodec.encodeMessage(sent));
        assertThrows(IllegalArgumentException.class,
                     () -> new Report.Arrived(first("a"), true, DirectHarness.state("here"), false));
        assertThrows(IllegalArgumentException.class, () -> new Report.Arrived(first("a"), true, null, true));
        assertThrows(IllegalArgumentException.class,
                     () -> new Report.Arrived(first("a"), false, DirectHarness.state("here"), true));
    }

    // A report that is not whole.

    /**
     * B has no backup yet when A is taken over, so A does without its report. B sends one all the same, and one part of
     * it comes. It counts for nothing, also at the start: here it lists, under a higher number, an entity that is in A.
     */
    @Test
    void aPartOfAReportThatIsNotWaitedForCountsForNothingAtTheStart() {
        var h = new DirectHarness(5, 1);
        for (int i : new int[] { 0, 2, 3, 4 }) {
            h.confirmed(i);
        }
        h.born(A, "x", "born");
        h.confirmed(0);
        fail(h, 0, 3);
        h.reportAll();
        var node = h.node(3);
        var wait = node.maps().placement().hosting(A).orElseThrow().awaited();
        assertTrue(wait.without().contains(B));
        var x = new Crossing("x", 1);
        var part = new Report(B, h.node(1).run(), node.maps().placement().hosting(B).orElseThrow().epoch(), A,
                              node.maps().placement().hosting(A).orElseThrow().epoch(), 0, 2, List.of(),
                              new TreeSet<>(List.of(x)));
        node.handovers().take(h.node(1).self(), new Reports(List.of(part)), node.maps());
        assertTrue(node.handovers().reportersHeld(A).contains(B), "the part is held");

        var residents = node.handovers().start(A, node.maps()).orElseThrow();
        assertEquals(List.of("x"), residents.stream().map(RegionState.Resident::entityId).toList());
    }

    // Maps that are newer than what the node has applied.

    /** A restored region that the log has stopped, or given on, since the node last applied it, is not started. */
    @Test
    void aRegionThatTheMapsHaveStoppedOrGivenOnSinceIsNotStarted() {
        var stopped = world();
        fail(stopped, 1, 4);
        stopped.reportAll();
        var node = stopped.node(4);
        assertTrue(node.handovers().mayStart(B, node.maps()));
        stopped.evict(2); // the keepers of B's backup, so that the log takes a stop
        stopped.evict(3);
        stopped.stop(B);
        assertRefused(node, stopped.head());

        var taken = world();
        fail(taken, 1, 3);
        taken.reportAll();
        var other = taken.node(3);
        taken.evict(3);
        taken.takeOver(3, 2);
        assertRefused(other, taken.head());
    }

    private static void assertRefused(DirectHarness.Node node, OwnershipMaps newer) {
        assertFalse(node.handovers().mayStart(B, newer));
        assertEquals(List.of(), node.handovers().missingReports(B, newer));
        var refusal = assertThrows(IllegalStateException.class, () -> node.handovers().start(B, newer));
        assertTrue(refusal.getMessage().contains("applied"), refusal.getMessage());
    }

    // The store of a region that starts.

    /** What the caller has in its store of the region from before is not in it after the start. */
    @Test
    void theStoreOfAStartedRegionHasWhoStartReturnsAndNoOtherEntity() {
        var h = world();
        h.born(B, "x", "born");
        h.confirmed(1);
        fail(h, 1, 3);
        h.reportAll();
        h.node(3).store(B).put("left", DirectHarness.state("from before"));
        startB(h);
        assertEquals(Set.of("x"), h.node(3).store(B).keySet());
        h.confirmed(3); // annotate takes the store for what it is
    }

    // How many parts a report may have.

    /**
     * A world in which D has accepted so many crossings from C, and a message holds one of them and no more; then B dies
     * and node 4 has it. D reports for B what it has accepted, one crossing in each part.
     */
    private static DirectHarness reportOfParts(int crossings) {
        var x = new Crossing("e00000", 1);
        var bare = new Report(DirectHarness.region(3), 103, 2, B, 2, 0, 1, List.of(), new TreeSet<>());
        var item = OwnershipCodec.sizeOfAccepted(x);
        int limit = OwnershipCodec.sizeOfMessage(new Reports(List.of())) + 2 * 32 + OwnershipCodec.sizeOf(bare) + item
                    + item / 2;
        var h = new DirectHarness(5, 1, 64 * RegionHandovers.OWED_BYTES, limit);
        h.backupAll();
        var d = DirectHarness.region(3);
        for (int i = 0; i < crossings; i++) {
            var id = String.format("e%05d", i);
            h.born(C, id, "");
            assertEquals(RegionHandovers.Outcome.ACCEPTED,
                         h.take(h.node(2).self(), h.handOver(C, id, d).handover()));
        }
        fail(h, 1, 4);
        return h;
    }

    /** A report of as many parts as a report may have is sent, and counts. */
    @Test
    void aReportOfTheMostPartsIsSentAndCounts() {
        var h = reportOfParts(Report.MAX_PARTS);
        var d = DirectHarness.region(3);
        var parts = reportsOf(h.node(3), d, B);
        assertEquals(4096, parts.size());
        assertTrue(parts.stream().allMatch(p -> p.parts() == 4096));
        h.reportAll();
        assertTrue(mayStart(h), () -> missing(h, B).toString());
    }

    /** One part more, and D does not send it: a fault, and B names D as a region whose report is too big. */
    @Test
    void aReportOfOnePartMoreIsNotSent() {
        var h = reportOfParts(Report.MAX_PARTS + 1);
        var d = DirectHarness.region(3);
        var errors = errorsOf(RegionHandovers.class, () -> assertTrue(reportsOf(h.node(3), d, B).isEmpty()));
        assertTrue(errors.stream().anyMatch(m -> m.contains(d.toString()) && m.contains("parts")), errors.toString());
        h.reportAll();
        assertFalse(mayStart(h));
        assertEquals(List.of(), missing(h, B).stream().filter(m -> !m.region().equals(d)).toList());
    }

    /**
     * The receiver drops a report that claims more parts, and that one only: the others of the message are taken. It is
     * read like any other, so that the message is not lost with it.
     */
    @Test
    void aReportThatClaimsMorePartsIsDroppedAlone() {
        var h = world();
        fail(h, 1, 3);
        var node = h.node(3);
        var epoch = node.maps().placement().hosting(B).orElseThrow().epoch();
        var most = claiming(h, A, 0, epoch, Report.MAX_PARTS);
        var over = claiming(h, C, 2, epoch, Report.MAX_PARTS + 1);
        var e = DirectHarness.region(4);
        var errors = errorsOf(RegionHandovers.class, () -> {
            var read = (Reports) DirectHarness.wire(new Reports(List.of(over)));
            node.handovers().take(h.node(2).self(), read, node.maps());
        });
        node.handovers().take(h.node(0).self(), new Reports(List.of(most)), node.maps());

        assertEquals(Set.of(A), node.handovers().reportersHeld(B));
        assertEquals(1, errors.size(), errors.toString());
        var said = errors.getFirst();
        assertTrue(said.contains(C.toString()) && said.contains(B.toString())
                   && said.contains(h.node(2).self().toString()), said);

        var honest = claiming(h, e, 4, epoch, 1);
        var big = claiming(h, e, 4, epoch, Integer.MAX_VALUE);
        node.handovers().take(h.node(4).self(), new Reports(List.of(big, honest)), node.maps());
        assertEquals(Set.of(A, e), node.handovers().reportersHeld(B), "the next one of the message is taken");
    }

    private static Report claiming(DirectHarness h, UUID from, int host, long epoch, int parts) {
        return new Report(from, h.node(host).run(), h.head().placement().hosting(from).orElseThrow().epoch(), B, epoch, 0,
                          parts, List.of(), new TreeSet<>());
    }
}
