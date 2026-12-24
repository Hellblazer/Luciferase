/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.luciferase.simulation.distributed.migration.*;
import com.hellblazer.luciferase.simulation.events.*;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Network communication channel abstraction for inter-bubble message exchange.
 * Provides message-based async communication with optional latency/loss simulation.
 */
public interface BubbleNetworkChannel extends AutoCloseable {

    /**
     * Release all resources held by this channel (executors, schedulers, gRPC server/channels).
     * Luciferase-zwyf2: lifts teardown into the interface contract so callers holding a
     * {@code BubbleNetworkChannel} reference can deterministically shut it down (e.g. in a
     * try-with-resources) without knowing the concrete type. Implementations must make this
     * idempotent.
     */
    @Override
    void close() throws Exception;

    /**
     * Initialize the network channel for this node.
     *
     * @param nodeId    Unique identifier for this node
     * @param nodeAddress Address binding (format: "localhost:port")
     */
    void initialize(UUID nodeId, String nodeAddress);

    /**
     * Register a remote node in the network, or give a registered one a new address. With a new address the
     * connection to the old one is closed: calls already in flight on it finish, and later calls go to the new address.
     * Failures counted against the earlier registration are forgotten.
     *
     * @param nodeId    Unique identifier for the remote node
     * @param nodeAddress Network address for the remote node
     */
    void registerNode(UUID nodeId, String nodeAddress);

    /**
     * Send entity departure event to target bubble node.
     * <p>
     * Non-blocking. The returned {@code boolean} reflects only whether the message was
     * <em>queued/dispatched</em> for delivery — it is NOT a delivery acknowledgement. Implementations
     * dispatch asynchronously; a {@code true} return does not guarantee the receiver processed (or
     * even received) the event (Luciferase-0frcy.23 — the prior "delivery guaranteed with retries"
     * wording was false: there was no retry and no completion signal). The gRPC implementation retries
     * transient failures (UNAVAILABLE / DEADLINE_EXCEEDED) with bounded backoff, but a partition that
     * outlasts the retry budget still drops the event; callers requiring end-to-end confirmation must
     * use an application-level ack (e.g. ViewSynchronyAck). What the peer's listener may see of this send and its
     * retries is what {@link EntityDepartureListener} says.
     *
     * @param targetNodeId UUID of target node
     * @param event        EntityDepartureEvent to send
     * @return true if the message was queued/dispatched (not a delivery guarantee)
     */
    boolean sendEntityDeparture(UUID targetNodeId, EntityDepartureEvent event);

    /**
     * Send a departure and learn whether the peer took it. A caller that must not lose the entity keeps it until the
     * future completes, and takes it back when the result is false.
     * <p>
     * The default can only report what {@link #sendEntityDeparture} knows, that the event was dispatched; a channel
     * that hears from its peer overrides it.
     *
     * @return true once the peer has answered that it took the event; false when it refused or no answer came. In the
     *         second case it may still have taken it, so a caller that takes the entity back can leave two copies.
     *         Never completes exceptionally. Over gRPC the peer answers after its departure listener has returned, so
     *         a listener that throws has not taken the event, and {@code close()} completes what is still unanswered
     *         with false. See {@link EntityDepartureListener} for retries.
     */
    default CompletableFuture<Boolean> sendEntityDepartureConfirmed(UUID targetNodeId, EntityDepartureEvent event) {
        return CompletableFuture.completedFuture(sendEntityDeparture(targetNodeId, event));
    }

    /**
     * Send view synchrony acknowledgment to source bubble node.
     * <p>
     * Non-blocking. The returned {@code boolean} reflects only whether the ack was queued/dispatched,
     * not that it was delivered or processed (Luciferase-0frcy.23). The gRPC implementation retries
     * transient failures with bounded backoff.
     *
     * @param sourceNodeId UUID of source node
     * @param event        ViewSynchronyAck to send
     * @return true if the message was queued/dispatched (not a delivery guarantee)
     */
    boolean sendViewSynchronyAck(UUID sourceNodeId, ViewSynchronyAck event);

