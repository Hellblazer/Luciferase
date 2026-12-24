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

/**
 * Default implementation of ParallelBalancer for distributed tree balancing.
 *
 * <p>This implementation integrates:
 * <ul>
 *   <li><b>Phase 1 (Local Balance)</b>: Uses {@link TreeBalancer} via {@link LocalBalancePhase}
 *       to balance trees within each partition independently</li>
 *   <li><b>Phase 2 (Ghost Exchange)</b>: Uses {@link GhostExchangePhase} to exchange ghost
 *       elements with level information across partition boundaries</li>
 *   <li><b>Phase 3 (Cross-Partition Balance)</b>: Performs O(log P) rounds of distributed
 *       refinement to achieve global 2:1 balance invariant</li>
 * </ul>
 *
 * <p><b>Thread Safety</b>: This class is thread-safe. Metrics are tracked using atomic operations,
 * and balance operations can be called concurrently (though typically executed sequentially by design).
 *
 * <p><b>TDD RED PHASE</b>: This is a skeleton implementation that compiles but does NOT work yet.
 * Tests in DefaultParallelBalancerPhase1Test should FAIL until full implementation is complete.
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
    private volatile CrossPartitionBalancePhase<Key, ID, Content> crossPartitionPhase;

    // Set while a balance cycle's ghost exchange is incomplete: the refinement phase then has to run it again
    private volatile boolean ghostExchangeOwed = false;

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
            return BalanceResult.failure(metrics.snapshot(), "Local balance failed");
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

        // Check if cross-partition balance is paused (during recovery)
        if (crossPartitionBalancePaused) {
            log.debug("Cross-partition balance skipped (paused for recovery)");
            return BalanceResult.success(metrics.snapshot(), 0);
        }

        log.debug("Starting Phase 3: Cross-partition balance");

        // Check if forest context and exchange are available for full implementation
        var exchange = createRefinementExchange(registry);
        if (currentForest != null && currentGhostManager != null && exchange != null) {
            log.debug("Full forest context and exchange available, using CrossPartitionBalancePhase");

            try {
                // Get ghost layer from the ghost manager
                var ghostLayer = currentGhostManager.getGhostLayer();

                // Create cross-partition balance phase if not already created
                if (crossPartitionPhase == null) {
                    crossPartitionPhase = new CrossPartitionBalancePhase<>(
                        exchange,
                        registry,
                        configuration
                    );
                    crossPartitionPhase.setClock(phaseClock);
                }

                // Set forest context for violation detection
                crossPartitionPhase.setForestContext(currentForest, ghostLayer);

                // Luciferase-m27q (S9): re-synchronize the ghost layer after each round's local subdivisions so a
                // stale ghost cannot hide a violation before the next balance-check. Wires the phase's ghost-resync
                // hook to the distributed ghost manager's refresh (review SIG-3 — previously the hook was the no-op
                // default in this production path).
                var ghostManager = currentGhostManager;
                crossPartitionPhase.setGhostResync(ghostManager::updateDistributedGhostLayer);

                log.debug("Phase 3: Executing O(log P) cross-partition refinement");

                // Execute cross-partition balance with forest integration
                return crossPartitionPhase.execute(
                    currentForest,
                    registry.getCurrentPartitionId(),
                    registry.getPartitionCount(),
                    ghostExchangeOwed
                );

            } catch (Exception e) {
                log.error("Cross-partition balance failed", e);
                return BalanceResult.failure(metrics.snapshot(), "Cross-partition balance failed: " + e.getMessage());
            }
        } else {
            // Fallback: skeleton implementation for testing without full context
            if (exchange == null) {
                log.debug("Refinement exchange not available, using skeleton implementation");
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

            return BalanceResult.success(metrics.snapshot(), 0);
        }
    }

    @Override
    public BalanceResult balance(DistributedForest<Key, ID, Content> distributedForest) {
        Objects.requireNonNull(distributedForest, "Distributed forest cannot be null");

        // Try to begin operation (skip if paused for recovery)
        var tokenOpt = operationTracker.tryBeginOperation();
        if (tokenOpt.isEmpty()) {
            log.info("Balance skipped - operations paused for recovery");
            return BalanceResult.success(metrics.snapshot(), 0);
        }

        // Track operation while executing balance
        try (var token = tokenOpt.get()) {
            return executeFullBalance(distributedForest);
        } catch (Exception e) {
            log.error("Operation tracking failed during balance", e);
            return BalanceResult.failure(metrics.snapshot(), "Balance failed: " + e.getMessage());
        }
    }

    /**
     * Execute the full balance cycle (all three phases).
     * This is called from balance() after acquiring operation token.
     */
    private BalanceResult executeFullBalance(DistributedForest<Key, ID, Content> distributedForest) {
        log.info("Starting full parallel balance cycle");

        try {
            // Store context for use in balance phases
            this.currentForest = distributedForest.getLocalForest();
            this.currentGhostManager = distributedForest.getGhostManager();

            // Phase 1: Local balance
            var localResult = localBalance(currentForest);
            if (!localResult.successful()) {
                return localResult;
            }

            // Phase 2: Ghost exchange
            var exchange = exchangeGhosts(currentGhostManager);
            if (exchange.interrupted()) {
                return new BalanceResult(false, metrics.snapshot(), localResult.refinementsApplied(),
                                         "Interrupted during ghost exchange");
            }
            this.ghostExchangeOwed = !exchange.complete();

            // Phase 3: Cross-partition balance
            var crossPartitionResult = crossPartitionBalance(distributedForest.getPartitionRegistry());

            // The refinement phase, where it ran, has run the exchange again and judged by the outcome. Where it did
            // not, the exchange is as incomplete as it was.
            if (ghostExchangeOwed && crossPartitionPhase == null && crossPartitionResult.successful()) {
                var message = "Balance did not converge: the ghost exchange was incomplete (timed out: rank(s) "
                              + exchange.timedOut() + ", failed: rank(s) " + exchange.failed()
                              + (exchange.error() == null ? "" : ", " + exchange.error()) + ")";
                log.warn(message);
                return new BalanceResult(false, metrics.snapshot(), crossPartitionResult.refinementsApplied(), message);
            }

            // Return final result
            return crossPartitionResult;

        } catch (Exception e) {
            log.error("Balance cycle failed with exception", e);
            return BalanceResult.failure(metrics.snapshot(), "Balance failed: " + e.getMessage());
        } finally {
            // Clear context after balance cycle
            this.currentForest = null;
            this.currentGhostManager = null;
            this.crossPartitionPhase = null;
            this.ghostExchangeOwed = false;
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
     * <p>Returns null (stub) until gRPC integration is complete (RDR-007 P1).
     * The concrete adapter ({@code GrpcBalanceExchange}) lives in the grpc adapter package. Package-private so that a
     * test can supply an exchange and reach the cross-partition phase.
     *
     * @param registry the partition registry for client configuration
     * @return a domain RefinementExchange, or null if not yet available
     */
    RefinementExchange<Key, ID, Content> createRefinementExchange(PartitionRegistry registry) {
        // TODO: return the grpc adapter wrapping the coordinator client (RDR-007 P1)
        log.debug("RefinementExchange not yet available for partition {}", registry.getCurrentPartitionId());
        return null;
    }
}
