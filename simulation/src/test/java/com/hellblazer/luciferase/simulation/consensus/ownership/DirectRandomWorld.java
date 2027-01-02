/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.IntStream;

/**
 * The node code of a direct world in random schedules: nodes that each read the log at their own pace, send what they owe,
 * make and keep backups by their {@link DirectBackups}, fetch them, report, start, ask for stops; and a network that
 * loses, doubles, delays and reorders. Nodes crash, are put out while they still act, and come back with nothing. All of it
 * in one thread, and the same seed gives the same run. It is what {@code DirectWorld} is for the pure logic, with no
 * oracle: what must hold is checked on the node code itself.
 */
final class DirectRandomWorld {

    /** Something that must never be. */
    @SuppressWarnings("serial")
    static final class Fault extends AssertionError {
        Fault(String message) {
            super(message);
        }
    }

    /** With messages cut this short, reports and summaries are split. */
    private static final int SHORT = 320;

    private record Post(int from, Backups.Send send) {
    }

    /** The last backup of the node from before the death. */
    private record Death(int node, long run, long tick) {
    }

    private final DirectHarness              h;
    private final Random                     random;
    private final int                        nodes;
    private final int                        regions;
    /** Whether a node may fail that has the last copy of a confirmed backup. */
    private final boolean                    losesAll;
    private final boolean                    operator;
    private final boolean[]                  up;
    private final long[]                     lastTick;
    private final List<Post>                 net       = new ArrayList<>();
    private final List<Post>                 backupNet = new ArrayList<>();
    private final Set<String>                alive     = new TreeSet<>();
    private final Set<String>                killed    = new HashSet<>();
    /** The entities that some confirmed backup had. */
    private final Set<String>                saved     = new TreeSet<>();
    private final Map<String, Death>         deaths    = new TreeMap<>();
    /** The deaths that a confirmed backup had. */
    private final Set<String>                dead      = new TreeSet<>();
    /** By region, the entities that were ever in it or on the way to it. */
    private final Map<Integer, Set<String>>  touched   = new TreeMap<>();
    private       int                        born;

    int crossings, takeovers, takeoversToSeveral, takenOverAgain, withoutBackup, ownRuns, returns, stops, restarts,
    excused, staleReports, behind, splitReports, started;

    DirectRandomWorld(int nodes, int perNode, long seed, boolean losesAll, boolean operator) {
        this.nodes = nodes;
        this.regions = nodes * perNode;
        this.losesAll = losesAll;
        this.operator = operator;
        this.random = new Random(seed);
        this.h = new DirectHarness(nodes, perNode, RegionHandovers.OWED_BYTES, SHORT);
        this.up = new boolean[nodes];
        this.lastTick = new long[nodes];
        java.util.Arrays.fill(up, true);
    }

    /** Every node has a confirmed backup, each region bears an entity, and there is a confirmed backup with it. */
    void populate() {
        backupAll();
        for (int r = 0; r < regions; r++) {
            bear(h.hostIndex(DirectHarness.region(r)), r);
        }
        backupAll();
    }

    /** Some nodes confirm a first backup. The others may fail before they do. */
    void beginWithSomeBackups() {
        for (int n = 0; n < nodes; n++) {
            if (random.nextInt(3) != 0) {
                backup(n);
                deliverBackups();
                confirm(n);
            }
        }
        readAll();
    }

    // A run.