    /**
     * Send entity rollback notification to target bubble node.
     * <p>
     * Non-blocking; signals that migration should be rolled back due to view change. The returned
     * {@code boolean} reflects only whether the message was queued/dispatched, not delivery
     * (Luciferase-0frcy.23). The gRPC implementation retries transient failures with bounded backoff.
     *
     * @param targetNodeId UUID of target node
     * @param event        EntityRollbackEvent to send
     * @return true if the message was queued/dispatched (not a delivery guarantee)
     */
    boolean sendEntityRollback(UUID targetNodeId, EntityRollbackEvent event);

    /**
     * Register listener for incoming entity departure events. See {@link EntityDepartureListener} for how often and
     * on which threads it is called.
     *
     * @param listener Callback for EntityDepartureEvent reception
     */
    void setEntityDepartureListener(EntityDepartureListener listener);

    /**
     * Register listener for incoming view synchrony acknowledgments.
     *
     * @param listener Callback for ViewSynchronyAck reception
     */
    void setViewSynchronyAckListener(ViewSynchronyAckListener listener);

    /**
     * Register listener for incoming entity rollback events.
     *
     * @param listener Callback for EntityRollbackEvent reception
     */
    void setEntityRollbackListener(EntityRollbackListener listener);

    /**
     * Set network simulation latency (one-way, in milliseconds).
     * Used for testing; affects all subsequent message sends.
     *
     * @param latencyMs One-way latency in milliseconds
     */
    void setNetworkLatency(long latencyMs);

    /**
     * Set network simulation packet loss rate (0.0 to 1.0).
     * Used for testing; affects all subsequent message sends.
     *
     * @param lossRate Probability of packet loss (0.0 = no loss, 1.0 = 100% loss)
     */
    void setPacketLoss(double lossRate);

    /**
     * Check if a remote node is currently reachable.
     *
     * @param nodeId UUID of node to check
     * @return true if node is reachable
     */
    boolean isNodeReachable(UUID nodeId);

    /**
     * Get count of pending outbound messages waiting for delivery.
     *
     * @return Number of pending messages
     */
    int getPendingMessageCount();

    /**
     * Deliver queued messages whose delivery time has been reached. Called once per tick by
     * {@link DistributedBubbleNode#processTick()}. A channel that delivers on its own threads (a
     * transport) has nothing to do here, so the default does nothing; an in-memory channel that queues
     * messages for a simulated latency overrides it.
     */
    default void deliverPending() {
    }

    /**
     * Listener interface for incoming entity departure events. Returning takes the entity; throwing refuses it.
     * <p>
     * Calls for different departures may run concurrently. Over gRPC a departure is identified by its source, entity
     * and {@code lamportClock}, so a sender must not give two departures all three alike. A retry of a departure that is in the
     * listener, or that the listener took within the last 30 seconds, is answered from that first call and does not
     * call the listener again. One the listener threw on is delivered again if it is sent again.
     * <p>
     * A sender told no may still have been taken: the answer was lost, or the listener outlasted all four attempts.
     * Only a protocol closes this.
     */
    interface EntityDepartureListener {
        /**
         * Invoked when EntityDepartureEvent is received from remote node.
         *
         * @param sourceNodeId UUID of source node
         * @param event        EntityDepartureEvent containing migration details
         */
        void onEntityDeparture(UUID sourceNodeId, EntityDepartureEvent event);
    }

    /**
     * Listener interface for incoming view synchrony acknowledgments.
     */
    interface ViewSynchronyAckListener {
        /**
         * Invoked when ViewSynchronyAck is received from remote node.
         *
         * @param sourceNodeId UUID of source node
         * @param event        ViewSynchronyAck confirming event receipt
         */
        void onViewSynchronyAck(UUID sourceNodeId, ViewSynchronyAck event);
    }

    /**
     * Listener interface for incoming entity rollback events.
     */
    interface EntityRollbackListener {
        /**
         * Invoked when EntityRollbackEvent is received from remote node.
         *
         * @param sourceNodeId UUID of source node
         * @param event        EntityRollbackEvent signaling migration rollback
         */
        void onEntityRollback(UUID sourceNodeId, EntityRollbackEvent event);
    }
}
