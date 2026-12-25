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

package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.simulation.von.transport.LogText;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntityData;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostEntityHalo;
import com.hellblazer.luciferase.simulation.bubble.BubbleBounds;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.events.EntityUpdateEvent;
import com.hellblazer.luciferase.simulation.spatial.DeadReckoningEstimator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Ghost state manager for tracking and updating ghost entities with dead reckoning (Phase 7B.3).
 * <p>
 * GhostStateManager provides:
 * - Track SimulationGhostEntity + velocity per entity
 * - Handle incoming EntityUpdateEvent (update position + velocity)
 * - Dead reckoning extrapolation between updates
 * - Staleness detection and ghost removal
 * - Thread-safe concurrent access
 * <p>
 * <strong>Architecture:</strong>
 * <ul>
 *   <li>Uses DeadReckoningEstimator for position extrapolation</li>
 *   <li>Uses GhostCullPolicy for staleness detection</li>
 *   <li>Integrates with GhostChannel implementations (e.g. P2PGhostChannel) for network updates</li>
 *   <li>Coordinates with RealTimeController for tick updates</li>
 * </ul>
 * <p>
 * <strong>Usage Example:</strong>
 * <pre>
 * var bounds = BubbleBounds.fromTetreeKey(rootKey);
 * var manager = new GhostStateManager(bounds, 1000);
 *
 * // Handle incoming ghost update from network
 * manager.updateGhost(sourceBubbleId, entityUpdateEvent);
 *
 * // Tick on simulation step (dead reckoning)
 * manager.tick(currentTime);
 *
 * // Get extrapolated position
 * var position = manager.getGhostPosition(entityId, currentTime);
 *
 * // Remove stale ghosts
 * if (manager.isStale(entityId, currentTime)) {
 *     manager.removeGhost(entityId);
 * }
 * </pre>
 * <p>
 * <strong>Thread Safety:</strong> All operations are thread-safe. Reads use ConcurrentHashMap; adding, expiring and
 * removing a ghost take one lock.
 *
 * @author hal.hildebrand
 */
public class GhostStateManager {

    private static final Logger log = LoggerFactory.getLogger(GhostStateManager.class);

    /**
     * Epoch size in buckets (epoch = bucket / EPOCH_SIZE).
     */
    public static final int EPOCH_SIZE = 100;

    /**
     * Monotonic version counter for ghost versioning.
     */
    private final AtomicLong versionCounter = new AtomicLong(0);

    /**
     * Derive epoch from bucket number.
     * Epoch changes every EPOCH_SIZE buckets (10 seconds @ 100ms/bucket).
     *
     * @param bucket Bucket number
     * @return Epoch number
     */
    private long deriveEpoch(long bucket) {
        return bucket / EPOCH_SIZE;
    }

    /**
     * Per-ghost state tracking (position, velocity for dead reckoning).
     * <p>
     * Note: Timestamps and lifecycle state are now managed by GhostLifecycleStateMachine (Layer 1).
     *
     * @param ghostEntity   SimulationGhostEntity with position and metadata
     * @param velocity      Velocity vector for dead reckoning (units per second)
     */
    private record GhostState(
        SimulationGhostEntity<StringEntityID, EntityData> ghostEntity,
        Vector3f velocity
    ) {
    }

    /**
     * Adapter for DeadReckoningEstimator to work with GhostState.
     */
    private class GhostStateAdapter implements com.hellblazer.luciferase.simulation.ghost.GhostEntity {
        private final GhostState state;
        private final StringEntityID entityId;

        GhostStateAdapter(GhostState state, StringEntityID entityId) {
            this.state = state;
            this.entityId = entityId;
        }

        @Override
        public com.hellblazer.luciferase.lucien.entity.EntityID id() {
            return state.ghostEntity.entityId();
        }

        @Override
        public Point3f position() {
            return state.ghostEntity.position();
        }

        @Override
        public Vector3f velocity() {
            return state.velocity;
        }

        @Override
        public long timestamp() {
            // Get timestamp from lifecycle state machine
            var lifecycleState = lifecycle.getLifecycleState(entityId.toDebugString());
            return lifecycleState != null ? lifecycleState.lastUpdateAt() : 0L;
        }
    }

