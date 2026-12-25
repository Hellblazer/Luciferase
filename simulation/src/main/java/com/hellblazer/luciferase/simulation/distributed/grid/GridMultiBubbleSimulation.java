/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.distributed.grid;

import com.hellblazer.luciferase.common.concurrent.FailureLog;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.FlockingBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.EntityPhysicsManager;
import com.hellblazer.luciferase.simulation.config.SimulationMetrics;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Multi-bubble distributed simulation with N bubbles in a 2D grid topology.
 * <p>
 * Generalizes TwoBubbleSimulation to support arbitrary NxM grids:
 * <ul>
 *   <li>2D grid topology (XY plane, Z unrestricted within cells)</li>
 *   <li>Neighbor count varies: 3 (corner), 5 (edge), 8 (interior)</li>
 *   <li>Spatial entity distribution based on XY position</li>
 *   <li>Synchronized tick execution across all bubbles</li>
 * </ul>
 * <p>
 * Future increments will add:
 * - Ghost layer synchronization (Inc 5C)
 * - Multi-directional migration (Inc 5D)
 * - Performance optimizations (Inc 5E)
 *
 * @author hal.hildebrand
 */
public class GridMultiBubbleSimulation implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(GridMultiBubbleSimulation.class);

    /**
     * Default tick interval: 60fps (16.67ms).
     */
    public static final long DEFAULT_TICK_INTERVAL_MS = 16;

    /**
     * Deterministic base seed for initial velocity generation (Luciferase-0frcy.98). XORed with
     * {@code gridConfig.hashCode()} so distinct grids still get distinct (but reproducible) streams.
     */
    private static final long VELOCITY_SEED = 0x5DEECE66DL;

    /** Xored into the default behaviour's seed, so its wander draws a stream of its own, not the velocities'. */
    private static final long WANDER_SEED_SALT = 0x9E3779B97F4A7C15L;

    private final GridConfiguration gridConfig;
    private final WorldBounds worldBounds;
    private final BubbleGrid<EnhancedBubble> bubbleGrid;
    private final EntityBehavior behavior;
    private final GridGhostSyncAdapter ghostSyncAdapter;
    private final MultiDirectionalMigration migration;
    /** Physics manager: single source of truth for entity velocities (Luciferase-chmxx Finding 1). */
    private final EntityPhysicsManager physicsManager;

    // Serializes the cross-bubble migration commit phase against cross-bubble entity snapshots
    // (getAllEntities). A migration moves an entity between two bubbles (take from source, then put
    // into target); getAllEntities iterates the bubbles row-major and non-atomically, so without
    // this lock a snapshot could read the source after the take and the target before the put
    // (transient under-count) — or the source before the take and the target after the put (over-count). Holding this lock around
    // the whole commit phase and around the snapshot makes the count a consistent, conserved
    // observation (Luciferase-jar).
    private final Object snapshotLock = new Object();

    /**
     * Number of <em>consecutive</em> failing ticks after which the simulation circuit-breaks: it logs a
     * fatal, cancels the scheduled tick task, and transitions to a terminal {@code failed} state instead of
     * silently hot-looping a deterministically-broken tick every {@link #DEFAULT_TICK_INTERVAL_MS} ms
     * forever (Luciferase-a57pj). A transient failure self-heals — a single successful tick resets the
     * consecutive counter, so only a sustained streak trips the breaker.
     */
    static final int MAX_CONSECUTIVE_TICK_FAILURES = 10;

    /**
     * How far past its cell an entity's XY position may go: the migration hysteresis plus one unit, so a steadily
     * moving entity ends up beyond the distance {@link MultiDirectionalMigration#HYSTERESIS_DISTANCE} that moves it,
     * and no further. The grid's outer edge still stops it.
     */
    static final float CELL_OVERSHOOT_LIMIT = MultiDirectionalMigration.HYSTERESIS_DISTANCE + 1.0f;

    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean running = new AtomicBoolean(false);
    /** Held for the length of a tick, so stop() can wait for the tick in flight. */
    private final java.util.concurrent.locks.ReentrantLock tickLock = new java.util.concurrent.locks.ReentrantLock();
    private static final long STOP_WAIT_SECONDS = 5;
    /** Serializes start() and stop(), so a stop() cannot fall between start()'s flag change and its task assignment. */
    private final Object lifecycle = new Object();
    private volatile long stopWaitMillis = TimeUnit.SECONDS.toMillis(STOP_WAIT_SECONDS);
    /** Set when a stop() gave up waiting for a tick; cleared by start(). close() reads it. */
    private volatile boolean tickOutlivedStop = false;
    private final AtomicLong tickCount = new AtomicLong(0);
    private final AtomicLong currentBucket = new AtomicLong(0);
    // Tick-failure observability + circuit-break state (Luciferase-a57pj). tickFailureCount is a lifetime
    // counter (cumulative across restarts); consecutiveTickFailures resets to 0 on any successful tick and
    // drives the circuit-breaker; failed is the terminal state set when the breaker trips.
    private final AtomicLong tickFailureCount = new AtomicLong(0);
    private final AtomicLong consecutiveTickFailures = new AtomicLong(0);
    // Per-entity update-failure observability (Luciferase-nqk13). updateBubbleEntities isolates a
    // throwing entity (logs + continues to the next) so one bad entity never aborts a whole bubble's
    // tick — but that swallow was otherwise invisible. This counts failure EVENTS, not distinct entities:
    // one increment per failing entity per tick, so a single persistently-failing entity contributes one
    // count every tick (~60/s at 60 Hz). The aggregate flags THAT failures are happening. An entity that starts failing
    // gets an ERROR naming it, and one that recovers and sticks again gets another, at most one a minute for each;
    // repeats are counted. Past 1,000 failing entities FailureLog tells no more apart, so not every one is named.
    private final AtomicLong entityUpdateFailureCount = new AtomicLong(0);
    // Failures can come at the tick rate, and the circuit breaker stops only an unbroken run of failed ticks
    private final FailureLog tickFailures = FailureLog.oncePerInterval("Simulation tick", log,
                                                                       () -> this.clock.currentTimeMillis());
    private final FailureLog entityUpdateFailures = FailureLog.oncePerInterval("Entity update", log,
                                                                               () -> this.clock.currentTimeMillis());
    /** The entities whose last update failed: one of them that works again is told to the log above. */
    private final Set<String> stuckEntities = ConcurrentHashMap.newKeySet();
    private volatile boolean failed = false;
    private final SimulationMetrics metrics = new SimulationMetrics();
    private volatile Clock clock = Clock.system();

    // volatile: written by the caller thread in start()/stop(), read by the scheduler thread in tick()'s
    // circuit-break path. Without it the first tick (initialDelay=0) could read a stale null and skip the
    // cancel, leaving the task hot-looping despite the breaker tripping (Luciferase-a57pj review).
    private volatile ScheduledFuture<?> tickTask;

    /**
     * Create a multi-bubble simulation with default behavior.
     *
     * @param gridConfig  Grid configuration (NxM bubbles)
     * @param entityCount Number of entities (spatially distributed)
     * @param worldBounds World boundary configuration
     */
    public GridMultiBubbleSimulation(GridConfiguration gridConfig, int entityCount, WorldBounds worldBounds) {
        // Seeded like the placement and the velocities, so the default behaviour's wander draws repeat across runs;
        // another constant, so the wander does not draw the stream the initial velocities do
        this(gridConfig, entityCount, worldBounds,
             new FlockingBehavior(new Random(VELOCITY_SEED ^ WANDER_SEED_SALT ^ gridConfig.hashCode())));
    }

    /**
     * Create a multi-bubble simulation with custom behavior.
     *
     * @param gridConfig  Grid configuration (NxM bubbles)
     * @param entityCount Number of entities (spatially distributed)
     * @param worldBounds World boundary configuration
     * @param behavior    Entity behavior for all bubbles
     */
    public GridMultiBubbleSimulation(
        GridConfiguration gridConfig,
        int entityCount,
        WorldBounds worldBounds,
        EntityBehavior behavior
    ) {
        this.gridConfig = gridConfig;
        this.worldBounds = worldBounds;
        this.behavior = behavior;

        // Create bubbles in grid topology
        this.bubbleGrid = GridBubbleFactory.createBubbles(gridConfig, (byte) 10, DEFAULT_TICK_INTERVAL_MS);

        // Create ghost sync adapter (Inc 5C integration)
        this.ghostSyncAdapter = new GridGhostSyncAdapter(gridConfig, bubbleGrid);

        // Physics manager: owns all entity velocities; wired into ghostSyncAdapter so outbound
        // ghosts carry real velocity for dead-reckoning (Luciferase-chmxx Finding 1).
        this.physicsManager = new EntityPhysicsManager(behavior, worldBounds);
        ghostSyncAdapter.setPhysicsManager(this.physicsManager);
        ghostSyncAdapter.setMetrics(metrics);

        // Create multi-directional migration (Inc 5D integration)
        this.migration = new MultiDirectionalMigration(gridConfig, bubbleGrid, physicsManager.getVelocities());
        this.migration.setSimulationMetrics(metrics);

        // Distribute entities spatially
        populateEntities(entityCount);

        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "GridMultiBubbleSimulation-" + gridConfig.rows() + "x" + gridConfig.columns());
            t.setDaemon(true);
            return t;
        });

        log.info("GridMultiBubbleSimulation created: {} bubbles ({}x{}), {} entities",
                 gridConfig.bubbleCount(), gridConfig.rows(), gridConfig.columns(), entityCount);
    }

    /**
     * Set the clock for deterministic testing.
     *
     * @param clock Clock instance to use
     */
    public void setClock(Clock clock) {
        this.clock = java.util.Objects.requireNonNull(clock, "clock cannot be null");
        ghostSyncAdapter.setClock(clock);
    }

    /**
     * Start the simulation.
     */
    public void start() {
        synchronized (lifecycle) {
            if (running.compareAndSet(false, true)) {
                // Clear circuit-break state so a restart begins healthy (lifetime tickFailureCount is retained).
                failed = false;
                tickOutlivedStop = false;
                consecutiveTickFailures.set(0);
                initializeVelocities();

                tickTask = scheduler.scheduleAtFixedRate(
                    this::scheduledTick,
                    0,
                    DEFAULT_TICK_INTERVAL_MS,
                    TimeUnit.MILLISECONDS
                );

                log.info("GridMultiBubbleSimulation started: {} bubbles", gridConfig.bubbleCount());
            }
        }
    }

    /**
     * Stop the simulation. Returns once the tick in flight has finished, waiting up to 5 seconds, so a caller that
     * then drives {@link #tick()} does not overlap it. Called on the tick's own thread (from a behaviour, say), it
     * does not wait. The circuit-breaker does not come through here: it clears the running flag itself.
     * <p>
     * If the wait times out, stop() logs a warning and returns with that tick still running. The tick checks the
     * running flag before each bubble's update and before the migration and ghost sync, so it finishes the bubble it
     * is in and then exits without counting itself as a tick. After stop() returns on a timeout the tick can
     * therefore still change the entities of the one bubble it is in (their positions and velocities), and nothing
     * else: no further bubble, no migration, no ghost sync. {@link #close()} then leaves the velocities in place and
     * does not interrupt that tick.
     */
    public void stop() {
        boolean stopped;
        synchronized (lifecycle) {
            stopped = running.compareAndSet(true, false);
            if (stopped) {
                var task = tickTask;
                if (task != null) {
                    task.cancel(false);
                    tickTask = null;
                }
            }
        }
        if (stopped) {
            if (!awaitInFlightTick()) {
                tickOutlivedStop = true;
            }
            log.info("GridMultiBubbleSimulation stopped after {} ticks. {}", tickCount.get(), metrics);
        }
    }

    /** @return false when the tick in flight was still running when the wait ended */
    private boolean awaitInFlightTick() {
        if (tickLock.isHeldByCurrentThread()) {
            return true;
        }
        try {
            if (tickLock.tryLock(stopWaitMillis, TimeUnit.MILLISECONDS)) {
                tickLock.unlock();
                return true;
            }
            log.warn("A tick was still running {} ms after stop(): it will exit at its next check", stopWaitMillis);
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while waiting for the running tick to finish");
            return false;
        }
    }

    /** Shorten the wait stop() gives a running tick; for tests that hold a tick past it. */
    void setStopWait(java.time.Duration wait) {
        this.stopWaitMillis = wait.toMillis();
    }

    /** Whether a tick holds the tick lock now; for tests. */
    boolean tickInFlight() {
        return tickLock.isLocked();
    }

    /**
     * Stop the simulation and release its scheduler. Normally this clears the velocities and interrupts the
     * scheduler thread. If a {@link #stop()} gave up on a tick that is still running, it does neither: the velocities
     * stay where that tick can still write them, and the scheduler is shut down without an interrupt, so the tick
     * exits at its next check (before its next bubble) instead of failing partway through one.
     */
    @Override
    public void close() {
        stop();

        var tickStillRunning = tickOutlivedStop && tickLock.isLocked();
        if (tickStillRunning) {
            log.warn("close(): a tick outlived stop(); leaving the velocities and not interrupting it");
            scheduler.shutdown();
        } else {
            physicsManager.getVelocities().clear();
            scheduler.shutdownNow();
        }
        try {
            if (!scheduler.awaitTermination(1, TimeUnit.SECONDS)) {
                log.warn("Scheduler did not terminate within 1 second");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while waiting for scheduler termination");
        }

        log.debug("GridMultiBubbleSimulation closed");
    }

    /**
     * Check if simulation is running.
     */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * Get the number of <em>successful</em> ticks completed.
     * <p>
     * This counts ticks that ran to completion, NOT scheduler invocations: a tick that throws is counted by
     * {@link #getTickFailureCount()} instead, so under failures this value diverges (downward) from the
     * number of times the scheduler fired (Luciferase-a57pj).
     */
    public long getTickCount() {
        return tickCount.get();
    }

    /**
     * Get the lifetime count of failing ticks (cumulative across restarts). A failing tick is one whose
     * body threw; the exception is swallowed to keep the scheduled task alive, but counted here so the
     * failure is observable. See {@link #getConsecutiveTickFailures()} and {@link #isFailed()}.
     */
    public long getTickFailureCount() {
        return tickFailureCount.get();
    }

    /**
     * Get the lifetime count of per-entity update-failure <em>events</em> (Luciferase-nqk13).
     * {@code updateBubbleEntities} isolates a throwing entity (skips it and continues) so one bad entity
     * cannot abort a bubble's tick; each such skip is counted here.
     * <p>
     * <b>This counts events, not distinct entities.</b> A single persistently-failing entity adds one count
     * per tick (e.g. ~60/s at 60 Hz), so a large value may be one stuck entity over time, not many entities.
     * Use it to detect THAT per-entity failures are occurring; consult the error log to identify WHICH entity is
     * stuck: an entity that starts failing gets an ERROR naming it, as does one that recovers and sticks again, at most
     * one a minute for each; repeats are counted and summed up. Past 1,000 failing entities not every one is named at
     * ERROR (the DEBUG log names every one). Distinct from a whole-tick failure
     * ({@link #getTickFailureCount()}), which the per-entity catch prevents from propagating.
     */
    public long getEntityUpdateFailureCount() {
        return entityUpdateFailureCount.get();
    }

    /**
     * Get the current run of consecutive failing ticks. Reset to 0 by any successful tick (so transient
     * failures self-heal); reaching {@link #MAX_CONSECUTIVE_TICK_FAILURES} trips the circuit-breaker
     * ({@link #isFailed()}).
     */
    public long getConsecutiveTickFailures() {
        return consecutiveTickFailures.get();
    }

    /**
     * Whether the simulation has circuit-broken: {@link #MAX_CONSECUTIVE_TICK_FAILURES} consecutive ticks
     * failed, so the scheduled task was cancelled and the simulation halted in a terminal FAILED state.
     * A subsequent {@link #start()} clears this.
     */
    public boolean isFailed() {
        return failed;
    }

    /**
     * Whether the simulation is running and has not circuit-broken. A supervisor wanting a finer signal can
     * additionally inspect {@link #getConsecutiveTickFailures()} (running with a non-zero streak = degraded).
     */
    public boolean isHealthy() {
        return running.get() && !failed;
    }

    /**
     * Get simulation metrics.
     */
    public SimulationMetrics getMetrics() {
        return metrics;
    }

    /**
     * Get migration metrics.
     */
    public MigrationMetrics getMigrationMetrics() {
        return migration.getMetrics();
    }

    /**
     * Get the grid configuration.
     */
    public GridConfiguration getGridConfiguration() {
        return gridConfig;
    }

    /**
     * Get world bounds.
     */
    public WorldBounds getWorldBounds() {
        return worldBounds;
    }

    /**
     * Get bubble at a specific grid coordinate.
     * <p>
     * The bubble is live and not read under the snapshot lock: during a tick its entity records show the tick as far
     * as it has got, and a migration can be half done. Read a whole tick through {@link #getAllEntities()}.
     *
     * @param coord Grid coordinate
     * @return Bubble at that coordinate
     */
    public EnhancedBubble getBubble(BubbleCoordinate coord) {
        return bubbleGrid.getBubble(coord);
    }

    /**
     * Get all entities from all bubbles (for visualization).
     * Includes both real entities and ghosts.
     * <p>
     * Taken under the snapshot lock, so it is one tick's state. It must not be called from an
     * {@link com.hellblazer.luciferase.simulation.behavior.EntityBehavior}: a behaviour runs inside the tick's entity
     * update, before the lock is taken, and would see the entities half updated.
     *
     * @return List of all entities with their positions and bubble coordinates
     */
    public List<EntitySnapshot> getAllEntities() {
        var entities = new ArrayList<EntitySnapshot>();

        // Snapshot under snapshotLock so the cross-bubble read is atomic w.r.t. the migration commit
        // phase — a migrating entity is seen in exactly one bubble (its source pre-commit or its
        // target post-commit), never zero or two, so the entity count is conserved (Luciferase-jar).
        synchronized (snapshotLock) {
            for (int row = 0; row < gridConfig.rows(); row++) {
                for (int col = 0; col < gridConfig.columns(); col++) {
                    var coord = new BubbleCoordinate(row, col);
                    var bubble = bubbleGrid.getBubble(coord);

                    // Add real entities
                    for (var record : bubble.getAllEntityRecords()) {
                        entities.add(new EntitySnapshot(
                            record.id(),
                            record.position(),
                            coord,
                            false // Real entity
                        ));
                    }

                    // Add ghost entities (Inc 5C)
                    var ghosts = ghostSyncAdapter.getGhostsForBubble(bubble.id());
                    for (var ghost : ghosts) {
                        entities.add(new EntitySnapshot(
                            ghost.entityId().toString(),
                            ghost.position(),
                            coord,
                            true // Ghost entity
                        ));
                    }
                }
            }
        }

        return entities;
    }

    /** The ghost sync adapter, for tests in this package that check the ghost layer against the bubbles. */
    GridGhostSyncAdapter ghostSyncAdapter() {
        return ghostSyncAdapter;
    }

    /**
     * Get total ghost count across all bubbles (for testing).
     * <p>
     * Not read under the snapshot lock: during a tick it can count the ghosts of the previous bucket and some of the
     * new one. {@link #getAllEntities()} is one tick's state.
     *
     * @return Total number of ghost entities
     */
    public int getGhostCount() {
        return ghostSyncAdapter.getTotalGhostCount();
    }

    /**
     * Get only real entities (excludes ghosts).
     *
     * @return List of real entities (isGhost = false)
     */
    public List<EntitySnapshot> getRealEntities() {
        return getAllEntities().stream()
            .filter(e -> !e.isGhost())
            .toList();
    }

    // ========== Records for Visualization ==========

    /**
     * Snapshot of an entity for visualization.
     *
     * @param id            Entity ID
     * @param position      Current position
     * @param bubbleCoord   Which bubble (grid coordinate)
     * @param isGhost       True if this is a ghost copy (Inc 5C)
     */
    public record EntitySnapshot(String id, Point3f position, BubbleCoordinate bubbleCoord, boolean isGhost) {}

    // ========== Private Methods ==========

    private void populateEntities(int entityCount) {
        var random = new Random(42);
        var margin = 20f;

        var entities = new ArrayList<InitialDistribution.EntitySpec>();

        for (int i = 0; i < entityCount; i++) {
            // Use grid's actual bounds (not worldBounds which might be larger)
            float x = gridConfig.originX() + margin + random.nextFloat() * (gridConfig.totalWidth() - 2 * margin);
            float y = gridConfig.originY() + margin + random.nextFloat() * (gridConfig.totalHeight() - 2 * margin);
            float z = worldBounds.min() + margin + random.nextFloat() * (worldBounds.size() - 2 * margin);

            var position = new Point3f(x, y, z);
            entities.add(new InitialDistribution.EntitySpec("entity-" + i, position, null));
        }

        // Distribute entities spatially to bubbles
        InitialDistribution.distribute(entities, bubbleGrid, gridConfig);
    }

    private void initializeVelocities() {
        physicsManager.getVelocities().clear();
        // Luciferase-0frcy.98: seed deterministically so velocity-dependent behaviour (migration
        // counts, boundary crossings) is reproducible across runs, matching populateEntities()'s
        // seeded placement. Derive from gridConfig so different grids still get distinct streams.
        var random = new Random(VELOCITY_SEED ^ gridConfig.hashCode());

        // Initialize velocities for all entities in all bubbles
        for (int row = 0; row < gridConfig.rows(); row++) {
            for (int col = 0; col < gridConfig.columns(); col++) {
                var bubble = bubbleGrid.getBubble(new BubbleCoordinate(row, col));
                for (var entity : bubble.getAllEntityRecords()) {
                    physicsManager.setVelocity(entity.id(), randomVelocity(random, behavior.getMaxSpeed()));
                }
            }
        }
    }

    private javax.vecmath.Vector3f randomVelocity(Random random, float maxSpeed) {
        return new javax.vecmath.Vector3f(
            (random.nextFloat() - 0.5f) * 2 * maxSpeed,
            (random.nextFloat() - 0.5f) * 2 * maxSpeed,
            (random.nextFloat() - 0.5f) * 2 * maxSpeed
        );
    }

    /**
     * Run one tick now, on the calling thread. A test drives this to get a reproducible number of ticks without a
     * timer or a sleep. It does not start the simulation and does not give the entities their initial velocities
     * ({@code start()} does).
     * <p>
     * It must not be called while the simulation is started: the scheduler's ticks and this one would overlap, and a
     * tick is not written to run concurrently with another.
     *
     * @throws IllegalStateException if the simulation is running
     */
    void tick() {
        if (running.get()) {
            throw new IllegalStateException("tick() is for a simulation that is not started; the scheduler is ticking it");
        }
        tickLock.lock();
        try {
            runTick(false);
        } finally {
            tickLock.unlock();
        }
    }

    /** The scheduler's tick: not run once stop() has been called, and visible to stop() while it runs. */
    private void scheduledTick() {
        tickLock.lock();
        try {
            if (running.get()) {
                runTick(true);
            }
        } catch (Throwable t) {
            // runTick catches every Exception, so this is an Error. One that gets out of a scheduled task ends the
            // task without a word, and the simulation would go on reporting itself as running: count and log it,
            // enter the terminal FAILED state as the circuit-breaker does (running first, then failed), and throw it
            // again.
            tickFailureCount.incrementAndGet();
            metrics.recordFailedTick();
            log.error("Tick ended the scheduled task: {}", t.toString(), t);
            if (t instanceof Error error) {
                running.set(false);
                failed = true;
                throw error;
            }
        } finally {
            tickLock.unlock();
        }
    }

    /**
     * One tick; {@link #start()} schedules this at a fixed rate and {@link #tick()} runs it once. A scheduled tick
     * returns without counting itself as soon as the simulation is stopped, at the next bubble or before the
     * migration and ghost sync.
     */
    private void runTick(boolean scheduled) {
        try {
            long startNs = clock.nanoTime();
            float deltaTime = DEFAULT_TICK_INTERVAL_MS / 1000.0f;
            long bucket = currentBucket.get();

            // Swap velocity buffers for FlockingBehavior
            if (behavior instanceof FlockingBehavior fb) {
                fb.swapVelocityBuffers();
            }

            // Update all bubbles. A scheduled tick that stop() gave up waiting for exits here: it does not start
            // another bubble's mutation once the simulation is stopped.
            int totalEntities = 0;
            var entityFailuresBefore = entityUpdateFailureCount.get();
            for (int row = 0; row < gridConfig.rows(); row++) {
                for (int col = 0; col < gridConfig.columns(); col++) {
                    if (scheduled && !running.get()) {
                        return;
                    }
                    var bubble = bubbleGrid.getBubble(new BubbleCoordinate(row, col));
                    updateBubbleEntities(bubble, deltaTime, gridConfig.cellMin(new BubbleCoordinate(row, col)),
                                         gridConfig.cellMax(new BubbleCoordinate(row, col)));
                    totalEntities += bubble.entityCount();
                }
            }
            if (entityUpdateFailureCount.get() == entityFailuresBefore) {
                entityUpdateFailures.succeeded();
                stuckEntities.clear();
            }

            // Migration commit + ghost sync, both under snapshotLock so a concurrent getAllEntities()
            // observes a single logically-consistent tick: no migration seen mid-move across two
            // bubbles (Luciferase-jar), AND the ghost snapshot read in getAllEntities() is from the
            // same locked region as the ghost writes here (Luciferase-0frcy.64 / .97). Previously the
            // ghost writes ran outside the lock, so getAllEntities() could observe partially-written
            // ghost state or a ghost snapshot from a different tick phase than the real-entity snapshot.
            if (scheduled && !running.get()) {
                return;
            }
            synchronized (snapshotLock) {
                migration.checkMigrations(tickCount.get());

                // Ghost sync: detect boundary entities and create ghosts (Inc 5C)
                ghostSyncAdapter.processBoundaryEntities(bucket);
                ghostSyncAdapter.onBucketComplete(bucket);
            }

            // Record metrics
            long frameTimeNs = clock.nanoTime() - startNs;
            metrics.recordTick(frameTimeNs, totalEntities);

            tickCount.incrementAndGet();
            currentBucket.incrementAndGet();
            // Successful tick — clear any in-progress failure streak so transient failures self-heal.
            consecutiveTickFailures.set(0);
            tickFailures.succeeded();

            // Log periodically
            long currentTick = tickCount.get();
            if (currentTick > 0 && currentTick % 600 == 0) {
                log.debug("Tick {}: {} bubbles, {} entities, {} ghosts, {}",
                          currentTick, gridConfig.bubbleCount(), totalEntities,
                          ghostSyncAdapter.getTotalGhostCount(), metrics);
            }

        } catch (Exception e) {
            // RDR / Luciferase-a57pj: scheduleAtFixedRate keeps the task alive only because we swallow here;
            // without a failure surface a deterministically-broken tick would hot-loop every 16ms forever and
            // tickCount (a success counter) would silently diverge from scheduler invocations. Count the
            // failure, and circuit-break after a sustained streak so the breakage is loud and bounded.
            long total = tickFailureCount.incrementAndGet();
            metrics.recordFailedTick();
            long consecutive = consecutiveTickFailures.incrementAndGet();
            tickFailures.failed(e, "", " (lifetime failures=" + total + ", consecutive=" + consecutive + "/"
                                       + MAX_CONSECUTIVE_TICK_FAILURES + ")");

            if (consecutive >= MAX_CONSECUTIVE_TICK_FAILURES) {
                // Order matters for observers polling both flags: clear running first, then set failed, so a
                // reader never sees the inconsistent (running && failed) pair — only ever (running && !failed),
                // (!running && !failed) transiently, or the terminal (!running && failed).
                running.set(false);
                failed = true;
                var task = tickTask;
                if (task != null) {
                    task.cancel(false);  // safe from the scheduler thread; false = don't self-interrupt
                }
                log.error("GridMultiBubbleSimulation circuit-break: {} consecutive tick failures — halting "
                          + "(terminal FAILED state). Last error: {}", consecutive, e.getMessage(), e);
            }
        }
    }

    private void updateBubbleEntities(
        EnhancedBubble bubble,
        float deltaTime,
        Point3f cellMin,
        Point3f cellMax
    ) {
        float gridMinX = gridConfig.originX();
        float gridMinY = gridConfig.originY();
        float gridMaxX = gridMinX + gridConfig.totalWidth();
        float gridMaxY = gridMinY + gridConfig.totalHeight();
        for (var entity : bubble.getAllEntityRecords()) {
            try {
                var existing = physicsManager.getVelocity(entity.id());
                var velocity = existing != null ? existing : new javax.vecmath.Vector3f();

                var newVelocity = behavior.computeVelocity(
                    entity.id(),
                    entity.position(),
                    velocity,
                    bubble,
                    deltaTime
                );

                physicsManager.setVelocity(entity.id(), newVelocity);

                var newPosition = new Point3f(entity.position());
                newPosition.x += newVelocity.x * deltaTime;
                newPosition.y += newVelocity.y * deltaTime;
                newPosition.z += newVelocity.z * deltaTime;

                // Clamp XY to the cell widened by CELL_OVERSHOOT_LIMIT, and to the grid's outer edge; Z to the
                // world bounds. An entity may leave its cell far enough for MultiDirectionalMigration to move it
                // (it needs HYSTERESIS_DISTANCE past the boundary), and no further while it waits out a cooldown.
                // Clamping to the cell itself, as this did before, made migration unreachable.
                newPosition.x = Math.max(Math.max(cellMin.x - CELL_OVERSHOOT_LIMIT, gridMinX),
                                         Math.min(Math.min(cellMax.x + CELL_OVERSHOOT_LIMIT, gridMaxX), newPosition.x));
                newPosition.y = Math.max(Math.max(cellMin.y - CELL_OVERSHOOT_LIMIT, gridMinY),
                                         Math.min(Math.min(cellMax.y + CELL_OVERSHOOT_LIMIT, gridMaxY), newPosition.y));
                newPosition.z = worldBounds.clamp(newPosition.z);

                // The velocity goes into the record too: it is what a neighbour reads to see whether this one is charging.
                bubble.updateEntityPosition(entity.id(), newPosition, newVelocity);
                if (!stuckEntities.isEmpty() && stuckEntities.remove(entity.id())) {
                    entityUpdateFailures.succeeded(" for entity " + entity.id());
                }
            } catch (Exception e) {
                // Per-entity isolation (intentional): a throwing entity is skipped so it cannot abort the
                // whole bubble's tick. Count it (Luciferase-nqk13) so the otherwise-silent swallow is
                // observable via getEntityUpdateFailureCount().
                long failures = entityUpdateFailureCount.incrementAndGet();
                stuckEntities.add(entity.id());
                entityUpdateFailures.failed(e, " for entity " + entity.id(),
                                            " (lifetime entity-update failures=" + failures + ")");
                log.debug("Failed to update entity {} (lifetime entity-update failures={})", entity.id(), failures);
            }
        }
    }
}
