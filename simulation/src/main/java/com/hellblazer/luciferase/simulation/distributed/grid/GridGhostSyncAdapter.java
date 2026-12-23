/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.distributed.grid;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostEntityHalo;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.EntityPhysicsManager;
import com.hellblazer.luciferase.simulation.bubble.ExternalBubbleTracker;
import com.hellblazer.luciferase.simulation.config.SimulationMetrics;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.ghost.GhostBoundarySync;
import com.hellblazer.luciferase.simulation.ghost.GhostLayerHealth;
import com.hellblazer.luciferase.simulation.ghost.SimulationGhostEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adapter connecting GhostBoundarySync to grid topology.
 * <p>
 * Integration Layer:
 * - Creates GhostBoundarySync instance for each bubble
 * - Configures ExternalBubbleTracker and GhostLayerHealth per bubble
 * - Wires ghostSender callback to in-memory channels (grid bubbles)
 * - Handles bucket-based ghost synchronization
 * <p>
 * Ghost Sync Flow:
 * 1. detectBoundaryEntities() - find entities near boundaries
 * 2. addGhost() - add ghost to GhostBoundarySync for neighbor
 * 3. onBucketComplete() - batch send ghosts to neighbors
 * 4. receiveGhosts() - receive ghost batch from neighbor
 *
 * @author hal.hildebrand
 */
public class GridGhostSyncAdapter {

    private static final Logger log = LoggerFactory.getLogger(GridGhostSyncAdapter.class);

    private final GridConfiguration gridConfig;
    private final BubbleGrid<EnhancedBubble> bubbleGrid;
    private final GridBoundaryDetector boundaryDetector;

    /**
     * Optional physics manager for entity velocity lookup (Luciferase-chmxx).
     * When non-null, real entity velocity is included in ghosts enabling dead-reckoning.
     * When null, ghosts carry zero velocity (dead-reckoning inactive for this adapter).
     */
    private volatile EntityPhysicsManager physicsManager = null;

    /** Stamps the outbound ghosts; the simulation that owns this adapter passes its own. */
    private volatile Clock clock = Clock.system();

    /** Where a dropped ghost batch is counted; null until a simulation sets it. */
    private volatile SimulationMetrics metrics = null;

    // Per-bubble ghost sync infrastructure
    private final Map<UUID, GhostBoundarySync<StringEntityID, Object>> ghostSyncByBubble;
    private final Map<UUID, ExternalBubbleTracker> trackerByBubble;
    private final Map<UUID, GhostLayerHealth> healthByBubble;

    // Ghost storage: bubbleId -> (entityId -> SimulationGhostEntity)
    private final Map<UUID, Map<String, SimulationGhostEntity<StringEntityID, Object>>> ghostsByBubble;

    /**
     * Inject an EntityPhysicsManager for real entity velocity lookup (Luciferase-chmxx).
     * <p>
     * When set, ghosts produced by this adapter carry real velocity enabling dead-reckoning.
     * Without this, ghosts carry zero velocity.
     *
     * @param physicsManager the physics manager to use for velocity lookup (may be null to disable)
     */
    public void setPhysicsManager(EntityPhysicsManager physicsManager) {
        this.physicsManager = physicsManager;
    }

