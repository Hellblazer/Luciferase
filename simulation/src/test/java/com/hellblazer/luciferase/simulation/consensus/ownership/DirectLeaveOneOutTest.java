/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers.Rule;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each rule of the crossing logic of a direct world has a course that ends well with it and badly without it, as the
 * rules of the pure logic do ({@code DirectWorldTest.eachRuleIsNeeded}). Nothing is done differently in the two runs of
 * a course: what the node code refuses in the one it does in the other. Two rules of the pure logic are the log's here,
 * and have courses of their own in {@link DirectTakeoverRulesTest}: a region without a backup does not run, and a
 * confirmation names the run in which a keeper said that it has the backup.
 * <p>
 * In most courses there are three nodes with one region each, and an entity "e" that is born in A.
 */
@Timeout(60)
class DirectLeaveOneOutTest {

    private static final UUID A = region(0);
    private static final UUID B = region(1);
    private static final UUID C = region(2);

    /** What a course ends in, with all rules and with its own left out, and how it goes. */
    private record Course(String right, String wrong, Function<Set<Rule>, String> run) {
    }

    @ParameterizedTest
    @EnumSource(Rule.class)
    void eachRuleIsNeeded(Rule rule) {
        var course = course(rule);

        assertEquals(course.right(), course.run().apply(Set.of()), "with all rules");
        assertEquals(course.wrong(), course.run().apply(Set.of(rule)), "without " + rule);
    }

    private static Course course(Rule rule) {
        return switch (rule) {
            case WAITS_UNTIL_CONFIRMED -> new Course("in [B]", "in [B, C]", DirectLeaveOneOutTest::waits);
            case OWES_UNTIL_CONFIRMED -> new Course("in [B]", "in []", DirectLeaveOneOutTest::owesUntilConfirmed);
            case REMEMBERS_WHAT_LEFT -> new Course("in [C]", "in [B, C]", DirectLeaveOneOutTest::remembers);
            case CLOSES_SLOTS -> new Course("in [C]", "in [B, C]", DirectLeaveOneOutTest::closesSlots);
            case REFUSES_OLD_EPOCHS -> new Course("in [C]", "in [B, C]", DirectLeaveOneOutTest::refusesOldEpochs);
            case KNOWS_CROSSINGS_AGAIN -> new Course("in [C]", "in [B, C]", DirectLeaveOneOutTest::knowsAgain);
            case WAITS_FOR_ALL_REPORTS -> new Course("in [B]", "in [A, B]", DirectLeaveOneOutTest::waitsForReports);
            case OWES_WHAT_IS_REPORTED -> new Course("in [B]", "in []", DirectLeaveOneOutTest::owesWhatIsReported);
            case EXCUSES_ONLY_WHOSE_LAST_BACKUP_WAS_KNOWN -> new Course("B waits for A",
                                                                        "B runs what A's last backup has",
                                                                        DirectLeaveOneOutTest::excuses);
            case WAITS_FOR_THE_ANSWER_TO_A_STOP -> new Course("B is stopped and does not run",
                                                              "B is stopped and runs",
                                                              DirectLeaveOneOutTest::waitsForTheAnswer);
        };
    }

    // The courses.

    /** B hands "e" on before a confirmed backup of B has it, and fails: A, which still owes it, brings it to B again. */
    private static String waits(Set<Rule> leftOut) {
        var h = bornInA(leftOut);
        cross(h, A, B);
        var onward = h.handOver(B, "e", C);
        if (onward.handover() != null) {
            take(h, onward.handover());
            h.confirmed(2);
        }
        takeOver(h, 1, B);
        h.send(0);
        return where(h);
    }

    /** B says what it has before a backup of B has it, and fails: A has to have kept it. */
    private static String owesUntilConfirmed(Set<Rule> leftOut) {
        var h = bornInA(leftOut);
        cross(h, A, B);
        h.summaries(1, 0);
        takeOver(h, 1, B);
        h.send(0);
        return where(h);
    }