    void run(int steps, int crashes, int comeBacks) {
        for (int i = 0; i < steps; i++) {
            var n = random.nextInt(nodes);
            switch (random.nextInt(20)) {
                case 0, 1, 2, 3, 4 -> cross(n);
                case 5 -> bearOrKill(n);
                case 6 -> backup(n);
                case 7, 8 -> {
                    for (int k = 0; k < 4 && !backupNet.isEmpty(); k++) {
                        deliverBackup(backupNet.remove(random.nextInt(backupNet.size())));
                    }
                }
                case 9 -> confirm(n);
                case 10, 11 -> {
                    for (int k = random.nextInt(4); k >= 0 && up[n]; k--) {
                        h.read(n);
                    }
                }
                case 12 -> send(n);
                case 13 -> {
                    restore(n, this::answers);
                    if (random.nextInt(3) != 0) {
                        ask(n);
                    } else {
                        stop(n);
                    }
                }
                case 14 -> start(n);
                case 15 -> {
                    if (crashes > 0 && up[n] && random.nextInt(8) == 0 && spared(n)) {
                        crashes--;
                        up[n] = false;
                    }
                }
                case 16 -> {
                    if (random.nextBoolean()) {
                        takeOver();
                    }
                    for (int d = 0; d < nodes; d++) {
                        if (!up[d] && random.nextInt(3) == 0) {
                            h.tryEvict(d);
                        }
                    }
                    // Put out while it still acts.
                    if (up[n] && random.nextInt(operator ? 4 : 12) == 0 && spared(n)) {
                        h.tryEvict(n);
                    }
                    if (comeBacks > 0 && random.nextInt(3) == 0) {
                        // One that is not there, or that the log has put out, which goes on acting for a while as a rule. With
                        // an operator longer: a copy that it has is one that a stopped region can start from.
                        var back = IntStream.range(0, nodes)
                                            .filter(d -> !up[d] || !isOpen(d) && random.nextInt(operator ? 40 : 4) == 0 && spared(d))
                                            .boxed()
                                            .toList();
                        if (!back.isEmpty()) {
                            comeBacks--;
                            comeBack(back.get(random.nextInt(back.size())));
                        }
                    }
                    if (operator && random.nextInt(3) == 0) {
                        operate();
                    }
                }
                default -> {
                    for (int k = 0; k < 4 && !net.isEmpty(); k++) {
                        var at = random.nextInt(net.size());
                        var post = random.nextInt(4) == 0 ? net.get(at) : net.remove(at);
                        if (random.nextInt(8) != 0) {
                            deliver(post);
                        }
                    }
                    while (net.size() > 300) {
                        net.remove(random.nextInt(net.size()));
                    }
                }
            }
            check();
        }
    }

    /** No more faults and no more news: everything that is on the way comes to its end. */
    void settle() {
        for (int round = 0; round < 8; round++) {
            for (int d = 0; d < nodes; d++) {
                if (!up[d] && isOpen(d) && !h.tryEvict(d)) {
                    comeBack(d);
                }
            }
            readAll();
            takeOver();
            readAll();
            for (int n = 0; n < nodes; n++) {
                restore(n, m -> up[m]);
                ask(n);
                stop(n);
            }
            readAll();
            if (operator) {
                operate();
                readAll();
            }
            for (int n = 0; n < nodes; n++) {
                restore(n, m -> up[m]);
                send(n);
            }
            deliverAll();
            for (int n = 0; n < nodes; n++) {
                start(n);
            }
            check();
            backupAll();
            for (int n = 0; n < nodes; n++) {
                send(n);
            }
            deliverAll();
            readAll();
            check();
        }
    }

    // One step of one node.

    private boolean isOpen(int n) {
        return h.head().ownership().isCurrent(h.node(n).self(), h.node(n).run());
    }

    /** Whether the node is there and knows of no end of its run. */
    private boolean acts(int n) {
        var node = h.node(n);
        return up[n] && node.maps().ownership().isCurrent(node.self(), node.run());
    }

    private List<Integer> running(int n) {
        var node = h.node(n);
        return !acts(n) ? List.of() : IntStream.range(0, regions)
                                                .filter(r -> node.handovers()
                                                                 .runs(DirectHarness.region(r), node.maps()))
                                                .boxed()
                                                .toList();
    }

