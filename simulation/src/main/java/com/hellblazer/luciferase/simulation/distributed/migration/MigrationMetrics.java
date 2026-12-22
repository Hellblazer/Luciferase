/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.distributed.migration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Performance metrics for cross-process entity migrations with percentile tracking (Luciferase-6k23).
 * <p>
 * Tracks:
 * - Success/failure counts
 * - Latency statistics (P50, P95, P99, mean, min, max)
 * - Duplicate rejection count
 * - Abort count
 * - Rollback failures (orphaned entities)
 * - Concurrent migration gauge
 * <p>
 * Thread-safe using atomic counters and synchronized percentile calculation.
 * <p>
 * **Recommended Prometheus/Grafana Alerts** (Luciferase-6k23):
 * <ul>
 *   <li><b>CRITICAL</b>: {@code migration_rollback_failures > 0} → Page oncall (data loss risk, orphaned entities)</li>
 *   <li><b>CRITICAL</b>: {@code migration_p99_latency_ms > 500} → Warning (performance degradation, timeout risk)</li>
 *   <li><b>WARNING</b>: {@code migration_p95_latency_ms > 250} → Warning (elevated latency)</li>
 *   <li><b>WARNING</b>: {@code migration_failure_rate > 0.01} → Warning (>1% failure rate, degraded service)</li>
 *   <li><b>WARNING</b>: {@code migration_concurrent > 100} → Warning (overload, capacity planning needed)</li>
 * </ul>
 * <p>
 * **Example Grafana Dashboard Queries**:
 * <pre>
 * # P99 latency (graph)
 * migration_p99_latency_ms
 *
 * # Failure rate (graph)
 * rate(migration_failures_total[5m]) / rate(migration_total[5m])
 *
 * # Concurrent migrations (gauge)
 * migration_concurrent
 *
 * # Rollback failures (counter, should always be 0)
 * migration_rollback_failures_total
 * </pre>
 * <p>
 * Example usage:
 * <pre>
 * var metrics = new MigrationMetrics();
 *
 * metrics.incrementConcurrent();
 * try {
 *     long startTime = clock.currentTimeMillis(); // inject a Clock (determinism mandate), not System.*
 *     // ... perform migration ...
 *     long latency = clock.currentTimeMillis() - startTime;
 *     metrics.recordSuccess(latency);  // Logs warning if latency > 500ms
 * } catch (Exception e) {
 *     metrics.recordFailure(e.getMessage());
 * } finally {
 *     metrics.decrementConcurrent();
 * }
 * </pre>
 *
 * @author hal.hildebrand
 */
public class MigrationMetrics {

    private static final Logger log = LoggerFactory.getLogger(MigrationMetrics.class);
    private static final long SLOW_MIGRATION_THRESHOLD_MS = 500;  // Luciferase-6k23: Alert threshold

    /**
     * Latency statistics tracker with percentile support (Luciferase-6k23).
     * <p>
     * Tracks count, sum, min, max, P50, P95, P99 for dashboarding and alerting.
     * <p>
     * **Alert Thresholds** (Prometheus/Grafana):
     * <ul>
     *   <li>P99 latency > 500ms → Warning (performance degradation)</li>
     *   <li>P95 latency > 250ms → Warning (elevated latency)</li>
     *   <li>max latency > 1000ms → Critical (timeout risk)</li>
     * </ul>
     * <p>
     * Uses fixed-size circular buffer (1000 samples) for percentile calculation.
     * Thread-safe via synchronized methods for percentile access.
     */
    public static class LatencyStats {
        private static final int HISTOGRAM_SIZE = 1000;  // Fixed-size circular buffer

        private final AtomicLong count = new AtomicLong(0);
        private final AtomicLong sum   = new AtomicLong(0);
        private final AtomicLong min   = new AtomicLong(Long.MAX_VALUE);
        private final AtomicLong max   = new AtomicLong(Long.MIN_VALUE);

        // Circular buffer for percentile calculation (Luciferase-6k23)
        private final long[] histogram = new long[HISTOGRAM_SIZE];
        private int histogramIndex = 0;
        // Luciferase-0frcy.110: number of histogram slots actually written, capped at HISTOGRAM_SIZE.
        // Guarded by synchronized(histogram). `getPercentile()` derives its sample count from `filled`
        // (not the unbounded `count`) so it never sorts uninitialized zero slots.
        private int filled = 0;

        public void record(long latencyMs) {
            // Update min
            var currentMin = min.get();
            while (latencyMs < currentMin && !min.compareAndSet(currentMin, latencyMs)) {
                currentMin = min.get();
            }

            // Update max
            var currentMax = max.get();
            while (latencyMs > currentMax && !max.compareAndSet(currentMax, latencyMs)) {
                currentMax = max.get();
            }

            // Luciferase-0frcy.110: publish the histogram slot and `filled` BEFORE the observable
            // `count`/`sum`, all within the same critical section. A reader that sees count > 0 is
            // therefore guaranteed to also see filled > 0 (the slot write and filled++ happened-before
            // the count increment, and `filled` is monotonic once non-zero), so getPercentile() can
            // never return 0 for a non-empty tracker. count/sum are incremented LAST so they are never
            // observable ahead of the sample that backs the percentile.
            synchronized (histogram) {
                histogram[histogramIndex] = latencyMs;
                histogramIndex = (histogramIndex + 1) % HISTOGRAM_SIZE;
                if (filled < HISTOGRAM_SIZE) {
                    filled++;
                }
                sum.addAndGet(latencyMs);
                count.incrementAndGet();
            }
        }

