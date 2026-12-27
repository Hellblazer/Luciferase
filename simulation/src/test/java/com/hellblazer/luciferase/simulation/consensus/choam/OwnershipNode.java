/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;
import com.hellblazer.luciferase.simulation.consensus.ownership.ApplyFailure;
import com.hellblazer.luciferase.simulation.consensus.ownership.ApplyResult;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.BatchId;
import com.hellblazer.luciferase.simulation.consensus.ownership.CreatedEntities;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.Outbox;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipLog;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMap;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMaps;
import com.hellblazer.luciferase.simulation.consensus.ownership.RunRule;
import com.hellblazer.luciferase.simulation.consensus.ownership.SubmitRule;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One node of an {@link OwnershipSimulation}, from one start to its stop: it moves the entities that {@link RunRule}
 * lets it run, reports those that have left its region, and submits what {@link SubmitRule} says. The entities move by
 * themselves, in straight lines, turning back at the faces of the world; no test puts a crossing into a batch.
 * <p>
 * This is not the node of RDR-025's phase 3. It has no bubbles, ghosts or behaviours, and its tick holds the log's lock
 * while it decides, where phase 3's is to decide on a copy of the maps.
 *
 * @author hal.hildebrand
 */
final class OwnershipNode implements OwnershipLog.Subscriber, ChoamOwnershipLog.Checkpointed {

    private static final int MAX_UNDECIDED   = 16;
    private static final int MAX_BATCH_BYTES = 256 * 1024;

    /** What a node does wrong on purpose, for the test that the simulation notices. */
    enum Fault {
        NONE,
        /** It goes on running an entity whose move it has proposed: the target begins behind. */
        RUNS_WHAT_IT_PROPOSED,
        /** It goes on running an entity that the log has given to another node. */
        RUNS_WHAT_IT_GAVE_AWAY,
        /** It does not take up an entity that the log gives it. */
        DROPS_WHAT_IT_IS_GIVEN
    }

    /** An entity in this node's store. */
    private static final class Body {
        /** The cell of the bubble that holds it; after a crossing it is no longer the one it is in. */
        private       TetreeKey<?> cell;
        private final Point3d      position;
        private final Vector3f     velocity;

        private Body(TetreeKey<?> cell, Point3d position, Vector3f velocity) {
            this.cell = cell;
            this.position = position;
            this.velocity = velocity;
        }

        private EntityState state() {
            return new EntityState(position, velocity, EntityType.PREY, 0, 0, null, null, null);
        }
    }

    /** What a node holds, seen between two blocks and two ticks. */
    record Glance(long height, byte[] maps, Map<String, OwnershipMap.Owned> owned, Set<String> running,
                  Set<String> created, int undecided, int outside) {
    }

    private final EntityHistory     history;
    private final Incarnation       incarnation;
    private final Digest            self;
    private final ChoamOwnershipLog log;
    private final Random            random;
    private final Fault             fault;
    private final CreatedEntities   creations = new CreatedEntities();
    private final Map<String, Body> store     = new HashMap<>();
    private final Set<String>       rejected  = new TreeSet<>();
    private final Set<BatchId>      ended     = ConcurrentHashMap.newKeySet();
    private final Map<BatchId, Long> submittedAt = new HashMap<>();
    private final List<Long>        decisions = new ArrayList<>();
    private       OwnershipMaps     maps      = new OwnershipMaps();
    private       Outbox            outbox;
    private       boolean           built;
    private       boolean           stopped;
    private       ApplyFailure      failure;
    private       long              tick;
    private volatile OwnershipSpace space;
    private volatile ChoamCluster.Node node;

    OwnershipNode(EntityHistory history, Incarnation incarnation, ChoamOwnershipLog log, long seed,
                  Fault fault) {
        this.history = history;
        this.incarnation = incarnation;
        this.self = incarnation.node();
        this.log = log;
        this.random = new Random(seed);
        this.fault = fault;
        this.outbox = Outbox.start(random.nextLong());
        log.subscribe(this);
        log.checkpointed(this);
    }

