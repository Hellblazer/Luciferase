/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.config.SimulationMetrics;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.entity.StringEntityIDGenerator;
import com.hellblazer.luciferase.simulation.ghost.DuplicateDetectionConfig;
import com.hellblazer.luciferase.simulation.ghost.DuplicateEntityDetector;
import com.hellblazer.luciferase.simulation.ghost.MigrationLog;
import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Main simulation orchestrator for multi-bubble tetrahedral environment.
 * <p>
 * <b>Orchestrator Pattern</b>: This class follows the orchestrator pattern,
 * delegating all business logic to specialized component managers. It maintains
 * NO business logic itself - only coordination and lifecycle management.
 * <p>
 * <b>Component Architecture</b>:
 * <ul>
 *   <li>{@link BubbleGridOrchestrator} - Grid and spatial index management</li>
 *   <li>{@link SimulationExecutionEngine} - Tick loop and scheduling</li>
 *   <li>{@link EntityPopulationManager} - Entity creation and distribution</li>
 *   <li>{@link EntityPhysicsManager} - Physics and velocity updates</li>
 *   <li>{@link SimulationQueryService} - Read-only query operations</li>
 *   <li>{@link TetrahedralMigration} - Entity migration (Phase 5D)</li>
 *   <li>{@link DuplicateEntityDetector} - Duplicate detection (Phase 5E)</li>
 * </ul>
 * <p>
 * <b>Tick Loop Coordination (60fps)</b>:
 * <ol>
 *   <li>Physics updates via {@link EntityPhysicsManager}</li>
 *   <li>Migration detection via {@link TetrahedralMigration}</li>
 *   <li>Ghost synchronization via {@link TetreeGhostSyncAdapter}</li>
 *   <li>Duplicate reconciliation via {@link DuplicateEntityDetector}</li>
 *   <li>Metrics recording via {@link SimulationMetrics}</li>
 * </ol>
 * <p>
 * <b>Refactoring History</b>: Decomposed from 558 LOC god class to orchestrator
 * facade (Sprint B B1, January 2026). Original mixed 7-10 responsibilities; now
 * delegates to 7 focused components following Single Responsibility Principle.
 *
 * @author hal.hildebrand
 * @see EnhancedBubble Reference implementation of orchestrator pattern
 */
