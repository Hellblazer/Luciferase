/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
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
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What an {@link OwnershipNode} asks of its {@link NodeWorld} and tells it: births, deaths, and entities that go to
 * another node. Four nodes share a log that applies what they submit when the test says so.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class OwnershipNodeTest {

    private static final List<Digest> NODES = Stream.of("A", "B", "C", "D").map(DigestAlgorithm.DEFAULT::digest).toList();
    private static final Digest       A     = NODES.get(0);
    private static final Digest       B     = NODES.get(1);

    /** Of all nodes, in order. */
    private final ConcurrentLinkedQueue<Batch> submitted = new ConcurrentLinkedQueue<>();
    private final Map<Digest, Log>             logs      = new HashMap<>();
    private final Map<Digest, Beings>          beings    = new HashMap<>();
    private final Map<Digest, OwnershipNode>   nodes     = new HashMap<>();
    private final OwnershipSpace               space     = new OwnershipSpace(NODES);
    private       long                         height;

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
            return Set.copyOf(NODES);
        }

        @Override
        public long height() {
            return height;
        }
    }

    /** Entities that stand still, are born and die as the test says. */
    private static final class Beings implements NodeWorld {
        private final OwnershipSpace                space;
        private final Map<String, EntityState>      states  = new TreeMap<>();
        private final Map<String, Point3d>          going   = new HashMap<>();
        private final Set<String>                   dying   = new HashSet<>();
        private final List<Map.Entry<String, Optional<Digest>>> dropped = new ArrayList<>();
        private final List<String>                  ran     = new ArrayList<>();
        private       EntityState                   birth;
        private       String                        parent;
        private       Optional<String>              born;
        private       String                        disobeys;
        private       Set<Digest>                   members;
        private       List<PlacementEntry>          placement;

        private Beings(OwnershipSpace space) {
            this.space = space;
        }

        @Override
        public Step step(double seconds, Turn turn) {
            ran.clear();
            members = turn.members();
            placement = turn.placement();
            if (birth != null) {
                born = turn.create(birth, parent);
                born.ifPresent(id -> states.put(id, birth));
                birth = null;
            }
            var positions = new HashMap<String, Point3d>();
            states.replaceAll((id, state) -> {
                if (!turn.mayRun(id, 0) && !id.equals(disobeys)) {
                    return state;
                }
                ran.add(id);
                var to = going.getOrDefault(id, state.position());
                positions.put(id, to);
                return at(to, state);
            });
            var removed = Set.copyOf(dying);
            dying.clear();
            return new Step(positions, removed);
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
            assertTrue(states.remove(id) != null, "dropped twice");
            dropped.add(Map.entry(id, to));
        }

        @Override
        public TetreeKey<?> cellAt(Point3d position) {
            return space.cellAt(position);
        }
    }

    @BeforeEach
    void open() throws InterruptedException {
        for (var id : NODES) {
            var log = new Log();
            var world = new Beings(space);
            logs.put(id, log);
            beings.put(id, world);
            var node = new OwnershipNode(id, log, world, (from, to, message) -> nodes.get(to).receive(from, message),
                                         null, NODES.indexOf(id), new TestClock(1_000), OwnershipNode.Watch.NONE);
            nodes.put(id, node);
            node.attach(() -> Set.copyOf(NODES), space.placement());
        }
        tick();
        apply();
        nodes.values().forEach(n -> assertTrue(n.open()));
    }

    /** All nodes tick, and what they submit is in the queue afterwards: they do so on threads of their own. */
    private void tick() throws InterruptedException {
        for (var node : nodes.values()) {
            node.tick(() -> 0.05);
        }
        var expected = nodes.values().stream().mapToInt(n -> n.glance().undecided()).sum();
        var deadline = System.nanoTime() + 10_000_000_000L;
        while (submitted.size() < expected && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertEquals(expected, submitted.size());
    }

    /** All nodes apply what has been submitted. */
    private void apply() {
        var batches = List.copyOf(submitted);
        submitted.clear();
        for (var batch : batches) {
            height++;
            for (var id : NODES) {
                var log = logs.get(id);
                log.lock.lock();
                try {
                    log.subscriber.decided(batch, height);
                } finally {
                    log.lock.unlock();
                }
                assertNull(nodes.get(id).failure());
            }
        }
    }

    private static EntityState at(Point3d position, EntityState like) {
        return new EntityState(position, like.velocity(), like.type(), like.sensingRadius(), like.addedBucket(),
                               like.memory(), like.contentKind(), like.content());
    }

    /** With something in every field. */
    private static EntityState being(Point3d position) {
        return new EntityState(position, new Vector3f(1, 2, 3), EntityType.PREDATOR, 7, 11, BehaviourMemory.NONE,
                               EntityState.ContentKind.STRING, "a being");
    }

    /** A place in the node's region, always the same. */
    private Point3d in(Digest node) {
        var random = new Random(3);
        while (true) {
            var at = new Point3d(random.nextDouble(), random.nextDouble(), random.nextDouble());
            at.scale(OwnershipSpace.EDGE - 1);
            if (space.placement().stream().anyMatch(e -> e.node().equals(node) && e.cell().equals(space.cellAt(at)))) {
                return at;
            }
        }
    }

    private String inTheWorldOf(Digest node) {
        return nodes.get(node).create(being(in(node))).orElseThrow();
    }

    /** An entity of A's that B has got through the log. */
    private String wentToB() throws InterruptedException {
        var id = inTheWorldOf(A);
        beings.get(A).going.put(id, in(B));
        tick();
        apply();
        tick();
        apply();
        return id;
    }

    @Test
    void anEntityThatGoesToAnotherNodeKeepsAllItsStateAndItsWorldIsToldWhere() throws InterruptedException {
        var id = wentToB();
        assertEquals(List.of(Map.entry(id, Optional.of(B))), beings.get(A).dropped);
        assertEquals(being(in(B)), beings.get(B).states.get(id));
        assertEquals(List.of(id), beings.get(B).ran);
        assertEquals(Set.copyOf(NODES), beings.get(B).members);
        assertEquals(Set.copyOf(space.placement()), Set.copyOf(beings.get(B).placement));
    }

    @Test
    void anEntityIsBornWhereTheNodeHasTheRegionAndNowhereElse() throws InterruptedException {
        var world = beings.get(A);
        world.birth = being(in(A));
        tick();
        var id = world.born.orElseThrow();
        assertEquals(List.of(id), world.ran, "it may run at once");
        assertEquals(Set.of(id), nodes.get(A).glance().created());

        world.birth = being(in(B));
        tick();
        assertEquals(Optional.empty(), world.born);
        assertEquals(Optional.empty(), nodes.get(A).create(being(in(B))));
        assertEquals(1, world.states.size());
    }

    /** The parent has walked out, and its move waits for the log. */
    @Test
    void theYoungOfAParentThatIsOutsideGoesWhereItsParentGoes() throws InterruptedException {
        var parent = inTheWorldOf(A);
        var world = beings.get(A);
        world.going.put(parent, in(B));
        tick();
        world.birth = being(in(B));
        world.parent = parent;
        tick();
        var young = world.born.orElseThrow();
        assertEquals(List.of(parent, young).stream().sorted().toList(), world.ran);
        for (int i = 0; i < 3; i++) {
            apply();
            tick();
        }
        assertEquals(Set.of(), world.states.keySet());
        assertEquals(Set.of(parent, young), beings.get(B).states.keySet());
        assertEquals(2, beings.get(B).ran.size());
    }

    @Test
    void anEntityThatNeverMovedIsGoneAtOnceWhenItDies() throws InterruptedException {
        var id = inTheWorldOf(A);
        beings.get(A).dying.add(id);
        tick();
        assertEquals(List.of(Map.entry(id, Optional.empty())), beings.get(A).dropped);
        assertEquals(Set.of(), nodes.get(A).glance().created(), "the node need not remember it");
        assertEquals(0, submitted.size(), "the log knows nothing of it");
    }

    @Test
    void anEntityThatTheLogKnowsStandsStillFromItsDeathUntilTheLogHasDecidedIt() throws InterruptedException {
        var id = wentToB();
        var world = beings.get(B);
        world.dying.add(id);
        tick();
        assertEquals(List.of(id), world.ran, "it died in this step");
        tick();
        assertEquals(List.of(), world.ran);
        assertEquals(Set.of(id), world.states.keySet(), "the node may still need its state");
        apply();
        assertEquals(List.of(Map.entry(id, Optional.empty())), world.dropped);
        assertFalse(nodes.get(A).glance().owned().containsKey(id));
        assertEquals(Set.of(), nodes.get(A).glance().created(), "nor need the node that made it remember it");
    }

    /** The log decides the move first, so it is B that has to remove it. */
    @Test
    void anEntityThatDiesWhileItsMoveWaitsForTheLogRunsNowhereAgain() throws InterruptedException {
        var id = inTheWorldOf(A);
        beings.get(A).going.put(id, in(B));
        tick();
        beings.get(A).dying.add(id);
        tick();
        for (int i = 0; i < 4; i++) {
            apply();
            tick();
            assertEquals(List.of(), beings.get(A).ran);
            assertEquals(List.of(), beings.get(B).ran);
        }
        nodes.forEach((node, it) -> {
            assertEquals(Map.of(), it.glance().owned());
            assertEquals(Set.of(), beings.get(node).states.keySet());
        });
    }

    @Test
    void aWorldThatRunsWhatItMayNotIsStopped() throws InterruptedException {
        var id = wentToB();
        var world = beings.get(B);
        world.dying.add(id);
        tick();
        world.disobeys = id;
        assertThrows(IllegalStateException.class, () -> nodes.get(B).tick(() -> 0.05));
    }
}
