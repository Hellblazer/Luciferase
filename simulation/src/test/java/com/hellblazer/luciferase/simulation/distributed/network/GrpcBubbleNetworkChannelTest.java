/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */

package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.events.*;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import org.junit.jupiter.api.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/**
 * GrpcBubbleNetworkChannelTest - TDD tests for gRPC network channel implementation.
 * Tests the production gRPC implementation against the BubbleNetworkChannel interface contract.
 */
public class GrpcBubbleNetworkChannelTest {

    private GrpcBubbleNetworkChannel sourceChannel;
    private GrpcBubbleNetworkChannel targetChannel;
    private UUID sourceNodeId;
    private UUID targetNodeId;

    @BeforeEach
    void setUp() {
        sourceNodeId = UUID.randomUUID();
        targetNodeId = UUID.randomUUID();

        // Explicit plaintext opt-in for tests (Luciferase-7wzml.200).
        // Production use requires TLS — see Luciferase-l9dny for mTLS roadmap.
        sourceChannel = new GrpcBubbleNetworkChannel(true);
        targetChannel = new GrpcBubbleNetworkChannel(true);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (sourceChannel != null) {
            sourceChannel.close();
        }
        if (targetChannel != null) {
            targetChannel.close();
        }
    }

    // ==================== Transport-security opt-in gate (Luciferase-7wzml.200 / I1) ====================