public class MultiBubbleSimulation implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MultiBubbleSimulation.class);

    /**
     * Default tick interval: 60fps (16.67ms).
     */
    public static final long DEFAULT_TICK_INTERVAL_MS = 16;

    // Phase 5D: Migration manager
    private final TetrahedralMigration migration;
    private final MigrationLog migrationLog;

    // Phase 5E: Duplicate entity detection
    private final DuplicateEntityDetector duplicateDetector;
    private final DuplicateDetectionConfig duplicateConfig;

    // Component managers
    private final BubbleGridOrchestrator gridOrchestrator;
    private final SimulationExecutionEngine executionEngine;
    private volatile boolean failed = false;
    /** Orders start() against the failure branch of a scheduled tick, so a restart is not marked failed by the dead task. */
    private final Object lifecycleLock = new Object();
    private final EntityPopulationManager populationManager;
    private final EntityPhysicsManager physicsManager;
    private final SimulationQueryService queryService;

    // Metrics
    private final SimulationMetrics metrics;

    /** Held by a tick across migration, ghost sync and duplicate reconciliation, and by the snapshot queries. */
    private final Object snapshotLock = new Object();

    /**
     * Create a multi-bubble tetrahedral simulation.
     *
     * @param bubbleCount   Number of bubbles to create
     * @param maxLevel      Maximum tree level for bubble distribution (0-21)
     * @param entityCount   Number of entities to spawn
     * @param worldBounds   World coordinate bounds
     * @param behavior      Entity movement behavior
     * @throws IllegalArgumentException if parameters are invalid
     */
    public MultiBubbleSimulation(
        int bubbleCount,
        byte maxLevel,
        int entityCount,
        WorldBounds worldBounds,
        EntityBehavior behavior
    ) {
        if (bubbleCount <= 0) {
            throw new IllegalArgumentException("Bubble count must be positive, got: " + bubbleCount);
        }
        if (maxLevel < 0 || maxLevel > 21) {
            throw new IllegalArgumentException("Max level must be 0-21, got: " + maxLevel);
        }
        if (entityCount <= 0) {
            throw new IllegalArgumentException("Entity count must be positive, got: " + entityCount);
        }

        Objects.requireNonNull(worldBounds, "WorldBounds cannot be null");
        Objects.requireNonNull(behavior, "EntityBehavior cannot be null");

        // Create bubble grid
        var bubbleGrid = new TetreeBubbleGrid(maxLevel);

        // Create spatial index for entity tracking
        var spatialIndex = new Tetree<StringEntityID, EntityDistribution.EntitySpec>(new StringEntityIDGenerator(), 100, maxLevel);

        // Phase 5C: Initialize ghost sync adapter
        var neighborFinder = new TetreeNeighborFinder(spatialIndex);
        var ghostSyncAdapter = new TetreeGhostSyncAdapter(bubbleGrid, neighborFinder);

        // Initialize grid orchestrator
        this.gridOrchestrator = new BubbleGridOrchestrator(bubbleGrid, spatialIndex, ghostSyncAdapter, maxLevel);

        // Metrics and execution engine
        this.executionEngine = new SimulationExecutionEngine();
        this.metrics = new SimulationMetrics();

        // Initialize distribution manager
        var distribution = new EntityDistribution(bubbleGrid, spatialIndex);

        // Initialize population manager
        this.populationManager = new EntityPopulationManager(distribution, entityCount, worldBounds);

        // Initialize physics manager
        this.physicsManager = new EntityPhysicsManager(behavior, worldBounds);

        // Wire physics manager into ghost sync adapter so outbound ghosts carry real velocity
        // enabling dead-reckoning (Luciferase-chmxx Finding 1).
        ghostSyncAdapter.setPhysicsManager(this.physicsManager);

        // Initialize query service
        this.queryService = new SimulationQueryService(bubbleGrid, ghostSyncAdapter, populationManager, metrics);

        // Setup simulation: create bubbles and distribute entities
        initializeSimulation(bubbleCount, entityCount, worldBounds);

        // Phase 5D: Initialize migration log and manager
        this.migrationLog = new MigrationLog();
        this.migration = new TetrahedralMigration(bubbleGrid, spatialIndex);

        // Phase 5E: Initialize duplicate detection
        this.duplicateConfig = DuplicateDetectionConfig.defaultConfig();
        this.duplicateDetector = new DuplicateEntityDetector(bubbleGrid, migrationLog, duplicateConfig);

        // The failures these components log and swallow are counted in the simulation's metrics
        this.migration.setSimulationMetrics(metrics);
        this.duplicateDetector.setSimulationMetrics(metrics);
        ghostSyncAdapter.setMetrics(metrics);
    }

    /**
     * Set the clock for deterministic testing.
     *
     * @param clock Clock instance to use
     */
    public void setClock(Clock clock) {
        this.executionEngine.setClock(clock);
        this.gridOrchestrator.getGhostSyncAdapter().setClock(clock);
    }

    /**
     * Initialize simulation: create bubbles, spawn entities, distribute spatially.
     *
     * @param bubbleCount Number of bubbles to create
     * @param entityCount Number of entities to spawn
     */
    private void initializeSimulation(int bubbleCount, int entityCount, WorldBounds worldBounds) {
        // Step 1: Create bubbles as a single-level spatial partition tiling the world domain (RDR-015
        // Option B). This replaces the legacy mixed-level distribution whose L0 root catch-all + nested
        // keys made the migration path dead: entities confined to the world corner never escaped their
        // (astronomically larger) bubble bounds, so no migration candidate was ever produced.
        gridOrchestrator.createPartition(bubbleCount, worldBounds, DEFAULT_TICK_INTERVAL_MS);

        // Step 2: Generate entity positions
        var entities = populationManager.populateEntities(entityCount);

        // Step 3: Distribute entities to bubbles spatially
        populationManager.getDistribution().distribute(entities);

        // Step 4: Initialize velocities
        initializeVelocities(entities);

        // The ghost sync adapter was built before these bubbles existed (the orchestrator and the query service take
        // it at construction); it registers them on the first processBoundaryEntities, and any bubble made later the
        // same way (Luciferase-pq144).
    }

    /**
     * Initialize velocities for all entities based on behavior.
     *
     * @param entities List of entities to initialize
     */
    private void initializeVelocities(List<EntityDistribution.EntitySpec> entities) {
        physicsManager.initializeVelocities(entities);
    }

    /**
     * Start the simulation tick loop.
     *
     * @throws IllegalStateException if already running
     */
    public void start() {
        synchronized (lifecycleLock) {
            if (executionEngine.isRunning()) {
                throw new IllegalStateException("Simulation is already running");
            }
            failed = false;
            executionEngine.start(this::scheduledTick);
        }
    }

    /**
     * Whether an Error ended the scheduled task: the simulation then stopped itself ({@link #isRunning()} is false)
     * and stays in this state until the next {@link #start()}, which clears it. The grid simulation reports the
     * same terminal state through its own {@code isFailed()}.
     */
    public boolean isFailed() {
        return failed;
    }

    /**
     * The scheduler's entry to a tick. {@link #tick()} catches every Exception; a Throwable that gets out of it
     * (an Error) would end the scheduled task without a word, so it is counted and logged here, and an Error is
     * thrown again.
     */
    private void scheduledTick() {
        try {
            tick();
        } catch (Throwable t) {
            metrics.recordFailedTick();
            log.error("Tick {} ended the scheduled task: {}", executionEngine.getTickCount(), t.toString(), t);
            if (t instanceof Error error) {
                // The scheduler drops the task once an Error leaves it, so stop the engine (it is reentrant on the
                // tick thread): running goes false first, then failed, so nobody reads (running && failed).
                synchronized (lifecycleLock) {
                    executionEngine.stop();
                    failed = true;
                }
                throw error;
            }
        }
    }

    /**
     * Stop the simulation tick loop.
     */
    public void stop() {
        executionEngine.stop();
    }

    /**
     * Check if simulation is running.
     *
     * @return true if running, false otherwise
     */
    public boolean isRunning() {
        return executionEngine.isRunning();
    }

    /**
     * Get current tick count.
     *
     * @return Number of ticks executed
     */
    public long getTickCount() {
        return executionEngine.getTickCount();
    }

    /**
     * Get simulation metrics.
     *
     * @return SimulationMetrics instance
     */
    public SimulationMetrics getMetrics() {
        return queryService.getMetrics();
    }

    /**
     * Get migration metrics (Phase 5D).
     *
     * @return TetrahedralMigrationMetrics instance
     */
    public TetrahedralMigrationMetrics getMigrationMetrics() {
        return migration.getMetrics();
    }

    /**
     * Get duplicate detection metrics (Phase 5E).
     *
     * @return DuplicateEntityMetrics instance
     */
    public com.hellblazer.luciferase.simulation.ghost.DuplicateEntityMetrics getDuplicateDetectionMetrics() {
        return duplicateDetector.getMetrics();
    }

    /**
     * Execute one simulation tick: update entities, detect migrations, sync ghosts.
     * <p>
     * Package-private so deterministic tests can single-step the simulation (drive N ticks explicitly) instead
     * of {@code start()} + {@code Thread.sleep()}, which is non-deterministic (Luciferase-j6ybd). Uses a fixed
     * {@code DEFAULT_TICK_INTERVAL_MS} delta, so per-tick entity motion does not depend on wall-clock timing.
     */
    void tick() {
        var startTime = executionEngine.getClock().nanoTime();

        try {
            // Increment tick and bucket counters
            var currentTick = executionEngine.incrementTickCount();
            var bucket = executionEngine.incrementBucket();

            // Step 1: Update all bubbles (entity positions and velocities)
            for (var bubble : gridOrchestrator.getBubbleGrid().getAllBubbles()) {
                updateBubbleEntities(bubble, DEFAULT_TICK_INTERVAL_MS / 1000.0f);
            }

            // Steps 2 to 4 under snapshotLock, so a query from another thread (start() mode) sees the entities and
            // ghosts of one tick: not an entity in its new bubble next to its ghost from the old one, which the ghost
            // sync removes at the end of step 3. GridMultiBubbleSimulation does the same.
            synchronized (snapshotLock) {
                // Step 2: (Phase 5D) Detect and execute migrations
                migration.checkMigrations(currentTick);

                // Step 3: (Phase 5C) Synchronize ghosts across bubble boundaries
                gridOrchestrator.getGhostSyncAdapter().processBoundaryEntities(bucket);
                gridOrchestrator.getGhostSyncAdapter().onBucketComplete(bucket);

                // Step 4: (Phase 5E) Detect and reconcile duplicate entities
                if (duplicateConfig.enabled()) {
                    duplicateDetector.detectAndReconcile(gridOrchestrator.getBubbleGrid().getAllBubbles());
                }
            }

            // Step 5: Record metrics
            var elapsedNs = executionEngine.getClock().nanoTime() - startTime;
            var totalEntities = getAllEntities().size();
            metrics.recordTick(elapsedNs, totalEntities);

        } catch (Exception e) {
            // Log error but continue simulation; the failed-tick count is what a caller can read afterwards
            metrics.recordFailedTick();
            log.error("Error in tick {}: {}", executionEngine.getTickCount(), e.getMessage(), e);
        }
    }

    /** The ghost sync adapter, for tests in this package that check the ghost layer against the bubbles. */
    TetreeGhostSyncAdapter ghostSyncAdapter() {
        return gridOrchestrator.getGhostSyncAdapter();
    }

    /**
     * Update all entities in a bubble: compute velocities and update positions.
     *
     * @param bubble    Bubble to update
     * @param deltaTime Time step in seconds
     */
    private void updateBubbleEntities(EnhancedBubble bubble, float deltaTime) {
        physicsManager.updateBubbleEntities(bubble, deltaTime);
    }

    /**
     * Get all entities in the simulation (both real and ghosts).
     * <p>
     * Taken under the snapshot lock that a tick holds for its migration, ghost sync and duplicate reconcile, so the
     * list is one tick's state and lists an entity once per bubble. It must not be called from an
     * {@link com.hellblazer.luciferase.simulation.behavior.EntityBehavior}: a behaviour runs inside the tick's entity
     * update, before the lock is taken, and would see the entities half updated. Use the {@code Perception} the
     * behaviour is given.
     *
     * @return List of entity snapshots
     */
    public List<? extends SimulationQueryService.EntitySnapshot> getAllEntities() {
        synchronized (snapshotLock) {
            return queryService.getAllEntities();
        }
    }

    /**
     * Get real entities (exclude ghosts).
     * <p>
     * Until Phase 5C, all entities are real (no ghost distinction).
     *
     * @return List of real entity snapshots
     */
    public List<? extends SimulationQueryService.EntitySnapshot> getRealEntities() {
        synchronized (snapshotLock) {
            return queryService.getRealEntities();
        }
    }

    /**
     * Get count of ghost entities.
     * <p>
     * Phase 5C: Returns actual ghost count from ghost sync adapter.
     * <p>
     * Not read under the snapshot lock: while a tick runs this reflects the tick as far as it has got (the entities
     * updated, a migration or the ghost sync not yet done). {@link #getAllEntities()} and {@link #getRealEntities()}
     * are the queries that see a whole tick.
     *
     * @return Number of ghost entities
     */
    public int getGhostCount() {
        return queryService.getGhostCount();
    }

    /**
     * Get a specific bubble by its TetreeKey.
     * <p>
     * The bubble is live: its accessors (entity records, counts, positions) are not read under the snapshot lock, so
     * during a tick they show the tick as far as it has got. Read a whole tick through {@link #getAllEntities()}.
     *
     * @param key TetreeKey of bubble
     * @return EnhancedBubble instance
     * @throws NoSuchElementException if no bubble exists at key
     */
    public EnhancedBubble getBubble(TetreeKey<?> key) {
        return queryService.getBubble(key);
    }

    /**
     * Get all bubbles in the grid.
     * <p>
     * The bubbles are live, as for {@link #getBubble(TetreeKey)}: reading them while a tick runs can show a
     * migration half done (an entity in neither bubble or in both for a moment). Read a whole tick through
     * {@link #getAllEntities()}.
     *
     * @return Collection of all EnhancedBubbles
     */
    public Collection<EnhancedBubble> getAllBubbles() {
        return queryService.getAllBubbles();
    }

    /**
     * Close simulation and release resources.
     * Stops the execution engine then releases per-bubble resources (ghost coordinator
     * tick-listener deregistration + owned RealTimeController shutdown). Idempotent via
     * EnhancedBubble.close()'s own guard; one failure does not skip the remaining bubbles.
     */
    @Override
    public void close() {
        executionEngine.close();
        for (var bubble : getAllBubbles()) {
            try {
                bubble.close();
            } catch (Exception e) {
                log.warn("Failed to close bubble {}: {}", bubble.id(), e.getMessage(), e);
            }
        }
    }
}