    /**
     * "e" goes on from B to C. A fails before it has heard from B, and is restored owing "e" to B. B's report has to
     * say that it had it.
     */
    private static String remembers(Set<Rule> leftOut) {
        var h = bornInA(leftOut);
        cross(h, A, B);
        h.confirmed(0);
        h.confirmed(1);
        cross(h, B, C);
        takeOver(h, 0, A);
        h.send(2);
        return where(h);
    }

    /**
     * A's new host sends "e" to B again, and the message is late. Meanwhile B's report of before the takeover is made
     * good by B's summary, so that A settles what B never got under the new slot, and B forgets the arrival. "e" goes
     * on to C. The late message finds its slot closed.
     */
    private static String closesSlots(Set<Rule> leftOut) {
        var h = bornInA(leftOut);
        cross(h, A, B);
        h.confirmed(0);
        takeOver(h, 0, A);
        var late = handovers(h, 2, A);
        backedUp(h, 2);
        backedUp(h, 1);
        h.summaries(1, 2);
        backedUp(h, 2);
        h.summaries(2, 1);
        cross(h, B, C);
        h.take(h.node(2).self(), late);
        return where(h);
    }

    /**
     * A's node starts again and takes A back. The first message from before then is late, and comes when B has forgotten
     * the arrival: its sender is the host of A still, and only its epoch says that it is old.
     */
    private static String refusesOldEpochs(Set<Rule> leftOut) {
        var h = bornInA(leftOut);
        var first = go(h, A, B);
        h.confirmed(0);
        h.restart(0);
        h.readAll();
        h.takeOverTheRest(0);
        h.start(0, A);
        h.send(0);
        h.confirmed(1);
        h.summaries(1, 0);
        h.confirmed(0);
        h.summaries(0, 1);
        cross(h, B, C);
        h.take(h.node(0).self(), first);
        return where(h);
    }

    /**
     * B has "e" and no backup of it when A is taken over, so A's new host goes on owing it, under a slot of the new
     * epoch. "e" goes on to C before that message comes.
     */
    private static String knowsAgain(Set<Rule> leftOut) {
        var h = bornInA(leftOut);
        cross(h, A, B);
        h.confirmed(0);
        takeOver(h, 0, A);
        backedUp(h, 1);
        cross(h, B, C);
        h.send(2);
        return where(h);
    }

    /** A's backup is from before "e" left. A starts only once B has said that it has it. */
    private static String waitsForReports(Set<Rule> leftOut) {
        var h = bornInA(leftOut);
        cross(h, A, B);
        h.evict(0);
        h.readAll();
        h.takeOverTheRest(2);
        var node = h.node(2);
        var early = node.handovers().mayStart(A, node.maps()) && h.tryStart(2, A);
        if (!early) {
            h.start(2, A);
        }
        return where(h);
    }

    /**
     * A's backup is from before "e" left, and B has it without a backup of it. A's new host takes "e" out of A for B's
     * report, and owes it to B. Then B fails too.
     */
    private static String owesWhatIsReported(Set<Rule> leftOut) {
        var h = bornInA(leftOut);
        cross(h, A, B);
        takeOver(h, 0, A);
        h.restart(1);
        h.readAll();
        h.takeOverTheRest(2);
        h.start(2, B);
        h.send(2);
        return where(h);
    }

    /**
     * B's backup has "e", which then goes to A. A confirms a backup with it, and is lost with its keepers: it is
     * stopped, and an operator can start it from that backup. B, which is restored with "e", knows only an earlier
     * backup of A, and has to wait for A's report.
     */
    private static String excuses(Set<Rule> leftOut) {
        var h = new DirectHarness(7, 1, leftOut);
        DirectRecoveryTest.backedUp(h, 0);
        DirectRecoveryTest.backedUp(h, 1);
        h.born(B, "e", "e");
        DirectRecoveryTest.backedUp(h, 1);
        DirectRecoveryTest.backedUp(h, 2);
        cross(h, B, A);
        DirectRecoveryTest.backedUp(h, 0);
        DirectRecoveryTest.die(h, 1, 3);
        DirectRecoveryTest.loseTheKeepersOfA(h, 2);
        DirectRecoveryTest.stop(h, A);
        DirectRecoveryTest.restore(h, 3, B);
        h.reportAll();
        var node = h.node(3);
        return node.handovers().mayStart(B, node.maps()) && h.tryStart(3, B) && node.store(B).containsKey("e")
               ? "B runs what A's last backup has" : "B waits for A";
    }

