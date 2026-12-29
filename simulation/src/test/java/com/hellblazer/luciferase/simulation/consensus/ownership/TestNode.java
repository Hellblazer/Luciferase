/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.util.*;

/**
 * As much of a node as the two decision functions need: the maps, the outbox, and a store that holds entities in the
 * cells of bubbles. It asks {@link RunRule} what it runs and {@link SubmitRule} what it submits, and carries out the
 * effects of the blocks it applies. It is not the node of phase 3: the test says which entity crosses or is removed.
 */
final class TestNode implements OwnershipLog.Subscriber {

    /** An entity in this node's store. */
    record Resident(TetreeKey<?> cell, EntityState state) {
    }

    final Digest              self;
    final ScriptedLog.Port    log;
    private final World       world;
    final boolean             padding;
    List<PlacementEntry>      seed;

    OwnershipMaps                  maps     = new OwnershipMaps();
    Outbox                         outbox;
    HandoverStates                 states;
    RegionStates                   regions;
    /** What the run's last backup had, on a world that makes backups: there every holder confirms it at once. */
    SubmitRule.Confirmed           confirmed;
    /** What its lease and its watch over the others say. The test says it: these nodes have no clock. */
    boolean                        leased   = true;
    boolean                        beatDue;
    Batch.Mark                     markDue = Batch.Mark.NONE;
    /** The save that this node seeds the world with, or null. */
    Digest                         loads;
    List<Silent>                   silent   = List.of();
    /** Entities whose next step would pass the distance limit; the test says which. */
    final Set<String>              atLimit  = new TreeSet<>();
    final TreeMap<String, Resident> store   = new TreeMap<>();
    /** Entities in the store that are a copy of a snapshot, neither run nor taken up since it was made. */
    final Set<String>               copies  = new TreeSet<>();
    /** The minter of this incarnation, and the entities it created: a restarted node has new ones. */
    private Minter                 minter;
    CreatedEntities                creations;
    final Set<String>              rejected = new TreeSet<>();
    final List<String>             reports  = new ArrayList<>();
    final Set<BatchId>             ended    = new LinkedHashSet<>();
    final Map<String, UUID>        crossing = new TreeMap<>();
    final List<String>             removing = new ArrayList<>();
    /** For each removal asked for and not yet passed to the decision rule, the mark of the entity asked about. */
    private final Map<String, Double> removingLife = new HashMap<>();
    final List<ApplyResult>        applied  = new ArrayList<>();
    SubmitRule.Refusals            refusals = SubmitRule.Refusals.NONE;
    Reassignment                   reassignment;
    Reassignment.Progress          progress;
    Set<Digest>                    view     = new TreeSet<>(OwnershipMap.NODE_ORDER);
    ApplyFailure                   failure;
    // What the world records about this node since it started, apart from anything the code under test keeps. The
    // invariant checks read these, so that a wrong predicate in the code cannot also be the check's.
    /** Runs this node has submitted a batch 0 for. */
    final Set<Long>                openedRuns     = new TreeSet<>();
    /** Every batch it has submitted, and the ones among all batches that took effect in its maps. */
    final List<Batch>              submitted      = new ArrayList<>();
    final Set<BatchId>             appliedIds     = new HashSet<>();
    /** Waits this node has the state for since it started: those it received, and those it owes itself. */
    final Set<String>              got            = new HashSet<>();
    /** Batches whose application the node does not report to its outbox: a caller that breaks the contract. */
    final Set<BatchId>             unreported     = new HashSet<>();
    /** Removals its behaviour asked for, with the version the entity had then. */
    final Map<String, Long>        askedRemovals  = new TreeMap<>();
    /** Ticks whose new batch left out, for size, a crossing that could have gone. */
    int                            cuts;
    /** {@link SubmitRule.Refusals#overtaken}, over all the node's incarnations. */
    int                            overtaken;
    /**
     * Held removals whose identifier had been made again by the time the node gave them up, at a report or a restore. Not
     * those of a closed run, which cannot count any more.
     */
    int                            givenUpForALaterLife;
    /** For each removal the outbox took up, the mark of the entity it was taken up for. */
    private final Map<String, Double> takenRemovals = new HashMap<>();
    /** The identifier this node takes if it has to open another run; drawn once, so that ticks draw nothing. */
    private long                   nextRun;
    boolean                        alive    = true;
    boolean                        built;
    int                            maxUndecided  = 16;
    int                            maxBatchBytes = 256 * 1024;

