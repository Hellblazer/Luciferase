/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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

package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.simulation.von.transport.LogText;
import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Layer 1 Causality component for ghost lifecycle state transitions (M2 Phase 2).
 * <p>
 * GhostLifecycleStateMachine manages ghost entity lifecycle independently of physics (dead reckoning)
 * or VON integration concerns. It provides pure state transition logic:
 * <ul>
 *   <li>State transitions: CREATED → ACTIVE → STALE → EXPIRED</li>
 *   <li>TTL management (configurable, default 500ms)</li>
 *   <li>Staleness detection (configurable threshold, default 300ms — intentionally less than TTL
 *       so STALE is a true warning state before EXPIRED)</li>
 *   <li>Thread-safe concurrent operations (ConcurrentHashMap)</li>
 *   <li>Clock injection for deterministic testing</li>
 *   <li>Metrics hooks (optional callback interface)</li>
 * </ul>
 * <p>
 * <strong>State Transitions:</strong>
 * <pre>
 * CREATED → ACTIVE (on first update)
 * ACTIVE → STALE (when lastUpdate + stalenessThreshold < currentTime)
 * STALE → EXPIRED (when lastUpdate + TTL < currentTime)
 * EXPIRED → removed (cleanup via expireStaleGhosts)
 * </pre>
 * <p>
 * <strong>Architecture Alignment (M1 ADR):</strong>
 * <ul>
 *   <li>Layer 1 Causality: Pure state transitions without side effects</li>
 *   <li>No physics (dead reckoning belongs in GhostStateManager)</li>
 *   <li>No VON integration (ExternalBubbleTracker belongs in BubbleGhostManager)</li>
 *   <li>Thread-safe: ConcurrentHashMap pattern from B2</li>
 * </ul>
 * <p>
 * <strong>Usage Example:</strong>
 * <pre>
 * var lifecycle = new GhostLifecycleStateMachine();
 * lifecycle.setClock(testClock); // Optional: for deterministic testing
 *
 * // Create ghost
 * lifecycle.onCreate(entityId, sourceBubbleId, timestamp);
 *
 * // Update ghost (CREATED → ACTIVE)
 * lifecycle.onUpdate(entityId, timestamp);
 *
 * // Check staleness
 * if (lifecycle.isStale(entityId, currentTime)) {
 *     // Handle stale ghost
 * }
 *
 * // Expire stale ghosts
 * int expiredCount = lifecycle.expireStaleGhosts(currentTime);
 * </pre>
 *
 * @author hal.hildebrand
 */
public class GhostLifecycleStateMachine {

    private static final Logger log = LoggerFactory.getLogger(GhostLifecycleStateMachine.class);

    /**
     * Default TTL in milliseconds (500ms, matching GhostCullPolicy and GhostBoundarySync).
     */
    public static final long DEFAULT_TTL_MS = 500L;

    /**
     * Default staleness threshold in milliseconds (300ms).
     * <p>
     * The staleness threshold is intentionally less than the TTL (500ms) so that STALE
     * functions as a genuine warning state: a ghost is STALE (no recent update) for the
     * 300–500ms window before it becomes EXPIRED and is removed.  Setting this equal to
     * the TTL would collapse the warning window to zero — STALE and EXPIRED would fire
     * at the same instant, defeating the purpose of the state.
     */
    public static final long DEFAULT_STALENESS_THRESHOLD_MS = 300L;

    /**
     * Ghost lifecycle state enum.
     */
    public enum State {
        /** Ghost just created, waiting for first update */
        CREATED,
        /** Ghost actively receiving updates */
        ACTIVE,
        /** Ghost hasn't received updates within staleness threshold (warning state) */
        STALE,
        /** Ghost exceeded TTL, ready for removal */
        EXPIRED
    }

    /**
     * Per-ghost lifecycle state tracking.
     *
     * @param entityId       Entity identifier
     * @param state          Current lifecycle state
     * @param createdAt      When ghost was first created (milliseconds)
     * @param lastUpdateAt   When ghost was last updated (milliseconds)
     * @param sourceBubbleId Source bubble that owns this ghost
     */
    public record GhostLifecycleState(
        String entityId,
        State state,
        long createdAt,
        long lastUpdateAt,
        UUID sourceBubbleId
    ) {
    }

    /**
     * Optional metrics callback interface for lifecycle events.
     */
    public interface GhostLifecycleMetrics {
        /**
         * Called when a ghost is created.
         *
         * @param entityId Entity that was created
         */
        void onGhostCreated(String entityId);

        /**
         * Called when a ghost is updated.
         *
         * @param entityId Entity that was updated
         */
        void onGhostUpdated(String entityId);

        /**
         * Called when a ghost expires and is removed.
         *
         * @param entityId Entity that expired
         */
        void onGhostExpired(String entityId);
    }

