/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;
import com.hellblazer.luciferase.simulation.consensus.ownership.ApplyFailure;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavePart;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavedWorld;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * An {@link OwnershipNode} of an {@link OwnershipSimulation} or of an {@link OwnershipNodeMain}, with entities that are
 * points. They move by themselves, in straight lines unless a {@link Steering} says otherwise, turning back at the faces
 * of the world; no test puts a crossing into a batch. What they do is told to an {@link EntitySteps}.
 * <p>
 * A test can have the points do what they may not ({@link Fault}), and keep a batch from the log.
 *
 * @author hal.hildebrand
 */
final class PointNode {

    /** Says how an entity goes on at each step. */
    @FunctionalInterface
    interface Steering {
        /** Straight on. */
        Steering NONE = (entityId, at, current, seconds) -> current;

        /** @return the velocity for the next step, which takes these seconds; {@code current} is not changed */
        Vector3f velocity(String entityId, Point3d at, Vector3f current, double seconds);
    }

    /** What the points do wrong on purpose, for the test that the simulation notices. */
    enum Fault {
        NONE,
        /** One that the log has given to this node runs from the snapshot in the log, without the state it is to wait for. */
        STARTS_BEFORE_THE_STATE_HAS_COME,
        /** One that the log has given to another node runs on. */
        RUNS_WHAT_IT_GAVE_AWAY,
        /** One that the log gives to this node does not go on. */
        DROPS_WHAT_IT_IS_GIVEN,
        /** After the node has started again, they go on at another place than the log says. */
        STARTS_AGAIN_ELSEWHERE,
        /** They run on when the node's lease is over. */
        RUNS_WITHOUT_A_LEASE
    }

    private static final class Point {
        private final Point3d  position;
        private final Vector3f velocity;

        private Point(EntityState state) {
            this.position = state.position();
            this.velocity = state.velocity();
        }
    }

    private final EntitySteps         history;
    private final Fault               fault;
    private final Steering            steering;
    private final KeepingLog          log;
    private final Digest              self;
    private final OwnershipNode       node;
    private final Map<String, Point>  points   = new HashMap<>();
    /** What the log said last of the version of an entity, and those whose states it waits for. */
    private final Map<String, Long>   versions = new HashMap<>();
    private final Set<String>         awaited  = new HashSet<>();
    /** Those that do not go on, for {@link Fault#DROPS_WHAT_IT_IS_GIVEN}. */
    private final Set<String>         stuck    = new HashSet<>();
    private volatile Incarnation      incarnation;
    private volatile OwnershipSpace   space;
    private final Queue<SavePart>     parts    = new ConcurrentLinkedQueue<>();

    PointNode(EntitySteps history, Incarnation incarnation, NodeLog log, long seed, Fault fault,
              OwnershipNode.Mail mail) {
        this(history, incarnation, log, seed, fault, mail, Steering.NONE, null);
    }

    PointNode(EntitySteps history, Incarnation incarnation, NodeLog log, long seed, Fault fault,
              OwnershipNode.Mail mail, Steering steering, OwnershipNode.Recovery recovery) {
        this.history = history;
        this.fault = fault;
        this.steering = steering;
        this.log = new KeepingLog(log);
        this.self = incarnation.node();
        this.incarnation = incarnation;
        this.node = new OwnershipNode(self, this.log, new Points(), mail, recovery, seed, Clock.system(), new Told());
    }

    /** The member of the group this node runs on, which is made after it: from here on it ticks. */
    void attach(GroupMember member, OwnershipSpace space) {
        attach(member, space, null);
    }

    /** The same in a world that begins from a save, or empty if that is null. */
    void attach(GroupMember member, OwnershipSpace space, SavedWorld load) {
        ((ChoamOwnershipLog) log.log).attach(member);
        attach(() -> GroupMember.members(member.view().getContext()), space, load);
    }

    /** The same for a node that is no member of the group: it says itself who the others are. */
    void attach(Supplier<Set<Digest>> view, OwnershipSpace space, SavedWorld load) {
        this.space = space;
        node.attach(view, space.placement(), load);
    }

    /** One start of the node, or one of its runs: what it had is gone with a run that the log has ended. */
    Incarnation incarnation() {
        return incarnation;
    }

    /** Creates an entity in this node's region; for a node whose run is open. */
    String create(Point3d position, Vector3f velocity) {
        return node.create(state(position, velocity))
                   .orElseThrow(() -> new IllegalArgumentException("not in the region of " + self));
    }