    private final CheckpointCache  checkpoints    = new CheckpointCache();

    /** {@code maps.checkpoint()}, serialised once for all the checks and keys of one state. */
    byte[] checkpoint() {
        return checkpoints.of(maps);
    }

    TestNode(World world, Digest self, boolean padding) {
        this.world = world;
        this.self = self;
        this.padding = padding;
        this.log = world.log.port(self);
        this.outbox = Outbox.start(world.freshRun());
        this.states = new HandoverStates(self);
        this.regions = new RegionStates(self);
        this.nextRun = world.freshRun();
        startCreating();
        log.subscribe(this);
        log.whenEnded = ended::add;
    }

    /**
     * The copy of a node for a copy of its world: everything it holds, and nothing drawn from the world's sources. Its
     * minter's generator is new, which gives the same identifiers as the original's would from the next tick on; a mint
     * in the tick of the original's last one, where the generator counts on from that one, is refused.
     */
    TestNode(World world, TestNode from) {
        this.world = world;
        self = from.self;
        padding = from.padding;
        log = world.log.port(self);
        log.subscribe(this);
        log.whenEnded = ended::add;
        seed = from.seed;
        maps = from.maps.copy();
        outbox = from.outbox; // not changed once made
        states = from.states.copy();
        regions = from.regions.copy();
        confirmed = from.confirmed;
        atLimit.addAll(from.atLimit);
        store.putAll(from.store);
        copies.addAll(from.copies);
        minter = new Minter();
        minter.repeat = from.minter.repeat;
        minter.lastMint = from.minter.lastMint;
        minter.spent = from.minter.lastMint;
        creations = from.creations.copy(minter);
        rejected.addAll(from.rejected);
        reports.addAll(from.reports);
        ended.addAll(from.ended);
        crossing.putAll(from.crossing);
        removing.addAll(from.removing);
        removingLife.putAll(from.removingLife);
        applied.addAll(from.applied);
        refusals = from.refusals;
        reassignment = from.reassignment;
        progress = from.progress;
        view = new TreeSet<>(OwnershipMap.NODE_ORDER);
        view.addAll(from.view);
        failure = from.failure;
        openedRuns.addAll(from.openedRuns);
        submitted.addAll(from.submitted);
        appliedIds.addAll(from.appliedIds);
        got.addAll(from.got);
        unreported.addAll(from.unreported);
        askedRemovals.putAll(from.askedRemovals);
        cuts = from.cuts;
        overtaken = from.overtaken;
        givenUpForALaterLife = from.givenUpForALaterLife;
        takenRemovals.putAll(from.takenRemovals);
        nextRun = from.nextRun;
        alive = from.alive;
        built = from.built;
        maxUndecided = from.maxUndecided;
        maxBatchBytes = from.maxBatchBytes;
        leased = from.leased;
        beatDue = from.beatDue;
        markDue = from.markDue;
        loads = from.loads;
        silent = from.silent;
    }

    private void startCreating() {
        minter = new Minter();
        creations = new CreatedEntities(minter);
    }

    /**
     * The node's minter: one of the world's, new after a restart as a node's is. It is also the back door for a test of
     * what happens to a caller that breaks the minting rule: an identifier it is told to repeat.
     */
    private final class Minter implements EntityIdMinter {
        private final EntityIdMinter own = world.minter();
        private       String         repeat;
        private       long           lastMint = -1; // the tick of the last identifier asked of the generator
        private       long           spent    = -1; // a tick this minter's generator cannot mint in: see the node's copy

        @Override
        public String mint() {
            if (repeat == null) {
                if (world.tick == spent) {
                    throw new IllegalStateException("a copied node cannot mint in the tick of its original's last one");
                }
                lastMint = world.tick;
                return own.mint();
            }
            var id = repeat;
            repeat = null;
            return id;
        }
    }

