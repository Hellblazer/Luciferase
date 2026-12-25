/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.internal.TimingClocks;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.balancing.fault.InFlightOperationTracker;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.internal.DelegatingClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Default implementation of ParallelBalancer for distributed tree balancing.
 *
 * <p>This implementation integrates:
 * <ul>
 *   <li><b>Phase 1 (Local Balance)</b>: Uses {@link TreeBalancer} via {@link LocalBalancePhase}
 *       to balance trees within each partition independently</li>
 *   <li><b>Phase 2 (Ghost Exchange)</b>: Uses {@link GhostExchangePhase} to exchange ghost
 *       elements with level information across partition boundaries</li>
 *   <li><b>Phase 3 (Cross-Partition Balance)</b>: Runs {@link CrossPartitionBalancePhase} with the exchange of
 *       {@link #createRefinementExchange}. No exchange is configured in this class (that method returns null and is
 *       package-private), so over more than one partition {@link #balance} and {@link #crossPartitionBalance} report
 *       failure: the refinement did not run. With one partition there is nothing to refine across, and they succeed.
 *       A direct {@link #crossPartitionBalance} outside a balance has no forest to look at, so over more than one
 *       partition it reports failure even with an exchange.</li>
 * </ul>
 *
 * <p><b>Paused for recovery</b> ({@link #pauseCrossPartitionBalance}): a call made while paused to {@link #balance}
 * or {@link #crossPartitionBalance} is skipped and reports success, whatever the partition count. Nothing was compared;
 * the result's message says that the call was skipped and nothing was balanced. A balance already running when the
 * pause is asked for goes on, without Phase 3 if it has not reached it, and still fails if its ghost exchange was
 * incomplete.
 *
 * <p><b>One balancer per registry</b>: the numbers given to the registry's barrier are counted by the balancer, so two
 * balancers on one registry give the same ones. Nothing refuses a second.
 *
 * <p><b>Thread Safety</b>: This class is thread-safe. Metrics are tracked using atomic operations,
 * and balance operations can be called concurrently (though typically executed sequentially by design).
 *
 * @param <Key> the spatial key type (MortonKey, TetreeKey, etc.)
 * @param <ID> the entity ID type
 * @param <Content> the content type stored with entities
 * @author hal.hildebrand
 */
public class DefaultParallelBalancer<Key extends SpatialKey<Key>, ID extends EntityID, Content>
    implements ParallelBalancer<Key, ID, Content> {

    private static final Logger log = LoggerFactory.getLogger(DefaultParallelBalancer.class);

    private final BalanceConfiguration configuration;
    private final BalanceMetrics metrics;
    private final LocalBalancePhase<Key, ID, Content> localBalancePhase;
    private final GhostExchangePhase<Key, ID, Content> ghostExchangePhase;
    private final InFlightOperationTracker operationTracker;

    private volatile Clock clock = Clock.system();
    // What the phases built here read time through, so that setClock reaches them.
    private final Clock phaseClock = new DelegatingClock(() -> clock);

    // Context for current balance cycle (set during balance() execution)
    private volatile Forest<Key, ID, Content> currentForest;
    private volatile DistributedGhostManager<Key, ID, Content> currentGhostManager;

    // How many balances this balancer has been asked to run, for the numbers the phase gives the registry's barrier
    private final AtomicInteger balances = new AtomicInteger();

    // Recovery support: pause cross-partition balance during recovery
    private volatile boolean crossPartitionBalancePaused = false;

    /**
     * Create a new default parallel balancer with the specified configuration.
     *
     * @param configuration the balance configuration
     * @throws NullPointerException if configuration is null
     */
    public DefaultParallelBalancer(BalanceConfiguration configuration) {
        this(configuration, null);
    }

    /**
     * Create a new default parallel balancer with the specified configuration and operation tracker.
     *
     * @param configuration the balance configuration
     * @param operationTracker the operation tracker for pause support (null = create new)
     * @throws NullPointerException if configuration is null
     */
    public DefaultParallelBalancer(BalanceConfiguration configuration, InFlightOperationTracker operationTracker) {
        this(configuration, operationTracker, Clock.system());
    }

    /**
     * Create a new default parallel balancer with the specified configuration, operation tracker and time source.
     *
     * @param configuration the balance configuration
     * @param operationTracker the operation tracker for pause support (null = create new)
     * @param clock the time source of the balancer and its phases
     * @throws NullPointerException if configuration or clock is null
     */
    public DefaultParallelBalancer(BalanceConfiguration configuration, InFlightOperationTracker operationTracker,
                                   Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock cannot be null"); // the local phase probes it below
        this.configuration = Objects.requireNonNull(configuration, "Configuration cannot be null");
        this.metrics = new BalanceMetrics();
        this.operationTracker = operationTracker != null ? operationTracker : new InFlightOperationTracker();

        // Create phase executors (skeleton implementations)
        this.localBalancePhase = new LocalBalancePhase<>(configuration, metrics, phaseClock);
        this.ghostExchangePhase = new GhostExchangePhase<>(configuration);

        log.info("Created DefaultParallelBalancer with config: {}", configuration);
    }

    /**
     * Inject a clock for deterministic time (Luciferase-mt7hi). It times this balancer and the phases it builds.
     *
     * @param clock the clock to use
     * @throws IllegalArgumentException if the clock has no {@code nanoTime()}; nothing changes
     */
    public void setClock(Clock clock) {
        this.clock = TimingClocks.requireTiming(clock);
    }

    @Override
    public BalanceResult localBalance(Forest<Key, ID, Content> forest) {
        if (forest == null) {
            throw new IllegalArgumentException("Forest cannot be null");
        }

        log.debug("Starting Phase 1: Local balance");

        // Execute local balance phase
        var phaseResult = localBalancePhase.execute(forest);

        // Build result based on phase outcome
        if (phaseResult.successful()) {
            return BalanceResult.success(metrics.snapshot(), phaseResult.refinementsApplied());
        } else {
            // not BalanceResult.failure, whose count is that of every balance this balancer has run
            return new BalanceResult(false, metrics.snapshot(), phaseResult.refinementsApplied(),
                                     "Local balance failed");
        }
    }

    @Override
    public DistributedGhostManager.SyncOutcome exchangeGhosts(DistributedGhostManager<Key, ID, Content> ghostManager) {
        if (ghostManager == null) {
            throw new IllegalArgumentException("Ghost manager cannot be null");
        }

        log.debug("Starting Phase 2: Ghost exchange");

        // Extract boundary ghosts from local balance
        var boundaryGhosts = localBalancePhase.extractBoundaryGhosts();
        log.debug("Extracted {} boundary ghosts for exchange", boundaryGhosts.size());

        // Exchange with neighbors
        var exchangeResult = ghostExchangePhase.exchange(boundaryGhosts, ghostManager);

        // Apply received ghosts
        ghostExchangePhase.applyReceivedGhosts(exchangeResult.receivedGhosts());

        log.debug("Ghost exchange completed: sent {}, received {}",
                 exchangeResult.ghostsSent(), exchangeResult.ghostsReceived());

        var sync = exchangeResult.sync();
        sync.timedOut().forEach(rank -> metrics.recordResyncUnanswered());
        sync.failed().forEach(rank -> metrics.recordResyncUnanswered());
        return sync;
    }

    @Override
    public BalanceResult crossPartitionBalance(PartitionRegistry registry) {
        if (registry == null) {
            throw new IllegalArgumentException("Partition registry cannot be null");
        }
        return refine(registry, currentForest, currentGhostManager, false, balances.incrementAndGet()).result();
    }

    /** What Phase 3 returned, and whether the refinement phase was run to get it. */
    private record Refined(BalanceResult result, boolean ran) {}

    /**
     * Phase 3 for one balance, whose context is passed to it: balances may run concurrently.
     *
     * @param forest      the local forest, or null outside a balance
     * @param ghostManager the ghost manager, or null outside a balance
     * @param owed        whether the ghost exchange of this balance was incomplete
     * @param balance     the number of this balance
     */
    private Refined refine(PartitionRegistry registry, Forest<Key, ID, Content> forest,
                           DistributedGhostManager<Key, ID, Content> ghostManager, boolean owed, int balance) {
        // Check if cross-partition balance is paused (during recovery)
        if (crossPartitionBalancePaused) {
            return new Refined(skipped("Cross-partition balance skipped while paused for recovery: nothing was balanced "
                                       + "across partitions"), false);
        }

        log.debug("Starting Phase 3: Cross-partition balance");

        var exchange = createRefinementExchange(registry);
        var partitions = registry.getPartitionCount();
        // Without an exchange and a forest nothing is compared across a partition boundary, which is a success only if
        // there is no boundary. This is the one place that decides it.
        if (partitions > 1 && (exchange == null || forest == null || ghostManager == null)) {
            var missing = exchange == null ? "no refinement exchange is configured"
                                           : "there is no forest to look at outside a balance";
            var message = "Cross-partition refinement did not run: " + missing + ", and there are " + partitions
                          + " partitions";
            log.warn(message);
            return new Refined(refinedNothing(message), false);
        }

        if (forest != null && ghostManager != null && exchange != null) {
            log.debug("Full forest context and exchange available, using CrossPartitionBalancePhase");

            try {
                var phase = new CrossPartitionBalancePhase<>(exchange, registry, configuration);
                phase.setClock(phaseClock);

                // Set forest context for violation detection
                phase.setForestContext(forest, ghostManager.getGhostLayer());

                // Luciferase-m27q (S9): run the ghost manager's refresh after each round's local subdivisions, before
                // the next balance-check (review SIG-3 — previously the hook was the no-op default in this production
                // path). What the refresh delivers is the ghost channel's.
                phase.setGhostResync(ghostManager::updateDistributedGhostLayer);
                // A publishing channel delivers nothing unasked: each later round fetches before it judges
                if (ghostManager.isPublishing()) {
                    phase.setGhostRefetch(ghostManager::updateDistributedGhostLayer);
                }

                log.debug("Phase 3: Executing cross-partition refinement");

                // Execute cross-partition balance with forest integration
                var result = phase.execute(forest, registry.getCurrentPartitionId(), registry.getPartitionCount(), owed,
                                           balance);
                metrics.add(result.finalMetrics());
                if (phase.resyncOwed()) {
                    ghostManager.markSyncOwed();
                }
                return new Refined(result, true);

            } catch (Exception e) {
                // The phase reports its own failures, with what it had refined: what reaches here threw before it did
                log.error("Cross-partition balance failed", e);
                return new Refined(refinedNothing("Cross-partition balance failed: " + e.getMessage()), false);
            }
        } else {
            // One partition, without an exchange or a forest
            if (exchange == null) {
                log.debug("One partition: nothing to refine across");
            } else {
                log.debug("No forest context available, using skeleton implementation");
            }

            var startTime = clock.nanoTime();

            // Simulate one round of cross-partition balance for metrics
            try {
                // Add minimal sleep to ensure non-zero duration for metrics
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            var roundDuration = java.time.Duration.ofNanos(clock.nanoTime() - startTime);
            metrics.recordRound(roundDuration);

            log.debug("Cross-partition balance skeleton completed: {} rounds", metrics.roundCount());

            return new Refined(BalanceResult.success(metrics.snapshot(), 0), false);
        }
    }

    /**
     * The failure of a call that refined nothing. Not {@link BalanceResult#failure}, whose count is that of every balance
     * this balancer has run.
     */
    private BalanceResult refinedNothing(String message) {
        return new BalanceResult(false, metrics.snapshot(), 0, message);
    }

    /** A call skipped because the balancer is paused reports success; its message says that nothing was done. */
    private BalanceResult skipped(String message) {
        log.info(message);
        return new BalanceResult(true, metrics.snapshot(), 0, message);
    }

    @Override
    public BalanceResult balance(DistributedForest<Key, ID, Content> distributedForest) {
        Objects.requireNonNull(distributedForest, "Distributed forest cannot be null");

        // Counted whatever becomes of it: the other partitions count this balance too
        var balance = balances.incrementAndGet();

        // Try to begin operation (skip if paused for recovery)
        var tokenOpt = operationTracker.tryBeginOperation();
        if (tokenOpt.isEmpty()) {
            return skipped("Balance skipped while paused for recovery: nothing was balanced");
        }

        // Track operation while executing balance
        var applied = new int[1];   // what this call has refined, for a result that reports a failure
        try (var token = tokenOpt.get()) {
            return executeFullBalance(distributedForest, balance, applied);
        } catch (Exception e) {
            log.error("Operation tracking failed during balance", e);
            return new BalanceResult(false, metrics.snapshot(), applied[0], "Balance failed: " + e.getMessage());
        }
    }

    /**
     * Execute the full balance cycle (all three phases).
     * This is called from balance() after acquiring operation token.
     */
    private BalanceResult executeFullBalance(DistributedForest<Key, ID, Content> distributedForest, int balance,
                                             int[] applied) {
        log.info("Starting full parallel balance cycle");

        try {
            // Store context for a direct call of crossPartitionBalance
            var forest = distributedForest.getLocalForest();
            var ghostManager = distributedForest.getGhostManager();
            this.currentForest = forest;
            this.currentGhostManager = ghostManager;

            // Phase 1: Local balance
            var localResult = localBalance(forest);
            if (!localResult.successful()) {
                return localResult;
            }
            applied[0] = localResult.refinementsApplied();

            // Phase 2: Ghost exchange
            var exchange = exchangeGhosts(ghostManager);
            if (exchange.interrupted()) {
                return new BalanceResult(false, metrics.snapshot(), localResult.refinementsApplied(),
                                         "Interrupted during ghost exchange");
            }
            var owed = !exchange.complete();

            // Phase 3: Cross-partition balance
            var refined = refine(distributedForest.getPartitionRegistry(), forest, ghostManager, owed, balance);
            var crossPartitionResult = refined.result();
            // A refinement that did not run refined nothing: what Phase 1 did is what there is to report
            if (refined.ran()) {
                applied[0] = crossPartitionResult.refinementsApplied();
            }

            // The refinement phase, where it ran, has run the exchange again and judged by the outcome. Where it did
            // not, the exchange is as incomplete as it was.
            if (owed && !refined.ran()) {
                var incomplete = "the ghost exchange was incomplete (timed out: rank(s) " + exchange.timedOut()
                                 + ", failed: rank(s) " + exchange.failed()
                                 + (exchange.error() == null ? "" : ", " + exchange.error()) + ")";
                var message = crossPartitionResult.successful() ? "Balance did not converge: " + incomplete
                                                                : crossPartitionResult.message() + "; " + incomplete;
                log.warn(message);
                return new BalanceResult(false, metrics.snapshot(), applied[0], message);
            }
            if (!refined.ran() && !crossPartitionResult.successful()) {
                return new BalanceResult(false, metrics.snapshot(), applied[0], crossPartitionResult.message());
            }

            // Return final result
            return crossPartitionResult;

        } catch (Exception e) {
            log.error("Balance cycle failed with exception", e);
            // not BalanceResult.failure, whose count is that of every balance this balancer has run
            return new BalanceResult(false, metrics.snapshot(), applied[0], "Balance failed: " + e.getMessage());
        } finally {
            // Clear context after balance cycle
            this.currentForest = null;
            this.currentGhostManager = null;
        }
    }

    @Override
    public BalanceMetrics getMetrics() {
        return metrics;
    }

    /**
     * Get the balance configuration.
     *
     * @return the configuration
     */
    public BalanceConfiguration getConfiguration() {
        return configuration;
    }

    /**
     * Pause cross-partition balance during recovery.
     *
     * <p>This method coordinates with the InFlightOperationTracker to create a synchronous barrier:
     * <ol>
     *   <li>Sets paused flag to prevent new balance operations</li>
     *   <li>Calls pauseAndWait() to block until all in-flight operations complete (5 second timeout)</li>
     *   <li>Returns only when system is quiescent (safe for recovery)</li>
     * </ol>
     *
     * <p><b>Thread Safety</b>: This method blocks the caller until in-flight operations complete.
     * It is designed to be called from recovery coordination logic, not from balance operation threads.
     *
     * @throws IllegalStateException if pauseAndWait() times out (recovery may still proceed)
     * @see InFlightOperationTracker#pauseAndWait(long, java.util.concurrent.TimeUnit)
     */
    public void pauseCrossPartitionBalance() {
        crossPartitionBalancePaused = true;
        log.info("Cross-partition balance paused for recovery, waiting for in-flight operations");

        try {
            // Synchronous barrier: wait for all in-flight balance operations to complete
            // Timeout: 5 seconds (from FaultConfiguration default recovery window)
            operationTracker.pauseAndWait(5, java.util.concurrent.TimeUnit.SECONDS);
            log.info("Cross-partition balance paused and quiesced");
        } catch (InterruptedException e) {
            log.warn("Interrupted waiting for balance operations to complete during pause", e);
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Resume cross-partition balance after recovery.
     *
     * <p>Clears the paused flag and resumes the operation tracker to allow new balance operations.
     *
     * @see InFlightOperationTracker#resume()
     */
    public void resumeCrossPartitionBalance() {
        operationTracker.resume();
        crossPartitionBalancePaused = false;
        log.info("Cross-partition balance resumed after recovery");
    }

    /**
     * Check if balancer is currently paused.
     *
     * @return true if paused, false otherwise
     */
    public boolean isPaused() {
        return operationTracker.isPaused();
    }

    /**
     * Get the operation tracker used for pause/resume coordination.
     *
     * <p>This tracker is used to coordinate balance operations with recovery operations,
     * allowing recovery to pause all in-flight balance operations until recovery completes.
     *
     * @return the operation tracker
     */
    public InFlightOperationTracker getOperationTracker() {
        return operationTracker;
    }

    /**
     * Create a domain RefinementExchange for cross-partition refinement communication.
     *
     * <p>Returns null: no exchange is configured in this class, so a balance over more than one partition fails.
     * The gRPC adapter ({@code GrpcBalanceExchange}, in lucien-distributed) is not wired here. Package-private so that
     * a test can supply an exchange and reach the cross-partition phase.
     *
     * @param registry the partition registry for client configuration
     * @return a domain RefinementExchange, or null if not yet available
     */
    RefinementExchange<Key, ID, Content> createRefinementExchange(PartitionRegistry registry) {
        log.debug("RefinementExchange not yet available for partition {}", registry.getCurrentPartitionId());
        return null;
    }
}
