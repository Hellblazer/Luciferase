/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.behavior.DemoScale;
import com.hellblazer.luciferase.simulation.behavior.Offspring;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Config;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The animals of the demo in several worlds, one for each node, with a stretch of the curve each. It stands in for the
 * nodes: it hands over the animals that left their node's regions, with no log, and carries the batches, which it can hold
 * up and lose.
 */
final class SeveralWorlds {

    /** @param holdUp the most ticks a batch or an animal is on its way beyond the least; @param loss the part of the batches lost;
     *  as many again come twice, the second time as late as may be */
    record Network(int holdUp, double loss, long seed) {
        static final Network PROMPT = new Network(0, 0, 0);
    }

    static final int CELL_EDGE = 512;

    private record Parcel(long due, Digest from, Digest to, NeighbourBatch batch) {}

    private record Traveller(long due, String id, EntityState state) {}

    final List<AnimalWorld>              worlds = new ArrayList<>();
    final List<Digest>                   nodes  = new ArrayList<>();
    final Map<Digest, List<Tet>>         regions = new HashMap<>();
    private final Map<TetreeKey<?>, Integer> hosts = new HashMap<>();
    private final byte                   level;
    private final Network                network;
    private final Random                 random;
    private final List<Parcel>           parcels    = new ArrayList<>();
    private final List<Traveller>        travellers = new ArrayList<>();
    private final Set<String>            dead       = new HashSet<>();

    long tick;
    long births;
    long catches;
    long starved;
    long handovers;
    /** Strikes on animals of other nodes. */
    final Set<Long> strikesAbroad = new HashSet<>();
    /** Those of them that were answered with a catch. */
    final Set<Long> caughtAbroad = new HashSet<>();

    static AnimalWorld.Settings settings(Config config, int lag) {
        return new AnimalWorld.Settings(config.seed(), config.worldSize(), config.ecology(),
                                        PredatorPreyGridSimulation.TICK_MS / 1000f, DemoScale.HUNTER_BURST, 74, lag, 10);
    }

    static Digest node(int i) {
        return DigestAlgorithm.DEFAULT.digest("node " + i);
    }

