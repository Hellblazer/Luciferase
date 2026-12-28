package com.hellblazer.luciferase.lucien.balancing.fault;

import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.balancing.DefaultParallelBalancer;
import com.hellblazer.luciferase.lucien.balancing.ParallelBalancer;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Comprehensive fault-tolerant decorator for DistributedForest providing automatic
 * failure detection and recovery coordination.
 *
 * <p><b>Decorator Purpose</b>: This is a <i>heavyweight</i> decorator that wraps a
 * DistributedForest implementation and adds complete fault tolerance infrastructure:
 * <ul>
 *   <li>Health state tracking (HEALTHY, SUSPECTED, FAILED)</li>
 *   <li>Quorum-based recovery coordination</li>
 *   <li>Synchronous pause/resume with barrier (waits for in-flight operations)</li>
 *   <li>Metrics collection for monitoring</li>
 *   <li>Automatic recovery triggering on partition failure</li>
 *   <li>Recovery lock coordination to prevent concurrent recovery attempts</li>
 * </ul>
 *
 * <p><b>Lightweight Alternative</b>: For simpler use cases requiring only pause/resume
 * coordination without full fault tolerance, see the lightweight decorator in
 * {@link com.hellblazer.luciferase.lucien.balancing.SimpleFaultTolerantForest}.
 *
 * <h2>Thread Safety</h2>
 * <ul>
 *   <li>stateLock synchronizes partition state mutations and quorum checks</li>
 *   <li>InFlightOperationTracker provides synchronous pause barrier</li>
 *   <li>RecoveryCoordinatorLock is synchronized for atomic lock acquisition</li>
 * </ul>
 *
 * @param <Key> the spatial key type
 * @param <ID> the entity ID type
 * @param <Content> the content type
 * @see com.hellblazer.luciferase.lucien.balancing.SimpleFaultTolerantForest
 * @see SimpleFaultHandler
 * @see RecoveryCoordinatorLock
 * @see InFlightOperationTracker
 */
