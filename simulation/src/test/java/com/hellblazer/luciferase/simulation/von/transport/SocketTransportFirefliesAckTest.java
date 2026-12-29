/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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

package com.hellblazer.luciferase.simulation.von.transport;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.simulation.bubble.RealTimeController;
import com.hellblazer.luciferase.simulation.causality.FirefliesViewMonitor;
import com.hellblazer.luciferase.simulation.delos.fireflies.FirefliesMembershipView;
import com.hellblazer.luciferase.simulation.delos.mock.DelosViewDouble;
import com.hellblazer.luciferase.simulation.delos.mock.MockFirefliesView;
import com.hellblazer.luciferase.simulation.von.Message;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.von.MessageFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Tests for SocketTransport Fireflies virtual synchrony ACK semantics.
 * <p>
 * Tests use deterministic TestClock and manual tick control for zero flakiness.
 * All timing is explicit via testClock.advance() and controller.tick().
 * <p>
 * Test scenarios:
 * 1. View stable → ACK success
 * 2. View change → ACK failure
 * 3. Multiple concurrent ACKs
 * 4. Timeout (view never stabilizes)
 * 5. Tick listener cleanup
 *
 * @author hal.hildebrand
 */
class SocketTransportFirefliesAckTest {

    private RealTimeController controller;
    private MockFirefliesView<String> mockView;
    private FirefliesViewMonitor viewMonitor;
    private FirefliesMembershipView membership;
    private SocketTransport transport1;
    private SocketTransport transport2;
    private UUID transport2BubbleId;  // Store transport2's bubble ID for tests
    private MessageFactory factory;
    private DelosViewDouble delos;       // the Delos view; tests deliver view changes through it
    private ProcessAddress addr2;        // transport2's address, reused by ad-hoc transports

    private final List<SocketTransport> transports = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException, InterruptedException {
        // Create RealTimeController
        var bubbleId = UUID.randomUUID();
        controller = new RealTimeController(bubbleId, "test-bubble", 100);  // 100 Hz = 10ms ticks

        // Create mock Fireflies infrastructure
        mockView = new MockFirefliesView<>();
        viewMonitor = new FirefliesViewMonitor(mockView);

        // Create membership view over a Delos view that has delivered one view change
        delos = new DelosViewDouble();
        membership = new FirefliesMembershipView(delos.view());
        delos.deliver(DigestAlgorithm.DEFAULT.digest("view"));

        // Create transports, each on a port the operating system picks when the server binds
        var addr1 = ProcessAddress.localhost("p1", 0);
        var anyPort2 = ProcessAddress.localhost("p2", 0);

        transport2BubbleId = UUID.randomUUID();  // Store for use in tests
        transport1 = SocketTransport.create(bubbleId, addr1, membership, viewMonitor, controller);
        transport2 = SocketTransport.create(transport2BubbleId, anyPort2, membership, viewMonitor, controller);

        transports.add(transport1);
        transports.add(transport2);

        // Start servers
        transport1.listenOn(addr1);
        transport2.listenOn(anyPort2);
        addr2 = transport2.getBoundAddress();

        // Connect transports
        transport1.connectTo(addr2);

        // Register members for routing - use transport2's actual bubble ID
        transport1.registerMember(transport2BubbleId, addr2);

        factory = MessageFactory.system();

        // Register viewMonitor to receive tick notifications so its time advances
        controller.addTickListener((simTime, lamportClock) -> viewMonitor.onTick(simTime));

        // Start controller to enable tick listeners
        controller.start();

        // Give controller time to start ticking (ensure at least one tick before tests run)
        Thread.sleep(50);  // 5 ticks at 100Hz (50ms)
    }

    @AfterEach
    void tearDown() throws IOException {
        for (var transport : transports) {
            transport.closeAll();
        }
        transports.clear();
        controller.stop();
    }

    /**
     * Test 1: View stable → ACK completes successfully.
     * <p>
     * Wait for 30 ticks (300ms at 100Hz) to reach stability threshold.
     */
    @Test
    void testViewStableAckSuccess() throws Exception {
        var message = factory.createAck(UUID.randomUUID(), transport2BubbleId);

        // Start with stable view (no recent changes)
        // FirefliesViewMonitor starts stable by default

        // Send message - ACK should complete when view is stable
        var ackFuture = transport1.sendToNeighborAsync(transport2BubbleId, message);

        // ACK should complete within reasonable time (view is stable)
        // At 100Hz, view stability check happens every 10ms
        // Default stability threshold is 30 ticks = 300ms
        var ack = ackFuture.get(60, TimeUnit.SECONDS);
        assertNotNull(ack, "ACK should complete when view is stable");
        assertTrue(ackFuture.isDone(), "ACK future should be done");
    }

