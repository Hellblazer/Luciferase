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
import com.hellblazer.luciferase.lucien.world.proto.PredatorPreyEcology;
import com.hellblazer.luciferase.lucien.world.proto.PredatorPreyRun;
import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.behavior.DemoScale;
import com.hellblazer.luciferase.simulation.behavior.Ecology;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.Intent;
import com.hellblazer.luciferase.simulation.behavior.Offspring;
import com.hellblazer.luciferase.simulation.behavior.PackHuntingBehavior;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.behavior.PreyBehavior;
import com.hellblazer.luciferase.simulation.behavior.Walls;
import com.hellblazer.luciferase.simulation.bubble.BubbleSnapshot;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.NeighbourIndex;
import com.hellblazer.luciferase.simulation.bubble.TetreeBubbleGrid;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.distributed.integration.EntityAccountant;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.Advert;
import com.hellblazer.luciferase.simulation.ghost.BubbleExchange;
import com.hellblazer.luciferase.simulation.ghost.GhostBatch;
import com.hellblazer.luciferase.simulation.ghost.GhostMergedSource;
import com.hellblazer.luciferase.simulation.ghost.GhostRecord;
import com.hellblazer.luciferase.simulation.ghost.GhostRule;
import com.hellblazer.luciferase.simulation.ghost.InProcessBubbleExchange;
import com.hellblazer.luciferase.simulation.ghost.TetPointDistance;
import com.hellblazer.luciferase.simulation.persistence.WorldSave;
import com.hellblazer.luciferase.simulation.persistence.WorldSaveFiles;
import com.hellblazer.luciferase.simulation.topology.Clearance;
import com.hellblazer.luciferase.simulation.topology.CollapseProposal;
import com.hellblazer.luciferase.simulation.topology.SplitPlane;
import com.hellblazer.luciferase.simulation.topology.SplitProposal;
import com.hellblazer.luciferase.simulation.topology.TopologyExecutionResult;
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

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Tuple3f;
import javax.vecmath.Vector3f;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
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
 * Prey spawn in loose groups and then flock freely: a group is a Gaussian cloud around a seeded centre, and from then on
 * nothing but the behaviours (flocking, flight from predators, avoidance of the walls) changes a velocity, so a group fills a
 * cell (split) and a cell empties (collapse) as the flocks and the predators move. The simulation is single-threaded: call
 * {@link #tick()} from one thread. Time for the executor, density monitor and proposals is simulation time
 * ({@code tick * 50 ms}), not wall time.
 * <p>
 * The two kinds live on each other (Luciferase-rfxk9, {@link Ecology}): a hunter that strikes takes its prey out of the
 * run and lives on the meal; a hunter with nothing left starves; a prey with room about it and a well-fed hunter with no
 * other in sight have young. So the run holds {@link #initialEntities()} plus {@link #births()}, less {@link #catches()}
 * and {@link #starved()}. Every rule reads what one animal senses and remembers: nothing reads a count of the run, and
 * nothing comes from nowhere, so either kind can die out.
 * <p>
 * <b>What a tick does with entities</b> (RDR-024 steps 1d, 3b; Luciferase-rfxk9.4, rfxk9.7). Nine phases, each finished
 * for every bubble before the next begins:
 * <ol>
 *   <li><b>Snapshot</b>: every bubble freezes its records into a {@link BubbleSnapshot} with a grid index whose cell
 *       side is R_max, the largest sensing radius over the run's behaviours. Once every snapshot is built the tick
 *       counter advances, each bubble takes the entity box of its snapshot ({@link EnhancedBubble#entityBox()},
 *       RDR-024 step 2, Luciferase-rfxk9.5) and discards the ghosts of the last tick; a snapshot that refuses a record
 *       (a non-finite position or velocity) throws before any of these, so that tick changes nothing.</li>
 *   <li><b>Advertise</b> (nothing, unless the bubbles exchange ghosts; see below): every bubble whose entity box is not empty sends an {@link Advert} (its leaf key, entity box,
 *       R and tick) to each leaf that touches its own, read from {@link TetreeBubbleGrid#resolveAdjacentLeafKeys} at
 *       this moment.</li>
 *   <li><b>Send</b>: the records of every snapshot are indexed as one ({@link Sensing#SHARED}). When the bubbles exchange
 *       ghosts instead, every bubble sends one {@link GhostBatch} to each neighbour whose advert it received, holding the
 *       snapshot entities that pass the {@link GhostRule} against that advert; an empty batch is still sent. Once
 *       every batch is sent, each bubble stores the batches it received, by sender.</li>
 *   <li><b>Sense</b>: every entity computes its next velocity through a {@link Perception} over its bubble's
 *       snapshot or, when its declared sensing radius is above zero, over every bubble's (the ghosts its bubble holds
 *       stand in for the others' when they are exchanged), with a random stream that depends on the run seed, its id and the tick. Nothing is written: not a position, not a
 *       velocity, not an owner.</li>
 *   <li><b>Resolve</b>: of the hunters that struck one prey ({@link Intent.Strike}), the one with the lowest id takes
 *       it. This reads and settles decisions only, so it does not matter which bubble owns either of them.</li>
 *   <li><b>Remove</b>: each prey taken leaves its bubble and the accountant, so it has no move and no change of owner,
 *       the meal is written to its hunter's record, and the other hunters that were after it keep their chase and lose
 *       their target. Then each hunter with no energy left, its meal counted, leaves in the same way.</li>
 *   <li><b>Apply</b>: positions and velocities are written, and an entity whose new position is in another leaf
 *       moves, with its record, to that leaf (the accountant is asked first); the bubble that takes the record drops
 *       its ghost of that id in the same operation. A non-finite new position or velocity is
 *       refused: the entity keeps its old state, the refusal is counted ({@link #movesRefusedNonFinite()}) and its id is
 *       logged once at error, so one bad value costs one entity's move.</li>
 *   <li><b>Birth</b>: each animal that had a young one ({@link Intent.Birth}) and is still in the run puts it, at its
 *       own new position or close by ({@link Offspring}), into the leaf that owns that place, and registers it. A hunter
 *       gives it half its energy. The young one is first sensed, and first decides, on the next tick.</li>
 *   <li><b>Topology</b>: split and collapse checks. A leaf they make holds entities and has taken no snapshot, so when
 *       the checks end each such leaf records a snapshot of the records it holds: its entity box is the tight box of
 *       those records, and the tick hook never sees a populated leaf with the empty box. The leaves the spawn fills do
 *       the same at construction. This changes no trajectory: the next tick's snapshot phase takes every box again
 *       before any advert reads one.</li>
 * </ol>
 * Every entity therefore senses the state at the start of the tick, whichever entity or leaf is visited first, and
 * no order in the tick can change the trajectory ({@code PredatorPreyGridVisitOrderTest}).
 * <p>
 * <b>Sensing across bubbles.</b> All the bubbles of a run are in one process, so by default they share one index over
 * every snapshot and send one another nothing ({@link Sensing#SHARED}). The ghost exchange is what bubbles in different
 * processes need, and a test runs it here ({@link Sensing#EXCHANGED}); the trajectory is the same, bit for bit
 * ({@code PredatorPreyGridTrajectoryDigestTest}). Exchanged ghosts are valid for the
 * tick they were sent in: nothing expires by a clock and nothing caps their number, so a bubble holds a ghost of
 * every entity its own entities can sense, and no bubble holds an id as owned and as a ghost after any phase.
 * <p>
 * <b>Saving.</b> {@link #save(Path)} writes the whole world between two ticks and {@link #load(Path)} makes a simulation
 * that goes on from there. Every random stream of a tick comes from the seed, an id and the tick number, so a loaded run
 * is the run that was saved, bit for bit, as long as the behaviours are the same code.
 */
public final class PredatorPreyGridSimulation implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PredatorPreyGridSimulation.class);

    /** Keys of the refusals whose stack trace has been logged already (once per entity id); cleared by a later successful move. */
    private final java.util.Set<String> refusalsLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Ids of the entities whose non-finite move has been logged already (once per entity). */
    private final java.util.Set<String> nonFiniteLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private final AtomicLong movesRefusedNonFinite = new AtomicLong();

    /** The world edge the spawn margin below is given for; the margin scales with the world. */
    private static final float      REFERENCE_WORLD  = 100f;
    /** The cube edge of level 1, the coarsest level a grid of six leaves can be made at. */
    private static final float      MAX_WORLD_SIZE   = 1 << 20;
    /**
     * The simulated time of one tick, in milliseconds. A constant: playback speed changes how often a tick runs, not what
     * it covers. It is {@code PreyBehavior}'s nominal tick, the longest step the demo's behaviours are tested at
     * (Luciferase-rfxk9); {@code DemoBehaviourPropertiesTest} asserts it is not raised past that.
     */
    public static final long        TICK_MS          = 50L;
    public static final int         PROBE_INTERVAL   = 100;
    private static final float      DELTA_TIME       = TICK_MS / 1000.0f;
    private static final float      SPAWN_MARGIN     = 2.0f;
    private static final int        FAILED_SPLIT_RETRY_TICKS = 200;

    /**
     * Simulation parameters.
     *
     * @param seed                   seed for every random source
     * @param worldSize              edge of the world cube {@code [0,worldSize]^3}; it must be the cube edge
     *                               of a Tetree level (a power of two up to 2^20: 256, 512, 1024, and so
     *                               on) and at least {@code 2^maxRefinementLevels}, so that a leaf can be
     *                               split that many times before level 21; any other value is refused. The pack
     *                               hunters' radius, which is R_max, depends on it ({@code hunterSensingRadius}):
     *                               half the clearance (edge over the square root of 3) of the smallest leaf it
     *                               allows, from 45 up to 147, which takes a clearance of 294. The world must be at least
     *                               128: a smaller one has leaves whose clearance is not above 45, and the
     *                               simulation constructor fails with R_max and the clearance in the message
     *                               (RDR-024 step 4)
     * @param groupCount             groups of prey, 0 to {@link #MAX_GROUPS}; each is a cloud of prey around a centre drawn
     *                               from the seed, at least {@code max(3 * groupSpread * worldSize, 24)} from every wall
     * @param preyPerGroup           prey spawned around each group centre
     * @param groupSpread            the standard deviation of a group along each axis, as a fraction of {@code worldSize}, above
     *                               0 and up to {@link #MAX_GROUP_SPREAD}; 0.05 in a world of 512 is 25.6 units
     * @param scatteredPrey          prey spawned uniformly over the world
     * @param predators              predators spawned uniformly over the world
     * @param splitThreshold         a leaf holding more entities than this is split
     * @param collapseThreshold      8 sibling leaves holding fewer entities than this in total collapse
     * @param topologyCheckInterval  ticks between topology checks
     * @param minAgeTicks            ticks a new leaf set cannot collapse, and a new collapsed leaf cannot split
     * @param maxRefinementLevels    a leaf this many levels below the base partition level is never split
     * @param ecology                what hunters live on and when animals breed
     */
    public record Config(long seed, float worldSize, int groupCount, int preyPerGroup, float groupSpread, int scatteredPrey,
                         int predators, int splitThreshold, int collapseThreshold, int topologyCheckInterval,
                         int minAgeTicks, int maxRefinementLevels, Ecology ecology) {
        /** A configuration with the demo's population rules, {@link Ecology#DEFAULT}. */
        public Config(long seed, float worldSize, int groupCount, int preyPerGroup, float groupSpread, int scatteredPrey,
                      int predators, int splitThreshold, int collapseThreshold, int topologyCheckInterval,
                      int minAgeTicks, int maxRefinementLevels) {
            this(seed, worldSize, groupCount, preyPerGroup, groupSpread, scatteredPrey, predators, splitThreshold,
                 collapseThreshold, topologyCheckInterval, minAgeTicks, maxRefinementLevels, Ecology.DEFAULT);
        }

        /** The most groups a run may have. */
        public static final int   MAX_GROUPS       = 64;
        /** The most prey (grouped and scattered together) a run may have. */
        public static final int   MAX_PREY         = 100_000;
        /** The most predators a run may have. */
        public static final int   MAX_PREDATORS    = 100_000;
        /** The widest group spread: three times it on each side of a centre fits inside the world, with the centre clear of the walls. */
        public static final float MAX_GROUP_SPREAD = 0.1f;

        public Config {
            java.util.Objects.requireNonNull(ecology, "ecology");
            if (!isLevelCubeEdge(worldSize)) {
                throw new IllegalArgumentException("worldSize must be the cube edge of a Tetree level (a power of two from 1 to "
                                                   + (int) MAX_WORLD_SIZE + ", for example 256, 512 or 1024), got "
                                                   + worldSize);
            }
            if (groupCount < 0 || groupCount > MAX_GROUPS) {
                throw new IllegalArgumentException("groupCount must be 0.." + MAX_GROUPS + ", got " + groupCount);
            }
            if (preyPerGroup < 0) {
                throw new IllegalArgumentException("preyPerGroup must not be negative, got " + preyPerGroup);
            }
            if (scatteredPrey < 0) {
                throw new IllegalArgumentException("scatteredPrey must not be negative, got " + scatteredPrey);
            }
            if (predators < 0) {
                throw new IllegalArgumentException("predators must not be negative, got " + predators);
            }
            if ((long) groupCount * preyPerGroup + scatteredPrey > MAX_PREY) {
                throw new IllegalArgumentException("prey (groupCount * preyPerGroup + scatteredPrey) must be at most " + MAX_PREY
                                                   + ", got " + ((long) groupCount * preyPerGroup + scatteredPrey));
            }
            if (predators > MAX_PREDATORS) {
                throw new IllegalArgumentException("predators must be at most " + MAX_PREDATORS + ", got " + predators);
            }
            // With no groups the spread is never read, so it is not checked.
            if (groupCount > 0 && (!(groupSpread > 0f) || groupSpread > MAX_GROUP_SPREAD)) {
                throw new IllegalArgumentException("groupSpread must be above 0 and at most " + MAX_GROUP_SPREAD
                                                   + " of the world edge, got " + groupSpread);
            }
            if (splitThreshold < 1 || collapseThreshold < 0) {
                throw new IllegalArgumentException("splitThreshold must be at least 1 and collapseThreshold at least 0, got "
                                                   + splitThreshold + " and " + collapseThreshold);
            }
            if (collapseThreshold >= splitThreshold) {
                throw new IllegalArgumentException("collapseThreshold must be below splitThreshold");
            }
            if (topologyCheckInterval <= 0 || minAgeTicks < 0 || maxRefinementLevels < 1) {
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
         * The browser demo: a world of 1024, 12 groups of 120 prey (spread 0.05 of the edge, 51.2 units), 524 scattered prey
         * and 36 hunters to start with (2,000 entities); a leaf over 300 entities splits and 8 siblings under 170 in total
         * collapse. The world and the count are the ones the measurements of Luciferase-rfxk9.12 chose (T3 subject
         * simulation-ghost, "rdr-024-free-flocking-config-measurement-2026-12-20"), made with 71 hunters, a split over 330
         * and a collapse under 130, before hunters ate prey. What was measured then, with ghosts on, on the development
         * machine under load from other work, timing {@code tick()} only (the demo's frame and status build add 0.4 to 1 ms):
         * in the first minute the mean tick is about 11 ms, the worst ordinary tick about 20 to 30 ms, and the first split's own tick
         * 41 to 49 ms. The mean rises as the flocks tighten, to a plateau of 22 to 29 ms by ten minutes, and isolated ticks of
         * 47 to 170 ms were seen after several minutes (the cause was not isolated). A world of 512 with the same 2,000 entities
         * averages 31.5 ms with a split tick of 48 to 51 ms; 512 with 1,120 entities also fits (about 12 ms at the start,
         * 13 to 15 ms flat over 4,000 ticks).
         */
        public static Config defaults() {
            return new Config(42L, 1024f, 12, 120, 0.05f, 524, 36, 300, 170, 20, 300, 1);
        }
    }

    /**
     * The widest R_max of the demo's behaviours: what a pack hunter senses in a world with room for it. The prey then
     * see {@link DemoScale#PREY_SENSING}.
     */
    static final float R_MAX = DemoScale.HUNTER_SENSING;

    /**
     * The least a pack hunter senses, however small the world, and the clearance above which a world's leaves can be
     * split at all.
     */
    static final float NEAR_SENSING_RADIUS = 45.0f;

    /** The least the prey sense. */
    static final float NEAR_PREY_SENSING_RADIUS = 42.0f;

    /**
     * The part of the smallest leaf's clearance a hunter may sense, so that the leaves' movement slack has as much room
     * again.
     */
    static final float SENSING_PER_CLEARANCE = 0.5f;

    /** The prey's area of interest is its sensing radius over this ({@code PreyBehavior}'s detection factor). */
    private static final float PREY_SENSING_PER_AOI = 1.2f;

    /**
     * The prey's sensing radius in a world of {@code worldSize} split {@code levels} times: the same share of the
     * hunters' as in the demo, and no less than {@link #NEAR_PREY_SENSING_RADIUS}.
     */
    static float preySensingRadius(float worldSize, int levels) {
        float share = hunterSensingRadius(worldSize, levels) * (DemoScale.PREY_SENSING / R_MAX);
        return Math.max(NEAR_PREY_SENSING_RADIUS, share);
    }

    /**
     * The pack hunters' sensing radius in a world of {@code worldSize} whose leaves may be split {@code levels} times:
     * {@link #SENSING_PER_CLEARANCE} of the clearance of the smallest leaf that can make, no more than {@link #R_MAX}
     * and no less than {@link #NEAR_SENSING_RADIUS}. The demo's default world, 1024 split once, has a clearance of 295.6
     * and so the whole of {@code R_MAX}; split twice it has 147.8 and half of that. The simulation reports the radius as
     * {@link #maxSensingRadius()}.
     */
    static float hunterSensingRadius(float worldSize, int levels) {
        float clearance = Clearance.ofEdge(worldSize / (1 << levels));
        return Math.max(NEAR_SENSING_RADIUS, Math.min(R_MAX, SENSING_PER_CLEARANCE * clearance));
    }

    /**
     * True when a cell of a world of {@code worldSize} can be split {@code levels} times with a clearance above the
     * sensing radius in the smallest leaf (RDR-024 step 4). Below it the simulation still runs, and every crowded leaf is refused a split.
     */
    static boolean cellsCanSplit(float worldSize, int levels) {
        return Clearance.ofEdge(worldSize / (1 << levels)) > NEAR_SENSING_RADIUS;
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

    /**
     * A leaf and its records as the tick began, with the leaf's key and what its entities sense: the snapshot
     * alone until the send phase, then every bubble's or, when ghosts are exchanged, the snapshot merged with the
     * bubble's ghosts.
     */
    private static final class Snapshot {
        private final EnhancedBubble bubble;
        private final BubbleSnapshot frozen;
        private final TetreeKey<?>   key;
        private Perception.Source    sensed;

        Snapshot(EnhancedBubble bubble, BubbleSnapshot frozen, TetreeKey<?> key) {
            this.bubble = bubble;
            this.frozen = frozen;
            this.key = key;
            this.sensed = frozen;
        }

        EnhancedBubble bubble() { return bubble; }

        BubbleSnapshot frozen() { return frozen; }

        TetreeKey<?> key() { return key; }
    }

    /**
     * What the sense phase decided for one entity: its record as the tick began, the velocity it computed, what it
     * remembers for the next tick and what it would have the world do. The later phases settle the last: resolve and
     * remove may change what it remembers and take it out of the run, and apply records where it now is.
     */
    private static final class Decision {
        /** The bubble that holds it: its owner when the tick began, and after the apply phase its owner then. */
        private EnhancedBubble bubble;
        private final EnhancedBubble.EntityRecord record;
        private final Vector3f velocity;
        private final Intent intent;
        private BehaviourMemory memory;
        /** Caught or starved. */
        private boolean removed;
        /** Where the apply phase put it, or null if it did not move it. */
        private Point3f movedTo;

        Decision(EnhancedBubble bubble, EnhancedBubble.EntityRecord record, Vector3f velocity, BehaviourMemory memory,
                 Intent intent) {
            this.bubble = bubble;
            this.record = record;
            this.velocity = velocity;
            this.memory = memory;
            this.intent = intent;
        }
    }

    /** A prey that a hunter takes this tick. */
    private record Catch(Decision prey, Decision hunter, Intent.Strike strike) {}

    /** The phases of a tick, in order. */
    enum Phase { SNAPSHOT, ADVERTISE, SEND, SENSE, RESOLVE, REMOVE, APPLY, BIRTH, TOPOLOGY }

    /** How an entity senses those of the other bubbles. */
    enum Sensing {
        /** From one index over the snapshots of all bubbles, which are in this process. The default. */
        SHARED,
        /** From the ghosts its bubble was sent, as when the other bubbles are in another process. */
        EXCHANGED,
        /** Not at all, as the demo ran before RDR-024 step 3b. For tests that show what the others change. */
        OWN_BUBBLE
    }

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
     * live in its bubble's record, not here: the simulation keeps no per-entity state of its own.
     */
    private final Map<EntityType, EntityBehavior> behaviorOf = new EnumMap<>(EntityType.class);
    /** R_max: the largest sensing radius over the run's behaviours (RDR-024 step 4). */
    private final float                    maxSensingRadius;
    private final Map<UUID, Long>          noSplitUntil    = new HashMap<>();
    private final Map<UUID, Long>          noCollapseUntil = new HashMap<>();
    private final AtomicInteger            splitsOk        = new AtomicInteger();
    private final AtomicInteger            splitsFailed    = new AtomicInteger();
    private final AtomicInteger            splitsNotProposed = new AtomicInteger();
    /** Per leaf, the topology checks at which a split of it was refused by the clearance check (not proposed, or refused by the splitter). */
    private final Map<UUID, Long>          splitsRefusedByLeaf = new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicInteger            collapsesOk     = new AtomicInteger();
    private final AtomicInteger            collapsesFailed = new AtomicInteger();
    private final AtomicInteger            mergeEvents     = new AtomicInteger();
    /** Entities a rollback could not move back, counted over the run (Luciferase-fy4fu); see {@link #entitiesUnrestored()}. */
    private final AtomicInteger            unrestored      = new AtomicInteger();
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
    /** The messages of the advertise and send phases, when ghosts are exchanged; replaceable by a test that records them. */
    private volatile BubbleExchange exchange = new InProcessBubbleExchange();
    private volatile Sensing sensing = Sensing.SHARED;
    private final AtomicLong slackBeyondClearance = new AtomicLong();
    private final AtomicLong advertsFromNonCandidates = new AtomicLong();
    /** Ids of the bubbles whose slack past the clearance bound has been logged already (once per bubble). */
    private final java.util.Set<UUID> slackLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Ghosts each bubble held after the send phase of the last tick; a bubble of that tick only. */
    private volatile Map<UUID, Integer> ghostsHeld = Map.of();
    /** Ghosts each bubble sent in the send phase of the last tick. */
    private volatile Map<UUID, Integer> ghostsSent = Map.of();
    private volatile Map<UUID, String>     displayStates      = Map.of();
    /** The entities spawned, by kind: where the ledger of the run starts. */
    private int initialPrey;
    private int initialHunters;
    /** The entities of each kind after the last tick; before the first, those spawned. */
    private volatile int preyHeld;
    private volatile int huntersHeld;
    /** Over the run: prey taken, strikes on a prey another hunter took on the same tick, young born, hunters starved. */
    private final AtomicLong catches = new AtomicLong();
    private final AtomicLong contestedStrikes = new AtomicLong();
    private final AtomicLong preyBorn = new AtomicLong();
    private final AtomicLong huntersBorn = new AtomicLong();
    private final AtomicLong starved = new AtomicLong();

    public PredatorPreyGridSimulation(Config config) {
        this(config, new EntityAccountant());
    }

    /** A simulation that uses {@code accountant}: for a test that makes it refuse a move. */
    PredatorPreyGridSimulation(Config config, EntityAccountant accountant) {
        this(config, accountant, null);
    }

    /** A simulation that starts with a spawn or, when {@code saved} is not null, with the world saved in it. */
    private PredatorPreyGridSimulation(Config config, EntityAccountant accountant, WorldSave saved) {
        this.accountant = accountant;
        this.config = config;
        this.random = new Random(config.seed());
        this.world = new WorldBounds(0f, config.worldSize());
        this.worldScale = config.worldSize() / REFERENCE_WORLD;

        grid = new TetreeBubbleGrid((byte) 21);
        if (saved == null) {
            grid.createOneCubeBubbles(config.worldSize(), 10L);
        } else {
            tick = saved.tick();
            restoreBubbles(saved);
        }

        // The behaviours do not depend on the grid or the executor, so R_max is known before the executor is built.
        // Prey cruise faster than hunters and sprint faster still; a hunter's chase speed beats the prey's sustained
        // flight, so a chase outlasting the burst closes.
        behaviorOf.putAll(behaviours(config));
        preyBehavior = (PreyBehavior) behaviorOf.get(EntityType.PREY);
        predatorBehavior = (PackHuntingBehavior) behaviorOf.get(EntityType.PREDATOR);

        // RDR-024 step 4. R_max must be below the clearance of the smallest leaf present: the executor checks that
        // against the grid when it is built. A later split is checked by the splitter, which has R_max for good.
        float rMax = 0f;
        for (var behavior : behaviorOf.values()) {
            rMax = Math.max(rMax, behavior.sensingRadius());
        }
        maxSensingRadius = rMax;
        log.info("Sensing radii: hunters {}, prey {} (clearance of the smallest leaf allowed {})",
                 predatorBehavior.sensingRadius(), preyBehavior.sensingRadius(),
                 Clearance.ofEdge(config.worldSize() / (1 << config.maxRefinementLevels())));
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

        if (saved == null) {
            spawn();
        } else {
            try {
                restoreEntities(saved);
            } catch (RuntimeException refused) {
                close();
                throw refused;
            }
        }
        // The spawned entities are in the leaves; take each leaf's box so none holds entities and reports EMPTY before the first tick.
        recordSnapshots(grid.getAllBubbles());
        densityMonitor.update(accountant.getDistribution());
        displayStates = computeDisplayStates(accountant.getDistribution());
        log.info("{} {} entities in {} cells (partition level {}), seed {}, tick {}", saved == null ? "Spawned" : "Loaded", accountant.getDistribution()
                 .values().stream().mapToInt(Integer::intValue).sum(), grid.getBubbleCount(), grid.getBaseLevel(),
                 config.seed(), tick);
    }

    /** What the animals of a run with {@code config} do, by type. Another program that runs the same animals starts from it. */
    public static Map<EntityType, EntityBehavior> behaviours(Config config) {
        var world = new WorldBounds(0f, config.worldSize());
        var behaviours = new EnumMap<EntityType, EntityBehavior>(EntityType.class);
        behaviours.put(EntityType.PREY,
                       new PreyBehavior(preySensingRadius(config.worldSize(), config.maxRefinementLevels())
                                        / PREY_SENSING_PER_AOI, DemoScale.PREY_CRUISE, DemoScale.PREY_BURST,
                                        DemoScale.PREY_THRUST, 1.0f, 1.0f, 1.0f, 1.0f, world,
                                        new Random(config.seed() + 1), config.ecology()));
        behaviours.put(EntityType.PREDATOR,
                       new PackHuntingBehavior(hunterSensingRadius(config.worldSize(), config.maxRefinementLevels()),
                                               DemoScale.HUNTER_CRUISE, DemoScale.HUNTER_BURST,
                                               DemoScale.HUNTER_THRUST, world, new Random(config.seed() + 2),
                                               config.ecology()));
        return behaviours;
    }

    // ---------------------------------------------------------------------------------------------
    // Saving and loading
    // ---------------------------------------------------------------------------------------------

    /**
     * Writes the whole world into {@code folder}, to be read by {@link #load(Path)}. Call it between ticks, from the thread
     * that ticks.
     *
     * @throws java.nio.file.FileAlreadyExistsException the folder holds a saved world already
     */
    public void save(Path folder) throws IOException {
        WorldSaveFiles.write(folder, capture());
    }

    /**
     * A simulation that goes on from the world saved in {@code folder}, with its configuration and its tick. What a save
     * leaves out starts over: the counts of splits, collapses, refusals and ghosts, which say how a process has run and
     * not what is in its world.
     *
     * @throws IOException the folder holds no save, or one this build cannot read or run
     */
    public static PredatorPreyGridSimulation load(Path folder) throws IOException {
        var saved = WorldSaveFiles.read(folder);
        try {
            return new PredatorPreyGridSimulation(configOf(saved.run()), new EntityAccountant(), saved);
        } catch (IllegalArgumentException refused) {
            throw new IOException("the world saved in " + folder + " cannot be run: " + refused.getMessage(), refused);
        }
    }

    /** The world as it is, between two ticks. */
    WorldSave capture() {
        var bubbles = new ArrayList<WorldSave.Bubble>();
        var entities = new ArrayList<WorldSave.Entity>();
        for (var entry : grid.getBubblesWithKeys().entrySet()) {
            var bubble = entry.getValue();
            bubbles.add(new WorldSave.Bubble(bubble.id(), entry.getKey(), noSplitUntil.getOrDefault(bubble.id(), 0L),
                                             noCollapseUntil.getOrDefault(bubble.id(), 0L)));
            for (var r : bubble.getAllEntityRecords()) {
                if (r.content() != r.type()) {
                    throw new IllegalStateException("entity " + r.id() + " of type " + r.type() + " has the content "
                                                    + r.content() + "; in this simulation the content is the type");
                }
                entities.add(new WorldSave.Entity(r.id(), bubble.id(),
                                                  new EntityState(new Point3d(r.position()), r.velocity(), r.type(),
                                                                  r.sensingRadius(), r.addedBucket(), r.memory(),
                                                                  EntityState.ContentKind.TYPE, r.type().name())));
            }
        }
        return new WorldSave(tick, (int) TICK_MS, runRecord(), bubbles, entities);
    }

    private PredatorPreyRun runRecord() {
        return recordOf(config).toBuilder()
                              .setInitialPrey(initialPrey)
                              .setInitialHunters(initialHunters)
                              .setCatches(catches.get())
                              .setContestedStrikes(contestedStrikes.get())
                              .setPreyBorn(preyBorn.get())
                              .setHuntersBorn(huntersBorn.get())
                              .setStarved(starved.get())
                              .build();
    }

    /** The configuration as a save has it, without the counts of what has happened in the world. */
    public static PredatorPreyRun recordOf(Config config) {
        var e = config.ecology();
        return PredatorPreyRun.newBuilder()
                              .setSeed(config.seed())
                              .setWorldSize(config.worldSize())
                              .setGroupCount(config.groupCount())
                              .setPreyPerGroup(config.preyPerGroup())
                              .setGroupSpread(config.groupSpread())
                              .setScatteredPrey(config.scatteredPrey())
                              .setPredators(config.predators())
                              .setSplitThreshold(config.splitThreshold())
                              .setCollapseThreshold(config.collapseThreshold())
                              .setTopologyCheckInterval(config.topologyCheckInterval())
                              .setMinAgeTicks(config.minAgeTicks())
                              .setMaxRefinementLevels(config.maxRefinementLevels())
                              .setEcology(PredatorPreyEcology.newBuilder()
                                                             .setDrainSeconds(e.drainSeconds())
                                                             .setTorporDrain(e.torporDrain())
                                                             .setMealEnergy(e.mealEnergy())
                                                             .setSatiatedEnergy(e.satiatedEnergy())
                                                             .setMaxEnergy(e.maxEnergy())
                                                             .setBirthEnergy(e.birthEnergy())
                                                             .setBirthCompany(e.birthCompany())
                                                             .setPreyBirthChance(e.preyBirthChance())
                                                             .setPreyBirthCrowd(e.preyBirthCrowd()))
                              .build();
    }

    /** @throws IllegalArgumentException no simulation can run with it */
    public static Config configOf(PredatorPreyRun run) {
        var e = run.getEcology();
        return new Config(run.getSeed(), run.getWorldSize(), run.getGroupCount(), run.getPreyPerGroup(), run.getGroupSpread(),
                          run.getScatteredPrey(), run.getPredators(), run.getSplitThreshold(), run.getCollapseThreshold(),
                          run.getTopologyCheckInterval(), run.getMinAgeTicks(), run.getMaxRefinementLevels(),
                          new Ecology(e.getDrainSeconds(), e.getTorporDrain(), e.getMealEnergy(), e.getSatiatedEnergy(),
                                      e.getMaxEnergy(), e.getBirthEnergy(), e.getBirthCompany(), e.getPreyBirthChance(),
                                      e.getPreyBirthCrowd()));
    }

    /** Puts back the leaves with their identifiers, which the cooldowns go by. */
    private void restoreBubbles(WorldSave saved) {
        if (saved.stepMillis() != TICK_MS) {
            // What an animal remembers is counted in ticks, so it would mean something else at another step.
            throw new IllegalArgumentException("its step is " + saved.stepMillis() + " ms and this simulation's " + TICK_MS);
        }
        var leaves = new HashMap<TetreeKey<?>, UUID>();
        for (var bubble : saved.bubbles()) {
            leaves.put(bubble.cell(), bubble.id());
            if (bubble.noSplitBefore() > 0) {
                noSplitUntil.put(bubble.id(), bubble.noSplitBefore());
            }
            if (bubble.noCollapseBefore() > 0) {
                noCollapseUntil.put(bubble.id(), bubble.noCollapseBefore());
            }
        }
        grid.restoreOneCubeBubbles(config.worldSize(), leaves, 10L);
    }

    /** Puts every entity into the bubble that held it, and the run's ledger back. */
    private void restoreEntities(WorldSave saved) {
        for (var entity : saved.entities()) {
            var state = entity.state();
            var position = new Point3f(state.position());
            if (!behaviorOf.containsKey(state.type())) {
                throw new IllegalArgumentException("entity " + entity.id() + " is of type " + state.type());
            }
            if (!isFinite(position) || !isFinite(state.velocity()) || ownerOf(position) == null) {
                throw new IllegalArgumentException("entity " + entity.id() + " is at " + position + " with velocity "
                                                   + state.velocity() + ", which is not in the world");
            }
            grid.getBubbleById(entity.bubble())
                .putRecord(new EnhancedBubble.EntityRecord(entity.id(), position, state.type(), state.addedBucket(),
                                                           state.velocity(), state.type(), state.sensingRadius(),
                                                           state.memory()));
            accountant.register(entity.bubble(), UUID.fromString(entity.id()));
            if (state.type() == EntityType.PREY) {
                preyHeld++;
            } else {
                huntersHeld++;
            }
        }
        var run = saved.run();
        initialPrey = run.getInitialPrey();
        initialHunters = run.getInitialHunters();
        catches.set(run.getCatches());
        contestedStrikes.set(run.getContestedStrikes());
        preyBorn.set(run.getPreyBorn());
        huntersBorn.set(run.getHuntersBorn());
        starved.set(run.getStarved());
    }

    // ---------------------------------------------------------------------------------------------
    // Accessors
    // ---------------------------------------------------------------------------------------------

    public TetreeBubbleGrid grid() { return grid; }

    public Config config() { return config; }

    /** The world cube, {@code [0, config.worldSize()]} on each axis. */
    public WorldBounds world() { return world; }

    /**
     * The centre each prey group is spawned around, in group order: a function of the configuration alone.
     * <p>
     * A centre is at least 3 sigma from every wall (so the cloud is not cut by the clamp of the spawn) and outside the prey's
     * own wall-avoidance zone, and its three coordinates are drawn from the seeded stream, group by group.
     */
    List<Point3f> groupCentres() {
        float clear = Math.max(3 * config.groupSpread() * config.worldSize(), groupWallClearance());
        float span = world.max() - world.min() - 2 * clear;
        // Centres have a stream of their own, seeded through a mixer: the first value of java.util.Random is nearly the same
        // for consecutive seeds, so seeds 1, 2, 3 would otherwise put their first groups at almost one x. The entities'
        // own stream is not touched, so a run with no groups spawns exactly what it did before groups existed.
        var centreStream = new Random(mixSeed(config.seed()));
        var centres = new ArrayList<Point3f>(config.groupCount());
        for (int g = 0; g < config.groupCount(); g++) {
            centres.add(new Point3f(world.min() + clear + centreStream.nextFloat() * span,
                                    world.min() + clear + centreStream.nextFloat() * span,
                                    world.min() + clear + centreStream.nextFloat() * span));
        }
        return centres;
    }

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
     * RDR-024 Day 2 counter, per leaf: the topology checks at which a split of leaf {@code bubbleId} was refused by the
     * clearance check, as {@link #splitsRefusedByClearance()} counts them for the whole run. The count lives as long
     * as the leaf: a split or collapse that removes the leaf removes its count, so the leaves' counts add to the run's
     * only while no leaf has been removed after being refused. Zero for a leaf never refused.
     */
    public long splitsRefusedByClearance(UUID bubbleId) { return splitsRefusedByLeaf.getOrDefault(bubbleId, 0L); }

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

    /**
     * Entities a failed topology execution's rollback listed in {@link TopologyExecutionResult#unrestoredEntities()},
     * counted over the run, once per entity per failed execution. An entity is listed when its record did not end in
     * the bubble the rollback restored it to: the destination refused it, held a copy of the id already (its copy
     * stays and the other is dropped), the move failed, or no bubble would take it. A record that a bubble added by
     * the failed operation still held, or that no bubble would take, is declared lost: it is logged in full, its
     * accountant entry is removed, and the bubble is removed from the grid.
     * <p>
     * What this means for the probe's totals: after a rollback the accountant total and the bubble-side total are
     * equal, whatever the rollback listed, except for an entity it lists because it found no record to move (the
     * accountant names a bubble for it and no bubble holds it: the accountant total is higher), found no bubble
     * object to move it between, or found no accountant entry for it. So the totals differ only when this count is
     * above zero. A declared-lost record lowers both totals by one, and a duplicate keeps one copy, so both leave
     * the totals equal. Per-bubble counts can differ from the accountant's after a duplicate or a failed move while
     * the totals stay equal. Zero in a healthy run.
     */
    public int entitiesUnrestored() { return unrestored.get(); }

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

    /**
     * Replaces the exchange the advertise and send phases use under {@link Sensing#EXCHANGED}, from the next tick on; null
     * restores a fresh in-process exchange. For a test that records the messages or reorders their delivery.
     */
    void setExchange(BubbleExchange replacement) {
        this.exchange = replacement != null ? replacement : new InProcessBubbleExchange();
    }

    /**
     * Makes the exchange return every mailbox in an order shuffled with a stream seeded by {@code seed}: the same as
     * messages that arrive in another order. Installs a fresh in-process exchange. For tests; the tick must give the
     * same result.
     */
    void setDeliveryShuffle(long seed) {
        var shuffled = new InProcessBubbleExchange();
        shuffled.setDeliveryShuffle(new Random(seed));
        setExchange(shuffled);
    }

    /**
     * How an entity senses those of other bubbles, from the next tick on. For tests: the demo leaves it at
     * {@link Sensing#SHARED}. With anything but {@link Sensing#EXCHANGED} the advertise phase does nothing and no bubble
     * sends or holds a ghost.
     */
    void setSensing(Sensing sensing) { this.sensing = java.util.Objects.requireNonNull(sensing, "sensing"); }

    /**
     * Day 2 counter (RDR-024 step 3b): the ghosts bubble {@code bubbleId} held after the send phase of the last tick,
     * counting an entity once for each sender that sent it; zero for a bubble that did not exist then, and for every
     * bubble unless ghosts are exchanged ({@link Sensing}), which the demo does not. The demo's status
     * ({@code GET /api/status}) reports it per leaf.
     */
    public int ghostsHeld(UUID bubbleId) { return ghostsHeld.getOrDefault(bubbleId, 0); }

    /** Day 2 counter: the ghosts bubble {@code bubbleId} sent, in all its batches, in the send phase of the last tick. */
    public int ghostsSent(UUID bubbleId) { return ghostsSent.getOrDefault(bubbleId, 0); }

    /**
     * Times a bubble advertised while, for some candidate leaf B (a leaf that touches the bubble's own leaf A),
     * {@code R_max + slackA + slackB} was at or above the clearance of the smaller of A and B, counted once per bubble per
     * tick, over the whole run. Past that bound the candidate set (the leaves that touch the sender's) can miss a neighbour that
     * one of the bubble's entities outside its leaf senses; see {@link Advert}. A candidate with no entities has slack 0. Only
     * candidates are examined, and a bubble with no entities is not counted. Nothing is counted unless ghosts are exchanged:
     * a shared index has no candidates and misses no neighbour. Diagnostic: nothing is refused or stopped. Zero in an
     * ordinary run. The first time for each bubble is logged at error.
     */
    public long slackBeyondClearance() { return slackBeyondClearance.get(); }

    /**
     * Adverts a bubble received from a leaf that is not one of its candidates and so answered with no batch, over the
     * whole run. Adjacency is symmetric, so this is zero unless the exchange delivers an advert nobody sent through the
     * grid's candidate set.
     */
    public long advertsFromNonCandidates() { return advertsFromNonCandidates.get(); }

    /**
     * The cell side of the snapshot index: R_max, but no more than {@link #NEAR_SENSING_RADIUS}, and no less than
     * {@link BubbleSnapshot#MIN_CELL_SIDE}. In the demo a prey's queries are 105 wide and a hunter's 147, so a query
     * visits a few cubes along each axis.
     */
    float snapshotCellSide() {
        return Math.max(Math.min(maxSensingRadius, NEAR_SENSING_RADIUS), BubbleSnapshot.MIN_CELL_SIDE);
    }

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

    /**
     * Advances the simulation by one 50 ms step: snapshot, advertise, send, sense, resolve, remove, apply, birth,
     * topology (see the class comment).
     */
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
            snapshots.add(new Snapshot(bubble, BubbleSnapshot.forBubble(bubble.id(), records, cellSide),
                                       grid.getKeyForBubble(bubble.id())));
        }
        // Every snapshot was built, so none refused a position or a velocity. Only now does the tick count and every
        // bubble take its entity box, so a tick whose snapshot phase throws changes neither the counter nor any box
        // (nothing before this point reads the counter, so the trajectories are those of a counter incremented first).
        tick++;
        for (var snapshot : snapshots) {
            snapshot.bubble().recordSnapshot(snapshot.frozen());
            // Ghosts are valid for the tick they were sent in.
            snapshot.bubble().ghostStore().clear();
        }
        var order = visitOrder;
        if (order != null) {
            snapshots.sort((a, b) -> order.compare(a.bubble(), b.bubble()));
        }
        listener.finished(Phase.SNAPSHOT);

        // Advertise and send run after the snapshot phase, so every box they read is this tick's.
        var mode = sensing;
        var exchanged = exchange;
        exchanged.clear();
        listener.started(Phase.ADVERTISE);
        if (mode == Sensing.EXCHANGED) {
            advertise(snapshots, exchanged);
        }
        listener.finished(Phase.ADVERTISE);

        listener.started(Phase.SEND);
        var held = new HashMap<UUID, Integer>();
        var sent = new HashMap<UUID, Integer>();
        if (mode == Sensing.EXCHANGED) {
            sendBatches(snapshots, exchanged, sent);
            receiveBatches(snapshots, exchanged, held, cellSide);
        } else if (mode == Sensing.SHARED) {
            share(snapshots, cellSide);
        }
        ghostsHeld = Map.copyOf(held);
        ghostsSent = Map.copyOf(sent);
        listener.finished(Phase.SEND);

        // Sense: every entity decides its next velocity from the snapshots. Nothing is written.
        listener.started(Phase.SENSE);
        var decisions = new ArrayList<Decision>();
        for (var snapshot : snapshots) {
            for (var record : snapshot.frozen().records()) {
                decisions.add(sense(snapshot, record));
            }
        }
        listener.finished(Phase.SENSE);

        // Resolve: of the hunters that struck a prey, the one with the lowest id takes it. Decisions only; nothing is written.
        listener.started(Phase.RESOLVE);
        var caught = resolve(decisions);
        listener.finished(Phase.RESOLVE);

        // Remove: a prey taken leaves its bubble and the accountant before anything moves, the meal is written to the
        // hunter's record, and then the hunters with nothing left leave too.
        listener.started(Phase.REMOVE);
        remove(caught, decisions);
        starve(decisions);
        listener.finished(Phase.REMOVE);

        // Apply: positions and velocities are written, and an entity that left its leaf moves, with its record, to
        // the leaf that owns its new position. Each decision touches its own entity only, so the order does not matter,
        // as long as every id is held by one bubble. An id held by two (a state a bug can cause; see
        // PredatorPreyGridDuplicateIdTest) has two decisions, and whether a move into a bubble that holds the id is
        // refused can depend on which decision was applied first. The 1c crossings, applied in id order, depended on
        // the order in the same way.
        listener.started(Phase.APPLY);
        int prey = 0;
        int hunters = 0;
        for (var decision : decisions) {
            if (!decision.removed) {
                apply(decision);
            }
            // Taken out before the apply phase, or found by it to be gone: neither moved nor counted.
            if (decision.removed) {
                continue;
            }
            if (decision.record.type() == EntityType.PREY) {
                prey++;
            } else {
                hunters++;
            }
        }
        listener.finished(Phase.APPLY);

        // Birth: each young one goes to the leaf that owns its place. Its id and all it is born with come from its
        // parent, so the order of the births makes no difference.
        listener.started(Phase.BIRTH);
        for (var decision : decisions) {
            // Only one the apply phase moved has a young one: not one caught, starved or refused its move.
            if (decision.intent instanceof Intent.Birth && decision.movedTo != null && bear(decision)) {
                if (decision.record.type() == EntityType.PREY) {
                    prey++;
                } else {
                    hunters++;
                }
            }
        }
        preyHeld = prey;
        huntersHeld = hunters;
        listener.finished(Phase.BIRTH);

        listener.started(Phase.TOPOLOGY);
        if (tick % config.topologyCheckInterval() == 0) {
            checkTopology();
            // A leaf the check made holds entities and has taken no snapshot. Record one now, so its box is the tight
            // box of the records it holds and not EMPTY while the tick hook runs. The next tick's snapshot takes the
            // box again before any advert reads it, so no trajectory depends on this one.
            var known = new HashSet<UUID>();
            for (var snapshot : snapshots) {
                known.add(snapshot.bubble().id());
            }
            var made = new ArrayList<EnhancedBubble>();
            for (var bubble : grid.getAllBubbles()) {
                if (!known.contains(bubble.id())) {
                    made.add(bubble);
                }
            }
            recordSnapshots(made);
        }
        listener.finished(Phase.TOPOLOGY);
        tickHook.run();
        if (tick % PROBE_INTERVAL == 0) {
            var p = probe();
            log.info("PPDEMO tick={} bubbles={} accountantTotal={} bubbleSideTotal={} distinctIds={} "
                     + "accountantValid={} splits={}/{} collapses={}/{} mergeEvents={} unrestored={} prey={} hunters={} "
                     + "catches={} births={} starved={}",
                     p.tick(), p.bubbles(), p.accountantTotal(), p.bubbleSideTotal(), p.distinctIds(),
                     p.accountantValid(), splitsOk.get(), splitsOk.get() + splitsFailed.get(),
                     collapsesOk.get(), collapsesOk.get() + collapsesFailed.get(), mergeEvents.get(), unrestored.get(),
                     preyHeld, huntersHeld, catches.get(), births(), starved.get());
        }
    }

    /**
     * Records, for each of {@code bubbles}, a snapshot of the records it holds now, so its entity box is the tight box
     * of those records. The demo does this for every leaf at construction, after the spawn, and for the leaves a split or collapse
     * made at the end of the topology phase; every other box is taken by the next tick's snapshot phase.
     */
    private void recordSnapshots(Collection<EnhancedBubble> bubbles) {
        float cellSide = snapshotCellSide();
        for (var bubble : bubbles) {
            bubble.recordSnapshot(BubbleSnapshot.forBubble(bubble.id(), new ArrayList<>(bubble.getAllEntityRecords()), cellSide));
        }
    }

    /** The entities spawned. The run holds these, plus {@link #births()}, less {@link #catches()} and {@link #starved()}. */
    public int initialEntities() {
        return initialPrey + initialHunters;
    }

    /** The prey after the last tick. */
    public int preyCount() {
        return preyHeld;
    }

    /** The hunters after the last tick. */
    public int hunterCount() {
        return huntersHeld;
    }

    /** Prey taken by hunters over the run. */
    public long catches() {
        return catches.get();
    }

    /** Strikes over the run on a prey that another hunter took on the same tick. */
    public long contestedStrikes() {
        return contestedStrikes.get();
    }

    /** Young born over the run, of both kinds. */
    public long births() {
        return preyBorn.get() + huntersBorn.get();
    }

    /** Prey born over the run. */
    public long preyBirths() {
        return preyBorn.get();
    }

    /** Hunters born over the run. */
    public long hunterBirths() {
        return huntersBorn.get();
    }

    /** Hunters that starved over the run. */
    public long starved() {
        return starved.get();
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
    // Sensing across bubbles: one shared index, or the ghost exchange (RDR-024 step 3b)
    // ---------------------------------------------------------------------------------------------

    /**
     * Has the entities of every bubble sense one index over all the snapshots. The records are the snapshots' own, read
     * only, so nothing is copied. An entity finds in it exactly what its own snapshot merged with its bubble's ghosts
     * would answer, as long as each id is held by one bubble. An id held by two, which only a bug can cause, is sensed
     * twice, where the exchange hides one of the copies. The leaves are taken in key order, so the copies always come in the
     * same order, whichever leaf the tick visits first.
     */
    private static void share(List<Snapshot> snapshots, float cellSide) {
        var records = new ArrayList<EnhancedBubble.EntityRecord>();
        var byKey = new ArrayList<>(snapshots);
        byKey.sort((a, b) -> a.key().compareTo(b.key()));
        for (var snapshot : byKey) {
            records.addAll(snapshot.frozen().records());
        }
        // The prey ask it for their nearest neighbours only.
        var all = new NeighbourIndex(BubbleSnapshot.ofOwned(records, cellSide), EntityType.PREY);
        for (var snapshot : snapshots) {
            snapshot.sensed = all;
        }
    }

    /**
     * The test the {@link #slackBeyondClearance()} counter applies to a pair of leaves A and B:
     * {@code rMax + slackA + slackB} at or past {@code clearance}, the clearance of the smaller of the two. Equality counts,
     * so a sum equal to the clearance is past the bound, as {@link Clearance#allows} refuses a radius equal to it.
     */
    static boolean slackPastClearance(float rMax, double slackA, double slackB, float clearance) {
        return rMax + slackA + slackB >= clearance;
    }

    /**
     * The advertise phase: every bubble whose entity box is not empty tells each leaf that touches its own where its
     * entities are and how far they sense. "Not empty" is the entity box recorded from the same snapshot as the
     * entities, not a count read now. The candidate leaves are read from the grid here, so a leaf made by a split or
     * collapse of the last tick is an ordinary candidate and a removed one is not.
     * <p>
     * The first pass reads each advertising bubble's leaf slack and builds its advert; the second checks the slack bound and sends.
     * A candidate that advertised has the slack its advert carries; one that did not (it is empty) has none, 0.
     */
    private void advertise(List<Snapshot> snapshots, BubbleExchange exchanged) {
        var adverts = new ArrayList<Advert>(snapshots.size());   // null for a bubble whose box is empty
        var slackOf = new HashMap<TetreeKey<?>, Double>();
        for (var snapshot : snapshots) {
            var boxAndReach = snapshot.bubble().boxAndReach(); // one read: R is the one recorded with the box
            var box = boxAndReach.box();
            if (box.empty()) {
                adverts.add(null);
                continue;
            }
            var leaf = Tet.tetrahedron(snapshot.key());
            double leafSlack = 0.0;
            for (var r : snapshot.frozen().records()) {
                // Zero for an entity inside the leaf, which every entity is unless a split gave it to its nearest child.
                leafSlack = Math.max(leafSlack, TetPointDistance.distance(leaf, r.position().x, r.position().y, r.position().z));
            }
            slackOf.put(snapshot.key(), leafSlack);
            adverts.add(new Advert(snapshot.key(), box, boxAndReach.reach(), leafSlack, tick));
        }
        for (int i = 0; i < snapshots.size(); i++) {
            var advert = adverts.get(i);
            if (advert == null) {
                continue;
            }
            var snapshot = snapshots.get(i);
            var candidates = grid.resolveAdjacentLeafKeys(snapshot.key());
            // The slack widens the receiver's leaf test, not the candidate set. For this leaf A and a candidate B the candidate
            // set is sound only while R_max + slackA + slackB is below the clearance of the smaller of the two leaves; the bubble
            // is counted, once, for the first candidate that is not. Only candidates are examined: a leaf that does not touch
            // A's is not a candidate and is not looked at here.
            float clearanceA = Clearance.ofLevel((byte) snapshot.key().getLevel());
            for (var candidate : candidates) {
                double slackB = slackOf.getOrDefault(candidate, 0.0);
                float clearance = Math.min(clearanceA, Clearance.ofLevel((byte) candidate.getLevel()));
                if (slackPastClearance(maxSensingRadius, advert.leafSlack(), slackB, clearance)) {
                    slackBeyondClearance.incrementAndGet();
                    if (slackLogged.add(snapshot.bubble().id())) {
                        log.error("Bubble {} (leaf {}) and its candidate leaf {}: R_max {} + slack {} (this leaf) + slack {} (that leaf) "
                                  + "is at or past the clearance {} of the smaller of the two leaves; a neighbour whose leaf does not "
                                  + "touch this one may be missed (logged once for this bubble)", snapshot.bubble().id(),
                                  snapshot.key(), candidate, maxSensingRadius, advert.leafSlack(), slackB, clearance);
                    }
                    break;
                }
            }
            for (var candidate : candidates) {
                exchanged.send(candidate, advert);
            }
        }
    }

    /**
     * The send phase: every bubble answers each candidate that advertised with one batch of the snapshot entities that
     * pass the ghost rule against that candidate's advert. A candidate that did not advertise (it is empty) is sent nothing.
     */
    private void sendBatches(List<Snapshot> snapshots, BubbleExchange exchanged, Map<UUID, Integer> sent) {
        var leaves = new HashMap<TetreeKey<?>, Tet>();
        for (var snapshot : snapshots) {
            var candidates = grid.resolveAdjacentLeafKeys(snapshot.key());
            int count = 0;
            for (var advert : exchanged.adverts(snapshot.key())) {
                if (!candidates.contains(advert.leafKey())) {
                    advertsFromNonCandidates.incrementAndGet();
                    log.debug("Bubble {} (leaf {}) received an advert from leaf {}, which is not a candidate; no batch sent",
                              snapshot.bubble().id(), snapshot.key(), advert.leafKey());
                    continue;
                }
                var leafOfB = leaves.computeIfAbsent(advert.leafKey(), Tet::tetrahedron);
                double tolerance = GhostRule.tolerance(advert.radius());
                var ghosts = new ArrayList<GhostRecord>();
                for (var r : snapshot.frozen().records()) {
                    var p = r.position();
                    if (GhostRule.shouldSend(p.x, p.y, p.z, leafOfB, advert.entityBox(), advert.radius(), advert.leafSlack(),
                                             tolerance)) {
                        ghosts.add(new GhostRecord(r.id(), p, r.velocity(), r.type()));
                    }
                }
                ghosts.sort(Comparator.comparing(GhostRecord::id));
                exchanged.send(advert.leafKey(), new GhostBatch(snapshot.key(), tick, ghosts));
                count += ghosts.size();
            }
            sent.put(snapshot.bubble().id(), count);
        }
    }

    /**
     * Every sender has sent: each bubble stores the batches it received (a batch replaces what its sender sent
     * before) and builds what its entities sense, its snapshot merged with a second snapshot over its ghosts.
     */
    private void receiveBatches(List<Snapshot> snapshots, BubbleExchange exchanged, Map<UUID, Integer> held, float cellSide) {
        for (var snapshot : snapshots) {
            var store = snapshot.bubble().ghostStore();
            // A ghost of an id this bubble owns is left out as the batch is stored (a state only a duplicate id causes).
            var bubble = snapshot.bubble();
            // hasEntity reads the store's id map: no copy of the id set per bubble per tick (getEntities() made one).
            for (var batch : exchanged.batches(snapshot.key())) {
                int skipped = store.accept(batch, bubble::hasEntity);
                if (skipped > 0) {
                    log.error("Bubble {} refused {} ghost(s) of ids it owns from leaf {}: one id is held by two bubbles",
                              bubble.id(), skipped, batch.leafKey());
                }
            }
            held.put(snapshot.bubble().id(), store.size());
            if (store.size() == 0) {
                continue;
            }
            // A ghost record is built from what a batch carries: id, position, velocity and type. Its content is its type
            // (the demo stores the type as content), its sensing radius is 0 and its time stamp is 0, so a behaviour that
            // reads other content or a neighbour's sensing radius would see different values for a ghost than for an
            // owned entity. The demo's behaviours read the type and the velocity only.
            // The ghosts are a snapshot of their own with no owner id: EnhancedBubble.recordSnapshot refuses it, so it
            // can never replace the bubble's entity box.
            var records = new ArrayList<EnhancedBubble.EntityRecord>(store.size());
            for (var g : store.records()) {
                records.add(new EnhancedBubble.EntityRecord(g.id(), g.position(), g.type(), 0L, g.velocity(), g.type(), 0f));
            }
            snapshot.sensed = new GhostMergedSource(snapshot.frozen(), BubbleSnapshot.ofOwned(records, cellSide));
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Movement and ownership
    // ---------------------------------------------------------------------------------------------

    /** One entity's decision: its velocity from what it senses. Reads the snapshots only. */
    private Decision sense(Snapshot snapshot, EnhancedBubble.EntityRecord record) {
        var id       = record.id();
        var position = record.position();
        var behavior = behaviorOf.get(record.type());

        // What the entity senses: the bubbles as they were when the tick began, out to the radius its record
        // carries, with a random stream that depends on the run seed, its id and this tick only.
        // An entity that declares a radius of zero senses its own bubble only. What it
        // remembers is its own record's, so it comes with the entity whichever bubble owns it.
        var source = record.sensingRadius() > 0f ? snapshot.sensed : snapshot.frozen();
        var perception = Perception.of(source, id, position, record.sensingRadius(), tick, config.seed(),
                                       record.memory());
        // The behaviour gets its own copy of the velocity: the record is the snapshot's, shared by every query.
        var newVelocity = behavior.computeVelocity(perception, new Vector3f(record.velocity()), DELTA_TIME);
        return new Decision(snapshot.bubble(), record, newVelocity, perception.remembered(), perception.intent());
    }

    // ---------------------------------------------------------------------------------------------
    // Predation
    // ---------------------------------------------------------------------------------------------

    /**
     * Which hunter takes each prey struck this tick: the one with the lowest id. A hunter that struck and does not take
     * its prey remembers that it missed. The strikes are taken in (prey id, hunter id) order, so neither the outcome nor
     * the order of the catches depends on the order the entities were visited in, and every position was the snapshot's,
     * so it does not matter which bubble owned the prey.
     */
    private List<Catch> resolve(List<Decision> decisions) {
        var strikes = new ArrayList<Catch>();
        var struck = new HashMap<String, Decision>();
        for (var decision : decisions) {
            if (decision.intent instanceof Intent.Strike strike) {
                strikes.add(new Catch(null, decision, strike));
                struck.put(strike.preyId(), null);
            }
        }
        if (strikes.isEmpty()) {
            return List.of();
        }
        for (var decision : decisions) {
            if (decision.record.type() == EntityType.PREY && struck.containsKey(decision.record.id())) {
                struck.put(decision.record.id(), decision);
            }
        }
        strikes.sort(Comparator.<Catch, String>comparing(c -> c.strike().preyId())
                               .thenComparing(c -> c.hunter().record.id()));
        var catches = new ArrayList<Catch>(strikes.size());
        String taken = null;
        for (var strike : strikes) {
            var preyId = strike.strike().preyId();
            var prey = struck.get(preyId);
            if (prey == null || preyId.equals(taken)) {
                strike.hunter().memory = strike.strike().missed();
                if (prey != null) {
                    contestedStrikes.incrementAndGet();
                }
                continue;
            }
            taken = preyId;
            catches.add(new Catch(prey, strike.hunter(), strike.strike()));
        }
        return catches;
    }

    /**
     * Takes each caught prey out of its bubble and the accountant, and feeds its hunter: the meal is written into the
     * hunter's record here, so that it has it whatever becomes of its move, and into its decision, which the apply phase
     * writes with that move. Every other hunter that was after a prey that is gone keeps its chase and chooses again.
     */
    private void remove(List<Catch> caught, List<Decision> decisions) {
        if (caught.isEmpty()) {
            return;
        }
        var eaten = new HashSet<String>();
        for (var one : caught) {
            var prey = one.prey();
            var hunter = one.hunter();
            if (!takeOut(prey.bubble, prey.record.id())) {
                hunter.memory = one.strike().missed();
                continue;
            }
            prey.removed = true;
            eaten.add(prey.record.id());
            catches.incrementAndGet();
            hunter.memory = config.ecology().fed(hunter.memory);
            remember(hunter);
        }
        takeCopies(eaten, decisions);
        for (var decision : decisions) {
            var target = decision.memory.target();
            if (target != null && decision.record.type() == EntityType.PREDATOR && eaten.contains(target)) {
                decision.memory = decision.memory.withoutTarget();
            }
        }
    }

    /**
     * Takes each hunter with no energy left out of the run. The meals of the tick are counted by now, so a hunter that
     * struck with its last is fed and stays, and one that lost the prey to another does not.
     */
    private void starve(List<Decision> decisions) {
        var dead = new HashSet<String>();
        for (var decision : decisions) {
            if (decision.record.type() == EntityType.PREDATOR && decision.memory.energy() == 0
                && !dead.contains(decision.record.id()) && takeOut(decision.bubble, decision.record.id())) {
                decision.removed = true;
                dead.add(decision.record.id());
                starved.incrementAndGet();
            }
        }
        takeCopies(dead, decisions);
    }

    /**
     * Takes out whatever else was decided for under an id that has just been removed. Only an earlier bug can leave a
     * second copy of an id, and such a copy must not swim on, have young or be counted.
     */
    private void takeCopies(Set<String> gone, List<Decision> decisions) {
        if (gone.isEmpty()) {
            return;
        }
        for (var decision : decisions) {
            if (!decision.removed && gone.contains(decision.record.id())) {
                decision.removed = true;
                var lock = decision.bubble.getMutationLock();
                lock.lock();
                try {
                    decision.bubble.takeRecord(decision.record.id());
                } finally {
                    lock.unlock();
                }
            }
        }
    }

    /** Writes what a decision remembers to its entity's record. */
    private void remember(Decision decision) {
        var lock = decision.bubble.getMutationLock();
        lock.lock();
        try {
            decision.bubble.rememberBehaviour(decision.record.id(), decision.memory);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes an entity from the run: its record from the bubble that owns it, and its entry from the accountant. Should
     * a second copy of the id be about, which only an earlier bug can cause, every copy goes and the accountant's entry
     * with them, so none is left counted in one place and held in another.
     */
    private boolean takeOut(EnhancedBubble bubble, String id) {
        var lock = bubble.getMutationLock();
        lock.lock();
        try {
            if (bubble.takeRecord(id) == null) {
                log.error("Entity {} to be removed at tick {} is not in bubble {}", id, tick, bubble.id());
                return false;
            }
        } finally {
            lock.unlock();
        }
        var uuid = UUID.fromString(id);
        var named = accountant.getLocationOfEntity(uuid);
        if (named != null && !named.equals(bubble.id())) {
            log.error("Entity {} removed from bubble {} at tick {} but the accountant names bubble {}: one id was held "
                      + "twice; every copy is removed", id, bubble.id(), tick, named);
            for (var other : grid.getAllBubbles()) {
                var theirs = other.getMutationLock();
                theirs.lock();
                try {
                    other.takeRecord(id);
                } finally {
                    theirs.unlock();
                }
            }
            accountant.unregister(named, uuid);
        }
        accountant.unregister(bubble.id(), uuid);
        clearRefusals(id);
        nonFiniteLogged.remove(id);
        return true;
    }

    // ---------------------------------------------------------------------------------------------
    // Birth
    // ---------------------------------------------------------------------------------------------

    /** Puts the young one of {@code parent} into the run; a hunter's takes half its parent's energy. */
    private boolean bear(Decision parent) {
        var type = parent.record.type();
        int energy = type == EntityType.PREDATOR ? parent.memory.energy() / 2 : BehaviourMemory.UNSET_ENERGY;
        var child = Offspring.of(config.seed(), tick, parent.record.id(), parent.movedTo, parent.velocity, energy,
                                 world.min(), world.max());
        var owner = ownerOf(child.position());
        var uuid = UUID.fromString(child.id());
        if (owner == null || accountant.getLocationOfEntity(uuid) != null) {
            log.error("No young one of {} at tick {}: no leaf owns {}, or the id {} is taken", parent.record.id(), tick,
                      child.position(), child.id());
            return false;
        }
        owner.putRecord(new EnhancedBubble.EntityRecord(child.id(), child.position(), type, 0L, child.velocity(), type,
                                                        behaviorOf.get(type).sensingRadius(), child.memory()));
        accountant.register(owner.id(), uuid);
        if (type == EntityType.PREDATOR) {
            parent.memory = parent.memory.withEnergy(parent.memory.energy() - energy);
            remember(parent);
            huntersBorn.incrementAndGet();
        } else {
            preyBorn.incrementAndGet();
        }
        return true;
    }

    // ---------------------------------------------------------------------------------------------
    // Movement, continued
    // ---------------------------------------------------------------------------------------------

    /** Writes one decision: the new position and velocity, in the same leaf or, if the entity left it, in the leaf that owns it. */
    private void apply(Decision decision) {
        var bubble      = decision.bubble;
        var record      = decision.record;
        var id          = record.id();
        var position    = record.position();
        var newVelocity = decision.velocity;
        var memory      = decision.memory;

        if (!bubble.hasEntity(id)) {
            // Its record left its bubble since it decided, which only a bug can do: there is nothing to move, and it is
            // not counted and has no young one.
            log.error("Entity {} is not in bubble {} to be moved at tick {}", id, bubble.id(), tick);
            decision.removed = true;
            return;
        }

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
            bubble.updateEntityPosition(id, position, newVelocity, memory);
            return;
        }

        if (owner.id().equals(bubble.id())) {
            bubble.updateEntityPosition(id, newPosition, newVelocity, memory);
            decision.movedTo = newPosition;
        } else if (changeOwner(bubble, owner, record, newPosition, newVelocity, memory)) {
            decision.bubble = owner;
            decision.movedTo = newPosition;
        }
    }

    private static boolean isFinite(Tuple3f t) {
        return Float.isFinite(t.x) && Float.isFinite(t.y) && Float.isFinite(t.z);
    }

    /**
     * Moves an entity's record into the leaf that owns its new position, asking the accountant first. True if it moved.
     */
    private boolean changeOwner(EnhancedBubble bubble, EnhancedBubble owner, EnhancedBubble.EntityRecord record,
                             Point3f newPosition, Vector3f newVelocity, BehaviourMemory memory) {
        var id = record.id();
        if (accountant.moveBetweenBubbles(UUID.fromString(id), bubble.id(), owner.id())) {
            // The accountant agreed: the record leaves one bubble and arrives in the other whole, with its
            // new position and velocity. A refusal (below) has taken nothing out of the source.
            var taken = bubble.takeRecord(id);
            var moving = taken != null ? taken : record;
            var arriving = new EnhancedBubble.EntityRecord(moving.id(), newPosition, moving.content(), moving.addedBucket(),
                                                           newVelocity, moving.type(), moving.sensingRadius(), memory);
            try {
                owner.putRecord(arriving);
                clearRefusals(id);
                return true;
            } catch (IllegalStateException refused) {
                // The owner already holds this id, which only an earlier bug can cause. The move is undone:
                // the record goes back into the source as it was taken, and the accountant follows it, so the
                // entity stays where it was and nothing is lost (Luciferase-onv6v).
                logRefusal("refused:" + id, "Bubble {} refused entity {} (it already holds that id); keeping it in bubble {}",
                           refused, owner.id(), id, bubble.id());
                var original = taken != null ? taken : record;
                try {
                    bubble.putRecord(original);
                } catch (RuntimeException putBack) {
                    putBack.addSuppressed(refused);
                    if (owner.hasEntity(id)) {
                        // The source would not take its own record back, so the record is gone from it. The owner
                        // holds a copy of the id, and the accountant names the owner: it stays that way, so the
                        // accountant agrees with the one record that is left. The dropped record is logged in full.
                        logRefusal("putback:" + id, "Bubble {} would not take back entity {} after bubble {} refused it; "
                                                    + "the record {} is dropped and the accountant keeps naming {}",
                                   putBack, bubble.id(), id, owner.id(), original, owner.id());
                        return false;
                    }
                    // The owner refused for some other reason and holds no copy, and the source will not take the record back:
                    // the record is held by no bubble and the accountant names the owner. Dropping it here would hide that.
                    log.error("Entity {} is held by no bubble: bubble {} refused it and bubble {} would not take it back; the "
                              + "accountant names {}, the record is {}", id, owner.id(), bubble.id(), owner.id(), original);
                    throw putBack;
                }
                // The record is back in the source. Only the accountant call can fail from here, and the record is not dropped.
                try {
                    if (!accountant.moveBetweenBubbles(UUID.fromString(id), owner.id(), bubble.id())) {
                        log.error("Accountant would not move entity {} back from {} to {}; it still names {}",
                                  id, owner.id(), bubble.id(), owner.id());
                    }
                } catch (RuntimeException accountantFailed) {
                    log.error("Entity {} is back in bubble {}, but the accountant failed moving it back from {} and still names {}",
                              id, bubble.id(), owner.id(), owner.id(), accountantFailed);
                }
            }
        } else {
            log.warn("Accountant refused to move entity {} from {} to {}", id, bubble.id(), owner.id());
        }
        return false;
    }

    /** How many refusal keys are held (a test reads it): zero when no entity's last move was refused. */
    int refusalKeysHeld() { return refusalsLogged.size(); }

    /**
     * Forgets that a refusal of {@code id} was logged, once a move of it has succeeded. The set then holds keys only for
     * entities whose last move was refused, at most two for each, so it does not grow for the life of the run; an entity that
     * is refused again after a success logs its stack trace again.
     */
    private void clearRefusals(String id) {
        if (!refusalsLogged.isEmpty()) {
            refusalsLogged.remove("refused:" + id);
            refusalsLogged.remove("putback:" + id);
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
        return Walls.innerMax(worldSize);
    }

    private void reflect(Point3f p, Vector3f v) {
        reflect(p, v, world.min(), world.max());
    }

    /**
     * The wall: a coordinate below {@code worldMin + epsilon} or above {@link #innerMax(float) innerMax(worldMax)} is put
     * on that bound and its velocity component made to point back into the world. The move step and the test of the
     * wall both go through here, so a change to the bound is seen by the test.
     */
    static void reflect(Point3f p, Vector3f v, float worldMin, float worldMax) {
        Walls.reflect(p, v, worldMin, worldMax);
    }

    // ---------------------------------------------------------------------------------------------
    // Spawn
    // ---------------------------------------------------------------------------------------------

    /**
     * The least distance from a wall at which a group centre is placed: the zone in which a prey turns away from a wall
     * ({@link PreyBehavior#wallZone()}), so a group does not start by turning, and at most half the world. A group with
     * a wide spread is kept clear by three times its spread instead.
     */
    float groupWallClearance() {
        return Math.min(preyBehavior.wallZone(), 0.5f * (world.max() - world.min()));
    }

    private void spawn() {
        float sigma = config.groupSpread() * config.worldSize();
        for (var centre : groupCentres()) {
            for (int i = 0; i < config.preyPerGroup(); i++) {
                var p = new Point3f(clampSpawn(centre.x + (float) random.nextGaussian() * sigma),
                                    clampSpawn(centre.y + (float) random.nextGaussian() * sigma),
                                    clampSpawn(centre.z + (float) random.nextGaussian() * sigma));
                spawnEntity(p, EntityType.PREY);
            }
        }
        for (int i = 0; i < config.scatteredPrey(); i++) {
            spawnEntity(uniformPoint(), EntityType.PREY);
        }
        for (int i = 0; i < config.predators(); i++) {
            spawnEntity(uniformPoint(), EntityType.PREDATOR);
        }
        feedUnevenly();
    }

    /**
     * The hunters do not start out all hungry at once: each begins somewhere into the time it takes to get hungry, set
     * by its id, so the first chases come one by one.
     */
    private void feedUnevenly() {
        for (var bubble : grid.getAllBubbles()) {
            for (var record : bubble.getAllEntityRecords()) {
                if (record.type() == EntityType.PREDATOR) {
                    // A second number from the id, apart from the one that sets the appetite.
                    float sated = PackHuntingBehavior.SATED_SECONDS * PackHuntingBehavior.appetite(record.id());
                    int left = Math.round(sated * Perception.temperament(record.id() + "#spawn") / DELTA_TIME);
                    bubble.rememberBehaviour(record.id(), new BehaviourMemory(null, 0, 0, left, 0,
                                                                              PackHuntingBehavior.initialEnergy(record.id())));
                }
            }
        }
    }

    /** SplitMix64's finalizer: consecutive seeds give unrelated streams. */
    private static long mixSeed(long seed) {
        long z = seed + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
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

    private void spawnEntity(Point3f position, EntityType type) {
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
        if (type == EntityType.PREY) {
            initialPrey++;
            preyHeld++;
        } else {
            initialHunters++;
            huntersHeld++;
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
                splitsRefusedByLeaf.merge(bubble.id(), 1L, Long::sum);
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
                splitsRefusedByLeaf.merge(bubble.id(), 1L, Long::sum);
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
            if (!result.success() && result.tilingChanged()) {
                // The failed split left the children as the tiling: the geometry changed although the split failed.
                changed = true;
                log.error("SPLIT left a changed tiling tick={} bubble={}", tick, bubble.id());
            }
            noteUnrestored(result, "SPLIT", bubble.id());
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
            if (!result.success() && result.tilingChanged()) {
                changed = true;
                log.error("COLLAPSE left a changed tiling tick={} group={}", tick, group);
            }
            noteUnrestored(result, "COLLAPSE", group.get(0));
        }

        counts = accountant.getDistribution();
        densityMonitor.update(counts);
        displayStates = computeDisplayStates(counts);
        pruneRemovedBubbles();
        if (changed) {
            topologyChangeHook.run();
        }
    }

    /** Counts and logs the entities a failed execution's rollback could not restore (Luciferase-fy4fu). */
    private void noteUnrestored(TopologyExecutionResult result, String what, UUID bubbleId) {
        if (!result.unrestoredEntities().isEmpty()) {
            unrestored.addAndGet(result.unrestoredEntities().size());
            log.error("{} rollback could not restore {} entit{} (refused, duplicate, failed, or declared lost) "
                      + "tick={} bubble={}: {}", what,
                      result.unrestoredEntities().size(), result.unrestoredEntities().size() == 1 ? "y" : "ies", tick,
                      bubbleId, result.unrestoredEntities());
        }
    }

    /** Drops cooldown entries of bubbles a split or collapse has removed. */
    private void pruneRemovedBubbles() {
        noSplitUntil.keySet().removeIf(id -> grid.getBubbleById(id) == null);
        noCollapseUntil.keySet().removeIf(id -> grid.getBubbleById(id) == null);
        splitsRefusedByLeaf.keySet().removeIf(id -> grid.getBubbleById(id) == null);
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