    /**
     * TTL in milliseconds (default 500ms).
     */
    private final long ttlMillis;

    /**
     * Staleness threshold in milliseconds (default 300ms).
     */
    private final long stalenessThresholdMillis;

    /**
     * Ghost lifecycle states by entity ID (thread-safe).
     */
    private final Map<String, GhostLifecycleState> states;

    /**
     * Clock for deterministic testing.
     */
    private volatile Clock clock = Clock.system();

    /**
     * Optional metrics callback.
     */
    private volatile GhostLifecycleMetrics metrics;

    /**
     * Create lifecycle state machine with default TTL (500ms) and staleness threshold (300ms).
     */
    public GhostLifecycleStateMachine() {
        this(DEFAULT_TTL_MS, DEFAULT_STALENESS_THRESHOLD_MS);
    }

    /**
     * Create lifecycle state machine with custom TTL and staleness threshold.
     *
     * @param ttlMillis                  TTL in milliseconds
     * @param stalenessThresholdMillis   Staleness threshold in milliseconds
     * @throws IllegalArgumentException if ttlMillis or stalenessThresholdMillis is negative
     */
    public GhostLifecycleStateMachine(long ttlMillis, long stalenessThresholdMillis) {
        if (ttlMillis < 0) {
            throw new IllegalArgumentException("ttlMillis must be non-negative: " + ttlMillis);
        }
        if (stalenessThresholdMillis < 0) {
            throw new IllegalArgumentException("stalenessThresholdMillis must be non-negative: " + stalenessThresholdMillis);
        }

        this.ttlMillis = ttlMillis;
        this.stalenessThresholdMillis = stalenessThresholdMillis;
        this.states = new ConcurrentHashMap<>();

        log.debug("GhostLifecycleStateMachine initialized with TTL {}ms, staleness threshold {}ms",
                 ttlMillis, stalenessThresholdMillis);
    }

    /**
     * Create new ghost in CREATED state.
     *
     * @param entityId       Entity identifier
     * @param sourceBubbleId Source bubble that owns this ghost
     * @param timestamp      Creation timestamp (milliseconds)
     */
    public void onCreate(String entityId, UUID sourceBubbleId, long timestamp) {
        Objects.requireNonNull(entityId, "entityId must not be null");
        Objects.requireNonNull(sourceBubbleId, "sourceBubbleId must not be null");

        var state = new GhostLifecycleState(entityId, State.CREATED, timestamp, timestamp, sourceBubbleId);
        states.put(entityId, state);

        log.debug("Ghost created: {} from bubble {} at time {}", LogText.bounded(String.valueOf(entityId)), sourceBubbleId, timestamp);

        if (metrics != null) {
            metrics.onGhostCreated(entityId);
        }
    }

    /**
     * Update ghost state (CREATED → ACTIVE on first update, refresh timestamp).
     *
     * @param entityId  Entity identifier
     * @param timestamp Update timestamp (milliseconds)
     */
    public void onUpdate(String entityId, long timestamp) {
        Objects.requireNonNull(entityId, "entityId must not be null");

        states.computeIfPresent(entityId, (id, existing) -> {
            var updated = advanced(existing, timestamp);

            log.trace("Ghost updated: {} state {} → {} at time {}",
                     LogText.bounded(String.valueOf(entityId)), existing.state, updated.state, timestamp);

            return updated;
        });

        if (metrics != null) {
            metrics.onGhostUpdated(entityId);
        }
    }

    /**
     * Refresh a ghost, registering it first if it is unknown, as one step: an expiry cannot remove it in between, as it
     * can between {@link #getState} and {@link #onUpdate}.
     *
     * @param entityId       Entity identifier
     * @param sourceBubbleId Source bubble, used if the ghost is new
     * @param timestamp      Update timestamp (milliseconds)
     */
    void onCreateOrUpdate(String entityId, UUID sourceBubbleId, long timestamp) {
        Objects.requireNonNull(entityId, "entityId must not be null");
        Objects.requireNonNull(sourceBubbleId, "sourceBubbleId must not be null");

        var created = new boolean[1];
        states.compute(entityId, (id, existing) -> {
            created[0] = existing == null;
            return refreshed(existing, id, sourceBubbleId, timestamp);
        });

        if (created[0]) {
            log.debug("Ghost created: {} from bubble {} at time {}", LogText.bounded(String.valueOf(entityId)), sourceBubbleId, timestamp);
        }

        if (metrics != null) {
            if (created[0]) {
                metrics.onGhostCreated(entityId);
            }
            metrics.onGhostUpdated(entityId);
        }
    }

