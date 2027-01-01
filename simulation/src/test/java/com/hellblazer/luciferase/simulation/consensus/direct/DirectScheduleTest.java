/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Confirm;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.PutOut;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Handover;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Summary;
import com.hellblazer.luciferase.simulation.consensus.ownership.Backups;
import com.hellblazer.luciferase.simulation.consensus.ownership.DirectHarness;
import com.hellblazer.luciferase.simulation.consensus.ownership.Handovers;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionHandovers;
import com.hellblazer.luciferase.simulation.consensus.ownership.Summaries;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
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
 * What it cannot see. A node may be put out, but no node crashes, restarts or is taken over, so no epoch or run
 * changes, and nothing of restore, reports or stops runs: those come with takeovers, in a later increment. Nor does it
 * see how backups are kept and confirmed: it names the keepers and submits the confirming entry itself. While it
 * settles, one node may stay some entries behind in the log, so that what such a node fails to settle shows.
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

    /** A message on the way, as each side has it. */
    private record Post(int from, int to, Handover<String> pureHandover,
                        com.hellblazer.luciferase.simulation.consensus.ownership.Handover handover,
                        List<Summary<String>> pureSummaries, Backups.Send summaries) {
    }

    private record Pending(Confirm pure, DirectHarness.Pending real) {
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
    /** The nodes that are put out. Nobody takes their regions over. */
    private final Set<Integer>                     putOut    = new TreeSet<>();
    private final Directory                        head;
    private       Random                           random;

    private int crossings, withinNode, waited, heldBack, deathsOfArrivals, lost, reordered, known, accepted,
    readSettled, wentAfterWaiting;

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

    private static int host(int region) {
        return region / PER_NODE;
    }

    /** Those that something can happen to: none on a node that is put out. */
    private List<EntityKey> residents(int region) {
        return putOut.contains(host(region)) ? List.of()
                                             : List.copyOf(pure.get(host(region)).entities(region).keySet());
    }

    private static String id(EntityKey entity) {
        return "e" + entity.birthRegion() + "-" + entity.ordinal();
    }

    private String born(int region) {
        var node = pure.get(host(region));
        if (putOut.contains(host(region)) || !node.runs(region) || alive.size() >= 18) {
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
        if (putOut.contains(n)) {
            return;
        }
        var expected = new TreeMap<String, Handover<String>>();
        pure.get(n).owed().forEach(h -> expected.put(canonical(h), h));
        var sent = new TreeMap<String, com.hellblazer.luciferase.simulation.consensus.ownership.Handover>();
        var node = real.node(n);
        for (var send : node.handovers().handovers(node.maps())) {
            var to = real.indexOf(send.target());
            for (var handover : ((Handovers) DirectHarness.wire(send.message())).handovers()) {
                assertEquals(to, host(index(handover.to())));
                sent.put(canonical(handover), handover);
            }
        }
        assertEquals(expected.keySet(), sent.keySet(), "what node " + n + " owes");
        expected.forEach((key, h) -> net.add(new Post(n, host(h.to()), h, sent.get(key), null, null)));
    }

    private void summaries(int n) {
        if (putOut.contains(n)) {
            return;
        }
        var expected = pure.get(n).summaries();
        var node = real.node(n);
        var sends = new TreeMap<Integer, Backups.Send>();
        var said = new TreeSet<String>();
        for (var send : node.handovers().summaries(node.maps())) {
            sends.put(real.indexOf(send.target()), send);
            for (var summary : ((Summaries) DirectHarness.wire(send.message())).summaries()) {
                var slots = summary.got();
                said.add(canonical(index(summary.from()), index(summary.to()), summary.given(), summary.owedSlots(),
                                   summary.owed()
                                          .stream()
                                          .map(c -> c.entityId() + "#" + c.number())
                                          .collect(Collectors.toCollection(TreeSet::new)),
                                   slots == null ? "-" : doneWith(slots), summary.accepted()
                                                                                                     .stream()
                                                                                                     .map(c -> c.entityId()
                                                                                                               + "#"
                                                                                                               + c.number())
                                                                                                     .collect(
                                                                                                     Collectors.toCollection(
                                                                                                     TreeSet::new))));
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
            var target = to;
            var pureOnes = expected.stream().filter(s -> host(s.to()) == target && said.contains(text(s))).toList();
            if (!pureOnes.isEmpty() || sends.containsKey(to)) {
                net.add(new Post(n, to, null, null, pureOnes, sends.get(to)));
            }
        }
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
        if (putOut.contains(post.to())) {
            return "a message to a node that is put out";
        }
        var node = pure.get(post.to());
        if (post.pureHandover() != null) {
            var expected = node.take(post.pureHandover());
            var outcome = real.take(real.node(post.from()).self(), post.handover());
            assertEquals(expected.name(), outcome.name(), canonical(post.handover()));
            // Here no identifier is used twice, so that there is nothing to conflict.
            assertTrue(expected != DirectNode.Outcome.CONFLICT, canonical(post.handover()));
            accepted += expected == DirectNode.Outcome.ACCEPTED ? 1 : 0;
            known += expected == DirectNode.Outcome.KNOWN ? 1 : 0;
            return canonical(post.handover()) + " arrives: " + outcome;
        }
        post.pureSummaries().forEach(node::take);
        if (post.summaries() != null) {
            real.deliver(post.from(), post.summaries());
        }
        return "summaries of node " + post.from() + " arrive at node " + post.to();
    }

    // Backups and the log

    private void backup(int n) {
        if (putOut.contains(n)) {
            return;
        }
        var named = real.keepers(n).stream().filter(k -> !putOut.contains(k)).toList();
        var keepers = Set.copyOf(named);
        var image = pure.get(n).image(keepers);
        var answers = new TreeMap<Integer, Long>();
        for (var k : keepers) {
            assertTrue(pure.get(k).keep(image));
            answers.put(k, pure.get(k).run());
        }
        pending.put(n, new Pending(DirectNode.confirmation(image, answers), real.backup(n, named)));
    }

    private void confirm(int n) {
        var it = pending.remove(n);
        if (it == null) {
            return;
        }
        assertTrue(head.apply(it.pure()));
        log.add(it.pure());
        real.confirm(it.real());
    }

    /** How much the node owes and remembers, in entries. */
    private int kept(int n) {
        var sum = 0;
        for (int r = n * PER_NODE; r < (n + 1) * PER_NODE; r++) {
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
        while (read[n] < log.size() - lag) {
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

    private void compare(String when) {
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
            var image = node.view(r).orElseThrow();
            var records = real.records(host(r), region);

            var residents = new TreeMap<String, String>();
            image.entities().forEach((e, x) -> residents.put(id(e), (x.number() - 1) + " " + x.state()));
            var stored = new TreeMap<String, String>();
            actual.store(region)
                  .forEach((id, s) -> stored.put(id, actual.handovers().numberOf(region, id).orElse(-1) + " "
                                                     + s.content()));
            assertEquals(residents, stored, at + " residents");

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
                   .forEach(
                   (c, a) -> accepts.put(c.entityId() + "#" + c.number(), index(a.from()) + " " + a.slot()));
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