    private static EntityState state(Point3d position, Vector3f velocity) {
        return new EntityState(position, velocity, EntityType.PREY, 0, 0, null, null, null);
    }

    /** The points, as the node sees them; under the lock. */
    private final class Points implements NodeWorld {

        @Override
        public Step step(double seconds, Turn turn) {
            var now = System.nanoTime();
            var ran = new HashMap<String, Point3d>();
            points.forEach((id, point) -> {
                if (stuck.contains(id)) {
                    return;
                }
                var velocity = steering.velocity(id, point.position, point.velocity, seconds);
                boolean mayRun = turn.mayRun(id, velocity.length() * seconds);
                if (!mayRun && !runsAnyway(id)) {
                    return;
                }
                var begin = new Point3d(point.position);
                go(point, velocity, seconds);
                history.step(id, incarnation, versions.getOrDefault(id, 0L), begin, point.position, now);
                if (mayRun) {
                    ran.put(id, new Point3d(point.position));
                }
            });
            return new Step(ran, Set.of());
        }

        private boolean runsAnyway(String id) {
            return switch (fault) {
                case RUNS_WHAT_IT_GAVE_AWAY -> true;
                case RUNS_WITHOUT_A_LEASE -> !awaited.contains(id);
                case STARTS_BEFORE_THE_STATE_HAS_COME -> awaited.contains(id);
                default -> false;
            };
        }

        @Override
        public EntityState state(String id) {
            var point = points.get(id);
            return PointNode.state(point.position, point.velocity);
        }

        @Override
        public void put(String id, EntityState state) {
            var point = new Point(state);
            if (fault == Fault.STARTS_AGAIN_ELSEWHERE && incarnation.start() > 0) {
                point.position.set(point.position.y, point.position.z, point.position.x);
            }
            if (fault == Fault.DROPS_WHAT_IT_IS_GIVEN && versions.containsKey(id)) {
                stuck.add(id);
            }
            points.put(id, point);
        }

        @Override
        public void drop(String id, Optional<Digest> to) {
            if (fault != Fault.RUNS_WHAT_IT_GAVE_AWAY) {
                points.remove(id);
                stuck.remove(id);
            }
        }

        @Override
        public TetreeKey<?> cellAt(Point3d position) {
            return space.cellAt(position);
        }
    }

    private static void go(Point point, Vector3f velocity, double seconds) {
        var at = point.position;
        var to = point.velocity;
        to.set(velocity);
        at.x = along(at.x, to.x, seconds, turned -> to.x = turned);
        at.y = along(at.y, to.y, seconds, turned -> to.y = turned);
        at.z = along(at.z, to.z, seconds, turned -> to.z = turned);
    }

    @FunctionalInterface
    private interface Turned {
        void to(float velocity);
    }

    private static double along(double from, float velocity, double seconds, Turned turned) {
        var last = OwnershipSpace.EDGE - 1;
        var to = from + velocity * seconds;
        if (to >= 0 && to <= last) {
            return to;
        }
        turned.to(-velocity);
        return Math.clamp(to < 0 ? -to : 2 * last - to, 0, last);
    }

    /** What the log says, for the history. */
    private final class Told implements OwnershipNode.Watch {
        private boolean opened;

        @Override
        public void opened(long run) {
            if (opened) {
                incarnation = new Incarnation(self, incarnation.start() + 1);
            }
            opened = true;
            history.opened(incarnation, run);
        }

        @Override
        public void moved(String entityId, long version, Point3d snapshot, boolean waits) {
            versions.put(entityId, version);
            if (waits) {
                awaited.add(entityId);
            } else {
                awaited.remove(entityId);
            }
            history.moved(entityId, version, snapshot, waits);
        }

        @Override
        public void settled(String entityId, long version, boolean released) {
            if (versions.getOrDefault(entityId, 0L) == version) {
                awaited.remove(entityId);
            }
            history.settled(entityId, version, released);
        }

        @Override
        public void saved(SavePart part) {
            parts.add(part);
        }

        @Override
        public void given(String entityId, long version, Digest to) {
            history.given(entityId, incarnation, version, to, System.nanoTime());
        }

        @Override
        public void over(Digest by, long run) {
            history.over(by, run);
        }
    }