    /** The process stops: everything in memory is gone. */
    void crash() {
        alive = false;
        world.runGone(this, store.keySet());
        world.mayGoBack(store.keySet());
        world.mayGoBackIfAwaited(got);
        mayGoBack(regions.held());
        maps = new OwnershipMaps();
        states = new HandoverStates(self);
        regions = new RegionStates(self);
        confirmed = null;
        got.clear();
        atLimit.clear();
        store.clear();
        copies.clear();
        startCreating();
        rejected.clear();
        ended.clear();
        crossing.clear();
        removing.clear();
        removingLife.clear();
        takenRemovals.clear();
        reassignment = null;
        built = false;
        refusals = SubmitRule.Refusals.NONE;
        openedRuns.clear();
        submitted.clear();
        appliedIds.clear();
        askedRemovals.clear();
    }

    /** The states of regions that the node gave away may go with its run. */
    private void mayGoBack(List<RegionState> given) {
        for (var region : given) {
            var ids = region.entities().stream().map(RegionState.Resident::entityId).toList();
            world.mayGoBack(ids);
            world.runGone(this, ids);
        }
    }

    /** An entity that never moved and was to be removed is not taken up by the next host of its region. */
    private void leaveWithTheirRegion() {
        for (var region : regions.held()) {
            for (var entity : region.entities()) {
                if (entity.version() == 0 && entity.removing()) {
                    world.deleted.add(entity.entityId());
                    world.mayGoBack(List.of(entity.entityId()));
                }
            }
        }
    }

    /** The process starts again with an empty map, at the start of the log. */
    void restart() {
        alive = true;
        outbox = Outbox.start(world.freshRun());
        seed = null;
        log.restart(0);
    }

    /**
     * The node takes a checkpoint taken at {@code height} in place of the blocks it covers, after a restart or while it
     * runs. No effects come with it, so the node brings its stores to what the maps hold, as
     * {@link SubmitRule} asks of its caller.
     */
    void restartFrom(byte[] checkpoint, long height) {
        alive = true;
        var before = maps;
        maps = OwnershipMaps.restore(checkpoint, height);
        world.mayGoBack(store.keySet());
        var given = regions.held();
        regions.restored(before, maps, outbox.run(), region -> residents(region, before), states);
        leaveWithTheirRegion();
        states.restored(before, maps, outbox, this::current);
        for (var id : maps.ownership().waiting()) {
            var wait = maps.ownership().awaited(id).orElseThrow();
            // A copy of a snapshot is not the state: the node that has only that one releases the entity.
            if (wait.from().equals(self) && store.containsKey(id) && !copies.contains(id)) {
                got.add(World.wait(id, wait));
            }
        }
        var held = outbox;
        outbox = outbox.restored(before, maps);
        countGivenUpHeld(held, outbox);
        log.restart(height);
        maps.paddingConflicts().forEach(c -> reports.add("padding " + c.bubble()));
        if (maps.ownership().isClosed(self, outbox.run())) {
            mayGoBack(given);
            runEnded();
        }
        // One given to this node by an entry that is not the one it last applied has been away, or is another entity
        // of the identifier: build() takes the snapshot.
        store.forEach((id, resident) -> {
            if (!hosts(resident.cell())) {
                creations.went(id);
            }
        });
        store.keySet().removeIf(id -> {
            var now = maps.ownership().owned(id);
            return !keeps(id) || !hosts(store.get(id).cell()) || now.isPresent() && now.get().owner().equals(self)
                                 && !now.equals(before.ownership().owned(id));
        });
        crossing.keySet().retainAll(store.keySet());
        List.copyOf(creations.snapshot().ids()).forEach(this::forgetRemoved);
        for (var id : store.keySet()) {
            if (RunRule.identifierRepeats(id, creations.contains(id), self, maps)) {
                rejected.add(id);
            }
        }
        built = false;
        exchange();
    }

    /** What the run had is gone with it, as if the process had started again: others may go on from its backup. */
    private void runEnded() {
        world.runGone(this, store.keySet());
        world.mayGoBack(store.keySet());
        world.mayGoBackIfAwaited(got);
        mayGoBack(regions.held());
        states.clear();
        regions.clear();
        confirmed = null;
        got.clear();
        store.clear();
        copies.clear();
        crossing.clear();
        creations.clear();
        askedRemovals.clear();
        built = false;
    }

