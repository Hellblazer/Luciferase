/**
 * Copyright (C) 2024 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.causality;

import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.StampedLock;
import java.util.stream.Collectors;

/**
 * EntityMigrationStateMachine - Entity Ownership State Machine (Phase 7C.5)
 *
 * Manages the ownership state of entities as they migrate across bubble boundaries.
 * Enforces valid state transitions and requires view stability for commit operations.
 * Detects and handles view changes by rolling back incomplete migrations.
 *
 * KEY INVARIANT: Exactly one OWNED per entity globally across all bubbles.
 * At any time, for each entity ID:
 * - Exactly one bubble has OWNED or MIGRATING_IN
 * - All other bubbles have GHOST or DEPARTED
 *
 * ARCHITECTURE:
 * - Tracks per-entity state via ConcurrentHashMap
 * - Integrates with FirefliesViewMonitor for stability checks
 * - Logs transitions for audit trail and recovery
 * - Provides metrics on migration activity
 *
 * USAGE:
 * <pre>
 *   var fsm = new EntityMigrationStateMachine(firefliesMonitor);
 *
 *   // Initiate outbound migration
 *   var result = fsm.transition(entityId, EntityMigrationState.MIGRATING_OUT);
 *   if (result.success()) {
 *       sendMigrationRequest(entityId, targetBubble);
 *   }
 *
 *   // Later, when receiving COMMIT_ACK and view is stable
 *   if (firefliesMonitor.isViewStable()) {
 *       fsm.transition(entityId, EntityMigrationState.DEPARTED);
 *   }
 *
 *   // On view change, rollbacks happen automatically
 *   fsm.onViewChange();
 * </pre>
 *
 * THREAD SAFETY: All operations are thread-safe using concurrent collections
 * and atomic metrics. State transitions are logged for auditability.
 *
 * @author hal.hildebrand
 */
public class EntityMigrationStateMachine {

    private static final Logger log = LoggerFactory.getLogger(EntityMigrationStateMachine.class);

    /**
     * The only class permitted to call {@link #recoverEntityState}. Enforced at runtime by
     * {@link #enforceRecoveryCaller()}.
     */
    // NOTE: importing MigrationRecoveryStateSink directly would create a causality↔persistence
    // dependency cycle (persistence already imports causality). The string is therefore intentional.
    // The companion test EntityMigrationStateMachineTest#recoveryCaller_fqnMatchesMigrationRecoveryStateSink
    // asserts this constant equals MigrationRecoveryStateSink.class.getName() so a rename breaks loudly.
    private static final String RECOVERY_CALLER =
        "com.hellblazer.luciferase.simulation.persistence.MigrationRecoveryStateSink";

    /** Exposed for the rename-guard test only. Do not use in production code. */
    static final String RECOVERY_CALLER_FOR_TEST = RECOVERY_CALLER;

    /**
     * Per-entity migration state tracking.
     */
    private final ConcurrentHashMap<Object, EntityMigrationState> entityStates;

    /**
     * Migrations of an entity rolled back since its last departure or view change: what {@link Configuration#maxRetries} counts.
     */
    private final ConcurrentHashMap<Object, Integer> failedAttempts = new ConcurrentHashMap<>();

    /** Recovered outbound entities a view change has already reported leaving alone. */
    private final Set<Object> reportedRecovered = ConcurrentHashMap.newKeySet();

    /**
     * Migration context per entity (timestamp, source, destination, etc).
     */
    private final ConcurrentHashMap<Object, MigrationContext> migrationContexts;

    /**
     * Reference to view monitor for stability checks.
     */
    private final FirefliesViewMonitor viewMonitor;

    /**
     * Configuration for timeout and rollback behavior (Phase 7D.1 Part 1).
     */
    private final Configuration config;

    /**
     * Metrics: Total state transitions.
     */
    private final AtomicLong totalTransitions;

    /**
     * Metrics: Total rollbacks due to view change.
     */
    private final AtomicLong totalRollbacks;

    /**
     * Metrics: Total failed transitions (invalid or blocked).
     */
    private final AtomicLong totalFailedTransitions;

    /**
     * Metrics: Total timeout-based rollbacks (Phase 7D.1 Part 2).
     */
    private final AtomicLong totalTimeoutRollbacks;

    /**
     * Listeners for state transition notifications (Phase 7D Day 1).
     * Thread-safe collection using CopyOnWriteArrayList for concurrent reads during iteration.
     */
    private final CopyOnWriteArrayList<MigrationStateListener> listeners;

    /**
     * Lock for timeout processing (Luciferase-tmub).
     * Replaced synchronized method with StampedLock for better concurrency control.
     */
    private final StampedLock timeoutLock = new StampedLock();

    /**
     * Clock for deterministic testing.
     */
    private volatile Clock clock = Clock.system();

    /**
     * Set the clock source for deterministic testing.
     */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Context for an entity undergoing migration.
     * Tracks the origin state and timing information for debugging and metrics.
     */
    public static class MigrationContext {
        public final Object entityId;
        public final long startTimeTicks;
        public final EntityMigrationState originState;
        public UUID targetBubble;
        public UUID sourceBubble;

        // Phase 7D.1 Part 1: Wall clock time tracking
        public final long startTimeMs;      // When migration started (wall clock)
        public final long timeoutMs;        // Deadline for migration (wall clock)
        public volatile int retryCount;     // Number of retries attempted

