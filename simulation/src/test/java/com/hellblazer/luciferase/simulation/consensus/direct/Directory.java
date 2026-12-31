/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.ComeBack;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Confirm;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.GivenUp;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.PutOut;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Stop;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.TakeOver;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * What the log says: who has each region, under which epoch, and which backup of it is confirmed. Each node applies the same
 * entries in the same order to a directory of its own, and may be late with it. An entry that does not fit is refused by all.
 *
 * @author hal.hildebrand
 */
final class Directory {

    /** The backup that a region is started from if its host fails, who keeps it and in which run, and the epoch that it was confirmed under. */
    record Base(ImageName image, Map<Integer, Long> keepers, long epoch) {
    }

    private record Region(int host, long epoch, Base base, boolean stopped) {
    }

    private final UUID                    world;
    private final int                     keep;
    private final Set<Integer>            nodes;
    private final Set<Integer>            out       = new HashSet<>();
    private final Map<Integer, Region>    regions   = new TreeMap<>();
    private final Map<Integer, ImageName> confirmed = new HashMap<>();
    private final Map<Integer, Long>      runs      = new HashMap<>();
    /** Nodes whose run was ended by a takeover, and that have not begun another. */
    private final Set<Integer>            ended     = new HashSet<>();

    /**
     * @param keep  how many keepers a backup names, as long as there are that many
     * @param hosts the node of each region at the beginning
     */
    Directory(UUID world, int keep, Set<Integer> nodes, Map<Integer, Integer> hosts) {
        this.world = world;
        this.keep = keep;
        this.nodes = Set.copyOf(nodes);
        hosts.forEach((region, host) -> regions.put(region, new Region(host, 0, null, false)));
    }

    /** False if the entry is refused. Then nothing has changed. */
    boolean apply(LogEntry entry) {
        return switch (entry) {
            case Confirm c -> confirm(c);
            case TakeOver t -> takeOver(t);
            case Stop s -> stop(s);
            case PutOut p -> nodes.contains(p.node()) && p.run() == run(p.node()) && out.add(p.node());
            case ComeBack b -> comeBack(b);
        };
    }

    /**
     * The keepers are other nodes that are not put out, as many as usual, or all there are if that is fewer. A node's own
     * view of who is there does not count. A node whose regions were taken over is no keeper, but only once it is put out may
     * there be fewer because of it.
     */
    boolean mayKeep(int node, Set<Integer> keepers) {
        var others = new HashSet<>(nodes);
        others.removeAll(out);
        others.remove(node);
        return !keepers.isEmpty() && others.containsAll(keepers) && Collections.disjoint(ended, keepers)
               && keepers.size() == Math.min(keep, others.size());
    }

    /** The run of a node, as far as the log knows. The first is 0. */
    long run(int node) {
        return runs.getOrDefault(node, 0L);
    }

    private boolean comeBack(ComeBack b) {
        if (!nodes.contains(b.node()) || b.run() != run(b.node()) + 1 || !regionsOf(b.node()).isEmpty()) {
            return false;
        }
        runs.put(b.node(), b.run());
        out.remove(b.node());
        ended.remove(b.node());
        return true;
    }

    /** What a keeper had in an earlier run is gone. If the log has not heard of the new run yet, it can't tell. */
    private boolean inTheseRuns(Map<Integer, Long> keepers) {
        return keepers.entrySet().stream().allMatch(k -> k.getValue() == run(k.getKey()));
    }

    /** The regions whose backup the entry would confirm as the log stands. None if it is refused. */
    Set<Integer> covers(Confirm c) {
        var node = c.image().node();
        if (out.contains(node) || !mayKeep(node, c.keepers().keySet()) || !inTheseRuns(c.keepers())
            || c.image().run() != run(node) || !mayStillBeConfirmed(c.image())) {
            return Set.of();
        }
        var covered = new TreeSet<Integer>();
        c.epochs().forEach((region, epoch) -> {
            var r = regions.get(region);
            if (r != null && !r.stopped && r.host == node && r.epoch == epoch) {
                covered.add(region);
            }
        });
        return covered;
    }