    /** What the store holds of a region, with the versions that these maps have. */
    private List<RegionState.Resident> residents(UUID region, OwnershipMaps of) {
        var residents = new ArrayList<RegionState.Resident>();
        store.forEach((id, resident) -> {
            if (maps.placement().covering(resident.cell()).filter(e -> e.bubble().equals(region)).isPresent()) {
                var version = of.ownership().version(id);
                residents.add(new RegionState.Resident(id, version, resident.state(),
                                                       outbox.freezes(id, version, of) || regions.removed(id)));
            }
        });
        return residents;
    }

    /** With all that the node has now, as of this tick. */
    private void backUp() {
        if (!world.backups || !outbox.isOpen(self, maps)) {
            return;
        }
        var backup = regions.backup(world.tick, maps, outbox.run(), region -> residents(region, maps), states);
        if (world.keep(backup)) {
            confirmed = SubmitRule.Confirmed.of(backup);
        }
    }

    /** The node's part of a save, once it has carried out the effects of the mark's batch. */
    Backup part() {
        return regions.backup(Math.max(1, world.tick), maps, outbox.run(), region -> residents(region, maps), states);
    }

    /** The regions of closed runs that this node is to hand out now. */
    private List<Takeover> takeovers() {
        if (!outbox.isOpen(self, maps)) {
            return List.of();
        }
        var takeovers = new ArrayList<Takeover>();
        for (var due : Takeovers.due(self, maps)) {
            var targets = due.node().equals(self) ? List.of(self)
                          : reassignment != null && reassignment.lost().equals(due.node())
                            ? List.of(reassignment.receiver()) : Takeovers.receivers(maps, view);
            if (!targets.isEmpty()) {
                takeovers.add(Takeovers.of(due, maps, world.kept(due.node(), due.run()), targets));
            }
        }
        return takeovers;
    }

    private EntityState current(String entityId) {
        var resident = store.get(entityId);
        return resident == null ? null : resident.state();
    }

    /** Takes up the states that the maps now let this node go on from, and sends those it owes. */
    private void exchange() {
        regions.missing(maps, outbox.run()).forEach(w -> regions.receive(world.kept(w.from(), w.run())));
        for (var region : regions.takeUp(maps, outbox.run())) {
            var cell = maps.placement().get(region.region()).orElseThrow().cell();
            for (var entity : region.entities()) {
                store.put(entity.entityId(), new Resident(cell, entity.state()));
                copies.remove(entity.entityId());
                world.deleted.remove(entity.entityId());
                if (entity.removing()) {
                    askedRemovals.put(entity.entityId(), entity.version());
                    world.asked(self, entity.entityId(), World.mark(entity.state()));
                }
            }
            creations.came(region);
            states.came(region, maps);
            for (var entity : region.entities()) {
                maps.ownership().awaited(entity.entityId()).ifPresent(w -> got.add(World.wait(entity.entityId(), w)));
            }
            built = false;
        }
        build();
        takeUp();
        world.send(this);
    }

    private void takeUp() {
        for (var state : states.takeUp(maps)) {
            var id = state.entityId();
            var entry = maps.ownership().owned(id).orElseThrow();
            if (state.removed()) {
                // As a behaviour of this node's asking for it.
                askedRemovals.put(id, entry.version());
                world.asked(self, id, World.mark(entry.state()));
                continue;
            }
            var resident = store.get(id);
            var cell = resident == null ? maps.placement().get(entry.bubble()).orElseThrow().cell() : resident.cell();
            store.put(id, new Resident(cell, state.state()));
            copies.remove(id);
        }
    }

    /** A state message has come, from the node whose TLS identity is {@code from}. */
    boolean receive(Digest from, HandoverState message) {
        var kept = states.receive(from, message, maps);
        if (kept) {
            got.add(World.wait(message.entityId(), new OwnershipMap.Wait(from, 0, message.version())));
        }
        takeUp();
        return kept;
    }

    /** A region's state has come. */
    boolean receive(Digest from, long run, RegionState state) {
        var kept = regions.receive(from, run, state, maps) && !regions.has(state.region(), maps.placement()
                                                                                               .hosting(state.region())
                                                                                               .orElseThrow());
        if (kept) {
            exchange();
        }
        return kept;
    }

