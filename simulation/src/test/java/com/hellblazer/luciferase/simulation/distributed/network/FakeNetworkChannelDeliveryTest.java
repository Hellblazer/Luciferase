/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * Licensed under AGPL v3.0. See LICENSE.
 */
package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.luciferase.simulation.events.EntityDepartureEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A message reaches its listener once, whichever of the sender, a flush or the scheduler gets to it first
 * (Luciferase-8znoq.75): taking the message off the queue is the claim.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class FakeNetworkChannelDeliveryTest {

    private static final int MESSAGES = 5_000;

    /** Zero latency: the sender delivers inline while another thread drains the queue with deliverPending(). */
    @Test
    void zeroLatencySendWithConcurrentDeliverPendingDeliversEachMessageOnce() throws Exception {
        var senderId = UUID.randomUUID();
        var receiverId = UUID.randomUUID();
        var sender = new FakeNetworkChannel(senderId);
        var receiver = new FakeNetworkChannel(receiverId);
        sender.initialize(senderId, "sender");
        receiver.initialize(receiverId, "receiver");
        sender.registerNode(receiverId, "receiver");
        var delivered = new AtomicInteger();
        receiver.setEntityDepartureListener((source, event) -> delivered.incrementAndGet());

        var stop = new AtomicBoolean();
        var pump = new Thread(() -> {
            while (!stop.get()) {
                sender.deliverPending();
            }
        }, "deliver-pending-pump");
        pump.start();
        try {
            for (int i = 0; i < MESSAGES; i++) {
                assertTrue(sender.sendEntityDeparture(receiverId, new EntityDepartureEvent()));
            }
        } finally {
            stop.set(true);
            pump.join(60_000);
            assertFalse(pump.isAlive(), "thread did not finish");
        }
        sender.deliverPending();

        assertEquals(MESSAGES, delivered.get(), "each message is delivered exactly once");
        assertEquals(0, sender.getPendingMessageCount());
        sender.close();
        receiver.close();
    }

    /** As over gRPC: yes only when a listener at the other end has taken the entity. */
    @Test
    void aConfirmedSendSaysWhetherTheListenerTookIt() throws Exception {
        var senderId = UUID.randomUUID();
        var receiverId = UUID.randomUUID();
        try (var sender = new FakeNetworkChannel(senderId); var receiver = new FakeNetworkChannel(receiverId)) {
            sender.initialize(senderId, "sender");
            receiver.initialize(receiverId, "receiver");
            sender.registerNode(receiverId, "receiver");

            assertFalse(sender.sendEntityDepartureConfirmed(receiverId, new EntityDepartureEvent()).getNow(true),
                        "No listener");
            receiver.setEntityDepartureListener((source, event) -> {
                throw new IllegalStateException("cannot take it");
            });
            assertFalse(sender.sendEntityDepartureConfirmed(receiverId, new EntityDepartureEvent()).getNow(true),
                        "Refused");
            receiver.setEntityDepartureListener((source, event) -> {
            });
            assertTrue(sender.sendEntityDepartureConfirmed(receiverId, new EntityDepartureEvent()).getNow(false));
            assertFalse(sender.sendEntityDepartureConfirmed(UUID.randomUUID(), new EntityDepartureEvent()).getNow(true),
                        "Nothing dispatched");
        }
    }
}