    /**
     * Server-side plaintext gate (I1): initialize() without opt-in must throw immediately.
     * The default constructor leaves {@code allowPlaintext=false}; the SERVER must not start
     * in plaintext mode without an explicit opt-in, mirroring the client-side gate.
     */
    @Test
    void testServerStartWithoutPlaintextOptInThrows() {
        var noTlsChannel = new GrpcBubbleNetworkChannel(); // no opt-in
        try {
            assertThrows(IllegalStateException.class,
                         () -> noTlsChannel.initialize(UUID.randomUUID(), "localhost:0"),
                         "initialize() without plaintext opt-in must throw ISE on the server path");
        } finally {
            try { noTlsChannel.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * Server-side plaintext gate (I1): initialize() with opt-in must succeed and
     * assign a local address.
     */
    @Test
    void testServerStartWithPlaintextOptInSucceeds() throws Exception {
        // Via constructor
        var channelViaConstructor = new GrpcBubbleNetworkChannel(true);
        try {
            assertDoesNotThrow(
                () -> channelViaConstructor.initialize(UUID.randomUUID(), "localhost:0"),
                "initialize() with boolean constructor opt-in must not throw");
            assertBoundPort(channelViaConstructor.getLocalAddress(), "channel constructed with allowPlaintext=true must report a local address");
        } finally {
            channelViaConstructor.close();
        }

        // Via setter
        var channelViaSetter = new GrpcBubbleNetworkChannel();
        channelViaSetter.setAllowPlaintext(true);
        try {
            assertDoesNotThrow(
                () -> channelViaSetter.initialize(UUID.randomUUID(), "localhost:0"),
                "initialize() with setAllowPlaintext(true) must not throw");
            assertBoundPort(channelViaSetter.getLocalAddress(), "channel with setAllowPlaintext(true) must report a local address");
        } finally {
            channelViaSetter.close();
        }
    }

    /**
     * Client-side plaintext gate: attempting to SEND without opt-in returns false (caught
     * internally in sendEntityDeparture). The server-gate test above is the primary I1
     * validation; this test documents the client-gate behavior is unchanged.
     */
    @Test
    void testChannelWithoutPlaintextOptInThrowsOnSend() {
        // With the I1 fix, initialize() itself now throws, so we opt-in to start the server
        // and leave allowPlaintext=false only on the SENDING channel to isolate the client gate.
        var serverChannel = new GrpcBubbleNetworkChannel(true);
        var noTlsChannel = new GrpcBubbleNetworkChannel(); // no opt-in — client side only
        try {
            var nodeId = UUID.randomUUID();
            var remoteId = UUID.randomUUID();
            serverChannel.initialize(nodeId, "localhost:0");

            // noTlsChannel never calls initialize() — we only test the send-path gate
            noTlsChannel.registerNode(remoteId, "localhost:1"); // some remote addr

            var event = new EntityDepartureEvent(
                UUID.randomUUID(), nodeId, remoteId,
                EntityMigrationState.MIGRATING_OUT, System.nanoTime());

            // The outer try/catch in sendEntityDeparture catches the ISE from getOrCreateChannel
            // and returns false — fail-loud is preserved, but not via exception to caller.
            boolean result = noTlsChannel.sendEntityDeparture(remoteId, event);
            assertFalse(result, "send without plaintext opt-in must fail (return false)");
        } finally {
            try { serverChannel.close(); } catch (Exception ignored) {}
            try { noTlsChannel.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * Verify that setting allowPlaintext=true before initialize allows channel creation.
     * Both the boolean constructor and setAllowPlaintext(true) must work.
     */
    @Test
    void testChannelWithPlaintextOptInSucceeds() throws Exception {
        // Via constructor
        var channelViaConstructor = new GrpcBubbleNetworkChannel(true);
        try {
            channelViaConstructor.initialize(UUID.randomUUID(), "localhost:0");
            assertBoundPort(channelViaConstructor.getLocalAddress(), "channel constructed with allowPlaintext=true must initialize");
        } finally {
            channelViaConstructor.close();
        }

        // Via setter
        var channelViaSetter = new GrpcBubbleNetworkChannel();
        channelViaSetter.setAllowPlaintext(true);
        try {
            channelViaSetter.initialize(UUID.randomUUID(), "localhost:0");
            assertBoundPort(channelViaSetter.getLocalAddress(), "channel with setAllowPlaintext(true) must initialize");
        } finally {
            channelViaSetter.close();
        }
    }

    // ==================== Functional tests ====================

    /**
     * Test 1: Basic Initialization
     * Verify channel can initialize on dynamic port and accept connections.
     */
    @Test
    void testBasicInitialization() {
        // Initialize source channel on dynamic port (0 = OS assigns)
        sourceChannel.initialize(sourceNodeId, "localhost:0");

        // Get the actual port assigned
        var sourceAddress = sourceChannel.getLocalAddress();
        assertNotNull(sourceAddress, "Local address should be set after initialization");
        assertTrue(sourceAddress.contains(":"), "Address should contain port");

        // Initialize target channel
        targetChannel.initialize(targetNodeId, "localhost:0");
        var targetAddress = targetChannel.getLocalAddress();
        assertNotNull(targetAddress, "Target address should be set");

        // Register nodes with each other
        sourceChannel.registerNode(targetNodeId, targetAddress);
        targetChannel.registerNode(sourceNodeId, sourceAddress);

        // Verify reachability
        assertTrue(sourceChannel.isNodeReachable(targetNodeId), "Target should be reachable from source");
        assertTrue(targetChannel.isNodeReachable(sourceNodeId), "Source should be reachable from target");
    }

    /**
     * Test 2: EntityDepartureEvent Delivery
     * Verify EntityDepartureEvent can be sent and received.
     */
    @Test
    void testEntityDepartureEventDelivery() throws Exception {
        // Initialize channels
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");

        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());
        targetChannel.registerNode(sourceNodeId, sourceChannel.getLocalAddress());

        // Set up listener on target
        var receivedLatch = new CountDownLatch(1);
        var receivedEvent = new AtomicReference<EntityDepartureEvent>();
        var receivedSourceId = new AtomicReference<UUID>();

        targetChannel.setEntityDepartureListener((sourceId, event) -> {
            receivedSourceId.set(sourceId);
            receivedEvent.set(event);
            receivedLatch.countDown();
        });

        // Create and send event
        var entityId = UUID.randomUUID();
        var event = new EntityDepartureEvent(
            entityId,
            sourceNodeId,
            targetNodeId,
            EntityMigrationState.MIGRATING_OUT,
            System.nanoTime()
        );

        assertTrue(sourceChannel.sendEntityDeparture(targetNodeId, event),
                   "Send should return true");

        // Wait for delivery
        assertTrue(receivedLatch.await(5, TimeUnit.SECONDS),
                   "Should receive event within 5 seconds");

        // Verify received event
        assertEquals(sourceNodeId, receivedSourceId.get(), "Source ID should match");
        assertNotNull(receivedEvent.get(), "Event should be received");
        assertEquals(entityId, receivedEvent.get().getEntityId(), "Entity ID should match");
        assertEquals(EntityMigrationState.MIGRATING_OUT, receivedEvent.get().getStateSnapshot());
    }

    /**
     * Test 3: ViewSynchronyAck Delivery
     * Verify ViewSynchronyAck can be sent and received.
     */
    @Test
    void testViewSynchronyAckDelivery() throws Exception {
        // Initialize channels
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");

        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());
        targetChannel.registerNode(sourceNodeId, sourceChannel.getLocalAddress());

        // Set up listener on source
        var receivedLatch = new CountDownLatch(1);
        var receivedAck = new AtomicReference<ViewSynchronyAck>();
        var receivedSourceId = new AtomicReference<UUID>();

        sourceChannel.setViewSynchronyAckListener((sourceId, ack) -> {
            receivedSourceId.set(sourceId);
            receivedAck.set(ack);
            receivedLatch.countDown();
        });

        // Create and send ack
        var entityId = UUID.randomUUID();
        var ack = new ViewSynchronyAck(
            entityId,
            sourceNodeId,
            targetNodeId,
            3, // stability ticks
            System.nanoTime()
        );

        assertTrue(targetChannel.sendViewSynchronyAck(sourceNodeId, ack),
                   "Send should return true");

        // Wait for delivery
        assertTrue(receivedLatch.await(5, TimeUnit.SECONDS),
                   "Should receive ack within 5 seconds");

        // Verify received ack. Luciferase-wikxz: the receiver must recover the ack's
        // SourceBubbleId (the originating identity the sender serialised), NOT TargetBubbleId.
        // The ack was built with sourceBubbleId=sourceNodeId, so the recovered source id
        // must equal sourceNodeId. (Pre-fix this asserted targetNodeId — encoding the bug.)
        assertEquals(sourceNodeId, receivedSourceId.get(),
                     "Recovered source id must equal the ack's SourceBubbleId");
        assertNotNull(receivedAck.get(), "Ack should be received");
        assertEquals(entityId, receivedAck.get().getEntityId(), "Entity ID should match");
        assertEquals(3, receivedAck.get().getStabilityTicksVerified());
    }

    /**
     * Test 4: EntityRollbackEvent Delivery
     * Verify EntityRollbackEvent can be sent and received.
     */
    @Test
    void testEntityRollbackEventDelivery() throws Exception {
        // Initialize channels
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");

        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());
        targetChannel.registerNode(sourceNodeId, sourceChannel.getLocalAddress());

        // Set up listener on target
        var receivedLatch = new CountDownLatch(1);
        var receivedRollback = new AtomicReference<EntityRollbackEvent>();
        var receivedSourceId = new AtomicReference<UUID>();

        targetChannel.setEntityRollbackListener((sourceId, rollback) -> {
            receivedSourceId.set(sourceId);
            receivedRollback.set(rollback);
            receivedLatch.countDown();
        });

        // Create and send rollback
        var entityId = UUID.randomUUID();
        var rollback = new EntityRollbackEvent(
            entityId,
            sourceNodeId,
            targetNodeId,
            "timeout",
            System.nanoTime()
        );

        assertTrue(sourceChannel.sendEntityRollback(targetNodeId, rollback),
                   "Send should return true");

        // Wait for delivery
        assertTrue(receivedLatch.await(5, TimeUnit.SECONDS),
                   "Should receive rollback within 5 seconds");

        // Verify received rollback
        assertEquals(sourceNodeId, receivedSourceId.get(), "Source ID should match");
        assertNotNull(receivedRollback.get(), "Rollback should be received");
        assertEquals(entityId, receivedRollback.get().getEntityId(), "Entity ID should match");
        assertEquals("timeout", receivedRollback.get().getReason());
    }

    /**
     * Test 5: Connection Refused (Unreachable Node)
     * Verify proper handling when target node is unreachable.
     */
    @Test
    void testUnreachableNode() {
        sourceChannel.initialize(sourceNodeId, "localhost:0");

        // Register unreachable node
        var unreachableNodeId = UUID.randomUUID();
        sourceChannel.registerNode(unreachableNodeId, "localhost:9999");

        // Try to send to unreachable node
        var event = new EntityDepartureEvent(
            UUID.randomUUID(),
            sourceNodeId,
            unreachableNodeId,
            EntityMigrationState.MIGRATING_OUT,
            System.nanoTime()
        );

        // In gRPC, isNodeReachable just checks if address is registered
        // Actual connectivity is determined when sending (async failures)
        assertTrue(sourceChannel.isNodeReachable(unreachableNodeId),
                   "Registered node should show as reachable (actual connectivity checked on send)");

        // Send will return true (queued) but fail async
        assertTrue(sourceChannel.sendEntityDeparture(unreachableNodeId, event),
                   "Send returns true even if node is down (fails async)");
    }

    /**
     * Test 6: Connection Pooling (Reuse Channels)
     * Verify channels are reused for multiple messages to same node.
     */
    @Test
    void testConnectionPooling() throws Exception {
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");

        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());
        targetChannel.registerNode(sourceNodeId, sourceChannel.getLocalAddress());

        var receivedCount = new AtomicInteger(0);
        var receivedLatch = new CountDownLatch(10);

        targetChannel.setEntityDepartureListener((sourceId, event) -> {
            receivedCount.incrementAndGet();
            receivedLatch.countDown();
        });

        // Send 10 rapid messages
        for (int i = 0; i < 10; i++) {
            var event = new EntityDepartureEvent(
                UUID.randomUUID(),
                sourceNodeId,
                targetNodeId,
                EntityMigrationState.MIGRATING_OUT,
                System.nanoTime()
            );
            assertTrue(sourceChannel.sendEntityDeparture(targetNodeId, event));
        }

        // All should be received
        assertTrue(receivedLatch.await(5, TimeUnit.SECONDS),
                   "Should receive all 10 events");
        assertEquals(10, receivedCount.get(), "Should receive exactly 10 events");
    }

    /**
     * Test 7: Graceful Shutdown
     * Verify channels can be shut down without hanging.
     */
    @Test
    void testGracefulShutdown() throws Exception {
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");

        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());

        // Shutdown should complete within reasonable time
        var shutdownLatch = new CountDownLatch(2);

        new Thread(() -> {
            try {
                sourceChannel.close();
                shutdownLatch.countDown();
            } catch (Exception e) {
                fail("Source shutdown failed: " + e.getMessage());
            }
        }).start();

        new Thread(() -> {
            try {
                targetChannel.close();
                shutdownLatch.countDown();
            } catch (Exception e) {
                fail("Target shutdown failed: " + e.getMessage());
            }
        }).start();

        // a hang guard, not a latency bound
        assertTrue(shutdownLatch.await(60, TimeUnit.SECONDS), "both channels shut down");
    }

    /**
     * Test 8: Network Latency Simulation
     * A send with latency L is held until L has passed on the channel's clock; the caller is not held.
     */
    @Test
    void testNetworkLatencySimulation() throws Exception {
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");
        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());
        var clock = new TestClock(1_000L);
        sourceChannel.setClock(clock);
        var latency = TimeUnit.HOURS.toMillis(1);   // the channel's own timer cannot fire within the test
        sourceChannel.setNetworkLatency(latency);
        var arrived = new CountDownLatch(4);
        targetChannel.setEntityDepartureListener((source, event) -> arrived.countDown());
        targetChannel.setViewSynchronyAckListener((source, event) -> arrived.countDown());
        targetChannel.setEntityRollbackListener((source, event) -> arrived.countDown());

        assertTrue(sourceChannel.sendEntityDeparture(targetNodeId, departure()));
        assertTrue(sourceChannel.sendViewSynchronyAck(targetNodeId, ack()));
        assertTrue(sourceChannel.sendEntityRollback(targetNodeId, rollback()));
        var confirmed = sourceChannel.sendEntityDepartureConfirmed(targetNodeId, departure());

        clock.advance(latency - 1);
        sourceChannel.deliverPending();
        assertEquals(4, sourceChannel.getPendingMessageCount(), "held until the latency has passed");
        assertTrue(sourceChannel.remoteChannels.isEmpty(), "nothing is on the wire yet");
        assertFalse(confirmed.isDone());

        clock.advance(1);
        sourceChannel.deliverPending();
        assertEquals(0, sourceChannel.getPendingMessageCount());
        assertTrue(arrived.await(10, TimeUnit.SECONDS), "missing: " + arrived.getCount());
        assertTrue(confirmed.get(10, TimeUnit.SECONDS));
    }