    private void cross(int n) {
        var here = new ArrayList<Map.Entry<Integer, String>>();
        running(n).forEach(r -> h.node(n)
                                 .store(DirectHarness.region(r))
                                 .keySet()
                                 .forEach(id -> here.add(Map.entry(r, id))));
        if (here.isEmpty()) {
            return;
        }
        var one = here.get(random.nextInt(here.size()));
        var from = DirectHarness.region(one.getKey());
        var to = random.nextInt(regions);
        if (to != one.getKey() && h.mayHandOver(n, from, one.getValue(), DirectHarness.region(to)).isEmpty()) {
            h.handOver(n, from, one.getValue(), DirectHarness.region(to));
            crossings++;
            touched.computeIfAbsent(to, k -> new TreeSet<>()).add(one.getValue());
        }
    }

    private void bear(int n, int r) {
        var id = String.format("e%06d", born++);
        h.born(n, DirectHarness.region(r), id, "state of " + id);
        alive.add(id);
        touched.computeIfAbsent(r, k -> new TreeSet<>()).add(id);
    }

    private void bearOrKill(int n) {
        var running = running(n);
        if (running.isEmpty()) {
            return;
        }
        int r = running.get(random.nextInt(running.size()));
        var region = DirectHarness.region(r);
        var here = h.node(n).store(region).keySet();
        if (alive.size() < 3 * regions && random.nextInt(3) != 0) {
            bear(n, r);
        } else if (!here.isEmpty()) {
            var id = here.iterator().next();
            if (h.remove(n, region, id).removed()) {
                alive.remove(id);
                killed.add(id);
                if (isOpen(n)) {
                    deaths.put(id, new Death(n, h.node(n).run(), lastTick[n]));
                }
            }
        }
    }

    // Backups.

    private void backup(int n) {
        if (!acts(n)) {
            return;
        }
        var node = h.node(n);
        var view = IntStream.range(0, nodes).filter(m -> up[m] && isOpen(m)).mapToObj(m -> h.node(m).self()).toList();
        var backup = h.backup(n, List.of()).backup();
        lastTick[n] = backup.name().tick();
        node.backups().made(backup, node.maps(), view).forEach(s -> backupNet.add(new Post(n, s)));
    }

    private void deliverBackup(Post post) {
        var to = h.indexOf(post.send().target());
        if (!up[to]) {
            return;
        }
        var node = h.node(to);
        var from = h.node(post.from()).self();
        switch (DirectHarness.wire(post.send().message())) {
            case Backup backup -> node.backups()
                                      .keep(from, backup, node.run(), node.maps())
                                      .forEach(s -> backupNet.add(new Post(to, s)));
            case BackupKept kept -> node.backups().kept(from, kept, node.maps());
            default -> throw new Fault("not of a backup: " + post.send().message());
        }
    }

    private void deliverBackups() {
        while (!backupNet.isEmpty()) {
            deliverBackup(backupNet.removeFirst());
        }
    }

    /**
     * Where no copy may be lost, a confirmation is submitted only while its keepers still have the backup: the log can't
     * know that one has failed since it answered.
     */
    private void confirm(int n) {
        if (!up[n]) {
            return;
        }
        var node = h.node(n);
        var confirmed = node.backups().confirmed(node.run());
        if (confirmed.name() == null || !losesAll && !confirmed.keepers()
                                                                .runs()
                                                                .entrySet()
                                                                .stream()
                                                                .allMatch(k -> {
                                                                    var at = h.indexOf(k.getKey());
                                                                    return up[at] && h.node(at).run() == k.getValue();
                                                                })) {
            return;
        }
        h.submitConfirmation(n).ifPresent(backup -> note(n, backup));
    }

    /** What the confirmed backup has may not get lost, nor come back if it is dead there. */
    private void note(int n, Backup backup) {
        var name = new BaseName(h.node(n).self(), backup.run(), backup.name());
        for (var region : backup.regions()) {
            if (h.head().base(region.region()).filter(b -> b.backup().equals(name)).isPresent()) {
                region.entities().forEach(e -> saved.add(e.entityId()));
                region.handovers().owed().forEach((crossing, owed) -> {
                    if (!owed.dead()) {
                        saved.add(crossing.entityId());
                    }
                });
            }
        }
        deaths.forEach((id, before) -> {
            if (before.node() == n && before.run() == backup.run() && backup.name().tick() > before.tick()) {
                dead.add(id);
            }
        });
    }

