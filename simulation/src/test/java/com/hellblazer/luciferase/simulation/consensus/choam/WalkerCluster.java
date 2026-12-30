/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavePart;
import com.hellblazer.luciferase.simulation.consensus.ownership.SaveTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavedWorld;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OwnershipNode}s without CHOAM: they share a list of batches that all apply in the same order when the test says
 * so, and a clock that the test moves. Their entities walk about and count their steps, and cross between the nodes.
 * After every round it is checked that no entity was run by two nodes in it.
 *
 * @author hal.hildebrand
 */
final class WalkerCluster {

    private static final Duration ROUND = Duration.ofMillis(200);

    /** An entity's state has the number of its steps as its content. */
    static int steps(EntityState state) {
        return Integer.parseInt((String) state.content());
    }

    private record Decided(Batch batch, long height) {
    }

    /** One node's end of the log. */
    private final class Log implements NodeLog {
        private final ReentrantLock lock = new ReentrantLock();
        private       Subscriber    subscriber;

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

        private void apply(Decided decided) {
            lock.lock();
            try {
                subscriber.decided(decided.batch(), decided.height());
            } finally {
                lock.unlock();
            }
        }
    }

    /** Entities that go straight on and turn back at the faces of the world. */
    private final class Walkers implements NodeWorld {
        private final Map<String, EntityState> states = new TreeMap<>();
        private       Set<String>              ran    = Set.of();
        private       long                     tick;

        @Override
        public Step step(double seconds, Turn turn) {
            var positions = new HashMap<String, Point3d>();
            states.replaceAll((id, state) -> {
                if (!turn.mayRun(id, state.velocity().length() * seconds)) {
                    return state;
                }
                var next = walk(state, seconds);
                positions.put(id, next.position());
                return next;
            });
            if (seconds > 0) {
                tick++;
            }
            ran = Set.copyOf(positions.keySet());
            var left = new HashSet<>(positions.keySet());
            left.retainAll(leaving);
            return new Step(positions, left);
        }

        @Override
        public EntityState state(String id) {
            return states.get(id);
        }

        @Override
        public void put(String id, EntityState state) {
            states.put(id, state);
        }

        @Override
        public void drop(String id, Optional<Digest> to) {
            states.remove(id);
        }

        @Override
        public long tick() {
            return tick;
        }

        @Override
        public void begin(long tick) {
            this.tick = tick;
        }

        @Override
        public TetreeKey<?> cellAt(Point3d position) {
            return space.cellAt(position);
        }
    }

    /** One start of one node. */
    private final class Started {
        private final Log           log   = new Log();
        private final Walkers       world = new Walkers();
        private final OwnershipNode node;

        private Started(Digest id, SavedWorld load) {
            node = new OwnershipNode(id, log, world, (from, to, message) -> mail(to, from, message),
                                     OwnershipNode.Recovery.DEFAULT, times, seeds.nextLong(), clock,
                                     new OwnershipNode.Watch() {
                                         @Override
                                         public void saved(SavePart part) {
                                             parts.add(part);
                                         }
                                     });
            history.forEach(log::apply);
            node.attach(() -> Set.copyOf(up.keySet()), space.placement(), load);
        }
    }

    final List<Digest>                   ids;
    final OwnershipSpace                 space;
    final TestClock                      clock     = new TestClock(1_000_000);
    /** The parts that the nodes made, in the order in which they made them. */
    final List<SavePart>                 parts     = new ArrayList<>();
    /** Every entity that has run, as it was after its first step here. */
    final Map<String, EntityState>       firstRun  = new HashMap<>();
    private final Set<String>            leaving   = new HashSet<>();
    private final SaveTimes              times;
    private final Random                 seeds;
    private final ConcurrentLinkedQueue<Batch> submitted = new ConcurrentLinkedQueue<>();
    private final List<Decided>          history   = new ArrayList<>();
    private final Map<Digest, Started>   up        = new ConcurrentSkipListMap<>();
    private       long                   height;

    /** @param name of the cluster: nodes of another have other identities */
    WalkerCluster(String name, int nodes, SavedWorld load, SaveTimes times, long seed) {
        this.ids = IntStream.range(0, nodes).mapToObj(i -> DigestAlgorithm.DEFAULT.digest(name + i)).toList();
        this.space = new OwnershipSpace(ids);
        this.times = times;
        this.seeds = new Random(seed);
        ids.forEach(id -> start(id, load));
    }

    void start(Digest id, SavedWorld load) {
        up.put(id, new Started(id, load));
    }

    void stop(Digest id) {
        up.remove(id).node.stop();
    }

    private void mail(Digest to, Digest from, byte[] message) {
        var target = up.get(to);
        if (target != null) {
            target.node.receive(from, message);
        }
    }

    OwnershipNode node(Digest id) {
        return up.get(id).node;
    }

    Collection<OwnershipNode> nodes() {
        return up.values().stream().map(s -> s.node).toList();
    }