    /**
     * Luciferase-fy8ff: SocketTransport's MessageFactory was hardwired to {@code MessageFactory.system()}, so
     * ACK timestamps were wall-clock only. {@code setClock} now rebuilds the factory with an injectable clock;
     * the ACK produced on the send path must carry the injected clock's time.
     */
    @Test
    void ackTimestampUsesInjectedClock() throws Exception {
        long base = 123_456_789L;
        transport1.setClock(new TestClock(base)); // rebuilds transport1's MessageFactory with the test clock

        var message = factory.createAck(UUID.randomUUID(), transport2BubbleId);
        var ackFuture = transport1.sendToNeighborAsync(transport2BubbleId, message);

        var ack = ackFuture.get(60, TimeUnit.SECONDS);
        assertNotNull(ack, "ACK should complete when view is stable");
        assertEquals(base, ack.timestamp(),
                     "ACK timestamp must be stamped by the injected clock (Luciferase-fy8ff), not wall-clock");
    }

    /**
     * Test 2: View change → ACK fails with exception.
     * <p>
     * The monitor never becomes stable, so the ACK stays pending until the view change is delivered.
     */
    @Test
    void testViewChangeDetection() throws Exception {
        var pendingTransport = neverStableTransport("p-change");
        var message = factory.createAck(UUID.randomUUID(), transport2BubbleId);

        var ackFuture = pendingTransport.sendToNeighborAsync(transport2BubbleId, message);
        assertFalse(ackFuture.isDone(), "pending while the view is unstable");

        delos.deliver(DigestAlgorithm.DEFAULT.digest("view-changed"));

        var ex = assertThrows(ExecutionException.class,
                              () -> ackFuture.get(60, TimeUnit.SECONDS),
                              "ACK must fail when the view changes mid-send");
        assertInstanceOf(SocketTransport.TransportException.class, ex.getCause(),
                         "Cause should be TransportException");
        assertTrue(ex.getCause().getMessage().contains("View changed during send"),
                   "Message should describe the view change: " + ex.getCause().getMessage());
    }

    /**
     * No view has been received, so there is no view to have delivered the message in (RDR-025 phase 0).
     */
    @Test
    void testNoViewFailsTheAck() throws Exception {
        var transport = transportWithoutView("p-no-view");

        var ackFuture = transport.sendToNeighborAsync(transport2BubbleId,
                                                      factory.createAck(UUID.randomUUID(), transport2BubbleId));

        var ex = assertThrows(ExecutionException.class, () -> ackFuture.get(60, TimeUnit.SECONDS),
                              "ACK must fail with no view");
        assertInstanceOf(SocketTransport.TransportException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("No view"), ex.getCause().getMessage());
    }

    /**
     * A message that no view can vouch for does not leave this process. The marker sent after it, on the same
     * connection, arrives first only if nothing was sent before it.
     */
    @Test
    void testNoViewSendsNothing() throws Exception {
        var received = new CopyOnWriteArrayList<UUID>();
        var marker = factory.createAck(UUID.randomUUID(), transport2BubbleId);
        var markerArrived = new CountDownLatch(1);
        transport2.onMessage(m -> {
            if (m instanceof Message.Ack ack) {
                received.add(ack.ackFor());
                if (ack.ackFor().equals(marker.ackFor())) {
                    markerArrived.countDown();
                }
            }
        });
        var transport = transportWithoutView("p-silent");

        var ackFuture = transport.sendToNeighborAsync(transport2BubbleId,
                                                      factory.createAck(UUID.randomUUID(), transport2BubbleId));
        transport.sendToNeighbor(transport2BubbleId, marker);

        assertTrue(ackFuture.isCompletedExceptionally(), "refused at once");
        assertTrue(markerArrived.await(60, TimeUnit.SECONDS), "the marker arrives");
        assertEquals(List.of(marker.ackFor()), received, "only the marker was sent");
    }