    /**
     * What the map does not know of the node's entities: that one has walked from one of its regions to another, or that
     * the state that the map waits for has come.
     */
    List<Correction> corrections() {
        var corrections = new ArrayList<Correction>();
        store.forEach((id, resident) -> maps.ownership().owned(id).filter(e -> e.owner().equals(self)).ifPresent(e -> {
            var region = maps.placement().covering(resident.cell()).orElseThrow();
            var came = e.awaited() != null && states.arrived(id, e.awaited());
            if (region.node().equals(self) && (came || e.awaited() == null && !region.bubble().equals(e.bubble()))) {
                corrections.add(new Correction(id, e.version(), region.bubble()));
            }
        }));
        return corrections;
    }

    /** An entity of this node's that has been removed, by whichever node held it: it need not be remembered. */
    private void forgetRemoved(String entityId) {
        if (maps.ownership().tombstone(entityId).map(t -> t.creator().equals(self)).orElse(false)) {
            creations.forget(entityId, maps, outbox);
        }
    }

    private boolean keeps(String entityId) {
        var owner = maps.ownership().owned(entityId).map(OwnershipMap.Owned::owner);
        if (owner.isPresent() && owner.get().equals(self)) {
            return true;
        }
        return creations.contains(entityId) && maps.ownership()
                                                 .creator(entityId)
                                                 .map(c -> !c.equals(self))
                                                 .orElse(true);
    }

    /** A new process that begins with another node's checkpoint, taken at {@code height}. */
    void restartFromCheckpoint(byte[] checkpoint, long height) {
        restart();
        restartFrom(checkpoint, height);
    }

    static EntityState state(double x) {
        return new EntityState(new Point3d(x, 0.5, 0.5), new Vector3f(1, 0, 0), EntityType.PREY, 0.1f, 1L, null, null,
                               null);
    }

    /** A new entity, under the identifier this node mints for it. */
    String create(TetreeKey<?> cell) {
        return created(creations.create(maps), cell, null);
    }

    String create(TetreeKey<?> cell, EntityState state) {
        return created(creations.create(maps), cell, state);
    }

    /**
     * A node that breaks the minting rule: an entity under an identifier of the test's choice, which another node, or
     * this one earlier, may have used. It takes the seeded minter, which only this package can give
     * {@link CreatedEntities}; if the node still counts the identifier as created here, the store is written again.
     */
    void createPastTheMinter(String entityId, TetreeKey<?> cell) {
        createPastTheMinter(entityId, cell, null);
    }

    void createPastTheMinter(String entityId, TetreeKey<?> cell, EntityState state) {
        if (creations.contains(entityId)) {
            if (maps.ownership().creator(entityId).isPresent()) {
                throw new IllegalStateException("the map holds " + entityId);
            }
            created(entityId, cell, state);
            return;
        }
        minter.repeat = entityId;
        try {
            created(creations.create(maps), cell, state);
        } finally {
            minter.repeat = null;
        }
    }

    private String created(String entityId, TetreeKey<?> cell, EntityState state) {
        world.created(entityId, self);
        copies.remove(entityId);
        store.put(entityId, new Resident(cell, state == null ? state(entityId.hashCode() & 0xff) : state));
        return entityId;
    }

    /** The cell of the first region that the node hosts and has the state of: where it creates; or null. */
    TetreeKey<?> ownCell() {
        return maps.placement()
                   .entries()
                   .stream()
                   .filter(e -> hasRegion(e.bubble()))
                   .map(PlacementEntry::cell)
                   .findFirst()
                   .orElse(null);
    }

    /** The node holds the entity in {@code cell} now: it walked there between two of the node's own bubbles. */
    void hold(String entityId, TetreeKey<?> cell) {
        store.put(entityId, new Resident(cell, store.get(entityId).state()));
    }

    /** The node has run the entity on, to this state. */
    void hold(String entityId, TetreeKey<?> cell, EntityState state) {
        store.put(entityId, new Resident(cell, state));
    }

    /** The entity has left its cell for {@code bubble}; said again every tick until it is gone. */
    void cross(String entityId, UUID bubble) {
        crossing.put(entityId, bubble);
    }

