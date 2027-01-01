/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Confirm;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.PutOut;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.ComeBack;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.StartAgain;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Stop;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.TakeOver;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Handover;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Report;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Summary;
import com.hellblazer.luciferase.simulation.consensus.ownership.Backups;
import com.hellblazer.luciferase.simulation.consensus.ownership.BaseName;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness;
import com.hellblazer.luciferase.simulation.consensus.ownership.Handovers;
import com.hellblazer.luciferase.simulation.consensus.ownership.HandoverRecords;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionRestart;
import com.hellblazer.luciferase.simulation.consensus.ownership.Reports;
import com.hellblazer.luciferase.simulation.consensus.ownership.Summaries;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One random schedule drives the pure crossing logic ({@link DirectNode}) and the node code
 * ({@code RegionHandovers}, over the ownership maps and through the bytes of every batch and message) side by side. After
 * each step both have to agree on which regions run, who is a resident of each with which number and state, what each
 * store holds, and what each region owes, has accepted, and has done with. Messages are lost, doubled and reordered, and
 * nodes read the log late.
 * <p>
 * In the schedules with takeovers a node is put out or starts again, one at a time: its regions go to others, or to
 * itself once it is back, which restore them from its last confirmed backup, report to each other and start. Reports are
 * compared as they are put together from their parts, and after each start all lists, before any message.
 * <p>
 * In the schedules with losses a node fails whatever the others have. The host of a region whose backup nobody has asks
 * the others, each answer by itself, and asks the log for a stop, which may come late and twice. The operator starts a
 * stopped region again, also late and twice, and brings the backup from elsewhere if no node has it. Both logs have to
 * decide every one of these entries alike.
 * <p>
 * What it cannot see. Without losses no backup is ever lost, because a node fails only while another has every backup
 * that a region would start from. Nor does it see how backups are kept and confirmed: it names the keepers and submits the
 * confirming entry itself, and who has a copy is what the pure logic says. While it settles, one node may stay some
 * entries behind in the log, so that what such a node fails to settle shows. With takeovers an entity may be lost or come
 * back, as the backups have it, so that only the agreement of the two says whether that was right.
 */
@Timeout(60)
class DirectScheduleTest {

    private static final int NODES    = 3;
    private static final int PER_NODE = 2;
    private static final int REGIONS  = NODES * PER_NODE;
    private static final int STEPS    = 10000;
    /** What a node may owe here: room for a few entities, so that departures are held back now and then. */
    private static final int LIMIT    = 1000;
    /** The entries that a node which stays behind has not read. */
    private static final int LAG      = 5;

    /** With takeovers, messages are this short, so that reports and summaries are split. */
    private static final int SHORT = 1200;

    /** A message on the way, as each side has it. */
    private record Post(int from, int to, Handover<String> pureHandover,
                        com.hellblazer.luciferase.simulation.consensus.ownership.Handover handover,
                        List<Summary<String>> pureSummaries, List<Backups.Send> summaries,
                        List<Report<String>> pureReports, List<Backups.Send> reports) {
    }

    private record Pending(Confirm pure, DirectHarness.Pending real) {
    }

    private record Stopping(Stop pure, Batch real) {
    }

    private record Restarting(StartAgain pure, RegionRestart real) {
    }

    private final Map<Integer, DirectNode<String>> pure      = new TreeMap<>();
    private       DirectHarness                    real      = new DirectHarness(NODES, PER_NODE, LIMIT);
    private final List<LogEntry>                   log       = new ArrayList<>();
    private final int[]                            read      = new int[NODES];
    private final Map<Integer, Pending>            pending   = new HashMap<>();
    private final List<Post>                       net       = new ArrayList<>();
    private final Map<String, EntityKey>           keys      = new TreeMap<>();
    private final Set<String>                      alive     = new TreeSet<>();
    private final Set<String>                      dead      = new TreeSet<>();
    /** Entities that were refused for want of a confirmed backup of their arrival, and have not gone since. */
    private final Set<String>                      waiting   = new TreeSet<>();
    /** The nodes that are put out, whose regions nobody takes over. */
    private final Set<Integer>                     putOut    = new TreeSet<>();
    /** In the schedules with takeovers: the node that has failed and not come back. */
    private final Set<Integer>                     down      = new TreeSet<>();
    /** By node, the run that the node code has of it for each run that the pure logic has of it. */
    private final Map<Integer, List<Long>>         runs      = new TreeMap<>();
    private       boolean                          takeovers;
    /** Nodes fail also if nobody else has a backup. */
    private       boolean                          losses;
    /** The name that the node code has for each backup of the pure logic, and every backup of the latter. */
    private final Map<ImageName, BaseName>         names     = new HashMap<>();
    private final Map<ImageName, NodeImage<String>> images   = new HashMap<>();
    /** The backups that the operator has brought from elsewhere. */
    private final Set<ImageName>                   brought   = new HashSet<>();
    /** The requests for a stop and the restarts that are on the way to the log, each of which may come to it twice. */
    private final List<Stopping>                   stopping  = new ArrayList<>();
    private final List<Restarting>                 restarting = new ArrayList<>();
    private final Set<Stop>                        decided   = new HashSet<>();
    private final Directory                        head;
    private       Random                           random;

    private int crossings, withinNode, waited, heldBack, deathsOfArrivals, lost, reordered, known, accepted,
    readSettled, wentAfterWaiting;
    private int takenOver, ownRuns, cameBack, started, reported, split, startedOwing;
    private int lostBackups, stopped, stopsRefused, cameAgain, restarted, restartsRefused, heldForAnAnswer,
    startedBesideAStopped, waitedForStopped;

    DirectScheduleTest() {
        var hosts = new TreeMap<Integer, Integer>();
        var all = new TreeSet<Integer>();
        for (int n = 0; n < NODES; n++) {
            all.add(n);
            for (int r = 0; r < PER_NODE; r++) {
                hosts.put(n * PER_NODE + r, n);
            }
        }
        head = new Directory(DirectWorld.WORLD, 2, all, hosts);
        for (var n : all) {
            pure.put(n, new DirectNode<>(n, new Directory(DirectWorld.WORLD, 2, all, hosts)));
        }
    }

    @ParameterizedTest
    @ValueSource(longs = { 1, 2, 3, 4 })
    void theNodeCodeAgreesWithThePureLogic(long seed) {
        random = new Random(seed);
        for (int n = 0; n < NODES; n++) {
            backup(n);
            confirm(n);
        }
        readAll();
        compare("at the start");
        for (int step = 0; step < STEPS; step++) {
            var what = step();
            compare("seed " + seed + ", step " + step + ": " + what);
        }
        settle((int) (seed % NODES), LAG);
        compare("seed " + seed + ", at the end");

        assertEquals(crossings, accepted, "every departure arrived, and once");
        // Each minimum is there so that a seed cannot pass without having put its rule to work. Seeds 1 to 4 reach
        // each of these with at least half as much again to spare.
        // Six regions make 30 ordered pairs: each of them several times over.
        assertTrue(crossings >= 200, "crossings: " + crossings);
        // Between two regions of one node (6 ordered pairs), which wait and are owed like any other.
        assertTrue(withinNode >= 40, "crossings between regions of one node: " + withinNode);
        // The wait for a confirmed backup of the arrival held entities back, and then let them go.
        assertTrue(waited >= 200, "departures refused for want of a confirmed backup: " + waited);
        assertTrue(wentAfterWaiting >= 100, "departures of entities that had been refused so: " + wentAfterWaiting);
        // The limit in bytes was reached on the nodes, again and again.
        assertTrue(heldBack >= 30, "departures held back by the limit: " + heldBack);
        // Repeats of what was accepted already: the slots and the crossings that are remembered answer them.
        assertTrue(known >= 200, "handovers answered as known: " + known);
        // A lost handover or summary has to be made good by a repeat.
        assertTrue(lost >= 200, "messages lost: " + lost);
        // One that overtakes an older one of the same sender and receiver.
        assertTrue(reordered >= 200, "messages out of order: " + reordered);
        // A summary that had come before its entry, and settled or forgot something when the node read the entry.
        assertTrue(readSettled >= 10, "entries that a waiting summary acted on: " + readSettled);
        // A death of one that had arrived: it is noted, and forgotten with the arrival (checked at the end).
        assertTrue(deathsOfArrivals >= 20, "deaths after an accepted crossing: " + deathsOfArrivals);
    }

