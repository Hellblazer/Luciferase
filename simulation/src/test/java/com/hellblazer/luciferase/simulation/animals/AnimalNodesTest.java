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
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.consensus.choam.NodeLog;
import com.hellblazer.luciferase.simulation.consensus.choam.NodeWorld;
import com.hellblazer.luciferase.simulation.consensus.choam.OwnershipNode;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.BatchId;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The animals of the demo on five ownership nodes, with the rules, backups and takeovers of those, over a log that decides
 * what is submitted a few ticks later. Time is the test's own.
 */
@Timeout(120)
class AnimalNodesTest {

    private static final int    NODES   = 5;
    private static final long   TICK_MS = PredatorPreyGridSimulation.TICK_MS;
    /** The ticks from a batch's submission to its being applied. */
    private static final int    DECIDED = 3;
    /** The demo's with a third of the prey. */
    private static final Config CONFIG  = new Config(42, 1024, 12, 40, 0.05f, 180, 36, 300, 170, 20, 300, 1);

    private record Submitted(long due, Batch batch) {}

    private record Parcel(Digest from, Digest to, byte[] message) {}

    private final TestClock                        clock     = new TestClock(1_000_000);
    private final List<Digest>                     ids       = new ArrayList<>();
    private final Map<Digest, Host>                hosts     = new HashMap<>();
    private final Set<Digest>                      members   = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Batch>     submitted = new ConcurrentLinkedQueue<>();
    private final Set<BatchId>                     seen      = new HashSet<>();
    private final List<Submitted>                  log       = new ArrayList<>();
    private final ConcurrentLinkedQueue<Parcel>    parcels   = new ConcurrentLinkedQueue<>();
    private final AnimalRegions                    regions   = new AnimalRegions(CONFIG.worldSize(), 512);
    private final List<PlacementEntry>             placement;
    private       long                             tick;
    private       long                             height;
    private       boolean                          moving;
    /** Every animal there ever was. */
    private final Set<String>                      known     = new HashSet<>();
    /** Those that were born, eaten or starved, with the tick, by node. */
    private final Map<Digest, Map<String, Long>>   changed   = new HashMap<>();
    /** Those that left the world. */
    private final Set<String>                      dead      = new HashSet<>();
    /** The same, and those that the log still has to remove. */
    private final Set<String>                      killed    = new HashSet<>();
    private final Map<String, Digest>              ranOn     = new HashMap<>();
    private       long                             born;
    private       long                             handovers;

    /** A node, its end of the log, and its world, of which it notes what the node is told. */
    private final class Host implements NodeLog, NodeWorld {
        private final Digest        id;
        private final ReentrantLock lock = new ReentrantLock();
        private final AnimalNode    animals;
        private final OwnershipNode node;
        private       Subscriber    subscriber;
        private       boolean       up  = true;
        private       Set<String>   ran = Set.of();
        /** What its cameras get. */
        private       Set<String>   shown = Set.of();

        private Host(Digest id) {
            this.id = id;
            animals = new AnimalNode(id, 1, 0, SeveralWorlds.settings(CONFIG, 2), PredatorPreyGridSimulation.behaviours(CONFIG),
                                     regions, (to, bytes) -> parcels.add(new Parcel(id, to, bytes)),
                                     (at, world, step) -> {
                shown = new HashSet<>();
                world.shown().forEach(animal -> shown.add(animal.id()));
                step.eaten().forEach(animal -> killed.add(animal.id()));
                step.starved().forEach(animal -> killed.add(animal.id()));
            });
            node = new OwnershipNode(id, this, this, (from, to, message) -> {
                var host = hosts.get(to);
                if (up && host.up) {
                    host.node.receive(from, message);
                }
            }, OwnershipNode.Recovery.DEFAULT, ids.indexOf(id), clock, OwnershipNode.Watch.NONE);
        }

        private void changed(String entityId) {
            changed.computeIfAbsent(id, n -> new HashMap<>()).putIfAbsent(entityId, tick);
        }

        @Override
        public Step step(double seconds, Turn turn) {
            var step = animals.step(seconds, new Turn() {
                @Override
                public Set<UUID> regions() {
                    return turn.regions();
                }

                @Override
                public List<PlacementEntry> placement() {
                    return turn.placement();
                }

                @Override
                public Set<Digest> members() {
                    return turn.members();
                }

                @Override
                public boolean mayRun(String entityId, double distance) {
                    return turn.mayRun(entityId, distance);
                }

                @Override
                public Optional<String> create(EntityState state, String parent) {
                    var young = turn.create(state, parent);
                    young.ifPresent(it -> {
                        assertTrue(known.add(it), "born twice: " + it);
                        born++;
                        changed(it);
                    });
                    return young;
                }
            });
            ran = Set.copyOf(step.ran().keySet());
            step.removed().forEach(this::changed);
            return step;
        }

