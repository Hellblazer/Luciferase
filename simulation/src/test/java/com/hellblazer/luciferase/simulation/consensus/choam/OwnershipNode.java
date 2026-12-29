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
import com.hellblazer.luciferase.simulation.consensus.ownership.ApplyResult;
import com.hellblazer.luciferase.simulation.consensus.ownership.Backup;
import com.hellblazer.luciferase.simulation.consensus.ownership.BackupAnswer;
import com.hellblazer.luciferase.simulation.consensus.ownership.BackupAsk;
import com.hellblazer.luciferase.simulation.consensus.ownership.BackupKept;
import com.hellblazer.luciferase.simulation.consensus.ownership.BackupTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.Backups;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.BatchId;
import com.hellblazer.luciferase.simulation.consensus.ownership.CreatedEntities;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.HandoverState;
import com.hellblazer.luciferase.simulation.consensus.ownership.HandoverStates;
import com.hellblazer.luciferase.simulation.consensus.ownership.Lease;
import com.hellblazer.luciferase.simulation.consensus.ownership.LeaseTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.NodeMessage;
import com.hellblazer.luciferase.simulation.consensus.ownership.Outbox;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipCodec;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipLog;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMap;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMaps;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionState;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionStates;
import com.hellblazer.luciferase.simulation.consensus.ownership.RunRule;
import com.hellblazer.luciferase.simulation.consensus.ownership.SilenceWatch;
import com.hellblazer.luciferase.simulation.consensus.ownership.SubmitRule;
import com.hellblazer.luciferase.simulation.consensus.ownership.Takeover;
import com.hellblazer.luciferase.simulation.consensus.ownership.Takeovers;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.DoubleSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * One node of an {@link OwnershipSimulation} or of an {@link OwnershipNodeMain}, from one start to its stop: it moves the entities that {@link RunRule}
 * lets it run, reports those that have left its region, and submits what {@link SubmitRule} says. The entities move by
 * themselves, in straight lines unless a {@link Steering} says otherwise, turning back at the faces of the world; no
 * test puts a crossing into a batch.
 * <p>
 * An entity goes on moving here while its move waits for the log, up to the distance limit. When this node applies the
 * decision it stops the entity and sends what it has of it to the new owner, over the {@link Mail}, and sends it again
 * now and then until the log says that it has come.
 * <p>
 * This is not the node of RDR-025's phase 3. It has no bubbles, ghosts or behaviours, and its tick holds the log's lock
 * while it decides, where phase 3's is to decide on a copy of the maps. It asks for no removals. A node that starts again
 * replays the log from its block store, opens a new run and takes over the regions of its earlier one; {@link #restore} is
 * reached only where a checkpoint is made.
 * <p>
 * With {@link Recovery} it has a lease, reports nodes that have fallen silent, and sends backups, so that the others take
 * over from a node that dies. Without, nobody does, and one that starts again goes on from the snapshots in the map.
 *
 * @author hal.hildebrand
 */
final class OwnershipNode implements OwnershipLog.Subscriber, ChoamOwnershipLog.Checkpointed {

    private static final Logger logger = LoggerFactory.getLogger(OwnershipNode.class);

    private static final int MAX_UNDECIDED   = 16;
    private static final int MAX_BATCH_BYTES = 256 * 1024;
    /** A state that the log still waits for is sent again after this many ticks. */
    private static final int SEND_AGAIN      = 10;
    /**
     * How far an entity may run outside its region with a move undecided, as a part of the edge of a bubble's cell: what
     * RDR-025, "Distance limit", works out for cells of 512 is 74.
     */
    private static final double LIMIT        = 74.0 / 512;

    /** What carries a state message from one node to another, late, more than once, or not at all. */
    @FunctionalInterface
    interface Mail {
        void send(Digest from, Digest target, byte[] message);
    }

    /** Says how an entity goes on at each step. */
    @FunctionalInterface
    interface Steering {
        /** Straight on. */
        Steering NONE = (entityId, at, current, seconds) -> current;

        /** @return the velocity for the next step, which takes these seconds; {@code current} is not changed */
        Vector3f velocity(String entityId, Point3d at, Vector3f current, double seconds);
    }

    /** The times of what the nodes do so that others can take over from one that dies. */
    record Recovery(LeaseTimes lease, BackupTimes backups) {
        static final Recovery DEFAULT = new Recovery(LeaseTimes.DEFAULT, BackupTimes.DEFAULT);
    }

    /** What a node does wrong on purpose, for the test that the simulation notices. */
    enum Fault {
        NONE,
        /** It runs an entity from the snapshot in the log, without the state it is to wait for. */
        STARTS_BEFORE_THE_STATE_HAS_COME,
        /** It goes on running an entity that the log has given to another node. */
        RUNS_WHAT_IT_GAVE_AWAY,
        /** It does not take up an entity that the log gives it. */
        DROPS_WHAT_IT_IS_GIVEN,
        /** After it has started again, it takes entities up at another place than the log says. */
        STARTS_AGAIN_ELSEWHERE,
        /** It runs its entities on when its lease is over. */
        RUNS_WITHOUT_A_LEASE
    }

    /** An entity in this node's store. */
    private static final class Body {
        /** The cell of the bubble that holds it; after a crossing it is no longer the one it is in. */
        private       TetreeKey<?> cell;
        private final Point3d      position;
        private final Vector3f     velocity;
        /** How far it has run since it left this node's region; 0 while it is inside. */
        private       double       beyond;
        /** Whether it is still as the map's snapshot has it: the node has neither its state nor run it. */
        private       boolean      copy;

        private Body(TetreeKey<?> cell, Point3d position, Vector3f velocity) {
            this.cell = cell;
            this.position = position;
            this.velocity = velocity;
        }

        private EntityState state() {
            return new EntityState(position, velocity, EntityType.PREY, 0, 0, null, null, null);
        }

        private void goOnFrom(EntityState state) {
            position.set(state.position());
            velocity.set(state.velocity());
            copy = false;
        }
    }

    /**
     * What a node holds, seen between two blocks and two ticks.
     *
     * @param outside the nodes in whose regions entities that this one runs are, one for each
     * @param ticked  whether it has ticked since the last batch was applied
     * @param hosts   the nodes that have a region, by the maps
     */
    record Glance(long height, byte[] maps, Map<String, OwnershipMap.Owned> owned, Set<String> running,
                  Set<String> created, int undecided, List<Digest> outside, boolean ticked, Set<Digest> hosts) {
    }

    private final EntitySteps       history;
    private final Digest            self;
    private final ChoamOwnershipLog log;
    private final Random            random;
    private final Fault             fault;
    private final Mail              mail;
    private final Steering          steering;
    private final HandoverStates    states;
    private final RegionStates      regions;
    /** These three are null if the nodes do not take over from one another. */
    private final Lease             lease;
    private final SilenceWatch      watch;
    private final Backups           backups;
    /** What has come of the backups and is not taken in. */
    private final ConcurrentLinkedQueue<Letter> letters = new ConcurrentLinkedQueue<>();
    private final CreatedEntities   creations = new CreatedEntities();
    private final Map<String, Body> store     = new HashMap<>();
    private final Set<String>       rejected  = new TreeSet<>();
    private final Set<BatchId>      ended     = ConcurrentHashMap.newKeySet();
    /** State messages that have come and are not taken in: the newest of each entity from each sender. */
    private final Map<Came, HandoverState> came = new ConcurrentHashMap<>();
    private final Map<BatchId, Long> submittedAt = new HashMap<>();
    private final List<Long>        decisions = new ArrayList<>();
    /** The node whose moves a test has this one keep from the log, if any, and the batch so kept. */
    private       Digest            keepingMovesTo;
    private       BatchId           kept;
    private       int               withdrawn;
    /** The run of each node's last batch. */
    private final Map<Digest, Long> heard     = new HashMap<>();
    private       OwnershipMaps     maps      = new OwnershipMaps();
    /** Whether the node says nothing only to be heard. */
    private volatile boolean        quiet;
    /** Whether the node may run anything, as of the last look at the clock. */
    private       boolean           leased    = true;
    private volatile Incarnation    incarnation;
    private       Outbox            outbox;
    private       boolean           built;
    private       boolean           stopped;
    private       ApplyFailure      failure;
    private       long              tick;
    private       long              tickOfLastBatch;
    private volatile OwnershipSpace space;
    private volatile GroupMember node;

    OwnershipNode(EntitySteps history, Incarnation incarnation, ChoamOwnershipLog log, long seed,
                  Fault fault, Mail mail) {
        this(history, incarnation, log, seed, fault, mail, Steering.NONE, null);
    }

    OwnershipNode(EntitySteps history, Incarnation incarnation, ChoamOwnershipLog log, long seed,
                  Fault fault, Mail mail, Steering steering, Recovery recovery) {
        this.steering = steering;
        this.history = history;
        this.incarnation = incarnation;
        this.self = incarnation.node();
        this.log = log;
        this.random = new Random(seed);
        this.fault = fault;
        this.mail = mail;
        this.states = new HandoverStates(self);
        this.regions = new RegionStates(self);
        this.lease = recovery == null ? null : new Lease(self, recovery.lease(), Clock.system());
        this.watch = recovery == null ? null : new SilenceWatch(self, recovery.lease(), Clock.system());
        this.backups = recovery == null ? null : new Backups(self, recovery.backups(), Clock.system());
        this.outbox = Outbox.start(random.nextLong());
        history.opened(incarnation, outbox.run());
        log.subscribe(this);
        log.checkpointed(this);
    }

    /** The member of the group this node runs on, which is made after it: from here on it ticks. */
    void attach(GroupMember node, OwnershipSpace space) {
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
            if (!has(there.bubble())) {
                throw new IllegalArgumentException("not in the region of " + self);
            }
            var id = creations.create(maps);
            store.put(id, new Body(there.cell(), new Point3d(position), new Vector3f(velocity)));
            return id;
        } finally {
            log.lock().unlock();
        }
    }

    /**
     * The next batch of this node's with a move to {@code target} does not get to the log: it stays undecided until
     * {@link #submitTheBatchKept}, so that the node can be seen to withdraw its moves.
     */
    void keepOneBatchOfMovesTo(Digest target) {
        log.lock().lock();
        try {
            keepingMovesTo = target;
        } finally {
            log.lock().unlock();
        }
    }

    boolean keptABatch() {
        log.lock().lock();
        try {
            return kept != null;
        } finally {
            log.lock().unlock();
        }
    }

    /** The batch kept is submitted again, as one whose submission has ended is. */
    void submitTheBatchKept() {
        log.lock().lock();
        try {
            keepingMovesTo = null;
            if (kept != null) {
                ended.add(kept);
                kept = null;
            }
        } finally {
            log.lock().unlock();
        }
    }

    /** How many withdrawals of this node's have taken effect. */
    int withdrawn() {
        log.lock().lock();
        try {
            return withdrawn;
        } finally {
            log.lock().unlock();
        }
    }

    private boolean keep(Batch batch) {
        if (keepingMovesTo == null || kept != null
            || batch.moves().stream().noneMatch(m -> hostOf(m.targetBubble()).equals(keepingMovesTo))) {
            return false;
        }
        kept = batch.id();
        return true;
    }

    private Digest hostOf(UUID region) {
        return maps.placement().get(region).orElseThrow().node();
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

    /** As {@link #stop()}, if a move of this node's waits for the log at that moment; returns whether one does. */
    boolean stopWhileCrossing() {
        log.lock().lock();
        try {
            stopped |= movesUndecided() > 0;
            return stopped;
        } finally {
            log.lock().unlock();
        }
    }

    /**
     * From here on the node submits nothing only to renew its lease, and calls nobody silent, so that the log comes to
     * rest: for the end of a run, less than a lease before it.
     */
    void quiet() {
        quiet = true;
    }

    /** Forget the times taken so far. */
    void beginMeasuring() {
        log.lock().lock();
        try {
            decisions.clear();
            submittedAt.clear();
        } finally {
            log.lock().unlock();
        }
    }

    /** How many batches were submitted and have no time in {@link #decisions}, being undecided, or were when it stopped. */
    int untimed() {
        log.lock().lock();
        try {
            return submittedAt.size();
        } finally {
            log.lock().unlock();
        }
    }

    /** Whether its run is open and it has all its regions; one that has started again gets them from its earlier run. */
    boolean open() {
        log.lock().lock();
        try {
            return outbox.isOpen(self, maps) && maps.placement()
                                                    .entries()
                                                    .stream()
                                                    .filter(e -> e.node().equals(self))
                                                    .allMatch(e -> has(e.bubble()));
        } finally {
            log.lock().unlock();
        }
    }

    /** Whether each of these nodes has opened a run, now or before, as far as this node has applied the log. */
    boolean opened(Collection<Digest> nodes) {
        log.lock().lock();
        try {
            return nodes.stream().allMatch(n -> maps.ownership().node(n).isPresent());
        } finally {
            log.lock().unlock();
        }
    }

    /** As {@link #decisions}, forgetting them: for a node that runs for days. */
    List<Long> takeDecisions() {
        log.lock().lock();
        try {
            var taken = List.copyOf(decisions);
            decisions.clear();
            return taken;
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
            var outside = new ArrayList<Digest>();
            for (var each : store.entrySet()) {
                if (mayRun(each.getKey(), each.getValue(), 0)) {
                    running.add(each.getKey());
                    elsewhere(each.getValue()).ifPresent(there -> outside.add(there.node()));
                }
            }
            return new Glance(maps.height(), maps.checkpoint(), Map.copyOf(maps.ownership().entities()), running,
                              creations.snapshot().ids(), outbox.undecided().size(), outside, tick > tickOfLastBatch,
                              maps.placement().entries().stream().map(e -> e.node())
                                  .collect(Collectors.toSet()));
        } finally {
            log.lock().unlock();
        }
    }

    /**
     * One tick: run what may be run, then submit what there is to submit.
     *
     * @param seconds how far the entities move, asked for under the lock. If 0 they stand still, but each is still
     *                stepped, so that its place is checked, and crossings already made are still handed over
     */
    void tick(DoubleSupplier seconds) {
        var at = node;
        if (at == null) {
            return;
        }
        var view = ChoamCluster.members(at.view().getContext());
        List<Batch> submit;
        var mails = new ArrayList<Backups.Send>();
        log.lock().lock();
        try {
            if (stopped || failure != null) {
                return;
            }
            tick++;
            look();
            readLetters().forEach(mails::add);
            goOn();
            move(seconds.getAsDouble());
            if (backups != null && outbox.isOpen(self, maps) && backups.due(outbox.run())) {
                var residents = residents(maps);
                mails.addAll(backups.made(regions.backup(tick, maps, outbox.run(),
                                                         r -> residents.getOrDefault(r, List.of()), states), view));
            }
            submit = decide(view, log.members()).stream().filter(b -> !keep(b)).toList();
            if (backups != null) {
                mails.addAll(backups.asks(view));
            }
            if (tick % SEND_AGAIN == 0) {
                send(id -> true);
            }
        } finally {
            log.lock().unlock();
        }
        post(mails);
        for (var batch : submit) {
            // a submission waits for another member, and the tick does not
            Thread.ofVirtual().start(() -> log.submit(batch).whenComplete((v, e) -> ended.add(batch.id())));
        }
    }

    /** Under the lock: may the node still run its entities? */
    private void look() {
        leased = lease == null || fault == Fault.RUNS_WITHOUT_A_LEASE || lease.held(maps) && !backups.alone();
    }

    /** Not under the lock: a backup has the states of all the node's entities. */
    private void post(List<Backups.Send> mails) {
        mails.forEach(m -> Thread.ofVirtual().start(() -> mail.send(self, m.target(),
                                                                    OwnershipCodec.encodeMessage(m.message()))));
    }

    /** A message on backups, from the node that the connection says it is from. */
    private record Letter(Digest from, NodeMessage message) {
    }

    /** Under the lock: take in what has come on backups. */
    private List<Backups.Send> readLetters() {
        var answers = new ArrayList<Backups.Send>();
        for (var letter = letters.poll(); letter != null; letter = letters.poll()) {
            var from = letter.from();
            switch (letter.message()) {
                case Backup backup -> answers.addAll(backups.keep(from, backup, maps));
                case BackupKept kept -> backups.kept(from, kept);
                case BackupAsk ask -> answers.addAll(backups.asked(from, ask, maps));
                case BackupAnswer answer -> backups.answered(from, answer);
                case HandoverState state -> throw new IllegalStateException("no letter: " + state);
            }
        }
        return answers;
    }

    private void move(double seconds) {
        var now = System.nanoTime();
        store.forEach((id, body) -> {
            var velocity = steering.velocity(id, body.position, body.velocity, seconds);
            var step = velocity.length() * seconds;
            if (!mayRun(id, body, step)) {
                return;
            }
            body.copy = false;
            body.velocity.set(velocity);
            var begin = new Point3d(body.position);
            body.position.x = along(body.position.x, body.velocity.x, seconds, turned -> body.velocity.x = turned);
            body.position.y = along(body.position.y, body.velocity.y, seconds, turned -> body.velocity.y = turned);
            body.position.z = along(body.position.z, body.velocity.z, seconds, turned -> body.velocity.z = turned);
            history.step(id, incarnation, maps.ownership().version(id), begin, body.position, now);
            var there = maps.placement().covering(space.cellAt(body.position));
            if (there.isPresent() && has(there.get().bubble())) {
                body.cell = there.get().cell(); // into another bubble of this node: no batch
                body.beyond = 0;
            } else {
                body.beyond += step;
            }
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

    /** @param step how far the entity would go now */
    private boolean mayRun(String id, Body body, double step) {
        boolean atLimit = step > 0 && body.beyond + step > LIMIT * space.cellEdge();
        return switch (RunRule.mayRun(id, creations.contains(id), body.cell, atLimit, view())) {
            case RUN -> true;
            case AWAITED -> fault == Fault.STARTS_BEFORE_THE_STATE_HAS_COME;
            case OTHER_OWNER -> fault == Fault.RUNS_WHAT_IT_GAVE_AWAY;
            default -> false;
        };
    }

    private RunRule.NodeView view() {
        return new RunRule.NodeView(true, self, maps, outbox, states, regions, rejected, leased);
    }

    /** Whether this node hosts the region and has its state. */
    private boolean has(UUID region) {
        return RunRule.hosts(region, view()) && regions.has(region, maps.placement().hosting(region).orElseThrow());
    }

    /** What the store holds of a region, with the versions that these maps have. */
    private List<RegionState.Resident> residents(UUID region, OwnershipMaps of) {
        return residents(of).getOrDefault(region, List.of());
    }

    private Map<UUID, List<RegionState.Resident>> residents(OwnershipMaps of) {
        var residents = new HashMap<UUID, List<RegionState.Resident>>();
        store.forEach((id, body) -> of.placement().covering(body.cell).ifPresent(there -> {
            var version = of.ownership().version(id);
            residents.computeIfAbsent(there.bubble(), r -> new ArrayList<>())
                     .add(new RegionState.Resident(id, version, body.state(),
                                                   outbox.freezes(id, version, of) || regions.removed(id)));
        }));
        return residents;
    }

    /** The regions of closed runs that this node is to hand out now: once it has asked the others for a backup. */
    private List<Takeover> takeovers(Set<Digest> view) {
        if (!outbox.isOpen(self, maps)) {
            return List.of();
        }
        var takeovers = new ArrayList<Takeover>();
        for (var due : Takeovers.due(self, maps)) {
            var targets = due.node().equals(self) ? List.of(self) : Takeovers.receivers(maps, view);
            if (targets.isEmpty()) {
                continue;
            }
            if (backups == null) {
                takeovers.add(Takeovers.of(due, maps, null, targets));
            } else {
                backups.forTakeover(due, maps, view)
                       .ifPresent(found -> takeovers.add(Takeovers.of(due, maps, found.backup(), targets)));
            }
        }
        return takeovers;
    }

    /** The entry of the bubble the body is in, if another node hosts it. */
    private Optional<PlacementEntry> elsewhere(Body body) {
        return maps.placement().covering(space.cellAt(body.position)).filter(there -> !there.node().equals(self));
    }

    private List<Batch> decide(Set<Digest> view, Set<Digest> choam) {
        var cells = new TreeMap<String, TetreeKey<?>>();
        var crossings = new ArrayList<SubmitRule.Crossing>();
        store.forEach((id, body) -> {
            cells.put(id, body.cell);
            elsewhere(body).ifPresent(
            there -> crossings.add(new SubmitRule.Crossing(id, there.bubble(), body.state())));
        });
        var over = Set.copyOf(ended);
        ended.removeAll(over);
        var decision = SubmitRule.decide(
        new SubmitRule.Inputs(view(), creations.snapshot(), cells, false, space.placement(), random.nextLong(), null,
                              tick, crossings, List.of(), takeovers(view), backups == null ? null : backups.confirmed(outbox.run()),
                              lease != null && !quiet && lease.beatDue(),
                              watch == null || quiet ? List.of() : watch.silent(maps), over,
                              view, choam,
                              MAX_UNDECIDED, MAX_BATCH_BYTES));
        if (decision.outbox().run() != outbox.run()) {
            history.opened(incarnation, decision.outbox().run());
        }
        outbox = decision.outbox();
        if (lease != null) {
            lease.submitting(decision.submit());
            watch.submitting(decision.submit());
        }
        var now = System.nanoTime();
        decision.submit().forEach(b -> submittedAt.putIfAbsent(b.id(), now));
        return decision.submit();
    }

    /** Under the lock: take up the regions and the entities that the maps now let this node go on with. */
    private void goOn() {
        if (backups != null) {
            for (var wait : regions.missing(maps, outbox.run())) {
                var backup = backups.forRegion(wait);
                if (backup != null) {
                    regions.receive(backup);
                }
            }
        }
        for (var region : regions.takeUp(maps, outbox.run())) {
            var cell = maps.placement().get(region.region()).orElseThrow().cell();
            region.entities().forEach(e -> store.put(e.entityId(), body(cell, e.state())));
            creations.came(region);
            states.came(region, maps);
            built = false;
        }
        build();
        takeUp();
    }

    /** The entities that the map has in the regions whose state the node has, if they are not in its store. */
    private void build() {
        if (built || !outbox.isOpen(self, maps)) {
            return;
        }
        built = true;
        maps.ownership().entities().forEach((id, owned) -> {
            if (owned.owner().equals(self) && has(owned.bubble())) {
                store.computeIfAbsent(id, missing -> body(owned));
            }
        });
    }

    /**
     * A state message has come, from the node that the connection says it is from. One that cannot be read is dropped:
     * the node goes on, and the entity waits (RDR-025, "The state message").
     */
    void receive(Digest from, byte[] message) {
        HandoverState state;
        try {
            switch (OwnershipCodec.decodeMessage(message)) {
                case HandoverState it -> state = it;
                case NodeMessage other -> {
                    if (backups != null) {
                        letters.add(new Letter(from, other)); // the next tick reads it
                    }
                    return;
                }
            }
        } catch (RuntimeException e) {
            logger.warn("{} dropped a message of {} bytes from: {}", self, message.length, from, e);
            return;
        }
        came.merge(new Came(from, state.entityId()), state, (was, is) -> is.version() >= was.version() ? is : was);
        // The connection's thread does not wait for the lock. To take states up goes through all of them, and a sender
        // sends each again until the log says that it has come: a node that got behind had thousands of messages waiting
        // for the lock, and neither its ticks nor its log went on. What is left here is taken in by the next message,
        // tick or block that has the lock. A message does not go ahead of a thread that already waits for it.
        var lock = log.lock();
        if (!lock.hasQueuedThreads() && lock.tryLock()) {
            try {
                if (stopped || failure != null) {
                    came.clear();
                } else {
                    takeUp();
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /** How many state messages have come and are not taken in. */
    int statesToTakeIn() {
        return came.size();
    }

    private record Came(Digest from, String entityId) {
    }

    /**
     * Under the lock: take in all the states that have come, and go on with the entities whose states have come from
     * where their sources stopped them. A state that says "removed" holds nothing to go on from: the entity does not run,
     * and {@link #decide} submits its removal and no arrival.
     */
    private void takeUp() {
        for (var key : came.keySet()) {
            var state = came.remove(key);
            if (state != null) {
                states.receive(key.from(), state, maps);
            }
        }
        for (HandoverState state : states.takeUp(maps)) {
            if (!state.removed() && fault != Fault.DROPS_WHAT_IT_IS_GIVEN) {
                var id = state.entityId();
                // after a checkpoint the store has no entity until build()
                store.computeIfAbsent(id, missing -> body(maps.ownership().owned(id).orElseThrow()))
                     .goOnFrom(state.state());
            }
        }
    }

    private void send(Predicate<String> entities) {
        states.toSend(maps)
              .stream()
              .filter(s -> entities.test(s.message().entityId()))
              .forEach(s -> mail.send(self, s.target(), OwnershipCodec.encodeMessage(s.message())));
    }

    private Body body(OwnershipMap.Owned owned) {
        var body = body(maps.placement().get(owned.bubble()).orElseThrow().cell(), owned.state());
        body.copy = true;
        return body;
    }

    private Body body(TetreeKey<?> cell, EntityState state) {
        var position = state.position();
        if (fault == Fault.STARTS_AGAIN_ELSEWHERE && incarnation.start() > 0) {
            position = new Point3d(position.y, position.z, position.x);
        }
        return new Body(cell, position, state.velocity());
    }

    @Override
    public void decided(Batch batch, long height) {
        if (stopped) {
            return;
        }
        tickOfLastBatch = tick;
        var result = maps.apply(batch, height);
        regions.applied(result, maps, outbox.run(), region -> residents(region, maps), states);
        states.applied(batch.id(), result, outbox, this::state);
        boolean ofThisRun = batch.id().node().equals(self) && batch.id().run() == outbox.run();
        if (backups != null) {
            if (ofThisRun && result.status() == ApplyResult.Status.APPLIED) {
                backups.applied(outbox.run());
            }
            backups.applied(maps);
            result.evicted().forEach(e -> history.over(e.node(), e.run()));
            if (result.status() == ApplyResult.Status.APPLIED) {
                var before = heard.put(batch.id().node(), batch.id().run());
                if (before != null && before != batch.id().run()) {
                    history.over(batch.id().node(), before);
                }
            }
        }
        outbox = outbox.report(batch.id(), result);
        result.settled().forEach(s -> history.settled(s.entityId(), s.awaited().version(), s.released()));
        if (result.status() == ApplyResult.Status.APPLIED && batch.id().node().equals(self)) {
            var since = submittedAt.remove(batch.id());
            if (since != null) {
                decisions.add(System.nanoTime() - since);
            }
        }
        for (var change : result.regions()) {
            if (change.moved() && !RunRule.hosts(change.region(), view())) {
                residents(change.region(), maps).forEach(e -> {
                    store.remove(e.entityId());
                    creations.went(e.entityId());
                });
            }
        }
        for (var moved : result.moved()) {
            var id = moved.move().entityId();
            var now = moved.now();
            history.moved(id, now.version(), now.state().position(), now.awaited() != null);
            boolean toItself = ofThisRun && moved.from().equals(self) && now.owner().equals(self);
            if (toItself) {
                withdrawn++; // no region changes hands while a move waits here, so it is nothing else
            }
            if (now.owner().equals(self)) {
                // a withdrawal: the entity never stopped here. Not so in the blocks of an earlier start, which come again
                boolean ranOn = toItself && now.awaited() == null && store.containsKey(id);
                if (!ranOn && !has(now.bubble())) {
                    store.remove(id); // built with its region
                } else if (!ranOn && fault != Fault.DROPS_WHAT_IT_IS_GIVEN) {
                    store.put(id, body(now));
                }
            } else if (moved.from().equals(self) && fault != Fault.RUNS_WHAT_IT_GAVE_AWAY) {
                store.remove(id);
            }
            if (RunRule.identifierRepeats(id, creations.contains(id), self, maps)) {
                rejected.add(id);
            }
        }
        for (var settled : result.settled()) {
            // a takeover puts what the source's backup had into the map: the copy made at the move is older
            var body = settled.released() ? store.get(settled.entityId()) : null;
            if (body != null && body.copy) {
                store.put(settled.entityId(), body(maps.ownership().owned(settled.entityId()).orElseThrow()));
            }
        }
        if (maps.ownership().isClosed(self, outbox.run())) {
            runEnded();
        }
        look();
        goOn();
        // Only the states of these moves: those held from before go out again with the ticks. A node that is away has many.
        var gone = result.moved().stream().filter(m -> m.from().equals(self)).map(m -> m.move().entityId())
                        .collect(Collectors.toSet());
        if (!gone.isEmpty()) {
            send(gone::contains);
        }
    }

    /** What the run had is gone with it, as if the process had started again. */
    private void runEnded() {
        states.clear();
        regions.clear();
        creations.clear();
        store.clear();
        built = false;
        incarnation = new Incarnation(self, incarnation.start() + 1);
    }

    private EntityState state(String entityId) {
        var body = store.get(entityId);
        return body == null ? null : body.state();
    }

    @Override
    public void failed(ApplyFailure cause) {
        failure = cause;
    }

    @Override
    public byte[] checkpoint() {
        return maps.checkpoint();
    }

    /** Delos gives a checkpoint only to a node without state, so there is no store to bring to the new maps. */
    @Override
    public void restore(byte[] checkpoint, long height) {
        if (!store.isEmpty()) {
            throw new IllegalStateException("a checkpoint for a node that holds entities: " + self);
        }
        var before = maps;
        maps = OwnershipMaps.restore(checkpoint, height);
        // the moves before it are not applied here
        maps.ownership().entities().forEach((id, owned) -> {
            history.moved(id, owned.version(), owned.state().position(), owned.awaited() != null);
            if (owned.awaited() == null) {
                history.settled(id, owned.version(), false);
            }
        });
        regions.restored(before, maps, outbox.run(), region -> residents(region, before), states);
        states.restored(before, maps, outbox, this::state);
        outbox = outbox.restored(before, maps);
        if (maps.ownership().isClosed(self, outbox.run())) {
            runEnded();
        }
        built = false;
        goOn();
    }
}