    /** The record an update leaves: {@code existing} is null for a ghost not yet known, which comes out ACTIVE. */
    GhostLifecycleState refreshed(GhostLifecycleState existing, String entityId, UUID sourceBubbleId, long timestamp) {
        if (existing == null) {
            return new GhostLifecycleState(entityId, State.ACTIVE, timestamp, timestamp, sourceBubbleId);
        }
        return advanced(existing, timestamp);
    }

    /** The record an update makes of a known ghost: CREATED becomes ACTIVE, and the update time moves. */
    private static GhostLifecycleState advanced(GhostLifecycleState existing, long timestamp) {
        var state = existing.state == State.CREATED ? State.ACTIVE : existing.state;
        return new GhostLifecycleState(existing.entityId, state, existing.createdAt, timestamp, existing.sourceBubbleId);
    }

    /**
     * Get the authoritative computed state for a ghost.
     * <p>
     * The stored record only holds CREATED or ACTIVE (the last transition driven by an explicit
     * update).  STALE and EXPIRED are time-derived states that are computed on every read so that
     * {@code getState()} is always consistent with {@link #isStale(String)} and
     * {@link #isExpired(String)} — callers do not need to call both predicates separately.
     * <p>
     * State derivation at read time (uses the injected clock):
     * <ul>
     *   <li>If {@code timeSinceUpdate > ttlMillis}                  → EXPIRED</li>
     *   <li>If {@code timeSinceUpdate > stalenessThresholdMillis}   → STALE</li>
     *   <li>Otherwise                                               → stored state (CREATED / ACTIVE)</li>
     * </ul>
     * <p>
     * <strong>NON-IDEMPOTENT — do not cache the result.</strong>
     * Each call does a live clock read via the injected {@link Clock}. Two sequential calls on the
     * same entity may return different values (e.g. ACTIVE → STALE → EXPIRED) as wall-clock time
     * advances between calls, with no mutation of the ghost record. Callers must:
     * <ul>
     *   <li>Read the state exactly once per decision and act on that snapshot immediately.</li>
     *   <li>Never serialize, store, or compare the returned value as a stable identity.</li>
     *   <li>Use {@link #isStale(String)} or {@link #isExpired(String)} for point-in-time
     *       predicate checks when only a boolean answer is needed.</li>
     * </ul>
     *
     * @param entityId Entity identifier
     * @return Computed authoritative state, or {@code null} if the ghost does not exist
     */
    public State getState(String entityId) {
        var lifecycleState = states.get(entityId);
        if (lifecycleState == null) {
            return null;
        }
        long now = clock.currentTimeMillis();
        long timeSinceUpdate = now - lifecycleState.lastUpdateAt;
        if (timeSinceUpdate < 0) {
            // Clock skew: treat as fresh
            return lifecycleState.state;
        }
        if (timeSinceUpdate > ttlMillis) {
            return State.EXPIRED;
        }
        if (timeSinceUpdate > stalenessThresholdMillis) {
            return State.STALE;
        }
        return lifecycleState.state;
    }

    /**
     * Get full lifecycle state for a ghost.
     *
     * @param entityId Entity identifier
     * @return GhostLifecycleState or null if ghost doesn't exist
     */
    public GhostLifecycleState getLifecycleState(String entityId) {
        return states.get(entityId);
    }

    /**
     * Check if ghost is stale based on time since last update.
     * <p>
     * A ghost is stale if: (currentTime - lastUpdateTime) > stalenessThresholdMillis
     * <p>
     * Clock skew handling: If currentTime < lastUpdateTime (negative time delta),
     * the ghost is considered NOT stale.
     *
     * @param entityId    Entity identifier
     * @param currentTime Current time (milliseconds)
     * @return true if ghost is stale
     */
    public boolean isStale(String entityId, long currentTime) {
        var state = states.get(entityId);
        if (state == null) {
            return false;
        }

        long timeSinceUpdate = currentTime - state.lastUpdateAt;

        // Handle clock skew: if time went backward, ghost is not stale
        if (timeSinceUpdate < 0) {
            return false;
        }

        return timeSinceUpdate > stalenessThresholdMillis;
    }

    /**
     * Check if ghost is stale using the injected clock.
     *
     * @param entityId Entity identifier
     * @return true if ghost is stale
     */
    public boolean isStale(String entityId) {
        return isStale(entityId, clock.currentTimeMillis());
    }

    /**
     * Check if ghost is expired based on TTL.
     * <p>
     * A ghost is expired if: (currentTime - lastUpdateTime) > ttlMillis
     * <p>
     * Clock skew handling: If currentTime < lastUpdateTime (negative time delta),
     * the ghost is considered NOT expired.
     *
     * @param entityId    Entity identifier
     * @param currentTime Current time (milliseconds)
     * @return true if ghost is expired and should be removed
     */
    public boolean isExpired(String entityId, long currentTime) {
        var state = states.get(entityId);
        return state != null && isExpired(state, currentTime);
    }

