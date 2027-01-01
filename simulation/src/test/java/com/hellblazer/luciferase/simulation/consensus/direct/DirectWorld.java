/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.DirectNode.Rule;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.ComeBack;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Confirm;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.PutOut;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.StartAgain;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Stop;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.TakeOver;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Handover;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Report;
import com.hellblazer.luciferase.simulation.consensus.direct.Message.Summary;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Nodes, a log that each reads at its own pace, and a network that loses, doubles, delays and reorders messages. All of it
 * in one thread. The same seed gives the same run.
 * <p>
 * Nodes crash, and may come back with nothing. What a keeper said before stays said. Or the log puts nodes out while they still
 * act: these read the log late, and send and accept until they do. That such a node has stopped its entities before others
 * start them is the task of its lease, which isn't here. So {@link #check} leaves out what a node does after the log has ended
 * its run.
 *
 * @author hal.hildebrand
 */
final class DirectWorld {

    /** Something that must never be. */
    @SuppressWarnings("serial")
    static final class Fault extends AssertionError {
        Fault(String message) {
            super(message);
        }
    }

    private record Post(int node, Message<String> message) {
    }

    /** A backup on the way to a keeper, or with it. */
    private static final class Offered {
        private final NodeImage<String> image;
        /** Who has said so, and in which run. */
        private final Map<Integer, Long> has = new TreeMap<>();
        private       boolean           submitted;

        private Offered(NodeImage<String> image) {
            this.image = image;
        }
    }

    static final UUID WORLD = new UUID(7, 7);

    final  Map<Integer, DirectNode<String>> nodes   = new TreeMap<>();
    final  Directory                        head;
    private final int                       keep;
    private final Set<Rule>                 leftOut;
    private final Random                    random;
    private final Map<Integer, Integer>     hosts;
    private final Set<Integer>              all;
    private final List<LogEntry>            log     = new ArrayList<>();
    private final Map<Integer, Integer>     read    = new HashMap<>();
    private final List<Post>                net     = new ArrayList<>();
    private final Map<Integer, Offered>     offered = new HashMap<>();
    /** Entries that were submitted and that the log does not have yet. */
    private final List<LogEntry>            late    = new ArrayList<>();
    private final Set<EntityKey>            first   = new TreeSet<>();
    private final Set<EntityKey>            killed  = new HashSet<>();
    private final Set<Integer>              out     = new TreeSet<>();
    /** All backups that were ever made. */
    private final Map<ImageName, NodeImage<String>> made = new HashMap<>();
    /** The entities that some confirmed backup had. */
    private final Set<EntityKey>            saved   = new TreeSet<>();
    /** The last backup of the node from before each death. */
    private final Map<EntityKey, ImageName> deaths  = new TreeMap<>();
    /** The deaths that a confirmed backup had. */
    private final Set<EntityKey>            dead    = new TreeSet<>();
    /** By region, the entities that were ever in it or on the way to it. */
    private final Map<Integer, Set<EntityKey>> touched = new TreeMap<>();
    /** Whether a node may fail that has the last copy of a confirmed backup. */
    private final boolean                   losesAll;
    /** Whether an operator starts stopped regions again. */
    private final boolean                   operator;
    int crossings;
    int takeovers;
    int cutOff;
    int deadSent;
    int stops;
    /** Requests for a stop that the log refused when they came for the first time. */
    int stopsRefused;
    /** Stops of a region of whose backup a node has a copy after all. */
    int stopsWithACopy;
    /** Stopped regions that an operator started again. */
    int startedAgain;
    /** Regions that were taken over before they had a confirmed backup. */
    int withoutBackup;
    int returns;
    /** Returns of a node that was taken over but not put out. */
    int returnsWithoutPutOut;
    /** Returns of a node whose regions nobody had taken over. */
    int returnsWithRegions;
    /** Takeovers of what an earlier run had, in which its own node got some of it. */
    int ownRuns;
    /** Nodes that the log put out some time before it gave their regions to others. */
    int putOutFirst;
    /** Returns while a region was stopped. */
    int returnsBesideStopped;
    /** Confirmations that the log refused although all keepers had answered. */
    int refused;
    /** Those that it refused only because a keeper has begun another run since it answered. */
    int refusedForAKeepersRun;
    /** Those that came for the first time only once their own node had begun another run. */
    int refusedForTheOwnersRun;
    /** Regions that ran again after a takeover while another one was stopped. */
    int excused;

