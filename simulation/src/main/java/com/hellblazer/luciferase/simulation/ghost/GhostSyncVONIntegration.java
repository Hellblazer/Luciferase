/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.simulation.bubble.*;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.von.Node;
import com.hellblazer.luciferase.simulation.von.SpatialNeighborIndex;
import javax.vecmath.Point3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Wires ghost synchronization into VON (Virtual Organization Network) protocols.
 * <p>
 * GhostSyncVONIntegration implements the VON "watchmen" pattern where the ghost layer enables distributed bubble
 * discovery without a global registry. It coordinates:
 * <ul>
 *   <li><strong>VON JOIN</strong> - Initialize ghost relationships with existing neighbors</li>
 *   <li><strong>VON MOVE</strong> - Update ghost zones when bubble moves</li>
 *   <li><strong>VON LEAVE</strong> - Clean up ghost state when bubble leaves</li>
 *   <li><strong>Ghost-based discovery</strong> - Learn about new neighbors via ghost arrivals</li>
 * </ul>
 * <p>
 * <strong>Core Thesis:</strong> Ghost layer + VON protocols = fully distributed animation with no global state.
 * <p>
 * <strong>Discovery Pattern:</strong>
 * <ol>
 *   <li>Bubble receives ghost from unknown neighbor</li>
 *   <li>{@link #onGhostBatchReceived(UUID)} called with sender ID</li>
 *   <li>Add sender as new VON neighbor</li>
 *   <li>Register with ghost manager for bidirectional ghost sync</li>
 * </ol>
 * <p>
 * <strong>Lifecycle Integration:</strong>
 * <ul>
 *   <li>JOIN: Register all existing neighbors for ghost sync</li>
 *   <li>MOVE: Discover new neighbors based on spatial proximity</li>
 *   <li>LEAVE: Clean up all ghost relationships</li>
 * </ul>
 * <p>
 * <strong>Architecture Constraint:</strong> No global registry. All neighbor discovery happens via:
 * <ul>
 *   <li>Ghost arrivals (primary mechanism)</li>
 *   <li>Spatial queries (SpatialNeighborIndex)</li>
 *   <li>VON protocol events (JOIN/MOVE/LEAVE)</li>
 * </ul>
 * <p>
 * <strong>Membership predicate.</strong> A sender is admitted as a neighbour only when {@code isMember} accepts its
 * bubble id. {@code MembershipView} has no such method and nothing in the tree maps a bubble id to a member: the
 * caller supplies that mapping from an active member to the bubble ids it may speak for. A member can still claim
 * another member's bubble id, the same non-binding as a claimed rank; binding an id to an identity is part of the
 * identity and certificate work in Luciferase-ah3. No code in {@code src/main} constructs this class.
 * <p>
 * <strong>Usage Example:</strong>
 * <pre>
 * Predicate&lt;UUID&gt; isActiveBubble = bubbleId -&gt; ...;   // supplied by the caller, see above
 * var integration = new GhostSyncVONIntegration(vonNode, ghostManager, neighborIndex, isActiveBubble);
 *
 * // Bubble joins VON network
 * integration.onVONJoin();
 *
 * // Bubble moves to new position
 * integration.onVONMove(newPosition);
 *
 * // Receive ghost from neighbor
 * integration.onGhostBatchReceived(neighborId);
 *
 * // Bubble leaves VON network
 * integration.onVONLeave();
 * </pre>
 *
 * @author hal.hildebrand
 */
public class GhostSyncVONIntegration {

    private static final Logger log = LoggerFactory.getLogger(GhostSyncVONIntegration.class);

    /**
     * VON node for this bubble
     */
    private final Node vonNode;

    /**
     * Ghost manager for cross-server synchronization
     */
    private final BubbleGhostManager<?, ?> ghostManager;

    /**
     * Spatial index for neighbor discovery
     */
    private final SpatialNeighborIndex neighborIndex;

    /**
     * Default bound on the neighbor table that ghost arrivals may grow (Luciferase-06ujn). A bubble in a 3D VON
     * network has a few dozen neighbors; this is far above that and far below memory exhaustion.
     */
    public static final int DEFAULT_MAX_NEIGHBORS = 1024;

    /**
     * Shortest time between two warnings that the neighbor table is full; arrivals in between are counted, not logged.
     */
    static final long FULL_TABLE_LOG_INTERVAL_MILLIS = 60_000L;

    /**
     * Bound on the neighbor table that {@link #onGhostBatchReceived(UUID)} may grow
     */
    private final int maxNeighbors;

    /**
     * Whether a sender id belongs to a current member of the cluster; ids that do not are never admitted
     */
    private final Predicate<UUID> isMember;

    private final Clock clock;

    /**
     * Serializes the check-then-add of {@link #onGhostBatchReceived(UUID)}, so concurrent arrivals cannot all see room
     * for one more neighbor
     */
    private final Object admission = new Object();

    private long lastFullTableLogMillis = Long.MIN_VALUE;
    private long ignoredSinceLastLog;

    /**
     * Create VON integration with all dependencies and the {@link #DEFAULT_MAX_NEIGHBORS default neighbor bound}.
     *
     * @param vonNode       VON node for this bubble
     * @param ghostManager  Ghost manager for cross-server sync
     * @param neighborIndex Spatial index for neighbor discovery
     * @param isMember      whether a sender id belongs to a current member of the cluster (for example the
     *                      active-member view); a ghost batch from an id that is neither a neighbor nor a member is
     *                      ignored, so the sender id, which arrives from the network, cannot make a neighbor
     */
    public GhostSyncVONIntegration(
        Node vonNode,
        BubbleGhostManager<?, ?> ghostManager,
        SpatialNeighborIndex neighborIndex,
        Predicate<UUID> isMember
    ) {
        this(vonNode, ghostManager, neighborIndex, isMember, DEFAULT_MAX_NEIGHBORS, Clock.system());
    }

    /**
     * Create VON integration with all dependencies, an explicit neighbor bound and a clock.
     *
     * @param vonNode       VON node for this bubble
     * @param ghostManager  Ghost manager for cross-server sync
     * @param neighborIndex Spatial index for neighbor discovery
     * @param isMember      see {@link #GhostSyncVONIntegration(Node, BubbleGhostManager, SpatialNeighborIndex, Predicate)}
     * @param maxNeighbors  largest neighbor table a ghost arrival may grow; positive. A backstop: the membership check
     *                      is the gate, and a member that is a neighbor already is never refused
     * @param clock         time source for the interval between full-table warnings
     */
    public GhostSyncVONIntegration(
        Node vonNode,
        BubbleGhostManager<?, ?> ghostManager,
        SpatialNeighborIndex neighborIndex,
        Predicate<UUID> isMember,
        int maxNeighbors,
        Clock clock
    ) {
        if (maxNeighbors <= 0) {
            throw new IllegalArgumentException("maxNeighbors must be positive, got " + maxNeighbors);
        }
        this.maxNeighbors = maxNeighbors;
        this.vonNode = Objects.requireNonNull(vonNode, "vonNode must not be null");
        this.ghostManager = Objects.requireNonNull(ghostManager, "ghostManager must not be null");
        this.neighborIndex = Objects.requireNonNull(neighborIndex, "neighborIndex must not be null");
        this.isMember = Objects.requireNonNull(isMember, "isMember must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Handle VON JOIN event - initialize ghost relationships with existing neighbors.
     * <p>
     * Called when a bubble joins the VON network. Registers all existing neighbors (discovered via Voronoi or spatial
     * queries) with the ghost manager for bidirectional ghost synchronization.
     * <p>
     * This establishes the initial ghost sync relationships. As the bubble moves or receives ghosts from unknown
     * neighbors, the neighbor set evolves dynamically via {@link #onGhostBatchReceived(UUID)}.
     */
    public void onVONJoin() {
        var neighbors = vonNode.neighbors();
        log.debug("VON JOIN: Initializing ghost relationships for {} neighbors", neighbors.size());

        for (var neighborId : neighbors) {
            ghostManager.onVONNeighborAdded(neighborId);
            log.debug("Registered neighbor {} for ghost sync", neighborId);
        }
    }

    /**
     * Handle VON MOVE event - update ghost zones when bubble moves.
     * <p>
     * Called when a bubble changes position. Checks for new neighbors based on spatial proximity (boundary neighbors
     * within AOI + buffer range). Discovers new neighbors via spatial index queries.
     * <p>
     * Note: Ghost sync already handles entity-level updates when entities cross boundaries. This method focuses on
     * discovering NEW neighbors that come into range after the move.
     * <p>
     * A candidate passes the same gate as a ghost arrival ({@link #onGhostBatchReceived(UUID)}): it becomes a neighbor
     * only when {@code isMember} accepts it and the table is below {@code maxNeighbors}, checked and added under the
     * admission lock.
     *
     * @param newPosition New bubble position
     */
    public void onVONMove(Point3d newPosition) {
        Objects.requireNonNull(newPosition, "newPosition must not be null");

        log.debug("VON MOVE: Bubble moved to {}", newPosition);

        // Query spatial index for nearby bubbles that might be new boundary neighbors
        var nearbyNodes = neighborIndex.findKNearest(newPosition, 10);

        for (var nearbyNode : nearbyNodes) {
            var nearbyId = nearbyNode.id();

            // Skip if already a neighbor
            if (vonNode.neighbors().contains(nearbyId)) {
                continue;
            }

            // Check if this is a boundary neighbor (within AOI + buffer)
            if (neighborIndex.isBoundaryNeighbor(vonNode, nearbyNode)) {
                // the same gate as a ghost arrival: the membership check and the bound, under the admission lock
                if (admit(nearbyId)) {
                    log.debug("Discovered new boundary neighbor {} after MOVE", nearbyId);
                }
            }
        }
    }

    /**
     * Handle VON LEAVE event - clean up ghost state when bubble leaves.
     * <p>
     * Called when a bubble leaves the VON network. Removes all neighbors and notifies the ghost manager to clean up
     * ghost state for each neighbor.
     * <p>
     * This ensures no stale ghost relationships remain after the bubble is gone.
     */
    public void onVONLeave() {
        List<UUID> neighbors;
        synchronized (admission) {
            // under the admission lock, so an admission is wholly before the leave (and is removed by it) or wholly
            // after it; the manager is told after the lock is released
            neighbors = new ArrayList<>(vonNode.neighbors());
            for (var neighborId : neighbors) {
                vonNode.removeNeighbor(neighborId);
            }
        }
        log.debug("VON LEAVE: Cleaning up {} ghost relationships", neighbors.size());

        for (var neighborId : neighbors) {
            ghostManager.onVONNeighborRemoved(neighborId);
            log.debug("Removed neighbor {} and cleaned up ghost state", neighborId);
        }
    }

    /**
     * Handle incoming ghost batch - discover new neighbors via ghost arrivals.
     * <p>
     * This is the primary mechanism for distributed neighbor discovery. When a ghost arrives from an unknown bubble:
     * <ol>
     *   <li>Add the sender as a new VON neighbor</li>
     *   <li>Register with ghost manager for bidirectional ghost sync</li>
     * </ol>
     * <p>
     * The "watchmen" pattern: ghosts inform bubbles about each other without requiring a global registry.
     * <p>
     * The id is taken from the network, so it is not trusted: an id that is not already a neighbor is admitted only
     * when {@code isMember} accepts it (otherwise the batch is ignored, logged at debug). The table also has a hard
     * bound as a backstop: once it holds {@code maxNeighbors} entries a member that is not yet a neighbor is ignored,
     * logged at WARN at most once per {@link #FULL_TABLE_LOG_INTERVAL_MILLIS}. Batches from known neighbors are always
     * accepted. The check and the add run under one lock, so concurrent arrivals cannot exceed the bound.
     *
     * @param fromBubbleId ID of the bubble that sent the ghost batch
     */
    public void onGhostBatchReceived(UUID fromBubbleId) {
        Objects.requireNonNull(fromBubbleId, "fromBubbleId must not be null");

        if (vonNode.neighbors().contains(fromBubbleId)) {
            log.trace("Received ghost from known neighbor {}", fromBubbleId);
            return;
        }
        if (admit(fromBubbleId)) {
            log.debug("Discovered new neighbor {} via ghost arrival", fromBubbleId);
        }
    }

    /**
     * The one door by which a bubble id that arrived from the network or a spatial query becomes a neighbor. An id that
     * is already a neighbor is left alone (and reported as not admitted); any other id is admitted only when
     * {@code isMember} accepts it and the table is below {@code maxNeighbors}. The check and the add run under the
     * admission lock, so concurrent callers cannot exceed the bound; the ghost manager is told after the lock is
     * released, so a slow manager does not hold up other arrivals.
     *
     * @return true when the id was added as a neighbor by this call
     */
    private boolean admit(UUID bubbleId) {
        synchronized (admission) {
            if (vonNode.neighbors().contains(bubbleId)) {
                return false;
            }
            // Luciferase-06ujn: the id arrives from the network; only a current member can become a neighbor
            if (!isMember.test(bubbleId)) {
                log.debug("Ignoring bubble {}: not a member", bubbleId);
                return false;
            }
            if (vonNode.neighbors().size() >= maxNeighbors) {
                warnTableFull(bubbleId);
                return false;
            }
            vonNode.addNeighbor(bubbleId);
        }
        ghostManager.onVONNeighborAdded(bubbleId);
        if (!vonNode.neighbors().contains(bubbleId)) {
            // a leave removed the neighbor between the add and this notification: the manager must not keep it
            ghostManager.onVONNeighborRemoved(bubbleId);
            return false;
        }
        return true;
    }

    // called with the admission lock held
    private void warnTableFull(UUID fromBubbleId) {
        ignoredSinceLastLog++;
        long now = clock.currentTimeMillis();
        if (lastFullTableLogMillis == Long.MIN_VALUE || now - lastFullTableLogMillis >= FULL_TABLE_LOG_INTERVAL_MILLIS) {
            log.warn("Ignoring ghost batch from member {}: neighbor table is at its bound of {} ({} ignored since the "
                     + "last warning)", fromBubbleId, maxNeighbors, ignoredSinceLastLog);
            lastFullTableLogMillis = now;
            ignoredSinceLastLog = 0;
        }
    }

    /**
     * Architecture validation: verify distributed discovery pattern.
     * <p>
     * Returns true to confirm this integration uses distributed discovery (ghost arrivals + spatial queries) with no
     * global registry.
     *
     * @return true (always - architecture constraint)
     */
    public boolean usesDistributedDiscovery() {
        return true;
    }
}