    /**
     * The entity leaves the world. One that never moved, is in no batch and runs is deleted at once; any other is the
     * decision rule's to take up or refuse.
     */
    void remove(String entityId) {
        if (world.saves != null) {
            world.saves.asked(entityId);
        }
        boolean runs = running().contains(entityId);
        if (runs && maps.ownership().creator(entityId).isEmpty() && !outbox.moves(entityId, 0, maps)) {
            world.deleted.add(entityId);
            world.mayGoBack(List.of(entityId));
            store.remove(entityId);
            creations.forget(entityId, maps, outbox);
            return;
        }
        if (runs) {
            askedRemovals.put(entityId, maps.ownership().version(entityId));
        }
        removing.add(entityId);
        if (store.containsKey(entityId)) {
            var mark = World.mark(store.get(entityId).state());
            removingLife.put(entityId, mark);
            world.asked(self, entityId, mark);
        }
    }

    RunRule.NodeView nodeView() {
        return new RunRule.NodeView(true, self, maps, outbox, states, regions, rejected, leased);
    }

    RunRule.Verdict verdict(String entityId) {
        var resident = store.get(entityId);
        return resident == null ? null : RunRule.mayRun(entityId, creations.contains(entityId), resident.cell(),
                                                        atLimit.contains(entityId), nodeView());
    }

    /** The entities this node runs now. */
    Set<String> running() {
        var running = new TreeSet<String>();
        if (alive && failure == null) {
            store.keySet().stream().filter(id -> verdict(id) == RunRule.Verdict.RUN).forEach(running::add);
        }
        return running;
    }

    /** One tick: build what the maps give the node, decide, submit. */
    SubmitRule.Decision tick() {
        if (!alive || failure != null) {
            return null;
        }
        exchange();
        backUp();
        copies.removeIf(id -> verdict(id) == RunRule.Verdict.RUN); // what the node runs is its state from here on
        world.run(this);
        // A behaviour asks in the tick that carries the request: one about an earlier life of the identifier is not passed.
        removing.removeIf(id -> store.containsKey(id) && removingLife.containsKey(id)
                                && removingLife.get(id) != World.mark(store.get(id).state()));
        // The decision rule takes it for the entity as it is now, which may have come here since it was asked.
        removing.stream()
                .filter(askedRemovals::containsKey)
                .forEach(id -> askedRemovals.put(id, maps.ownership().version(id)));
        var cells = new TreeMap<String, TetreeKey<?>>();
        store.forEach((id, resident) -> cells.put(id, resident.cell()));
        var crossings = new ArrayList<SubmitRule.Crossing>();
        crossing.forEach((id, bubble) -> {
            if (store.containsKey(id)) {
                crossings.add(new SubmitRule.Crossing(id, bubble, store.get(id).state()));
            }
        });
        // As SilenceWatch does: what is still so, and not again what the map has of this node already.
        var said = new ArrayList<Silent>(silent.stream()
                                               .filter(s -> maps.ownership()
                                                                .node(s.node())
                                                                .filter(n -> n.evictedBy() == null
                                                                             && n.run() == s.run()
                                                                             && n.beats() == s.beats()
                                                                             && !self.equals(n.silentBy()))
                                                                .isPresent())
                                               .toList());
        if (reassignment != null) {
            progress = reassignment.progress(maps);
            said.addAll(reassignment.silent(maps));
        }
        var takeovers = takeovers();
        if (progress != null && progress != Reassignment.Progress.CONTINUE) {
            reassignment = null;
        }
        var offered = crossings.stream()
                               .filter(c -> verdict(c.entityId()) == RunRule.Verdict.RUN
                                            && !outbox.moves(c.entityId(), maps.ownership().version(c.entityId()), maps)
                                            && maps.ownership().awaited(c.entityId()).isEmpty() && maps.placement()
                                                                                                .get(c.targetBubble())
                                                                                                .map(e -> !e.node()
                                                                                                           .equals(self))
                                                                                                .orElse(false))
                               .map(SubmitRule.Crossing::entityId)
                               .toList();
        // As the tick does (RDR-025, "The node's tick"): it decides on a copy of the maps.
        var copied = new RunRule.NodeView(true, self, maps.copy(), outbox, states, regions, rejected, leased);
        var decision = SubmitRule.decide(new SubmitRule.Inputs(
        copied, creations.snapshot(), cells, padding, seed == null ? List.of() : seed, loads, nextRun, null, world.tick,
        crossings,
        List.copyOf(removing), takeovers, confirmed, RegionsToGive.Now.NOTHING, beatDue, markDue, said,
        Set.copyOf(ended), view,
        log.members(),
        maxUndecided, maxBatchBytes));
        if (!outbox.isOpen(self, maps)) {
            // Refused, every one: none of them waits for the log. What was taken up before stays frozen.
            removing.stream()
                    .filter(id -> !outbox.freezes(id, maps.ownership().version(id), maps))
                    .forEach(askedRemovals::remove);
        }
        var previous = outbox;
        outbox = decision.outbox();
        for (var id : removing) {
            if (removingLife.containsKey(id) && removalIds(outbox).contains(id) && !removalIds(previous).contains(id)) {
                takenRemovals.put(id, removingLife.get(id));
            }
        }
        for (var id : decision.departed()) {
            world.departed.add(id);
            store.remove(id);
            crossing.remove(id);
            askedRemovals.remove(id);
            creations.forget(id, maps, outbox);
        }
        if (outbox.run() == nextRun) {
            nextRun = world.freshRun();
        }
        refusals = new SubmitRule.Refusals(refusals.fewerThanFour() + decision.refusals().fewerThanFour(),
                                           refusals.targetAbsent() + decision.refusals().targetAbsent(),
                                           refusals.targetPadding() + decision.refusals().targetPadding(),
                                           refusals.atLimit() + decision.refusals().atLimit(),
                                           refusals.mayNotRun() + decision.refusals().mayNotRun(),
                                           refusals.overtaken() + decision.refusals().overtaken());
        if (decision.newBatch() != null && decision.refusals().equals(SubmitRule.Refusals.NONE)
            && !offered.isEmpty()) {
            var taken = decision.newBatch().moves().stream().map(Move::entityId).toList();
            if (offered.stream().anyMatch(id -> !taken.contains(id) && !removing.contains(id))) {
                cuts++;
            }
        }
        overtaken += decision.refusals().overtaken();
        removing.clear();
        removingLife.clear();
        ended.clear();
        for (var batch : decision.submit()) {
            if (batch.opens()) {
                openedRuns.add(batch.id().run());
            }
            submitted.add(batch);
            log.submitWatched(batch);
        }
        return decision;
    }