    Set<Digest> running() {
        return up.keySet();
    }

    /** Entities at places and with speeds that the seed gives. */
    void populate(int entities) {
        var random = new Random(seeds.nextLong());
        for (int i = 0; i < entities; i++) {
            var at = new Point3d(random.nextDouble(), random.nextDouble(), random.nextDouble());
            at.scale(OwnershipSpace.EDGE - 1);
            var speed = new Vector3f((float) random.nextGaussian(), (float) random.nextGaussian(),
                                     (float) random.nextGaussian());
            speed.scale((float) (0.1 * OwnershipSpace.EDGE));
            var state = new EntityState(at, speed, EntityType.PREY, 7, 11, null, EntityState.ContentKind.STRING, "0");
            up.get(host(at)).node.create(state).orElseThrow();
        }
    }

    /** All nodes tick, and then all apply what they have submitted. */
    void round() throws InterruptedException {
        tick();
        apply(submitted.size());
    }

    void tick() throws InterruptedException {
        var before = submitted.size();
        var expected = 0;
        clock.advance(ROUND.toMillis());
        var ran = new HashSet<String>();
        for (var each : List.copyOf(up.values())) {
            var undecided = each.node.glance().undecided();
            each.node.tick(() -> ROUND.toMillis() / 1e3);
            expected += each.node.glance().undecided() - undecided;
            for (var id : each.world.ran) {
                assertTrue(ran.add(id), () -> id + " was run by two nodes");
                firstRun.putIfAbsent(id, each.world.states.get(id));
            }
        }
        // they submit on threads of their own
        var deadline = System.nanoTime() + 10_000_000_000L;
        while (submitted.size() < before + expected && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
    }

    /** The next so many batches are decided, each in a block of its own. */
    void apply(int batches) {
        for (int i = 0; i < batches; i++) {
            var decided = new Decided(submitted.poll(), ++height);
            history.add(decided);
            for (var each : List.copyOf(up.values())) {
                each.log.apply(decided);
                assertNull(each.node.failure());
            }
        }
    }

    int waiting() {
        return submitted.size();
    }

    void until(String what, BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 2_000; i++) {
            if (done.getAsBoolean()) {
                return;
            }
            round();
            Thread.sleep(1); // the messages between the nodes are on threads of their own
        }
        throw new AssertionError(what + ": " + up.values().stream().map(s -> s.node.glance()).toList());
    }

    boolean all(Predicate<OwnershipNode> holds) {
        return nodes().stream().allMatch(holds);
    }

    Set<String> runs() {
        var runs = new HashSet<String>();
        up.values().forEach(s -> runs.addAll(s.node.glance().running()));
        return runs;
    }

    /** How many entities the log knows, which are those that have changed nodes. */
    int crossed() {
        return nodes().iterator().next().glance().owned().size();
    }

    /** All states that the nodes have, those of entities that are on their way at both ends included. */
    Map<String, List<EntityState>> held() {
        var held = new TreeMap<String, List<EntityState>>();
        up.values().forEach(s -> s.world.states.forEach((id, state) -> held.computeIfAbsent(id, i -> new ArrayList<>())
                                                                           .add(state)));
        return held;
    }

    /** The entities that a node has whose place is in the region of another. */
    List<String> misplaced() {
        var misplaced = new ArrayList<String>();
        up.forEach((node, started) -> started.world.states.forEach((id, state) -> {
            if (!host(state.position()).equals(node)) {
                misplaced.add(id);
            }
        }));
        return misplaced;
    }

    private Digest host(Point3d at) {
        var cell = space.cellAt(at);
        return space.placement().stream().filter(e -> e.cell().equals(cell)).findFirst().orElseThrow().node();
    }

    long tickOf(Digest id) {
        return up.get(id).world.tick;
    }

    /** The entity is to leave the world, wherever it is by then. */
    void remove(String entity) {
        leaving.add(entity);
    }

    static ByteString settings() {
        return ByteString.copyFromUtf8("the seed and so on");
    }

    static EntityState walk(EntityState state, double seconds) {
        var at = state.position();
        var speed = state.velocity();
        double[] to = { at.x + speed.x * seconds, at.y + speed.y * seconds, at.z + speed.z * seconds };
        float[] on = { speed.x, speed.y, speed.z };
        var last = OwnershipSpace.EDGE - 1;
        for (int i = 0; i < 3; i++) {
            if (to[i] < 0 || to[i] > last) {
                on[i] = -on[i];
                to[i] = Math.clamp(to[i] < 0 ? -to[i] : 2 * last - to[i], 0, last);
            }
        }
        assertFalse(Double.isNaN(to[0] + to[1] + to[2]));
        return new EntityState(new Point3d(to), new Vector3f(on), state.type(), state.sensingRadius(),
                               state.addedBucket(), state.memory(), state.contentKind(), "" + (steps(state) + 1));
    }
}