    /**
     * Supplier of the current spatial bounds for ghost position clamping (dead reckoning
     * boundary). A supplier (rather than a captured value) ensures clamping always uses the
     * bubble's <em>current</em> bounds as entities are added/moved, instead of the stale
     * snapshot captured at construction time.
     */
    private final java.util.function.Supplier<BubbleBounds> boundsSupplier;

    /**
     * Maximum number of ghosts to track (memory limit).
     */
    private final int maxGhosts;

    /**
     * Dead reckoning estimator for position extrapolation.
     */
    private final DeadReckoningEstimator deadReckoning;

    /**
     * Lifecycle state machine for ghost state transitions (Layer 1 Causality).
     */
    private final GhostLifecycleStateMachine lifecycle;

    /**
     * Active ghost state by entity ID (position and velocity only).
     */
    private final Map<StringEntityID, GhostState> ghostStates;

    /**
     * Held by everything that adds, expires or removes a ghost, so that each changes {@link #ghostStates}, the
     * lifecycle machine and the dead reckoning estimator as one step. It keeps the size check in {@link #updateGhost}
     * atomic with the insert (Luciferase-0frcy.65), and keeps an expiry or a removal from taking a ghost whose update
     * is half applied (Luciferase-8znoq.71).
     */
    private final Object ghostLock = new Object();

    /**
     * Performance metrics (optional, null-safe).
     * <p>
     * Declared volatile so that a post-construction {@link #setMetrics} call from any thread is
     * immediately visible to the {@code updateGhost}/{@code removeGhost} hot-paths, which may
     * execute on network or tick threads concurrently.  Mirrors the discipline already applied to
     * the sibling {@link #clock} field.
     */
    private volatile GhostPhysicsMetrics metrics;

    /**
     * Clock for deterministic testing.
     */
    private volatile Clock clock = Clock.system();

    /**
     * Set the clock source for deterministic testing.
     */
    public void setClock(Clock clock) {
        this.clock = clock;
        this.lifecycle.setClock(clock);
    }

    /**
     * Create GhostStateManager with specified bounds and ghost limit.
     *
     * @param bounds     Spatial bounds for extrapolation clamping
     * @param maxGhosts  Maximum number of ghosts to track
     */
    public GhostStateManager(BubbleBounds bounds, int maxGhosts) {
        this(asSupplier(bounds), maxGhosts);
    }

    /**
     * Create GhostStateManager with a live bounds supplier and ghost limit.
     * <p>
     * Prefer this constructor when bounds change over the bubble's lifetime (e.g. as entities
     * are added/moved): the supplier is re-read on every clamp so dead-reckoned ghost positions
     * are clamped to the current bounds rather than a stale construction-time snapshot.
     *
     * @param boundsSupplier supplier of the current spatial bounds for extrapolation clamping
     * @param maxGhosts      maximum number of ghosts to track
     */
    public GhostStateManager(java.util.function.Supplier<BubbleBounds> boundsSupplier, int maxGhosts) {
        this(boundsSupplier, maxGhosts, new GhostLifecycleStateMachine()); // 500ms TTL, 300ms staleness threshold
    }

    /** For tests that act while the lifecycle machine is part way through a step. */
    GhostStateManager(java.util.function.Supplier<BubbleBounds> boundsSupplier, int maxGhosts,
                      GhostLifecycleStateMachine lifecycle) {
        // The supplier may return null: a bubble that holds no entity has no bounds (Luciferase-59ui2). Ghost
        // positions are then not clamped.
        this.boundsSupplier = Objects.requireNonNull(boundsSupplier, "boundsSupplier must not be null");
        this.maxGhosts = maxGhosts;
        this.deadReckoning = new DeadReckoningEstimator();
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle must not be null");
        this.ghostStates = new ConcurrentHashMap<>();

        log.debug("GhostStateManager initialized with bounds {} and max ghosts {}", boundsSupplier.get(), maxGhosts);
    }

    private static java.util.function.Supplier<BubbleBounds> asSupplier(BubbleBounds bounds) {
        Objects.requireNonNull(bounds, "bounds must not be null");
        return () -> bounds;
    }

