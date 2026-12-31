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
 * start them is the task of its lease, which isn't here. So {@link #check} looks only at the nodes that have the regions by the
 * log.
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
    /** Confirmations that were submitted and that the log does not have yet. */
    private final List<Confirm>             late    = new ArrayList<>();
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
    int crossings;
    int takeovers;
    int cutOff;
    int deadSent;
    int stops;
    int returns;
    /** Returns of a node that was taken over but not put out. */
    int returnsWithoutPutOut;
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
        this.losesAll = losesAll;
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

    /** Each region bears its first entities, and each node has a confirmed backup with them. */
    void populate(int perRegion) {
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
        var taken = head.apply(entry);
        if (taken) {
            switch (entry) {
                case Confirm c -> note(c);
                case PutOut p -> out.add(p.node());
                case ComeBack b -> {
                    out.remove(b.node());
                    returns++;
                }
                case Stop s -> stops += s.regions().size();
                case TakeOver t -> takeovers++;
            }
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
            if (head.base(region).image().equals(c.image())) {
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

    /** A node that has failed, and has no regions any more, starts again with nothing. It has read the log up to its return. */
    void comeBack(int n) {
        var putOut = out.contains(n);
        if (!submit(new ComeBack(n, head.run(n) + 1))) {
            throw new IllegalStateException("node " + n + " may not come back yet");
        }
        returnsWithoutPutOut += putOut ? 0 : 1;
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
        return losesAll || head.regions().stream().allMatch(region -> others.stream().anyMatch(o -> keeps(o, region)));
    }

    private boolean keeps(DirectNode<String> node, int region) {
        return node.kept(head.base(region).image()).isPresent();
    }

    /** Stops the regions that a dead node had and whose confirmed backup nobody has any more. */
    void stopLost() {
        var lost = new TreeSet<Integer>();
        for (var region : head.regions()) {
            var host = nodes.get(head.host(region));
            if (!head.stopped(region) && (host == null || !host.has(region)) && nodes.values().stream().noneMatch(o -> keeps(o, region))) {
                lost.add(region);
            }
        }
        if (!lost.isEmpty()) {
            submit(head.stopping(lost));
        }
    }

    void restore(int n) {
        var node = nodes.get(n);
        node.wanted().forEach((name, keepers) -> {
            for (var other : nodes.values()) {
                other.kept(name).ifPresent(node::restore);
            }
        });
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
                if (to.take(h) != DirectNode.Outcome.REFUSED) {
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
                case 13 -> restore(n);
                case 14 -> startAll(n);
                case 15 -> {
                    if (crashes > 0 && random.nextInt(12) == 0 && spared(n)) {
                        crashes--;
                        crash(n);
                    }
                }
                case 16 -> {
                    if (random.nextInt(15) == 0 && !out.contains(n) && nodes.keySet().stream().filter(o -> !out.contains(o)).count() > 2) {
                        cutOff++;
                        takeOver(n);
                    }
                    all.stream().filter(d -> !nodes.containsKey(d) && !out.contains(d)).findFirst()
                       .ifPresent(d -> takeOver(d, !returning || random.nextBoolean()));
                    stopLost();
                    if (returns > 0 && random.nextInt(4) == 0) {
                        // Somebody submits an entry a second time, or late.
                        submit(log.get(random.nextInt(log.size())));
                    }
                    if (!late.isEmpty() && random.nextInt(4) == 0) {
                        submit(late.remove(random.nextInt(late.size())));
                    }
                    if (comeBacks > 0 && random.nextInt(4) == 0) {
                        var back = all.stream()
                                      .filter(d -> nodes.containsKey(d) ? out.contains(d) && spared(d) : head.regionsOf(d).isEmpty())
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
            for (var d : all) {
                if (!nodes.containsKey(d) && !out.contains(d)) {
                    takeOver(d);
                }
            }
            stopLost();
            readAll();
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
     * At no time does an entity run twice, and it always has its own state. A keeper that is in the run that the log names has
     * the confirmed backup.
     */
    void check() {
        var where = new HashMap<EntityKey, String>();
        nodes.forEach((n, node) -> head.regionsOf(n).forEach(region -> node.entities(region).forEach((entity, state) -> {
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