    DirectWorld(int nodeCount, int regionsPerNode, int keep, long seed, Set<Rule> leftOut) {
        this(nodeCount, regionsPerNode, keep, seed, leftOut, false);
    }

    DirectWorld(int nodeCount, int regionsPerNode, int keep, long seed, Set<Rule> leftOut, boolean losesAll) {
        this(nodeCount, regionsPerNode, keep, seed, leftOut, losesAll, false);
    }

    DirectWorld(int nodeCount, int regionsPerNode, int keep, long seed, Set<Rule> leftOut, boolean losesAll, boolean operator) {
        this.losesAll = losesAll;
        this.operator = operator;
        this.keep = keep;
        this.leftOut = leftOut;
        this.random = new Random(seed);
        hosts = new TreeMap<>();
        all = new TreeSet<>();
        for (int n = 0; n < nodeCount; n++) {
            all.add(n);
            for (int r = 0; r < regionsPerNode; r++) {
                hosts.put(n * regionsPerNode + r, n);
            }
        }
        head = new Directory(WORLD, keep, all, hosts);
        for (var n : all) {
            nodes.put(n, new DirectNode<>(n, new Directory(WORLD, keep, all, hosts), leftOut));
            read.put(n, 0);
        }
    }

    /** Some nodes confirm a first backup, with nothing in it. The others may fail before they do. */
    void beginWithSomeBackups() {
        for (var n : List.copyOf(nodes.keySet())) {
            if (random.nextInt(3) != 0) {
                backup(n);
                deliverBackup(n);
                confirm(n);
            }
        }
    }

    /** Each node has a confirmed backup without entities, then each region bears its first, and then there is one with them. */
    void populate(int perRegion) {
        backupAll();
        hosts.forEach((region, host) -> {
            var node = nodes.get(host);
            for (int i = 0; i < perRegion; i++) {
                var entity = node.expect(region);
                bear(node, region, entity);
                first.add(entity);
            }
        });
        backupAll();
    }

    /** Every node makes a backup that is confirmed at once, and everybody reads the log. */
    void backupAll() {
        for (var n : List.copyOf(nodes.keySet())) {
            backup(n);
            deliverBackup(n);
            confirm(n);
        }
        readAll();
    }

    // One step of one node

    void backup(int n) {
        var node = nodes.get(n);
        var others = new ArrayList<>(nodes.keySet());
        others.remove((Object) n);
        others.removeAll(out);
        Collections.shuffle(others, random);
        for (int size = Math.min(keep, others.size()); size > 0; size--) {
            var keepers = Set.copyOf(others.subList(0, size));
            if (node.mayName(keepers)) {
                backup(n, keepers);
                return;
            }
        }
    }

    void backup(int n, Set<Integer> keepers) {
        offered.put(n, new Offered(image(n, keepers)));
    }

    /** A backup that nobody has got yet. */
    NodeImage<String> image(int n, Set<Integer> keepers) {
        var image = nodes.get(n).image(keepers);
        made.put(image.name(), image);
        return image;
    }

    void deliverBackup(int n) {
        var o = offered.get(n);
        if (o != null) {
            new TreeSet<>(o.image.keepers()).forEach(k -> deliverBackup(o, k));
        }
    }

    private void deliverBackup(Offered o, int keeper) {
        var node = nodes.get(keeper);
        if (node != null && node.keep(o.image)) {
            o.has.put(keeper, node.run());
        }
    }

    void confirm(int n) {
        confirmation(n).ifPresent(this::submit);
    }