    /**
     * Handle incoming ghost update from network (via the ghost channel, e.g. P2PGhostChannel).
     * Creates new ghost or updates existing ghost with new position and velocity.
     *
     * @param sourceBubbleId Source bubble that sent this update
     * @param event          EntityUpdateEvent with position, velocity, timestamp
     */
    public void updateGhost(UUID sourceBubbleId, EntityUpdateEvent event) {
        var startNanos = clock.nanoTime();  // Metrics: record start time

        Objects.requireNonNull(sourceBubbleId, "sourceBubbleId must not be null");
        Objects.requireNonNull(event, "event must not be null");

        var entityId = (StringEntityID) event.entityId();
        var position = event.position();
        // Luciferase-r73c: Validate position to prevent null propagation (fail-fast approach)
        Objects.requireNonNull(position, "Ghost entity position must not be null (entityId=" + entityId + ")");
        var velocity = new Vector3f(event.velocity());
        var timestamp = event.timestamp();

        // Create SimulationGhostEntity — pass velocity so the record carries the real value
        // (Luciferase-7wzml.186: consistency between SimulationGhostEntity.velocity and GhostState.velocity)
        var ghostEntity = createGhostEntity(entityId, position, velocity, sourceBubbleId, timestamp, event.lamportClock());
        var newState = new GhostState(ghostEntity, velocity);

        synchronized (ghostLock) {
            // The size check and the put are one step: concurrent inserts of distinct new entities would otherwise
            // each pass the guard and drive ghostStates past maxGhosts (Luciferase-0frcy.65)
            var isNewGhost = !ghostStates.containsKey(entityId);
            if (isNewGhost && ghostStates.size() >= maxGhosts) {
                log.warn("Max ghost limit ({}) reached, dropping update for {}", maxGhosts, LogText.bounded(String.valueOf(entityId)));
                return;
            }
            ghostStates.put(entityId, newState);

            // Update lifecycle state (creates if new, updates if existing)
            if (isNewGhost) {
                lifecycle.onCreate(entityId.toDebugString(), sourceBubbleId, timestamp);
            }
            lifecycle.onUpdate(entityId.toDebugString(), timestamp);

            // Notify dead reckoning estimator of authoritative update
            var adapter = new GhostStateAdapter(newState, entityId);
            deadReckoning.onAuthoritativeUpdate(adapter, position);
        }

        log.debug("Updated ghost {} from bubble {} at position {} with velocity {}",
                 LogText.bounded(String.valueOf(entityId)), sourceBubbleId, position, velocity);

        // Metrics: record latency
        if (metrics != null) {
            metrics.recordUpdateGhost(clock.nanoTime() - startNanos);
        }
    }

    /**
     * Get current ghost position with dead reckoning extrapolation.
     * Position is extrapolated from last known position using velocity and time delta.
     *
     * @param entityId    Entity to get position for
     * @param currentTime Current simulation time (milliseconds)
     * @return Extrapolated position (clamped to bounds), or null if ghost doesn't exist
     */
    public Point3f getGhostPosition(StringEntityID entityId, long currentTime) {
        var state = ghostStates.get(entityId);
        if (state == null) {
            return null;
        }

        // Use dead reckoning to extrapolate position
        var adapter = new GhostStateAdapter(state, entityId);
        var predictedPosition = deadReckoning.predict(adapter, currentTime);

        // Check for null prediction
        if (predictedPosition == null) {
            log.warn("Dead reckoning returned null for entity {}, using last known position", LogText.bounded(String.valueOf(entityId)));
            return new Point3f(state.ghostEntity.position());
        }

        // Clamp to bounds
        return clampToBounds(predictedPosition);
    }

    /**
     * The dead-reckoned position from the newest update alone, without the smoothing and without the clamp to this
     * bubble's bounds that {@link #getGhostPosition} applies for drawing. Use it to compare a ghost with the truth,
     * which may lie outside the bounds.
     *
     * @param entityId    Entity to get the estimate for
     * @param currentTime Current simulation time (milliseconds)
     * @return the estimate, or null if the ghost doesn't exist
     */
    public Point3f getGhostEstimate(StringEntityID entityId, long currentTime) {
        var state = ghostStates.get(entityId);
        if (state == null) {
            return null;
        }
        return deadReckoning.estimate(new GhostStateAdapter(state, entityId), currentTime);
    }