    /**
     * The same, and nodes fail and come back, and their regions are taken over and started again. Only the backups are
     * there for certain.
     */
    @ParameterizedTest
    @ValueSource(longs = { 1, 2, 3, 4 })
    void theNodeCodeAgreesWithThePureLogicThroughTakeovers(long seed) {
        withTakeovers(seed);
        for (int step = 0; step < STEPS; step++) {
            var what = step();
            compare("seed " + seed + ", step " + step + ": " + what);
        }
        recoverAll("seed " + seed);

        // Each seed reaches each of these with at least half as much again to spare.
        assertTrue(crossings >= 150, "crossings: " + crossings);
        assertTrue(takenOver >= 9, "takeovers: " + takenOver);
        assertTrue(cameBack >= 10, "returns: " + cameBack);
        assertTrue(ownRuns >= 2, "takeovers in which a node got a region of its own earlier run: " + ownRuns);
        assertTrue(started >= 20, "regions started: " + started);
        assertTrue(startedOwing >= 5, "regions that owed something as they started: " + startedOwing);
        assertTrue(reported >= 100, "reports delivered: " + reported);
        assertTrue(split >= 10, "bundles of reports that went in several messages: " + split);
    }

    /**
     * The same, and nodes fail also if nobody else has a backup that a region would start from. Such a region is stopped,
     * and an operator starts it again.
     */
    @ParameterizedTest
    @ValueSource(longs = { 3, 15, 20, 25 })
    void theNodeCodeAgreesWithThePureLogicThroughStopsAndRestarts(long seed) {
        losses = true;
        withTakeovers(seed);
        for (int step = 0; step < STEPS; step++) {
            var what = step();
            compare("seed " + seed + ", step " + step + ": " + what);
        }
        recoverAll("seed " + seed);

        // Each seed reaches each of these with at least half as much again to spare.
        assertTrue(crossings >= 30, "crossings: " + crossings);
        assertTrue(takenOver >= 14, "takeovers: " + takenOver);
        assertTrue(started >= 16, "regions started: " + started);
        assertTrue(startedOwing >= 2, "regions that owed something as they started: " + startedOwing);
        assertTrue(lostBackups >= 10, "failures that took the last copy of a backup: " + lostBackups);
        assertTrue(stopped >= 6, "stops: " + stopped);
        assertTrue(stopsRefused >= 2, "requests for a stop that the log refused: " + stopsRefused);
        assertTrue(cameAgain >= 1, "requests that came to the log again: " + cameAgain);
        assertTrue(restarted >= 6, "restarts by the operator: " + restarted);
        assertTrue(restartsRefused >= 4, "restarts that the log refused: " + restartsRefused);
        // The copy is on the node, and the region waits for the decision on its stop.
        assertTrue(heldForAnAnswer >= 1, "copies that came while a stop was asked for: " + heldForAnAnswer);
        assertTrue(startedBesideAStopped >= 1, "regions started while another was stopped: " + startedBesideAStopped);
        assertTrue(waitedForStopped >= 15, "starts put off while a region was stopped: " + waitedForStopped);
    }

    /**
     * A node is put out with one arrival confirmed and one still on the way to it, returns, and takes over its own
     * regions from its earlier run. What its backup has is there again, and what was on the way arrives.
     */
    @Test
    void aNodeThatWasPutOutReturnsAndTakesItsOwnRegionsBack() {
        withTakeovers(1);
        var stayer = bear(2);
        var confirmed = bear(0);
        var late = bear(0);
        for (int n = 0; n < NODES; n++) {
            backup(n);
            confirm(n);
        }
        readAll();
        handOver(0, confirmed, 2, "to the node that is put out");
        send(0);
        deliverAll();
        backup(1);
        confirm(1);
        readAll();
        handOver(0, late, 3, "not there yet");
        send(0);
        compare("before the node is put out");

        evict(1);
        down.add(1);
        readAll();
        deliverAll();
        compare("while it is put out");
        assertTrue(!real.records(0, DirectHarness.region(0)).owed().isEmpty(), "something is on the way to it");

        comeBack(1);
        takeOver(1, 0, Map.of(2, 1, 3, 1));
        readAll();
        compare("taken over");
        restore(1);
        compare("restored");
        for (int n = 0; n < NODES; n++) {
            reports(n);
        }
        deliverAll();
        start(1);
        compare("right after the start");

        assertTrue(pure.get(1).runs(2) && pure.get(1).runs(3), "both regions run");
        assertEquals(Set.of(id(stayer), id(confirmed)), real.node(1).store(DirectHarness.region(2)).keySet());
        assertEquals(Set.of(), real.node(1).store(DirectHarness.region(3)).keySet());

        send(0);
        deliverAll();
        compare("at the end");
        assertEquals(Set.of(id(late)), real.node(1).store(DirectHarness.region(3)).keySet());
    }

    private void withTakeovers(long seed) {
        random = new Random(seed);
        takeovers = true;
        real = new DirectHarness(NODES, PER_NODE, 4000, SHORT);
        for (int n = 0; n < NODES; n++) {
            runs.put(n, new ArrayList<>(List.of(real.node(n).run())));
            backup(n);
            confirm(n);
        }
        readAll();
        compare("at the start");
    }

    private void deliverAll() {
        while (!net.isEmpty()) {
            deliver(false);
        }
    }

    /**
     * No message is lost and no node fails, but node 0 reads the log {@link #LAG} entries behind for good. Each round
     * every node has a backup confirmed, an entity that is born on node 0 goes to node 1 and one the other way, and all
     * that is owed and said arrives. Every one of them can go: what is owed gets settled.
     */
    @Test
    void aNodeThatStaysBehindTheLogStillSettles() {
        random = new Random(27);
        real = new DirectHarness(NODES, PER_NODE, 4000);
        for (int n = 0; n < NODES; n++) {
            backup(n);
            confirm(n);
        }
        readAll();
        for (int round = 0; round < 400; round++) {
            for (int n = 0; n < NODES; n++) {
                backup(n);
                confirm(n);
            }
            for (int n = 0; n < NODES; n++) {
                readAllBut(n, n == 0 ? LAG : 0);
            }
            for (var way : new int[][] { { 0, 2 }, { 2, 0 } }) {
                var entity = bear(way[0]);
                var what = "round " + round + ": " + id(entity) + " goes from " + way[0] + " to " + way[1];
                assertTrue(pure.get(host(way[0])).mayHandOver(way[0], entity, way[1]), what);
                assertEquals(Optional.empty(), real.mayHandOver(DirectHarness.region(way[0]), id(entity),
                                                                DirectHarness.region(way[1])), what);
                handOver(way[0], entity, way[1], what);
            }
            for (int n = 0; n < NODES; n++) {
                send(n);
                summaries(n);
            }
            while (!net.isEmpty()) {
                deliver(false);
            }
            for (var region : new int[] { 0, 2 }) { // so that the backups stay small
                while (residents(region).size() > 6) {
                    die(region, residents(region).getFirst());
                }
            }
            compare("round " + round);
        }
        assertEquals(800, crossings);
        for (var region : new int[] { 0, 2 }) {
            var records = real.records(host(region), DirectHarness.region(region));
            assertTrue(records.owed().size() < 20, records.owed().size() + " owed by " + region);
            assertTrue(records.accepted().size() < 20, records.accepted().size() + " remembered by " + region);
        }
    }