    /** The entry for the last backup of the node, once, if all keepers have answered. */
    private Optional<Confirm> confirmation(int n) {
        var o = offered.get(n);
        if (o != null && !o.submitted && o.has.keySet().equals(o.image.keepers())) {
            o.submitted = true;
            var answers = new TreeMap<>(o.has);
            if (leftOut.contains(Rule.NAMES_THE_RUN_THAT_ANSWERED)) {
                answers.replaceAll((keeper, run) -> head.run(keeper));
            }
            return Optional.of(DirectNode.confirmation(o.image, answers));
        }
        return Optional.empty();
    }

    /** False if the log refuses it. */
    boolean submit(LogEntry entry) {
        var bare = head.regions().stream().filter(region -> head.base(region) == null).toList();
        var taken = head.apply(entry);
        if (taken) {
            switch (entry) {
                case Confirm c -> note(c);
                case PutOut p -> out.add(p.node());
                case ComeBack b -> {
                    out.remove(b.node());
                    returns++;
                }
                case Stop s -> {
                    stops++;
                    stopsWithACopy += nodes.values().stream().anyMatch(o -> o.kept(s.base()).isPresent()) ? 1 : 0;
                }
                case StartAgain s -> startedAgain++;
                case TakeOver t -> {
                    takeovers++;
                    withoutBackup += (int) t.hosts().keySet().stream().filter(bare::contains).count();
                }
            }
        } else if (entry instanceof Stop s) {
            stopsRefused += log.contains(s) ? 0 : 1;
        } else if (entry instanceof Confirm c) {
            refused++;
            if (c.image().run() < head.run(c.image().node()) && !log.contains(c)) {
                refusedForTheOwnersRun++;
            }
            var present = new TreeMap<>(c.keepers());
            present.replaceAll((keeper, run) -> head.run(keeper));
            if (!log.contains(c) && !head.covers(new Confirm(c.image(), present, c.epochs())).isEmpty()) {
                refusedForAKeepersRun++;
            }
        }
        log.add(entry);
        return taken;
    }

    /** What the confirmed backup has may not get lost, nor come back if it is dead there. */
    private void note(Confirm c) {
        made.get(c.image()).regions().forEach((region, r) -> {
            if (head.base(region) != null && head.base(region).image().equals(c.image())) {
                saved.addAll(r.entities().keySet());
                r.owed().forEach((crossing, owed) -> {
                    if (!owed.dead()) {
                        saved.add(crossing.entity());
                    }
                });
            }
        });
        deaths.forEach((entity, before) -> {
            if (before.node() == c.image().node() && before.run() == c.image().run() && c.image().number() > before.number()) {
                dead.add(entity);
            }
        });
    }

    boolean read(int n) {
        var at = read.get(n);
        if (at == log.size()) {
            return false;
        }
        nodes.get(n).apply(log.get(at));
        read.put(n, at + 1);
        return true;
    }

    void readAll() {
        for (var n : nodes.keySet()) {
            while (read(n)) {
                // to the end
            }
        }
    }

    void crash(int n) {
        nodes.remove(n);
        offered.remove(n);
    }

    /** A node that has failed starts again with nothing. What it had, others or itself take over later. It has read the log up to its return. */
    void comeBack(int n) {
        var putOut = out.contains(n);
        if (!submit(new ComeBack(n, head.run(n) + 1))) {
            throw new IllegalStateException("node " + n + " may not come back yet");
        }
        returnsWithoutPutOut += putOut ? 0 : 1;
        returnsWithRegions += head.runsToTakeOver(n).isEmpty() ? 0 : 1;
        returnsBesideStopped += head.stopped().isEmpty() ? 0 : 1;
        var directory = new Directory(WORLD, keep, all, hosts);
        log.forEach(directory::apply);
        nodes.put(n, new DirectNode<>(n, directory, leftOut));
        read.put(n, log.size());
    }

    /** The regions of a dead node go to nodes drawn at random. */
    void takeOver(int dead) {
        takeOver(dead, true);
    }