    /**
     * Tick ghost state on simulation step.
     * Advances dead reckoning corrections by one frame and culls stale ghosts.
     *
     * @param currentTime Current simulation time (milliseconds)
     */
    public void tick(long currentTime) {
        // One tick is one frame of smoothing; reading a position does not advance it
        deadReckoning.advanceFrame();

        // Delegate staleness detection to lifecycle state machine

        // Under the lock from the expiry to the last removal: an update in between would be removed with the ghost it
        // replaced
        synchronized (ghostLock) {
            // Use the exact set of IDs the lifecycle just expired to target our removals,
            // instead of rescanning ghostStates and re-querying lifecycle.getState() — the
            // latter is weakly consistent under concurrent expiry and could both miss and
            // double-visit keys (Luciferase-0frcy.102). removeGhost()'s null-check makes the
            // targeted removal idempotent.
            var expiredIds = lifecycle.expireStaleGhostsReturningIds(currentTime);

            if (!expiredIds.isEmpty()) {
                var expiredDebugStrings = new HashSet<>(expiredIds);
                for (var entityId : ghostStates.keySet()) {
                    if (expiredDebugStrings.contains(entityId.toDebugString())) {
                        removeGhost(entityId);
                        log.debug("Culled stale ghost {} at time {}", LogText.bounded(String.valueOf(entityId)), currentTime);
                    }
                }
            }
        }
    }

    /**
     * Get all active ghosts.
     *
     * @return Collection of active ghost entities
     */
    public Collection<SimulationGhostEntity<StringEntityID, EntityData>> getActiveGhosts() {
        return ghostStates.values().stream()
            .map(GhostState::ghostEntity)
            .toList();
    }

    /**
     * Get ghost entity by ID.
     *
     * @param entityId Entity ID to lookup
     * @return SimulationGhostEntity or null if not found
     */
    public SimulationGhostEntity<StringEntityID, EntityData> getGhost(StringEntityID entityId) {
        var state = ghostStates.get(entityId);
        return state != null ? state.ghostEntity : null;
    }

    /**
     * Get ghost velocity for a given entity.
     * Returns the velocity tracked in the ghost state, used for dead reckoning.
     *
     * @param entityId Entity ID to lookup
     * @return Velocity vector, or zero vector (0,0,0) if ghost doesn't exist
     */
    public Vector3f getGhostVelocity(StringEntityID entityId) {
        var state = ghostStates.get(entityId);
        if (state == null) {
            return new Vector3f(0.0f, 0.0f, 0.0f);
        }
        return new Vector3f(state.velocity);
    }

    /**
     * Remove ghost from tracking.
     * Clears both state and dead reckoning prediction.
     *
     * @param entityId Entity ID to remove
     */
    public void removeGhost(StringEntityID entityId) {
        var startNanos = clock.nanoTime();  // Metrics: record start time

        synchronized (ghostLock) {
            var removed = ghostStates.remove(entityId);
            if (removed != null) {
                deadReckoning.clearEntity(entityId);
                lifecycle.remove(entityId.toDebugString());
                log.debug("Removed ghost {}", LogText.bounded(String.valueOf(entityId)));
            }
        }

        // Metrics: record latency
        if (metrics != null) {
            metrics.recordRemoveGhost(clock.nanoTime() - startNanos);
        }
    }

    /**
     * Check if ghost is stale based on last update time.
     *
     * @param entityId    Entity to check
     * @param currentTime Current simulation time (milliseconds)
     * @return true if ghost is stale and should be culled
     */
    public boolean isStale(StringEntityID entityId, long currentTime) {
        // Delegate to lifecycle state machine
        return lifecycle.isStale(entityId.toDebugString(), currentTime);
    }

    /** How many ghosts the dead reckoning estimator holds a track for. */
    int getTrackedPredictionCount() {
        return deadReckoning.getTrackedEntityCount();
    }

    /**
     * Get number of active ghosts.
     *
     * @return Ghost count
     */
    public int getActiveGhostCount() {
        return ghostStates.size();
    }

    // ========== Internal Helper Methods ==========

