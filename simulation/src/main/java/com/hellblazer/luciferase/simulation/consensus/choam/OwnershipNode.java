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
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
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
import com.hellblazer.luciferase.simulation.consensus.ownership.Handovers;
import com.hellblazer.luciferase.simulation.consensus.ownership.Lease;
import com.hellblazer.luciferase.simulation.consensus.ownership.LeaseTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.NodeMessage;
import com.hellblazer.luciferase.simulation.consensus.ownership.Outbox;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipCodec;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipLog;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMap;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipMaps;
import com.hellblazer.luciferase.simulation.consensus.ownership.PlacementEntry;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionAsk;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionGiven;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionMove;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionShares;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionState;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionStates;
import com.hellblazer.luciferase.simulation.consensus.ownership.RegionsToGive;
import com.hellblazer.luciferase.simulation.consensus.ownership.RunRule;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavePart;
import com.hellblazer.luciferase.simulation.consensus.ownership.SaveTimer;
import com.hellblazer.luciferase.simulation.consensus.ownership.SaveTimes;
import com.hellblazer.luciferase.simulation.consensus.ownership.SavedWorld;
import com.hellblazer.luciferase.simulation.consensus.ownership.SilenceWatch;
import com.hellblazer.luciferase.simulation.consensus.ownership.SubmitRule;
import com.hellblazer.luciferase.simulation.consensus.ownership.Reports;
import com.hellblazer.luciferase.simulation.consensus.ownership.Summaries;
import com.hellblazer.luciferase.simulation.consensus.ownership.Takeover;
import com.hellblazer.luciferase.simulation.consensus.ownership.Takeovers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3d;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * One node of a world that several nodes share through one log, from one start to its stop: it has its {@link NodeWorld}
 * run the entities that {@link RunRule} lets it run, reports those that have left its region, and submits what
 * {@link SubmitRule} says. The world has the entities and moves them; the node says which of them may run, and brings
 * them from node to node.
 * <p>
 * An entity goes on moving here while its move waits for the log, up to the distance limit. When this node applies the
 * decision it stops the entity and sends what it has of it to the new owner, over the {@link Mail}, and sends it again
 * now and then until the log says that it has come.
 * <p>
 * Of RDR-025's phase 3 this lacks several parts: its tick holds the log's lock while it decides, where phase 3's is to
 * decide on a copy of the maps, and it takes no reassignment of a lost node's entities from an operator. A node that starts again replays the log
 * from its block store and opens a new run; {@link #restore} is reached only where a checkpoint is made.
 * <p>
 * With {@link Recovery} it has a lease, reports nodes that have fallen silent, and sends backups, so that the others take
 * over from a node that dies. Without, nobody does, and one that starts again goes on from the snapshots in the map.
 * <p>
 * The world can be saved while it runs, and stopped with a last save ({@link #save}, {@link #standStill}). A new cluster
 * can begin from a save ({@link #attach(Supplier, List, SavedWorld)}): each node fills the regions that it hosts, and
 * nothing runs before the log has a confirmed backup of all of them.
 * <p>
 * An operator can have it give regions to other nodes while all of them run ({@link #give}, {@link #empty}), and have a
 * node get as many as the others have ({@link #fill}): one that comes back after a takeover has none.
 *
 * @author hal.hildebrand
 */
public final class OwnershipNode implements OwnershipLog.Subscriber, NodeLog.Checkpointed {

    private static final Logger logger = LoggerFactory.getLogger(OwnershipNode.class);

    private static final int MAX_UNDECIDED   = 16;
    private static final int MAX_BATCH_BYTES = 256 * 1024;
    /** A state that the log still waits for is sent again after this many ticks. */
    private static final int SEND_AGAIN      = 10;
    /** For so long a node asks others for the regions that an operator wants moved. */
    private static final Duration ASK_FOR    = Duration.ofSeconds(30);
    /**
     * How far an entity may run outside its region with a move undecided, as a part of the edge of a bubble's cell: what
     * RDR-025, "Distance limit", works out for cells of 512 is 74.
     */
    private static final double LIMIT        = 74.0 / 512;

    /** What carries a state message from one node to another, late, more than once, or not at all. */
    @FunctionalInterface
    public interface Mail {
        void send(Digest from, Digest target, byte[] message);
    }

    /** Told of what the log says as the node applies it, under the lock. */
    public interface Watch {
        /** Told of nothing. */
        Watch NONE = new Watch() {
        };

        /** From here on this is the node's run. The first is that of the start; another follows when the log has ended it. */
        default void opened(long run) {
        }

        /**
         * The node applied a move.
         *
         * @param version  the entity's version after it
         * @param snapshot where the entity was when the move was proposed
         * @param awaited  whether the log waits for the entity's state from then on
         */
        default void moved(String entityId, long version, Point3d snapshot, boolean awaited) {
        }

        /**
         * The node applied an arrival or a release: the log no longer waits for the state.
         *
         * @param version  the version for which the state was awaited
         * @param released whether that is because the source has lost it
         */
        default void settled(String entityId, long version, boolean released) {
        }

        /**
         * This node has stopped the entity because the log gave its region to that node, which goes on from here at the
         * same version. Told before the state is sent.
         */
        default void given(String entityId, long version, Digest to) {
        }

        /**
         * The node applied the end of a run, its node being evicted or having begun another: others may go on with what
         * it had. A node without {@link Recovery} does not say so.
         */
        default void over(Digest node, long run) {
        }

        /**
         * The node applied a save mark, and this is its part of the save. To write it down is for another thread: the
         * log and the node wait for the return from here. A node whose run is not open then has no part.
         */
        default void saved(SavePart part) {
        }
    }

    /** The times of what the nodes do so that others can take over from one that dies. */
    public record Recovery(LeaseTimes lease, BackupTimes backups) {
        public static final Recovery DEFAULT = new Recovery(LeaseTimes.DEFAULT, BackupTimes.DEFAULT);
    }

    /** An entity that the world has, as the node knows it. */
    private final class Held {
        /** The cell of the region that holds it; after a crossing it is no longer the one it is in. */
        private TetreeKey<?> cell;
        /** The cell it is in, or null if it has not been looked up since it came. */
        private TetreeKey<?> at;
        /** How far it has run since it left this node's region; 0 while it is inside. */
        private double       beyond;
        /** Whether it is still as the map's snapshot has it: the node has neither its state nor run it. */
        private boolean      copy;

        private Held(TetreeKey<?> cell) {
            this.cell = cell;
        }

        private Optional<PlacementEntry> there(String id) {
            if (at == null) {
                at = world.cellAt(world.state(id).position());
            }
            return maps.placement().covering(at);
        }
    }

    /**
     * What a node holds, seen between two blocks and two ticks.
     *
     * @param outside the nodes in whose regions entities that this one runs are, one for each
     * @param ticked  whether it has ticked since the last batch was applied
     * @param hosts   the nodes that have a region, by the maps
     */
    public record Glance(long height, byte[] maps, Map<String, OwnershipMap.Owned> owned, Set<String> running,
                  Set<String> created, int undecided, List<Digest> outside, boolean ticked, Set<Digest> hosts) {
    }

    private final Watch             watcher;
    private final Digest            self;
    private final NodeLog           log;
    private final NodeWorld         world;
    private final Random            random;
    private final Clock             clock;
    private final Mail              mail;
    private final HandoverStates    states;
    private final RegionStates      regions;
    /** The regions that the node is to give to others. */
    private final RegionsToGive     toGive;
    /** What an operator has asked other nodes for, through this one. */
    private final List<Wanted>      wanted    = new ArrayList<>();
    /** These three are null if the nodes do not take over from one another. */
    private final Lease             lease;
    private final SilenceWatch      watch;
    private final Backups           backups;
    /** What has come of the backups and is not taken in. */
    private final ConcurrentLinkedQueue<Letter> letters = new ConcurrentLinkedQueue<>();
    private final CreatedEntities   creations;
    /** Each entity that the world has. */
    private final Map<String, Held> store     = new HashMap<>();
    /** Those of them that the world has asked to remove. */
    private final Set<String>       dying     = new TreeSet<>();
    private final Set<String>       rejected  = new TreeSet<>();
    private final Set<BatchId>      ended     = ConcurrentHashMap.newKeySet();
    /** State messages that have come and are not taken in: the newest of each entity from each sender. */
    private final Map<Came, HandoverState> came = new ConcurrentHashMap<>();
    private final Map<BatchId, Long> submittedAt = new HashMap<>();
    private final List<Long>        decisions = new ArrayList<>();
    private       int               withdrawn;
    /** The run of each node's last batch. */
    private final Map<Digest, Long> heard     = new HashMap<>();
    private       OwnershipMaps     maps      = new OwnershipMaps();
    /** Whether the node says nothing only to be heard. */
    private volatile boolean        quiet;
    /** Whether the node may run anything, as of the last look at the clock. */
    private       boolean           leased    = true;
    private       Outbox            outbox;
    private       boolean           built;
    private       boolean           stopped;
    private       ApplyFailure      failure;
    private       long              tick;
    private       long              tickOfLastBatch;
    /** The regions as they are at first, for the node that opens the log. */
    private volatile List<PlacementEntry>  seed;
    /** The save that the world begins from, or null. */
    private       SavedWorld        load;
    /** Its entities by the region that they go to; made when the first region is filled. */
    private       Map<UUID, List<String>> toLoad;
    /** The regions that this run has filled from it. */
    private final Set<UUID>         filled    = new TreeSet<>();
    /** Null if the world is not saved by itself. */
    private final SaveTimer         saves;
    /** The mark that this node has been asked to put into the log and has not applied. */
    private       Batch.Mark        markAsked = Batch.Mark.NONE;
    private volatile Supplier<Set<Digest>> view;

    /**
     * @param world    has the entities
     * @param mail     carries what this node sends to others; they give it to their {@link #receive}
     * @param recovery how the nodes take over from one that dies, alike on all of them; null if they do not
     * @param seed     of the numbers of the node's runs, another one at each start
     */
    public OwnershipNode(Digest self, NodeLog log, NodeWorld world, Mail mail, Recovery recovery, long seed, Clock clock,
                         Watch watcher) {
        this(self, log, world, mail, recovery, null, seed, clock, watcher);
    }

    /** @param saves when the running world is saved, alike on all nodes; null if only {@link #save} does it */
    public OwnershipNode(Digest self, NodeLog log, NodeWorld world, Mail mail, Recovery recovery, SaveTimes saves,
                         long seed, Clock clock, Watch watcher) {
        this.self = Objects.requireNonNull(self, "self");
        this.log = Objects.requireNonNull(log, "log");
        this.world = Objects.requireNonNull(world, "world");
        this.mail = Objects.requireNonNull(mail, "mail");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.watcher = Objects.requireNonNull(watcher, "watcher");
        this.random = new Random(seed);
        this.states = new HandoverStates(self);
        this.regions = new RegionStates(self);
        this.toGive = new RegionsToGive(self);
        this.lease = recovery == null ? null : new Lease(self, recovery.lease(), clock);
        this.watch = recovery == null ? null : new SilenceWatch(self, recovery.lease(), clock);
        this.backups = recovery == null ? null : new Backups(self, recovery.backups(), clock);
        this.saves = saves == null ? null : new SaveTimer(self, saves, clock);
        this.creations = new CreatedEntities(clock);
        this.outbox = Outbox.start(random.nextLong());
        watcher.opened(outbox.run());
        log.subscribe(this);
        log.checkpointed(this);
    }

    /**
     * From here on it ticks: its member of the group runs.
     *
     * @param view the members of the member's present view
     * @param seed the regions as they are to be at first, alike on all nodes
     */
    public void attach(Supplier<Set<Digest>> view, List<PlacementEntry> seed) {
        attach(view, seed, null);
    }

    /**
     * The same, in a world that begins from a save. A node that starts again is given the same save as at its first
     * start; once the world is loaded it takes nothing from it. The regions need not be those of the save: an entity
     * goes to the one that covers its place, or, if none does, the cell of the region it was saved in.
     *
     * @param load the save, or null if the world begins empty
     * @throws IllegalArgumentException there is a save and no {@link Recovery}, whose backups tell when it is loaded
     * @throws IllegalStateException    the log began from another save, or from none, or it waits for one and this
     *                                  node has none. Nothing is loaded into a world that runs
     */
    public void attach(Supplier<Set<Digest>> view, List<PlacementEntry> seed, SavedWorld load) {
        if (load != null && backups == null) {
            throw new IllegalArgumentException("a world can be loaded only by nodes that take over from one another");
        }
        log.lock().lock();
        try {
            this.seed = List.copyOf(seed);
            this.load = load;
            if (load != null) {
                world.begin(load.tick());
            }
            this.view = view;
            goOn();
        } finally {
            log.lock().unlock();
        }
    }

    /** Whether the regions of the world still wait for their entities from the save. Nothing runs until they have them. */
    public boolean loading() {
        return under(maps::isLoading);
    }

    /** Whether the world stands still after {@link #standStill}, as far as this node has applied the log. */
    public boolean standing() {
        return under(maps::isStanding);
    }

    /**
     * Has the world saved as it is: each node is told of its part ({@link Watch#saved}). A world that stands still goes on
     * standing. A stop or an end of it that this node has been asked for comes first, and this is then not remembered.
     */
    public void save() {
        under(() -> markAsked = markAsked == Batch.Mark.NONE ? Batch.Mark.SAVE : markAsked);
    }

    /**
     * Has the world saved and stopped: no node runs an entity after the mark, so nothing that the save does not have
     * happens later. Once the save is whole the nodes can be stopped; if it fails, {@link #goOnAgain} sets the world
     * going again.
     */
    public void standStill() {
        want(Batch.Mark.STOP);
    }

    /** Ends what {@link #standStill} began, whichever node it was asked of. */
    public void goOnAgain() {
        want(Batch.Mark.GO_ON);
    }

    private void want(Batch.Mark mark) {
        under(() -> markAsked = mark);
    }

    private <T> T under(Supplier<T> action) {
        log.lock().lock();
        try {
            return action.get();
        } finally {
            log.lock().unlock();
        }
    }

    public Digest id() {
        return self;
    }

    /**
     * Creates an entity from outside a step, and puts it into the world.
     *
     * @return its identifier, or nothing if the place is in no region that the node has now
     */
    public Optional<String> create(EntityState state) {
        log.lock().lock();
        try {
            var id = born(state, null);
            id.ifPresent(it -> world.put(it, state));
            return id;
        } finally {
            log.lock().unlock();
        }
    }

    private Optional<String> born(EntityState state, String parentId) {
        var at = world.cellAt(state.position());
        var there = maps.placement().covering(at).filter(it -> has(it.bubble()));
        var parent = there.isPresent() || parentId == null ? null : store.get(parentId);
        var region = parent == null ? there
                                    : maps.placement().covering(parent.cell).filter(it -> has(it.bubble()));
        return region.map(it -> {
            var id = creations.create(maps);
            var held = new Held(it.cell());
            held.at = at;
            held.beyond = parent == null ? 0 : parent.beyond;
            store.put(id, held);
            return id;
        });
    }

    /** A region that another node is to give to {@code target}. It is asked again until the region has moved, or in vain. */
    private record Wanted(Digest host, RegionMove.Given region, Digest target, long until) {
    }

    /**
     * The node gives these regions to another, while both run (RDR-025, "Moving a region"). That takes a few seconds: it
     * backs the regions up first. {@link #giving} says which have not gone yet. The node keeps those whose receiver
     * leaves the view meanwhile.
     *
     * @return those of them that it will give, as things are: it has them, and the receiver is up
     */
    public Set<UUID> give(Collection<UUID> regions, Digest target) {
        var view = members();
        log.lock().lock();
        try {
            var accepted = new TreeSet<UUID>();
            for (var region : regions) {
                var hosting = maps.placement().hosting(region);
                if (hosting.isPresent() && give(new RegionMove.Given(region, hosting.get().epoch()), target, view)) {
                    accepted.add(region);
                }
            }
            return accepted;
        } finally {
            log.lock().unlock();
        }
    }

    private boolean give(RegionMove.Given region, Digest target, Set<Digest> view) {
        return outbox.isOpen(self, maps) && toGive.ask(region.region(), region.epoch(), target, maps, outbox.run(), tick,
                                                       view);
    }

    /**
     * The node gives all its regions to the others, in pieces of the curve, so that its machine can be taken out without
     * a loss. It can get regions again, in a takeover for one, so it is to be stopped once {@link #regions} is empty.
     *
     * @return the regions that it will give
     */
    public Set<UUID> empty() {
        var view = members();
        log.lock().lock();
        try {
            var others = Takeovers.receivers(maps, view).stream().filter(n -> !n.equals(self)).toList();
            var accepted = new TreeSet<UUID>();
            if (!others.isEmpty()) {
                var own = maps.placement().hostedBy(self, outbox.run());
                Takeovers.share(own, maps, others).forEach((region, target) -> {
                    var epoch = maps.placement().hosting(region).orElseThrow().epoch();
                    if (give(new RegionMove.Given(region, epoch), target, view)) {
                        accepted.add(region);
                    }
                });
            }
            return accepted;
        } finally {
            log.lock().unlock();
        }
    }

    /**
     * A node, this one or another, gets as many regions as each of the others has: a stretch of the curve that leaves
     * these the most alike. The nodes that have the regions are asked for them, again and again for half a minute.
     *
     * @return the regions that it is to get; none if it has its share, or is not up as far as this node knows
     */
    public Set<UUID> fill(Digest node) {
        var view = members();
        log.lock().lock();
        try {
            if (!outbox.isOpen(self, maps)) {
                return Set.of();
            }
            var stretch = RegionShares.stretchFor(node, maps, Takeovers.receivers(maps, view));
            var until = clock.nanoTime() + ASK_FOR.toNanos();
            wanted.removeIf(w -> w.target().equals(node));
            stretch.forEach(e -> wanted.add(
            new Wanted(e.node(), new RegionMove.Given(e.bubble(), maps.placement().hosting(e.bubble()).orElseThrow().epoch()),
                       node, until)));
            return stretch.stream().map(PlacementEntry::bubble).collect(Collectors.toCollection(TreeSet::new));
        } finally {
            log.lock().unlock();
        }
    }

    private Set<Digest> members() {
        var view = this.view;
        return view == null ? Set.of() : view.get();
    }

    /** The regions that this node has been asked to give and still has. */
    public Set<UUID> giving() {
        log.lock().lock();
        try {
            return toGive.closed().stream().filter(r -> hostOf(r).equals(self)).collect(Collectors.toCollection(TreeSet::new));
        } finally {
            log.lock().unlock();
        }
    }

    /** The regions that the maps give to this node, those included whose state it waits for. */
    public Set<UUID> regions() {
        log.lock().lock();
        try {
            return maps.placement().placedOn(self).stream().map(PlacementEntry::bubble)
                       .collect(Collectors.toCollection(TreeSet::new));
        } finally {
            log.lock().unlock();
        }
    }

    /** Under the lock: ask for the regions that are wanted and have not moved. */
    private List<Backups.Send> askForRegions(Set<Digest> view) {
        wanted.removeIf(w -> clock.nanoTime() - w.until() >= 0
                             || maps.placement().hosting(w.region().region()).orElseThrow().epoch() != w.region().epoch());
        var asks = new ArrayList<Backups.Send>();
        wanted.stream()
              .collect(Collectors.groupingBy(w -> List.of(w.host(), w.target())))
              .values()
              .forEach(some -> {
                  var first = some.getFirst();
                  if (first.host().equals(self)) {
                      some.forEach(w -> give(w.region(), w.target(), view));
                  } else {
                      asks.add(new Backups.Send(first.host(), new RegionAsk(first.target(), some.stream()
                                                                                                .map(Wanted::region)
                                                                                                .toList())));
                  }
              });
        return asks;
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

    /** Stops ticking and applying, as a process that dies does: what is in memory is not used again. */
    public void stop() {
        log.lock().lock();
        try {
            stopped = true;
        } finally {
            log.lock().unlock();
        }
    }

    /**
     * From here on the node submits nothing only to renew its lease, and calls nobody silent, so that the log comes to
     * rest: for the end of a run, less than a lease before it.
     */
    public void quiet() {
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
    public boolean open() {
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
    public boolean opened(Collection<Digest> nodes) {
        log.lock().lock();
        try {
            return nodes.stream().allMatch(n -> maps.ownership().node(n).isPresent());
        } finally {
            log.lock().unlock();
        }
    }

    /** As {@link #decisions}, forgetting them: for a node that runs for days. */
    public List<Long> takeDecisions() {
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
    public int movesUndecided() {
        log.lock().lock();
        try {
            return outbox.undecided().stream().mapToInt(b -> b.moves().size()).sum();
        } finally {
            log.lock().unlock();
        }
    }

    public ApplyFailure failure() {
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

    public Glance glance() {
        log.lock().lock();
        try {
            var running = new TreeSet<String>();
            var outside = new ArrayList<Digest>();
            for (var each : store.entrySet()) {
                if (mayRun(each.getKey(), each.getValue(), 0)) {
                    running.add(each.getKey());
                    elsewhere(each.getKey(), each.getValue()).ifPresent(there -> outside.add(there.node()));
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
     * @param seconds how long the entities go on for, asked for under the lock. If 0 they stand still, but the world is
     *                still asked, and crossings already made are still handed over
     */
    public void tick(DoubleSupplier seconds) {
        var members = this.view;
        if (members == null) {
            return;
        }
        var view = members.get();
        List<Batch> submit;
        var mails = new ArrayList<Backups.Send>();
        log.lock().lock();
        try {
            if (stopped || failure != null) {
                return;
            }
            tick++;
            look();
            mails.addAll(readLetters(view));
            goOn();
            step(maps.isLoading() || maps.isStanding() ? 0 : seconds.getAsDouble(), view);
            if (backups != null && outbox.isOpen(self, maps) && backups.due(outbox.run())) {
                var residents = residents(maps);
                mails.addAll(backups.made(regions.backup(tick, maps, outbox.run(),
                                                         r -> residents.getOrDefault(r, List.of()), states), view));
            }
            submit = decide(view, log.members());
            if (backups != null) {
                mails.addAll(backups.asks(view));
            }
            if (tick % SEND_AGAIN == 0) {
                send(id -> true);
                mails.addAll(given(region -> true));
                mails.addAll(askForRegions(view));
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
        leased = lease == null || lease.held(maps) && !backups.alone();
    }

    /** Not under the lock: a backup has the states of all the node's entities. */
    private void post(List<Backups.Send> mails) {
        mails.forEach(m -> Thread.ofVirtual().start(() -> mail.send(self, m.target(),
                                                                    OwnershipCodec.encodeMessage(m.message()))));
    }

    /** A message on backups or regions, from the node that the connection says it is from. */
    private record Letter(Digest from, NodeMessage message) {
    }

    /** Under the lock: take in what has come on backups and regions. */
    private List<Backups.Send> readLetters(Set<Digest> view) {
        var answers = new ArrayList<Backups.Send>();
        for (var letter = letters.poll(); letter != null; letter = letters.poll()) {
            var from = letter.from();
            switch (letter.message()) {
                case RegionGiven given -> regions.receive(from, given.run(), given.state(), maps);
                case RegionAsk ask -> ask.regions().forEach(r -> give(r, ask.target(), view));
                case Backup backup -> answers.addAll(backups.keep(from, backup, maps));
                case BackupKept kept -> backups.kept(from, kept);
                case BackupAsk ask -> answers.addAll(backups.asked(from, ask, maps));
                case BackupAnswer answer -> backups.answered(from, answer);
                case HandoverState state -> throw new IllegalStateException("no letter: " + state);
                // of a direct world, whose messages this node refuses for their format before they are letters
                case Handovers it -> throw new IllegalStateException("no letter: " + it);
                case Summaries it -> throw new IllegalStateException("no letter: " + it);
                case Reports it -> throw new IllegalStateException("no letter: " + it);
            }
        }
        return answers;
    }

    /** Under the lock: has the world go on for that long, and takes in where its entities are then. */
    private void step(double seconds, Set<Digest> members) {
        var allowed = new HashMap<String, Double>();
        var placement = List.copyOf(maps.placement().entries());
        var here = placement.stream().map(PlacementEntry::bubble).filter(this::has).collect(Collectors.toUnmodifiableSet());
        var step = world.step(seconds, new NodeWorld.Turn() {
            @Override
            public Set<UUID> regions() {
                return here;
            }

            @Override
            public List<PlacementEntry> placement() {
                return placement;
            }

            @Override
            public Set<Digest> members() {
                return members;
            }

            @Override
            public boolean mayRun(String entityId, double distance) {
                if (!(distance >= 0)) {
                    throw new IllegalArgumentException("a distance of " + distance + " for " + entityId);
                }
                var held = store.get(entityId);
                if (held == null || !OwnershipNode.this.mayRun(entityId, held, distance)) {
                    allowed.remove(entityId);
                    return false;
                }
                allowed.put(entityId, distance);
                return true;
            }

            @Override
            public Optional<String> create(EntityState state, String parent) {
                return born(state, parent);
            }
        });
        step.ran().forEach((id, position) -> {
            var distance = allowed.get(id);
            if (distance == null) {
                throw new IllegalStateException("the world ran an entity that may not run here: " + id);
            }
            var held = store.get(id);
            held.copy = false;
            held.at = world.cellAt(position);
            var there = held.there(id);
            if (there.isPresent() && has(there.get().bubble()) && isFree(held, there.get())) {
                held.cell = there.get().cell(); // into another region of this node: no batch
                held.beyond = 0;
            } else {
                held.beyond += distance;
            }
        });
        step.removed().stream().filter(store::containsKey).forEach(dying::add);
    }

    /** Whether the entity goes there, into a region of this node, without the log: neither region is to be given away. */
    private boolean isFree(Held held, PlacementEntry there) {
        return toGive.closed().isEmpty() || held.cell.equals(there.cell()) || toGive.isFree(regionOf(held), there.bubble());
    }

    private UUID regionOf(Held held) {
        return maps.placement().covering(held.cell).orElseThrow().bubble();
    }

    /** Whether its region is about to go to another node, so that no move is proposed that takes the entity out of it. */
    private boolean isLeaving(String id, Held held) {
        return !toGive.closed().isEmpty() && (toGive.isLeaving(regionOf(held)) || maps.ownership()
                                                                                     .owned(id)
                                                                                     .map(OwnershipMap.Owned::bubble)
                                                                                     .filter(toGive::isLeaving)
                                                                                     .isPresent());
    }

    /** @param step how far the entity would go now */
    private boolean mayRun(String id, Held held, double step) {
        boolean atLimit = step > 0 && held.beyond + step > LIMIT * Constants.lengthAtLevel(held.cell.getLevel());
        return !dying.contains(id) && !(atLimit && isLeaving(id, held))
               && RunRule.mayRun(id, creations.contains(id), held.cell, atLimit, view()) == RunRule.Verdict.RUN;
    }

    private RunRule.NodeView view() {
        return new RunRule.NodeView(true, self, maps, outbox, states, regions, rejected, leased);
    }

    private Digest hostOf(UUID region) {
        return maps.placement().get(region).orElseThrow().node();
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
        store.forEach((id, held) -> of.placement().covering(held.cell).ifPresent(there -> {
            var version = of.ownership().version(id);
            residents.computeIfAbsent(there.bubble(), r -> new ArrayList<>())
                     .add(new RegionState.Resident(id, version, world.state(id),
                                                   dying.contains(id) || outbox.freezes(id, version, of)
                                                   || regions.removed(id)));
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

    /** The entry of the region the entity is in, if another node hosts it. */
    private Optional<PlacementEntry> elsewhere(String id, Held held) {
        return held.there(id).filter(there -> !there.node().equals(self));
    }

    /** The entry of the region that the entity has gone to and that only the log can bring it to. */
    private Optional<PlacementEntry> crossed(String id, Held held) {
        return held.there(id).filter(there -> !there.node().equals(self) || !isFree(held, there));
    }

    /** The entities to remove, but for those whose removal waits for the log: the rule does not remember a refused one. */
    private List<String> removals() {
        return dying.stream().filter(id -> !outbox.freezes(id, maps.ownership().version(id), maps)).toList();
    }

    private List<Batch> decide(Set<Digest> view, Set<Digest> choam) {
        var cells = new TreeMap<String, TetreeKey<?>>();
        var crossings = new ArrayList<SubmitRule.Crossing>();
        store.forEach((id, held) -> cells.put(id, held.cell));
        var confirmed = backups == null ? null : backups.confirmed(outbox.run());
        // the log takes no region move before the world is loaded
        var giving = maps.isLoading() ? RegionsToGive.Now.NOTHING
                                      : toGive.next(maps, outbox, regions, cells, confirmed, view);
        store.forEach((id, held) -> {
            if (!dying.contains(id) && !isLeaving(id, held)) {
                crossed(id, held).ifPresent(
                there -> crossings.add(new SubmitRule.Crossing(id, there.bubble(), world.state(id))));
            }
        });
        var over = Set.copyOf(ended);
        ended.removeAll(over);
        var decision = SubmitRule.decide(
        new SubmitRule.Inputs(view(), creations.snapshot(), cells, false, seed, load == null ? null : load.id(),
                              random.nextLong(), null, tick, crossings, removals(), takeovers(view), confirmed, giving,
                              lease != null && !quiet && lease.beatDue(), markDue(view),
                              watch == null || quiet ? List.of() : watch.silent(maps), over,
                              view, choam,
                              MAX_UNDECIDED, MAX_BATCH_BYTES));
        if (decision.outbox().run() != outbox.run()) {
            watcher.opened(decision.outbox().run());
        }
        outbox = decision.outbox();
        decision.departed().forEach(id -> {
            drop(id, null);
            creations.forget(id, maps, outbox);
        });
        if (lease != null) {
            lease.submitting(decision.submit());
            watch.submitting(decision.submit());
        }
        var now = clock.nanoTime();
        decision.submit().forEach(b -> submittedAt.putIfAbsent(b.id(), now));
        return decision.submit();
    }

    /** What the node was asked for, or a save if it is time for one. */
    private Batch.Mark markDue(Set<Digest> view) {
        if (maps.isLoading() || !maps.placement().isSeeded()) {
            if (saves != null) {
                saves.begin();
            }
            return Batch.Mark.NONE;
        }
        boolean due = markAsked == Batch.Mark.NONE && saves != null && !quiet && !maps.isStanding() && saves.due(view);
        return due ? Batch.Mark.SAVE : markAsked;
    }

    /** Under the lock: fill the regions that this node hosts and that the maps want filled from the save. */
    private void load() {
        if (view == null || !maps.placement().isSeeded()) {
            return; // the node does not know yet whether it has a save
        }
        if (load == null ? maps.isLoading() : !maps.loaded().equals(Optional.of(load.id()))) {
            throw new IllegalStateException(self + " was given " + (load == null ? "no save" : "the save " + load.id())
                                            + ", and the world began from " + maps.loaded()
                                                                                  .map(id -> "the save " + id)
                                                                                  .orElse("none"));
        }
        for (var region : maps.loading()) {
            if (has(region) && filled.add(region)) {
                fill(region);
            }
        }
    }

    private void fill(UUID region) {
        if (toLoad == null) {
            var placed = new HashMap<UUID, List<String>>();
            load.entities().forEach((id, saved) -> {
                var there = maps.placement().covering(world.cellAt(saved.state().position()))
                                .or(() -> maps.placement().covering(load.regions().get(saved.region())))
                                .orElseThrow(() -> new IllegalStateException("no region for a saved entity: " + id));
                placed.computeIfAbsent(there.bubble(), r -> new ArrayList<>()).add(id);
            });
            toLoad = placed;
        }
        // One that came with the backup of a node that had filled the region before this one is here already.
        var entities = toLoad.getOrDefault(region, List.of())
                             .stream()
                             .filter(id -> !store.containsKey(id))
                             .map(id -> new RegionState.Resident(id, 0, load.entities().get(id).state(), false))
                             .toList();
        var cell = maps.placement().get(region).orElseThrow().cell();
        entities.forEach(e -> put(e.entityId(), new Held(cell), e.state()));
        creations.came(new RegionState(region, maps.placement().hosting(region).orElseThrow().epoch(), entities));
        logger.info("{} filled {} with {} entities from the save", self, region, entities.size());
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
            region.entities().forEach(e -> put(e.entityId(), new Held(cell), e.state()));
            creations.came(region);
            states.came(region, maps);
            built = false;
        }
        load();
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
                if (!store.containsKey(id)) {
                    putCopy(id, owned);
                }
            }
        });
    }

    /**
     * A state message has come, from the node that the connection says it is from. One that cannot be read is dropped:
     * the node goes on, and the entity waits (RDR-025, "The state message").
     */
    public void receive(Digest from, byte[] message) {
        HandoverState state;
        try {
            switch (OwnershipCodec.decodeMessage(message)) {
                case HandoverState it -> state = it;
                case NodeMessage other -> {
                    if (backups != null || other instanceof RegionGiven || other instanceof RegionAsk) {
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
            if (!state.removed()) {
                var id = state.entityId();
                // after a checkpoint the store has no entity until build()
                var held = store.get(id);
                if (held == null) {
                    held = new Held(cellOf(maps.ownership().owned(id).orElseThrow()));
                }
                held.copy = false;
                put(id, held, state.state());
            }
        }
    }

    private void send(Predicate<String> entities) {
        states.toSend(maps)
              .stream()
              .filter(s -> entities.test(s.message().entityId()))
              .forEach(s -> mail.send(self, s.target(), OwnershipCodec.encodeMessage(s.message())));
    }

    /** The states of the regions that this node gave away, for as long as the log waits for them. */
    private List<Backups.Send> given(Predicate<UUID> which) {
        return regions.toSend(maps)
                      .stream()
                      .filter(s -> which.test(s.state().region()))
                      .map(s -> new Backups.Send(s.target(), new RegionGiven(outbox.run(), s.state())))
                      .toList();
    }

    private TetreeKey<?> cellOf(OwnershipMap.Owned owned) {
        return maps.placement().get(owned.bubble()).orElseThrow().cell();
    }

    /** The world goes on with the entity from this state. */
    private void put(String id, Held held, EntityState state) {
        held.at = null;
        store.put(id, held);
        world.put(id, state);
    }

    /** As the map's snapshot has it. */
    private void putCopy(String id, OwnershipMap.Owned owned) {
        var held = new Held(cellOf(owned));
        held.copy = true;
        put(id, held, owned.state());
    }

    /** The entity is no longer here, but on that node, or on none that is known. */
    private void drop(String id, Digest to) {
        dying.remove(id);
        if (store.remove(id) != null) {
            world.drop(id, Optional.ofNullable(to));
        }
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
            result.evicted().forEach(e -> watcher.over(e.node(), e.run()));
            if (result.status() == ApplyResult.Status.APPLIED) {
                var before = heard.put(batch.id().node(), batch.id().run());
                if (before != null && before != batch.id().run()) {
                    watcher.over(batch.id().node(), before);
                }
            }
        }
        outbox = outbox.report(batch.id(), result);
        result.settled().forEach(s -> watcher.settled(s.entityId(), s.awaited().version(), s.released()));
        if (result.status() == ApplyResult.Status.APPLIED && batch.id().node().equals(self)) {
            var since = submittedAt.remove(batch.id());
            if (since != null) {
                decisions.add(clock.nanoTime() - since);
            }
        }
        for (var change : result.regions()) {
            if (change.moved() && !RunRule.hosts(change.region(), view())) {
                var host = hostOf(change.region());
                boolean given = ofThisRun && change.from().equals(self) && regions.holds(change.region());
                residents(change.region(), maps).forEach(e -> {
                    if (given) {
                        watcher.given(e.entityId(), e.version(), host);
                    }
                    drop(e.entityId(), host);
                    creations.went(e.entityId());
                });
            }
        }
        for (var moved : result.moved()) {
            var id = moved.move().entityId();
            var now = moved.now();
            watcher.moved(id, now.version(), now.state().position(), now.awaited() != null);
            boolean toItself = ofThisRun && moved.from().equals(self) && now.owner().equals(self);
            if (now.owner().equals(self)) {
                // a withdrawal: the entity never stopped here. Not so in the blocks of an earlier start, which come again
                boolean ranOn = toItself && now.awaited() == null && store.containsKey(id);
                if (!ranOn && !has(now.bubble())) {
                    drop(id, self); // built with its region
                } else if (!ranOn) {
                    putCopy(id, now);
                } else if (store.get(id).cell.equals(cellOf(now))) {
                    withdrawn++;
                } else {
                    crossed(store.get(id), now); // from one region of this node to another, one of which is to go
                }
            } else if (moved.from().equals(self)) {
                drop(id, now.owner());
            }
            if (RunRule.identifierRepeats(id, creations.contains(id), self, maps)) {
                rejected.add(id);
            }
        }
        for (var removed : result.removed()) {
            drop(removed.entityId(), null);
            if (creations.contains(removed.entityId()) && !rejected.contains(removed.entityId())) {
                creations.forget(removed.entityId(), maps, outbox);
            }
        }
        for (var settled : result.settled()) {
            // a takeover puts what the source's backup had into the map: the copy made at the move is older
            var held = settled.released() ? store.get(settled.entityId()) : null;
            if (held != null && held.copy) {
                putCopy(settled.entityId(), maps.ownership().owned(settled.entityId()).orElseThrow());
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
        var left = result.regions().stream().filter(c -> c.moved() && c.from().equals(self))
                         .map(ApplyResult.RegionChange::region).collect(Collectors.toSet());
        if (!left.isEmpty()) {
            post(given(left::contains));
        }
        marked(batch, result);
    }

    private void crossed(Held held, OwnershipMap.Owned now) {
        held.cell = cellOf(now);
        if (held.at != null && maps.placement().covering(held.at).filter(e -> e.bubble().equals(now.bubble())).isPresent()) {
            held.beyond = 0;
        }
    }

    /** After the effects of the batch, and before those of the next. */
    private void marked(Batch batch, ApplyResult result) {
        if (result.status() != ApplyResult.Status.APPLIED || batch.mark() == Batch.Mark.NONE) {
            return;
        }
        if (batch.mark() == markAsked || markAsked == Batch.Mark.SAVE && result.save()) {
            markAsked = Batch.Mark.NONE;
        }
        if (!result.save()) {
            return;
        }
        if (saves != null) {
            saves.begin();
        }
        if (outbox.isOpen(self, maps)) {
            var residents = residents(maps);
            watcher.saved(new SavePart(batch.id(), maps.isStanding(), world.tick(),
                                       ByteString.copyFrom(maps.checkpoint()),
                                       regions.backup(tick, maps, outbox.run(),
                                                      r -> residents.getOrDefault(r, List.of()), states)));
        }
    }

    /** What the run had is gone with it, as if the process had started again. */
    private void runEnded() {
        states.clear();
        regions.clear();
        toGive.clear();
        creations.clear();
        filled.clear();
        List.copyOf(store.keySet()).forEach(id -> drop(id, null));
        built = false;
    }

    private EntityState state(String entityId) {
        return store.containsKey(entityId) ? world.state(entityId) : null;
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
            watcher.moved(id, owned.version(), owned.state().position(), owned.awaited() != null);
            if (owned.awaited() == null) {
                watcher.settled(id, owned.version(), false);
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