    /** The node of the cluster this one runs on, which is made after it: from here on it ticks. */
    void attach(ChoamCluster.Node node, OwnershipSpace space) {
        this.space = space;
        log.attach(node);
        this.node = node;
    }

    Incarnation incarnation() {
        return incarnation;
    }

    /** Creates an entity in this node's region; for a node whose run is open. */
    String create(Point3d position, Vector3f velocity) {
        log.lock().lock();
        try {
            var there = maps.placement().covering(space.cellAt(position)).orElseThrow();
            if (!there.node().equals(self)) {
                throw new IllegalArgumentException("not in the region of " + self);
            }
            var id = creations.create(maps);
            store.put(id, new Body(there.cell(), new Point3d(position), new Vector3f(velocity)));
            return id;
        } finally {
            log.lock().unlock();
        }
    }

    /** Stops ticking and applying, as a process that dies does: what is in memory is not used again. */
    void stop() {
        log.lock().lock();
        try {
            stopped = true;
        } finally {
            log.lock().unlock();
        }
    }

    boolean open() {
        log.lock().lock();
        try {
            return outbox.isOpen(self, maps);
        } finally {
            log.lock().unlock();
        }
    }

    /** How many moves of this node's wait for the log. */
    int movesUndecided() {
        log.lock().lock();
        try {
            return outbox.undecided().stream().mapToInt(b -> b.moves().size()).sum();
        } finally {
            log.lock().unlock();
        }
    }

    ApplyFailure failure() {
        log.lock().lock();
        try {
            return failure;
        } finally {
            log.lock().unlock();
        }
    }

    /** The nanoseconds from the first submission of each batch of this node's to its being applied here. */
    List<Long> decisions() {
        log.lock().lock();
        try {
            return List.copyOf(decisions);
        } finally {
            log.lock().unlock();
        }
    }

    Glance glance() {
        log.lock().lock();
        try {
            var running = new TreeSet<String>();
            var outside = 0;
            for (var each : store.entrySet()) {
                if (mayRun(each.getKey(), each.getValue())) {
                    running.add(each.getKey());
                }
                if (elsewhere(each.getValue()).isPresent()) {
                    outside++;
                }
            }
            return new Glance(maps.height(), maps.checkpoint(), Map.copyOf(maps.ownership().entities()), running,
                              creations.snapshot().ids(), outbox.undecided().size(), outside);
        } finally {
            log.lock().unlock();
        }
    }

    /**
     * One tick: run what may be run, then submit what there is to submit.
     *
     * @param seconds how far the entities move; none if 0, and then crossings already made are still handed over
     */
    void tick(double seconds) {
        var at = node;
        if (at == null) {
            return;
        }
        var view = ChoamCluster.members(at.view().getContext());
        List<Batch> submit;
        log.lock().lock();
        try {
            if (stopped || failure != null) {
                return;
            }
            tick++;
            build();
            if (seconds > 0) {
                move(seconds);
            }
            submit = decide(view, log.members());
        } finally {
            log.lock().unlock();
        }
        for (var batch : submit) {
            // a submission waits for another member, and the tick does not
            Thread.ofVirtual().start(() -> log.submit(batch).whenComplete((v, e) -> ended.add(batch.id())));
        }
    }