    /** @param putOut whether the entry that puts it out follows at once */
    private void takeOver(int dead, boolean putOut) {
        var others = nodes.keySet().stream().filter(n -> n != dead && !out.contains(n)).toList();
        if (others.isEmpty()) {
            return;
        }
        var to = new TreeMap<Integer, Integer>();
        head.regionsOf(dead).forEach(region -> to.put(region, others.get(random.nextInt(others.size()))));
        takeOver(dead, to, putOut);
    }

    /** The log puts the node out, and its regions go to others at once or some time later. */
    private void putOutOrTakeOver(int dead) {
        if (!head.regionsOf(dead).isEmpty() && random.nextBoolean()) {
            putOutFirst++;
            submit(new PutOut(dead, head.run(dead)));
        } else {
            takeOver(dead);
        }
    }

    /** What a node had before it came back goes to nodes drawn at random, or to itself. */
    private void takeOverEarlierRuns(boolean allOfThem) {
        for (var node : all) {
            for (var run : head.runsToTakeOver(node)) {
                var hosts = nodes.keySet().stream().filter(head::open).toList();
                if (hosts.isEmpty() || !allOfThem && random.nextInt(4) != 0) {
                    continue;
                }
                var itself = hosts.contains(node) && random.nextBoolean();
                var to = new TreeMap<Integer, Integer>();
                head.regionsOf(node, run).forEach(region -> to.put(region, itself ? node : hosts.get(random.nextInt(hosts.size()))));
                ownRuns += to.containsValue(node) ? 1 : 0;
                submit(new TakeOver(node, run, to));
            }
        }
    }

    /** The regions whose host was put out and that nobody has taken over yet. */
    private void takeOverLate(boolean allOfThem) {
        for (var dead : all) {
            if (out.contains(dead) && !head.regionsOf(dead).isEmpty() && (allOfThem || random.nextInt(4) == 0)) {
                takeOver(dead);
            }
        }
    }

    void takeOver(int dead, Map<Integer, Integer> to) {
        takeOver(dead, to, true);
    }

    private void takeOver(int dead, Map<Integer, Integer> to, boolean putOut) {
        if (!to.isEmpty()) {
            submit(new TakeOver(dead, head.run(dead), to));
        }
        if (putOut) {
            submit(new PutOut(dead, head.run(dead)));
        }
    }

    /**
     * Whether two nodes would be left if this one failed, without which there are no backups, and each region would still have its
     * confirmed one somewhere.
     */
    private boolean spared(int n) {
        if (nodes.keySet().stream().filter(o -> o != n && !out.contains(o)).count() < 2) {
            return false;
        }
        var others = nodes.values().stream().filter(o -> o != nodes.get(n)).toList();
        return losesAll || head.regions().stream().filter(region -> head.base(region) != null).allMatch(region -> others.stream().anyMatch(o -> keeps(o, region)));
    }

    private boolean keeps(DirectNode<String> node, int region) {
        return head.base(region) != null && node.kept(head.base(region).image()).isPresent();
    }

    /** The node asks everybody else for the backups that it wants. Those whose run is open say that they have no copy. */
    void ask(int n) {
        var node = nodes.get(n);
        for (var image : node.wanted().keySet()) {
            nodes.forEach((o, other) -> {
                if (o != n && head.open(o) && other.kept(image).isEmpty()) {
                    node.hasNoCopy(image, o, other.run());
                }
            });
        }
    }

    /** The entries by which the node asks for a stop of its regions whose backup is lost. */
    List<Stop> stopping(int n) {
        return head.regions().stream().map(nodes.get(n)::askToStop).flatMap(Optional::stream).toList();
    }

    /** Every node has read the log, looked for its backups and asked everybody. What is lost is stopped. */
    void stopLost() {
        readAll();
        for (var n : nodes.keySet()) {
            restore(n);
            ask(n);
            stopping(n).forEach(this::submit);
        }
        readAll();
    }

    /** The entry by which an operator starts the region again, if it is stopped, on this node. */
    StartAgain startingAgain(int region, int host) {
        return new StartAgain(region, head.epoch(region), head.base(region).image(), host);
    }