    /**
     * Set the clock that stamps outbound ghosts.
     *
     * @param clock the time source; must not be null
     */
    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
    }

    /**
     * Count ghost batches that cannot be delivered (the destination bubble has no ghost store) in {@code metrics}.
     *
     * @param metrics the counters to use; null stops counting
     */
    public void setMetrics(SimulationMetrics metrics) {
        this.metrics = metrics;
    }

    /**
     * Create a ghost sync adapter for the grid.
     *
     * @param gridConfig Grid configuration
     * @param bubbleGrid Bubble grid topology
     */
    public GridGhostSyncAdapter(GridConfiguration gridConfig, BubbleGrid<EnhancedBubble> bubbleGrid) {
        this.gridConfig = gridConfig;
        this.bubbleGrid = bubbleGrid;
        this.boundaryDetector = new GridBoundaryDetector(gridConfig);

        this.ghostSyncByBubble = new ConcurrentHashMap<>();
        this.trackerByBubble = new ConcurrentHashMap<>();
        this.healthByBubble = new ConcurrentHashMap<>();
        this.ghostsByBubble = new ConcurrentHashMap<>();

        // Initialize ghost sync for all bubbles
        initializeGhostSync();

        log.info("GridGhostSyncAdapter initialized for {}x{} grid",
                 gridConfig.rows(), gridConfig.columns());
    }

    /**
     * Process boundary entities and create ghosts for neighbors.
     * <p>
     * Called during simulation tick to detect entities near boundaries
     * and add ghosts to GhostBoundarySync for neighbor bubbles.
     *
     * @param currentBucket Current bucket number (simulation time)
     */
    public void processBoundaryEntities(long currentBucket) {
        for (int row = 0; row < gridConfig.rows(); row++) {
            for (int col = 0; col < gridConfig.columns(); col++) {
                var coord = new BubbleCoordinate(row, col);
                var bubble = bubbleGrid.getBubble(coord);

                processBubbleBoundaryEntities(bubble, coord, currentBucket);
            }
        }
    }

    /**
     * Complete bucket processing and send ghost batches.
     * <p>
     * Called at end of simulation bucket to trigger ghost transmission.
     *
     * @param bucket Bucket that just completed
     */
    public void onBucketComplete(long bucket) {
        for (var entry : ghostSyncByBubble.entrySet()) {
            var bubbleId = entry.getKey();
            var ghostSync = entry.getValue();

            ghostSync.onBucketComplete(bucket);
        }

        // A bubble holds no ghost of an entity it owns, then clean up expired ghosts (TTL enforcement)
        dropGhostsOfOwnEntities();
        expireStaleGhosts(bucket);

        log.debug("Ghost sync bucket {} complete", bucket);
    }

    /**
     * Remove from each bubble the ghosts of entities that bubble now owns.
     * <p>
     * A ghost is a copy of an entity owned by another bubble. When an entity migrates into a bubble that held a ghost
     * of it, that ghost outlived the migration (the sender kept its entry and re-sent it; nothing removed it before
     * its TTL ran out), so for up to the TTL the bubble listed the entity as real and as a ghost of itself at an older
     * position. Run after the sends of the bucket, so a re-sent ghost is dropped in the bucket it arrives.
     */
    private void dropGhostsOfOwnEntities() {
        for (int row = 0; row < gridConfig.rows(); row++) {
            for (int col = 0; col < gridConfig.columns(); col++) {
                var bubble = bubbleGrid.getBubble(new BubbleCoordinate(row, col));
                var ghosts = bubble == null ? null : ghostsByBubble.get(bubble.id());
                if (ghosts != null && !ghosts.isEmpty()) {
                    ghosts.keySet().removeIf(bubble::hasEntity);
                }
            }
        }
    }

    /**
     * Remove expired ghosts from storage.
     * <p>
     * Ghosts expire after GHOST_TTL_BUCKETS (5 buckets = 500ms @ 100ms/bucket).
     *
     * @param currentBucket Current bucket number
     */
    private void expireStaleGhosts(long currentBucket) {
        long expirationBucket = currentBucket - GhostBoundarySync.GHOST_TTL_BUCKETS;

        // Use <= so a ghost created at bucket B is removed once currentBucket reaches
        // B + GHOST_TTL_BUCKETS, giving exactly GHOST_TTL_BUCKETS of lifetime. The prior
        // strict-< predicate delayed removal one extra bucket (TTL+1) — Luciferase-0frcy.96.
        for (var ghostMap : ghostsByBubble.values()) {
            ghostMap.entrySet().removeIf(entry ->
                entry.getValue().bucket() <= expirationBucket
            );
        }
    }

    /**
     * Get total ghost count across all bubbles.
     *
     * @return Sum of ghosts in all bubbles
     */
    public int getTotalGhostCount() {
        return ghostsByBubble.values().stream()
            .mapToInt(Map::size)
            .sum();
    }

    /**
     * Get ghosts for a specific bubble (for visualization/testing).
     *
     * @param bubbleId Bubble UUID
     * @return List of ghost entities in this bubble
     */
    public List<SimulationGhostEntity<StringEntityID, Object>> getGhostsForBubble(UUID bubbleId) {
        var ghosts = ghostsByBubble.get(bubbleId);
        if (ghosts == null) {
            return List.of();
        }
        return new ArrayList<>(ghosts.values());
    }

    /**
     * Get GhostLayerHealth for a bubble (for monitoring).
     *
     * @param bubbleId Bubble UUID
     * @return GhostLayerHealth instance or null
     */
    public GhostLayerHealth getHealth(UUID bubbleId) {
        return healthByBubble.get(bubbleId);
    }

    /**
     * Get ExternalBubbleTracker for a bubble (for monitoring).
     *
     * @param bubbleId Bubble UUID
     * @return ExternalBubbleTracker instance or null
     */
    public ExternalBubbleTracker getTracker(UUID bubbleId) {
        return trackerByBubble.get(bubbleId);
    }

    // ========== Private Methods ==========

    private void initializeGhostSync() {
        for (int row = 0; row < gridConfig.rows(); row++) {
            for (int col = 0; col < gridConfig.columns(); col++) {
                var coord = new BubbleCoordinate(row, col);
                var bubble = bubbleGrid.getBubble(coord);

                if (bubble == null) {
                    continue;
                }

                var bubbleId = bubble.id();

                // Create infrastructure for this bubble
                var tracker = new ExternalBubbleTracker();
                var health = new GhostLayerHealth();

                // Set expected neighbors based on grid topology
                var expectedNeighbors = coord.expectedNeighborCount(gridConfig.rows(), gridConfig.columns());
                health.setExpectedNeighbors(expectedNeighbors);

                // Create ghost sender callback (in-memory channel to neighbor bubble)
                var ghostSender = createGhostSender(bubbleId);

                var ghostSync = new GhostBoundarySync<StringEntityID, Object>(tracker, health, ghostSender);

                // Store instances
                ghostSyncByBubble.put(bubbleId, ghostSync);
                trackerByBubble.put(bubbleId, tracker);
                healthByBubble.put(bubbleId, health);
                ghostsByBubble.put(bubbleId, new ConcurrentHashMap<>());

                log.debug("Initialized ghost sync for bubble {} at {}", bubbleId, coord);
            }
        }
    }

    private void processBubbleBoundaryEntities(EnhancedBubble bubble, BubbleCoordinate coord, long currentBucket) {
        var bubbleId = bubble.id();
        var ghostSync = ghostSyncByBubble.get(bubbleId);

        if (ghostSync == null) {
            return;
        }

        // Stop sending what this bubble no longer holds: an entity that migrated out (or was removed) would otherwise
        // be re-sent from the old entry, at its old bucket and position, until the TTL ran out
        ghostSync.removeEntitiesIf(id -> !bubble.hasEntity(id.toString()));

        // Snapshot physics manager (volatile read; consistent for this call)
        var pm = this.physicsManager;

        // Check all entities in this bubble
        for (var entityRecord : bubble.getAllEntityRecords()) {
            var position = entityRecord.position();

            // Detect which neighbors need ghosts
            var neighborsNeedingGhosts = boundaryDetector.getNeighborsNeedingGhosts(position, coord);

            if (neighborsNeedingGhosts.isEmpty()) {
                continue;  // Entity not near any boundary
            }

            // Create ghost entity
            var entityId = new StringEntityID(entityRecord.id());
            var ghostEntity = new GhostEntityHalo<>(
                entityId,
                entityRecord.content(),
                position,
                null,  // EntityBounds not used in simulation
                bubbleId.toString(),
                clock
            );

            // Resolve velocity: use physics manager if available, else zero (Luciferase-chmxx)
            Vector3f velocity;
            if (pm != null) {
                var v = pm.getVelocity(entityRecord.id());
                velocity = v != null ? v : new Vector3f(0f, 0f, 0f);
            } else {
                velocity = new Vector3f(0f, 0f, 0f);
            }

            // Add ghost for each neighbor
            for (var neighborCoord : neighborsNeedingGhosts) {
                var neighborBubble = bubbleGrid.getBubble(neighborCoord);
                if (neighborBubble != null) {
                    ghostSync.addGhost(ghostEntity, bubbleId, neighborBubble.id(), currentBucket, velocity);
                }
            }
        }
    }

    private java.util.function.BiConsumer<UUID, List<SimulationGhostEntity<StringEntityID, Object>>> createGhostSender(UUID sourceBubbleId) {
        return (neighborId, ghosts) -> {
            if (!receiveGhosts(neighborId, ghosts)) {
                log.warn("Neighbor {} not found for ghost sync from {}", neighborId, sourceBubbleId);
                return;
            }
            log.debug("Sent {} ghosts from {} to {}", ghosts.size(), sourceBubbleId, neighborId);
        };
    }

    /**
     * Store a batch of ghosts in a bubble's ghost store. Of two ghosts of one entity the one of the later bucket
     * stays, whichever arrives last: after a migration the old home's re-send (an older bucket) and the new home's
     * ghost (the current one) can both reach a third bubble, and the order they arrive in is the order of unrelated
     * maps.
     * <p>
     * On equal buckets the later arrival replaces the earlier. That is either the same sender's heartbeat of an
     * unchanged ghost, which carries the same content, or two senders that both hold the entity (the duplicate state);
     * the second lasts until the duplicate is reconciled, one tick.
     *
     * @return false if the bubble has no ghost store (the batch is dropped and counted as a send failure)
     */
    // Package-private so the arrival order can be tested directly
    boolean receiveGhosts(UUID bubbleId, List<SimulationGhostEntity<StringEntityID, Object>> ghosts) {
        var store = ghostsByBubble.get(bubbleId);
        if (store == null) {
            var counters = metrics;
            if (counters != null) {
                counters.recordGhostSendFailure();
            }
            return false;
        }
        for (var ghost : ghosts) {
            store.merge(ghost.entityId().toString(), ghost,
                        (held, arriving) -> arriving.bucket() >= held.bucket() ? arriving : held);
        }
        return true;
    }

    /** The ghost sync of a bubble, for tests that check what it still tracks. */
    GhostBoundarySync<StringEntityID, Object> ghostSync(UUID bubbleId) {
        return ghostSyncByBubble.get(bubbleId);
    }
}