    private void move(double seconds) {
        var now = System.nanoTime();
        store.forEach((id, body) -> {
            if (!mayRun(id, body)) {
                return;
            }
            var begin = new Point3d(body.position);
            body.position.x = along(body.position.x, body.velocity.x, seconds, turned -> body.velocity.x = turned);
            body.position.y = along(body.position.y, body.velocity.y, seconds, turned -> body.velocity.y = turned);
            body.position.z = along(body.position.z, body.velocity.z, seconds, turned -> body.velocity.z = turned);
            history.step(id, incarnation, maps.ownership().version(id), begin, body.position, now);
            // into another bubble of this node: no batch
            maps.placement()
                .covering(space.cellAt(body.position))
                .filter(there -> there.node().equals(self))
                .ifPresent(there -> body.cell = there.cell());
        });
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

    private boolean mayRun(String id, Body body) {
        return switch (RunRule.mayRun(id, creations.contains(id), body.cell, view())) {
            case RUN -> true;
            case UNDECIDED -> fault == Fault.RUNS_WHAT_IT_PROPOSED;
            case OTHER_OWNER -> fault == Fault.RUNS_WHAT_IT_GAVE_AWAY;
            default -> false;
        };
    }

    private RunRule.NodeView view() {
        return new RunRule.NodeView(true, self, maps, outbox, rejected);
    }

    /** The bubble the body is in, if another node hosts it. */
    private Optional<SubmitRule.Crossing> elsewhere(Body body) {
        return maps.placement()
                   .covering(space.cellAt(body.position))
                   .filter(there -> !there.node().equals(self))
                   .map(there -> new SubmitRule.Crossing("", there.bubble(), body.state()));
    }

    private List<Batch> decide(Set<Digest> view, Set<Digest> choam) {
        var cells = new TreeMap<String, TetreeKey<?>>();
        var crossings = new ArrayList<SubmitRule.Crossing>();
        store.forEach((id, body) -> {
            cells.put(id, body.cell);
            elsewhere(body).ifPresent(
            c -> crossings.add(new SubmitRule.Crossing(id, c.targetBubble(), c.state())));
        });
        var over = Set.copyOf(ended);
        ended.removeAll(over);
        var decision = SubmitRule.decide(
        new SubmitRule.Inputs(view(), creations.snapshot(), cells, false, space.placement(), random.nextLong(), null,
                              tick, crossings, List.of(), List.of(), List.of(), List.of(), over, view, choam,
                              MAX_UNDECIDED, MAX_BATCH_BYTES));
        outbox = decision.outbox();
        var now = System.nanoTime();
        decision.submit().forEach(b -> submittedAt.putIfAbsent(b.id(), now));
        return decision.submit();
    }

    /** Once its run is open, a node that has started again takes up the entities the map gives it. */
    private void build() {
        if (built || !outbox.isOpen(self, maps)) {
            return;
        }
        built = true;
        maps.ownership().entities().forEach((id, owned) -> {
            if (owned.owner().equals(self)) {
                store.computeIfAbsent(id, missing -> body(owned));
            }
        });
    }

    private Body body(OwnershipMap.Owned owned) {
        var cell = maps.placement().get(owned.bubble()).orElseThrow().cell();
        return new Body(cell, owned.state().position(), owned.state().velocity());
    }

    @Override
    public void decided(Batch batch, long height) {
        if (stopped) {
            return;
        }
        var result = maps.apply(batch, height);
        outbox = outbox.report(batch.id(), result);
        if (result.status() == ApplyResult.Status.APPLIED && batch.id().node().equals(self)) {
            var since = submittedAt.remove(batch.id());
            if (since != null) {
                decisions.add(System.nanoTime() - since);
            }
        }
        for (var moved : result.moved()) {
            var id = moved.move().entityId();
            if (moved.now().owner().equals(self)) {
                if (fault != Fault.DROPS_WHAT_IT_IS_GIVEN) {
                    store.put(id, body(moved.now()));
                }
            } else if (moved.move().source().equals(self) && fault != Fault.RUNS_WHAT_IT_GAVE_AWAY) {
                store.remove(id);
            }
            if (RunRule.identifierRepeats(id, creations.contains(id), self, maps)) {
                rejected.add(id);
            }
        }
        build();
    }

    @Override
    public void failed(ApplyFailure cause) {
        failure = cause;
    }

    @Override
    public byte[] checkpoint() {
        return maps.checkpoint();
    }

    /** Delos 0.5.3 gives a checkpoint only to a node without state, so there is no store to bring to the new maps. */
    @Override
    public void restore(byte[] checkpoint, long height) {
        if (!store.isEmpty()) {
            throw new IllegalStateException("a checkpoint for a node that holds entities: " + self);
        }
        var before = maps;
        maps = OwnershipMaps.restore(checkpoint, height);
        outbox = outbox.restored(before, maps);
        build();
    }
}
