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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import com.hellblazer.luciferase.common.time.Clock;

/**
 * Default FaultHandler implementation with Clock injection.
 *
 * <p>Takes reports of barrier timeouts, ghost sync failures and heartbeat failures, and moves a
 * partition's status through HEALTHY → SUSPECTED → FAILED states.
 *
 * <p><b>Status Transition Logic</b>:
 * <ul>
 *   <li>HEALTHY → SUSPECTED: after 2 barrier timeouts, or 2 ghost sync failures, counted since the
 *       partition was last made healthy; or after heartbeat failures of a majority of its known nodes
 *       ({@link #reportHeartbeatFailure(UUID, UUID)}). A heartbeat failure of a partition with no known
 *       node, or one that names no node, counts as a barrier timeout does</li>
 *   <li>SUSPECTED → FAILED: after failureConfirmationMs elapses, but only when a caller invokes
 *       {@link #checkTimeouts()}; nothing in main code schedules it (see {@link #startMonitoring()}).
 *       {@link #reportPartitionFailed} and a recovery reported failed fail a partition too</li>
 * </ul>
 *
 * <p><b>Clock Injection</b>: Uses the common-module {@link Clock} type, enabling deterministic testing.
 * In tests, inject a TestClock (Luciferase-d2nxe).
 *
 * <p><b>Thread-Safe</b>: Uses ConcurrentHashMap and CopyOnWriteArrayList
 * for concurrent access. An event is queued while the partition's lock is held and delivered after the lock is released,
 * so the events of one partition arrive one at a time, in the order of its transitions, and a listener may call back
 * into this handler. A call can return before its event is delivered, when another thread is already delivering for
 * that partition.
 *
 * @author hal.hildebrand
 */
public class DefaultFaultHandler implements FaultHandler {

    private static final Logger log = LoggerFactory.getLogger(DefaultFaultHandler.class);

    private static final int CONSECUTIVE_TIMEOUT_THRESHOLD = 2;

    private final FaultConfiguration config;
    private final PartitionTopology topology;
    private final Map<UUID, PartitionHealthState> healthStates;
    private final Map<UUID, PartitionRecovery> recoveryStrategies;
    private final List<Consumer<PartitionChangeEvent>> listeners;
    private volatile Clock clock;
    private volatile boolean monitoring;

    /**
     * Internal partition health state with metrics tracking.
     */
    private static class PartitionHealthState {
        volatile PartitionStatus status;
        volatile int consecutiveTimeouts;
        volatile int consecutiveSyncFailures;
        volatile long suspectedAt;
        volatile long lastSeenAt;
        volatile long detectionStartTime;

        // Metrics tracking
        volatile long lastDetectionLatencyMs;
        volatile long lastRecoveryLatencyMs;
        volatile int failureCount;
        volatile int recoveryAttempts;
        volatile int successfulRecoveries;
        volatile int failedRecoveries;

        final PartitionEventDelivery events = new PartitionEventDelivery();
        int recoveriesRunning; // recoveries started and not yet reported, under this object's monitor

        // Node-level heartbeat tracking
        final Map<UUID, Long> nodeLastHeartbeat = new ConcurrentHashMap<>();
        final Set<UUID> failedNodes = ConcurrentHashMap.newKeySet();

        PartitionHealthState(long currentTime) {
            this.status = PartitionStatus.HEALTHY;
            this.consecutiveTimeouts = 0;
            this.consecutiveSyncFailures = 0;
            this.suspectedAt = 0;
            this.lastSeenAt = currentTime;
            this.detectionStartTime = 0;
            this.lastDetectionLatencyMs = 0;
            this.lastRecoveryLatencyMs = 0;
            this.failureCount = 0;
            this.recoveryAttempts = 0;
            this.successfulRecoveries = 0;
            this.failedRecoveries = 0;
        }

        FaultMetrics toMetrics() {
            return new FaultMetrics(
                lastDetectionLatencyMs,
                lastRecoveryLatencyMs,
                failureCount,
                recoveryAttempts,
                successfulRecoveries,
                failedRecoveries
            );
        }

        /** Nodes this handler knows of that are reported failed; one it does not know of counts for nothing. */
        int failedNodeCount() {
            return (int) failedNodes.stream().filter(nodeLastHeartbeat::containsKey).count();
        }

        int healthyNodeCount() {
            return nodeLastHeartbeat.size() - failedNodeCount();
        }