    /** The identifiers that the outbox has a removal for, in a batch or held. */
    private static Set<String> removalIds(Outbox outbox) {
        var ids = new HashSet<String>();
        outbox.undecided().forEach(b -> b.removals().forEach(r -> ids.add(r.entityId())));
        outbox.heldRemovals().forEach(r -> ids.add(r.entityId()));
        return ids;
    }

    private void countGivenUpHeld(Outbox before, Outbox after) {
        before.heldRemovals().stream().filter(r -> !after.heldRemovals().contains(r)).forEach(this::countLaterLife);
    }

    private void countLaterLife(Removal removal) {
        var mark = takenRemovals.get(removal.entityId());
        if (mark != null && world.madeAgainSince(removal.entityId(), mark)) {
            givenUpForALaterLife++;
        }
    }

    /** The entities that the ownership map has in the regions whose state the node has: from their snapshots. */
    private void build() {
        if (built || !outbox.isOpen(self, maps)) {
            return;
        }
        built = true;
        maps.ownership().entities().forEach((id, entry) -> {
            if (entry.owner().equals(self) && hasRegion(entry.bubble())) {
                var cell = maps.placement().get(entry.bubble()).orElseThrow().cell();
                if (store.putIfAbsent(id, new Resident(cell, entry.state())) == null) {
                    copies.add(id);
                }
            }
        });
    }

    private boolean hasRegion(UUID region) {
        return RunRule.hosts(region, nodeView()) && regions.has(region, maps.placement().hosting(region).orElseThrow());
    }

