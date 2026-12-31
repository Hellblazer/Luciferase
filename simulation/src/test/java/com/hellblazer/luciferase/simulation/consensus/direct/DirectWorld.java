/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.DirectNode.Rule;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.PutOut;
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
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Nodes, a log that each reads at its own pace, and a network that loses, doubles, delays and reorders messages. All of it
 * in one thread. The same seed gives the same run.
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
        private final Set<Integer>      has = new HashSet<>();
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
    private final Set<EntityKey>            first   = new TreeSet<>();
    private final Set<EntityKey>            killed  = new HashSet<>();
    int crossings;
    int takeovers;

    DirectWorld(int nodeCount, int regionsPerNode, int keep, long seed, Set<Rule> leftOut) {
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
                node.bear(region, entity, "state of " + entity);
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
        Collections.shuffle(others, random);
        for (int size = Math.min(keep, others.size()); size > 0; size--) {
            var keepers = Set.copyOf(others.subList(0, size));
            if (node.mayName(keepers)) {
                offered.put(n, new Offered(node.image(keepers)));
                return;
            }
        }
    }

    void deliverBackup(int n) {
        var o = offered.get(n);
        if (o != null) {
            o.image.keepers().forEach(k -> deliverBackup(o, k));
        }
    }

    private void deliverBackup(Offered o, int keeper) {
        var node = nodes.get(keeper);
        if (node != null && node.keep(o.image)) {
            o.has.add(keeper);
        }
    }

    void confirm(int n) {
        var o = offered.get(n);
        if (o != null && !o.submitted && o.has.equals(o.image.keepers())) {
            o.submitted = true;
            submit(DirectNode.confirmation(o.image));
        }
    }

    void submit(LogEntry entry) {
        head.apply(entry);
        log.add(entry);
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
        offered.values().forEach(o -> o.has.remove(n));
    }

    /** The regions of a dead node go to nodes drawn at random. */
    void takeOver(int dead) {
        var others = List.copyOf(nodes.keySet());
        var to = new TreeMap<Integer, Integer>();
        head.regionsOf(dead).forEach(region -> to.put(region, others.get(random.nextInt(others.size()))));
        takeOver(dead, to);
    }

    void takeOver(int dead, Map<Integer, Integer> to) {
        if (!to.isEmpty()) {
            submit(new TakeOver(dead, to));
            takeovers++;
        }
        submit(new PutOut(dead));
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
                nodes.get(n).start(region);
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

    /** {@code steps} at random, with at most {@code crashes} nodes that fail. */
    void run(int steps, int crashes) {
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
                        o.image.keepers().stream().filter(k -> random.nextBoolean()).forEach(k -> deliverBackup(o, k));
                    }
                }
                case 9 -> confirm(n);
                case 10, 11 -> read(n);
                case 12 -> send(n);
                case 13 -> restore(n);
                case 14 -> startAll(n);
                case 15 -> {
                    if (crashes > 0 && random.nextInt(25) == 0) {
                        crashes--;
                        crash(n);
                    }
                }
                case 16 -> all.stream().filter(d -> !nodes.containsKey(d) && !head.regionsOf(d).isEmpty()).findFirst().ifPresent(this::takeOver);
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
            post(h);
        }
    }

    private void bearOrKill(int n) {
        var node = nodes.get(n);
        for (var region : head.regions()) {
            if (!node.runs(region) || random.nextInt(3) != 0) {
                continue;
            }
            var expected = node.expected(region);
            if (!expected.isEmpty()) {
                var entity = expected.iterator().next();
                node.bear(region, entity, "state of " + entity);
            } else if (random.nextBoolean()) {
                node.expect(region);
            } else if (random.nextInt(6) == 0 && !node.entities(region).isEmpty()) {
                var entity = node.entities(region).keySet().iterator().next();
                node.kill(region, entity);
                killed.add(entity);
            }
            return;
        }
    }

    /** No more faults and no more news: everything that is on the way comes to its end. */
    void settle() {
        for (int round = 0; round < 12; round++) {
            for (var d : all) {
                if (!nodes.containsKey(d) && !head.regionsOf(d).isEmpty()) {
                    takeOver(d);
                }
            }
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

    /** At no time does an entity run twice, and it always has its own state. */
    void check() {
        var where = new HashMap<EntityKey, String>();
        nodes.forEach((n, node) -> head.regions().forEach(region -> node.entities(region).forEach((entity, state) -> {
            var place = "region " + region + " on node " + n;
            var other = where.put(entity, place);
            if (other != null) {
                throw new Fault(entity + " runs in " + other + " and in " + place);
            }
            if (!("state of " + entity).equals(state)) {
                throw new Fault(entity + " has the state " + state);
            }
        })));
    }

    /** In the end every region runs, every first entity that was never killed runs, and nothing is remembered for ever. */
    void checkSettled() {
        check();
        var running = new HashSet<EntityKey>();
        for (var region : head.regions()) {
            var node = nodes.get(head.host(region));
            if (!node.runs(region)) {
                throw new Fault("region " + region + " does not run");
            }
            running.addAll(node.entities(region).keySet());
            if (node.remembered(region) > 0) {
                throw new Fault("region " + region + " still remembers " + node.remembered(region) + " crossings");
            }
        }
        for (var entity : first) {
            if (!running.contains(entity) && !killed.contains(entity)) {
                throw new Fault(entity + " is lost");
            }
        }
        nodes.forEach((n, node) -> {
            if (!node.owed().isEmpty()) {
                throw new Fault("node " + n + " still owes " + node.owed());
            }
        });
    }
}