public class FaultTolerantDistributedForest<Key extends SpatialKey<Key>, ID extends EntityID, Content>
    implements ParallelBalancer.DistributedForest<Key, ID, Content> {

    private static final Logger log = LoggerFactory.getLogger(FaultTolerantDistributedForest.class);
    private static final long DEFAULT_PAUSE_TIMEOUT_MS = 5000;

    // Core components
    private final ParallelBalancer.DistributedForest<Key, ID, Content> delegate;
    private final SimpleFaultHandler faultHandler;
    private final RecoveryCoordinatorLock recoveryLock;
    private final DefaultParallelBalancer<Key, ID, Content> balancer;
    private final DistributedGhostManager<Key, ID, Content> ghostManager;
    private final PartitionTopology topology;
    private final InFlightOperationTracker operationTracker;

    // Configuration
    private final FaultConfiguration configuration;
    private final UUID localPartitionId;

    // State tracking - protected by stateLock
    private final Object stateLock = new Object();
    private final Map<UUID, PartitionStatus> partitionStates = new ConcurrentHashMap<>();

    // Recovery state
    private final AtomicBoolean inRecoveryMode = new AtomicBoolean(false);
    private Subscription eventSubscription;

    // Livelock recovery - queue for retries when quorum is temporarily lost
    // Partitions queued here when no immediate quorum but potential quorum exists
    private final Queue<UUID> recoveryQueue = new ConcurrentLinkedQueue<>();

    /** What became of one try at recovering a partition. */
    private enum Outcome {
        /** No recovery was started: the partition is healthy, its lock was not had, or its handler ran nothing. */
        NOT_RUN,
        /** No recovery was started: the handler does not know the partition, or its strategy declined. */
        DECLINED,
        SUCCEEDED,
        FAILED
    }

    // Per-partition count of failed recovery attempts, used to bound retries at
    // configuration.maxRecoveryRetries() and give up (escalate) rather than retry forever
    // (Luciferase-ca07y). Cleared on a successful recovery or on give-up.
    private final Map<UUID, Integer> recoveryAttempts = new ConcurrentHashMap<>();

    // Per-partition count of declined recoveries, bounded by configuration.maxRecoveryDeclines(). An entry whose
    // partition is in the queue waits for another recovery to succeed; recoveriesScheduled counts those that may.
    private final Map<UUID, Integer> recoveryDeclines    = new ConcurrentHashMap<>();
    private final AtomicInteger      recoveriesScheduled = new AtomicInteger();

    // Optional callback for testing
    private Consumer<UUID> recoveryCallback;

    // Metrics
    private final FaultTolerantForestStats.StatsAccumulator statsAccumulator;

    // Deterministic time source
    private final Clock clock;

    // Executor for async recovery
    private final ExecutorService recoveryExecutor;

    /**
     * Create a fault-tolerant distributed forest decorator.
     *
     * @param delegate the underlying distributed forest
     * @param faultHandler fault detection handler
     * @param recoveryLock recovery coordination lock
     * @param balancer the parallel balancer (for pause coordination)
     * @param ghostManager the ghost manager (for pause coordination)
     * @param topology partition topology mapping
     * @param localPartitionId the local partition UUID
     * @param configuration fault tolerance configuration
     * @param operationTracker shared tracker for synchronous pause
     */
    public FaultTolerantDistributedForest(
        ParallelBalancer.DistributedForest<Key, ID, Content> delegate,
        SimpleFaultHandler faultHandler,
        RecoveryCoordinatorLock recoveryLock,
        DefaultParallelBalancer<Key, ID, Content> balancer,
        DistributedGhostManager<Key, ID, Content> ghostManager,
        PartitionTopology topology,
        UUID localPartitionId,
        FaultConfiguration configuration,
        InFlightOperationTracker operationTracker
    ) {
        this(delegate, faultHandler, recoveryLock, balancer, ghostManager,
             topology, localPartitionId, configuration, operationTracker, Clock.system());
    }

    /**
     * Create a fault-tolerant distributed forest decorator with injected clock.
     *
     * @param delegate the underlying distributed forest
     * @param faultHandler fault detection handler
     * @param recoveryLock recovery coordination lock
     * @param balancer the parallel balancer (for pause coordination)
     * @param ghostManager the ghost manager (for pause coordination)
     * @param topology partition topology mapping
     * @param localPartitionId the local partition UUID
     * @param configuration fault tolerance configuration
     * @param operationTracker shared tracker for synchronous pause
     * @param clock time source for deterministic testing
     */
    public FaultTolerantDistributedForest(
        ParallelBalancer.DistributedForest<Key, ID, Content> delegate,
        SimpleFaultHandler faultHandler,
        RecoveryCoordinatorLock recoveryLock,
        DefaultParallelBalancer<Key, ID, Content> balancer,
        DistributedGhostManager<Key, ID, Content> ghostManager,
        PartitionTopology topology,
        UUID localPartitionId,
        FaultConfiguration configuration,
        InFlightOperationTracker operationTracker,
        Clock clock
    ) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.faultHandler = Objects.requireNonNull(faultHandler, "faultHandler");
        this.recoveryLock = Objects.requireNonNull(recoveryLock, "recoveryLock");
        this.balancer = Objects.requireNonNull(balancer, "balancer");
        this.ghostManager = Objects.requireNonNull(ghostManager, "ghostManager");
        this.topology = Objects.requireNonNull(topology, "topology");
        this.localPartitionId = Objects.requireNonNull(localPartitionId, "localPartitionId");
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        this.operationTracker = Objects.requireNonNull(operationTracker, "operationTracker");
        this.clock = Objects.requireNonNull(clock, "clock");

        this.statsAccumulator = new FaultTolerantForestStats.StatsAccumulator();
        this.recoveryExecutor = Executors.newSingleThreadExecutor(r -> {
            var t = new Thread(r, "FaultTolerant-Recovery-" + localPartitionId);
            t.setDaemon(true);
            return t;
        });

        // Initialize partition states
        initializePartitionStates();

        log.info("Created FaultTolerantDistributedForest for partition {} with {} total partitions",
            localPartitionId, topology.totalPartitions());
    }

    // === DistributedForest Interface Delegation ===

    @Override
    public Forest<Key, ID, Content> getLocalForest() {
        return delegate.getLocalForest();
    }

    @Override
    public DistributedGhostManager<Key, ID, Content> getGhostManager() {
        return ghostManager;
    }

    @Override
    public ParallelBalancer.PartitionRegistry getPartitionRegistry() {
        return delegate.getPartitionRegistry();
    }

    // === Health State Management ===

    public PartitionStatus getPartitionStatus(UUID partitionId) {
        synchronized (stateLock) {
            return partitionStates.getOrDefault(partitionId, PartitionStatus.HEALTHY);
        }
    }

    public Map<UUID, PartitionStatus> getAllPartitionStates() {
        synchronized (stateLock) {
            return Map.copyOf(partitionStates);
        }
    }

    public int countActivePartitions() {
        synchronized (stateLock) {
            return countActivePartitionsLocked();
        }
    }

    // === Quorum Management ===

    /**
     * Check if quorum is maintained (majority of partitions healthy).
     *
     * <p><b>Thread Safety</b>: Acquires stateLock for consistent read.
     *
     * @return true if quorum maintained
     */
    public boolean hasQuorum() {
        synchronized (stateLock) {
            int activeCount = countActivePartitionsLocked();
            return recoveryLock.hasQuorum(activeCount, topology.totalPartitions());
        }
    }

    // === Recovery Coordination ===

    /**
     * Trigger recovery for a failed partition. A partition that is healthy is left alone: nothing is paused, run,
     * counted or reported for it. Where no recovery starts, because the partition's recovery lock is not had or its
     * strategy declines, nothing is counted or reported either.
     * <p>
     * A recovery the forest scheduled by itself is tried again when it does not succeed, the next time another
     * partition's recovery succeeds: a failed one at most {@link FaultConfiguration#maxRecoveryRetries()} times, one
     * whose lock was not had as often as it takes, since it is no attempt, and a declined one at most
     * {@link FaultConfiguration#maxRecoveryDeclines()} times. That bound applies only while other recoveries are in
     * flight: a declined one with none in flight is given up at once, on its first decline if need be, because only a
     * later success would ask it again and none may ever come. Giving up is logged at error for manual intervention and
     * counted with the recoveries given up, not as a failure; a later success does not ask it again. A call of this
     * method is not tried again, and counts towards neither bound.
     *
     * @param failedPartitionId the partition to recover
     * @return future of whether a recovery ran and succeeded
     */
    public CompletableFuture<Boolean> triggerRecovery(UUID failedPartitionId) {
        return attemptRecovery(failedPartitionId).thenApply(outcome -> outcome == Outcome.SUCCEEDED);
    }

    private CompletableFuture<Outcome> attemptRecovery(UUID failedPartitionId) {
        log.info("Triggering recovery for partition {}", failedPartitionId);

        return CompletableFuture.supplyAsync(() -> {
            var startTime = clock.currentTimeMillis();
            boolean success = false;
            boolean ran = true; // until the handler says nothing did

            if (faultHandler.checkHealth(failedPartitionId) == PartitionStatus.HEALTHY) {
                log.info("Partition {} is healthy: nothing to recover", failedPartitionId);
                return Outcome.NOT_RUN;
            }

            try {
                // Acquire recovery lock (synchronized, atomic)
                if (!recoveryLock.acquireRecoveryLock(
                        failedPartitionId,
                        topology,
                        configuration.recoveryTimeoutMs(),
                        TimeUnit.MILLISECONDS)) {
                    log.warn("Failed to acquire recovery lock for partition {}", failedPartitionId);
                    return Outcome.NOT_RUN;
                }

                try {
                    // Enter recovery mode with synchronous barrier
                    enterRecoveryMode();

                    // Notify callback (for testing)
                    if (recoveryCallback != null) {
                        recoveryCallback.accept(failedPartitionId);
                    }

                    // Execute actual recovery via fault handler
                    var result = faultHandler.attemptRecovery(failedPartitionId)
                                             .get(configuration.recoveryTimeoutMs(), TimeUnit.MILLISECONDS);
                    ran = result == RecoveryOutcome.SUCCEEDED || result == RecoveryOutcome.FAILED;
                    success = result == RecoveryOutcome.SUCCEEDED;

                    return switch (result) {
                        case SUCCEEDED -> Outcome.SUCCEEDED;
                        case FAILED -> Outcome.FAILED;
                        case DECLINED -> Outcome.DECLINED;
                        case NOT_RUN -> Outcome.NOT_RUN;
                    };

                } finally {
                    try {
                        // Complete the two-phase recovery protocol: attemptRecovery() above only runs
                        // the strategy and (for the handlers) records the attempt/counters; the
                        // partition status transition (FAILED -> HEALTHY on success) lives in
                        // notifyRecoveryComplete. Without this call the partition stayed FAILED forever
                        // after a successful recovery and the success/failure metric was never recorded
                        // (Luciferase-0z68i). The two methods touch disjoint state for both
                        // SimpleFaultHandler and DefaultFaultHandler, so there is no double-counting.
                        if (ran) {
                            faultHandler.notifyRecoveryComplete(failedPartitionId, success);
                        }
                    } finally {
                        // Always release the recovery lock and exit recovery mode, even if the
                        // completion notification throws — otherwise the recovery semaphore permit
                        // leaks and all future recoveries block forever.
                        exitRecoveryMode();
                        recoveryLock.releaseRecoveryLock(failedPartitionId);

                        var duration = clock.currentTimeMillis() - startTime;
                        if (ran) {
                            statsAccumulator.recordRecoveryAttempt(duration, success);
                            log.info("Recovery for partition {} {} in {}ms",
                                failedPartitionId, success ? "succeeded" : "failed", duration);
                        }
                    }
                }

            } catch (Exception e) {
                log.error("Recovery failed for partition {} with exception", failedPartitionId, e);
                return Outcome.FAILED;
            }
        }, recoveryExecutor);
    }

    // === Pause/Resume Coordination ===

    /**
     * Enter recovery mode with synchronous barrier.
     *
     * <p>This method:
     * <ol>
     *   <li>Sets recovery mode flag</li>
     *   <li>Pauses balancer operations</li>
     *   <li>Pauses ghost sync operations</li>
     *   <li><b>WAITS</b> for all in-flight operations to complete</li>
     * </ol>
     *
     * <p>Only returns when the system is quiescent.
     */
    public void enterRecoveryMode() {
        if (inRecoveryMode.compareAndSet(false, true)) {
            log.info("Entering recovery mode - pausing operations and waiting for in-flight to complete");

            // Pause via tracker - this will reject new operations
            // and block until existing ones complete
            try {
                boolean completed = operationTracker.pauseAndWait(
                    DEFAULT_PAUSE_TIMEOUT_MS, TimeUnit.MILLISECONDS);

                if (!completed) {
                    log.warn("Pause barrier timeout - {} operations still in flight",
                        operationTracker.getActiveCount());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("Interrupted while waiting for pause barrier");
            }

            // Also call legacy pause methods for compatibility
            balancer.pauseCrossPartitionBalance();
            ghostManager.pauseAutoSync();

            log.info("Recovery mode entered - all operations paused");
        }
    }

    /**
     * Exit recovery mode and resume normal operations.
     */
    public void exitRecoveryMode() {
        if (inRecoveryMode.compareAndSet(true, false)) {
            log.info("Exiting recovery mode - resuming operations");

            operationTracker.resume();
            balancer.resumeCrossPartitionBalance();
            ghostManager.resumeAutoSync();

            log.info("Recovery mode exited - operations resumed");
        }
    }

    public boolean isInRecoveryMode() {
        return inRecoveryMode.get();
    }

    // === Statistics ===

    /**
     * Get comprehensive statistics including live partition counts.
     *
     * @return statistics snapshot
     */
    public FaultTolerantForestStats getStats() {
        var base = statsAccumulator.snapshot();

        // Compute actual partition counts from live state
        int total, healthy = 0, suspected = 0, failed = 0;
        synchronized (stateLock) {
            total = partitionStates.size();
            for (var status : partitionStates.values()) {
                switch (status) {
                    case HEALTHY -> healthy++;
                    case SUSPECTED -> suspected++;
                    case FAILED -> failed++;
                }
            }
        }

        return new FaultTolerantForestStats(
            total, healthy, suspected, failed,
            base.totalFailuresDetected(),
            base.totalRecoveriesAttempted(),
            base.totalRecoveriesSucceeded(),
            base.averageDetectionLatencyMs(),
            base.averageRecoveryLatencyMs()
        );
    }

    // === Lifecycle ===

    /**
     * Start fault tolerance monitoring.
     */
    public void start() {
        // Subscribe to fault handler events
        subscribeToFaultEvents();
        faultHandler.start();
        log.info("FaultTolerantDistributedForest started for partition {}", localPartitionId);
    }

    /**
     * Stop fault tolerance monitoring.
     *
     * <p><b>Important</b>: Stops fault handler BEFORE unsubscribing to prevent event loss.
     */
    public void stop() {
        log.info("Stopping FaultTolerantDistributedForest for partition {}", localPartitionId);

        // Stop fault handler FIRST (prevents new events)
        faultHandler.stop();

        // THEN unsubscribe (safe now that no new events)
        if (eventSubscription != null) {
            eventSubscription.unsubscribe();
            eventSubscription = null;
        }

        // Shutdown recovery executor
        recoveryExecutor.shutdown();
        try {
            if (!recoveryExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                recoveryExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            recoveryExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }

        // Drop any in-flight retry bookkeeping so a stopped forest does not retain partition entries
        // (Luciferase-ca07y).
        recoveryQueue.clear();
        recoveryAttempts.clear();
        recoveryDeclines.clear();

        log.info("FaultTolerantDistributedForest stopped");
    }

    // === Testing Support ===

    /**
     * Set callback for recovery trigger (testing only).
     */
    public void setRecoveryCallback(Consumer<UUID> callback) {
        this.recoveryCallback = callback;
    }

    // === Private Helpers ===

    private void initializePartitionStates() {
        synchronized (stateLock) {
            for (var rank : topology.activeRanks()) {
                topology.partitionFor(rank).ifPresent(uuid -> {
                    partitionStates.put(uuid, PartitionStatus.HEALTHY);
                    faultHandler.markHealthy(uuid);
                });
            }
            log.debug("Initialized {} partition states as HEALTHY", partitionStates.size());
        }
    }

    private void subscribeToFaultEvents() {
        eventSubscription = faultHandler.subscribeToChanges(this::handlePartitionChange);
        log.debug("Subscribed to fault handler events");
    }

    private void handlePartitionChange(PartitionChangeEvent event) {
        log.debug("Received partition change event: {} -> {} for partition {}",
            event.oldStatus(), event.newStatus(), event.partitionId());

        synchronized (stateLock) {
            // Atomic state update
            var previousStatus = partitionStates.put(event.partitionId(), event.newStatus());
            statsAccumulator.recordStatusChange(event);

            log.info("Partition {} status updated: {} -> {} (previous tracked: {})",
                event.partitionId(), event.oldStatus(), event.newStatus(), previousStatus);

            if (event.newStatus() == PartitionStatus.FAILED
                && event.oldStatus() != PartitionStatus.FAILED) {
                // Only act on a GENUINE transition into failure. A FAILED -> FAILED event — emitted
                // e.g. by SimpleFaultHandler.attemptRecovery ("Recovery initiated", same status) or
                // by a failed recovery completion — must not re-trigger recovery, otherwise a
                // permanently-failing partition loops unbounded on the recovery executor
                // (Luciferase-0z68i). Quorum check and recovery trigger are ATOMIC (inside stateLock).
                handlePartitionFailure(event.partitionId());
            } else if (event.newStatus() == PartitionStatus.HEALTHY
                       && (event.oldStatus() == PartitionStatus.SUSPECTED
                           || event.oldStatus() == PartitionStatus.FAILED)) {
                // Handle SUSPECTED->HEALTHY or recovery completion
                handlePartitionRecovered(event.partitionId());
            }
        }
    }

    private void handlePartitionFailure(UUID partitionId) {
        // CRITICAL: This is called inside synchronized(stateLock)
        int activeCount = countActivePartitionsLocked();
        int totalCount = topology.totalPartitions();
        int inProgressCount = recoveryLock.getInProgressRecoveryCount();

        // Honor the autoRecoveryEnabled config (Luciferase-ca07y): when disabled, the SCHEDULING /
        // QUEUEING of automatic recovery is skipped (callers drive recovery explicitly via
        // triggerRecovery()). Quorum-loss detection + escalation (STATE 3) still fires unconditionally
        // — disabling auto-recovery must not make a critically-degraded cluster go dark.
        boolean autoRecover = configuration.autoRecoveryEnabled();

        // Check current quorum
        if (recoveryLock.hasQuorum(activeCount, totalCount)) {
            // STATE 1: Current quorum exists - schedule recovery immediately (if auto-recovery is on)
            if (autoRecover) {
                log.info("Partition {} failed - quorum maintained ({}/{} active). Scheduling recovery",
                    partitionId, activeCount, totalCount);
                scheduleRecoveryAsync(partitionId);
            } else {
                log.debug("Partition {} failed - quorum maintained; autoRecoveryEnabled=false, "
                    + "skipping automatic recovery", partitionId);
            }
        } else {
            // Check potential quorum (including in-progress recoveries)
            int potentialActive = activeCount + inProgressCount;

            if (recoveryLock.hasQuorum(potentialActive, totalCount)) {
                // STATE 2: Quorum lost NOW but WILL be restored when in-progress recoveries complete
                if (autoRecover) {
                    log.warn("Partition {} failed - quorum lost but {} in-progress recoveries may restore it ({}/{} active + {}/{} in-progress -> {}/{})",
                        partitionId, inProgressCount, activeCount, totalCount, inProgressCount, inProgressCount, potentialActive, totalCount);
                    recoveryQueue.offer(partitionId);
                    statsAccumulator.recordRecoveryQueued();
                } else {
                    log.warn("Partition {} failed - quorum lost; autoRecoveryEnabled=false, not queueing for recovery",
                        partitionId);
                }
            } else {
                // STATE 3: Quorum permanently lost even with in-progress recoveries. Always escalate,
                // regardless of autoRecoveryEnabled.
                log.error("QUORUM PERMANENTLY LOST - cannot recover partition {}. System degraded: {}/{} active, {} recovering (potential: {}/{})",
                    partitionId, activeCount, totalCount, inProgressCount, potentialActive, totalCount);
                statsAccumulator.recordQuorumLoss();
                triggerEscalation();
            }
        }
    }

    private void handlePartitionRecovered(UUID partitionId) {
        log.info("Partition {} recovered (false alarm or recovery complete)", partitionId);
        dropRetry(partitionId);
    }

    /** A healthy partition has no recovery to retry, and its next failure has a whole retry budget. */
    private void dropRetry(UUID partitionId) {
        recoveryQueue.remove(partitionId);
        recoveryAttempts.remove(partitionId);
        recoveryDeclines.remove(partitionId);
    }

    private void scheduleRecoveryAsync(UUID partitionId) {
        // Release stateLock before async operation
        recoveriesScheduled.incrementAndGet();
        attemptRecovery(partitionId)
            .thenAccept(outcome -> {
                if (outcome == Outcome.SUCCEEDED) {
                    log.info("Async recovery completed successfully for partition {}", partitionId);
                    recoveryAttempts.remove(partitionId); // reset the retry budget on success
                    recoveryDeclines.remove(partitionId);

                    // Check for queued recoveries when quorum potentially restored
                    synchronized (stateLock) {
                        // The success's event may still be queued behind the one that started this recovery
                        partitionStates.put(partitionId, faultHandler.checkHealth(partitionId));
                        checkQueuedRecoveries();
                    }
                } else if (faultHandler.checkHealth(partitionId) == PartitionStatus.HEALTHY) {
                    dropRetry(partitionId);
                } else if (outcome == Outcome.NOT_RUN) {
                    log.info("Recovery of partition {} did not start; queued, with its retries unchanged", partitionId);
                    queueRecovery(partitionId);
                } else if (outcome == Outcome.DECLINED) {
                    int declines = recoveryDeclines.merge(partitionId, 1, Integer::sum);
                    if (declines > configuration.maxRecoveryDeclines()) {
                        giveUpDeclined(partitionId, "declined " + declines + " times, maxRecoveryDeclines="
                                                    + configuration.maxRecoveryDeclines());
                    } else {
                        log.info("Recovery of partition {} declined ({} of {}); queued, with its retries unchanged",
                                 partitionId, declines, configuration.maxRecoveryDeclines());
                        queueRecovery(partitionId);
                    }
                } else {
                    // Bound retries at configuration.maxRecoveryRetries() RETRIES beyond the initial
                    // attempt: failedCount counts total failed attempts (1 on the first failure), so
                    // re-queue while failedCount <= maxRetries (i.e. up to maxRetries retries after the
                    // initial), otherwise give up loudly rather than retrying forever (Luciferase-ca07y).
                    // NOTE (Option A): retries are drained ONLY opportunistically by checkQueuedRecoveries()
                    // when another partition's recovery succeeds. If no other recovery ever succeeds
                    // (e.g. total cluster failure), a re-queued partition stays queued without consuming
                    // its budget — the accepted trade-off of the no-timer design. This callback and
                    // checkQueuedRecoveries() both run on the single-threaded recoveryExecutor, so the
                    // give-up dequeue cannot race a concurrent drain.
                    int failedCount = recoveryAttempts.merge(partitionId, 1, Integer::sum);
                    int maxRetries = configuration.maxRecoveryRetries();
                    if (failedCount <= maxRetries) {
                        log.warn("Async recovery failed for partition {} (failure {}, maxRetries {}); queuing for retry",
                            partitionId, failedCount, maxRetries);
                        queueRecovery(partitionId);
                    } else {
                        log.error("Async recovery for partition {} gave up after {} failed attempt(s) "
                                + "(maxRecoveryRetries={}); manual intervention required",
                            partitionId, failedCount, maxRetries);
                        recoveryAttempts.remove(partitionId);
                        recoveryQueue.remove(partitionId);
                        statsAccumulator.recordRecoveryGivenUp();
                    }
                }
            })
            .exceptionally(ex -> {
                log.error("Async recovery threw exception for partition {}", partitionId, ex);
                return null;
            })
            .whenComplete((done, ex) -> {
                // A queued recovery is asked again only when another succeeds. With none scheduled, a declined one would
                // wait for a failure that may never come (a queued recovery this one woke was counted before it)
                if (recoveriesScheduled.decrementAndGet() == 0) {
                    for (var declined : recoveryDeclines.keySet()) {
                        if (recoveryQueue.contains(declined)) {
                            giveUpDeclined(declined, "no other recovery is in flight, and a later one may never come");
                        }
                    }
                }
            });
    }

    private void queueRecovery(UUID partitionId) {
        if (!recoveryQueue.contains(partitionId)) {
            recoveryQueue.offer(partitionId);
        }
    }

    /** A recovery its strategy will not run: counted with the recoveries given up, not as a failure. */
    private void giveUpDeclined(UUID partitionId, String why) {
        log.error("Recovery of partition {} gave up, declined by its strategy ({}); manual intervention required",
                  partitionId, why);
        recoveryQueue.remove(partitionId);
        recoveryDeclines.remove(partitionId);
        recoveryAttempts.remove(partitionId);
        statsAccumulator.recordRecoveryGivenUp();
    }

    /** Recoveries given up: out of retries, or declined by their strategy. */
    long recoveriesGivenUp() {
        return statsAccumulator.getRecoveriesGivenUp();
    }

    /**
     * Process queued recoveries when quorum is restored (Livelock recovery).
     *
     * <p>Called after a successful recovery to check if any partitions were queued
     * due to temporary quorum loss. If quorum is now available, retry those queued
     * recoveries.
     *
     * <p>CRITICAL: Must be called inside synchronized(stateLock).
     */
    private void checkQueuedRecoveries() {
        if (recoveryQueue.isEmpty()) {
            return;
        }

        int activeCount = countActivePartitionsLocked();
        int totalCount = topology.totalPartitions();

        if (recoveryLock.hasQuorum(activeCount, totalCount)) {
            log.info("Quorum restored ({}/{}), retrying {} queued recoveries",
                activeCount, totalCount, recoveryQueue.size());

            drain(recoveryQueue, queued -> {
                log.info("Retrying queued recovery for partition {}", queued);
                scheduleRecoveryAsync(queued);
            });
        } else {
            log.debug("Quorum not yet restored ({}/{}), keeping {} recoveries queued",
                activeCount, totalCount, recoveryQueue.size());
        }
    }

    /**
     * Hand {@code retry} what is queued now, and no more: one that does not start queues itself again, and is for the
     * next drain.
     */
    static void drain(Queue<UUID> queue, Consumer<UUID> retry) {
        UUID queued;
        for (var waiting = queue.size(); waiting > 0 && (queued = queue.poll()) != null; waiting--) {
            retry.accept(queued);
        }
    }

    private int countActivePartitionsLocked() {
        return (int) partitionStates.values().stream()
            .filter(s -> s == PartitionStatus.HEALTHY)
            .count();
    }

    /**
     * Trigger escalation when quorum is permanently lost.
     *
     * <p>This method should alert operators that manual intervention is required.
     * Implementation can include:
     * - Logging critical alert
     * - Sending monitoring alerts
     * - Recording metrics
     * - Notifying administrators
     */
    private void triggerEscalation() {
        // Log critical alert for operator attention
        log.error("CRITICAL: Quorum permanently lost - manual intervention required");
        statsAccumulator.recordQuorumLossEscalation();

        // Future: Send alerts to monitoring system, page operators, etc.
    }
}
