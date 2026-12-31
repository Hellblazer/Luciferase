/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Confirm;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.GivenUp;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.PutOut;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.Stop;
import com.hellblazer.luciferase.simulation.consensus.direct.LogEntry.TakeOver;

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

    /** The backup that a region is started from if its host fails, who keeps it, and the epoch that it was confirmed under. */
    record Base(ImageName image, Set<Integer> keepers, long epoch) {
    }

    private record Region(int host, long epoch, Base base, boolean stopped) {
    }

    private final UUID                 world;
    private final int                  keep;
    private final Set<Integer>         nodes;
    private final Set<Integer>         out       = new HashSet<>();
    private final Map<Integer, Region> regions   = new TreeMap<>();
    private final Map<Integer, Long>   confirmed = new HashMap<>();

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
            case PutOut p -> nodes.contains(p.node()) && out.add(p.node());
        };
    }

    /**
     * The keepers are other nodes that are not put out, as many as usual, or all there are if that is fewer. A node's own
     * view of who is there does not count.
     */
    boolean mayKeep(int node, Set<Integer> keepers) {
        var others = new HashSet<>(nodes);
        others.removeAll(out);
        others.remove(node);
        return !keepers.isEmpty() && others.containsAll(keepers) && keepers.size() == Math.min(keep, others.size());
    }

    private boolean confirm(Confirm c) {
        var node = c.image().node();
        if (out.contains(node) || !mayKeep(node, c.keepers()) || c.image().number() <= lastConfirmed(node)) {
            return false;
        }
        var covered = new TreeSet<Integer>();
        c.epochs().forEach((region, epoch) -> {
            var r = regions.get(region);
            if (r != null && !r.stopped && r.host == node && r.epoch == epoch) {
                covered.add(region);
            }
        });
        if (covered.isEmpty()) {
            return false;
        }
        for (var region : covered) {
            var r = regions.get(region);
            regions.put(region, new Region(r.host, r.epoch, new Base(c.image(), Set.copyOf(c.keepers()), r.epoch), false));
        }
        confirmed.put(node, c.image().number());
        return true;
    }

    /**
     * That a region has a confirmed backup is all that the log can check. Whether a keeper still has it, the new host finds
     * out. If not, the region is stopped.
     */
    private boolean takeOver(TakeOver t) {
        var lost = regionsOf(t.dead());
        if (lost.isEmpty() || !lost.equals(t.hosts().keySet())) {
            return false;
        }
        for (var e : t.hosts().entrySet()) {
            var host = e.getValue();
            if (!nodes.contains(host) || out.contains(host) || host == t.dead() || regions.get(e.getKey()).base == null) {
                return false;
            }
        }
        t.hosts().forEach((region, host) -> regions.compute(region, (k, r) -> new Region(host, r.epoch + 1, r.base, false)));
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

    /** The number of the last confirmed backup of a node, or 0. */
    long lastConfirmed(int node) {
        return confirmed.getOrDefault(node, 0L);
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