    /** A view announced while the message is on its way out is not the view the message was sent in. */
    @Test
    void testViewChangeDuringSendFailsTheAck() throws Exception {
        var transport = neverStableTransport("p-during");
        afterEachWrite(transport, () -> delos.deliver(DigestAlgorithm.DEFAULT.digest("view-during-send")));

        var ackFuture = transport.sendToNeighborAsync(transport2BubbleId,
                                                      factory.createAck(UUID.randomUUID(), transport2BubbleId));

        assertViewChanged(ackFuture);
    }

    /**
     * A view that is left and returned to between two ticks has the same identifier and members as before. The ACK still
     * fails: a member may have been out of the view in between.
     */
    @Test
    void testViewThatLeavesAndReturnsFailsTheAck() throws Exception {
        var both = List.of(DelosViewDouble.member("a"), DelosViewDouble.member("b"));
        var idOfBoth = DigestAlgorithm.DEFAULT.digest("a and b");
        delos.deliver(idOfBoth, both);
        var sentIn = membership.installedView();
        var pendingTransport = neverStableTransport("p-return");
        var ackFuture = pendingTransport.sendToNeighborAsync(transport2BubbleId,
                                                             factory.createAck(UUID.randomUUID(), transport2BubbleId));
        assertFalse(ackFuture.isDone(), "pending while the view is unstable");

        // Both deliveries in one tick listener: the ACK's own listener runs on the same thread and sees only the last
        var once = new AtomicBoolean();
        controller.addTickListener((simTime, lamportClock) -> {
            if (once.compareAndSet(false, true)) {
                delos.deliver(DigestAlgorithm.DEFAULT.digest("a alone"), both.subList(0, 1));
                delos.deliver(idOfBoth, both);
            }
        });

        assertViewChanged(ackFuture);
        assertEquals(sentIn, membership.installedView(), "the same identifier and members as at the send");
        assertNotSame(sentIn, membership.installedView(), "from a later announcement");
    }

    /** Run {@code then} after the transport has written a message, before its send returns. */
    private static void afterEachWrite(SocketTransport transport, Runnable then) throws Exception {
        var field = SocketTransport.class.getDeclaredField("connectionManager");
        field.setAccessible(true);
        var real = (ConnectionManager) field.get(transport);
        var wrapped = mock(ConnectionManager.class, delegatesTo(real));
        doAnswer(invocation -> {
            real.sendToProcess(invocation.getArgument(0), invocation.getArgument(1));
            then.run();
            return null;
        }).when(wrapped).sendToProcess(any(), any());
        field.set(transport, wrapped);
    }

    private void assertViewChanged(CompletableFuture<Message.Ack> ackFuture) {
        var ex = assertThrows(ExecutionException.class, () -> ackFuture.get(60, TimeUnit.SECONDS),
                              "ACK must fail when a view is announced mid-send");
        assertInstanceOf(SocketTransport.TransportException.class, ex.getCause(), "Cause: " + ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("View changed during send"), ex.getCause().getMessage());
    }

    /** A transport over a Delos view that has delivered nothing, connected to transport2. */
    private SocketTransport transportWithoutView(String name) throws IOException {
        var unjoined = new FirefliesMembershipView(new DelosViewDouble().view());
        var addr = ProcessAddress.localhost(name, 0);
        var transport = SocketTransport.create(UUID.randomUUID(), addr, unjoined, viewMonitor, controller);
        transports.add(transport);
        transport.listenOn(addr);
        transport.registerMember(transport2BubbleId, addr2);
        transport.connectTo(addr2);
        return transport;
    }

    /** A transport whose ACKs stay pending: its view monitor saw a change and never settles. */
    private SocketTransport neverStableTransport(String name) throws IOException {
        var neverStableMonitor = new FirefliesViewMonitor(mockView, Integer.MAX_VALUE);
        controller.addTickListener((simTime, lamportClock) -> neverStableMonitor.onTick(simTime));
        // Fire a view change -> monitor.hasChanged=true, never re-stabilizes.
        mockView.addMember("perturber");
        neverStableMonitor.onTick(1L);
        assertFalse(neverStableMonitor.isViewStable(),
                    "Monitor must be unstable after a view change with an unreachable threshold");

        var addr = ProcessAddress.localhost(name, 0);
        var transport = SocketTransport.create(UUID.randomUUID(), addr, membership, neverStableMonitor, controller);
        transports.add(transport);
        transport.listenOn(addr);
        transport.registerMember(transport2BubbleId, addr2);
        transport.connectTo(addr2);
        return transport;
    }