    /**
     * B's host asks for the stop of B, and then the copy turns up. Before it has read the log's answer it must not go
     * on with it: the log may stop the region, and does.
     */
    private static String waitsForTheAnswer(Set<Rule> leftOut) {
        var h = new DirectHarness(6, 1, leftOut);
        h.backupAll();
        h.born(B, "e", "e");
        h.confirm(h.backup(1, List.of(3, 4)));
        h.readAll();
        for (var dead : List.of(1, 3, 4)) {
            h.evict(dead);
            if (dead == 1) {
                h.takeOver(1, 2);
            }
        }
        h.readAll();
        var node = h.node(2);
        var base = h.head().base(B).orElseThrow().backup();
        for (var other : List.of(0, 5)) {
            node.recovery().hasNoCopy(base, h.node(other).self(), h.node(other).run());
        }
        var stop = node.recovery().askToStop(B, node.maps(), node.run(), b -> false).orElseThrow();
        h.fetch(2, B);
        if (h.restore(2).contains(B)) {
            h.takeOverTheRest(0);
            h.start(2, B);
        }
        assertEquals(List.of(), h.submit(2, stop).regionsSkipped());
        var stopped = h.head().placement().hosting(B).orElseThrow().isStopped();
        return "B is " + (stopped ? "stopped" : "not stopped")
               + (node.handovers().runs(B, node.maps()) ? " and runs" : " and does not run");
    }

    // What the courses are made of.

    private static DirectHarness bornInA(Set<Rule> leftOut) {
        var h = new DirectHarness(3, 1, leftOut);
        h.backupAll();
        h.born(A, "e", "e");
        h.confirmed(0);
        return h;
    }

    private static Handover go(DirectHarness h, UUID from, UUID to) {
        var departure = h.handOver(from, "e", to);
        assertNull(departure.refused(), "e may go");
        return departure.handover();
    }

    private static void take(DirectHarness h, Handover handover) {
        h.take(h.host(handover.from()).self(), handover);
    }

    private static void cross(DirectHarness h, UUID from, UUID to) {
        take(h, go(h, from, to));
    }

    /** A backup of the node that is confirmed, with keepers among those that are still there. */
    private static void backedUp(DirectHarness h, int node) {
        assertTrue(h.backUpOnItsOwn(node), "node " + node + " has its backup confirmed");
    }

    /** The node of that number fails, node 2 takes its region over, and the region starts on all reports. */
    private static void takeOver(DirectHarness h, int dead, UUID of) {
        h.evict(dead);
        h.readAll();
        h.takeOverTheRest(2);
        h.start(2, of);
    }

    /** What the node owes of the region now, which is one handover, as it would send it. */
    private static Handover handovers(DirectHarness h, int node, UUID from) {
        var owed = h.node(node)
                    .handovers()
                    .handovers(h.node(node).maps())
                    .stream()
                    .flatMap(s -> ((Handovers) s.message()).handovers().stream())
                    .filter(o -> o.from().equals(from))
                    .toList();
        assertEquals(1, owed.size(), "one is owed: " + owed);
        return owed.getFirst();
    }

    /** The regions that run with "e" in them. */
    private static String where(DirectHarness h) {
        h.readAll();
        var in = List.of(A, B, C).stream().filter(r -> {
            var host = h.host(r);
            return host.handovers().runs(r, host.maps()) && host.store(r).containsKey("e");
        }).map(r -> r.equals(A) ? "A" : r.equals(B) ? "B" : "C").toList();
        return "in " + in;
    }
}