    @Override
    public void decided(Batch batch, long height) {
        var given = regions.held();
        var result = maps.apply(batch, height);
        applied.add(result);
        if (result.status() == ApplyResult.Status.APPLIED) {
            appliedIds.add(batch.id());
        }
        regions.applied(result, maps, outbox.run(), region -> residents(region, maps), states);
        if (result.regions().stream().anyMatch(ApplyResult.RegionChange::moved)) {
            leaveWithTheirRegion();
        }
        states.applied(batch.id(), result, outbox, this::current);
        if (!unreported.contains(batch.id())) {
            var held = outbox;
            outbox = outbox.report(batch.id(), result);
            countGivenUpHeld(held, outbox);
        }
        for (var change : result.regions()) {
            if (change.moved() && !RunRule.hosts(change.region(), nodeView())) {
                residents(change.region(), maps).forEach(e -> {
                    store.remove(e.entityId());
                    crossing.remove(e.entityId());
                    creations.went(e.entityId());
                });
            }
        }
        var written = new ArrayList<String>();
        for (var moved : result.moved()) {
            var id = moved.move().entityId();
            written.add(id);
            if (moved.now().owner().equals(self)) {
                var cell = maps.placement().get(moved.now().bubble()).orElseThrow().cell();
                var resident = store.get(id);
                if (moved.now().awaited() != null && moved.from().equals(self)
                    && openedRuns.contains(batch.id().run())) {
                    got.add(World.wait(id, moved.now().awaited()));
                }
                if (resident != null && moved.now().awaited() == null && moved.from().equals(self)
                    && batch.id().run() == outbox.run()) {
                    // To itself: the node has the entity, and it goes on from where it is. Not so in the blocks of an
                    // earlier process, which come again after a restart.
                    store.put(id, new Resident(hosts(resident.cell()) ? resident.cell() : cell, resident.state()));
                    if (Long.valueOf(moved.move().version()).equals(askedRemovals.get(id))) {
                        askedRemovals.put(id, moved.now().version());
                    }
                } else if (hasRegion(moved.now().bubble())) {
                    store.put(id, new Resident(cell, moved.now().state()));
                    copies.add(id);
                } else {
                    store.remove(id); // built with its region
                }
                crossing.remove(id);
            } else if (moved.from().equals(self)) {
                if (store.remove(id) != null && moved.now().awaited() != null
                    && openedRuns.contains(batch.id().run())) {
                    got.add(World.wait(id, moved.now().awaited()));
                }
                crossing.remove(id);
            }
        }
        for (var removed : result.removed()) {
            written.add(removed.entityId());
            if (removed.owner().equals(self)) {
                store.remove(removed.entityId());
            }
        }
        for (var id : written) {
            if (RunRule.identifierRepeats(id, creations.contains(id), self, maps)) {
                rejected.add(id);
                reports.add("duplicate " + id + " here and at " + maps.ownership().creator(id).orElseThrow());
            }
        }
        // What the map no longer waits for may be awaited again only in another life of the identifier.
        result.settled().forEach(s -> got.remove(World.wait(s.entityId(), s.awaited())));
        for (var settled : result.settled()) {
            // A takeover puts the state that the source had into the map: the copy made at the move is older.
            if (settled.released() && copies.contains(settled.entityId())) {
                var state = maps.ownership().owned(settled.entityId()).orElseThrow().state();
                store.computeIfPresent(settled.entityId(), (id, copy) -> new Resident(copy.cell(), state));
            }
        }
        result.removed().forEach(r -> got.removeIf(wait -> wait.startsWith(r.entityId() + "|")));
        result.removed().forEach(removed -> forgetRemoved(removed.entityId()));
        result.duplicates().forEach(d -> reports.add("duplicate " + d.entityId() + " of " + d.claimant()));
        result.paddingConflicts().forEach(c -> reports.add("padding " + c.bubble()));
        if (maps.ownership().isClosed(self, outbox.run())) {
            mayGoBack(given); // these are gone already
            runEnded();
        }
        exchange();
        if (world.saves != null) {
            world.saves.applied(this, result);
        }
    }

    private boolean hosts(TetreeKey<?> cell) {
        return maps.placement().covering(cell).map(e -> RunRule.hosts(e.bubble(), nodeView())).orElse(false);
    }

    @Override
    public void failed(ApplyFailure cause) {
        failure = cause;
    }

    @Override
    public String toString() {
        return world.name(self);
    }
}