    /** An operator starts a stopped region if somebody has the backup. */
    private void operate(boolean mayBeLate) {
        for (var region : head.stopped()) {
            var hosts = nodes.keySet().stream().filter(head::open).toList();
            if (nodes.values().stream().anyMatch(o -> keeps(o, region)) && !hosts.isEmpty()) {
                var entry = startingAgain(region, hosts.get(random.nextInt(hosts.size())));
                if (mayBeLate && random.nextBoolean()) {
                    late.add(entry);
                } else {
                    submit(entry);
                }
            }
        }
    }

    void restore(int n) {
        restore(n, nodes.keySet());
    }

    private void restore(int n, Set<Integer> from) {
        var node = nodes.get(n);
        node.wanted().forEach((name, keepers) -> from.forEach(other -> nodes.get(other).kept(name).ifPresent(node::restore)));
    }

    /** Where an operator can put things right, a node that was put out answers only now and then. Elsewhere all do. */
    private Set<Integer> thoseWhoAnswer() {
        var those = new TreeSet<>(nodes.keySet());
        those.removeIf(n -> operator && !head.open(n) && random.nextInt(6) != 0);
        return those;
    }

    void startAll(int n) {
        for (var region : head.regions()) {
            if (nodes.get(n).mayStart(region)) {
                nodes.get(n).start(region).ifPresent(c -> {
                    throw new Fault("region " + region + " can't start: " + c);
                });
                if (!head.stopped().isEmpty()) {
                    excused++;
                }
            }
        }
    }

    void send(int n) {
        var node = nodes.get(n);
        node.owed().forEach(this::post);
        node.summaries().forEach(this::post);
        node.reports().forEach(this::post);
    }

    /** To whoever has the region by the log as it stands. */
    void post(Message<String> message) {
        if (message instanceof Handover<String> h && h.dead()) {
            deadSent++;
        }
        net.add(new Post(head.host(message.to()), message));
    }

    void deliver(int node, Message<String> message) {
        var to = nodes.get(node);
        if (to == null) {
            return;
        }
        switch (message) {
            case Handover<String> h -> {
                var outcome = to.take(h);
                if (outcome == DirectNode.Outcome.ACCEPTED || outcome == DirectNode.Outcome.KNOWN) {
                    var from = nodes.get(head.host(h.from()));
                    if (from != null) {
                        from.received(h);
                    }
                }
            }
            case Summary<String> s -> to.take(s);
            case Report<String> r -> to.take(r);
        }
    }

    // A run

    /** {@code steps} at random, with at most {@code crashes} nodes that fail, and others that are put out but still act. */
    void run(int steps, int crashes) {
        run(steps, crashes, 0);
    }

