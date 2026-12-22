/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.distributed.grid;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.MutationLocks;
import com.hellblazer.luciferase.simulation.config.SimulationMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Multi-directional entity migration for grid-based simulations.
 * <p>
 * Handles 8-direction migration (N, S, E, W, NE, NW, SE, SW) with:
 * - Two-phase commit (PREPARE/COMMIT)
 * - Hysteresis (2.0f distance past boundary before migration)
 * - Cooldown (30 ticks between migrations)
 * - Rollback on failure
 * - Take-then-put under both bubbles' mutation locks; the whole record moves, a failure puts it back
 * - A record that cannot be put back is declared lost: logged in full, dropped from the velocity map and the
 *   cooldowns, and returned in {@link PassResult#lostEntities()}
 * <p>
 * Diagonal tie-breaking rule:
 * - When entity crosses 2 boundaries simultaneously (e.g., both X and Y exceeded)
 * - Migrate to bubble with largest boundary overshoot: max(|Δx|, |Δy|)
 * - If |Δx| = |Δy|: Prefer X-axis (deterministic)
 * <p>
 * Based on TwoBubbleSimulation migration protocol.
 *
 * @author hal.hildebrand
 */
public class MultiDirectionalMigration {

    private static final Logger log = LoggerFactory.getLogger(MultiDirectionalMigration.class);

    /**
     * Hysteresis distance: entity must be this far past boundary to migrate.
     * Prevents oscillation at boundaries.
     */
    public static final float HYSTERESIS_DISTANCE = 2.0f;

    /**
     * Cooldown period: ticks to wait before allowing another migration.
     * Prevents thrashing.
     */
    public static final long MIGRATION_COOLDOWN_TICKS = 30;

    private final GridConfiguration gridConfig;
    private final BubbleGrid<EnhancedBubble> bubbleGrid;
    private final Map<String, javax.vecmath.Vector3f> velocities;
    private final MigrationRouter router;
    private final MigrationMetrics metrics;

    // Entity ID -> tick when cooldown expires
    private final Map<String, Long> migrationCooldowns = new ConcurrentHashMap<>();
    // Entities no bubble holds any more: a record that neither the target nor the source would take
    private final java.util.Set<String> lostEntities = ConcurrentHashMap.newKeySet();
    /** Where a swallowed failure is counted; null until a simulation sets it. */
    private volatile SimulationMetrics failureCounters = null;

    public MultiDirectionalMigration(
        GridConfiguration gridConfig,
        BubbleGrid<EnhancedBubble> bubbleGrid,
        Map<String, javax.vecmath.Vector3f> velocities
    ) {
        this.gridConfig = gridConfig;
        this.bubbleGrid = bubbleGrid;
        this.velocities = velocities;
        this.router = new MigrationRouter(gridConfig);
        this.metrics = new MigrationMetrics();
    }

    /**
     * Count the failures this class catches and logs in {@code counters}: a migration that ends on an exception
     * ({@code migrationFailures}, once per such migration) and each failed step of putting a record back
     * ({@code migrationRollbackFailures}: the restore into the source, the take out of the target, the put into the
     * source, the removal of a lost entity's velocity entry). A migration refused without an exception (the source
     * no longer holds the entity, a stale intent) is in {@link MigrationMetrics} and in the {@link PassResult}, and
     * is not counted here.
     *
     * @param counters the counters to use; null stops counting
     */
    public void setSimulationMetrics(SimulationMetrics counters) {
        this.failureCounters = counters;
    }

    private void countMigrationFailure() {
        var counters = failureCounters;
        if (counters != null) {
            counters.recordMigrationFailure();
        }
    }

    private void countRollbackFailure() {
        var counters = failureCounters;
        if (counters != null) {
            counters.recordMigrationRollbackFailure();
        }
    }

    /**
     * Check all bubbles for entities that need migration.
     * <p>
     * Two-phase protocol:
     * 1. PREPARE: Identify candidates, validate safety
     * 2. COMMIT: Execute migrations atomically with rollback
     *
     * @param currentTick Current simulation tick
     * @return how many entities moved, how many moves failed, and the ids of the entities that were lost: removed
     *         from the source, refused by the target, and then refused by the source too (a double fault). A lost
     *         entity is in no bubble and has no velocity or cooldown entry; the ids are also kept in
     *         {@link #getLostEntities()}
     */
    public PassResult checkMigrations(long currentTick) {
        // Phase 1: PREPARE - identify migration candidates for all bubbles
        var allIntents = new ArrayList<MigrationIntent>();

        for (int row = 0; row < gridConfig.rows(); row++) {
            for (int col = 0; col < gridConfig.columns(); col++) {
                var coord = new BubbleCoordinate(row, col);
                var bubble = bubbleGrid.getBubble(coord);

                // Snapshot entities atomically
                var snapshot = List.copyOf(bubble.getAllEntityRecords());

                for (var entity : snapshot) {
                    var direction = shouldMigrate(entity, coord, currentTick);
                    if (direction != null) {
                        var intent = prepareMigration(entity, coord, direction, currentTick);
                        if (intent != null) {
                            allIntents.add(intent);
                        }
                    }
                }
            }
        }

        // Phase 2: COMMIT - execute migrations with rollback on failure
        int migrated = 0;
        int failed = 0;
        var lost = new ArrayList<String>();
        for (var intent : allIntents) {
            var result = commitMigration(intent, currentTick);
            if (result.success()) {
                migrated++;
            } else {
                failed++;
                log.warn("Migration failed: {}", result.message());
            }
            if (result.lost()) {
                lost.add(result.entityId());
            }
        }

        // Update active cooldown count for metrics
        metrics.updateActiveCooldowns(migrationCooldowns.size());
        return new PassResult(migrated, failed, List.copyOf(lost));
    }

    /**
     * The ids of the entities this migration has lost over its lifetime (see {@link #checkMigrations}).
     *
     * @return a copy of the ids
     */
    public List<String> getLostEntities() {
        return List.copyOf(lostEntities);
    }

    /**
     * Get migration metrics.
     *
     * @return Current metrics
     */
    public MigrationMetrics getMetrics() {
        return metrics;
    }

    /**
     * Check if entity should migrate based on hysteresis and cooldown.
     *
     * @param entity Entity to check
     * @param sourceCoord Source bubble coordinate
     * @param currentTick Current simulation tick
     * @return Migration direction if entity should migrate, null otherwise
     */
    private MigrationDirection shouldMigrate(
        EnhancedBubble.EntityRecord entity,
        BubbleCoordinate sourceCoord,
        long currentTick
    ) {
        // Check cooldown first (cheaper check)
        if (isInCooldown(entity.id(), currentTick)) {
            return null;
        }

        // Use router to detect migration direction with hysteresis
        return router.detectMigrationDirection(sourceCoord, entity.position(), HYSTERESIS_DISTANCE);
    }

    /**
     * Check if entity is in migration cooldown.
     *
     * @param entityId Entity ID to check
     * @param currentTick Current simulation tick
     * @return true if entity cannot migrate yet
     */
    private boolean isInCooldown(String entityId, long currentTick) {
        var cooldownExpires = migrationCooldowns.get(entityId);
        if (cooldownExpires == null) {
            return false;
        }

        if (currentTick >= cooldownExpires) {
            // Cooldown expired - remove from map
            migrationCooldowns.remove(entityId);
            return false;
        }

        return true;
    }

    /**
     * PREPARE phase: Validate migration and create intent.
     *
     * @param entity Entity to migrate
     * @param sourceCoord Source bubble coordinate
     * @param direction Target direction
     * @param currentTick Current simulation tick
     * @return MigrationIntent if valid, null if migration should not proceed
     */
    private MigrationIntent prepareMigration(
        EnhancedBubble.EntityRecord entity,
        BubbleCoordinate sourceCoord,
        MigrationDirection direction,
        long currentTick
    ) {
        String entityId = entity.id();

        // Validate target coordinate is in bounds (router already checked, but be defensive)
        var targetCoord = direction.apply(sourceCoord);
        if (!gridConfig.isValid(targetCoord)) {
            log.trace("Prepare failed: target {} out of bounds", targetCoord);
            return null;
        }

        var sourceBubble = bubbleGrid.getBubble(sourceCoord);
        var targetBubble = bubbleGrid.getBubble(targetCoord);

        // Validate entity exists in source bubble
        if (!sourceBubble.getEntities().contains(entityId)) {
            log.trace("Prepare failed: entity {} not in source bubble {}", entityId, sourceCoord);
            return null;
        }

        // Validate entity NOT in target bubble (prevents duplicates)
        if (targetBubble.getEntities().contains(entityId)) {
            log.warn("Prepare failed: entity {} already in target bubble {}", entityId, targetCoord);
            return null;
        }

        // Get velocity
        var velocity = velocities.get(entityId);

        return new MigrationIntent(
            entityId,
            new Point3f(entity.position()),  // Copy position
            entity.content(),
            entity.addedBucket(),
            new javax.vecmath.Vector3f(entity.velocity()),
            entity.type(),
            entity.sensingRadius(),
            velocity != null ? new javax.vecmath.Vector3f(velocity) : null,
            sourceCoord,
            targetCoord,
            direction,
            currentTick
        );
    }

    /**
     * COMMIT phase: Execute migration atomically with rollback on failure.
     * <p>
     * ATOMICITY GUARANTEE: both bubbles are locked for the whole move, and the record is held by this method
     * between the take and the put, so a failure puts it back.
     * <p>
     * Order of operations for atomicity:
     * <ol>
     *   <li>Take the whole record out of the source ({@code takeRecord}), under both bubbles' locks</li>
     *   <li>Put that record into the target ({@code putRecord}); velocity, type, sensing radius and added time move</li>
     *   <li>Update the velocity map, metrics and cooldown</li>
     * </ol>
     * <p>
     * Rollback scenarios: a refused put puts the record back into the source; a later failure takes the record out
     * of the target and puts it back into the source. The source's record is whole either way.
     * <p>
     * A record that cannot be put back anywhere (the target refused it and so did the source, or the rollback took
     * it out of the target and the source refused it) is declared lost, see {@link #declareLost}.
     *
     * @param intent Migration intent from prepare phase
     * @param currentTick Current simulation tick
     * @return MigrationResult indicating success or failure
     */
    private MigrationResult commitMigration(MigrationIntent intent, long currentTick) {
        String entityId = intent.entityId();

        var sourceBubble = bubbleGrid.getBubble(intent.sourceCoord());
        var targetBubble = bubbleGrid.getBubble(intent.targetCoord());

        // Hold both bubbles' mutation locks (UUID order, deadlock-free) for the whole take-then-put
        // commit so it is atomic w.r.t. concurrent migration/merge/split writers on the same pair
        // (Luciferase-n7io1). Rollback (below) also runs under the locks.
        try (var ignored = MutationLocks.lock(sourceBubble, targetBubble)) {
            // Re-validate under the lock: the prepare phase checked source/target membership WITHOUT a
            // lock, so a concurrent migration may have moved the entity out of source in between. Adding
            // to target now would inject an entity the source no longer owns — duplication. Bail if the
            // source no longer holds it (n7io1 / stale-intent guard).
            if (!sourceBubble.getEntities().contains(entityId)) {
                metrics.recordFailure();
                return MigrationResult.failure(
                    entityId, intent.direction(),
                    "Source no longer holds entity at commit (concurrent migration); intent stale");
            }
            // Step 1: take the whole record out of the source. It is the live record, so a velocity, type, sensing
            // radius or added time that changed since prepare moves with it (Luciferase-zzhsv).
            EnhancedBubble.EntityRecord taken;
            try {
                taken = sourceBubble.takeRecord(entityId);
            } catch (Exception e) {
                countMigrationFailure();
                metrics.recordFailure();
                return MigrationResult.failure(entityId, intent.direction(), "Failed to take from source: " + e.getMessage());
            }
            if (taken == null) {
                metrics.recordFailure();
                return MigrationResult.failure(entityId, intent.direction(), "Source no longer holds entity at commit");
            }
            var arriving = taken.withMotion(new Point3f(intent.position()), taken.velocity());

            try {
                // Step 2: put it into the target (target now owns the entity). The target refuses an id it holds.
                targetBubble.putRecord(arriving);
            } catch (Exception e) {
                // Put failed: the entity goes back to the source whole
                countMigrationFailure();
                var restored = restoreToSource(sourceBubble, taken, e);
                metrics.recordFailure();
                var failure = MigrationResult.failure(
                    entityId,
                    intent.direction(),
                    "Failed to add to target: " + e.getMessage()
                );
                if (!restored) {
                    declareLost(taken, "the target refused it and the source would not take it back: " + e);
                    return failure.asLost();
                }
                return failure;
            }

            try {
                // Step 3: the simulation's velocity entry follows the entity
                if (intent.velocity() != null) {
                    velocities.put(entityId, intent.velocity());
                }

                // Step 4: Update metrics and cooldown
                metrics.recordMigration(intent.direction());
                migrationCooldowns.put(entityId, currentTick + MIGRATION_COOLDOWN_TICKS);

                log.debug("Migrated {} from {} to {} ({})",
                          entityId, intent.sourceCoord(), intent.targetCoord(), intent.direction());
                return MigrationResult.success(entityId, intent.direction());

            } catch (Exception e) {
                // Rollback: take the record back out of the target and put it back into the source
                countMigrationFailure();
                var lostRecord = rollbackMigration(intent, taken, e);
                metrics.recordFailure();
                var failure = MigrationResult.failure(
                    entityId,
                    intent.direction(),
                    "Rollback after failure: " + e.getMessage()
                );
                return lostRecord ? failure.asLost() : failure;
            }
        }
    }

    /** @return true when the source took the record back */
    private boolean restoreToSource(EnhancedBubble sourceBubble, EnhancedBubble.EntityRecord taken, Exception cause) {
        try {
            sourceBubble.putRecord(taken);
            return true;
        } catch (Exception restoreError) {
            log.error("Restore to source failed for {}: original error={}, restore error={}", taken.id(),
                      cause.getMessage(), restoreError.getMessage());
            countRollbackFailure();
            return false;
        }
    }

    /**
     * Rollback a failed migration: take the record back out of the target and put it back into the source whole.
     * Called when the migration fails after the target took the record.
     * <p>
     * If the take from the target throws, the record is still in the target and nothing is lost (the move stands
     * in the bubbles, though it is reported as failed). If the take succeeded and the source refuses the record,
     * no bubble holds it.
     *
     * @param intent Original migration intent
     * @param taken  The record as the source held it
     * @param cause  Exception that caused the failure
     * @return true when the record is in no bubble (it was declared lost)
     */
    private boolean rollbackMigration(MigrationIntent intent, EnhancedBubble.EntityRecord taken, Exception cause) {
        var sourceBubble = bubbleGrid.getBubble(intent.sourceCoord());
        var targetBubble = bubbleGrid.getBubble(intent.targetCoord());

        EnhancedBubble.EntityRecord back;
        try {
            back = targetBubble.takeRecord(taken.id());
        } catch (Exception rollbackError) {
            log.error("Rollback failed for {}: it could not be taken out of the target and stays there; "
                      + "original error={}, rollback error={}", taken.id(), cause.getMessage(),
                      rollbackError.getMessage());
            countRollbackFailure();
            return false;
        }
        // The record as the target holds it (it may have been changed since); the source's copy if the target lost it
        var toPut = back != null ? back : taken;
        try {
            sourceBubble.putRecord(toPut);
            log.warn("Rolled back migration of {} from {} to {}: {}",
                     taken.id(), intent.sourceCoord(), intent.targetCoord(), cause.getMessage());
            return false;
        } catch (Exception rollbackError) {
            log.error("Rollback failed for {}: original error={}, rollback error={}",
                      taken.id(), cause.getMessage(), rollbackError.getMessage());
            countRollbackFailure();
            declareLost(toPut, "the rollback took it out of the target and the source would not take it back: "
                               + rollbackError);
            return true;
        }
    }

    /**
     * No bubble holds this record and none will take it: log it in full at error so it can be restored by hand,
     * drop the entity's entries from the velocity map and the cooldowns so the books agree with the bubbles, and
     * remember the id for {@link #getLostEntities()} and the {@link PassResult}.
     */
    void declareLost(EnhancedBubble.EntityRecord record, String why) {  // package-private: a test seeds a cooldown entry
        log.error("Entity {} declared LOST: {}; record={}", record.id(), why, record);
        try {
            velocities.remove(record.id());
        } catch (RuntimeException e) {
            log.error("Could not drop the velocity entry of lost entity {}: {}", record.id(), e.getMessage(), e);
            countRollbackFailure();
        }
        migrationCooldowns.remove(record.id());
        lostEntities.add(record.id());
    }

    // ========== Records ==========

    /**
     * Migration intent created during PREPARE phase.
     *
     * @param entityId Entity ID
     * @param position Entity position (copied)
     * @param content Entity content
     * @param addedBucket Time the entity was first added, kept across the move
     * @param recordVelocity Velocity stored in the entity's record (copied), kept across the move
     * @param type Entity type, kept across the move
     * @param sensingRadius Sensing radius, kept across the move
     * @param velocity Entity velocity from the simulation's velocity map (copied), null when it has none
     * @param sourceCoord Source bubble coordinate
     * @param targetCoord Target bubble coordinate
     * @param direction Migration direction
     * @param timestamp Tick when intent was created
     */
    private record MigrationIntent(
        String entityId,
        Point3f position,
        Object content,
        long addedBucket,
        javax.vecmath.Vector3f recordVelocity,
        com.hellblazer.luciferase.simulation.entity.EntityType type,
        float sensingRadius,
        javax.vecmath.Vector3f velocity,
        BubbleCoordinate sourceCoord,
        BubbleCoordinate targetCoord,
        MigrationDirection direction,
        long timestamp
    ) {}

    /**
     * Result of a migration attempt.
     *
     * @param entityId Entity ID
     * @param direction Migration direction
     * @param success True if migration succeeded
     * @param message Error message if failed
     * @param lost True when the entity is in no bubble after a failed move
     */
    private record MigrationResult(
        String entityId,
        MigrationDirection direction,
        boolean success,
        String message,
        boolean lost
    ) {
        static MigrationResult success(String entityId, MigrationDirection direction) {
            return new MigrationResult(entityId, direction, true, "", false);
        }

        static MigrationResult failure(String entityId, MigrationDirection direction, String message) {
            return new MigrationResult(entityId, direction, false, message, false);
        }

        MigrationResult asLost() {
            return new MigrationResult(entityId, direction, success, message, true);
        }
    }

    /**
     * What one {@link #checkMigrations} pass did.
     *
     * @param migrated     entities moved
     * @param failed       moves that failed
     * @param lostEntities ids of entities no bubble holds after a failed move whose rollback also failed
     */
    public record PassResult(int migrated, int failed, List<String> lostEntities) {
    }
}