    @Test
    void testDelayedSendGoesOutWithoutATick() throws Exception {
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");
        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());
        targetChannel.setEntityDepartureListener((source, event) -> { });
        sourceChannel.setNetworkLatency(1);

        // nothing calls deliverPending: the channel's own scheduler sends it
        assertTrue(sourceChannel.sendEntityDepartureConfirmed(targetNodeId, departure()).get(10, TimeUnit.SECONDS));
    }

    @Test
    void testCloseDropsDelayedSends() throws Exception {
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");
        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());
        sourceChannel.setNetworkLatency(TimeUnit.HOURS.toMillis(1));
        var confirmed = sourceChannel.sendEntityDepartureConfirmed(targetNodeId, departure());
        assertTrue(sourceChannel.sendEntityRollback(targetNodeId, rollback()));

        sourceChannel.close();

        assertFalse(confirmed.get(10, TimeUnit.SECONDS), "a dropped send was not taken");
        assertEquals(0, sourceChannel.getPendingMessageCount());
        assertFalse(sourceChannel.sendEntityRollback(targetNodeId, rollback()), "nothing is queued after close");
        assertTrue(sourceChannel.remoteChannels.isEmpty(), "nothing went on the wire");
    }

    /**
     * close() has set closed but has not yet cleared the held sends while it shuts the cached channels down. A channel
     * in the cache that moves the clock on and delivers from its shutdown() puts a send's due time inside that window.
     */
    @Test
    void testHeldSendFallingDueDuringCloseIsDropped() throws Exception {
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");
        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());
        var clock = new TestClock(1_000L);
        sourceChannel.setClock(clock);
        var latency = TimeUnit.HOURS.toMillis(1);
        sourceChannel.setNetworkLatency(latency);
        var openedDuringClose = new AtomicReference<Boolean>();
        sourceChannel.remoteChannels.put(UUID.randomUUID(), onShutdown(() -> {
            clock.advance(latency);
            sourceChannel.deliverPending();
            openedDuringClose.set(sourceChannel.remoteChannels.containsKey(targetNodeId));
        }));
        var confirmed = sourceChannel.sendEntityDepartureConfirmed(targetNodeId, departure());
        assertTrue(sourceChannel.sendEntityRollback(targetNodeId, rollback()));

        sourceChannel.close();

        assertEquals(Boolean.FALSE, openedDuringClose.get(), "a send that fell due during close() went on the wire");
        assertFalse(confirmed.get(10, TimeUnit.SECONDS), "a dropped send was not taken");
        assertEquals(0, sourceChannel.getPendingMessageCount());
    }

    /**
     * A send that is past its closed check when close() runs. The event closes the channel while the send converts it,
     * after the check and before the connection is made: none may be made then, as nothing would shut it down.
     */
    @Test
    void testSendOvertakenByCloseMakesNoConnection() throws Exception {
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");
        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());
        var closing = new AtomicBoolean();
        var event = new EntityDepartureEvent(UUID.randomUUID(), sourceNodeId, targetNodeId,
                                             EntityMigrationState.MIGRATING_OUT, 1L) {
            @Override
            public UUID getEntityId() {
                if (closing.compareAndSet(false, true)) {
                    try {
                        sourceChannel.close();
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
                return super.getEntityId();
            }
        };

        var confirmed = sourceChannel.sendEntityDepartureConfirmed(targetNodeId, event);

        assertTrue(closing.get(), "close() ran inside the send");
        assertTrue(sourceChannel.remoteChannels.isEmpty(), "a connection was made after close()");
        assertFalse(confirmed.get(10, TimeUnit.SECONDS), "nothing was sent");
    }

    /** A cached channel that carries nothing and runs {@code action} when it is shut down. */
    private static ManagedChannel onShutdown(Runnable action) {
        return new ManagedChannel() {
            @Override
            public ManagedChannel shutdown() {
                action.run();
                return this;
            }

            @Override
            public ManagedChannel shutdownNow() {
                return this;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }

            @Override
            public boolean isShutdown() {
                return true;
            }

            @Override
            public boolean isTerminated() {
                return true;
            }

            @Override
            public <Q, R> ClientCall<Q, R> newCall(MethodDescriptor<Q, R> method, CallOptions options) {
                throw new UnsupportedOperationException();
            }

            @Override
            public String authority() {
                return "none";
            }
        };
    }

    @Test
    void testAckAndRollbackAfterCloseAreRefused() throws Exception {
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");
        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());

        sourceChannel.close();

        assertFalse(sourceChannel.sendViewSynchronyAck(targetNodeId, ack()), "ack after close");
        assertFalse(sourceChannel.sendEntityRollback(targetNodeId, rollback()), "rollback after close");
        assertTrue(sourceChannel.remoteChannels.isEmpty(), "no channel is opened after close");
    }

    /**
     * Test 9: Packet Loss Simulation
     * With total loss every send is reported as not dispatched and nothing goes on the wire.
     */
    @Test
    void testPacketLossSimulation() throws Exception {
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");
        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());

        sourceChannel.setPacketLoss(1.0);

        for (int i = 0; i < 20; i++) {
            assertFalse(sourceChannel.sendEntityDeparture(targetNodeId, departure()), "departure dropped");
            assertFalse(sourceChannel.sendEntityDepartureConfirmed(targetNodeId, departure()).get(10, TimeUnit.SECONDS),
                        "confirmed departure completes false");
            assertFalse(sourceChannel.sendViewSynchronyAck(targetNodeId, ack()), "ack dropped");
            assertFalse(sourceChannel.sendEntityRollback(targetNodeId, rollback()), "rollback dropped");
        }
        assertTrue(sourceChannel.remoteChannels.isEmpty(), "nothing went on the wire: no channel was opened");
    }

    @Test
    void testNoPacketLossDropsNothing() throws Exception {
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");
        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());
        var sends = 20;
        var departures = new CountDownLatch(sends);
        var acks = new CountDownLatch(sends);
        var rollbacks = new CountDownLatch(sends);
        targetChannel.setEntityDepartureListener((source, event) -> departures.countDown());
        targetChannel.setViewSynchronyAckListener((source, event) -> acks.countDown());
        targetChannel.setEntityRollbackListener((source, event) -> rollbacks.countDown());

        sourceChannel.setPacketLoss(0.0);

        for (int i = 0; i < sends; i++) {
            assertTrue(sourceChannel.sendEntityDeparture(targetNodeId, departure()));
            assertTrue(sourceChannel.sendViewSynchronyAck(targetNodeId, ack()));
            assertTrue(sourceChannel.sendEntityRollback(targetNodeId, rollback()));
        }

        assertTrue(departures.await(10, TimeUnit.SECONDS), "departures missing: " + departures.getCount());
        assertTrue(acks.await(10, TimeUnit.SECONDS), "acks missing: " + acks.getCount());
        assertTrue(rollbacks.await(10, TimeUnit.SECONDS), "rollbacks missing: " + rollbacks.getCount());
    }

    @Test
    void testSeededPacketLossDropsAnExactPattern() {
        sourceChannel.initialize(sourceNodeId, "localhost:0");
        targetChannel.initialize(targetNodeId, "localhost:0");
        sourceChannel.registerNode(targetNodeId, targetChannel.getLocalAddress());
        sourceChannel.setSeed(42L);
        sourceChannel.setPacketLoss(0.5);

        var draws = new Random(42L);
        var expected = new ArrayList<Boolean>();
        var dispatched = new ArrayList<Boolean>();
        for (int i = 0; i < 30; i++) {
            expected.add(draws.nextDouble() >= 0.5);   // one draw per send, whatever its kind
            dispatched.add(switch (i % 3) {
                case 0 -> sourceChannel.sendEntityDeparture(targetNodeId, departure());
                case 1 -> sourceChannel.sendViewSynchronyAck(targetNodeId, ack());
                default -> sourceChannel.sendEntityRollback(targetNodeId, rollback());
            });
        }

        assertEquals(expected, dispatched);
        assertTrue(dispatched.contains(true) && dispatched.contains(false), "the pattern has both outcomes");
    }

    private EntityDepartureEvent departure() {
        return new EntityDepartureEvent(UUID.randomUUID(), sourceNodeId, targetNodeId,
                                        EntityMigrationState.MIGRATING_OUT, 1L);
    }

    private ViewSynchronyAck ack() {
        return new ViewSynchronyAck(UUID.randomUUID(), sourceNodeId, targetNodeId, 3, 1L);
    }

    private EntityRollbackEvent rollback() {
        return new EntityRollbackEvent(UUID.randomUUID(), sourceNodeId, targetNodeId, "view_change", 1L);
    }

    /**
     * Test 10: Multiple Simultaneous Channels
     * Verify multiple channels can coexist on same host.
     */
    @Test
    void testMultipleSimultaneousChannels() throws Exception {
        var node1Id = UUID.randomUUID();
        var node2Id = UUID.randomUUID();
        var node3Id = UUID.randomUUID();

        // Explicit plaintext opt-in for tests (Luciferase-7wzml.200).
        var channel1 = new GrpcBubbleNetworkChannel(true);
        var channel2 = new GrpcBubbleNetworkChannel(true);
        var channel3 = new GrpcBubbleNetworkChannel(true);

        try {
            channel1.initialize(node1Id, "localhost:0");
            channel2.initialize(node2Id, "localhost:0");
            channel3.initialize(node3Id, "localhost:0");

            // Register all nodes with each other
            channel1.registerNode(node2Id, channel2.getLocalAddress());
            channel1.registerNode(node3Id, channel3.getLocalAddress());
            channel2.registerNode(node1Id, channel1.getLocalAddress());
            channel2.registerNode(node3Id, channel3.getLocalAddress());
            channel3.registerNode(node1Id, channel1.getLocalAddress());
            channel3.registerNode(node2Id, channel2.getLocalAddress());

            // All should be reachable
            assertTrue(channel1.isNodeReachable(node2Id));
            assertTrue(channel1.isNodeReachable(node3Id));
            assertTrue(channel2.isNodeReachable(node1Id));
            assertTrue(channel2.isNodeReachable(node3Id));
            assertTrue(channel3.isNodeReachable(node1Id));
            assertTrue(channel3.isNodeReachable(node2Id));

        } finally {
            channel1.close();
            channel2.close();
            channel3.close();
        }
    }

    // ==================== .201: sendWithRetry onNext exception must not be silently swallowed ====================

    /**
     * Luciferase-7wzml.201: if the {@code onNext} handler inside {@code sendWithRetry} throws,
     * the exception must NOT be silently swallowed (previous code had {@code catch (Exception ignored)}).
     * <p>
     * This test drives a successful round-trip RPC and verifies that the channel remains operational
     * after the call. The production fix ensures the exception is logged at WARN rather than dropped.
     * We cannot inject a throwing lambda from outside the private method, so we verify the channel
     * continues working after a real successful exchange and that the onNext path is exercised.
     *
     * @see GrpcBubbleNetworkChannel#sendWithRetry
     */
    @Test
    void sendWithRetry_channelRemainsOperationalAfterSuccessfulExchange() throws Exception {
        var nodeId1 = UUID.randomUUID();
        var nodeId2 = UUID.randomUUID();
        var ch1 = new GrpcBubbleNetworkChannel(true);
        var ch2 = new GrpcBubbleNetworkChannel(true);
        try {
            ch1.initialize(nodeId1, "localhost:0");
            ch2.initialize(nodeId2, "localhost:0");
            ch1.registerNode(nodeId2, ch2.getLocalAddress());
            ch2.registerNode(nodeId1, ch1.getLocalAddress());

            var latch = new CountDownLatch(1);
            ch2.setEntityDepartureListener((srcId, evt) -> latch.countDown());

            var event = new EntityDepartureEvent(
                UUID.randomUUID(), nodeId1, nodeId2,
                EntityMigrationState.MIGRATING_OUT, System.nanoTime());
            assertTrue(ch1.sendEntityDeparture(nodeId2, event),
                       "sendEntityDeparture must return true (dispatched)");

            // Wait for delivery — confirms the onNext path completed without crashing the channel.
            assertTrue(latch.await(3, TimeUnit.SECONDS),
                       "EntityDepartureEvent must be received — onNext path must execute");

            // Channel must still be reachable after the exchange.
            assertTrue(ch1.isNodeReachable(nodeId2),
                       "Channel must remain operational after onNext execution");
        } finally {
            ch1.close();
            ch2.close();
        }
    }

    /**
     * Luciferase-3l1b5: initialize() registered a fresh JVM shutdown hook on every call and never removed it,
     * leaking a Thread per call. The hook is now registered at most once per instance and deregistered in
     * close(). Probe: {@code removeShutdownHook} returns {@code false} when the hook is not currently
     * registered — so after close() it must return false (close already removed it); pre-fix it would return
     * true (leak).
     */
    @Test
    void shutdownHook_deregisteredOnClose_andLifecycleIdempotent() throws Exception {
        var channel = new GrpcBubbleNetworkChannel(true);
        channel.initialize(UUID.randomUUID(), "localhost:0");

        var hookField = GrpcBubbleNetworkChannel.class.getDeclaredField("shutdownHook");
        hookField.setAccessible(true);
        var hook = (Thread) hookField.get(channel);
        assertNotNull(hook, "initialize() must register a shutdown hook");

        channel.close();
        assertFalse(Runtime.getRuntime().removeShutdownHook(hook),
                    "close() must deregister the shutdown hook (no leak)");

        // Re-initialize + close again must not throw and must register/deregister a fresh single hook.
        channel.initialize(UUID.randomUUID(), "localhost:0");
        var hook2 = (Thread) hookField.get(channel);
        assertNotNull(hook2, "re-initialize() after close() must register a new hook");
        channel.close();
        assertFalse(Runtime.getRuntime().removeShutdownHook(hook2),
                    "second close() must also deregister its hook");
    }

    /** The channel was asked for port 0, so its address must carry the port the server really got. */
    private static void assertBoundPort(String address, String message) {
        assertTrue(address != null && address.matches("localhost:[1-9]\\d*"), message + ": " + address);
    }
}