    boolean isExpired(GhostLifecycleState state, long currentTime) {
        long timeSinceUpdate = currentTime - state.lastUpdateAt;

        // Handle clock skew: if time went backward, ghost is not expired
        if (timeSinceUpdate < 0) {
            return false;
        }

        return timeSinceUpdate > ttlMillis;
    }

    /**
     * Check if ghost is expired using the injected clock.
     *
     * @param entityId Entity identifier
     * @return true if ghost is expired and should be removed
     */
    public boolean isExpired(String entityId) {
        return isExpired(entityId, clock.currentTimeMillis());
    }

    /**
     * Find all expired ghosts at current time.
     *
     * @param currentTime Current time (milliseconds)
     * @return List of expired entity IDs
     */
    public List<String> findExpired(long currentTime) {
        var expired = new ArrayList<String>();

        for (var entry : states.entrySet()) {
            var entityId = entry.getKey();
            if (isExpired(entityId, currentTime)) {
                expired.add(entityId);
            }
        }

        return expired;
    }

    /**
     * Expire and remove all stale ghosts beyond TTL.
     *
     * @param currentTime Current time (milliseconds)
     * @return Number of ghosts expired
     */
    public int expireStaleGhosts(long currentTime) {
        return expireStaleGhostsReturningIds(currentTime).size();
    }

    /**
     * Expire and remove all stale ghosts using the injected clock.
     *
     * @return Number of ghosts expired
     */
    public int expireStaleGhosts() {
        return expireStaleGhostsReturningIds(clock.currentTimeMillis()).size();
    }

    /**
     * Expire and remove all stale ghosts beyond TTL, returning the IDs that were
     * actually removed. Each ghost is removed only if it is still expired at the moment of removal, so an update
     * that arrives after the scan keeps it.
     * <p>
     * Callers that maintain a parallel ghost map (e.g. GhostStateManager) can use the
     * returned list to target their own removals directly instead of rescanning their
     * map and re-querying lifecycle state — which is weakly consistent under concurrent
     * expiry (Luciferase-0frcy.102).
     *
     * @param currentTime Current time (milliseconds)
     * @return List of entity IDs (debug-string form) that were expired and removed
     */
    public List<String> expireStaleGhostsReturningIds(long currentTime) {
        var expired = findExpired(currentTime);
        var removedIds = new ArrayList<String>(expired.size());

        for (var entityId : expired) {
            if (removeIfStillExpired(entityId, currentTime)) {
                removedIds.add(entityId);
                log.debug("Ghost expired and removed: {} at time {}", LogText.bounded(String.valueOf(entityId)), currentTime);

                if (metrics != null) {
                    metrics.onGhostExpired(entityId);
                }
            }
        }

        return removedIds;
    }

    /** Decides and removes in one step, so that {@link #onUpdate} or {@link #onCreate} cannot land between the two. */
    private boolean removeIfStillExpired(String entityId, long currentTime) {
        var removed = new boolean[1];
        states.computeIfPresent(entityId, (id, state) -> {
            removed[0] = isExpired(state, currentTime);
            return removed[0] ? null : state;
        });
        return removed[0];
    }

    /**
     * Expire and remove all stale ghosts using the injected clock, returning IDs removed.
     *
     * @return List of entity IDs (debug-string form) that were expired and removed
     */
    public List<String> expireStaleGhostsReturningIds() {
        return expireStaleGhostsReturningIds(clock.currentTimeMillis());
    }

    /**
     * Remove ghost from tracking (manual removal, not expiration).
     *
     * @param entityId Entity identifier
     */
    public void remove(String entityId) {
        var removed = states.remove(entityId);
        if (removed != null) {
            log.debug("Ghost removed: {}", LogText.bounded(String.valueOf(entityId)));
        }
    }

    /**
     * Set clock source for deterministic testing.
     *
     * @param clock Clock implementation
     */
    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Set metrics callback for lifecycle events.
     *
     * @param metrics Metrics callback (null to disable)
     */
    public void setMetrics(GhostLifecycleMetrics metrics) {
        this.metrics = metrics;
    }

    /**
     * Get TTL in milliseconds.
     *
     * @return TTL
     */
    public long getTtlMillis() {
        return ttlMillis;
    }

    /**
     * Get staleness threshold in milliseconds.
     *
     * @return Staleness threshold
     */
    public long getStalenessThresholdMillis() {
        return stalenessThresholdMillis;
    }

    /**
     * Get number of active ghosts tracked.
     *
     * @return Ghost count
     */
    public int getActiveGhostCount() {
        return states.size();
    }

    @Override
    public String toString() {
        return String.format("GhostLifecycleStateMachine{activeGhosts=%d, ttl=%dms, stalenessThreshold=%dms}",
                            states.size(), ttlMillis, stalenessThresholdMillis);
    }
}
