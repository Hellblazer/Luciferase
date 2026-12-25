/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubbleMigrationIntegration;
import com.hellblazer.luciferase.simulation.bubble.RealTimeController;
import com.hellblazer.luciferase.simulation.causality.*;
import com.hellblazer.luciferase.simulation.consensus.ownership.BubbleOwnershipResolver;
import com.hellblazer.luciferase.simulation.distributed.migration.*;
import com.hellblazer.luciferase.simulation.events.*;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Distributed network-enabled bubble node wrapper.
 * Wraps EnhancedBubble to add network communication capabilities for
 * distributed entity migration across multiple bubble nodes.
 */
public class DistributedBubbleNode implements BubbleNetworkChannel.EntityDepartureListener,
                                              BubbleNetworkChannel.ViewSynchronyAckListener,
                                              BubbleNetworkChannel.EntityRollbackListener {

    private static final Logger log = LoggerFactory.getLogger(DistributedBubbleNode.class);

    private final UUID nodeId;
    private final EnhancedBubble bubble;
    private final BubbleNetworkChannel networkChannel;
    private final EnhancedBubbleMigrationIntegration migrationIntegration;
    private final EntityMigrationStateMachine fsm;

    /**
     * Node-identity resolver for validating an explicit {@code targetNodeId} hint (RDR-020 S5).
     * <p>
     * Optional: when set, {@link #initiateRemoteMigration(UUID, UUID)} fails loud if the supplied
     * {@code targetNodeId} does not resolve to a current-view active member. When unset (the default),
     * the hint is not validated (backward compatibility). volatile for safe visibility across the
     * concurrently-callable migration path.
     */
    private volatile BubbleOwnershipResolver ownershipResolver;

    /** The listener {@link #startTicking()} registered on the bubble's controller; guarded by this. */
    private RealTimeController.TickListener tickListener;

    /**
     * Create a distributed bubble node with network communication.
     *
     * @param nodeId                 Unique identifier for this node
     * @param bubble                 EnhancedBubble instance for this node
     * @param networkChannel         Network communication channel
     * @param migrationIntegration   Migration coordination integration
     * @param fsm                    Entity migration state machine
     */
    public DistributedBubbleNode(UUID nodeId,
                                EnhancedBubble bubble,
                                BubbleNetworkChannel networkChannel,
                                EnhancedBubbleMigrationIntegration migrationIntegration,
                                EntityMigrationStateMachine fsm) {
        this.nodeId = nodeId;
        this.bubble = bubble;
        this.networkChannel = networkChannel;
        this.migrationIntegration = migrationIntegration;
        this.fsm = fsm;

        // Register as listener for migration events from network
        networkChannel.setEntityDepartureListener(this);
        networkChannel.setViewSynchronyAckListener(this);
        networkChannel.setEntityRollbackListener(this);

        log.info("Distributed bubble node created: {} with bubble {}", nodeId, bubble.id());
    }

    /**
     * Get the node's unique identifier.
     *
     * @return UUID of this node
     */
    public UUID getNodeId() {
        return nodeId;
    }

    /**
     * Get the underlying EnhancedBubble.
     *
     * @return EnhancedBubble instance
     */
    public EnhancedBubble getBubble() {
        return bubble;
    }

    /**
     * Get the network channel.
     *
     * @return BubbleNetworkChannel for inter-node communication
     */
    public BubbleNetworkChannel getNetworkChannel() {
        return networkChannel;
    }

    /**
     * Process one simulation tick: migration coordination (boundary detection, view-stability commits and
     * migration timeouts, the last on the state machine's injected clock), then delivery of the channel's
     * pending network messages.
     * <p>
     * Whatever hosts the node calls this once per tick. {@link #startTicking()} hooks it to the tick of the
     * bubble's {@link RealTimeController}. Nothing in {@code src/main} creates a node yet (multi-node
     * wiring is Luciferase-ut59r), so no production code starts it.
     */
    public void processTick() {
        // Process local bubble migrations
        migrationIntegration.processMigrations();

        // Deliver whatever the channel has queued and due
        networkChannel.deliverPending();
    }

    /**
     * Drive {@link #processTick()} from the tick of the bubble's {@link RealTimeController}, so a started
     * node processes migrations and times out stalled ones without a caller of its own. Idempotent.
     */
    public synchronized void startTicking() {
        if (tickListener != null) {
            return;
        }
        var listener = (RealTimeController.TickListener) (simulationTime, lamportClock) -> processTick();
        bubble.getRealTimeController().addTickListener(listener);
        tickListener = listener;
    }

    /**
     * Stop driving {@link #processTick()} from the bubble's controller. Idempotent.
     */
    public synchronized void stopTicking() {
        var listener = tickListener;
        if (listener == null) {
            return;
        }
        bubble.getRealTimeController().removeTickListener(listener);
        tickListener = null;
    }

    /**
     * Set the node-identity resolver used to validate an explicit {@code targetNodeId} hint
     * (RDR-020 S5). When set, {@link #initiateRemoteMigration} fails loud on a node UUID that does
     * not resolve to a current-view active member; when unset the hint is not validated.
     *
     * @param resolver the ownership resolver, or {@code null} to disable hint validation
     */
    // Production wiring note (RDR-020 / s23eu): no bootstrap assembly calls this yet — the live path
    // is single-process; multi-node wiring lands with bead Luciferase-s23eu.
    public void setOwnershipResolver(BubbleOwnershipResolver resolver) {
        if (resolver == null && this.ownershipResolver != null) {
            // Surface the downgrade: clearing a previously-wired resolver silently re-opens the
            // unvalidated-hint path. Make it visible rather than a quiet safety regression.
            log.warn("Ownership resolver cleared on node {}: targetNodeId hint validation now disabled", nodeId);
        }
        this.ownershipResolver = resolver;
    }

    /**
     * Initiate an optimistic migration to a remote node.
     *
     * @param entityId    UUID of entity to migrate
     * @param targetNodeId UUID of target node
     * @return true if migration successfully initiated
     * @throws IllegalStateException if an ownership resolver is wired and {@code targetNodeId} does not
     *                               resolve to a current-view active member (RDR-020 S5 fail-loud hint
     *                               validation) — a stale/forged/random node UUID is a consistency
     *                               error, not a transient condition. Note: the resolution and
     *                               active-membership check are two reads, not one atomic snapshot; a
     *                               view transition between them may yield a false-pass or false-fail.
     *                               That is acceptable — an in-flight migration is independently subject
     *                               to view-change rollback downstream (a false-pass self-heals), and a
     *                               false-fail is a visible fail-loud, never a mis-route.
     */
    public boolean initiateRemoteMigration(UUID entityId, UUID targetNodeId) {
        // RDR-020 S5 (B1/B4): when a resolver is wired, validate the explicit node-UUID hint before
        // anything else. targetNodeId carries no destination region key, so HRW owner(destKey) is not
        // computable here (that cross-check lives at the bubble-keyed consensus entry points, S3/S4);
        // the implementable guard is the canonical node-UUID -> member-Digest resolution plus an
        // active-only membership check. A random/unknown UUID resolves to no member, and an
        // evicted-but-not-GC'd node resolves but is inactive — both fail loud rather than silently
        // initiating a migration toward a node that cannot own the entity.
        var resolver = ownershipResolver;
        if (resolver != null) {
            var targetDigest = resolver.memberDigestForNode(targetNodeId); // throws if no such member
            if (!resolver.isActiveMember(targetDigest)) {
                throw new IllegalStateException(
                    "Target node " + targetNodeId + " resolves to member " + targetDigest
                    + " which is not a current-view active member; refusing to initiate migration of "
                    + entityId + " toward an inactive node");
            }
        }

        // Check if target is reachable
        if (!networkChannel.isNodeReachable(targetNodeId)) {
            log.warn("Cannot migrate {}: target node {} unreachable", entityId, targetNodeId);
            return false;
        }

        // Initiate the migration toward the intended remote target. Passing bubble.id()
        // here registered the entity as migrating to itself, orphaning it in MIGRATING_OUT
        // (Luciferase-t7bwr).
        migrationIntegration.getOptimisticMigrator()
            .initiateOptimisticMigration(entityId, targetNodeId);

        log.debug("Initiated remote migration: {} from {} to {}", entityId, nodeId, targetNodeId);
        return true;
    }

    /**
     * Send entity departure event to target node.
     * Called when source bubble wants to notify target of incoming entity.
     *
     * @param targetNodeId UUID of target node
     * @param event        EntityDepartureEvent with migration details
     * @return true if message successfully sent
     */
    public boolean sendEntityDeparture(UUID targetNodeId, EntityDepartureEvent event) {
        return networkChannel.sendEntityDeparture(targetNodeId, event);
    }

    /**
     * Send view synchrony acknowledgment to source node.
     * Called when target bubble has received and processed entity.
     *
     * @param sourceNodeId UUID of source node
     * @param ack          ViewSynchronyAck with confirmation
     * @return true if message successfully sent
     */
    public boolean sendViewSynchronyAck(UUID sourceNodeId, ViewSynchronyAck ack) {
        return networkChannel.sendViewSynchronyAck(sourceNodeId, ack);
    }

    /**
     * Send rollback event to target node.
     * Called when source bubble rolls back due to view change.
     *
     * @param targetNodeId UUID of target node
     * @param event        EntityRollbackEvent with rollback details
     * @return true if message successfully sent
     */
    public boolean sendEntityRollback(UUID targetNodeId, EntityRollbackEvent event) {
        return networkChannel.sendEntityRollback(targetNodeId, event);
    }

    /**
     * Handle incoming entity departure event from remote node.
     *
     * @param sourceNodeId UUID of source node
     * @param event        EntityDepartureEvent from source
     * @throws IllegalStateException if the state machine refuses the entity: the sender must not be told it was taken
     */
    @Override
    public void onEntityDeparture(UUID sourceNodeId, EntityDepartureEvent event) {
        log.debug("Received EntityDepartureEvent from {}: entity {}", sourceNodeId, event.getEntityId());
        // The state machine makes a ghost only of a DEPARTED entity: anything else, one it does not track included,
        // is refused
        var transition = fsm.transition(event.getEntityId(), EntityMigrationState.GHOST);
        if (!transition.success) {
            throw new IllegalStateException("Departure of " + event.getEntityId() + " from " + sourceNodeId
                                            + " not taken: " + transition.reason);
        }
    }

    /**
     * Handle incoming view synchrony acknowledgment from remote node.
     *
     * @param sourceNodeId UUID of source node
     * @param event        ViewSynchronyAck from target
     */
    @Override
    public void onViewSynchronyAck(UUID sourceNodeId, ViewSynchronyAck event) {
        log.debug("Received ViewSynchronyAck from {}: entity {}", sourceNodeId, event.getEntityId());
        // Transition to DEPARTED after acknowledgment
        fsm.transition(event.getEntityId(), EntityMigrationState.DEPARTED);
    }

    /**
     * Handle incoming entity rollback event from remote node.
     *
     * @param sourceNodeId UUID of source node
     * @param event        EntityRollbackEvent from source
     */
    @Override
    public void onEntityRollback(UUID sourceNodeId, EntityRollbackEvent event) {
        log.debug("Received EntityRollbackEvent from {}: entity {} reason {}",
                 sourceNodeId, event.getEntityId(), event.getReason());
        // Handle rollback: transition entity back to a stable state
        // If we were in MIGRATING_IN, go back to GHOST
        // If we were in OWNED, stay in OWNED (no change)
        var currentState = fsm.getState(event.getEntityId());
        if (currentState == EntityMigrationState.MIGRATING_IN) {
            fsm.transition(event.getEntityId(), EntityMigrationState.GHOST);
        }
    }

    /**
     * Configure network simulation latency (one-way, in milliseconds).
     *
     * @param latencyMs One-way latency in milliseconds
     */
    public void setNetworkLatency(long latencyMs) {
        networkChannel.setNetworkLatency(latencyMs);
    }

    /**
     * Configure network simulation packet loss rate (0.0 to 1.0).
     *
     * @param lossRate Probability of packet loss
     */
    public void setPacketLoss(double lossRate) {
        networkChannel.setPacketLoss(lossRate);
    }

    /**
     * Check if remote node is reachable.
     *
     * @param targetNodeId UUID of target node
     * @return true if node is reachable
     */
    public boolean isNodeReachable(UUID targetNodeId) {
        return networkChannel.isNodeReachable(targetNodeId);
    }

    /**
     * Get count of pending network messages.
     *
     * @return Number of pending messages awaiting delivery
     */
    public int getPendingMessageCount() {
        return networkChannel.getPendingMessageCount();
    }

    /**
     * Get migration oracle for boundary detection.
     *
     * @return MigrationOracle from integration
     */
    public MigrationOracle getMigrationOracle() {
        return migrationIntegration.getMigrationOracle();
    }

    /**
     * Get optimistic migrator for migration coordination.
     *
     * @return OptimisticMigrator from integration
     */
    public OptimisticMigrator getOptimisticMigrator() {
        return migrationIntegration.getOptimisticMigrator();
    }
}