        // Legacy constructor for backward compatibility
        @Deprecated
        public MigrationContext(Object entityId, long startTimeTicks, EntityMigrationState originState, Clock clock) {
            var now = clock.currentTimeMillis();
            this(entityId, startTimeTicks, originState, now, now + 8000L); // Default 8s timeout
        }

        // Phase 7D.1 Part 1: New constructor with wall clock timeout
        public MigrationContext(Object entityId, long startTimeTicks,
                               EntityMigrationState originState,
                               long startTimeMs, long timeoutMs) {
            this.entityId = Objects.requireNonNull(entityId, "entityId must not be null");
            this.startTimeTicks = startTimeTicks;
            this.originState = Objects.requireNonNull(originState, "originState must not be null");
            this.startTimeMs = startTimeMs;
            this.timeoutMs = timeoutMs;
            this.retryCount = 0;
        }

        /**
         * Check if migration has timed out.
         *
         * @param currentTimeMs Current wall clock time in milliseconds
         * @return true if migration has exceeded timeout
         */
        public boolean isTimedOut(long currentTimeMs) {
            return currentTimeMs >= timeoutMs;
        }

        /**
         * Get remaining time until timeout.
         *
         * @param currentTimeMs Current wall clock time in milliseconds
         * @return Remaining milliseconds until timeout (0 if already timed out)
         */
        public long remainingTimeMs(long currentTimeMs) {
            return Math.max(0, timeoutMs - currentTimeMs);
        }

        /**
         * Get elapsed time since migration started.
         *
         * @param currentTimeMs Current wall clock time in milliseconds
         * @return Elapsed milliseconds since start
         */
        public long elapsedTimeMs(long currentTimeMs) {
            return currentTimeMs - startTimeMs;
        }

        /**
         * Format time information for logging.
         *
         * @param currentTimeMs Current wall clock time in milliseconds
         * @return Formatted string with elapsed, remaining, and retry count
         */
        public String formatTimeInfo(long currentTimeMs) {
            return String.format("elapsed=%dms, remaining=%dms, retries=%d",
                elapsedTimeMs(currentTimeMs), remainingTimeMs(currentTimeMs), retryCount);
        }
    }

    /**
     * Result of a state transition attempt.
     */
    public static class TransitionResult {
        public final boolean success;
        public final EntityMigrationState fromState;
        public final EntityMigrationState toState;
        public final String reason;

        private TransitionResult(boolean success, EntityMigrationState fromState, EntityMigrationState toState, String reason) {
            this.success = success;
            this.fromState = fromState;
            this.toState = toState;
            this.reason = reason;
        }

        public static TransitionResult success(EntityMigrationState fromState, EntityMigrationState toState) {
            return new TransitionResult(true, fromState, toState, "Success");
        }

        public static TransitionResult invalid(EntityMigrationState fromState, EntityMigrationState toState) {
            return new TransitionResult(false, fromState, toState, "Invalid transition");
        }

        public static TransitionResult blocked(EntityMigrationState fromState, EntityMigrationState toState, String reason) {
            return new TransitionResult(false, fromState, toState, reason);
        }

        public static TransitionResult notFound(EntityMigrationState requestedState) {
            return new TransitionResult(false, null, requestedState, "Entity not found");
        }
    }

    /**
     * Configuration for EntityMigrationStateMachine (Phase 7D.1 Part 1).
     * Controls timeout behavior, stability requirements, and retry policies.
     */
    public static class Configuration {
        public final boolean requireViewStability;
        public final int rollbackTimeoutTicks;

        // Phase 7D.1 Part 1: Timeout configuration
        public final long migrationTimeoutMs;      // How long migration can take
        public final int minStabilityTicks;        // Minimum stability ticks
        public final boolean enableTimeoutRollback; // Enable timeout-based rollback
        public final int maxRetries;               // Max retry attempts

        public Configuration(boolean requireViewStability, int rollbackTimeoutTicks,
                            long migrationTimeoutMs, int minStabilityTicks,
                            boolean enableTimeoutRollback, int maxRetries) {
            this.requireViewStability = requireViewStability;
            this.rollbackTimeoutTicks = rollbackTimeoutTicks;
            this.migrationTimeoutMs = migrationTimeoutMs;
            this.minStabilityTicks = minStabilityTicks;
            this.enableTimeoutRollback = enableTimeoutRollback;
            this.maxRetries = maxRetries;
        }

        /**
         * Default configuration (balanced settings).
         */
        public static Configuration defaultConfig() {
            return new Configuration(true, 100, 8000L, 3, true, 3);
        }

        /**
         * Aggressive configuration (shorter timeouts, fewer retries).
         */
        public static Configuration aggressive() {
            return new Configuration(true, 50, 2000L, 2, true, 2);
        }

        /**
         * Conservative configuration (longer timeouts, more retries).
         */
        public static Configuration conservative() {
            return new Configuration(true, 200, 15000L, 5, true, 5);
        }

        /**
         * Adaptive configuration based on observed latency.
         *
         * @param observedLatencyMs Observed network latency in milliseconds
         * @return Configuration with timeout scaled to 10x latency (min 2000ms)
         */
        public static Configuration adaptive(long observedLatencyMs) {
            var timeout = Math.max(2000L, observedLatencyMs * 10);
            return new Configuration(true, 100, timeout, 3, true, 3);
        }

        /**
         * Builder for custom configurations.
         */
        public static class Builder {
            private boolean requireViewStability = true;
            private int rollbackTimeoutTicks = 100;
            private long migrationTimeoutMs = 8000L;
            private int minStabilityTicks = 3;
            private boolean enableTimeoutRollback = true;
            private int maxRetries = 3;