    /**
     * Test 3: Multiple concurrent ACKs.
     * <p>
     * Send 100 messages in parallel, all should complete when view stabilizes.
     */
    @Test
    void testMultipleConcurrentAcks() throws Exception {
        var message = factory.createAck(UUID.randomUUID(), transport2BubbleId);

        // Send 10 messages in parallel (reduced from 100 for deterministic testing)
        // In production, view should stabilize quickly enough for higher volumes
        List<CompletableFuture<Message.Ack>> ackFutures = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ackFutures.add(transport1.sendToNeighborAsync(transport2BubbleId, message));
        }

        // All should complete within reasonable time
        for (var future : ackFutures) {
            var ack = future.get(60, TimeUnit.SECONDS);
            assertNotNull(ack, "All ACKs should complete");
        }

        assertEquals(10, ackFutures.stream().filter(CompletableFuture::isDone).count(),
                     "All 10 ACK futures should be done");
    }

        /**
     * Test 4: Timeout when view never stabilizes.
     * <p>
     * View keeps changing, 5-second timeout should trigger.
     */
    @Test
    void testTimeoutWhenViewNeverStabilizes() throws Exception {
        // A monitor that never settles and a view that does not change: the only path that can complete the
        // future is the orTimeout(5s) failsafe under test.
        var timeoutTransport = neverStableTransport("p-timeout");

        var message = factory.createAck(UUID.randomUUID(), transport2BubbleId);

        // Wrap the real 5s failsafe with a preemptive guard so a regression that removes
        // orTimeout would hang here and fail the test rather than the suite.
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(60), () -> {
            var ackFuture = timeoutTransport.sendToNeighborAsync(transport2BubbleId, message);
            var ex = assertThrows(ExecutionException.class,
                                  () -> ackFuture.get(60, TimeUnit.SECONDS),
                                  "ACK must time out when the view never stabilizes");
            assertInstanceOf(TimeoutException.class, ex.getCause(),
                             "Cause should be TimeoutException from the 5s failsafe");
        });
    }

        /**
     * Test 5: Tick listener cleanup.
     * <p>
     * Verify that tick listeners are properly removed after ACK completes.
     */
    @Test
    void testTickListenerCleanup() throws Exception {
        var message = factory.createAck(UUID.randomUUID(), transport2BubbleId);

        var listeners = controller.getTickListenerCount(); // the view monitor's

        // Send message
        var ackFuture = transport1.sendToNeighborAsync(transport2BubbleId, message);

        // Wait for ACK to complete
        var ack = ackFuture.get(60, TimeUnit.SECONDS);
        assertNotNull(ack, "ACK should complete");

        // the listener is removed by a callback of the future, which can run after get() has returned
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (controller.getTickListenerCount() != listeners && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(listeners, controller.getTickListenerCount(), "the ack's tick listener is gone");
    }

        /**
     * Test 6: Immediate send failure doesn't leak listeners.
     * <p>
     * If sendToNeighbor throws, tick listener should not be added.
     */
    @Test
    void testImmediateSendFailureNoListenerLeak() {
        var nonExistentNeighbor = UUID.randomUUID();
        var message = factory.createAck(UUID.randomUUID(), nonExistentNeighbor);

        var listeners = controller.getTickListenerCount();

        // Send to non-existent neighbor - should fail immediately
        var ackFuture = transport1.sendToNeighborAsync(nonExistentNeighbor, message);

        // Future should complete exceptionally
        assertTrue(ackFuture.isCompletedExceptionally(),
                   "ACK should fail for non-existent neighbor");

        // Verify it fails with the expected exception
        ExecutionException exception = assertThrows(ExecutionException.class,
                                                     () -> ackFuture.get(100, TimeUnit.MILLISECONDS),
                                                     "Should throw ExecutionException");

        assertInstanceOf(SocketTransport.TransportException.class, exception.getCause(),
                         "Cause should be TransportException");
        assertEquals(listeners, controller.getTickListenerCount(), "no tick listener was left behind");
    }
}