    /**
     * Create SimulationGhostEntity from EntityUpdateEvent.
     * Luciferase-r73c: Validates position is non-null (fail-fast approach).
     * Luciferase-7wzml.186: velocity is now passed through so SimulationGhostEntity.velocity()
     * is consistent with GhostState.velocity — callers that read ghost.velocity() directly
     * (e.g. BubbleGhostCoordinator.onReceive) get the real value, not (0,0,0).
     *
     * @param entityId Entity identifier
     * @param position Entity position (must not be null)
     * @param velocity Entity velocity for dead-reckoning (must not be null)
     * @param sourceBubbleId Source bubble ID
     * @param timestamp Creation timestamp
     * @param bucket Simulation time bucket
     * @return SimulationGhostEntity with validated non-null position and real velocity
     * @throws NullPointerException if position or velocity is null
     */
    @SuppressWarnings("rawtypes")
    private SimulationGhostEntity<StringEntityID, EntityData> createGhostEntity(
        StringEntityID entityId,
        Point3f position,
        Vector3f velocity,
        UUID sourceBubbleId,
        long timestamp,
        long bucket
    ) {
        // Luciferase-r73c: Fail-fast validation to prevent null position in system
        Objects.requireNonNull(position, "Ghost entity position must not be null (entityId=" + entityId + ")");

        // Create EntityData (content)
        EntityData content = new EntityData<>(entityId, position, (byte) 10, null);

        // Create GhostEntity wrapper (lucien.forest.ghost.GhostEntityHalo). Stamp the halo from this manager's
        // injected clock (Luciferase-55pi) so staleness-detection driven by the halo timestamp — which is
        // serialized onto the wire via P2PGhostChannel — is deterministic under setClock() in tests.
        var ghostEntity = new GhostEntityHalo<>(
            entityId,
            content,
            position,
            new EntityBounds(position, 0.1f), // small radius
            "remote-" + sourceBubbleId, // sourceTreeId
            clock.currentTimeMillis()
        );

        // Wrap in SimulationGhostEntity with metadata. Luciferase-7wzml.186: pass real velocity
        // so SimulationGhostEntity.velocity() is consistent with GhostState.velocity.
        return new SimulationGhostEntity<>(
            ghostEntity,
            sourceBubbleId,
            bucket,
            deriveEpoch(bucket),             // epoch from bucket
            versionCounter.incrementAndGet(), // monotonic version
            velocity                          // real velocity — dead-reckoning in downstream consumers
        );
    }

    /**
     * Clamp position to bubble bounds. A position is left as it is when the supplier has no bounds (the bubble holds no entity).
     * Uses BubbleBounds.contains() to check if position is within bounds.
     * If outside bounds, clamps to RDGCS min/max in Cartesian space.
     */
    private Point3f clampToBounds(Point3f position) {
        var bounds = boundsSupplier.get();
        if (bounds == null) {
            return position;  // no bounds, nothing to clamp to
        }
        // Check if already within bounds
        if (bounds.contains(position)) {
            return position;
        }

        // Convert to RDGCS for clamping
        var rdgPos = bounds.toRDG(position);
        var rdgMin = bounds.rdgMin();
        var rdgMax = bounds.rdgMax();

        // Clamp RDGCS coordinates
        var clampedRdg = new javax.vecmath.Point3i(
            Math.max(rdgMin.x, Math.min(rdgMax.x, rdgPos.x)),
            Math.max(rdgMin.y, Math.min(rdgMax.y, rdgPos.y)),
            Math.max(rdgMin.z, Math.min(rdgMax.z, rdgPos.z))
        );

        // Convert back to Cartesian
        var clampedCartesian = bounds.toCartesian(clampedRdg);

        return new Point3f((float) clampedCartesian.getX(),
                          (float) clampedCartesian.getY(),
                          (float) clampedCartesian.getZ());
    }

    /**
     * Set metrics tracker for performance monitoring.
     * Optional: if not set, operations proceed normally without metrics.
     *
     * @param metrics GhostPhysicsMetrics instance
     */
    public void setMetrics(GhostPhysicsMetrics metrics) {
        this.metrics = metrics;
    }

    /**
     * Get current metrics (may be null).
     *
     * @return GhostPhysicsMetrics instance or null if not set
     */
    public GhostPhysicsMetrics getMetrics() {
        return metrics;
    }

    @Override
    public String toString() {
        return String.format("GhostStateManager{ghosts=%d, maxGhosts=%d, bounds=%s}",
                            ghostStates.size(), maxGhosts, boundsSupplier.get());
    }
}
