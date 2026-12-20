/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.PackHuntingBehavior;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.behavior.PreyBehavior;
import com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.topology.Clearance;
import com.hellblazer.luciferase.simulation.topology.CollapseProposal;
import com.hellblazer.luciferase.simulation.topology.SplitPlane;
import com.hellblazer.luciferase.simulation.topology.SplitProposal;
import com.hellblazer.luciferase.simulation.topology.TopologyExecutor;
import com.hellblazer.luciferase.simulation.topology.TopologyMetrics;
import com.hellblazer.luciferase.simulation.topology.events.CollapseEvent;
import com.hellblazer.luciferase.simulation.topology.events.MergeEvent;
import com.hellblazer.luciferase.simulation.topology.events.SplitEvent;
import com.hellblazer.luciferase.simulation.topology.events.TopologyEvent;
import com.hellblazer.luciferase.simulation.topology.events.TopologyEventListener;
import com.hellblazer.luciferase.simulation.topology.metrics.DensityMonitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Tuple3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Predator/prey simulation on a partition grid with live bubble splits and sibling collapses.
 * <p>
 * The world is {@code [0,worldSize]^3} in raw Tetree coordinates, where {@link Config#worldSize()} is the
 * cube edge of a Tetree level; positions are not scaled. The grid is
 * a {@link TetreeBubbleGrid} partition of that one cube into its six Kuhn tetrahedra
 * ({@link TetreeBubbleGrid#createOneCubeBubbles}): every point of
 * the world is owned by exactly one leaf bubble, and an entity's owner is always resolved by
 * {@link TetreeBubbleGrid#resolveLeafKey} (the deepest registered leaf containing the point), never by
 * ad hoc assignment.
 * <p>
 * Topology changes use the public {@link TopologyExecutor#execute}: a {@link SplitProposal} replaces an
 * overcrowded leaf with its 8 Bey children, and a {@link CollapseProposal} replaces a complete set of 8
 * sibling leaves with their parent when their summed population is small. The arbitrary two-bubble
 * {@code MergeProposal} is rejected by design (RDR-018 AC-4) and is never sent.
 * <p>
 * Prey spawn in herds. Each herd is steered toward a waypoint that changes every
 * {@link Config#herdHopTicks()} ticks, so a herd fills a cell (split), moves on, and leaves its cell
 * sparse (collapse). The simulation is single-threaded: call {@link #tick()} from one thread. Time for
 * the executor, density monitor and proposals is simulation time ({@code tick * 50 ms}), not wall time.
 * <p>
 * <b>What a tick does with entities</b> (RDR-024 step 1d, Luciferase-rfxk9.4). Four phases, each finished for every
 * bubble before the next begins:
 * <ol>
 *   <li><b>Snapshot</b>: every bubble freezes its records into a {@link BubbleSnapshot} with a grid index whose cell
 *       side is R_max, the largest sensing radius over the run's behaviours. Once every snapshot is built the tick
 *       counter advances and each bubble takes the entity box of its snapshot ({@link EnhancedBubble#entityBox()},
 *       RDR-024 step 2, Luciferase-rfxk9.5); a snapshot that refuses a record (a non-finite position or velocity)
 *       throws before either, so that tick changes nothing.</li>
 *   <li><b>Sense</b>: every entity computes its next velocity through a {@link Perception} over its bubble's
 *       snapshot, with a random stream that depends on the run seed, its id and the tick. Nothing is written: not a
 *       position, not a velocity, not an owner.</li>
 *   <li><b>Apply</b>: positions and velocities are written, and an entity whose new position is in another leaf
 *       moves, with its record, to that leaf (the accountant is asked first). A non-finite new position or velocity is
 *       refused: the entity keeps its old state, the refusal is counted ({@link #movesRefusedNonFinite()}) and its id is
 *       logged once at error, so one bad value costs one entity's move.</li>
 *   <li><b>Topology</b>: split and collapse checks.</li>
 * </ol>
 * Every entity therefore senses the state at the start of the tick, whichever entity or leaf is visited first, and
 * no order in the tick can change the trajectory ({@code PredatorPreyGridVisitOrderTest}). Sensing sees the
 * entities of the entity's own leaf only; ghosts from the neighbouring leaves are step 3.
 */
public final class PredatorPreyGridSimulation implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PredatorPreyGridSimulation.class);

    /** Keys of the refusals whose stack trace has been logged already (once per entity id). */
    private final java.util.Set<String> refusalsLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Ids of the entities whose non-finite move has been logged already (once per entity). */
    private final java.util.Set<String> nonFiniteLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private final AtomicLong movesRefusedNonFinite = new AtomicLong();

    /** The world edge the herd waypoints, herd spread and spawn margin below were tuned for. */
    private static final float      REFERENCE_WORLD  = 100f;
    /** The cube edge of level 1, the coarsest level a grid of six leaves can be made at. */
    private static final float      MAX_WORLD_SIZE   = 1 << 20;
    public static final long        TICK_MS          = 50L;
    public static final int         PROBE_INTERVAL   = 100;
    private static final float      DELTA_TIME       = TICK_MS / 1000.0f;
    private static final float      SPAWN_MARGIN     = 2.0f;
    private static final float      POSITION_EPSILON = 0.01f;
    private static final float      HERD_SIGMA       = 6.0f;
    private static final float      HERD_ACCEL       = 60.0f;
    private static final int        FAILED_SPLIT_RETRY_TICKS = 200;

    /**
     * Herd waypoints, given for a world of {@link #REFERENCE_WORLD} and multiplied by
     * {@code worldSize / 100} for the configured world, as are {@link #HERD_SIGMA} and
     * {@link #SPAWN_MARGIN}. A herd spawns at the waypoint with its own index and moves to the next one
     * every {@link Config#herdHopTicks()} ticks.
     * <p>
     * In the reference world the 12 points are in 12 different level-15 cells over 4 of the 8 cubes, at
     * least 8 units from a cell face and inside {@code [24,77]^3} (prey turn away from the world wall
     * within 23.5 units of it), ordered so that consecutive waypoints are far apart. That does not carry
     * over: the configured world is one cube of six leaves, so there the 12 waypoints share six leaves.
     */
    private static final Point3f[] HERD_CENTRES = {
        new Point3f(52f, 24f, 38f), new Point3f(72f, 48f, 30f), new Point3f(24f, 52f, 38f),
        new Point3f(48f, 30f, 72f), new Point3f(24f, 38f, 52f), new Point3f(30f, 72f, 48f),
        new Point3f(38f, 24f, 52f), new Point3f(72f, 30f, 48f), new Point3f(38f, 52f, 24f),
        new Point3f(30f, 48f, 72f), new Point3f(52f, 38f, 24f), new Point3f(48f, 72f, 30f),
    };

    /**
     * Simulation parameters.
     *
     * @param seed                   seed for every random source
     * @param worldSize              edge of the world cube {@code [0,worldSize]^3}; it must be the cube edge
     *                               of a Tetree level (a power of two up to 2^20: 256, 512, 1024, and so
     *                               on) and at least {@code 2^maxRefinementLevels}, so that a leaf can be
     *                               split that many times before level 21; any other value is refused. With
     *                               the demo's behaviours (R_max 45, the pack hunters' radius) the world must
     *                               also be at least 128: a smaller world has leaves whose clearance (edge over
     *                               the square root of 3) is not above 45, and the simulation constructor fails
     *                               with R_max and the clearance in the message (RDR-024 step 4)
     * @param herdCount              prey herds, 1 to 12
     * @param preyPerHerd            prey spawned around each herd centre
     * @param scatteredPrey          prey spawned uniformly over the world
     * @param predators              predators spawned uniformly over the world
     * @param splitThreshold         a leaf holding more entities than this is split
     * @param collapseThreshold      8 sibling leaves holding fewer entities than this in total collapse
     * @param topologyCheckInterval  ticks between topology checks
     * @param minAgeTicks            ticks a new leaf set cannot collapse, and a new collapsed leaf cannot split
     * @param maxRefinementLevels    a leaf this many levels below the base partition level is never split
     * @param herdHopTicks           ticks between herd waypoint changes
     */
    public record Config(long seed, float worldSize, int herdCount, int preyPerHerd, int scatteredPrey, int predators,
                         int splitThreshold, int collapseThreshold, int topologyCheckInterval,
                         int minAgeTicks, int maxRefinementLevels, int herdHopTicks) {
        public Config {
            if (!isLevelCubeEdge(worldSize)) {
                throw new IllegalArgumentException("worldSize must be the cube edge of a Tetree level (a power of two from 1 to "
                                                   + (int) MAX_WORLD_SIZE + ", for example 256, 512 or 1024), got "
                                                   + worldSize);
            }
            if (herdCount < 1 || herdCount > HERD_CENTRES.length) {
                throw new IllegalArgumentException("herdCount must be 1.." + HERD_CENTRES.length);
            }
            if (collapseThreshold >= splitThreshold) {
                throw new IllegalArgumentException("collapseThreshold must be below splitThreshold");
            }
            if (topologyCheckInterval <= 0 || herdHopTicks <= 0 || minAgeTicks < 0 || maxRefinementLevels < 1) {
                throw new IllegalArgumentException("intervals must be positive");
            }
            // The base cells have the world's edge, at level 21 - log2(worldSize); level 21 is the deepest.
            if (maxRefinementLevels > 21 || worldSize < (1 << maxRefinementLevels)) {
                throw new IllegalArgumentException("worldSize " + worldSize + " leaves no room for " + maxRefinementLevels
                                                   + " refinement level(s) above Tetree level 21; it must be at least "
                                                   + (maxRefinementLevels > 21 ? "2^" + maxRefinementLevels
                                                                               : String.valueOf(1 << maxRefinementLevels)));
            }
        }

        /**
         * The browser demo: a world of 512, 3 herds of 260 prey, 300 scattered prey, 40 predators; a herd
         * hops every 20 s.
         */
        public static Config defaults() {
            return new Config(42L, 512f, 3, 260, 300, 40, 150, 60, 20, 300, 1, 400);
        }
    }

    /** True when {@code size} is {@code 2^(21-L)} for a Tetree level {@code L} from 1 to 21. */
    static boolean isLevelCubeEdge(float size) {
        if (!(size >= 1f) || size > MAX_WORLD_SIZE || size != (int) size) {
            return false;
        }
        return Integer.bitCount((int) size) == 1;
    }

    /** Entity bookkeeping seen from three independent sides; all three totals must be equal. */
    public record Probe(long tick, int bubbles, int accountantTotal, int bubbleSideTotal, int distinctIds,
                        boolean accountantValid) {
        public boolean consistent() {
            return accountantValid && accountantTotal == bubbleSideTotal && bubbleSideTotal == distinctIds;
        }
    }

    /** A leaf and its records as the tick began. */
    private record Snapshot(EnhancedBubble bubble, BubbleSnapshot frozen) {}

    /** What the sense phase decided for one entity: its record as the tick began, and the velocity it computed. */
    private record Decision(EnhancedBubble bubble, EnhancedBubble.EntityRecord record, Vector3f velocity) {}

    /** The phases of a tick, in order. */
    enum Phase { SNAPSHOT, SENSE, APPLY, TOPOLOGY }

    /** Told when each phase of a tick starts and finishes. For tests and measurement; the default does nothing. */
    interface PhaseListener {
        default void started(Phase phase) {}

        default void finished(Phase phase) {}
    }

    private volatile long                 tick;
    private final Config                   config;
    private final WorldBounds              world;
    private final float                    worldScale;
    private final Random                   random;
    private final TetreeBubbleGrid         grid;
    private final EntityAccountant         accountant;
    private final TopologyMetrics          metrics    = new TopologyMetrics();
    private final TopologyExecutor         executor;
    private final DensityMonitor           densityMonitor;
    private final PreyBehavior             preyBehavior;
    private final PackHuntingBehavior      predatorBehavior;
    /**
     * The run-wide binding of an entity type to its behaviour. Velocity, type and sensing radius of an entity
     * live in its bubble's record, not here; only {@link #herdOf} is still per-entity state kept by the
     * simulation.
     */
    private final Map<EntityType, EntityBehavior> behaviorOf = new EnumMap<>(EntityType.class);
    /** R_max: the largest sensing radius over the run's behaviours (RDR-024 step 4). */
    private final float                    maxSensingRadius;
    private final Map<String, Integer>     herdOf     = new HashMap<>();
    private final Map<UUID, Long>          noSplitUntil    = new HashMap<>();
    private final Map<UUID, Long>          noCollapseUntil = new HashMap<>();
    private final AtomicInteger            splitsOk        = new AtomicInteger();
    private final AtomicInteger            splitsFailed    = new AtomicInteger();
    private final AtomicInteger            splitsNotProposed = new AtomicInteger();
    private final AtomicInteger            collapsesOk     = new AtomicInteger();
    private final AtomicInteger            collapsesFailed = new AtomicInteger();
    private final AtomicInteger            mergeEvents     = new AtomicInteger();
    private final Clock                    simClock        = () -> tick * TICK_MS;
    private volatile Runnable              topologyChangeHook = () -> {};
    private volatile Runnable              tickHook           = () -> {};
    /** The order the tick visits leaves in, in every phase; null is the grid's own order. Set by a test that shows the order does not matter. */
    private volatile Comparator<EnhancedBubble> visitOrder;
    /** When set, the records the store returns are shuffled before the snapshot is taken. Set by a test. */
    private volatile Random storeOrderShuffle;
    /** When set, the entities of each bubble are visited in this order in the sense and apply phases. Set by a test. */
    private volatile Comparator<EnhancedBubble.EntityRecord> entityOrder;
    private volatile PhaseListener phaseListener = new PhaseListener() {};
    private volatile Map<UUID, String>     displayStates      = Map.of();

    public PredatorPreyGridSimulation(Config config) {
        this(config, new EntityAccountant());
    }

    /** A simulation that uses {@code accountant}: for a test that makes it refuse a move. */
    PredatorPreyGridSimulation(Config config, EntityAccountant accountant) {
        this.accountant = accountant;
        this.config = config;
        this.random = new Random(config.seed());
        this.world = new WorldBounds(0f, config.worldSize());
        this.worldScale = config.worldSize() / REFERENCE_WORLD;

        grid = new TetreeBubbleGrid((byte) 21);
        grid.createOneCubeBubbles(config.worldSize(), 10L);

        // The behaviours do not depend on the grid or the executor, so R_max is known before the executor is built.
        preyBehavior = new PreyBehavior(35.0f, 18.0f, 25.0f, 0.6f, 1.5f, 1.0f, 1.0f, 3.0f, world,
                                        new Random(config.seed() + 1));
        predatorBehavior = new PackHuntingBehavior(45.0f, 13.0f, 18.0f, 0.8f, world,
                                                   new Random(config.seed() + 2));
        behaviorOf.put(EntityType.PREY, preyBehavior);
        behaviorOf.put(EntityType.PREDATOR, predatorBehavior);

        // RDR-024 step 4. R_max must be below the clearance of the smallest leaf present: the executor checks that
        // against the grid when it is built. A later split is checked by the splitter, which has R_max for good.
        float rMax = 0f;
        for (var behavior : behaviorOf.values()) {
            rMax = Math.max(rMax, behavior.sensingRadius());
        }
        maxSensingRadius = rMax;
        try {
            executor = new TopologyExecutor(grid, accountant, metrics, rMax);
        } catch (IllegalArgumentException refused) {
            close();
            throw new IllegalArgumentException("worldSize " + config.worldSize() + ": " + refused.getMessage(), refused);
        }
        executor.setClock(simClock);
        executor.addListener(this::onTopologyEvent);

        densityMonitor = new DensityMonitor(config.splitThreshold(), Math.max(1, config.collapseThreshold() / 8));
        densityMonitor.setClock(simClock);

        spawn();
        densityMonitor.update(accountant.getDistribution());
        displayStates = computeDisplayStates(accountant.getDistribution());
        log.info("Spawned {} entities in {} base cells (partition level {}), seed {}", accountant.getDistribution()
                 .values().stream().mapToInt(Integer::intValue).sum(), grid.getBubbleCount(), grid.getBaseLevel(),
                 config.seed());
    }

    // ---------------------------------------------------------------------------------------------
    // Accessors
    // ---------------------------------------------------------------------------------------------

    public TetreeBubbleGrid grid() { return grid; }

    public Config config() { return config; }

    /** The world cube, {@code [0, config.worldSize()]} on each axis. */
    public WorldBounds world() { return world; }

    /** Where herd {@code herd} spawns: its first waypoint, scaled to the configured world. */
    Point3f herdSpawnCentre(int herd) { return herdCentre(herd); }

    public EntityAccountant accountant() { return accountant; }

    public TopologyExecutor executor() { return executor; }

    public DensityMonitor densityMonitor() { return densityMonitor; }

    public long currentTick() { return tick; }

    /**
     * The moves the apply phase has refused because the behaviour returned a non-finite velocity (or the move gave
     * a non-finite position), counted over the whole run, once per entity per tick. Each is a bug in a behaviour.
     */
    public long movesRefusedNonFinite() { return movesRefusedNonFinite.get(); }

    public int splitsSucceeded() { return splitsOk.get(); }

    public int splitsFailed() { return splitsFailed.get(); }

    /**
     * RDR-024 Day 2 counter "splits refused by the clearance check": the sum of {@link #splitsNotProposedForClearance()}
     * and the splitter's own refusals ({@code executor().getMetrics().splitsRefusedByClearance()}). Neither is in
     * {@link #splitsFailed()}, which counts splits that were executed and failed.
     */
    public long splitsRefusedByClearance() {
        return splitsNotProposed.get() + metrics.splitsRefusedByClearance();
    }

    /**
     * Times a leaf above the split threshold was skipped because its children's clearance would not be above R_max:
     * once per topology check per such leaf, with no proposal built. The splitter's own refusal still enforces the
     * bound; this is the demo's cheap pre-check.
     */
    public long splitsNotProposedForClearance() { return splitsNotProposed.get(); }

    /** R_max, the largest sensing radius over the run's behaviours. */
    float maxSensingRadius() { return maxSensingRadius; }

    public int collapsesSucceeded() { return collapsesOk.get(); }

    public int collapsesFailed() { return collapsesFailed.get(); }

    /** MergeEvents the executor fired. A MergeProposal produces one, so this stays 0: none is ever sent. */
    public int mergeEventsSeen() { return mergeEvents.get(); }

    /** Registers a listener for every topology event the executor fires (splits and collapses). */
    public void addTopologyListener(TopologyEventListener listener) { executor.addListener(listener); }

    /** Bubble ids that still hold a cooldown entry; the entries of removed bubbles are pruned. */
    java.util.Set<UUID> cooldownBubbleIds() {
        var ids = new HashSet<>(noSplitUntil.keySet());
        ids.addAll(noCollapseUntil.keySet());
        return ids;
    }

    /** Makes the tick visit leaves in this order instead of the grid's map order; null restores it. For tests. */
    void setVisitOrder(Comparator<EnhancedBubble> order) { this.visitOrder = order; }

    /**
     * Makes the tick shuffle each bubble's records, as the store returned them, with a stream seeded by
     * {@code seed} before the snapshot is taken: the same as a store that holds the entities in another order.
     * For tests; the tick must give the same result.
     */
    void setStoreOrderShuffle(long seed) { this.storeOrderShuffle = new Random(seed); }

    /**
     * Makes the tick visit the entities of each bubble in this order, in the sense phase and so in the apply phase
     * too, which applies decisions in the order they were made; null restores the store's order. For tests; the
     * tick must give the same result.
     */
    void setEntityOrder(Comparator<EnhancedBubble.EntityRecord> order) { this.entityOrder = order; }

    /** Listens for the start and end of each phase of the tick; null restores the listener that does nothing. For tests and measurement. */
    void setPhaseListener(PhaseListener listener) { this.phaseListener = listener != null ? listener : new PhaseListener() {}; }

    /** The cell side of the snapshot index: R_max, raised to {@link BubbleSnapshot#MIN_CELL_SIDE} when R_max is smaller. */
    float snapshotCellSide() { return Math.max(maxSensingRadius, BubbleSnapshot.MIN_CELL_SIDE); }

    /** The behaviour bound to {@code type}. */
    EntityBehavior behaviorFor(EntityType type) { return behaviorOf.get(type); }

    /**
     * Binds {@code behavior} to {@code type} from the next tick on. Entities already spawned keep the sensing
     * radius their record carries, so a test can bind a behaviour that asks for more than the record allows. For tests.
     * The run's largest sensing radius and its clearance check were fixed at construction and are not recomputed
     * here, so a behaviour bound this way that declares a larger radius is not checked against the clearance.
     */
    void bindBehavior(EntityType type, EntityBehavior behavior) { behaviorOf.put(type, behavior); }

    /** Called on the tick thread at the end of every tick, when no entity is moving. */
    public void setTickHook(Runnable hook) { this.tickHook = hook; }

    /**
     * The density state the page shows for a bubble, as of the last topology check. It follows what the
     * demo will do: {@code NEEDS_SPLIT} only for a leaf that can still be split, {@code AT_CAP} for a
     * leaf over the split threshold at the refinement limit, {@code NEEDS_MERGE} and
     * {@code APPROACHING_MERGE} only for a member of a complete sibling set that is close to collapsing.
     * A base-partition cell is never merge-eligible and is never reported as such.
     */
    public String displayState(UUID bubbleId) { return displayStates.getOrDefault(bubbleId, "NORMAL"); }

    /** Called on the tick thread after a topology check that changed the grid, once the grid is stable. */
    public void setTopologyChangeHook(Runnable hook) { this.topologyChangeHook = hook; }

    @Override
    public void close() {
        for (var bubble : new ArrayList<>(grid.getAllBubbles())) {
            bubble.close();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Tick
    // ---------------------------------------------------------------------------------------------

    /** Advances the simulation by one 50 ms step: snapshot, sense, apply, topology (see the class comment). */
    public void tick() {
        var listener = phaseListener;

        // Snapshot: every bubble freezes its records. Nothing has moved yet, so all snapshots are of the same instant.
        listener.started(Phase.SNAPSHOT);
        var shuffle = storeOrderShuffle;
        var entities = entityOrder;
        var cellSide = snapshotCellSide();
        var snapshots = new ArrayList<Snapshot>();
        for (var bubble : grid.getAllBubbles()) {
            var records = new ArrayList<>(bubble.getAllEntityRecords());
            if (shuffle != null) {
                Collections.shuffle(records, shuffle);
            }
            if (entities != null) {
                records.sort(entities);
            }
            snapshots.add(new Snapshot(bubble, BubbleSnapshot.forBubble(bubble.id(), records, cellSide)));
        }
        // Every snapshot was built, so none refused a position or a velocity. Only now does the tick count and every
        // bubble take its entity box, so a tick whose snapshot phase throws changes neither the counter nor any box
        // (nothing before this point reads the counter, so the trajectories are those of a counter incremented first).
        tick++;
        for (var snapshot : snapshots) {
            snapshot.bubble().recordSnapshot(snapshot.frozen());
        }
        var order = visitOrder;
        if (order != null) {
            snapshots.sort((a, b) -> order.compare(a.bubble(), b.bubble()));
        }
        listener.finished(Phase.SNAPSHOT);

        // Sense: every entity decides its next velocity from its bubble's snapshot. Nothing is written.
        listener.started(Phase.SENSE);
        var decisions = new ArrayList<Decision>();
        for (var snapshot : snapshots) {
            for (var record : snapshot.frozen().records()) {
                decisions.add(sense(snapshot, record));
            }
        }
        listener.finished(Phase.SENSE);

        // Apply: positions and velocities are written, and an entity that left its leaf moves, with its record, to
        // the leaf that owns its new position. Each decision touches its own entity only, so the order does not matter,
        // as long as every id is held by one bubble. An id held by two (a state a bug can cause; see
        // PredatorPreyGridDuplicateIdTest) has two decisions, and whether a move into a bubble that holds the id is
        // refused can depend on which decision was applied first. The 1c crossings, applied in id order, depended on
        // the order in the same way.
        listener.started(Phase.APPLY);
        for (var decision : decisions) {
            apply(decision);
        }
        listener.finished(Phase.APPLY);

        listener.started(Phase.TOPOLOGY);
        if (tick % config.topologyCheckInterval() == 0) {
            checkTopology();
        }
        listener.finished(Phase.TOPOLOGY);
        tickHook.run();
        if (tick % PROBE_INTERVAL == 0) {
            var p = probe();
            log.info("PPDEMO tick={} bubbles={} accountantTotal={} bubbleSideTotal={} distinctIds={} "
                     + "accountantValid={} splits={}/{} collapses={}/{} mergeEvents={}",
                     p.tick(), p.bubbles(), p.accountantTotal(), p.bubbleSideTotal(), p.distinctIds(),
                     p.accountantValid(), splitsOk.get(), splitsOk.get() + splitsFailed.get(),
                     collapsesOk.get(), collapsesOk.get() + collapsesFailed.get(), mergeEvents.get());
        }
    }

    /** Counts entities from the accountant, from the bubbles' own stores, and as distinct ids. */
    public Probe probe() {
        int accountantTotal = accountant.getDistribution().values().stream().mapToInt(Integer::intValue).sum();
        int bubbleSide = 0;
        var ids = new HashSet<String>();
        for (var bubble : grid.getAllBubbles()) {
            var entities = bubble.getEntities();
            bubbleSide += entities.size();
            ids.addAll(entities);
        }
        return new Probe(tick, grid.getBubbleCount(), accountantTotal, bubbleSide, ids.size(),
                         accountant.validate().success());
    }

    // ---------------------------------------------------------------------------------------------
    // Movement and ownership
    // ---------------------------------------------------------------------------------------------

    /** One entity's decision: its velocity from what it senses in its bubble's snapshot. Reads the snapshot only. */
    private Decision sense(Snapshot snapshot, EnhancedBubble.EntityRecord record) {
        var id       = record.id();
        var position = record.position();
        var behavior = behaviorOf.get(record.type());

        // What the entity senses: its own bubble as it was when the tick began, out to the radius its record
        // carries, with a random stream that depends on the run seed, its id and this tick only.
        var perception = Perception.of(snapshot.frozen(), id, position, record.sensingRadius(), tick, config.seed());
        // The behaviour gets its own copy of the velocity: the record is the snapshot's, shared by every query.
        var newVelocity = behavior.computeVelocity(perception, new Vector3f(record.velocity()), DELTA_TIME);
        steerHerd(id, position, newVelocity);
        return new Decision(snapshot.bubble(), record, newVelocity);
    }

    /** Writes one decision: the new position and velocity, in the same leaf or, if the entity left it, in the leaf that owns it. */
    private void apply(Decision decision) {
        var bubble      = decision.bubble();
        var record      = decision.record();
        var id          = record.id();
        var position    = record.position();
        var newVelocity = decision.velocity();

        var newPosition = new Point3f(position.x + newVelocity.x * DELTA_TIME,
                                      position.y + newVelocity.y * DELTA_TIME,
                                      position.z + newVelocity.z * DELTA_TIME);
        reflect(newPosition, newVelocity);

        if (!isFinite(newPosition) || !isFinite(newVelocity)) {
            // A behaviour returned a NaN or infinite velocity (or the move overflowed): the entity keeps its old
            // position and velocity, so the bad value costs this entity its move and not the run. The snapshot of
            // the next tick would otherwise refuse the record and every later tick would throw.
            movesRefusedNonFinite.incrementAndGet();
            if (nonFiniteLogged.add(id)) {
                log.error("Entity {} refused a non-finite move at tick {}: position {} -> {}, velocity {} -> {}; it keeps "
                         + "its old state (logged once for this entity)", id, tick, position, newPosition, record.velocity(),
                         newVelocity);
            }
            return;
        }

        var owner = ownerOf(newPosition);
        if (owner == null) {
            // reflect() keeps every position below the world's edge, where a leaf always owns it; stay
            // put rather than lose the entity if that is ever broken.
            log.warn("No leaf owns {} (entity {}); keeping it at {}", newPosition, id, position);
            bubble.updateEntityPosition(id, position, newVelocity);
            return;
        }

        if (owner.id().equals(bubble.id())) {
            bubble.updateEntityPosition(id, newPosition, newVelocity);
        } else {
            changeOwner(bubble, owner, record, newPosition, newVelocity);
        }
    }

    private static boolean isFinite(Tuple3f t) {
        return Float.isFinite(t.x) && Float.isFinite(t.y) && Float.isFinite(t.z);
    }

    /** Moves an entity's record into the leaf that owns its new position, asking the accountant first. */
    private void changeOwner(EnhancedBubble bubble, EnhancedBubble owner, EnhancedBubble.EntityRecord record,
                             Point3f newPosition, Vector3f newVelocity) {
        var id = record.id();
        if (accountant.moveBetweenBubbles(UUID.fromString(id), bubble.id(), owner.id())) {
            // The accountant agreed: the record leaves one bubble and arrives in the other whole, with its
            // new position and velocity. A refusal (below) has taken nothing out of the source.
            var taken = bubble.takeRecord(id);
            var arriving = (taken != null ? taken : record).withMotion(newPosition, newVelocity);
            try {
                owner.putRecord(arriving);
            } catch (IllegalStateException refused) {
                // The owner already holds this id, which only an earlier bug can cause. The move is undone:
                // the record goes back into the source as it was taken, and the accountant follows it, so the
                // entity stays where it was and nothing is lost (Luciferase-onv6v).
                logRefusal("refused:" + id, "Bubble {} refused entity {} (it already holds that id); keeping it in bubble {}",
                           refused, owner.id(), id, bubble.id());
                var original = taken != null ? taken : record;
                try {
                    bubble.putRecord(original);
                    if (!accountant.moveBetweenBubbles(UUID.fromString(id), owner.id(), bubble.id())) {
                        log.error("Accountant would not move entity {} back from {} to {}; it still names {}",
                                  id, owner.id(), bubble.id(), owner.id());
                    }
                } catch (RuntimeException putBack) {
                    // The source would not take its own record back, so the record is gone from it. The owner
                    // holds a copy of the id, and the accountant names the owner: it stays that way, so the
                    // accountant agrees with the one record that is left. The dropped record is logged in full.
                    logRefusal("putback:" + id, "Bubble {} would not take back entity {} after bubble {} refused it; "
                                                + "the record {} is dropped and the accountant keeps naming {}",
                               putBack, bubble.id(), id, owner.id(), original, owner.id());
                }
            }
        } else {
            log.warn("Accountant refused to move entity {} from {} to {}", id, bubble.id(), owner.id());
        }
    }

    /**
     * Logs a refused move at error. A duplicate that persists is refused on every tick, so the stack trace is
     * logged the first time for each key and a one-line error after that.
     */
    private void logRefusal(String key, String format, Throwable cause, Object... args) {
        if (refusalsLogged.add(key)) {
            var withCause = java.util.Arrays.copyOf(args, args.length + 1);
            withCause[args.length] = cause;
            log.error(format, withCause);
        } else {
            log.error(format, args);
        }
    }

    /** The leaf bubble that owns {@code p}: the grid's deepest-leaf router, not an assignment. */
    private EnhancedBubble ownerOf(Point3f p) {
        var key = grid.resolveLeafKey(grid.getSpatialIndex(), p);
        return key == null ? null : grid.getBubble(key);
    }

    private void steerHerd(String id, Point3f position, Vector3f velocity) {
        var herd = herdOf.get(id);
        if (herd == null) {
            return;
        }
        var target = herdCentre((int) ((herd + tick / config.herdHopTicks()) % HERD_CENTRES.length));
        var pull = new Vector3f(target.x - position.x, target.y - position.y, target.z - position.z);
        if (pull.lengthSquared() > 1e-6f) {
            pull.normalize();
            velocity.scaleAdd(HERD_ACCEL * DELTA_TIME, pull, velocity);
        }
        float limit = preyBehavior.getMaxSpeed() * 1.15f;
        if (velocity.length() > limit) {
            velocity.scale(limit / velocity.length());
        }
    }

    /** Herd waypoint {@code index}, scaled from the reference world to the configured one. */
    private Point3f herdCentre(int index) {
        var c = HERD_CENTRES[index];
        return new Point3f(c.x * worldScale, c.y * worldScale, c.z * worldScale);
    }

    /**
     * The largest coordinate an entity may have. It is strictly below the world's edge at every world
     * size: the six leaves own {@code [0,worldSize)} and nothing owns a point on an upper face. From a
     * world of 2^19 up, {@code worldSize - 0.01f} rounds back to {@code worldSize} in float, so the
     * next float below the edge is the bound there.
     */
    float innerMax() {
        return innerMax(world.max());
    }

    /** {@link #innerMax()} as a function of the world size alone. */
    static float innerMax(float worldSize) {
        return Math.min(worldSize - POSITION_EPSILON, Math.nextDown(worldSize));
    }

    private void reflect(Point3f p, Vector3f v) {
        float lo = world.min() + POSITION_EPSILON;
        float hi = innerMax();
        if (p.x < lo) { p.x = lo; v.x = Math.abs(v.x); } else if (p.x > hi) { p.x = hi; v.x = -Math.abs(v.x); }
        if (p.y < lo) { p.y = lo; v.y = Math.abs(v.y); } else if (p.y > hi) { p.y = hi; v.y = -Math.abs(v.y); }
        if (p.z < lo) { p.z = lo; v.z = Math.abs(v.z); } else if (p.z > hi) { p.z = hi; v.z = -Math.abs(v.z); }
    }

    // ---------------------------------------------------------------------------------------------
    // Spawn
    // ---------------------------------------------------------------------------------------------

    private void spawn() {
        for (int h = 0; h < config.herdCount(); h++) {
            var centre = herdCentre(h);
            float sigma = HERD_SIGMA * worldScale;
            for (int i = 0; i < config.preyPerHerd(); i++) {
                var p = new Point3f(clampSpawn(centre.x + (float) random.nextGaussian() * sigma),
                                    clampSpawn(centre.y + (float) random.nextGaussian() * sigma),
                                    clampSpawn(centre.z + (float) random.nextGaussian() * sigma));
                spawnEntity(p, EntityType.PREY, h);
            }
        }
        for (int i = 0; i < config.scatteredPrey(); i++) {
            spawnEntity(uniformPoint(), EntityType.PREY, -1);
        }
        for (int i = 0; i < config.predators(); i++) {
            spawnEntity(uniformPoint(), EntityType.PREDATOR, -1);
        }
    }

    private Point3f uniformPoint() {
        float margin = SPAWN_MARGIN * worldScale;
        float span = world.max() - world.min() - 2 * margin;
        return new Point3f(world.min() + margin + random.nextFloat() * span,
                           world.min() + margin + random.nextFloat() * span,
                           world.min() + margin + random.nextFloat() * span);
    }

    private float clampSpawn(float v) {
        float margin = SPAWN_MARGIN * worldScale;
        return Math.max(world.min() + margin, Math.min(world.max() - margin, v));
    }

    private void spawnEntity(Point3f position, EntityType type, int herd) {
        var owner = ownerOf(position);
        if (owner == null) {
            throw new IllegalStateException("No leaf owns spawn point " + position);
        }
        // Seeded ids: UUID.randomUUID() would make every run different.
        var uuid = new UUID(random.nextLong(), random.nextLong());
        var id   = uuid.toString();
        var behavior = behaviorOf.get(type);
        var velocity = randomVelocity(behavior.getMaxSpeed());
        owner.putRecord(new EnhancedBubble.EntityRecord(id, position, type, 0L, velocity, type, behavior.sensingRadius()));
        accountant.register(owner.id(), uuid);
        if (herd >= 0) {
            herdOf.put(id, herd);
        }
    }

    private Vector3f randomVelocity(float maxSpeed) {
        float speed = random.nextFloat() * maxSpeed;
        float theta = random.nextFloat() * (float) (2 * Math.PI);
        float phi   = random.nextFloat() * (float) Math.PI;
        return new Vector3f(speed * (float) (Math.sin(phi) * Math.cos(theta)),
                            speed * (float) (Math.sin(phi) * Math.sin(theta)),
                            speed * (float) Math.cos(phi));
    }

    // ---------------------------------------------------------------------------------------------
    // Topology
    // ---------------------------------------------------------------------------------------------

    private void onTopologyEvent(TopologyEvent event) {
        switch (event) {
            case SplitEvent e when e.success() -> {
                // A fresh leaf set is not collapsed straight away: that would undo the split.
                for (var child : e.childBubbleIds()) {
                    noCollapseUntil.put(child, tick + config.minAgeTicks());
                }
            }
            case CollapseEvent e when e.success() -> noSplitUntil.put(e.parentBubbleId(), tick + config.minAgeTicks());
            case MergeEvent e -> mergeEvents.incrementAndGet();
            default -> { }
        }
    }

    private void checkTopology() {
        boolean changed = false;

        var counts = accountant.getDistribution();
        for (var bubble : new ArrayList<>(grid.getAllBubbles())) {
            int count = counts.getOrDefault(bubble.id(), 0);
            if (count <= config.splitThreshold() || noSplitUntil.getOrDefault(bubble.id(), 0L) > tick) {
                continue;
            }
            var key = grid.getKeyForBubble(bubble.id());
            if (key == null || Tet.tetrahedron(key).l() >= grid.getBaseLevel() + config.maxRefinementLevels()) {
                continue;
            }
            // RDR-024 step 4: no proposal for a leaf whose children would not clear R_max. The splitter enforces the
            // same bound; skipping here saves the snapshot and the retry delay of a refusal.
            var childLevel = (byte) (Tet.tetrahedron(key).l() + 1);
            if (!Clearance.allows(maxSensingRadius, Clearance.ofLevel(childLevel))) {
                splitsNotProposed.incrementAndGet();
                continue;
            }
            // The Bey splitter ignores the plane; it only has to be non-null.
            var plane = new SplitPlane(new Point3f(1f, 0f, 0f), Tet.tetrahedron(key).coordinates()[0].x);
            long refusedBefore = metrics.splitsRefusedByClearance();
            var result = executor.execute(new SplitProposal(UUID.randomUUID(), bubble.id(), plane,
                                                            DigestAlgorithm.DEFAULT.getOrigin(),
                                                            simClock.currentTimeMillis()));
            if (!result.success() && metrics.splitsRefusedByClearance() > refusedBefore) {
                // Refused by the splitter, not executed: not a failed split. Unreachable while the check above
                // agrees with the splitter's.
                noSplitUntil.put(bubble.id(), tick + FAILED_SPLIT_RETRY_TICKS);
                log.warn("SPLIT refused tick={} bubble={}: {}", tick, bubble.id(), result.message());
            } else if (result.success()) {
                splitsOk.incrementAndGet();
                changed = true;
                log.info("SPLIT ok tick={} bubble={} entities={} -> {} bubbles", tick, bubble.id(), count,
                         grid.getBubbleCount());
            } else {
                splitsFailed.incrementAndGet();
                noSplitUntil.put(bubble.id(), tick + FAILED_SPLIT_RETRY_TICKS);
                log.warn("SPLIT failed tick={} bubble={}: {}", tick, bubble.id(), result.message());
            }
        }

        counts = accountant.getDistribution();
        for (var group : siblingGroups()) {
            int sum = 0;
            long notBefore = 0L;
            for (var id : group) {
                sum += counts.getOrDefault(id, 0);
                notBefore = Math.max(notBefore, noCollapseUntil.getOrDefault(id, 0L));
            }
            if (sum >= config.collapseThreshold() || notBefore > tick) {
                continue;
            }
            var result = executor.execute(new CollapseProposal(UUID.randomUUID(), group.get(0),
                                                               DigestAlgorithm.DEFAULT.getOrigin(),
                                                               simClock.currentTimeMillis()));
            if (result.success()) {
                collapsesOk.incrementAndGet();
                changed = true;
                log.info("COLLAPSE ok tick={} entities={} -> {} bubbles", tick, sum, grid.getBubbleCount());
            } else {
                collapsesFailed.incrementAndGet();
                for (var id : group) {
                    noCollapseUntil.put(id, tick + FAILED_SPLIT_RETRY_TICKS);
                }
                log.warn("COLLAPSE failed tick={}: {}", tick, result.message());
            }
        }

        counts = accountant.getDistribution();
        densityMonitor.update(counts);
        displayStates = computeDisplayStates(counts);
        pruneRemovedBubbles();
        if (changed) {
            topologyChangeHook.run();
        }
    }

    /** Drops cooldown entries of bubbles a split or collapse has removed. */
    private void pruneRemovedBubbles() {
        noSplitUntil.keySet().removeIf(id -> grid.getBubbleById(id) == null);
        noCollapseUntil.keySet().removeIf(id -> grid.getBubbleById(id) == null);
    }

    private Map<UUID, String> computeDisplayStates(Map<UUID, Integer> counts) {
        var states = new HashMap<UUID, String>();
        int cap = grid.getBaseLevel() + config.maxRefinementLevels();
        var groupSums = new HashMap<UUID, Integer>();   // member id -> sum over its complete sibling set
        for (var group : siblingGroups()) {
            int sum = 0;
            for (var id : group) {
                sum += counts.getOrDefault(id, 0);
            }
            for (var id : group) {
                groupSums.put(id, sum);
            }
        }
        for (var entry : grid.getBubblesWithKeys().entrySet()) {
            var id = entry.getValue().id();
            int count = counts.getOrDefault(id, 0);
            boolean splittable = Tet.tetrahedron(entry.getKey()).l() < cap;
            String state = "NORMAL";
            if (count > config.splitThreshold()) {
                state = splittable ? "NEEDS_SPLIT" : "AT_CAP";
            } else if (splittable && count > 0.9 * config.splitThreshold()) {
                state = "APPROACHING_SPLIT";
            } else if (groupSums.containsKey(id)) {
                int sum = groupSums.get(id);
                if (sum < config.collapseThreshold()) {
                    state = "NEEDS_MERGE";
                } else if (sum < 1.1 * config.collapseThreshold()) {
                    state = "APPROACHING_MERGE";
                }
            }
            states.put(id, state);
        }
        return Map.copyOf(states);
    }

    /**
     * Complete sets of 8 registered sibling leaves, as bubble ids. Leaves are grouped by parent key; a
     * parent with 8 registered children has all of them, because two leaves share a parent key only at
     * the same level.
     */
    private List<List<UUID>> siblingGroups() {
        var byParent = new HashMap<TetreeKey<?>, List<UUID>>();
        for (var entry : grid.getBubblesWithKeys().entrySet()) {
            var tet = Tet.tetrahedron(entry.getKey());
            if (tet.l() <= grid.getBaseLevel()) {
                continue;
            }
            byParent.computeIfAbsent(tet.parent().tmIndex(), k -> new ArrayList<>()).add(entry.getValue().id());
        }
        var groups = new ArrayList<List<UUID>>();
        for (var group : byParent.values()) {
            if (group.size() == 8) {
                groups.add(group);
            }
        }
        return groups;
    }
}