    private void backupAll() {
        for (int n = 0; n < nodes; n++) {
            backup(n);
            deliverBackups();
            confirm(n);
            readAll();
        }
    }

    // Messages.

    private void send(int n) {
        if (!up[n]) {
            return;
        }
        var node = h.node(n);
        node.handovers().handovers(node.maps()).forEach(s -> net.add(new Post(n, s)));
        node.handovers().summaries(node.maps()).forEach(s -> net.add(new Post(n, s)));
        for (var send : h.reports(n)) {
            if (((Reports) send.message()).reports().stream().anyMatch(r -> r.parts() > 1)) {
                splitReports++;
            }
            net.add(new Post(n, send));
        }
    }

    private long epoch(OwnershipMaps maps, java.util.UUID region) {
        return maps.placement().hosting(region).orElseThrow().epoch();
    }

    private void deliver(Post post) {
        var to = h.indexOf(post.send().target());
        if (!up[to]) {
            return;
        }
        var node = h.node(to);
        switch (DirectHarness.wire(post.send().message())) {
            case Handovers handovers -> handovers.handovers().forEach(handover -> {
                behind += epoch(node.maps(), handover.from()) < epoch(h.head(), handover.from()) ? 1 : 0;
                var outcome = h.take(to, h.node(post.from()).self(), handover);
                if (outcome == RegionHandovers.Outcome.CONFLICT) {
                    throw new Fault("a conflict over " + handover.crossing() + " on node " + to);
                }
            });
            case Reports reports -> {
                reports.reports()
                       .forEach(r -> staleReports += r.epoch() < epoch(h.head(), r.to()) ? 1 : 0);
                h.deliver(post.from(), post.send());
            }
            default -> h.deliver(post.from(), post.send());
        }
    }

    private void deliverAll() {
        while (!net.isEmpty() || !backupNet.isEmpty()) {
            deliverBackups();
            if (!net.isEmpty()) {
                deliver(net.removeFirst());
            }
        }
    }

    // Takeovers, restores, stops.

    private void readAll() {
        for (int n = 0; n < nodes; n++) {
            while (up[n] && h.read(n)) {
                // to the end
            }
        }
    }

    private java.util.Optional<Backup> copy(int n, BaseName name) {
        var node = h.node(n);
        return node.backups()
                   .kept(name.node(), name.run(), name.name().tick())
                   .or(() -> node.states().fetched(name));
    }

    private boolean has(int n, BaseName name) {
        return copy(n, name).isPresent();
    }

    /**
     * Whether two nodes would be there to call it silent and keep backups, and each region would still have its confirmed
     * one somewhere, if this node failed.
     */
    private boolean spared(int n) {
        var others = IntStream.range(0, nodes).filter(m -> m != n && up[m] && isOpen(m)).boxed().toList();
        if (others.size() < 2) {
            return false;
        }
        return losesAll || IntStream.range(0, regions)
                                    .mapToObj(r -> h.head().base(DirectHarness.region(r)))
                                    .flatMap(java.util.Optional::stream)
                                    .allMatch(base -> others.stream().anyMatch(m -> has(m, base.backup())));
    }

    /** A node starts again with nothing, and reads the log up to its return. */
    private void comeBack(int n) {
        h.restart(n);
        up[n] = true;
        h.readAllBut(n, 0);
        returns++;
    }