        int totalNodeCount() {
            return nodeLastHeartbeat.size();
        }
    }

    /**
     * Create a default fault handler.
     *
     * @param config fault detection configuration
     * @param topology partition topology for UUID/rank mapping
     * @throws NullPointerException if config or topology is null
     */
    public DefaultFaultHandler(FaultConfiguration config, PartitionTopology topology) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.topology = Objects.requireNonNull(topology, "topology must not be null");
        this.healthStates = new ConcurrentHashMap<>();
        this.recoveryStrategies = new ConcurrentHashMap<>();
        this.listeners = new CopyOnWriteArrayList<>();
        this.clock = Clock.system();
        this.monitoring = false;
    }

    /**
     * Set clock for deterministic testing (Luciferase-d2nxe: single {@link Clock} type across balancing/fault,
     * replacing the prior reflection duck-typing on {@code Object}).
     *
     * @param clock the clock to use
     */
    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public void start() {
        startMonitoring();
    }

    @Override
    public void stop() {
        stopMonitoring();
    }

    @Override
    public boolean isRunning() {
        return monitoring;
    }

    /**
     * Start monitoring (Phase 4.2 convenience method).
     * <p>
     * This only sets the monitoring flag and initializes health state for the registered
     * partitions. It starts no timer or thread. SUSPECTED&rarr;FAILED transitions happen only
     * when a caller invokes {@link #checkTimeouts()}, and nothing in main code schedules that
     * call (see {@code NodeBootstrap.assembleFaultTolerance} in the simulation module and
     * {@link SimpleFaultHandler}, which escalates per report instead). A deployment that wants
     * timeout-driven failure detection from this handler must supply its own periodic poller.
     */
    public void startMonitoring() {
        monitoring = true;

        // Initialize health state for all registered partitions
        long now = now();
        for (var rank : topology.activeRanks()) {
            topology.partitionFor(rank).ifPresent(uuid -> {
                healthStates.putIfAbsent(uuid, new PartitionHealthState(now));
            });
        }

        log.info("Started monitoring {} partitions", healthStates.size());
    }

    /**
     * Stop monitoring (Phase 4.2 convenience method). Drops every subscription.
     */
    public void stopMonitoring() {
        monitoring = false;
        listeners.clear();
        log.info("Stopped monitoring");
    }

    @Override
    public PartitionStatus checkHealth(UUID partitionId) {
        var state = healthStates.get(partitionId);
        return state != null ? state.status : null;
    }

    @Override
    public void reportBarrierTimeout(UUID partitionId) {
        reportBarrierTimeoutInternal(partitionId);
    }

    /**
     * Report barrier timeout by partition rank (convenience method for Phase 4.2).
     *
     * @param partitionRank 0-based partition rank
     */
    public void reportBarrierTimeout(int partitionRank) {
        var partitionId = topology.partitionFor(partitionRank)
            .orElseThrow(() -> new IllegalArgumentException("Unknown partition rank: " + partitionRank));

        reportBarrierTimeoutInternal(partitionId);
    }

    private void reportBarrierTimeoutInternal(UUID partitionId) {
        var state = healthStates.computeIfAbsent(partitionId, uuid -> new PartitionHealthState(now()));

        synchronized (state) {
            state.consecutiveTimeouts++;
            state.lastSeenAt = now();

            var rank = topology.rankFor(partitionId).orElse(-1);
            log.debug("Partition {} (rank {}) timeout count: {}", partitionId, rank, state.consecutiveTimeouts);

            // Transition HEALTHY → SUSPECTED after threshold
            if (state.status == PartitionStatus.HEALTHY &&
                state.consecutiveTimeouts >= CONSECUTIVE_TIMEOUT_THRESHOLD) {

                state.status = PartitionStatus.SUSPECTED;
                state.suspectedAt = now();

                log.warn("Partition {} (rank {}) marked SUSPECTED after {} consecutive timeouts",
                    partitionId, rank, state.consecutiveTimeouts);

                var event = new PartitionChangeEvent(
                    partitionId,
                    PartitionStatus.HEALTHY,
                    PartitionStatus.SUSPECTED,
                    now(),
                    "Consecutive barrier timeouts exceeded threshold"
                );
                queue(state, event);
            }
        }
        deliver(state);
    }

    /**
     * Check for partitions that should transition SUSPECTED → FAILED.
     *
     * <p>Called periodically or manually in tests after TestClock.advance().
     * Public for cross-module testing and external schedulers.
     */
    public void checkTimeouts() {
        if (!monitoring) {
            return;
        }

        long now = now();

        for (var entry : healthStates.entrySet()) {
            var partitionId = entry.getKey();
            var state = entry.getValue();

            synchronized (state) {
                // Transition SUSPECTED → FAILED after failureConfirmationMs
                if (state.status == PartitionStatus.SUSPECTED) {
                    long timeSinceSuspected = now - state.suspectedAt;

                    if (timeSinceSuspected >= config.failureConfirmationMs()) {
                        state.status = PartitionStatus.FAILED;

                        log.error("Partition {} marked FAILED after {}ms",
                            partitionId, timeSinceSuspected);

                        var event = new PartitionChangeEvent(
                            partitionId,
                            PartitionStatus.SUSPECTED,
                            PartitionStatus.FAILED,
                            now,
                            "Failure confirmation timeout expired"
                        );
                        queue(state, event);
                    }
                }
            }
            deliver(state);
        }
    }

    /**
     * Subscribe to partition change events (Phase 4.2 version).
     */
    public void subscribe(Consumer<PartitionChangeEvent> listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        listeners.add(listener);
    }

    /**
     * Unsubscribe from partition change events (Phase 4.2 version).
     */
    public void unsubscribe(Consumer<PartitionChangeEvent> listener) {
        listeners.remove(listener);
    }

    // ===== Interface methods (not used in Phase 4.2, but required by interface) =====

    @Override
    public PartitionView getPartitionView(UUID partitionId) {
        var state = healthStates.get(partitionId);
        if (state == null) {
            return null;
        }

        synchronized (state) {
            return new PartitionViewSnapshot(
                partitionId,
                state.status,
                state.lastSeenAt,
                state.totalNodeCount(),
                state.healthyNodeCount(),
                state.toMetrics()
            );
        }
    }

    /**
     * Immutable snapshot of partition health state.
     */
    private record PartitionViewSnapshot(
        UUID partitionId,
        PartitionStatus status,
        long lastSeenMs,
        int nodeCount,
        int healthyNodes,
        FaultMetrics metrics
    ) implements PartitionView {}

    @Override
    public Subscription subscribeToChanges(Consumer<PartitionChangeEvent> consumer) {
        subscribe(consumer);
        return () -> unsubscribe(consumer);
    }

    @Override
    public void markHealthy(UUID partitionId) {
        var registered = new boolean[1];
        var state = healthStates.computeIfAbsent(partitionId, uuid -> {
            registered[0] = true;
            return new PartitionHealthState(now());
        });
        synchronized (state) {
            var previous = restore(state);
            if (registered[0] || previous != PartitionStatus.HEALTHY) {
                queue(state, new PartitionChangeEvent(partitionId, previous, PartitionStatus.HEALTHY, now(),
                                                         registered[0] ? "Partition registered as healthy"
                                                                       : "Partition marked healthy"));
            }
        }
        deliver(state);
    }

    /** Make a partition healthy, with no failures counted against it; the caller holds its lock. */
    private PartitionStatus restore(PartitionHealthState state) {
        var previous = state.status;
        state.status = PartitionStatus.HEALTHY;
        state.consecutiveTimeouts = 0;
        state.consecutiveSyncFailures = 0;
        state.failedNodes.clear();
        state.lastSeenAt = now();
        return previous;
    }

    @Override
    public void reportSyncFailure(UUID partitionId) {
        var state = healthStates.computeIfAbsent(partitionId, uuid -> new PartitionHealthState(now()));

        synchronized (state) {
            state.consecutiveSyncFailures++;
            state.lastSeenAt = now();

            var rank = topology.rankFor(partitionId).orElse(-1);
            log.debug("Partition {} (rank {}) sync failure count: {}", partitionId, rank, state.consecutiveSyncFailures);

            // Transition HEALTHY → SUSPECTED after threshold (same as barrier timeout)
            if (state.status == PartitionStatus.HEALTHY &&
                state.consecutiveSyncFailures >= CONSECUTIVE_TIMEOUT_THRESHOLD) {

                state.status = PartitionStatus.SUSPECTED;
                state.suspectedAt = now();
                state.detectionStartTime = now();

                log.warn("Partition {} (rank {}) marked SUSPECTED after {} consecutive sync failures",
                    partitionId, rank, state.consecutiveSyncFailures);

                var event = new PartitionChangeEvent(
                    partitionId,
                    PartitionStatus.HEALTHY,
                    PartitionStatus.SUSPECTED,
                    now(),
                    "Consecutive ghost sync failures exceeded threshold"
                );
                queue(state, event);
            }
        }
        deliver(state);
    }

    /**
     * {@inheritDoc}
     * <p>
     * The status follows from a majority of the partition's nodes. When this handler knows of no node of the partition
     * there is no majority to form, and the report counts as one of {@link #reportHeartbeatFailure(UUID)} does, after
     * the node is recorded. Every report counts, a repeated one of the same node included: what is counted is reports,
     * not nodes. A node becomes known through {@link #recordNodeHeartbeat(UUID, UUID)}, which in main code only
     * {@link HeartbeatMembershipAdapter} calls, and no main code constructs one yet; until it is called for a
     * partition, {@link PartitionView#nodeCount()} and {@link PartitionView#healthyNodes()} are 0 for it. Once a
     * partition has known nodes, only reports of known nodes count, toward the majority.
     */
    @Override
    public void reportHeartbeatFailure(UUID partitionId, UUID nodeId) {
        var state = healthStates.computeIfAbsent(partitionId, uuid -> new PartitionHealthState(now()));

        synchronized (state) {
            // Track node-level failure
            state.failedNodes.add(nodeId);
            state.lastSeenAt = now();

            var rank = topology.rankFor(partitionId).orElse(-1);
            int failedCount = state.failedNodeCount();
            int totalCount = state.totalNodeCount();
            log.debug("Partition {} (rank {}) node {} heartbeat failure, failed nodes: {}/{}",
                partitionId, rank, nodeId, failedCount, totalCount);

            if (totalCount == 0) {
                countHeartbeatTimeout(partitionId, state);
            } else if (state.status == PartitionStatus.HEALTHY && failedCount > totalCount / 2) {
                // A majority of the nodes have failed
                state.status = PartitionStatus.SUSPECTED;
                state.suspectedAt = now();
                state.detectionStartTime = now();

                log.warn("Partition {} (rank {}) marked SUSPECTED - majority nodes failed ({}/{})",
                    partitionId, rank, failedCount, totalCount);

                queue(state, new PartitionChangeEvent(
                    partitionId,
                    PartitionStatus.HEALTHY,
                    PartitionStatus.SUSPECTED,
                    now(),
                    "Majority of nodes failed heartbeat"
                ));
            }
        }
        deliver(state);
    }

    /**
     * Record that a node of a partition has been heard from. From the first such call the partition's nodes are known,
     * and {@link #reportHeartbeatFailure(UUID, UUID)} suspects it on a majority of them instead of counting timeouts; a
     * node heard from again no longer counts as failed. No status changes: {@link #markHealthy} does that, and forgets
     * the reports against the nodes. A node once known stays known.
     * <p>
     * This handler learns a partition's membership from these calls only. Whoever knows the membership, the Fireflies
     * view, is expected to tell a {@link HeartbeatMembershipAdapter}, which makes them.
     *
     * @param partitionId partition the node belongs to
     * @param nodeId      the node
     */
    public void recordNodeHeartbeat(UUID partitionId, UUID nodeId) {
        Objects.requireNonNull(nodeId, "nodeId must not be null");
        var state = healthStates.computeIfAbsent(partitionId, uuid -> new PartitionHealthState(now()));
        synchronized (state) {
            state.nodeLastHeartbeat.put(nodeId, now());
            state.failedNodes.remove(nodeId);
            state.lastSeenAt = now();
        }
    }

    @Override
    public void registerRecovery(UUID partitionId, PartitionRecovery recovery) {
        recoveryStrategies.put(partitionId, recovery);
    }

    @Override
    public CompletableFuture<RecoveryOutcome> attemptRecovery(UUID partitionId) {
        var recovery = recoveryStrategies.get(partitionId);
        if (recovery == null) {
            throw new IllegalStateException("No recovery registered for partition: " + partitionId);
        }

        var state = healthStates.get(partitionId);
        if (state == null) {
            log.warn("Partition {} is unknown: not recovering it", partitionId);
            return CompletableFuture.completedFuture(RecoveryOutcome.DECLINED);
        }
        if (state.status == PartitionStatus.HEALTHY) {
            log.warn("Partition {} is neither SUSPECTED nor FAILED: not recovering it", partitionId);
            return CompletableFuture.completedFuture(RecoveryOutcome.NOT_RUN);
        }

        // Check if recovery is possible. A strategy that throws instead of answering is a recovery started and failed
        RuntimeException refusal = null;
        boolean accepted = true;
        try {
            accepted = recovery.canRecover(partitionId, this);
        } catch (RuntimeException e) {
            refusal = e;
        }
        if (!accepted) {
            log.warn("Recovery not possible for partition {} (canRecover=false)", partitionId);
            return CompletableFuture.completedFuture(RecoveryOutcome.DECLINED);
        }

        // Track recovery attempt
        long recoveryStartTime = now();
        synchronized (state) {
            // Decided here: the partition may have been marked healthy since its status was first read
            if (state.status == PartitionStatus.HEALTHY) {
                log.info("Partition {} is healthy again: not recovering it", partitionId);
                return CompletableFuture.completedFuture(RecoveryOutcome.NOT_RUN);
            }
            state.recoveryAttempts++;
            state.recoveriesRunning++;
            state.failureCount++;

            // Calculate detection latency if we have detection start time
            if (state.detectionStartTime > 0) {
                state.lastDetectionLatencyMs = state.suspectedAt - state.detectionStartTime;
            }
        }

        log.info("Initiating recovery for partition {} using strategy: {}",
            partitionId, recovery.getStrategyName());

        // Delegate to recovery strategy
        return recover(recovery, partitionId, refusal)
            .thenApply(result -> {
                long recoveryEndTime = now();
                synchronized (state) {
                    state.lastRecoveryLatencyMs = recoveryEndTime - recoveryStartTime;

                    // the outcome is counted when notifyRecoveryComplete reports it
                    if (result.success()) {
                        log.info("Recovery succeeded for partition {} in {}ms",
                            partitionId, state.lastRecoveryLatencyMs);
                    } else {
                        log.error("Recovery failed for partition {}: {}",
                            partitionId, result.statusMessage());
                    }
                }
                return result.success() ? RecoveryOutcome.SUCCEEDED : RecoveryOutcome.FAILED;
            })
            .exceptionally(ex -> {
                long recoveryEndTime = now();
                synchronized (state) {
                    state.lastRecoveryLatencyMs = recoveryEndTime - recoveryStartTime;
                }
                log.error("Recovery threw exception for partition {}: {}", partitionId, ex.getMessage(), ex);
                return RecoveryOutcome.FAILED;
            });
    }

    /** The strategy's recovery as a future: what it throws on this thread, or {@code refusal}, fails the future. */
    private CompletableFuture<RecoveryResult> recover(PartitionRecovery recovery, UUID partitionId,
                                                      RuntimeException refusal) {
        if (refusal != null) {
            return CompletableFuture.failedFuture(refusal);
        }
        try {
            return Objects.requireNonNull(recovery.recover(partitionId, this), "the strategy returned no future");
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    @Override
    public void notifyRecoveryComplete(UUID partitionId, boolean success) {
        var state = healthStates.get(partitionId);
        if (state == null) {
            return;
        }

        var rank = topology.rankFor(partitionId).orElse(-1);

        synchronized (state) {
            if (!success && state.recoveriesRunning == 0) {
                log.warn("Partition {} (rank {}): failure reported with no recovery in progress, ignored",
                    partitionId, rank);
                return;
            }
            if (state.recoveriesRunning > 0) {
                state.recoveriesRunning--;
            }

            PartitionStatus previousStatus;
            if (success) {
                previousStatus = restore(state);
                state.successfulRecoveries++;
                state.detectionStartTime = 0;
            } else {
                previousStatus = state.status;
                // A partition marked healthy while its recovery ran stays healthy, whatever became of the recovery
                if (previousStatus != PartitionStatus.HEALTHY) {
                    state.status = PartitionStatus.FAILED;
                }
                state.lastSeenAt = now();
                state.failedRecoveries++;
            }

            log.info("Recovery {} for partition {} (rank {}), status: {} -> {}",
                success ? "complete" : "failed", partitionId, rank, previousStatus, state.status);

            queue(state, new PartitionChangeEvent(
                partitionId,
                previousStatus,
                state.status,
                now(),
                success ? "Recovery completed successfully" : "Recovery failed"
            ));
        }
        deliver(state);
    }

    @Override
    public FaultConfiguration getConfiguration() {
        return config;
    }

    @Override
    public FaultMetrics getMetrics(UUID partitionId) {
        var state = healthStates.get(partitionId);
        if (state == null) {
            return null;
        }

        synchronized (state) {
            return state.toMetrics();
        }
    }

    @Override
    public FaultMetrics getAggregateMetrics() {
        if (healthStates.isEmpty()) {
            return FaultMetrics.zero();
        }

        long totalDetectionLatency = 0;
        long totalRecoveryLatency = 0;
        int totalFailures = 0;
        int totalRecoveryAttempts = 0;
        int totalSuccessfulRecoveries = 0;
        int totalFailedRecoveries = 0;
        int count = 0;

        for (var state : healthStates.values()) {
            synchronized (state) {
                totalDetectionLatency += state.lastDetectionLatencyMs;
                totalRecoveryLatency += state.lastRecoveryLatencyMs;
                totalFailures += state.failureCount;
                totalRecoveryAttempts += state.recoveryAttempts;
                totalSuccessfulRecoveries += state.successfulRecoveries;
                totalFailedRecoveries += state.failedRecoveries;
                count++;
            }
        }

        // Return average latencies, sum of counts
        return new FaultMetrics(
            count > 0 ? totalDetectionLatency / count : 0,
            count > 0 ? totalRecoveryLatency / count : 0,
            totalFailures,
            totalRecoveryAttempts,
            totalSuccessfulRecoveries,
            totalFailedRecoveries
        );
    }

    /** Queue an event of a running handler; the caller holds the partition's lock, and delivers after. */
    private void queue(PartitionHealthState state, PartitionChangeEvent event) {
        if (monitoring) {
            state.events.queue(event);
        }
    }

    /** Deliver a partition's queued events; the caller does not hold its lock. */
    private void deliver(PartitionHealthState state) {
        state.events.deliver(this::notifyListeners);
    }

    /**
     * Notify all listeners of a partition status change, if the handler is running.
     */
    private void notifyListeners(PartitionChangeEvent event) {
        if (!monitoring) {
            return;
        }
        for (var listener : listeners) {
            try {
                listener.accept(event);
            } catch (Exception e) {
                log.error("Listener notification failed: {}", e.getMessage(), e);
            }
        }
    }

    @Override
    public void reportHeartbeatFailure(UUID partitionId) {
        var state = healthStates.computeIfAbsent(partitionId, uuid -> new PartitionHealthState(now()));
        synchronized (state) {
            state.lastSeenAt = now();
            var rank = topology.rankFor(partitionId).orElse(-1);
            log.debug("Partition {} (rank {}) heartbeat failure (no node id)", partitionId, rank);
            countHeartbeatTimeout(partitionId, state);
        }
        deliver(state);
    }

    /** One more heartbeat timeout of a partition, suspecting it at the threshold; the caller holds its lock. */
    private void countHeartbeatTimeout(UUID partitionId, PartitionHealthState state) {
        if (state.status != PartitionStatus.HEALTHY) {
            return;
        }
        state.consecutiveTimeouts++;
        if (state.consecutiveTimeouts >= CONSECUTIVE_TIMEOUT_THRESHOLD) {
            state.status = PartitionStatus.SUSPECTED;
            state.suspectedAt = now();
            state.detectionStartTime = now();
            var rank = topology.rankFor(partitionId).orElse(-1);
            log.warn("Partition {} (rank {}) marked SUSPECTED after {} timeouts", partitionId, rank,
                     state.consecutiveTimeouts);
            queue(state, new PartitionChangeEvent(partitionId, PartitionStatus.HEALTHY, PartitionStatus.SUSPECTED,
                                                     now(), "Consecutive heartbeat timeouts"));
        }
    }

    @Override
    public void reportPartitionFailed(UUID partitionId) {
        var state = healthStates.computeIfAbsent(partitionId, uuid -> new PartitionHealthState(now()));
        synchronized (state) {
            if (state.status == PartitionStatus.FAILED) {
                return;
            }
            var previous = state.status;
            state.status = PartitionStatus.FAILED;
            var rank = topology.rankFor(partitionId).orElse(-1);
            log.warn("Partition {} (rank {}) marked FAILED directly (was {})", partitionId, rank, previous);
            var event = new PartitionChangeEvent(partitionId, previous, PartitionStatus.FAILED,
                                                 now(), "Terminal failure reported by caller");
            queue(state, event);
        }
        deliver(state);
    }

    /**
     * Get current time from injected time source.
     */
    private long now() {
        return clock.currentTimeMillis();
    }
}