    /**
     * The same schedule, and half way through one node is put out, whose regions nobody takes over. The others go on,
     * and settle all that is between them: what stays is what is owed to a region of that node, and what came from
     * one. With {@code lag} one of them stays so many entries behind in the log while they settle.
     */
    @ParameterizedTest
    @CsvSource({ "5, 0", "6, 5", "7, 5" })
    void theOthersSettleAllButWhatIsOwedToANodeThatIsPutOut(long seed, int lag) {
        random = new Random(seed);
        for (int n = 0; n < NODES; n++) {
            backup(n);
            confirm(n);
        }
        readAll();
        var gone = (int) (seed % NODES);
        var among = 0;
        for (int step = 0; step < STEPS; step++) {
            if (step == STEPS / 2) {
                evict(gone);
                putOut.add(gone);
                // Their keepers include the node that is gone, so the log would refuse them.
                pending.clear();
                among = crossings;
            }
            var what = step();
            compare("seed " + seed + ", step " + step + ": " + what);
        }
        among = crossings - among;
        settle((gone + 1) % NODES, lag);
        compare("seed " + seed + ", at the end");

        // The others went on among themselves after the node was gone, and left something that was for it.
        assertTrue(among >= 50, "crossings after the node was put out: " + among);
        var owedToTheGone = 0;
        for (int r = 0; r < REGIONS; r++) {
            if (!putOut.contains(host(r))) {
                owedToTheGone += real.records(host(r), DirectHarness.region(r)).owed().size();
            }
        }
        assertTrue(owedToTheGone >= 1, "nothing is owed to the node that is put out");
    }

    /** Node 2 is put out and nobody has taken over its regions. */
    @Test
    void nothingGoesToARegionWhoseHostIsPutOut() {
        random = new Random(27);
        for (int n = 0; n < NODES; n++) {
            backup(n);
            confirm(n);
        }
        readAll();
        var gone = bear(0);
        var stays = bear(1);
        var other = bear(2);
        handOver(0, gone, 4, "before node 2 is put out");
        evict(2);
        readAllBut(0, 0);
        for (var to : new int[] { 4, 5 }) {
            assertTrue(!pure.get(0).mayHandOver(1, stays, to), "node 0 has read that node 2 is out");
            assertEquals(Optional.of(RegionHandovers.Refused.TARGET_HOST_GONE),
                         real.mayHandOver(DirectHarness.region(1), id(stays), DirectHarness.region(to)));
            assertTrue(pure.get(1).mayHandOver(2, other, to), "node 1 has not");
            assertEquals(Optional.empty(),
                         real.mayHandOver(DirectHarness.region(2), id(other), DirectHarness.region(to)));
        }
        readAllBut(1, 0);
        for (var to : new int[] { 4, 5 }) {
            assertTrue(!pure.get(1).mayHandOver(2, other, to), "now it has");
            assertEquals(Optional.of(RegionHandovers.Refused.TARGET_HOST_GONE),
                         real.mayHandOver(DirectHarness.region(2), id(other), DirectHarness.region(to)));
        }
        send(0); // what is owed stays owed, on both sides, and goes to the host that the maps name
        assertEquals(1, net.size());
        compare("with node 2 put out");
    }

    // One step of the schedule