        @Override
        public EntityState state(String entityId) {
            return animals.state(entityId);
        }

        @Override
        public void put(String entityId, EntityState state) {
            animals.put(entityId, state);
        }

        @Override
        public void drop(String entityId, Optional<Digest> to) {
            if (to.isEmpty() && up) {
                dead.add(entityId);
            }
            animals.drop(entityId, to);
        }

        @Override
        public TetreeKey<?> cellAt(Point3d position) {
            return animals.cellAt(position);
        }

        @Override
        public ReentrantLock lock() {
            return lock;
        }

        @Override
        public void checkpointed(Checkpointed state) {
        }

        @Override
        public CompletableFuture<Void> submit(Batch batch) {
            submitted.add(batch);
            return new CompletableFuture<>();
        }

        @Override
        public void subscribe(Subscriber subscriber) {
            this.subscriber = subscriber;
        }

        @Override
        public Set<Digest> members() {
            return Set.copyOf(ids);
        }

        @Override
        public long height() {
            return height;
        }
    }

    AnimalNodesTest() {
        for (int i = 0; i < NODES; i++) {
            ids.add(SeveralWorlds.node(i));
        }
        placement = regions.placement(ids);
        members.addAll(ids);
        ids.forEach(id -> hosts.put(id, new Host(id)));
        hosts.values().forEach(h -> h.node.attach(() -> Set.copyOf(members), placement));
    }

    private List<Host> up() {
        return ids.stream().map(hosts::get).filter(h -> h.up).toList();
    }

    private void tick() throws InterruptedException {
        tick++;
        clock.advance(TICK_MS);
        for (var due = log.isEmpty() ? null : log.getFirst(); due != null && due.due() <= tick;
             due = log.isEmpty() ? null : log.getFirst()) {
            log.removeFirst();
            apply(due.batch());
        }
        for (var parcel = parcels.poll(); parcel != null; parcel = parcels.poll()) {
            if (hosts.get(parcel.to()).up) {
                hosts.get(parcel.to()).animals.receive(parcel.from(), parcel.message());
            }
        }
        var now = new HashMap<String, Digest>();
        for (var host : up()) {
            host.node.tick(() -> moving ? TICK_MS / 1000.0 : 0);
            assertNull(host.node.failure());
            for (var id : host.ran) {
                assertNull(now.put(id, host.id), () -> "run by two nodes in tick " + tick + ": " + id);
                var before = ranOn.put(id, host.id);
                if (before != null && !before.equals(host.id)) {
                    handovers++;
                }
            }
        }
        gather();
    }

    /** What the nodes submit comes on threads of their own. It is put into the log in an order that is always the same. */
    private void gather() throws InterruptedException {
        var fresh = new ArrayList<Batch>();
        var deadline = System.nanoTime() + 10_000_000_000L;
        for (var host : up()) {
            var undecided = host.node.glance().undecided();
            while (log.stream().filter(s -> s.batch().id().node().equals(host.id)).count()
                   + fresh.stream().filter(b -> b.id().node().equals(host.id)).count() < undecided) {
                var next = submitted.poll();
                if (next == null) {
                    assertTrue(System.nanoTime() < deadline, "a batch was not submitted");
                    Thread.sleep(0, 50_000);
                } else if (seen.add(next.id())) {
                    fresh.add(next);
                }
            }
        }
        fresh.sort(Comparator.comparing((Batch b) -> ids.indexOf(b.id().node())).thenComparing(b -> b.id().sequence()));
        fresh.forEach(b -> log.add(new Submitted(tick + DECIDED, b)));
    }

    private void apply(Batch batch) {
        height++;
        for (var host : up()) {
            host.lock.lock();
            try {
                host.subscriber.decided(batch, height);
            } finally {
                host.lock.unlock();
            }
            assertNull(host.node.failure());
        }
    }

    /** All nodes make the same animals, and each puts its own into the world. */
    private void populate() throws InterruptedException {
        for (int i = 0; i < 100 && !up().stream().allMatch(h -> h.node.open() && h.node.opened(ids)); i++) {
            tick();
        }
        var hostOf = new HashMap<TetreeKey<?>, Digest>();
        placement.forEach(e -> hostOf.put(e.cell(), e.node()));
        try (var simulation = new Closing(new PredatorPreyGridSimulation(CONFIG))) {
            SeveralWorlds.states(simulation.it()).forEach((id, state) -> {
                var host = hosts.get(hostOf.get(regions.cellAt(state.position())));
                known.add(host.node.create(state).orElseThrow());
            });
        }
        assertEquals(CONFIG.groupCount() * CONFIG.preyPerGroup() + CONFIG.scatteredPrey() + CONFIG.predators(), known.size());
        moving = true;
    }