    SeveralWorlds(PredatorPreyGridSimulation from, int count, Network network) {
        this.network = network;
        random = new Random(network.seed());
        var config = from.config();
        tick = from.currentTick();
        byte l = 0;
        while (Constants.lengthAtLevel(l) != CELL_EDGE) {
            l++;
        }
        level = l;
        for (int i = 0; i < count; i++) {
            nodes.add(node(i));
            regions.put(nodes.get(i), new ArrayList<>());
            worlds.add(new AnimalWorld(nodes.get(i), 1, settings(config, 2 * network.holdUp()),
                                       PredatorPreyGridSimulation.behaviours(config)));
        }
        var cells = cells((int) config.worldSize());
        for (int i = 0; i < cells.size(); i++) {
            int host = i * count / cells.size();
            hosts.put(cells.get(i).tmIndex(), host);
            regions.get(nodes.get(host)).add(cells.get(i));
        }
        states(from).forEach((id, state) -> worlds.get(hostOf(new Point3f(state.position()))).put(id, state));
        tell();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private List<Tet> cells(int edge) {
        var cells = new ArrayList<Tet>();
        for (int x = 0; x < edge; x += CELL_EDGE) {
            for (int y = 0; y < edge; y += CELL_EDGE) {
                for (int z = 0; z < edge; z += CELL_EDGE) {
                    for (byte type = 0; type < 6; type++) {
                        cells.add(new Tet(x, y, z, level, type));
                    }
                }
            }
        }
        cells.sort(Comparator.comparing(tet -> (Comparable) tet.tmIndex()));
        return cells;
    }

    private int hostOf(Point3f p) {
        return hosts.get(Tet.locatePointS0Tree(p.x, p.y, p.z, level).tmIndex());
    }

    static Map<String, EntityState> states(PredatorPreyGridSimulation simulation) {
        var states = new TreeMap<String, EntityState>();
        for (var bubble : simulation.grid().getAllBubbles()) {
            for (var r : bubble.getAllEntityRecords()) {
                states.put(r.id(), new EntityState(new Point3d(r.position()), r.velocity(), r.type(), r.sensingRadius(),
                                                   r.addedBucket(), r.memory(), EntityState.ContentKind.TYPE,
                                                   r.type().name()));
            }
        }
        return states;
    }

    /** All animals, those on their way included. Fails if one is in two places. */
    Map<String, EntityState> states() {
        var states = new TreeMap<String, EntityState>();
        for (var world : worlds) {
            world.ids().forEach(id -> assertTrue(states.put(id, world.state(id).orElseThrow()) == null, "twice: " + id));
        }
        travellers.forEach(t -> assertTrue(states.put(t.id(), t.state()) == null, "twice: " + t.id()));
        return states;
    }

    void step() {
        tick++;
        parcels.removeIf(parcel -> {
            if (parcel.due() > tick) {
                return false;
            }
            worlds.get(nodes.indexOf(parcel.to())).receive(parcel.from(), parcel.batch());
            return true;
        });
        travellers.removeIf(t -> {
            if (t.due() > tick) {
                return false;
            }
            worlds.get(hostOf(new Point3f(t.state().position()))).put(t.id(), t.state());
            return true;
        });
        for (var world : worlds) {
            var step = world.step(tick, (id, distance) -> true, Offspring::id);
            births += step.born().size();
            catches += step.eaten().size();
            starved += step.starved().size();
            step.eaten().forEach(gone -> assertTrue(dead.add(gone.id()), "taken twice: " + gone.id()));
            step.starved().forEach(gone -> assertTrue(dead.add(gone.id()), "taken twice: " + gone.id()));
        }
        handOver();
        tell();
    }

    private void handOver() {
        for (int i = 0; i < worlds.size(); i++) {
            for (var id : List.copyOf(worlds.get(i).ids())) {
                var position = worlds.get(i).position(id).orElseThrow();
                int there = hostOf(position);
                if (there != i) {
                    handovers++;
                    var state = worlds.get(i).give(id, nodes.get(there)).orElseThrow();
                    if (network.holdUp() == 0) {
                        worlds.get(there).put(id, state);
                    } else {
                        travellers.add(new Traveller(tick + 1 + random.nextInt(network.holdUp() + 1), id, state));
                    }
                }
            }
        }
    }

    private void tell() {
        for (int i = 0; i < worlds.size(); i++) {
            var from = i;
            worlds.get(i).batches(regions, (id, distance) -> true).forEach((to, batch) -> {
                batch.strikes().forEach(s -> strikesAbroad.add(from * 1_000_000_000L + s.number()));
                batch.answers().stream().filter(NeighbourBatch.Answer::caught).forEach(
                a -> caughtAbroad.add(nodes.indexOf(to) * 1_000_000_000L + a.number()));
                if (random.nextDouble() >= network.loss()) {
                    var due = tick + 1 + (network.holdUp() == 0 ? 0 : random.nextInt(network.holdUp() + 1));
                    parcels.add(new Parcel(due, nodes.get(from), to, batch));
                    if (random.nextDouble() < network.loss()) {
                        parcels.add(new Parcel(tick + 1 + network.holdUp(), nodes.get(from), to, batch));
                    }
                }
            });
        }
    }

    /**
     * That both hold the same animals in the same states. A hunter hears one tick later that another node's hunter took
     * its prey, before it next decides anything, so whom it is after is left out if {@code told} is false.
     */
    static void assertSame(Map<String, EntityState> expected, Map<String, EntityState> actual, boolean told, String when) {
        assertEquals(expected.keySet(), actual.keySet(), when);
        expected.forEach((id, state) -> assertEquals(told ? state : untold(state),
                                                     told ? actual.get(id) : untold(actual.get(id)), () -> when + ", " + id));
    }

    private static EntityState untold(EntityState s) {
        return new EntityState(s.position(), s.velocity(), s.type(), s.sensingRadius(), s.addedBucket(),
                               s.memory().withoutTarget(), s.contentKind(), s.content());
    }
}
