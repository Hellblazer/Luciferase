/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.distributed.migration.*;
import com.hellblazer.luciferase.simulation.events.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Testable in-memory network channel implementation (test code since Luciferase-8znoq.75).
 * Simulates network latency and packet loss for testing distributed scenarios.
 */
public class FakeNetworkChannel implements BubbleNetworkChannel {

    private static final Logger log = LoggerFactory.getLogger(FakeNetworkChannel.class);

    private volatile Clock clock = Clock.system();

    private final UUID nodeId;
    private final Map<UUID, String> nodeAddresses = new ConcurrentHashMap<>();
    private final Queue<PendingMessage> outboundMessages = new ConcurrentLinkedQueue<>();
    private final Random random = new Random();

    // volatile: set from the test/setup thread but read by delivery callbacks on the
    // ScheduledExecutorService thread (networkLatencyMs > 0 path). Without the memory
    // barrier the scheduler thread could observe a stale null and silently drop the
    // delivery (Luciferase-0frcy.72), matching the pattern already used for `clock`.
    private volatile EntityDepartureListener departureListener;
    private volatile ViewSynchronyAckListener ackListener;
    private volatile EntityRollbackListener rollbackListener;

    private long networkLatencyMs = 0;
    private double packetLossRate = 0.0;

    /**
     * Set the clock source for deterministic testing.
     */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    private static final Map<UUID, FakeNetworkChannel> NETWORK = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);

    /**
     * Create a fake network channel for this node.
     *
     * @param nodeId Unique identifier for this node
     */
    public FakeNetworkChannel(UUID nodeId) {
        this.nodeId = nodeId;
    }

    @Override
    public void initialize(UUID nodeId, String nodeAddress) {
        nodeAddresses.put(nodeId, nodeAddress);
        NETWORK.put(nodeId, this);
        log.info("Network channel initialized: {} at {}", nodeId, nodeAddress);
    }

    @Override
    public void registerNode(UUID nodeId, String nodeAddress) {
        nodeAddresses.put(nodeId, nodeAddress);
        log.debug("Registered remote node: {} at {}", nodeId, nodeAddress);
    }

    @Override
    public boolean sendEntityDeparture(UUID targetNodeId, EntityDepartureEvent event) {
        return dispatchDeparture(targetNodeId, event, new CompletableFuture<>());
    }

    @Override
    public CompletableFuture<Boolean> sendEntityDepartureConfirmed(UUID targetNodeId, EntityDepartureEvent event) {
        var delivered = new CompletableFuture<Boolean>();
        if (!dispatchDeparture(targetNodeId, event, delivered)) {
            delivered.complete(false);
        }
        return delivered;
    }

    private boolean dispatchDeparture(UUID targetNodeId, EntityDepartureEvent event,
                                      CompletableFuture<Boolean> delivered) {
        if (!isNodeReachable(targetNodeId)) {
            log.warn("Target node {} unreachable", targetNodeId);
            return false;
        }

        if (shouldDropPacket()) {
            log.debug("Simulated packet loss: EntityDepartureEvent to {}", targetNodeId);
            return false;
        }

        var message = new PendingMessage(
            targetNodeId,
            () -> {
                var channel = NETWORK.get(targetNodeId);
                var taken = false;
                if (channel != null && channel.departureListener != null) {
                    try {
                        channel.departureListener.onEntityDeparture(nodeId, event);
                        taken = true;
                    } catch (RuntimeException e) {
                        // As over gRPC: a listener that refuses does not throw into the sender
                        log.debug("Departure of {} refused by {}: {}", event.getEntityId(), targetNodeId, e.getMessage());
                    }
                }
                delivered.complete(taken);
            },
            clock.currentTimeMillis() + networkLatencyMs
        );

        outboundMessages.offer(message);

        // If no latency, deliver immediately
        if (networkLatencyMs == 0) {
            deliverOnce(message);
        } else {
            scheduleDelivery(message);
        }
        return true;
    }

    @Override
    public boolean sendViewSynchronyAck(UUID sourceNodeId, ViewSynchronyAck event) {
        if (!isNodeReachable(sourceNodeId)) {
            log.warn("Target node {} unreachable", sourceNodeId);
            return false;
        }

        if (shouldDropPacket()) {
            log.debug("Simulated packet loss: ViewSynchronyAck to {}", sourceNodeId);
            return false;
        }

        var message = new PendingMessage(
            sourceNodeId,
            () -> {
                var channel = NETWORK.get(sourceNodeId);
                if (channel != null && channel.ackListener != null) {
                    channel.ackListener.onViewSynchronyAck(nodeId, event);
                }
            },
            clock.currentTimeMillis() + networkLatencyMs
        );

        outboundMessages.offer(message);

        // If no latency, deliver immediately
        if (networkLatencyMs == 0) {
            deliverOnce(message);
        } else {
            scheduleDelivery(message);
        }
        return true;
    }

    @Override
    public boolean sendEntityRollback(UUID targetNodeId, EntityRollbackEvent event) {
        if (!isNodeReachable(targetNodeId)) {
            log.warn("Target node {} unreachable", targetNodeId);
            return false;
        }

        if (shouldDropPacket()) {
            log.debug("Simulated packet loss: EntityRollbackEvent to {}", targetNodeId);
            return false;
        }

        var message = new PendingMessage(
            targetNodeId,
            () -> {
                var channel = NETWORK.get(targetNodeId);
                if (channel != null && channel.rollbackListener != null) {
                    channel.rollbackListener.onEntityRollback(nodeId, event);
                }
            },
            clock.currentTimeMillis() + networkLatencyMs
        );

        outboundMessages.offer(message);

        // If no latency, deliver immediately
        if (networkLatencyMs == 0) {
            deliverOnce(message);
        } else {
            scheduleDelivery(message);
        }
        return true;
    }

    @Override
    public void setEntityDepartureListener(EntityDepartureListener listener) {
        this.departureListener = listener;
    }

    @Override
    public void setViewSynchronyAckListener(ViewSynchronyAckListener listener) {
        this.ackListener = listener;
    }

    @Override
    public void setEntityRollbackListener(EntityRollbackListener listener) {
        this.rollbackListener = listener;
    }

    @Override
    public void setNetworkLatency(long latencyMs) {
        this.networkLatencyMs = Math.max(0, latencyMs);
        log.debug("Network latency set to {}ms", networkLatencyMs);
    }

    @Override
    public void setPacketLoss(double lossRate) {
        this.packetLossRate = Math.max(0.0, Math.min(1.0, lossRate));
        log.debug("Packet loss rate set to {}", packetLossRate);
    }

    /**
     * Seed the packet-loss RNG for deterministic test scenarios.
     * Call before any packet-loss-enabled sends to guarantee a reproducible
     * drop sequence (and therefore a deterministic successCount assertion).
     *
     * @param seed RNG seed
     */
    public void setSeed(long seed) {
        random.setSeed(seed);
    }

    @Override
    public boolean isNodeReachable(UUID nodeId) {
        return nodeAddresses.containsKey(nodeId) && NETWORK.containsKey(nodeId);
    }

    @Override
    public int getPendingMessageCount() {
        return outboundMessages.size();
    }

    /**
     * Shutdown this network channel and clean up resources. Delayed deliveries still queued are cancelled:
     * a graceful shutdown would wait for each of them to come due in wall time (Luciferase-uxsji).
     */
    public void shutdown() {
        scheduler.shutdownNow();
        NETWORK.remove(nodeId);
        log.debug("Network channel shut down: {}", nodeId);
    }

    /**
     * AutoCloseable contract (Luciferase-zwyf2): delegates to {@link #shutdown()} so the scheduler
     * is released via the {@link BubbleNetworkChannel} interface / try-with-resources. Idempotent.
     */
    @Override
    public void close() {
        shutdown();
    }

    /**
     * Deliver all pending messages immediately (for testing).
     */
    public void flushPendingMessages() {
        for (var message : outboundMessages) {
            if (clock.currentTimeMillis() >= message.deliveryTimeMs) {
                deliverOnce(message);
            }
        }
    }

    /**
     * Run the message's action exactly once, whichever of the scheduler, a flush or the sender reaches it first:
     * taking the message off the queue is the claim, and only the caller that took it runs the action.
     */
    private void deliverOnce(PendingMessage message) {
        if (outboundMessages.remove(message)) {
            message.action.run();
        }
    }

    /**
     * Deliver the messages whose delivery time the clock has reached; called by
     * {@code DistributedBubbleNode.processTick()} through {@link BubbleNetworkChannel#deliverPending()}.
     */
    @Override
    public void deliverPending() {
        flushPendingMessages();
    }

    private void scheduleDelivery(PendingMessage message) {
        long delayMs = Math.max(0, message.deliveryTimeMs - clock.currentTimeMillis());
        scheduler.schedule(() -> {
            try {
                deliverOnce(message);
            } catch (Exception e) {
                log.error("Error delivering message", e);
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private boolean shouldDropPacket() {
        return random.nextDouble() < packetLossRate;
    }

    /**
     * Internal representation of a pending message in the network.
     */
    private static class PendingMessage {
        final UUID targetNodeId;
        final Runnable action;
        final long deliveryTimeMs;

        PendingMessage(UUID targetNodeId, Runnable action, long deliveryTimeMs) {
            this.targetNodeId = targetNodeId;
            this.action = action;
            this.deliveryTimeMs = deliveryTimeMs;
        }
    }

    /**
     * Static helper to get or create a channel for a node (for testing).
     *
     * @param nodeId Node identifier
     * @return FakeNetworkChannel for this node
     */
    public static FakeNetworkChannel getOrCreate(UUID nodeId) {
        return NETWORK.computeIfAbsent(nodeId, id -> new FakeNetworkChannel(id));
    }

    /**
     * Static helper to clear all network channels (for test cleanup).
     */
    public static void clearNetwork() {
        NETWORK.values().forEach(FakeNetworkChannel::shutdown);
        NETWORK.clear();
    }
}