        public long count() {
            return count.get();
        }

        public double mean() {
            var c = count.get();
            return c > 0 ? (double) sum.get() / c : 0.0;
        }

        public long min() {
            var c = count.get();
            return c > 0 ? min.get() : 0;
        }

        public long max() {
            var c = count.get();
            return c > 0 ? max.get() : 0;
        }

        /**
         * Get P50 (median) latency in milliseconds (Luciferase-6k23).
         * <p>
         * **Alert Threshold**: P50 > 100ms → Warning (baseline degradation)
         *
         * @return P50 latency or 0 if no data
         */
        public long getP50Latency() {
            return getPercentile(0.50);
        }

        /**
         * Get P95 latency in milliseconds (Luciferase-6k23).
         * <p>
         * **Alert Threshold**: P95 > 250ms → Warning (elevated latency)
         *
         * @return P95 latency or 0 if no data
         */
        public long getP95Latency() {
            return getPercentile(0.95);
        }

        /**
         * Get P99 latency in milliseconds (Luciferase-6k23).
         * <p>
         * **Alert Threshold**: P99 > 500ms → Warning (performance degradation)
         *
         * @return P99 latency or 0 if no data
         */
        public long getP99Latency() {
            return getPercentile(0.99);
        }

        /**
         * Calculate percentile from histogram (Luciferase-6k23).
         *
         * @param percentile Percentile to calculate (0.0-1.0)
         * @return Latency at percentile or 0 if insufficient data
         */
        private long getPercentile(double percentile) {
            synchronized (histogram) {
                // Luciferase-0frcy.110: use `filled` (slots actually written under this lock), not
                // count.get(). count is incremented before the histogram write, so it can exceed the
                // number of populated slots and pull uninitialized zeros into the percentile sort.
                var sampleCount = filled;
                if (sampleCount == 0) return 0;

                // Copy and sort histogram (only populated portion)
                var sorted = new long[sampleCount];
                System.arraycopy(histogram, 0, sorted, 0, sampleCount);
                java.util.Arrays.sort(sorted);

                // Calculate percentile index
                var index = (int) Math.ceil(percentile * sampleCount) - 1;
                index = Math.max(0, Math.min(index, sampleCount - 1));

                return sorted[index];
            }
        }

        /**
         * Atomically consistent snapshot of count and percentiles (Luciferase-0frcy.110).
         * <p>
         * Taken under the same {@code histogram} monitor that {@link #record(long)} holds when it
         * publishes the slot, {@code filled}, and {@code count}, so the returned {@code count} and
         * percentiles always reflect the same set of samples. A lock-free reader that calls
         * {@link #count()} and {@link #getP99Latency()} separately can observe a torn pair
         * (count read after a percentile read on an empty tracker); callers needing a consistent
         * pair must use this method.
         */
        public LatencySnapshot snapshot() {
            synchronized (histogram) {
                return new LatencySnapshot(count.get(), getPercentile(0.50), getPercentile(0.95),
                                           getPercentile(0.99));
            }
        }
    }

    /** Atomically consistent latency snapshot (count + percentiles). */
    public record LatencySnapshot(long count, long p50, long p95, long p99) {}

    // Counters
    private final AtomicLong    successfulMigrations = new AtomicLong(0);
    private final AtomicLong    failedMigrations     = new AtomicLong(0);
    private final AtomicLong    duplicatesRejected   = new AtomicLong(0);
    private final AtomicLong    aborts               = new AtomicLong(0);
    private final AtomicLong    rollbackFailures     = new AtomicLong(0);
    private final AtomicLong    alreadyMigrating     = new AtomicLong(0);
    private final AtomicLong    outcomeUnknown       = new AtomicLong(0);
    private final AtomicInteger concurrentMigrations = new AtomicInteger(0);
    private final AtomicInteger recoveryEscalated    = new AtomicInteger(0);
    private final AtomicInteger recoveryInFlight     = new AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicBoolean recoveryPassFailed = new java.util.concurrent.atomic.AtomicBoolean();

    // Latency tracking
    private final LatencyStats prepareLatency = new LatencyStats();
    private final LatencyStats commitLatency  = new LatencyStats();
    private final LatencyStats totalLatency   = new LatencyStats();