    private record Closing(PredatorPreyGridSimulation it) implements AutoCloseable {
        @Override
        public void close() {
            it.close();
        }
    }

    private int running() {
        return up().stream().mapToInt(h -> h.ran.size()).sum();
    }

    private Set<String> held() {
        var held = new TreeSet<String>();
        for (var host : up()) {
            for (var id : host.animals.ids()) {
                assertTrue(held.add(id), "held twice: " + id);
            }
        }
        return held;
    }

    /** Lets everything come to rest, and compares what is there with what there has been. */
    private void assertNoneLost(Set<String> undone) throws InterruptedException {
        moving = false;
        for (int i = 0; i < 200; i++) {
            tick();
        }
        var expected = new TreeSet<>(known);
        expected.removeAll(dead);
        var held = held();
        var missing = new LinkedHashSet<>(expected);
        missing.removeAll(held);
        var extra = new LinkedHashSet<>(held);
        extra.removeAll(expected);
        missing.removeAll(undone);
        extra.removeAll(undone);
        assertEquals(List.of(Set.of(), Set.of()), List.of(missing, extra));
    }

    @Test
    void theAnimalsLiveOnFiveNodesAsInOneWorld() throws InterruptedException {
        populate();
        for (int i = 0; i < 500; i++) {
            tick();
            var unseen = new TreeSet<>(known);
            unseen.removeAll(killed);
            hosts.values().forEach(host -> unseen.removeAll(host.shown));
            assertEquals(Set.of(), unseen, "shown to no camera in tick " + tick);
        }
        assertTrue(handovers > 500, () -> handovers + " handovers");
        assertTrue(born > 0 && dead.size() > 0, () -> born + " born, " + dead.size() + " dead");
        assertNoneLost(Set.of());
    }

    /** A machine is taken out and comes back, and not one animal stops for it for long. */
    @Test
    void aNodeGivesItsAnimalsAwayAndGetsOthers() throws InterruptedException {
        populate();
        for (int i = 0; i < 100; i++) {
            tick();
        }
        var host = hosts.get(ids.get(2));
        assertTrue(host.animals.ids().size() > 50, () -> host.animals.ids().size() + " animals on the node");
        assertFalse(host.node.empty().isEmpty());
        for (int i = 0; !host.node.regions().isEmpty() || !host.animals.ids().isEmpty(); i++) {
            tick();
            assertTrue(i < 1000, () -> host.node.regions().size() + " regions, " + host.animals.ids().size() + " animals left");
        }
        for (int i = 0; i < 100; i++) {
            tick();
        }
        assertEquals(Set.of(), host.ran);
        assertFalse(host.node.fill(host.id).isEmpty());
        for (int i = 0; host.node.regions().isEmpty() || host.ran.isEmpty(); i++) {
            tick();
            assertTrue(i < 1000, () -> host.node.regions().size() + " regions, " + host.ran.size() + " animals run");
        }
        for (int i = 0; i < 100; i++) {
            tick();
        }
        assertTrue(running() > known.size() - dead.size() - 40, () -> running() + " of " + (known.size() - dead.size()) + " run");
        assertNoneLost(Set.of());
    }

    /**
     * What the dead node did last is undone, a second or so of it: an animal that it had not yet put into a backup is where
     * and what the backup says.
     */
    @Test
    void theOthersGoOnWithTheAnimalsOfANodeThatDies() throws InterruptedException {
        populate();
        for (int i = 0; i < 100; i++) {
            tick();
        }
        var gone = hosts.get(ids.get(2));
        assertTrue(gone.animals.ids().size() > 50, () -> gone.animals.ids().size() + " animals on the node");
        var since = tick - 2_000 / TICK_MS;
        gone.up = false;
        gone.node.stop();
        for (int i = 0; i < 60; i++) {
            tick();
        }
        members.remove(gone.id); // the others' view leaves it out after some seconds
        int ticks = 0;
        // some always wait for the log at a border
        while (running() < known.size() - dead.size() - 20) {
            tick();
            assertTrue(++ticks < 1000, () -> running() + " of " + (known.size() - dead.size()) + " run");
        }
        for (int i = 0; i < 100; i++) {
            tick();
        }
        var undone = new HashSet<String>();
        changed.getOrDefault(gone.id, Map.of()).forEach((id, at) -> {
            if (at >= since) {
                undone.add(id);
            }
        });
        assertNoneLost(undone);
    }
}