    /** The regions of each run that is over go to nodes that are there, each to one drawn at random. */
    private void takeOver() {
        var head = h.head();
        var due = new java.util.LinkedHashMap<Map.Entry<Integer, Long>, List<Integer>>();
        for (int r = 0; r < regions; r++) {
            var region = DirectHarness.region(r);
            var hosting = head.placement().hosting(region).orElseThrow();
            var run = hosting.run().run();
            var host = h.hostIndex(region);
            if (!hosting.isStopped() && run.isPresent()
                && !head.ownership().isCurrent(h.node(host).self(), run.getAsLong())) {
                due.computeIfAbsent(Map.entry(host, run.getAsLong()), k -> new ArrayList<>()).add(r);
            }
        }
        var open = IntStream.range(0, nodes).filter(m -> up[m] && isOpen(m)).boxed().toList();
        if (open.isEmpty()) {
            return;
        }
        due.forEach((over, lost) -> {
            var to = new TreeMap<Integer, Integer>();
            for (var r : lost) {
                var region = DirectHarness.region(r);
                to.put(r, open.get(random.nextInt(open.size())));
                var wait = head.placement().hosting(region).orElseThrow().awaited();
                if (head.base(region).isEmpty()) {
                    withoutBackup++;
                } else if (wait != null) {
                    takenOverAgain++;
                }
            }
            takeovers++;
            takeoversToSeveral += Set.copyOf(to.values()).size() > 1 ? 1 : 0;
            ownRuns += to.containsValue(over.getKey()) ? 1 : 0;
            h.submitTakeover(over.getKey(), over.getValue(), to);
        });
    }

    /**
     * Whether the node is asked for a backup and answers. Where an operator can put things right, one that the log has
     * put out answers only now and then, so that a stopped region can have a copy somewhere. Elsewhere all do.
     */
    private boolean answers(int n) {
        return up[n] && (!operator || isOpen(n) || random.nextInt(8) == 0);
    }

    /** The node gets the backups that it wants from whoever answers and has them. */
    private void restore(int n, java.util.function.IntPredicate answering) {
        if (!acts(n)) {
            return;
        }
        var node = h.node(n);
        for (var name : node.recovery().wanted(node.maps(), node.run()).keySet()) {
            var from = new ArrayList<>(IntStream.range(0, nodes).filter(answering).boxed().toList());
            Collections.shuffle(from, random);
            // Whoever has it answers with it, whether it keeps it for the other or has fetched it for a region of its own.
            for (var m : from) {
                var copy = copy(m, name);
                if (node.states().fetched(name).isEmpty() && copy.isPresent()) {
                    node.states().receive((Backup) DirectHarness.wire(copy.get()));
                }
            }
        }
        h.restore(n);
    }

    /** Those whose run is open and who have no copy say so. */
    private void ask(int n) {
        if (!acts(n)) {
            return;
        }
        var node = h.node(n);
        for (var name : node.recovery().wanted(node.maps(), node.run()).keySet()) {
            for (int m = 0; m < nodes; m++) {
                if (m != n && up[m] && isOpen(m) && !has(m, name)) {
                    node.recovery().hasNoCopy(name, h.node(m).self(), h.node(m).run());
                }
            }
        }
    }

    private void stop(int n) {
        if (!acts(n)) {
            return;
        }
        var node = h.node(n);
        for (int r = 0; r < regions; r++) {
            var asked = node.recovery()
                            .askToStop(DirectHarness.region(r), node.maps(), node.run(), name -> has(n, name));
            if (asked.isPresent() && h.submit(n, asked.get()).regionsSkipped().isEmpty()) {
                stops++;
            }
        }
    }

    /** An operator starts a stopped region again if somebody has the backup. */
    private void operate() {
        var head = h.head();
        var open = IntStream.range(0, nodes).filter(m -> up[m] && isOpen(m)).boxed().toList();
        for (int r = 0; r < regions && !open.isEmpty(); r++) {
            var region = DirectHarness.region(r);
            var hosting = head.placement().hosting(region).orElseThrow();
            if (!hosting.isStopped()) {
                continue;
            }
            var base = head.base(region).orElseThrow().backup();
            if (IntStream.range(0, nodes).anyMatch(m -> up[m] && has(m, base))) {
                var target = open.get(random.nextInt(open.size()));
                var result = h.submit(target, new RegionRestart(region, hosting.epoch(), base, h.node(target).self()));
                restarts += result.regionsSkipped().isEmpty() ? 1 : 0;
            }
        }
    }