    /**
     * Record a successful migration (Luciferase-6k23: with slow migration warning).
     *
     * @param latencyMs Total migration latency
     */
    public void recordSuccess(long latencyMs) {
        successfulMigrations.incrementAndGet();
        totalLatency.record(latencyMs);
        prepareLatency.record(latencyMs); // Record same latency (actual phase tracking done elsewhere)

        // Luciferase-6k23: Log slow migrations (P99 threshold)
        if (latencyMs > SLOW_MIGRATION_THRESHOLD_MS) {
            log.warn("Slow migration detected: {}ms (threshold: {}ms, P99: {}ms)",
                     latencyMs, SLOW_MIGRATION_THRESHOLD_MS, totalLatency.getP99Latency());
        }
    }

    /**
     * Record a failed migration.
     *
     * @param reason Failure reason
     */
    public void recordFailure(String reason) {
        failedMigrations.incrementAndGet();
    }

    /**
     * Record an aborted migration.
     *
     * @param reason Abort reason
     */
    public void recordAbort(String reason) {
        aborts.incrementAndGet();
    }

    /**
     * Record a duplicate token rejection.
     */
    public void recordDuplicateRejection() {
        duplicatesRejected.incrementAndGet();
    }

    /**
     * Increment concurrent migration gauge.
     */
    public void incrementConcurrent() {
        concurrentMigrations.incrementAndGet();
    }

    /**
     * Decrement concurrent migration gauge.
     */
    public void decrementConcurrent() {
        concurrentMigrations.decrementAndGet();
    }

    /**
     * Record a rollback failure (C3).
     * <p>
     * Called when abort/rollback fails to restore entity to source.
     * This is a critical error that requires manual intervention.
     */
    public void recordRollbackFailure() {
        rollbackFailures.incrementAndGet();
    }

    /**
     * Record an entity already being migrated.
     * <p>
     * Called when migration lock acquisition fails (C1).
     */
    public void recordAlreadyMigrating() {
        alreadyMigrating.incrementAndGet();
    }

    /**
     * Record a running migration the coordinator gave up on: its callers were told the outcome is unknown. It is not
     * a failure; the migration is counted again, as a success or a failure, when it ends.
     */
    public void recordOutcomeUnknown() {
        outcomeUnknown.incrementAndGet();
    }

    // Getters

    public long getOutcomeUnknownMigrations() {
        return outcomeUnknown.get();
    }

    public long getSuccessfulMigrations() {
        return successfulMigrations.get();
    }

    public long getFailedMigrations() {
        return failedMigrations.get();
    }

    public long getDuplicatesRejected() {
        return duplicatesRejected.get();
    }

    public long getAborts() {
        return aborts.get();
    }

    public int getConcurrentMigrations() {
        return concurrentMigrations.get();
    }

    public long getRollbackFailures() {
        return rollbackFailures.get();
    }

    /** Set by the maintenance pass: how many WAL transactions recovery could not settle on its last pass. */
    public void setRecoveryEscalated(int count) {
        recoveryEscalated.set(count);
    }

    /**
     * The number of distinct WAL transactions the last completed recovery pass looked at and left open or recorded
     * as needing an operator. A migration that was running at the pass is not counted here
     * ({@link #getRecoveryInFlight()}); a pass that failed does not change it ({@link #isRecoveryPassFailed()}).
     */
    public int getRecoveryEscalated() {
        return recoveryEscalated.get();
    }

    /** Set by the maintenance pass: how many transactions the last pass skipped because a migration of the entity was running. */
    public void setRecoveryInFlight(int count) {
        recoveryInFlight.set(count);
    }

    /** The number of transactions the last completed recovery pass skipped because their entity was migrating. */
    public int getRecoveryInFlight() {
        return recoveryInFlight.get();
    }

    /** Set by the maintenance pass: true when the last pass threw (the WAL could not be read), false when it completed. */
    public void setRecoveryPassFailed(boolean failed) {
        recoveryPassFailed.set(failed);
    }

    /**
     * True when the last recovery pass did not complete, so {@link #getRecoveryEscalated()} is the figure of the last
     * pass that did and says nothing about the transactions the failed pass could not read.
     */
    public boolean isRecoveryPassFailed() {
        return recoveryPassFailed.get();
    }

    public long getAlreadyMigrating() {
        return alreadyMigrating.get();
    }

    public LatencyStats getPrepareLatency() {
        return prepareLatency;
    }

    public LatencyStats getCommitLatency() {
        return commitLatency;
    }

    public LatencyStats getTotalLatency() {
        return totalLatency;
    }

    @Override
    public String toString() {
        return String.format(
            "MigrationMetrics{success=%d, failed=%d, duplicates=%d, aborts=%d, rollbackFailures=%d, alreadyMigrating=%d, outcomeUnknown=%d, concurrent=%d, avgLatency=%.2fms, p50=%dms, p95=%dms, p99=%dms}",
            successfulMigrations.get(), failedMigrations.get(), duplicatesRejected.get(), aborts.get(),
            rollbackFailures.get(), alreadyMigrating.get(), outcomeUnknown.get(), concurrentMigrations.get(), totalLatency.mean(),
            totalLatency.getP50Latency(), totalLatency.getP95Latency(), totalLatency.getP99Latency());
    }
}
