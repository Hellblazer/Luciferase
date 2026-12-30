package com.hellblazer.luciferase.lucien.balancing.fault;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Core fault detection and recovery coordination interface.
 * <p>
 * FaultHandler provides a unified contract for:
 * <ul>
 *   <li><b>Fault Detection</b>: Take reports of heartbeat, barrier and ghost sync failures</li>
 *   <li><b>Health Marking</b>: Track partition status transitions (HEALTHY, SUSPECTED, FAILED)</li>
 *   <li><b>Failure Reporting</b>: Accept barrier timeout, sync failure, and heartbeat failure reports</li>
 *   <li><b>Recovery Coordination</b>: Trigger and monitor partition recovery processes</li>
 *   <li><b>Metrics</b>: Provide detection latency, recovery success rates, and failure counts</li>
 * </ul>
 * <p>
 * <b>Thread Safety</b>: All methods must be thread-safe. Status updates may occur concurrently
 * from barrier threads, ghost sync threads, and heartbeat monitors.
 * <p>
 * <b>State Transitions</b> (PartitionStatus):
 * <pre>
 * HEALTHY → SUSPECTED (barrier timeout, sync failure, heartbeat miss)
 * HEALTHY → FAILED (definitive failure: {@link #reportPartitionFailed})
 * SUSPECTED → HEALTHY ({@link #markHealthy}, or a recovery reported successful)
 * SUSPECTED → FAILED (failure confirmed, definitive failure, or a recovery reported failed)
 * FAILED → HEALTHY ({@link #markHealthy}, or a recovery reported successful)
 * </pre>
 * How many reports suspect a partition, and what confirms its failure, is the implementation's:
 * {@link SimpleFaultHandler} goes one step for each report; {@link DefaultFaultHandler} suspects after two barrier
 * timeouts or two sync failures counted since the partition was last made healthy, or on heartbeat failures of most of
 * its known nodes. It fails a suspected partition when {@link DefaultFaultHandler#checkTimeouts}
 * finds its confirmation time passed; {@link #reportPartitionFailed} and a recovery reported failed fail one too.
 * <p>
 * <b>Note</b>: Recovery phases are tracked separately via {@link RecoveryPhase}.
 * PartitionStatus only tracks fault detection state (HEALTHY, SUSPECTED, FAILED).
 * <p>
 * <b>Example Usage</b>:
 * <pre>{@code
 * // Setup
 * var config = FaultConfiguration.defaultConfig();
 * var handler = new SimpleFaultHandler(config);
 * handler.start();
 *
 * // Subscribe to events
 * handler.subscribeToChanges(event -> {
 *     log.info("Partition {} transitioned from {} to {}",
 *         event.partitionId(), event.oldStatus(), event.newStatus());
 * });
 *
 * // Track healthy partition
 * handler.markHealthy(partitionId);
 *
 * // Report failure
 * handler.reportBarrierTimeout(partitionId);
 *
 * // Register recovery
 * handler.registerRecovery(partitionId, recovery);
 *
 * // Cleanup
 * handler.stop();
 * }</pre>
 */
public interface FaultHandler {

    // ===== Fault Detection =====

    /**
     * Check health of a specific partition.
     * <p>
     * Returns current status WITHOUT changing state (pure query operation).
     * The status is what the reports and recovery outcomes so far have made it.
     *
     * @param partitionId partition to check
     * @return current PartitionStatus, or null if partition unknown
     */
    PartitionStatus checkHealth(UUID partitionId);

    /**
     * Get read-only view of partition state.
     * <p>
     * Provides immutable snapshot including status, last seen timestamp,
     * node counts, and metrics.
     *
     * @param partitionId partition identifier
     * @return PartitionView or null if partition unknown
     */
    PartitionView getPartitionView(UUID partitionId);

    /**
     * Subscribe to partition state changes.
     * <p>
     * Callback is invoked whenever status transitions occur (e.g., HEALTHY → SUSPECTED), and for a partition's
     * registration by {@link #markHealthy}, the outcome of a recovery and, in {@link SimpleFaultHandler}, its start;
     * those may be from a status to the same one.
     * <p>
     * Multiple subscriptions are supported. Events are delivered to all active subscribers.
     * <p>
     * Events are delivered only between {@link #start()} and {@link #stop()}. A subscription made before the start is
     * kept; a transition made outside that time changes the partition's status and is never delivered. {@link #stop()}
     * drops every subscription, so a restarted handler has none.
     * <p>
     * There is no delivery thread. One partition's events are delivered one at a time, in the order of its transitions,
     * with no lock of the partition's held: a listener runs on the thread that made the transition, before the call that
     * made it returns, unless that partition's events are being delivered already, by another thread or further up this
     * one's stack. The call then returns at once, and the thread delivering gives the event out after those before it.
     * So a listener may wait for another thread's report on the same partition, or report itself; it should return
     * quickly, since the events behind it wait. What it raises on that partition is delivered after the event it was
     * given, in order, not inside it. Delivery is not bounded: a listener that raises a new event of the partition for
     * every one it is given (one that marks it healthy and reports it failed again, say) keeps the delivering thread for
     * ever, and that is the listener's defect. Different partitions' events are delivered concurrently.
     *
     * @param consumer receives PartitionChangeEvent for each transition
     * @return subscription handle for unsubscribe
     */
    Subscription subscribeToChanges(Consumer<PartitionChangeEvent> consumer);

    // ===== Health Marking =====

    /**
     * Mark a partition as healthy (restore from SUSPECTED or FAILED).
     * <p>
     * Triggers state transition event if status changes. Used when:
     * <ul>
     *   <li>Barrier synchronization completes successfully</li>
     *   <li>Heartbeat received from partition</li>
     *   <li>Ghost sync succeeds after previous failure</li>
     *   <li>Node recovers after temporary failure</li>
     * </ul>
     *
     * A partition not yet known is registered as healthy, and that is delivered as a HEALTHY to HEALTHY event.
     *
     * @param partitionId partition to mark healthy
     */
    void markHealthy(UUID partitionId);

    // ===== Failure Reporting =====

    /**
     * Report barrier timeout for a partition.
     * <p>
     * Indicates synchronization failure, not necessarily node failure (may be
     * temporary network delay or system load). Repeated timeouts move the partition
     * towards FAILED, as the state transitions above say.
     * <p>
     * Called by barrier coordination layer (e.g., FaultAwarePartitionRegistry).
     *
     * @param partitionId affected partition
     */
    void reportBarrierTimeout(UUID partitionId);

    /**
     * Report ghost sync failure for a partition.
     * <p>
     * Indicates ghost element synchronization failed (network error, serialization
     * failure, or partition unreachable). It is counted against this partition alone.
     * <p>
     * Called by ghost manager during boundary synchronization.
     *
     * @param partitionId affected partition
     */
    void reportSyncFailure(UUID partitionId);

    /**
     * Report node-level heartbeat failure.
     * <p>
     * Used when heartbeat mechanism detects unresponsive node. What one report does to the partition's status is the
     * implementation's: {@link SimpleFaultHandler} escalates it one level. {@link DefaultFaultHandler} records the node
     * and suspects the partition when a majority of the nodes it knows of have been reported and not heard from since;
     * knowing of none, it counts the report as {@link #reportHeartbeatFailure(UUID)} counts one. This interface has no
     * way to say which nodes a partition has: that is {@link DefaultFaultHandler#recordNodeHeartbeat}.
     * <p>
     * Called by heartbeat monitoring subsystem.
     *
     * @param partitionId partition containing the node
     * @param nodeId specific node that failed heartbeat
     */
    void reportHeartbeatFailure(UUID partitionId, UUID nodeId);

    /**
     * Report heartbeat failure for a partition without a specific node identifier.
     * <p>
     * Use when the failing entity is the partition itself (e.g. from a
     * timeout-based detector) and no real node UUID is available.  Unlike
     * {@link #reportHeartbeatFailure(UUID, UUID)}, this overload does NOT add
     * any nodeId to {@code failedNodes}, keeping that set free of fabricated
     * UUIDs.
     *
     * @param partitionId partition that missed its heartbeat window
     */
    void reportHeartbeatFailure(UUID partitionId);

    /**
     * Report terminal failure for a partition, driving it directly to FAILED.
     * <p>
     * Used when the caller has already determined (via its own state machine) that
     * the partition is definitively failed and does not need the two-step
     * HEALTHY → SUSPECTED → FAILED escalation path.  A single call is sufficient;
     * no second report is required.
     * <p>
     * If the partition is already FAILED this is a no-op.
     *
     * @param partitionId partition that has definitively failed
     */
    void reportPartitionFailed(UUID partitionId);

    // ===== Recovery Coordination =====

    /**
     * Register recovery strategy for a partition.
     * <p>
     * Binds partition-specific recovery logic. The handler does not run it by itself
     * when the partition fails: {@link #attemptRecovery} does, which
     * {@link FaultTolerantDistributedForest} calls for the failures it is told of.
     * <p>
     * Overwrites any previously registered recovery for this partition.
     *
     * @param partitionId target partition
     * @param recovery strategy to use for this partition
     */
    void registerRecovery(UUID partitionId, PartitionRecovery recovery);

    /**
     * Run recovery for a failed partition and say what became of it. This is the method to override to change how a
     * partition is recovered: {@link FaultTolerantDistributedForest} calls it, and {@link #initiateRecovery} is its
     * boolean form.
     * <p>
     * Only a SUSPECTED or FAILED partition is recovered, by the registered PartitionRecovery implementation. Recovery
     * phases are tracked separately via {@link RecoveryPhase}. A recovery attempt is counted, and announced by an
     * implementation that announces one, only when the recovery is started: not when the strategy declines. A recovery
     * so started is in progress until {@link #notifyRecoveryComplete} reports it. The status is decided as the recovery
     * starts: a partition marked healthy before that, while its strategy was being asked, is not recovered.
     *
     * @param partitionId partition to recover
     * @return completes with what became of the recovery ({@link RecoveryOutcome}). A strategy that throws, from
     *         {@code canRecover} or from {@code recover}, on the calling thread or through its future, is a recovery
     *         started that completes with {@link RecoveryOutcome#FAILED}, to be reported like any other
     * @throws IllegalStateException if no recovery registered for partition; thrown by this call, not through the
     *                               future
     */
    CompletableFuture<RecoveryOutcome> attemptRecovery(UUID partitionId);

    /**
     * {@link #attemptRecovery}, as a boolean: whether the recovery ran and succeeded. False does not say whether it
     * failed or nothing ran. {@link FaultTolerantDistributedForest} does not call this, so an override of it does not
     * change how a forest recovers.
     *
     * @param partitionId partition to recover
     * @return completes with true if the recovery ran and succeeded
     * @throws IllegalStateException if no recovery registered for partition; thrown by this call, not through the
     *                               future
     */
    default CompletableFuture<Boolean> initiateRecovery(UUID partitionId) {
        return attemptRecovery(partitionId).thenApply(outcome -> outcome == RecoveryOutcome.SUCCEEDED);
    }

    /**
     * Notify recovery complete (success or failure).
     * <p>
     * Called by whoever started the recovery, to report its outcome. Updates
     * partition status and metrics, and this is where an outcome is counted:
     * <ul>
     *   <li>Success: the partition is HEALTHY</li>
     *   <li>Failure: the partition is FAILED, unless it is HEALTHY when the outcome is reported (it was marked
     *       healthy during the recovery and has not been suspected again), in which case it stays HEALTHY; the failed
     *       recovery is counted either way</li>
     * </ul>
     * Either outcome is delivered as an event from the status it had to the new one, even where they are equal. A failure
     * reported of a partition with no recovery in progress is ignored, as from a caller of {@link #initiateRecovery} that
     * reports its {@code false}, which also means that nothing ran. An unknown partition is ignored.
     *
     * @param partitionId recovered partition
     * @param success true if recovery succeeded, false if failed
     */
    void notifyRecoveryComplete(UUID partitionId, boolean success);

    // ===== Configuration & Metrics =====

    /**
     * Get current configuration.
     *
     * @return FaultConfiguration (immutable)
     */
    FaultConfiguration getConfiguration();

    /**
     * Get metrics for a specific partition.
     * <p>
     * Provides detection latency, recovery attempts, success/failure counts,
     * and derived metrics like success rate.
     *
     * @param partitionId target partition
     * @return FaultMetrics (immutable snapshot), or null if partition unknown
     */
    FaultMetrics getMetrics(UUID partitionId);

    /**
     * Get aggregated metrics across all partitions.
     * <p>
     * Combines metrics from all tracked partitions. Useful for system-wide
     * monitoring and alerting.
     *
     * @return FaultMetrics combining all partitions
     */
    FaultMetrics getAggregateMetrics();

    // ===== Lifecycle =====

    /**
     * Start fault monitoring (after construction).
     * <p>
     * Events are delivered from now on. No implementation starts a thread of its
     * own: a partition's health is what is reported to it. {@link DefaultFaultHandler}
     * also registers the topology's partitions as healthy.
     * <p>
     * Idempotent - multiple calls have no effect.
     */
    void start();

    /**
     * Stop fault monitoring (on shutdown).
     * <p>
     * Drops every subscription; no event is delivered after. Statuses and counts
     * are kept, and a recovery that is running is not cancelled.
     * <p>
     * Idempotent - multiple calls have no effect.
     */
    void stop();

    /**
     * Check if fault handler is running.
     *
     * @return true if monitoring is active (after start(), before stop())
     */
    boolean isRunning();
}