    private void start(int n) {
        if (!acts(n)) {
            return;
        }
        var node = h.node(n);
        for (int r = 0; r < regions; r++) {
            var region = DirectHarness.region(r);
            if (h.mayStart(n, region)) {
                // What the node had of the region before is gone.
                node.store(region).clear();
                if (!h.tryStart(n, region)) {
                    throw new Fault("region " + r + " can't start: " + node.handovers().faults());
                }
                started++;
                excused += anyStopped() ? 1 : 0;
            }
        }
    }

    private boolean anyStopped() {
        return IntStream.range(0, regions)
                        .anyMatch(r -> h.head().placement().hosting(DirectHarness.region(r)).orElseThrow().isStopped());
    }

    // What has to hold.

    /**
     * At no time does an entity run twice, and it always has its own state. A death that a confirmed backup had stays one.
     * A keeper that is in the run that the log names has the confirmed backup. Nothing is a contradiction.
     */
    void check() {
        var where = new HashMap<String, String>();
        for (int n = 0; n < nodes; n++) {
            if (!up[n]) {
                continue;
            }
            var node = h.node(n);
            if (!node.handovers().faults().isEmpty()) {
                throw new Fault("node " + n + " has " + node.handovers().faults());
            }
            // One whose run is over runs nothing, whatever it has read: that is the task of its lease.
            if (!isOpen(n)) {
                continue;
            }
            for (int r = 0; r < regions; r++) {
                var region = DirectHarness.region(r);
                if (!node.handovers().runs(region, node.maps())) {
                    continue;
                }
                var place = "region " + r + " on node " + n;
                node.store(region).forEach((id, state) -> {
                    var other = where.put(id, place);
                    if (other != null) {
                        throw new Fault(id + " runs in " + other + " and in " + place);
                    }
                    if (!("state of " + id).equals(state.content())) {
                        throw new Fault(id + " has the state " + state.content());
                    }
                    if (dead.contains(id)) {
                        throw new Fault(id + " runs after its death, in " + place);
                    }
                });
            }
        }
        for (int r = 0; r < regions; r++) {
            var region = DirectHarness.region(r);
            var base = h.head().base(region).orElse(null);
            if (base == null || h.head().placement().hosting(region).orElseThrow().isStopped()) {
                continue;
            }
            base.keepers().runs().forEach((keeper, run) -> {
                var at = h.indexOf(keeper);
                if (up[at] && isOpen(at) && h.node(at).run() == run && !has(at, base.backup())) {
                    throw new Fault("the log counts on node " + at + " for " + base.backup() + " of a region");
                }
            });
        }
    }

    /**
     * In the end every region runs, and every entity that a confirmed backup had, unless it was killed. Nothing is owed or
     * remembered for ever. All of that but the deaths holds only as far as no region was stopped: what was once in a
     * stopped region, or in one that waits for its report, may be lost.
     */
    void checkSettled() {
        check();
        var running = new HashSet<String>();
        var mayBeLost = new HashSet<String>();
        var whole = !anyStopped();
        for (int r = 0; r < regions; r++) {
            var region = DirectHarness.region(r);
            var n = h.hostIndex(region);
            var node = h.node(n);
            if (h.head().placement().hosting(region).orElseThrow().isStopped() || !up[n] || !isOpen(n)
                || !node.handovers().runs(region, node.maps())) {
                if (whole) {
                    throw new Fault("region " + r + " does not run on node " + n + ": "
                                    + h.head().placement().hosting(region).orElseThrow() + ", up " + up[n]);
                }
                mayBeLost.addAll(touched.getOrDefault(r, Set.of()));
                continue;
            }
            running.addAll(node.store(region).keySet());
            var records = h.records(n, region);
            if (whole && (!records.accepted().isEmpty() || !records.owed().isEmpty())) {
                throw new Fault("region " + r + " still owes " + records.owed() + " and remembers " + records.accepted());
            }
        }
        for (var id : saved) {
            if (!running.contains(id) && !killed.contains(id) && !mayBeLost.contains(id)) {
                throw new Fault(id + " is lost");
            }
        }
    }

    /** The node's digest, for a test that names one. */
    Digest self(int n) {
        return h.node(n).self();
    }
}