    private boolean confirm(Confirm c) {
        var covered = covers(c);
        if (covered.isEmpty()) {
            return false;
        }
        for (var region : covered) {
            var r = regions.get(region);
            regions.put(region, new Region(r.host, r.epoch, new Base(c.image(), Map.copyOf(c.keepers()), r.epoch), false));
        }
        confirmed.put(c.image().node(), c.image());
        return true;
    }

    /**
     * That a region has a confirmed backup is all that the log can check. Whether a keeper still has it, the new host finds
     * out. If not, the region is stopped.
     */
    private boolean takeOver(TakeOver t) {
        var lost = regionsOf(t.dead());
        if (t.run() != run(t.dead()) || lost.isEmpty() || !lost.equals(t.hosts().keySet())) {
            return false;
        }
        for (var e : t.hosts().entrySet()) {
            var host = e.getValue();
            if (!nodes.contains(host) || out.contains(host) || ended.contains(host) || host == t.dead() || regions.get(e.getKey()).base == null) {
                return false;
            }
        }
        t.hosts().forEach((region, host) -> regions.compute(region, (k, r) -> new Region(host, r.epoch + 1, r.base, false)));
        ended.add(t.dead());
        return true;
    }

    /** The entry that stops these regions as they stand here. */
    Stop stopping(Set<Integer> these) {
        var of = new TreeMap<Integer, GivenUp>();
        these.forEach(region -> of.put(region, givenUp(regions.get(region))));
        return new Stop(of);
    }

    private static GivenUp givenUp(Region r) {
        return new GivenUp(r.epoch, r.base == null ? null : r.base.image);
    }

    /**
     * A region can be stopped if its host is out, or has taken it over and has no confirmed backup of it yet, and if the entry
     * names it as it still stands.
     */
    private boolean stop(Stop s) {
        if (s.regions().isEmpty() || !regions.keySet().containsAll(s.regions().keySet())) {
            return false;
        }
        for (var region : s.regions().keySet()) {
            var r = regions.get(region);
            if (r.stopped || !s.regions().get(region).equals(givenUp(r)) || !(out.contains(r.host) || recovering(region))) {
                return false;
            }
        }
        s.regions().keySet().forEach(region -> regions.compute(region, (k, r) -> new Region(r.host, r.epoch, r.base, true)));
        return true;
    }

    /** Without those that are stopped. */
    Set<Integer> regionsOf(int node) {
        var of = new TreeSet<Integer>();
        regions.forEach((region, r) -> {
            if (r.host == node && !r.stopped) {
                of.add(region);
            }
        });
        return of;
    }

    UUID world() {
        return world;
    }

    Set<Integer> regions() {
        return regions.keySet();
    }

    boolean stopped(int region) {
        return regions.get(region).stopped;
    }

    Set<Integer> stopped() {
        var of = new TreeSet<Integer>();
        regions.forEach((region, r) -> {
            if (r.stopped) {
                of.add(region);
            }
        });
        return of;
    }

    /** The last one, if the region is stopped. */
    int host(int region) {
        return regions.get(region).host;
    }

    long epoch(int region) {
        return regions.get(region).epoch;
    }

    /** Null as long as none is confirmed. */
    Base base(int region) {
        return regions.get(region).base;
    }

    /**
     * Whether the log may yet confirm this backup, as far as this directory has come: its node has not begun a later run, nor
     * was a backup with this number or a higher one confirmed in this run.
     */
    boolean mayStillBeConfirmed(ImageName image) {
        var last = confirmed.get(image.node());
        return image.run() >= run(image.node()) && (last == null || last.run() < image.run() || last.number() < image.number());
    }

    /** It was taken over, and its new host has no confirmed backup of it yet. */
    boolean recovering(int region) {
        var r = regions.get(region);
        return !r.stopped && r.base != null && r.base.epoch < r.epoch;
    }

    /** Some region would be started from this backup. */
    boolean inUse(ImageName image) {
        return regions.values().stream().anyMatch(r -> r.base != null && r.base.image.equals(image));
    }
}
