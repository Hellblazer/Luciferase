/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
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

package com.hellblazer.luciferase.lucien.balancing.fault;

import com.hellblazer.luciferase.common.concurrent.PeriodicTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.hellblazer.luciferase.common.time.Clock;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Default implementation of FailureDetector.
 *
 * <p>Uses a ScheduledExecutorService to periodically check partition health
 * based on heartbeat timeout thresholds. Reports failures to FaultHandler when
 * timeouts are exceeded.
 *
 * <p><b>Thread-Safe</b>: Uses ConcurrentHashMap for partition state and
 * ScheduledExecutorService for background monitoring.
 */
public class DefaultFailureDetector implements FailureDetector, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DefaultFailureDetector.class);

    private final FailureDetectionConfig config;
    private final FaultHandler faultHandler;
    private volatile Clock clock = Clock.system();

    // Epoch-millis of the last heartbeat per partition (Luciferase-d2nxe: was Instant under java.time.Clock).
    private final Map<UUID, Long> lastHeartbeat = new ConcurrentHashMap<>();
    private final Map<UUID, PartitionStatus> detectorState = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile ScheduledExecutorService executor;
    /** The partitions the last check could not tell the handler about, for its ERROR line: empty if none. */
    private volatile String failedPartitions = "";

    /**
     * Create a FailureDetector with given configuration and fault handler.
     *
     * @param config failure detection configuration
     * @param faultHandler handler to report failures to
     */
    public DefaultFailureDetector(FailureDetectionConfig config, FaultHandler faultHandler) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.faultHandler = Objects.requireNonNull(faultHandler, "faultHandler must not be null");
    }

    @Override
    public void start() {
        if (running.compareAndSet(false, true)) {
            executor = new ScheduledThreadPoolExecutor(1, r -> {
                var thread = new Thread(r, "FailureDetector-HealthCheck");
                thread.setDaemon(true);
                return thread;
            });

            // Schedule periodic health checks
            executor.scheduleAtFixedRate(
                new PeriodicTask("Partition health check", log, () -> clock.currentTimeMillis(), this::checkHealth,
                                 () -> failedPartitions, () -> false),
                config.checkIntervalMs(),
                config.checkIntervalMs(),
                TimeUnit.MILLISECONDS
            );

            log.info("FailureDetector started with config: {}", config);
        }
    }

    @Override
    public void stop() {
        if (running.compareAndSet(true, false)) {
            if (executor != null) {
                executor.shutdown();
                try {
                    if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                        executor.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    executor.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }

            lastHeartbeat.clear();
            detectorState.clear();
            log.info("FailureDetector stopped");
        }
    }

    /**
     * Implements {@link AutoCloseable}: delegates to {@link #stop()}.
     *
     * <p>Enables try-with-resources usage, ensuring the background executor is shut down
     * even if the caller forgets to call stop() explicitly (Luciferase-7wzml.109).
     * Safe to call multiple times: stop() is idempotent via the AtomicBoolean guard.
     */
    @Override
    public void close() {
        stop();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public void registerPartition(UUID partitionId) {
        Objects.requireNonNull(partitionId, "partitionId must not be null");

        if (!isRunning()) {
            throw new IllegalStateException("FailureDetector is not running");
        }

        lastHeartbeat.put(partitionId, clock.currentTimeMillis());
        detectorState.put(partitionId, PartitionStatus.HEALTHY);
        log.debug("Registered partition {} for monitoring", partitionId);
    }

    @Override
    public void unregisterPartition(UUID partitionId) {
        Objects.requireNonNull(partitionId, "partitionId must not be null");

        lastHeartbeat.remove(partitionId);
        detectorState.remove(partitionId);
        log.debug("Unregistered partition {} from monitoring", partitionId);
    }

    @Override
    public void recordHeartbeat(UUID partitionId) {
        Objects.requireNonNull(partitionId, "partitionId must not be null");

        lastHeartbeat.put(partitionId, clock.currentTimeMillis());
        log.trace("Recorded heartbeat for partition {}", partitionId);
    }

    @Override
    public FailureDetectionConfig getConfig() {
        return config;
    }

    @Override
    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Internal method: Perform health check on all registered partitions.
     *
     * <p>Called periodically by the executor. Checks if any partitions have
     * exceeded timeout thresholds and reports failures to the FaultHandler.
     *
     * <p>A handler that throws keeps no other partition from being told. The partition it threw for is told again at
     * the next check, whatever its state then is, and this method throws once every partition has had its turn: the
     * first failure, with the others suppressed in it.
     *
     * <p>Package-visible for testing purposes.
     */
    void checkHealth() {
        failedPartitions = "";
        var now = clock.currentTimeMillis();
        IllegalStateException failed = null;
        var failedIds = new ArrayList<String>();

        for (var partitionId : new HashSet<>(lastHeartbeat.keySet())) {
            var lastHb = lastHeartbeat.get(partitionId);
            if (lastHb == null) {
                continue;
            }

            var timeSinceHeartbeat = now - lastHb;  // elapsed millis
            var currentState = detectorState.get(partitionId);

            try {
                transition(partitionId, currentState, timeSinceHeartbeat);
            } catch (RuntimeException e) {
                var state = detectorState.remove(partitionId);    // unknown again, so the next check tells the handler
                failedIds.add(partitionId.toString());
                var failure = new IllegalStateException(
                    "The fault handler threw when told that partition " + partitionId + " is " + state, e);
                if (failed == null) {
                    failed = failure;
                } else {
                    failed.addSuppressed(failure);
                }
            }
        }
        if (failed != null) {
            Collections.sort(failedIds);      // the same partitions read the same, whatever order they were told in
            failedPartitions = " for partition " + String.join(", ", failedIds);
            throw failed;
        }
    }

    /** Record the state {@code partitionId}'s silence puts it in, and tell the handler if it has changed. */
    private void transition(UUID partitionId, PartitionStatus currentState, long timeSinceHeartbeat) {
        // Transition based on timeouts
        if (timeSinceHeartbeat > config.failureTimeout().toMillis()) {
            // Exceeded failure timeout — drive handler directly to FAILED in one call
            if (currentState != PartitionStatus.FAILED) {
                detectorState.put(partitionId, PartitionStatus.FAILED);
                faultHandler.reportPartitionFailed(partitionId);
                log.warn("Partition {} marked FAILED (timeout: {}ms)",
                        partitionId, timeSinceHeartbeat);
            }
        } else if (timeSinceHeartbeat > config.suspectTimeout().toMillis()) {
            // Exceeded suspect timeout — report without fabricating a node UUID
            if (currentState != PartitionStatus.SUSPECTED &&
                currentState != PartitionStatus.FAILED) {
                detectorState.put(partitionId, PartitionStatus.SUSPECTED);
                faultHandler.reportHeartbeatFailure(partitionId);
                log.warn("Partition {} marked SUSPECTED (timeout: {}ms)",
                        partitionId, timeSinceHeartbeat);
            }
        } else {
            // Within timeout - mark as healthy
            if (currentState != PartitionStatus.HEALTHY) {
                detectorState.put(partitionId, PartitionStatus.HEALTHY);
                faultHandler.markHealthy(partitionId);
                log.debug("Partition {} marked HEALTHY", partitionId);
            }
        }
    }
}