    /** The same, and nodes that failed or were put out come back, at most {@code comeBacks} times. */
    void run(int steps, int crashes, int comeBacks) {
        var returning = comeBacks > 0;
        for (int i = 0; i < steps; i++) {
            var alive = List.copyOf(nodes.keySet());
            var n = alive.get(random.nextInt(alive.size()));
            switch (random.nextInt(20)) {
                case 0, 1, 2, 3, 4 -> crossOne(n);
                case 5 -> bearOrKill(n);
                case 6 -> backup(n);
                case 7, 8 -> {
                    var o = offered.get(n);
                    if (o != null) {
                        new TreeSet<>(o.image.keepers()).stream().filter(k -> random.nextBoolean()).forEach(k -> deliverBackup(o, k));
                    }
                }
                case 9 -> {
                    // Late only where the last copy may be lost: the log can't know that a keeper has failed since it answered.
                    if (returning && losesAll && random.nextInt(4) == 0) {
                        confirmation(n).ifPresent(late::add);
                    } else {
                        confirm(n);
                    }
                }
                case 10, 11 -> read(n);
                case 12 -> send(n);
                case 13 -> {
                    restore(n, thoseWhoAnswer());
                    if (random.nextInt(3) != 0) {
                        ask(n);
                    } else {
                        for (var stop : stopping(n)) {
                            // At once, late, or both.
                            var when = random.nextInt(3);
                            if (when != 0) {
                                late.add(stop);
                            }
                            if (when != 1) {
                                submit(stop);
                            }
                        }
                        if (operator && random.nextBoolean()) {
                            restore(n); // now all answer
                        }
                    }
                }
                case 14 -> startAll(n);
                case 15 -> {
                    if (crashes > 0 && random.nextInt(12) == 0 && spared(n)) {
                        crashes--;
                        crash(n);
                    }
                }
                case 16 -> {
                    takeOverLate(false);
                    takeOverEarlierRuns(false);
                    if (comeBacks > 0 && random.nextInt(3) == 0) {
                        // It comes back at once, before or after its regions are taken over.
                        var back = all.stream().filter(d -> !nodes.containsKey(d)).findFirst();
                        if (back.isPresent()) {
                            comeBacks--;
                            comeBack(back.get());
                        }
                    }
                    if (random.nextInt(operator ? 3 : 15) == 0 && !out.contains(n) && nodes.keySet().stream().filter(o -> !out.contains(o)).count() > 2) {
                        cutOff++;
                        putOutOrTakeOver(n);
                    }
                    all.stream().filter(d -> !nodes.containsKey(d) && !out.contains(d)).findFirst()
                       .ifPresent(d -> {
                           if (returning && random.nextBoolean()) {
                               takeOver(d, false);
                           } else {
                               putOutOrTakeOver(d);
                           }
                       });
                    if (operator && random.nextInt(4) == 0) {
                        operate(true);
                    }
                    if ((returns > 0 || operator) && !log.isEmpty() && random.nextInt(4) == 0) {
                        // Somebody submits an entry a second time, or late.
                        submit(log.get(random.nextInt(log.size())));
                    }
                    if (!late.isEmpty() && random.nextInt(4) == 0) {
                        submit(late.remove(random.nextInt(late.size())));
                    }
                    if (comeBacks > 0 && random.nextInt(4) == 0) {
                        var back = all.stream()
                                      .filter(d -> head.regionsOf(d).isEmpty()
                                                   && (!nodes.containsKey(d) || out.contains(d) && spared(d)))
                                      .findFirst();
                        if (back.isPresent()) {
                            comeBacks--;
                            crash(back.get());
                            comeBack(back.get());
                        }
                    }
                }
                default -> {
                    for (int k = 0; k < 4 && !net.isEmpty(); k++) {
                        var at = random.nextInt(net.size());
                        var post = random.nextInt(4) == 0 ? net.get(at) : net.remove(at);
                        if (random.nextInt(8) != 0) {
                            deliver(post.node, post.message);
                        }
                    }
                    while (net.size() > 400) {
                        net.remove(random.nextInt(net.size()));
                    }
                }
            }
            check();
        }
    }

    private void crossOne(int n) {
        var node = nodes.get(n);
        var here = new ArrayList<Map.Entry<Integer, EntityKey>>();
        head.regions().forEach(region -> node.entities(region).keySet().forEach(e -> here.add(Map.entry(region, e))));
        if (here.isEmpty()) {
            return;
        }
        var one = here.get(random.nextInt(here.size()));
        var to = random.nextInt(head.regions().size());
        if (node.mayHandOver(one.getKey(), one.getValue(), to)) {
            var h = node.handOver(one.getKey(), one.getValue(), to);
            crossings++;
            touched.computeIfAbsent(to, k -> new TreeSet<>()).add(one.getValue());
            post(h);
        }
    }

    private void bear(DirectNode<String> node, int region, EntityKey entity) {
        node.bear(region, entity, "state of " + entity);
        touched.computeIfAbsent(region, k -> new TreeSet<>()).add(entity);
    }

    private void bearOrKill(int n) {
        var node = nodes.get(n);
        for (var region : head.regions()) {
            if (!node.runs(region) || random.nextInt(3) != 0) {
                continue;
            }
            var expected = node.expected(region);
            if (!expected.isEmpty()) {
                bear(node, region, expected.iterator().next());
            } else if (random.nextBoolean()) {
                node.expect(region);
            } else if (random.nextInt(4) == 0 && !node.entities(region).isEmpty()) {
                var entity = node.entities(region).keySet().iterator().next();
                node.kill(region, entity);
                killed.add(entity);
                if (!out.contains(n)) {
                    var last = made.keySet().stream().filter(i -> i.node() == n && i.run() == node.run()).mapToLong(ImageName::number).max();
                    deaths.put(entity, new ImageName(n, node.run(), last.orElse(0)));
                }
            }
            return;
        }
    }