    /** The log, but for one batch of moves that a test has it keep. */
    private final class KeepingLog implements NodeLog {
        private final NodeLog           log;
        /** The node whose moves are kept, if any. Guarded by the lock, as what follows. */
        private       Digest            keeping;
        private       Batch             kept;
        private       CompletableFuture<Void> submission;

        private KeepingLog(NodeLog log) {
            this.log = log;
        }

        @Override
        public CompletableFuture<Void> submit(Batch batch) {
            lock().lock();
            try {
                if (kept != null && kept.id().equals(batch.id())) {
                    return submission;
                }
                if (keeping != null && kept == null && batch.moves().stream().anyMatch(m -> space.placement().stream()
                    .anyMatch(e -> e.bubble().equals(m.targetBubble()) && e.node().equals(keeping)))) {
                    kept = batch;
                    submission = new CompletableFuture<>();
                    return submission;
                }
            } finally {
                lock().unlock();
            }
            return log.submit(batch);
        }

        @Override
        public ReentrantLock lock() {
            return log.lock();
        }

        @Override
        public void checkpointed(NodeLog.Checkpointed state) {
            log.checkpointed(state);
        }

        @Override
        public void subscribe(Subscriber subscriber) {
            log.subscribe(subscriber);
        }

        @Override
        public Set<Digest> members() {
            return log.members();
        }

        @Override
        public long height() {
            return log.height();
        }
    }

    /**
     * The next batch of this node's with a move to {@code target}, by the first placement, does not get to the log: it
     * stays undecided until {@link #submitTheBatchKept}, so that the node can be seen to withdraw its moves.
     */
    void keepOneBatchOfMovesTo(Digest target) {
        log.lock().lock();
        try {
            log.keeping = target;
        } finally {
            log.lock().unlock();
        }
    }

    boolean keptABatch() {
        log.lock().lock();
        try {
            return log.kept != null;
        } finally {
            log.lock().unlock();
        }
    }

    /** The batch kept is submitted again, as one whose submission has ended is. */
    void submitTheBatchKept() {
        CompletableFuture<Void> submission;
        log.lock().lock();
        try {
            log.keeping = null;
            submission = log.submission;
            log.kept = null;
        } finally {
            log.lock().unlock();
        }
        if (submission != null) {
            submission.complete(null);
        }
    }

    /** As {@link #stop()}, if a move of this node's waits for the log at that moment; returns whether one does. */
    boolean stopWhileCrossing() {
        log.lock().lock();
        try {
            if (node.movesUndecided() == 0) {
                return false;
            }
            node.stop();
            return true;
        } finally {
            log.lock().unlock();
        }
    }

    void stop() {
        node.stop();
    }

    void standStill() {
        node.standStill();
    }

    boolean loading() {
        return node.loading();
    }

    boolean standing() {
        return node.standing();
    }

    /** What the node has written down of the world, a part at each save mark. */
    List<SavePart> parts() {
        return List.copyOf(parts);
    }

    void tick(DoubleSupplier seconds) {
        node.tick(seconds);
    }

    void receive(Digest from, byte[] message) {
        node.receive(from, message);
    }

    void decided(Batch batch, long height) {
        node.decided(batch, height);
    }

    void quiet() {
        node.quiet();
    }

    void beginMeasuring() {
        node.beginMeasuring();
    }

    boolean open() {
        return node.open();
    }

    boolean opened(Collection<Digest> nodes) {
        return node.opened(nodes);
    }

    ApplyFailure failure() {
        return node.failure();
    }

    /** As the node has it, but for those entities that do not go on here. */
    OwnershipNode.Glance glance() {
        log.lock().lock();
        try {
            var glance = node.glance();
            var running = new HashSet<>(glance.running());
            running.removeAll(stuck);
            return new OwnershipNode.Glance(glance.height(), glance.maps(), glance.owned(), running, glance.created(),
                                            glance.undecided(), glance.outside(), glance.ticked(), glance.hosts());
        } finally {
            log.lock().unlock();
        }
    }

    OwnershipNode node() {
        return node;
    }

    int untimed() {
        return node.untimed();
    }

    List<Long> decisions() {
        return node.decisions();
    }

    List<Long> takeDecisions() {
        return node.takeDecisions();
    }

    int movesUndecided() {
        return node.movesUndecided();
    }

    int withdrawn() {
        return node.withdrawn();
    }

    int statesToTakeIn() {
        return node.statesToTakeIn();
    }
}