            public Builder requireViewStability(boolean value) {
                this.requireViewStability = value;
                return this;
            }

            public Builder rollbackTimeoutTicks(int value) {
                this.rollbackTimeoutTicks = value;
                return this;
            }

            public Builder migrationTimeoutMs(long value) {
                this.migrationTimeoutMs = value;
                return this;
            }

            public Builder minStabilityTicks(int value) {
                this.minStabilityTicks = value;
                return this;
            }

            public Builder enableTimeoutRollback(boolean value) {
                this.enableTimeoutRollback = value;
                return this;
            }

            public Builder maxRetries(int value) {
                this.maxRetries = value;
                return this;
            }

            public Configuration build() {
                return new Configuration(requireViewStability, rollbackTimeoutTicks,
                    migrationTimeoutMs, minStabilityTicks, enableTimeoutRollback, maxRetries);
            }
        }

        public static Builder builder() {
            return new Builder();
        }
    }

    /**
     * Create EntityMigrationStateMachine with Fireflies view monitor and default configuration.
     *
     * @param viewMonitor FirefliesViewMonitor for stability checks
     */
    public EntityMigrationStateMachine(FirefliesViewMonitor viewMonitor) {
        this(viewMonitor, Configuration.defaultConfig());
    }

    /**
     * Create EntityMigrationStateMachine with an injected clock (Luciferase-ml7kc).
     * Preferred over {@link #setClock(Clock)} so time is deterministic from construction.
     *
     * @param viewMonitor FirefliesViewMonitor for stability checks
     * @param config      Configuration for timeout and rollback behavior
     * @param clock       Clock providing migration timestamps (deterministic in tests)
     */
    public EntityMigrationStateMachine(FirefliesViewMonitor viewMonitor, Configuration config, Clock clock) {
        this(viewMonitor, config);
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Create EntityMigrationStateMachine with Fireflies view monitor and custom configuration.
     *
     * @param viewMonitor FirefliesViewMonitor for stability checks
     * @param config Configuration for timeout and rollback behavior
     */
    public EntityMigrationStateMachine(FirefliesViewMonitor viewMonitor, Configuration config) {
        this.viewMonitor = Objects.requireNonNull(viewMonitor, "viewMonitor must not be null");
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.entityStates = new ConcurrentHashMap<>();
        this.migrationContexts = new ConcurrentHashMap<>();
        this.totalTransitions = new AtomicLong(0L);
        this.totalRollbacks = new AtomicLong(0L);
        this.totalFailedTransitions = new AtomicLong(0L);
        this.totalTimeoutRollbacks = new AtomicLong(0L);
        this.listeners = new CopyOnWriteArrayList<>();
        log.debug("EntityMigrationStateMachine created with config: timeout={}ms, maxRetries={}",
                 config.migrationTimeoutMs, config.maxRetries);
    }

    /**
     * Add a listener for state transition notifications (Phase 7D Day 1).
     *
     * @param listener Listener to register (must not be null)
     * @throws NullPointerException if listener is null
     */
    public void addListener(MigrationStateListener listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        listeners.add(listener);
        log.debug("Listener added: {}", listener.getClass().getSimpleName());
    }

    /**
     * Remove a listener from state transition notifications (Phase 7D Day 1).
     *
     * @param listener Listener to remove
     */
    public void removeListener(MigrationStateListener listener) {
        listeners.remove(listener);
        log.debug("Listener removed: {}", listener == null ? "null" : listener.getClass().getSimpleName());
    }

    /**
     * Get unmodifiable set of registered listeners (Phase 7D Day 1).
     *
     * @return Unmodifiable set of listeners
     */
    public Set<MigrationStateListener> getListeners() {
        return Collections.unmodifiableSet(new HashSet<>(listeners));
    }

    /**
     * Get count of registered listeners (Phase 7D Day 1).
     *
     * @return Number of listeners
     */
    public int getListenerCount() {
        return listeners.size();
    }

    /**
     * Initialize entity to OWNED state.
     *
     * @param entityId Entity to initialize
     */
    public void initializeOwned(Object entityId) {
        Objects.requireNonNull(entityId, "entityId must not be null");
        entityStates.putIfAbsent(entityId, EntityMigrationState.OWNED);
    }

    /**
     * Directly set entity state during crash recovery, bypassing normal transition guards.
     *
     * <p><strong>RECOVERY-PATH ONLY.</strong> This method must only be called from
     * {@code com.hellblazer.luciferase.simulation.persistence.MigrationRecoveryStateSink}
     * during WAL replay before the view is formed.  All other callers are defects: the
     * method bypasses the view-stability guard and listener dispatch that
     * {@link #transition} enforces, so calling it on a live FSM silently corrupts
     * ownership invariants.
     *
     * <p>A runtime guard enforces this restriction: any caller outside
     * {@code MigrationRecoveryStateSink} receives an {@link IllegalCallerException}
     * immediately, regardless of test or production context.
     *
     * <p>Normal state transitions must always go through {@link #transition}.
     *
     * <p>If {@code state} is {@code null} the entity is removed from the tracking map
     * (equivalent to "was never tracked on this node").
     *
     * @param entityId recovered entity identifier (same type used at insert time)
     * @param state    state to forcibly set, or {@code null} to remove
     * @throws IllegalCallerException if the immediate caller is not
     *                                {@code MigrationRecoveryStateSink}
     */
    public void recoverEntityState(Object entityId, EntityMigrationState state) {
        enforceRecoveryCaller();
        Objects.requireNonNull(entityId, "entityId must not be null");
        if (state == null) {
            entityStates.remove(entityId);
            reportedRecovered.remove(entityId); // if it is recovered again, that is a new thing to report
        } else {
            entityStates.put(entityId, state);
        }
        log.debug("Recovery: set entity {} to state {}", entityId, state);
    }

    /**
     * Guard for {@link #recoverEntityState}: throws {@link IllegalCallerException} if the
     * first caller outside {@code EntityMigrationStateMachine} is not
     * {@code MigrationRecoveryStateSink}.
     *
     * <p>Uses {@link StackWalker} to inspect the call stack, filtering out all frames
     * whose declaring class is {@code EntityMigrationStateMachine} (this class, plus any
     * lambda or method-reference synthetic frames the JVM inserts for internal dispatch).
     * The first remaining frame is the external caller. This is robust to any number of
     * internal frames and tolerates lambda/stream/method-ref dispatch from the recovery
     * path — unlike a fixed {@code skip(N)} which breaks if a synthetic frame shifts the
     * depth.
     */
    private static void enforceRecoveryCaller() {
        var caller = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                                .walk(frames -> frames
                                    .filter(f -> !f.getDeclaringClass().equals(EntityMigrationStateMachine.class))
                                    .findFirst())
                                .map(f -> f.getDeclaringClass().getName())
                                .orElse("<unknown>");
        if (!RECOVERY_CALLER.equals(caller)) {
            throw new IllegalCallerException(
                "recoverEntityState is reserved for crash-recovery replay only. "
                + "Caller must be MigrationRecoveryStateSink; actual caller: " + caller
                + ". Use EntityMigrationStateMachine.transition() for all live FSM changes.");
        }
    }

    /**
     * Attempt a state transition for an entity.
     *
     * @param entityId Entity to transition
     * @param newState Target state
     * @return TransitionResult indicating success/failure and reason. A transition to ROLLBACK_OWNED that succeeds
     *         leaves the entity OWNED by the time it returns: see {@link #completeRollback}
     */
    public TransitionResult transition(Object entityId, EntityMigrationState newState) {
        return transition(entityId, null, 0L, newState);
    }

    /**
     * Whether the entity has used up its retries. An entity may start {@code 1 + maxRetries} migrations that are
     * rolled back; after that {@code OWNED -> MIGRATING_OUT} is refused and it stays {@code OWNED}. A view change
     * (the destination may be gone, or back), a departure that holds, and {@link #resetRetries} start the
     * count afresh. A rollback caused by a view change is not counted.
     */
    public boolean retriesExhausted(Object entityId) {
        return failedAttempts.getOrDefault(entityId, 0) > config.maxRetries;
    }

    /** Let an entity that has used up its retries migrate again. */
    public void resetRetries(Object entityId) {
        failedAttempts.remove(entityId);
    }

    /**
     * Abandon one migration that is past its deadline on this state machine's clock: MIGRATING_OUT rolls back to the
     * source (ROLLBACK_OWNED, then OWNED) and MIGRATING_IN is abandoned (GHOST), since the source still owns the
     * entity. An entity that is no longer in transition, or whose deadline has not passed, is left alone: a migration
     * that departed since {@link #checkTimeouts()} reported it must not be taken back. Counted in
     * {@link #getTotalTimeoutRollbacks()} when it commits.
     *
     * @param entityId Entity whose migration timed out
     * @return the outcome; unsuccessful when there was no timed-out migration
     */
    public TransitionResult rollbackTimedOut(Object entityId) {
        return rollbackTimedOut(entityId, clock.currentTimeMillis());
    }

    private TransitionResult rollbackTimedOut(Object entityId, long now) {
        var state = getState(entityId);
        if (state == null) {
            return TransitionResult.notFound(EntityMigrationState.ROLLBACK_OWNED);
        }
        if (!state.isInTransition()) {
            return TransitionResult.blocked(state, EntityMigrationState.ROLLBACK_OWNED, "Not in a migration");
        }
        var result = transition(entityId, state, now,
                                state == EntityMigrationState.MIGRATING_IN ? EntityMigrationState.GHOST
                                                                           : EntityMigrationState.ROLLBACK_OWNED);
        if (result.success) {
            totalTimeoutRollbacks.incrementAndGet();
        }
        return result;
    }

    /**
     * @param expected the state the entity must still be in, its migration past its deadline at {@code now}; or null
     *                 to move it from whatever state it is in
     */
    private TransitionResult transition(Object entityId, EntityMigrationState expected, long now,
                                        EntityMigrationState newState) {
        Objects.requireNonNull(entityId, "entityId must not be null");
        Objects.requireNonNull(newState, "newState must not be null");

        // Atomic read-validate-write to enforce the single-owner invariant. The entire
        // current-state read, transition validation, view-stability check, and state write
        // execute under ConcurrentHashMap's per-key bin lock inside compute(), so two
        // concurrent transitions on the same entity can never both observe the same
        // currentState and both commit (Luciferase-umqlt).
        var outcome = new TransitionOutcome();
        entityStates.compute(entityId, (id, currentState) -> {
            if (currentState == null) {
                outcome.result = TransitionResult.notFound(newState);
                return null; // leave absent
            }

            if (expected != null) {
                if (currentState != expected) {
                    outcome.result = TransitionResult.blocked(currentState, newState, "No longer " + expected);
                    return currentState; // no change
                }
                var context = migrationContexts.get(id);
                if (context == null || !context.isTimedOut(now)) {
                    outcome.result = TransitionResult.blocked(currentState, newState, "Not timed out");
                    return currentState; // no change
                }
            }

            if (!isValidTransition(currentState, newState)) {
                outcome.result = TransitionResult.invalid(currentState, newState);
                return currentState; // no change
            }

            // Check view stability if this specific transition requires it (TOCTOU race prevention - Luciferase-yag5).
            // Performed inside compute() so the stability decision and the state write are atomic.
            if (requiresViewStabilityForTransition(currentState, newState)) {
                var stabilityCheck = viewMonitor.checkStability();
                if (!stabilityCheck.stable()) {
                    outcome.result = TransitionResult.blocked(currentState, newState, "View not stable");
                    outcome.blockedDebug = "Transition blocked: view not stable";
                    return currentState; // no change
                }

                var currentViewId = viewMonitor.getCurrentViewId();
                if (stabilityCheck.viewId() != null && !stabilityCheck.viewId().equals(currentViewId)) {
                    outcome.result = TransitionResult.blocked(currentState, newState, "View changed during preparation");
                    outcome.blockedDebug = "Transition blocked: view changed during prep";
                    return currentState; // no change
                }
            }

            if (currentState == EntityMigrationState.OWNED && newState == EntityMigrationState.MIGRATING_OUT
                && retriesExhausted(id)) {
                outcome.result = TransitionResult.blocked(currentState, newState, "Retry limit reached");
                return currentState; // no change
            }

            // Commit: this is the single winning transition for this currentState. The context changes with the
            // state, under the same lock, so no other transition of this entity can come between them.
            if (newState.isInTransition()) {
                var startTimeMs = clock.currentTimeMillis();
                var timeoutMs = startTimeMs + config.migrationTimeoutMs;
                migrationContexts.putIfAbsent(id, new MigrationContext(id, 0L, currentState, startTimeMs, timeoutMs));
            } else {
                // Contexts would otherwise pile up for ROLLBACK_OWNED, GHOST, DEPARTED, OWNED
                migrationContexts.remove(id);
            }
            outcome.fromState = currentState;
            outcome.committed = true;
            outcome.result = TransitionResult.success(currentState, newState);
            return newState;
        });

        // Side effects performed outside the compute() lambda (metrics, context map, listeners)
        // to avoid running them under the bin lock and to keep the lambda re-entrancy-safe.
        if (outcome.committed) {
            totalTransitions.incrementAndGet();

            if (newState == EntityMigrationState.ROLLBACK_OWNED) {
                if (failedAttempts.merge(entityId, 1, Integer::sum) == config.maxRetries + 1) {
                    log.warn("{} has had {} migrations rolled back and stays OWNED until a view change or "
                             + "resetRetries()", entityId, config.maxRetries + 1);
                }
            }

            log.debug("Transition: {} {} -> {}", entityId, outcome.fromState, newState);
            notifyListeners(entityId, outcome.fromState, newState, outcome.result);
            if (newState == EntityMigrationState.ROLLBACK_OWNED) {
                completeRollback(entityId);
            } else if (newState == EntityMigrationState.DEPARTED
                       && getState(entityId) == EntityMigrationState.DEPARTED) {
                // Only once the listeners have let it stand: one of them may have taken it back
                failedAttempts.remove(entityId);
            } else if (newState == EntityMigrationState.GHOST && outcome.fromState == EntityMigrationState.DEPARTED) {
                // A departure that held, moved on by a listener before it could be seen at rest above
                failedAttempts.remove(entityId);
            }
        } else {
            totalFailedTransitions.incrementAndGet();
            if (outcome.blockedDebug != null) {
                log.debug("{} for {} -> {}", outcome.blockedDebug, outcome.result.fromState, newState);
            }
            notifyListeners(entityId, outcome.result.fromState, newState, outcome.result);
        }
        return outcome.result;
    }

    /**
     * The automatic ROLLBACK_OWNED -&gt; OWNED step, taken once the listeners have been told of the rollback, so that
     * the entity is owned again and can migrate again. Does nothing if a listener has already taken it.
     */
    private void completeRollback(Object entityId) {
        if (entityStates.replace(entityId, EntityMigrationState.ROLLBACK_OWNED, EntityMigrationState.OWNED)) {
            totalTransitions.incrementAndGet();
            log.debug("Transition: {} ROLLBACK_OWNED -> OWNED", entityId);
            notifyListeners(entityId, EntityMigrationState.ROLLBACK_OWNED, EntityMigrationState.OWNED,
                            TransitionResult.success(EntityMigrationState.ROLLBACK_OWNED, EntityMigrationState.OWNED));
        }
    }

    /**
     * Mutable holder for capturing the result of an atomic {@link #transition} compute() lambda
     * so that side effects (metrics, listener notifications, context updates) can be performed
     * outside the ConcurrentHashMap bin lock.
     */
    private static final class TransitionOutcome {
        TransitionResult result;
        EntityMigrationState fromState;
        boolean committed;
        String blockedDebug;
    }

    /**
     * Called when cluster view changes.
     * Rolls back any MIGRATING_OUT entities to ROLLBACK_OWNED, and from there to OWNED once the listeners have been
     * told. Converts MIGRATING_IN entities to GHOST. Every entity's retry count starts again.
     * <p>
     * A MIGRATING_OUT entity with no migration context is left as it is: it was recovered from a log, the destination
     * may already hold it, and which of the two owns it has not been decided.
     * <p>
     * Each entity's state and context change together under its own lock, so a commit that lands during the view change
     * either happens first, and the entity is not rolled back, or is refused after.
     */
    public void onViewChange() {
        record Change(Object entityId, EntityMigrationState from, EntityMigrationState to) {
        }
        // One notification per entity, with its identity: listeners would otherwise have to infer which entities to
        // abort from their own maps, and could miss one entering PREPARE_SENT concurrently (Luciferase-0frcy.61)
        var changes = new ArrayList<Change>();
        var recovered = new ArrayList<Object>();
        failedAttempts.clear();

        for (var key : entityStates.keySet()) {
            entityStates.computeIfPresent(key, (entityId, state) -> {
                var next = switch (state) {
                    case MIGRATING_OUT -> migrationContexts.containsKey(entityId) ? EntityMigrationState.ROLLBACK_OWNED
                                                                                  : null;
                    case MIGRATING_IN -> EntityMigrationState.GHOST;
                    default -> null;
                };
                if (next == null) {
                    if (state == EntityMigrationState.MIGRATING_OUT) {
                        recovered.add(entityId);
                    }
                    return state;
                }
                // The migration is over: its deadline must not be inherited by the entity's next one
                migrationContexts.remove(entityId);
                changes.add(new Change(entityId, state, next));
                return next;
            });
        }

        for (var entityId : recovered) {
            if (reportedRecovered.add(entityId)) {
                log.warn("View change: {} was recovered in MIGRATING_OUT and is left there; whether its destination "
                         + "holds it is not known", entityId);
            }
        }

        var rolledBackCount = 0;
        var ghostCount = 0;
        for (var change : changes) {
            if (change.to() == EntityMigrationState.ROLLBACK_OWNED) {
                rolledBackCount++;
                totalRollbacks.incrementAndGet();
            } else {
                ghostCount++;
            }
            log.info("View change: {} {} -> {}", change.entityId(), change.from(), change.to());
        }
        for (var change : changes) {
            notifyListeners(change.entityId(), change.from(), change.to(),
                            TransitionResult.success(change.from(), change.to()));
        }

        // Notify listeners once with aggregate counts (Phase 7D Day 1)
        notifyViewChangeRollback(rolledBackCount, ghostCount);

        for (var change : changes) {
            if (change.to() == EntityMigrationState.ROLLBACK_OWNED) {
                completeRollback(change.entityId());
            }
        }
    }

    /**
     * Check if transition is valid according to state machine rules.
     *
     * @param currentState Current state
     * @param newState Target state
     * @return true if transition is allowed
     */
    private boolean isValidTransition(EntityMigrationState currentState, EntityMigrationState newState) {
        return switch (currentState) {
            case OWNED ->
                newState == EntityMigrationState.MIGRATING_OUT;  // Owner can start migration

            case MIGRATING_OUT ->
                newState == EntityMigrationState.DEPARTED ||     // Migration success
                newState == EntityMigrationState.ROLLBACK_OWNED; // Migration failed

            case DEPARTED ->
                newState == EntityMigrationState.GHOST ||        // Leave cluster, become ghost
                newState == EntityMigrationState.ROLLBACK_OWNED; // Commit-phase failure: source re-owns
                                                                 // the entity that never committed at
                                                                 // the target (MigrationCoordinator
                                                                 // compensation path).
            // RDR-019 gate S1 (Luciferase-ybipo) — ACCEPTED GAP, decision B: there is deliberately NO
            // null->GHOST transition. The DEPARTED->GHOST forward path requires the entity to be tracked
            // as DEPARTED; transition() short-circuits to notFound for an untracked (null) entity, by the
            // single-owner invariant (this node must not transition an entity it does not track). After
            // Phase 2 compaction prunes a committed DEPARTURE+COMMIT pair, getState(id)==null on restart,
            // so a post-restart DEPARTED->GHOST for that entity is not reconstructible via the FSM. This is
            // benign: the entity is owned at the TARGET (no ownership violation) — only source-side ghost
            // adjacency tracking is lost, and that is re-derivable by the neighbor layer, not load-bearing
            // on FSM bookkeeping. CONSTRAINT for P2.3 compaction: the prune watermark MUST be conservative
            // enough that recently-departed, still-adjacent entities (which may still ghost) are not pruned.
            // Tracked follow-up: Luciferase-gg28h.

            case GHOST ->
                newState == EntityMigrationState.MIGRATING_IN;   // Start incoming migration

            case MIGRATING_IN ->
                newState == EntityMigrationState.OWNED ||        // Accept incoming
                newState == EntityMigrationState.GHOST;          // Reject/timeout

            case ROLLBACK_OWNED ->
                newState == EntityMigrationState.OWNED;          // Automatic recovery

            default -> false;
        };
    }

    /**
     * Check if a specific transition requires view stability.
     * Only MIGRATING_OUT->DEPARTED and MIGRATING_IN->OWNED require stable view.
     *
     * @param currentState Current state
     * @param newState Target state
     * @return true if transition requires view stability
     */
    private boolean requiresViewStabilityForTransition(EntityMigrationState currentState, EntityMigrationState newState) {
        return (currentState == EntityMigrationState.MIGRATING_OUT && newState == EntityMigrationState.DEPARTED) ||
               (currentState == EntityMigrationState.MIGRATING_IN && newState == EntityMigrationState.OWNED);
    }


    /**
     * Get current state of entity.
     *
     * @param entityId Entity to query
     * @return Current state, or null if entity not tracked
     */
    public EntityMigrationState getState(Object entityId) {
        Objects.requireNonNull(entityId, "entityId must not be null");
        return entityStates.get(entityId);
    }

    /**
     * Get all entities in a specific state.
     *
     * @param state State to filter by
     * @return Set of entities in that state
     */
    public Set<Object> getEntitiesInState(EntityMigrationState state) {
        Objects.requireNonNull(state, "state must not be null");
        return entityStates.entrySet().stream()
            .filter(e -> e.getValue() == state)
            .map(Map.Entry::getKey)
            .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Atomic snapshot of entity counts across all states.
     * <p>
     * Provides consistent view of entity distribution without race conditions.
     * Uses ConcurrentHashMap's atomic snapshot guarantee via copy constructor.
     * <p>
     * <b>Thread Safety</b>: Lock-free, uses ConcurrentHashMap snapshot semantics.
     * <p>
     * <b>Pattern</b>: Similar to RecoveryState in CrossProcessMigration (Phase 2C).
     *
     * @param owned Count of entities in OWNED state
     * @param migratingOut Count of entities in MIGRATING_OUT state
     * @param departed Count of entities in DEPARTED state
     * @param migratingIn Count of entities in MIGRATING_IN state
     * @param ghost Count of entities in GHOST state
     * @param rollbackOwned Count of entities in ROLLBACK_OWNED state (transient recovery state)
     * @param total Total entity count across all states (sum of above)
     */
    public record StateCounts(
        int owned,
        int migratingOut,
        int departed,
        int migratingIn,
        int ghost,
        int rollbackOwned,
        int total
    ) {
        /**
         * Validate invariant: total equals sum of individual state counts.
         */
        public StateCounts {
            int sum = owned + migratingOut + departed + migratingIn + ghost + rollbackOwned;
            if (total != sum) {
                throw new IllegalArgumentException(
                    String.format("Invariant violated: total=%d != sum=%d (owned=%d, migratingOut=%d, departed=%d, migratingIn=%d, ghost=%d, rollbackOwned=%d)",
                                 total, sum, owned, migratingOut, departed, migratingIn, ghost, rollbackOwned)
                );
            }
        }
    }

    /**
     * Get atomic snapshot of entity counts across all states.
     * <p>
     * Returns consistent view of entity distribution at a single point in time.
     * Avoids race conditions that occur when calling getEntitiesInState() multiple
     * times (entities can transition between calls).
     * <p>
     * <b>Implementation</b>: Uses ConcurrentHashMap's atomic snapshot via copy constructor.
     * The copied map provides consistent view of all entries without blocking writers.
     * <p>
     * <b>Pattern</b>: Follows RecoveryState pattern from CrossProcessMigration.getRecoveryState()
     * (Phase 2C), which also provides atomic multi-field snapshots.
     * <p>
     * <b>Performance</b>: O(n) copy operation where n = entity count. Lock-free, no contention
     * with state transitions.
     *
     * @return Atomic snapshot of entity counts
     */
    public StateCounts getStateCounts() {
        // ConcurrentHashMap guarantees atomic snapshot when copied
        var snapshot = new HashMap<>(entityStates);

        int ownedCount = 0;
        int migratingOutCount = 0;
        int departedCount = 0;
        int migratingInCount = 0;
        int ghostCount = 0;
        int rollbackOwnedCount = 0;

        for (var state : snapshot.values()) {
            switch (state) {
                case OWNED -> ownedCount++;
                case MIGRATING_OUT -> migratingOutCount++;
                case DEPARTED -> departedCount++;
                case MIGRATING_IN -> migratingInCount++;
                case GHOST -> ghostCount++;
                case ROLLBACK_OWNED -> rollbackOwnedCount++;
            }
        }

        int total = snapshot.size();
        return new StateCounts(ownedCount, migratingOutCount, departedCount,
                              migratingInCount, ghostCount, rollbackOwnedCount, total);
    }

    /**
     * Reset all state (for testing or recovery).
     * WARNING: Clears all tracking.
     */
    public void reset() {
        entityStates.clear();
        migrationContexts.clear();
        failedAttempts.clear();
        reportedRecovered.clear();
        totalTransitions.set(0L);
        totalRollbacks.set(0L);
        totalFailedTransitions.set(0L);
        totalTimeoutRollbacks.set(0L);
        log.debug("EntityMigrationStateMachine reset");
    }

    /**
     * Get total state transitions since creation.
     *
     * @return Total transitions count
     */
    public long getTotalTransitions() {
        return totalTransitions.get();
    }

    /**
     * Get total rollbacks due to view changes.
     *
     * @return Total rollbacks count
     */
    public long getTotalRollbacks() {
        return totalRollbacks.get();
    }

    /**
     * Get total failed transition attempts.
     *
     * @return Total failed transitions
     */
    public long getTotalFailedTransitions() {
        return totalFailedTransitions.get();
    }

    /**
     * Get number of entities currently tracked.
     *
     * @return Entity count
     */
    public int getEntityCount() {
        return entityStates.size();
    }

    /**
     * Get number of entities in migration (MIGRATING_IN or MIGRATING_OUT).
     *
     * @return Count of entities in transition
     */
    public int getEntitiesInMigration() {
        return (int) entityStates.values().stream()
            .filter(EntityMigrationState::isInTransition)
            .count();
    }

    /**
     * Get migration context for an entity (Phase 7D.1 Part 1).
     *
     * @param entityId Entity to query
     * @return Migration context, or null if entity not in migration
     */
    public MigrationContext getMigrationContext(Object entityId) {
        Objects.requireNonNull(entityId, "entityId must not be null");
        return migrationContexts.get(entityId);
    }

    /**
     * Get total number of timeout-based rollbacks (Phase 7D.1 Part 2).
     *
     * @return Total timeout rollbacks
     */
    public long getTotalTimeoutRollbacks() {
        return totalTimeoutRollbacks.get();
    }

    /**
     * Check for timed-out migrations against this state machine's own clock (Luciferase-8znoq.72).
     * Migrations are stamped with that clock when they start, so this is the call to use in production:
     * a caller-supplied time can come from a different time base than the stamps.
     *
     * @return List of entity IDs that have timed out (unmodifiable)
     */
    public List<Object> checkTimeouts() {
        return checkTimeouts(clock.currentTimeMillis());
    }

    /**
     * Check for timed-out migrations (Phase 7D.1 Part 2).
     * Only checks entities in transitional states (MIGRATING_OUT, MIGRATING_IN).
     * <p>
     * {@code currentTimeMs} must come from the same time base as the clock that stamped the migrations.
     * Prefer {@link #checkTimeouts()}, which reads that clock.
     *
     * @param currentTimeMs Current wall clock time in milliseconds
     * @return List of entity IDs that have timed out (unmodifiable)
     */
    public List<Object> checkTimeouts(long currentTimeMs) {
        if (!config.enableTimeoutRollback) {
            return List.of();
        }

        var timedOut = new ArrayList<Object>();

        for (var entry : migrationContexts.entrySet()) {
            var entityId = entry.getKey();
            var context = entry.getValue();
            var state = entityStates.get(entityId);

            // Only check entities in transitional states that have contexts
            if (state != null && state.isInTransition() && context != null &&
                context.isTimedOut(currentTimeMs)) {
                timedOut.add(entityId);
            }
        }

        return List.copyOf(timedOut);  // Return unmodifiable list
    }

    /**
     * Process timed-out entities by triggering appropriate rollback (Phase 7D.1 Part 2, Luciferase-tmub).
     *
     * Timeout handling ({@link #rollbackTimedOut}):
     * - MIGRATING_OUT state -> transition to ROLLBACK_OWNED, then OWNED
     * - MIGRATING_IN state -> transition to GHOST
     * <p>
     * Synchronization: Uses StampedLock write lock for exclusive access during timeout processing.
     * Replaced synchronized keyword to allow more flexible locking patterns in future.
     *
     * @param currentTimeMs Current wall clock time in milliseconds
     * @return Number of entities rolled back
     */
    public int processTimeouts(long currentTimeMs) {
        // Luciferase-0frcy.17: collect the timed-out entity IDs UNDER the lock, then release it
        // BEFORE driving any transition. transition() calls notifyListeners() synchronously
        // (GhostStateListener, MigrationCoordinator, ...); previously those listener callbacks ran
        // while the write lock was held, so a blocking listener (I/O, another lock) would pin the
        // lock indefinitely. The lock only ever gated concurrent processTimeouts() calls — it
        // provides no inter-path protection — so narrowing its scope to the snapshot keeps that
        // mutual exclusion while removing the lock-held-across-callback inversion.
        List<Object> timedOut;
        long stamp = timeoutLock.writeLock();
        try {
            timedOut = checkTimeouts(currentTimeMs);
        } finally {
            timeoutLock.unlockWrite(stamp);
        }

        int rolledBack = 0;

        for (var entityId : timedOut) {
            try {
                // Capture context before transition (it gets cleared during transition)
                var context = getMigrationContext(entityId);
                var elapsedMs = context != null ? context.elapsedTimeMs(currentTimeMs) : -1;

                var result = rollbackTimedOut(entityId, currentTimeMs);
                if (result.success) {
                    rolledBack++;
                    log.info("Timeout rollback: {} from {} to {} ({}ms elapsed)",
                             entityId, result.fromState, result.toState, elapsedMs);
                } else {
                    log.warn("Failed to rollback {}: {}", entityId, result.reason);
                }
            } catch (Exception e) {
                log.error("Error processing timeout for entity {}", entityId, e);
            }
        }

        return rolledBack;
    }

    /**
     * Notify all registered listeners of state transition (Phase 7D Day 1).
     *
     * @param entityId Entity that transitioned
     * @param fromState Previous state
     * @param toState New state
     * @param result Transition result
     */
    private void notifyListeners(Object entityId, EntityMigrationState fromState,
                                EntityMigrationState toState, TransitionResult result) {
        for (var listener : listeners) {
            try {
                listener.onEntityStateTransition(entityId, fromState, toState, result);
            } catch (Exception e) {
                log.error("Listener {} threw exception during transition notification: {}",
                         listener.getClass().getSimpleName(), e.getMessage(), e);
            }
        }
    }

    /**
     * Notify all registered listeners of view change rollback (Phase 7D Day 1).
     *
     * @param rolledBackCount Number of entities rolled back to ROLLBACK_OWNED
     * @param ghostCount Number of entities converted to GHOST
     */
    private void notifyViewChangeRollback(int rolledBackCount, int ghostCount) {
        for (var listener : listeners) {
            try {
                listener.onViewChangeRollback(rolledBackCount, ghostCount);
            } catch (Exception e) {
                log.error("Listener {} threw exception during view change notification: {}",
                         listener.getClass().getSimpleName(), e.getMessage(), e);
            }
        }
    }

    @Override
    public String toString() {
        return String.format(
            "EntityMigrationStateMachine{entities=%d, inMigration=%d, transitions=%d, rollbacks=%d, failed=%d}",
            getEntityCount(), getEntitiesInMigration(),
            totalTransitions.get(), totalRollbacks.get(), totalFailedTransitions.get()
        );
    }
}