    /** No more faults and no more news: everything that is on the way comes to its end. */
    void settle() {
        for (int round = 0; round < 25; round++) {
            takeOverLate(true);
            takeOverEarlierRuns(true);
            for (var d : all) {
                if (!nodes.containsKey(d) && !out.contains(d)) {
                    takeOver(d);
                }
            }
            while (!late.isEmpty()) {
                submit(late.removeFirst());
            }
            stopLost();
            if (operator) {
                operate(false);
                readAll();
            }
            nodes.keySet().forEach(this::restore);
            nodes.keySet().forEach(this::send);
            while (!net.isEmpty()) {
                var post = net.removeFirst();
                deliver(post.node, post.message);
                check();
            }
            nodes.keySet().forEach(this::startAll);
            check();
            backupAll();
        }
    }

    // What has to hold

    /**
     * The regions in which the entities of the node count. As long as the log knows of no end of its run, its lease goes on, and
     * nothing keeps it from running a region whose stop it has not read.
     */
    private Set<Integer> mayRun(int n) {
        return head.open(n) ? head.regions() : head.regionsOf(n);
    }

    /**
     * At no time does an entity run twice, and it always has its own state. A keeper that is in the run that the log names has
     * the confirmed backup.
     */
    void check() {
        var where = new HashMap<EntityKey, String>();
        nodes.forEach((n, node) -> mayRun(n).forEach(region -> node.entities(region).forEach((entity, state) -> {
            var place = "region " + region + " on node " + n;
            var other = where.put(entity, place);
            if (other != null) {
                throw new Fault(entity + " runs in " + other + " and in " + place);
            }
            if (!("state of " + entity).equals(state)) {
                throw new Fault(entity + " has the state " + state);
            }
        })));
        for (var region : head.regions()) {
            var base = head.base(region);
            if (base != null && !head.stopped(region)) {
                base.keepers().forEach((keeper, run) -> {
                    var node = nodes.get(keeper);
                    if (node != null && head.run(keeper) == run && node.kept(base.image()).isEmpty()) {
                        throw new Fault("the log counts on node " + keeper + " for " + base.image() + " of region " + region);
                    }
                });
            }
        }
    }

    /**
     * In the end every region runs, and every entity that a confirmed backup had, unless it was killed. A death that a
     * confirmed backup had stays one. Nothing is owed or remembered for ever. All of that but the deaths holds only as far as
     * no region was stopped: what was once in a stopped region, or in one that waits for its report, may be lost.
     */
    void checkSettled() {
        check();
        var running = new HashSet<EntityKey>();
        var mayBeLost = new HashSet<EntityKey>();
        var whole = head.stopped().isEmpty();
        for (var region : head.regions()) {
            var node = nodes.get(head.host(region));
            if (head.stopped(region) || !node.runs(region)) {
                if (whole) {
                    throw new Fault("region " + region + " does not run");
                }
                mayBeLost.addAll(touched.getOrDefault(region, Set.of()));
                continue;
            }
            running.addAll(node.entities(region).keySet());
            if (whole && node.remembered(region) > 0) {
                throw new Fault("region " + region + " still remembers " + node.remembered(region) + " crossings");
            }
        }
        saved.addAll(first);
        for (var entity : saved) {
            if (!running.contains(entity) && !killed.contains(entity) && !mayBeLost.contains(entity)) {
                throw new Fault(entity + " is lost");
            }
        }
        for (var entity : dead) {
            if (running.contains(entity)) {
                throw new Fault(entity + " runs after its death");
            }
        }
        nodes.forEach((n, node) -> {
            if (whole && !node.owed().isEmpty()) {
                throw new Fault("node " + n + " still owes " + node.owed());
            }
        });
    }
}
