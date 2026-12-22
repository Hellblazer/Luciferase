/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.config;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Metrics for simulation observability.
 * <p>
 * Thread-safe counters for monitoring simulation performance.
 *
 * @author hal.hildebrand
 */
public class SimulationMetrics {

    private final LongAdder totalTicks = new LongAdder();
    private final LongAdder totalFrameTimeNs = new LongAdder();
    private final LongAdder totalEntitiesProcessed = new LongAdder();
    private final AtomicLong maxFrameTimeNs = new AtomicLong(0);
    private final LongAdder failedTicks = new LongAdder();
    private final LongAdder migrationFailures = new LongAdder();
    private final LongAdder migrationRollbackFailures = new LongAdder();
    private final LongAdder duplicateReconcileFailures = new LongAdder();
    private final LongAdder ghostSendFailures = new LongAdder();

    private volatile long lastFrameTimeNs = 0;
    private volatile int lastEntityCount = 0;

    /**
     * Record a completed tick.
     *
     * @param frameTimeNs Time taken for the tick in nanoseconds
     * @param entityCount Number of entities processed
     */
    public void recordTick(long frameTimeNs, int entityCount) {
        totalTicks.increment();
        totalFrameTimeNs.add(frameTimeNs);
        totalEntitiesProcessed.add(entityCount);
        lastFrameTimeNs = frameTimeNs;
        lastEntityCount = entityCount;

        // Track max frame time (thread-safe atomic update)
        maxFrameTimeNs.updateAndGet(current -> Math.max(current, frameTimeNs));
    }

    /**
     * Record a tick that threw. The simulation logs the error and carries on with the next tick, so this count is
     * the only trace of the failure a caller can read.
     */
    public void recordFailedTick() {
        failedTicks.increment();
    }

    /**
     * Get the number of ticks that threw (see {@link #recordFailedTick()}). Such a tick is not counted by
     * {@link #getTotalTicks()}.
     */
    public long getFailedTicks() {
        return failedTicks.sum();
    }

    /**
     * Record a migration that ended on an exception (a take from the source that threw, or a failure while locking
     * or moving). The migration code logs it and returns, so the tick carries on; this count is the trace a caller can
     * read.
     */
    public void recordMigrationFailure() {
        migrationFailures.increment();
    }

    /** Get the number of migrations that ended on an exception. */
    public long getMigrationFailures() {
        return migrationFailures.sum();
    }

    /**
     * Record a migration whose rollback failed: the entity then sits in both bubbles until duplicate reconciliation
     * removes one copy.
     */
    public void recordMigrationRollbackFailure() {
        migrationRollbackFailures.increment();
    }

    /** Get the number of migrations whose rollback failed. */
    public long getMigrationRollbackFailures() {
        return migrationRollbackFailures.sum();
    }

    /** Record a duplicate copy that reconciliation could not remove (the removal threw, or the bubble was gone). */
    public void recordDuplicateReconcileFailure() {
        duplicateReconcileFailures.increment();
    }

    /** Get the number of duplicate copies that reconciliation could not remove. */
    public long getDuplicateReconcileFailures() {
        return duplicateReconcileFailures.sum();
    }

    /** Record a ghost batch dropped because its destination bubble has no ghost store. */
    public void recordGhostSendFailure() {
        ghostSendFailures.increment();
    }

    /** Get the number of ghost batches dropped because the destination bubble was unknown. */
    public long getGhostSendFailures() {
        return ghostSendFailures.sum();
    }

    /**
     * Get total number of ticks executed.
     */
    public long getTotalTicks() {
        return totalTicks.sum();
    }

    /**
     * Get average frame time in milliseconds.
     */
    public double getAverageFrameTimeMs() {
        long ticks = totalTicks.sum();
        if (ticks == 0) return 0;
        return totalFrameTimeNs.sum() / (double) ticks / 1_000_000.0;
    }

    /**
     * Get maximum frame time in milliseconds.
     */
    public double getMaxFrameTimeMs() {
        return maxFrameTimeNs.get() / 1_000_000.0;
    }

    /**
     * Get last frame time in milliseconds.
     */
    public double getLastFrameTimeMs() {
        return lastFrameTimeNs / 1_000_000.0;
    }

    /**
     * Get last entity count.
     */
    public int getLastEntityCount() {
        return lastEntityCount;
    }

    /**
     * Get total entities processed across all ticks.
     */
    public long getTotalEntitiesProcessed() {
        return totalEntitiesProcessed.sum();
    }

    /**
     * Get average entities per tick.
     */
    public double getAverageEntitiesPerTick() {
        long ticks = totalTicks.sum();
        if (ticks == 0) return 0;
        return totalEntitiesProcessed.sum() / (double) ticks;
    }

    /**
     * Get current ticks per second based on average frame time.
     */
    public double getTicksPerSecond() {
        double avgMs = getAverageFrameTimeMs();
        if (avgMs <= 0) return 0;
        return 1000.0 / avgMs;
    }

    /**
     * Reset all metrics.
     */
    public void reset() {
        totalTicks.reset();
        failedTicks.reset();
        migrationFailures.reset();
        migrationRollbackFailures.reset();
        duplicateReconcileFailures.reset();
        ghostSendFailures.reset();
        totalFrameTimeNs.reset();
        totalEntitiesProcessed.reset();
        maxFrameTimeNs.set(0);
        lastFrameTimeNs = 0;
        lastEntityCount = 0;
    }

    @Override
    public String toString() {
        return String.format(
            "SimulationMetrics{ticks=%d, avgFrame=%.2fms, maxFrame=%.2fms, avgEntities=%.1f, tps=%.1f}",
            getTotalTicks(), getAverageFrameTimeMs(), getMaxFrameTimeMs(),
            getAverageEntitiesPerTick(), getTicksPerSecond()
        );
    }
}