    private String step() {
        var n = random.nextInt(NODES);
        if (losses && random.nextInt(100) < 15) {
            return lossStep(n);
        }
        if (takeovers && random.nextInt(100) < 20) {
            return takeoverStep(n);
        }
        var choice = random.nextInt(100);
        if (choice < 4) {
            return born(random.nextInt(REGIONS));
        } else if (choice < 34) {
            return cross(random.nextInt(REGIONS));
        } else if (choice < 35) {
            return kill(random.nextInt(REGIONS));
        } else if (choice < 39) {
            return change(random.nextInt(REGIONS));
        } else if (choice < 49) {
            send(n);
            return "node " + n + " sends what it owes";
        } else if (choice < 70) {
            // Several at a time, so that the net does not fill with repeats that keep what is new from arriving.
            var delivered = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                delivered.append(deliver(true)).append("; ");
            }
            return delivered.toString();
        } else if (choice < 78) {
            backup(n);
            return "node " + n + " makes a backup";
        } else if (choice < 86) {
            confirm(n);
            return "the backup of node " + n + " is confirmed";
        } else if (choice < 93) {
            // Up to four entries, so that a node falls behind and does not stay ever further behind.
            var entries = 0;
            for (int i = random.nextInt(1, 5); i > 0 && read(n); i--) {
                entries++;
            }
            return "node " + n + " reads " + entries + " entries";
        }
        summaries(n);
        return "node " + n + " sends summaries";
    }

    // Failures and takeovers.

    private String takeoverStep(int n) {
        var choice = random.nextInt(20);
        if (choice == 0) {
            return random.nextInt(3) == 0 ? fail(n) : "nothing";
        } else if (choice < 4) {
            return takeOver();
        } else if (choice < 5) {
            return down.isEmpty() ? "nothing" : comeBack(down.iterator().next());
        } else if (choice < 9) {
            return restore(n);
        } else if (choice < 15) {
            reports(n);
            return "node " + n + " reports";
        }
        return start(n);
    }

    /** One node at a time is not there. It is put out, or it starts again at once. */
    private String fail(int n) {
        if (!down.isEmpty() || !losses && !spared(n)) {
            return "nothing";
        }
        lostBackups += spared(n) ? 0 : 1;
        pending.clear(); // their keepers may be the node that fails, and the log would refuse them
        if (random.nextInt(4) == 0) {
            down.add(n);
            return "node " + n + " fails and is back at once: " + comeBack(n);
        }
        evict(n);
        down.add(n);
        return "node " + n + " is put out";
    }

    /** Whether some other node that is there would still have every backup from which a region would start. */
    private boolean spared(int n) {
        return IntStream.range(0, REGIONS)
                        .mapToObj(head::base)
                        .filter(Objects::nonNull)
                        .allMatch(base -> IntStream.range(0, NODES)
                                                   .anyMatch(k -> k != n && acts(k)
                                                                  && pure.get(k).kept(base.image()).isPresent()));
    }

    // Losses, stops and restarts.

    private String lossStep(int n) {
        var choice = random.nextInt(40);
        if (choice < 1) {
            return fail(n);
        } else if (choice < 19) {
            return ask(n, true);
        } else if (choice < 27) {
            return askToStop(n);
        } else if (choice < 36) {
            return submitAStop(random.nextInt(3) == 0);
        } else if (choice < 37) {
            return startAgain();
        }
        return submitARestart(random.nextInt(3) == 0);
    }

    /** The node asks the others for the backups that it wants, and those without a copy say so, if that arrives. */
    private String ask(int n, boolean unreliably) {
        if (!acts(n)) {
            return "nothing";
        }
        var node = pure.get(n);
        var actual = real.node(n);
        var wanted = node.wanted().keySet();
        assertEquals(wanted.stream().map(names::get).collect(Collectors.toSet()),
                     actual.recovery().wanted(actual.maps(), actual.run()).keySet(), "what node " + n + " wants");
        for (var image : wanted.stream().sorted(Comparator.comparing(ImageName::toString)).toList()) {
            for (int other = 0; other < NODES; other++) {
                if (other != n && acts(other) && pure.get(other).kept(image).isEmpty()
                    && !(unreliably && random.nextInt(4) == 0)) {
                    node.hasNoCopy(image, other, pure.get(other).run());
                    actual.recovery().hasNoCopy(names.get(image), real.node(other).self(), real.node(other).run());
                }
            }
        }
        return "node " + n + " asks for " + wanted;
    }

    /** Whether the node asks for the stop of a region, and of which, both sides have to say alike. */
    private String askToStop(int n) {
        if (!acts(n)) {
            return "nothing";
        }
        var node = pure.get(n);
        var actual = real.node(n);
        var what = new StringBuilder("node " + n + " asks for a stop of");
        for (int r = 0; r < REGIONS; r++) {
            var region = DirectHarness.region(r);
            var pending = actual.recovery().asked().contains(region);
            var expected = node.askToStop(r);
            var stop = actual.recovery()
                             .askToStop(region, actual.maps(), actual.run(),
                                        base -> has(node, base));
            if (pending) {
                // The pure logic gives a request once, the node code the same one until it has read the decision.
                assertEquals(Optional.empty(), expected, "node " + n + " has asked for a stop of " + r);
                assertTrue(stop.isPresent(), "node " + n + " has asked for a stop of " + r);
                continue;
            }
            assertEquals(expected.isPresent(), stop.isPresent(), "node " + n + " asks for a stop of " + r);
            if (stop.isPresent()) {
                assertEquals(epoch(expected.get().epoch()), stop.get().epoch(), "region " + r);
                assertEquals(names.get(expected.get().base()), stop.get().base(), "region " + r);
                stopping.add(new Stopping(expected.get(), real.asking(n, stop.get())));
                what.append(' ').append(r);
            }
        }
        return what.toString();
    }

    /** One of the requests comes to the log, and may come again in the same batch. */
    private String submitAStop(boolean again) {
        if (stopping.isEmpty()) {
            return "nothing";
        }
        var at = random.nextInt(stopping.size());
        var stop = again ? stopping.get(at) : stopping.remove(at);
        var region = stop.pure().region();
        var taken = head.apply(stop.pure());
        log.add(stop.pure());
        real.submit(stop.real());
        sameHead(region, stop.pure() + (taken ? " is taken" : " is not"));
        stopped += taken ? 1 : 0;
        if (!decided.add(stop.pure())) {
            assertTrue(!taken, stop.pure() + " is decided once");
            cameAgain++;
        } else if (!taken) {
            stopsRefused++;
        }
        return stop.pure() + (taken ? " is taken" : " is not");
    }

    /** The operator decides for a stopped region. No node need have the backup. */
    private String startAgain() {
        var regions = List.copyOf(head.stopped());
        if (regions.isEmpty()) {
            return "nothing";
        }
        var region = regions.get(random.nextInt(regions.size()));
        return startAgain(region, random.nextInt(NODES));
    }

    private String startAgain(int region, int host) {
        var image = head.base(region).image();
        restarting.add(new Restarting(new StartAgain(region, head.epoch(region), image, host),
                                      new RegionRestart(DirectHarness.region(region), epoch(head.epoch(region)),
                                                        names.get(image), real.node(host).self())));
        brought.add(image);
        return "the operator decides to start " + region + " on node " + host;
    }

    private String submitARestart(boolean again) {
        var through = IntStream.range(0, NODES).filter(head::open).findFirst();
        if (restarting.isEmpty() || through.isEmpty()) {
            return "nothing";
        }
        var at = random.nextInt(restarting.size());
        var restart = again ? restarting.get(at) : restarting.remove(at);
        var taken = head.apply(restart.pure());
        log.add(restart.pure());
        real.submit(through.getAsInt(), restart.real());
        sameHead(restart.pure().region(), restart.pure() + (taken ? " is taken" : " is not"));
        restarted += taken ? 1 : 0;
        restartsRefused += taken ? 0 : 1;
        return restart.pure() + (taken ? " is taken" : " is not");
    }

    /** The pure logic counts a region's epochs from 0 on, the node code from 1 on. */
    private static long epoch(long pure) {
        return pure + 1;
    }

    /** The two logs have decided alike: whether the region is stopped, its epoch, its host and its backup. */
    private void sameHead(int region, String what) {
        var id = DirectHarness.region(region);
        var hosting = real.head().placement().hosting(id).orElseThrow();
        assertEquals(head.stopped(region), hosting.isStopped(), what);
        assertEquals(epoch(head.epoch(region)), hosting.epoch(), what);
        assertEquals(head.host(region), real.hostIndex(id), what);
        assertEquals(names.get(head.base(region).image()), real.head().base(id).orElseThrow().backup(), what);
    }

    private String comeBack(int n) {
        pending.clear();
        real.restart(n);
        runs.get(n).add(real.node(n).run());
        var back = new ComeBack(n, head.run(n) + 1);
        assertTrue(head.apply(back));
        log.add(back);
        down.remove(n);
        // It starts with nothing, and has read the log up to its return.
        var hosts = new TreeMap<Integer, Integer>();
        var all = new TreeSet<Integer>();
        for (int i = 0; i < NODES; i++) {
            all.add(i);
            for (int r = 0; r < PER_NODE; r++) {
                hosts.put(i * PER_NODE + r, i);
            }
        }
        var directory = new Directory(DirectWorld.WORLD, 2, all, hosts);
        log.forEach(directory::apply);
        pure.put(n, new DirectNode<>(n, directory));
        read[n] = log.size();
        real.readAllBut(n, 0);
        cameBack++;
        return "node " + n + " is back";
    }

    /** The regions of one run that is over go to nodes that are there, each to one drawn at random. */
    private String takeOver() {
        var open = IntStream.range(0, NODES).filter(head::open).boxed().toList();
        for (int dead = 0; dead < NODES; dead++) {
            var over = new TreeSet<>(head.runsToTakeOver(dead));
            if (down.contains(dead) && !head.regionsOf(dead).isEmpty()) {
                over.add(head.run(dead));
            }
            for (var run : over) {
                var to = new TreeMap<Integer, Integer>();
                for (var region : head.regionsOf(dead, run)) {
                    to.put(region, open.get(random.nextInt(open.size())));
                }
                takeOver(dead, run, to);
                takenOver++;
                ownRuns += to.containsValue(dead) ? 1 : 0;
                return "the run " + run + " of node " + dead + " goes to " + to;
            }
        }
        return "nothing";
    }

    private void takeOver(int dead, long run, Map<Integer, Integer> to) {
        var entry = new TakeOver(dead, run, to);
        assertTrue(head.apply(entry), "the pure log takes " + entry);
        log.add(entry);
        real.submitTakeover(dead, runs.get(dead).get((int) run), to);
    }

    /**
     * The node gets the backups that it wants from whoever has them, or from the operator. A region whose stop it has
     * asked for is not restored, but the backup stays here.
     */
    private String restore(int n) {
        if (!acts(n)) {
            return "nothing";
        }
        var node = pure.get(n);
        for (var name : node.wanted().keySet()) {
            IntStream.range(0, NODES)
                     .filter(keeper -> !down.contains(keeper))
                     .mapToObj(keeper -> pure.get(keeper).kept(name))
                     .flatMap(Optional::stream)
                     .findFirst()
                     .or(() -> brought.contains(name) ? Optional.of(images.get(name)) : Optional.empty())
                     .ifPresent(node::restore);
        }
        for (int r = 0; r < REGIONS; r++) {
            var region = DirectHarness.region(r);
            var base = real.waitsFor(n, region);
            if (base.isPresent() && has(node, base.get())) {
                real.fetch(n, region);
                heldForAnAnswer += node.has(r) ? 0 : 1;
            }
        }
        real.restore(n);
        return "node " + n + " restores";
    }

    private boolean has(DirectNode<String> node, BaseName base) {
        return names.entrySet().stream().anyMatch(e -> e.getValue().equals(base) && node.kept(e.getKey()).isPresent());
    }

    /** Every region of the node's that may start, on both sides or on neither. */
    private String start(int n) {
        if (!acts(n)) {
            return "nothing";
        }
        var node = pure.get(n);
        var what = new StringBuilder("node " + n + " starts");
        for (int r = 0; r < REGIONS; r++) {
            var region = DirectHarness.region(r);
            var may = node.mayStart(r);
            assertEquals(may, real.mayStart(n, region), "node " + n + " may start " + r);
            // The others keep nobody waiting here for ever, so what waits while a region is stopped mostly waits for it.
            waitedForStopped += !may && node.has(r) && !node.runs(r) && !head.stopped().isEmpty() ? 1 : 0;
            if (may) {
                assertEquals(Optional.empty(), node.start(r), "region " + r);
                assertTrue(real.tryStart(n, region), "region " + r);
                started++;
                startedBesideAStopped += head.stopped().isEmpty() ? 0 : 1;
                startedOwing += real.records(n, region).owed().isEmpty() ? 0 : 1;
                what.append(' ').append(r);
            }
        }
        return what.toString();
    }

    /** Every failed node comes back, and everything that a takeover has begun comes to its end. */
    private void recoverAll(String seed) {
        for (int round = 0; round < 12; round++) {
            for (var n : List.copyOf(down)) {
                comeBack(n);
            }
            while (!takeOver().equals("nothing")) {
                // all that is due
            }
            readAll();
            for (int n = 0; losses && n < NODES; n++) {
                restore(n);
                ask(n, false);
                askToStop(n);
            }
            while (!submitAStop(false).equals("nothing")) {
                // all that are on the way
            }
            List.copyOf(head.stopped()).forEach(region -> startAgain(region, region % NODES));
            while (!submitARestart(false).equals("nothing")) {
                // all that are on the way
            }
            readAll();
            for (int n = 0; n < NODES; n++) {
                restore(n);
            }
            for (int n = 0; n < NODES; n++) {
                reports(n);
                send(n);
            }
            deliverAll();
            for (int n = 0; n < NODES; n++) {
                start(n);
                compare(seed + ", round " + round + ", right after node " + n + " started");
                backup(n);
                confirm(n);
            }
            readAll();
            for (int n = 0; n < NODES; n++) {
                summaries(n);
            }
            deliverAll();
            compare(seed + ", recovering, round " + round);
        }
        for (int n = 0; n < NODES; n++) {
            for (int r = 0; r < REGIONS; r++) {
                if (head.host(r) == n) {
                    assertTrue(pure.get(n).runs(r), "region " + r + " runs");
                    var records = real.records(n, DirectHarness.region(r));
                    assertEquals(Map.of(), records.owed(), "region " + r + " owes nothing");
                    assertEquals(Map.of(), records.accepted(), "region " + r + " remembers nothing");
                }
            }
        }
    }

    private boolean acts(int node) {
        return !putOut.contains(node) && !down.contains(node);
    }

    private int host(int region) {
        return head.host(region);
    }

    /** Those that something can happen to: those of a region that runs on a node that is there. */
    private List<EntityKey> residents(int region) {
        return acts(host(region)) ? List.copyOf(pure.get(host(region)).entities(region).keySet()) : List.of();
    }

    /** In the order of the keys, so that both sides count the slots of a start in the same order. */
    private static String id(EntityKey entity) {
        return String.format("e%d-%06d", entity.birthRegion(), entity.ordinal());
    }

    private String born(int region) {
        var node = pure.get(host(region));
        if (!acts(host(region)) || !node.runs(region) || alive.size() >= 18) {
            return "nothing";
        }
        return id(bear(region)) + " is born in " + region;
    }

    private EntityKey bear(int region) {
        var node = pure.get(host(region));
        var entity = node.expect(region);
        var content = "s" + random.nextInt(1000);
        node.bear(region, entity, content);
        real.born(DirectHarness.region(region), id(entity), content);
        keys.put(id(entity), entity);
        alive.add(id(entity));
        return entity;
    }

    private String cross(int region) {
        var here = residents(region);
        if (here.isEmpty()) {
            return "nothing";
        }
        var entity = here.get(random.nextInt(here.size()));
        var to = random.nextInt(REGIONS);
        var node = pure.get(host(region));
        if (!node.runs(region)) {
            return "nothing";
        }
        var may = node.mayHandOver(region, entity, to);
        var refused = real.mayHandOver(DirectHarness.region(region), id(entity), DirectHarness.region(to));
        var what = id(entity) + " goes from " + region + " to " + to;
        // The pure logic has no limit on what a node may owe: what it holds back is held back on both sides.
        if (may && refused.equals(Optional.of(RegionHandovers.Refused.OVER_LIMIT))) {
            var source = real.node(host(region));
            assertTrue(source.handovers().owedBytes(source.maps()) > 0, what + ": nothing is owed");
            heldBack++;
            return what + " (held back)";
        }
        assertEquals(may, refused.isEmpty(), what + ": " + refused);
        if (!may) {
            if (refused.get() == RegionHandovers.Refused.NOT_CONFIRMED) {
                waited++;
                waiting.add(id(entity));
            }
            return what + " (it may not: " + refused.get() + ")";
        }
        handOver(region, entity, to, what);
        wentAfterWaiting += waiting.remove(id(entity)) ? 1 : 0;
        withinNode += host(region) == host(to) ? 1 : 0;
        return what;
    }

    private void handOver(int region, EntityKey entity, int to, String what) {
        var expected = pure.get(host(region)).handOver(region, entity, to);
        var departure = real.handOver(DirectHarness.region(region), id(entity), DirectHarness.region(to));
        assertEquals(canonical(expected), canonical(departure.handover()), what);
        crossings++;
    }

    private String kill(int region) {
        var here = residents(region);
        if (here.isEmpty()) {
            return "nothing";
        }
        var entity = here.get(random.nextInt(here.size()));
        die(region, entity);
        return id(entity) + " dies in " + region;
    }

    private void die(int region, EntityKey entity) {
        pure.get(host(region)).kill(region, entity);
        var noted = real.records(host(region), DirectHarness.region(region)).died().size();
        assertTrue(real.remove(DirectHarness.region(region), id(entity)).removed());
        deathsOfArrivals += real.records(host(region), DirectHarness.region(region)).died().size() - noted;
        alive.remove(id(entity));
        dead.add(id(entity));
    }

    private String change(int region) {
        var here = residents(region);
        if (here.isEmpty()) {
            return "nothing";
        }
        var entity = here.get(random.nextInt(here.size()));
        var content = "s" + random.nextInt(1000);
        pure.get(host(region)).change(region, entity, content);
        real.node(host(region)).store(DirectHarness.region(region)).put(id(entity), DirectHarness.state(content));
        return id(entity) + " changes in " + region;
    }

    // Messages

    private void send(int n) {
        if (!acts(n)) {
            return;
        }
        var expected = new TreeMap<String, Handover<String>>();
        pure.get(n).owed().forEach(h -> expected.put(canonical(h), h));
        var sent = new TreeMap<String, com.hellblazer.luciferase.simulation.consensus.ownership.Handover>();
        var target = new HashMap<String, Integer>();
        var node = real.node(n);
        for (var send : node.handovers().handovers(node.maps())) {
            var to = real.indexOf(send.target());
            for (var handover : ((Handovers) DirectHarness.wire(send.message())).handovers()) {
                sent.put(canonical(handover), handover);
                target.put(canonical(handover), to);
            }
        }
        assertEquals(expected.keySet(), sent.keySet(), "what node " + n + " owes");
        expected.forEach(
        (key, h) -> net.add(new Post(n, target.get(key), h, sent.get(key), null, null, null, null)));
    }

    private void summaries(int n) {
        if (!acts(n)) {
            return;
        }
        var expected = pure.get(n).summaries();
        var node = real.node(n);
        var sends = new TreeMap<Integer, List<Backups.Send>>();
        var said = new TreeSet<String>();
        var target = new HashMap<String, Integer>();
        for (var send : node.handovers().summaries(node.maps())) {
            var to = real.indexOf(send.target());
            sends.computeIfAbsent(to, k -> new ArrayList<>()).add(send);
            for (var summary : ((Summaries) DirectHarness.wire(send.message())).summaries()) {
                var slots = summary.got();
                var text = canonical(index(summary.from()), index(summary.to()), summary.given(), summary.owedSlots(),
                                     summary.owed()
                                            .stream()
                                            .map(c -> c.entityId() + "#" + c.number())
                                            .collect(Collectors.toCollection(TreeSet::new)),
                                     slots == null ? "-" : doneWith(slots), summary.accepted()
                                                                                   .stream()
                                                                                   .map(c -> c.entityId() + "#"
                                                                                             + c.number())
                                                                                   .collect(Collectors.toCollection(
                                                                                   TreeSet::new)));
                said.add(text);
                target.put(text, to);
            }
        }
        // The pure logic also says of a pair that there is nothing to say; the node code leaves such a pair out, unless
        // the receiver has said that it remembers something of the sender's.
        var something = new TreeSet<String>();
        var anything = new TreeSet<String>();
        for (var s : expected) {
            var text = text(s);
            anything.add(text);
            if (s.given() > 0 || !s.owed().isEmpty() || !got(s).equals("-") || !s.accepted().isEmpty()) {
                something.add(text);
            }
        }
        assertTrue(said.containsAll(something), "node " + n + " leaves out of " + something + ": " + said);
        assertTrue(anything.containsAll(said), "node " + n + " says " + said + ", the pure logic " + anything);
        for (int to = 0; to < NODES; to++) {
            var receiver = to;
            var pureOnes = expected.stream()
                                   .filter(s -> Integer.valueOf(receiver).equals(target.get(text(s))))
                                   .toList();
            if (!pureOnes.isEmpty() || sends.containsKey(to)) {
                net.add(new Post(n, to, null, null, pureOnes, sends.getOrDefault(to, List.of()), null, null));
            }
        }
    }

    /**
     * The reports of both sides, put together from their parts. Of an arrival that a confirmed backup has, neither the
     * state that the pure logic fills in counts nor anything else but that it is confirmed.
     */
    private void reports(int n) {
        if (!acts(n)) {
            return;
        }
        var expected = new TreeMap<String, Report<String>>();
        pure.get(n).reports().forEach(r -> expected.put(r.from() + ">" + r.to(), r));
        var node = real.node(n);
        var sends = new TreeMap<Integer, List<Backups.Send>>();
        var arrivals = new TreeMap<String, TreeSet<String>>();
        var accepted = new TreeMap<String, TreeSet<String>>();
        var target = new HashMap<String, Integer>();
        for (var send : real.reports(n)) {
            var to = real.indexOf(send.target());
            sends.computeIfAbsent(to, k -> new ArrayList<>()).add(send);
            for (var part : ((Reports) DirectHarness.wire(send.message())).reports()) {
                var pair = index(part.from()) + ">" + index(part.to());
                target.put(pair, to);
                part.arrivals()
                    .forEach(a -> assertTrue(arrivals.computeIfAbsent(pair, k -> new TreeSet<>())
                                                     .add(arrival(a.crossing().entityId(), a.crossing().number(),
                                                                  a.confirmed(),
                                                                  a.state() == null ? null : a.state().content(),
                                                                  a.dead())), "once"));
                arrivals.computeIfAbsent(pair, k -> new TreeSet<>());
                part.accepted()
                    .forEach(c -> assertTrue(accepted.computeIfAbsent(pair, k -> new TreeSet<>())
                                                     .add(c.entityId() + "#" + c.number()), "once"));
                accepted.computeIfAbsent(pair, k -> new TreeSet<>());
            }
        }
        assertEquals(expected.keySet(), arrivals.keySet(), "the pairs that node " + n + " reports");
        expected.forEach((pair, r) -> {
            var of = r.arrivals()
                      .stream()
                      .map(a -> arrival(id(a.crossing().entity()), a.crossing().number() - 1, a.confirmed(),
                                        a.confirmed() ? null : a.state(), !a.confirmed() && a.dead()))
                      .collect(Collectors.toCollection(TreeSet::new));
            assertEquals(of, arrivals.get(pair), "node " + n + " reports of " + pair);
            assertEquals(crossings(r.all()), accepted.get(pair), "node " + n + " has accepted, of " + pair);
        });
        sends.forEach((to, some) -> {
            var pureOnes = expected.entrySet()
                                   .stream()
                                   .filter(e -> to.equals(target.get(e.getKey())))
                                   .map(Map.Entry::getValue)
                                   .toList();
            split += some.size() > 1 ? 1 : 0;
            net.add(new Post(n, to, null, null, null, null, pureOnes, some));
        });
    }

    private static String arrival(String id, long number, boolean confirmed, String state, boolean dead) {
        return id + "#" + number + (confirmed ? " confirmed" : " " + (dead ? "dead" : state));
    }

    private static String got(Message.Summary<?> s) {
        return s.got() == null || s.got().upTo() == 0 && s.got().beyond().isEmpty()
               ? "-" : s.got().upTo() + "+" + s.got().beyond();
    }

    private static String text(Message.Summary<?> s) {
        return canonical(s.from(), s.to(), s.given(), new TreeSet<>(s.owedSlots()), crossings(s.owed()), got(s),
                         crossings(s.accepted()));
    }

    /** Takes one message off the net, loses it, or delivers it, and may keep it to come again. */
    private String deliver(boolean unreliably) {
        if (net.isEmpty()) {
            return "nothing";
        }
        var at = random.nextInt(net.size());
        var post = net.get(at);
        if (net.subList(0, at).stream().anyMatch(p -> p.from() == post.from() && p.to() == post.to())) {
            reordered++;
        }
        if (unreliably && random.nextInt(8) == 0) {
            net.remove(at);
            lost++;
            return "a message is lost";
        }
        if (!unreliably || random.nextInt(6) != 0) {
            net.remove(at);
        }
        if (!acts(post.to())) {
            return "a message to a node that is not there";
        }
        var node = pure.get(post.to());
        if (post.pureHandover() != null) {
            var expected = node.take(post.pureHandover());
            var outcome = real.take(post.to(), real.node(post.from()).self(), post.handover());
            assertEquals(expected.name(), outcome.name(), canonical(post.handover()));
            // Here no identifier is used twice, so that there is nothing to conflict.
            assertTrue(expected != DirectNode.Outcome.CONFLICT, canonical(post.handover()));
            accepted += expected == DirectNode.Outcome.ACCEPTED ? 1 : 0;
            known += expected == DirectNode.Outcome.KNOWN ? 1 : 0;
            return canonical(post.handover()) + " arrives: " + outcome;
        }
        if (post.pureReports() != null) {
            // The node code drops a report of a region that it has not restored, and the reporter sends it again. The
            // pure logic would keep it, so it is not given one.
            var kept = post.pureReports().stream().filter(r -> node.has(r.to())).toList();
            kept.forEach(node::take);
            post.reports().forEach(send -> real.deliver(post.from(), send));
            reported += kept.size();
            return "reports of node " + post.from() + " arrive at node " + post.to();
        }
        post.pureSummaries().forEach(node::take);
        post.summaries().forEach(send -> real.deliver(post.from(), send));
        return "summaries of node " + post.from() + " arrive at node " + post.to();
    }

    // Backups and the log

    private void backup(int n) {
        if (!acts(n)) {
            return;
        }
        var named = real.keepers(n).stream().filter(this::acts).toList();
        var keepers = Set.copyOf(named);
        var image = pure.get(n).image(keepers);
        var answers = new TreeMap<Integer, Long>();
        for (var k : keepers) {
            assertTrue(pure.get(k).keep(image));
            answers.put(k, pure.get(k).run());
        }
        var backup = real.backup(n, named);
        names.put(image.name(), new BaseName(backup.backup().node(), backup.backup().run(), backup.backup().name()));
        images.put(image.name(), image);
        pending.put(n, new Pending(DirectNode.confirmation(image, answers), backup));
    }

    private void confirm(int n) {
        var it = pending.remove(n);
        // A backup with none of its node's regions in it confirms nothing, and the pure log refuses it.
        if (it == null || takeovers && head.covers(it.pure()).isEmpty()) {
            return;
        }
        assertTrue(head.apply(it.pure()));
        log.add(it.pure());
        if (takeovers) {
            real.confirmAsItStands(it.real());
        } else {
            real.confirm(it.real());
        }
    }

    /** How much the node owes and remembers, in entries. */
    private int kept(int n) {
        var sum = 0;
        for (int r = 0; r < REGIONS; r++) {
            var records = real.records(n, DirectHarness.region(r));
            sum += records.owed().size() + records.accepted().size();
        }
        return sum;
    }

    /**
     * The others find the node silent, and the log puts it out. The node code's log has an entry for each node that says
     * so, the pure one has one entry that puts it out, and before it as many that change nothing.
     */
    private void evict(int silent) {
        var before = real.logSize();
        real.evict(silent);
        for (int i = real.logSize() - before; i > 1; i--) {
            log.add(new PutOut(silent, -1));
        }
        var out = new PutOut(silent, head.run(silent));
        assertTrue(head.apply(out));
        log.add(out);
    }

    private boolean read(int n) {
        if (down.contains(n)) {
            return false;
        }
        var before = kept(n);
        var more = read[n] < log.size();
        assertEquals(more, real.read(n), "the two logs are of one length");
        if (more) {
            pure.get(n).apply(log.get(read[n]++));
            // Reading settles and forgets nothing but by a summary that had come before its entry.
            readSettled += kept(n) < before ? 1 : 0;
        }
        return more;
    }

    private void readAll() {
        for (int n = 0; n < NODES; n++) {
            while (read(n)) {
                // to the end
            }
        }
    }

    /** The node reads all but the last {@code lag} entries. */
    private void readAllBut(int n, int lag) {
        while (!down.contains(n) && read[n] < log.size() - lag) {
            read(n);
        }
    }

    /**
     * Nothing gets lost any more: all that is owed arrives and is settled, and all that is remembered is forgotten, but
     * for what is between a node and one that is put out. One node stays {@code lag} entries behind in the log all the
     * while.
     */
    private void settle(int behind, int lag) {
        for (int round = 0; round < 16; round++) {
            for (int n = 0; n < NODES; n++) {
                readAllBut(n, n == behind ? lag : 0);
            }
            for (int n = 0; n < NODES; n++) {
                send(n);
            }
            while (!net.isEmpty()) {
                deliver(false);
            }
            for (int n = 0; n < NODES; n++) {
                backup(n);
                confirm(n);
            }
            for (int n = 0; n < NODES; n++) {
                readAllBut(n, n == behind ? lag : 0);
            }
            for (int n = 0; n < NODES; n++) {
                summaries(n);
            }
            while (!net.isEmpty()) {
                deliver(false);
            }
            compare("settling, round " + round);
        }
        for (int r = 0; r < REGIONS; r++) {
            if (putOut.contains(host(r))) {
                continue;
            }
            var records = real.records(host(r), DirectHarness.region(r));
            assertTrue(records.owed().values().stream().allMatch(o -> putOut.contains(host(index(o.to())))),
                       "region " + r + " still owes " + records.owed());
            assertTrue(records.accepted().values().stream().allMatch(a -> putOut.contains(host(index(a.from())))),
                       "region " + r + " still remembers " + records.accepted());
            var remembered = records.accepted().keySet().stream().map(c -> c.entityId()).collect(Collectors.toSet());
            assertTrue(remembered.containsAll(records.died()), "region " + r + " still notes " + records.died());
        }
        for (int n = 0; n < NODES; n++) {
            if (putOut.isEmpty()) {
                assertEquals(0, real.node(n).handovers().owedBytes(real.node(n).maps()));
            }
        }
    }

    // What both sides have

    private static int index(java.util.UUID region) {
        return (int) region.getLeastSignificantBits() - 1;
    }

    private static TreeSet<String> crossings(Set<Crossing> of) {
        return of.stream()
                 .map(c -> id(c.entity()) + "#" + (c.number() - 1))
                 .collect(Collectors.toCollection(TreeSet::new));
    }

    /** The pure logic numbers an entity from 1 on, the node code from 0 on. */
    private static String canonical(Handover<String> h) {
        return h.from() + ">" + h.to() + " slot " + h.slot() + " " + id(h.crossing().entity()) + "#" + (
        h.crossing().number() - 1) + " " + (h.dead() ? "dead" : h.state());
    }

    private static String canonical(com.hellblazer.luciferase.simulation.consensus.ownership.Handover h) {
        return index(h.from()) + ">" + index(h.to()) + " slot " + h.slot() + " " + h.crossing().entityId() + "#"
               + h.crossing().number() + " " + (h.dead() ? "dead" : h.state().content());
    }

    /** The slots done with, each by itself: the node code keeps runs of them, the pure logic single ones. */
    private static String doneWith(com.hellblazer.luciferase.simulation.consensus.ownership.Slots slots) {
        var each = new TreeSet<Long>();
        slots.beyond().forEach((first, last) -> LongStream.rangeClosed(first, last).forEach(each::add));
        return slots.upTo() + "+" + each;
    }

    private static String canonical(int from, int to, long given, Set<Long> owedSlots, Set<String> owed, String got,
                                    Set<String> accepted) {
        return from + ">" + to + " given " + given + " owes " + owedSlots + " " + owed + " got " + got + " accepted "
               + accepted;
    }

    /**
     * With takeovers the host of a region changes, and a region may wait: each node is compared for what it has, and what
     * it has not. Nothing is said of who is lost: that is what the backups say, on both sides alike.
     */
    private void compareByNode(String when) {
        var residentAt = new HashMap<String, Integer>();
        for (int n = 0; n < NODES; n++) {
            if (!acts(n)) {
                continue;
            }
            var node = pure.get(n);
            var actual = real.node(n);
            for (int r = 0; r < REGIONS; r++) {
                var at = when + "; node " + n + ", region " + r;
                var region = DirectHarness.region(r);
                var view = node.view(r);
                var records = real.records(n, region);
                if (view.isEmpty()) {
                    assertEquals(HandoverRecords.NONE, records, at + " is not here");
                    assertTrue(actual.store(region).isEmpty() || !actual.handovers().runs(region, actual.maps()),
                               at + " is not here");
                    continue;
                }
                assertEquals(node.runs(r), actual.handovers().runs(region, actual.maps()), at + " runs");
                compareLists(view.get(), records, at);
                if (!node.runs(r)) {
                    continue;
                }
                compareResidents(view.get(), actual, region, at);
                for (var id : actual.store(region).keySet()) {
                    assertEquals(null, residentAt.put(id, r), at + ": " + id + " is a resident twice");
                }
            }
            assertEquals(real.owedAfresh(n), actual.handovers().owedBytes(actual.maps()), when + "; node " + n + " owes");
        }
    }

    private void compareResidents(RegionImage<String> image, DirectHarness.Node actual, java.util.UUID region, String at) {
        var residents = new TreeMap<String, String>();
        image.entities().forEach((e, x) -> residents.put(id(e), (x.number() - 1) + " " + x.state()));
        var stored = new TreeMap<String, String>();
        actual.store(region)
              .forEach((id, s) -> stored.put(id, actual.handovers().numberOf(region, id).orElse(-1) + " "
                                                 + s.content()));
        assertEquals(residents, stored, at + " residents");
    }

    private void compareLists(RegionImage<String> image, HandoverRecords records, String at) {
        var owed = new TreeMap<String, String>();
        image.owed()
             .forEach((c, o) -> owed.put(id(c.entity()) + "#" + (c.number() - 1),
                                         o.to() + " " + o.slot() + " " + o.state() + " " + o.dead()));
        var owes = new TreeMap<String, String>();
        records.owed()
               .forEach((c, o) -> owes.put(c.entityId() + "#" + c.number(),
                                           index(o.to()) + " " + o.slot() + " " + (o.state() == null ? null
                                                                                                     : o.state()
                                                                                                        .content())
                                           + " " + o.dead()));
        assertEquals(owed, owes, at + " owes");

        var accepted = new TreeMap<String, String>();
        image.accepted()
             .forEach((c, a) -> accepted.put(id(c.entity()) + "#" + (c.number() - 1), a.from() + " " + a.slot()));
        var accepts = new TreeMap<String, String>();
        records.accepted()
               .forEach((c, a) -> accepts.put(c.entityId() + "#" + c.number(), index(a.from()) + " " + a.slot()));
        assertEquals(accepted, accepts, at + " has accepted");

        var got = new TreeMap<Integer, String>();
        image.got().forEach((from, s) -> {
            if (s.upTo() > 0 || !s.beyond().isEmpty()) {
                got.put(from, s.upTo() + "+" + s.beyond());
            }
        });
        var gets = new TreeMap<Integer, String>();
        records.got().forEach((from, s) -> gets.put(index(from), doneWith(s)));
        assertEquals(got, gets, at + " slots done with");

        var given = new TreeMap<Integer, Long>(image.given());
        var gives = new TreeMap<Integer, Long>();
        records.given().forEach((to, count) -> gives.put(index(to), count));
        assertEquals(given, gives, at + " slots given");
        assertEquals(image.died().stream().map(DirectScheduleTest::id).collect(Collectors.toSet()), records.died(),
                     at + " deaths");
    }

    private void compare(String when) {
        if (takeovers) {
            compareByNode(when);
            return;
        }
        var residentAt = new HashMap<String, Integer>();
        var numberOf = new HashMap<String, Long>();
        var owedBy = new TreeMap<Integer, Set<com.hellblazer.luciferase.simulation.consensus.ownership.Crossing>>();
        var onTheGone = new TreeSet<String>();
        for (int r = 0; r < REGIONS; r++) {
            var node = pure.get(host(r));
            var at = when + "; region " + r;
            var region = DirectHarness.region(r);
            var actual = real.node(host(r));
            if (putOut.contains(host(r))) {
                // The node code stops a node once it reads that it is put out, which the pure logic does not model.
                // What the node has, on either side, is not lost.
                node.view(r).ifPresent(v -> {
                    v.entities().keySet().forEach(e -> onTheGone.add(id(e)));
                    v.owed().keySet().forEach(c -> onTheGone.add(id(c.entity())));
                });
                onTheGone.addAll(actual.store(region).keySet());
                continue;
            }
            assertEquals(node.runs(r), actual.handovers().runs(region, actual.maps()), at + " runs");
            var records = real.records(host(r), region);
            compareResidents(node.view(r).orElseThrow(), actual, region, at);
            compareLists(node.view(r).orElseThrow(), records, at);

            for (var id : actual.store(region).keySet()) {
                assertEquals(null, residentAt.put(id, r), at + ": " + id + " is a resident twice");
                numberOf.put(id, actual.handovers().numberOf(region, id).orElseThrow());
                assertTrue(!dead.contains(id), at + ": " + id + " is back from the dead");
            }
            owedBy.put(r, Set.copyOf(records.owed().keySet()));
        }
        // Resident and owed, over all regions. A crossing has the number that the entity has after it. So no region may
        // owe a later one than the resident's. The region that it is in may not owe that number either, while the source
        // of its arrival does, until it hears of the arrival.
        var owedSomewhere = new TreeSet<String>();
        owedBy.forEach((r, owed) -> owed.forEach(c -> {
            owedSomewhere.add(c.entityId());
            var at = residentAt.get(c.entityId());
            if (at != null) {
                var number = numberOf.get(c.entityId());
                assertTrue(c.number() < number || c.number() == number && !at.equals(r),
                           when + ": region " + at + " has " + c.entityId() + " under number " + number
                           + " and region " + r + " owes it under " + c.number());
            }
        }));
        for (int n = 0; n < NODES; n++) {
            if (putOut.contains(n)) {
                continue;
            }
            var node = real.node(n);
            assertEquals(real.owedAfresh(n), node.handovers().owedBytes(node.maps()), when + "; node " + n + " owes");
        }
        for (var id : alive) {
            assertTrue(residentAt.containsKey(id) || owedSomewhere.contains(id) || onTheGone.contains(id),
                       when + ": " + id + " is lost");
        }
    }
}
