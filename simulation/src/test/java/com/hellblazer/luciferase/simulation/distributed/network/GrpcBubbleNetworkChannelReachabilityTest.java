/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */
package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.events.EntityDepartureEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression test for Luciferase-0frcy.99: {@code isNodeReachable()} must not report a crashed node as
 * reachable forever. Previously it returned {@code nodeAddresses.containsKey(nodeId)} — true for any
 * registered node regardless of liveness. The fix tracks consecutive terminal delivery failures and
 * marks a node unreachable after a threshold (reset on any success).
 *
 * @author hal.hildebrand
 */
class GrpcBubbleNetworkChannelReachabilityTest {

    private GrpcBubbleNetworkChannel channel;

    @BeforeEach
    void setUp() {
        // Explicit plaintext opt-in for tests (Luciferase-7wzml.200).
        channel = new GrpcBubbleNetworkChannel(true);
        channel.initialize(UUID.randomUUID(), "localhost:0");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (channel != null) {
            channel.close();
        }
    }

    @Test
    void unregisteredNodeIsUnreachable() {
        assertFalse(channel.isNodeReachable(UUID.randomUUID()),
                    "an unregistered node must be unreachable");
    }

    @Test
    void freshlyRegisteredNodeIsReachable() {
        var node = UUID.randomUUID();
        channel.registerNode(node, "localhost:1"); // address present, no failures yet
        assertTrue(channel.isNodeReachable(node), "a freshly registered node is reachable");
    }

    @Test
    void crashedNodeBecomesUnreachableAfterRepeatedFailures() {
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            var dead = UUID.randomUUID();
            // Register a dead peer: a port with no server. Deliveries terminally fail after retries.
            channel.registerNode(dead, "localhost:1");

            driveUntilUnreachable(dead);

            // Recovery clears the failure streak.
            channel.markNodeRecovered(dead);
            assertTrue(channel.isNodeReachable(dead), "markNodeRecovered must restore reachability");
        });
    }

    @Test
    void reRegisteringANodeClearsItsFailures() {
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            var peer = UUID.randomUUID();
            channel.registerNode(peer, "localhost:1");
            driveUntilUnreachable(peer);

            channel.registerNode(peer, "localhost:2");

            assertTrue(channel.isNodeReachable(peer), "the node was just registered again");
        });
    }

    /** The connection to a node's old address is not kept once the node is registered at another. */
    @Test
    void aNodeRegisteredAtANewAddressIsReachedThere() throws Exception {
        var peer = UUID.randomUUID();
        var first = new GrpcBubbleNetworkChannel(true);
        var second = new GrpcBubbleNetworkChannel(true);
        try {
            first.initialize(peer, "localhost:0");
            second.initialize(peer, "localhost:0");
            var atFirst = new AtomicInteger();
            var atSecond = new AtomicInteger();
            first.setEntityDepartureListener((source, event) -> atFirst.incrementAndGet());
            second.setEntityDepartureListener((source, event) -> atSecond.incrementAndGet());
            channel.registerNode(peer, first.getLocalAddress());
            assertTrue(channel.sendEntityDepartureConfirmed(peer, departureTo(peer)).get(60, TimeUnit.SECONDS));

            channel.registerNode(peer, second.getLocalAddress());
            assertTrue(channel.sendEntityDepartureConfirmed(peer, departureTo(peer)).get(60, TimeUnit.SECONDS));

            assertEquals(1, atFirst.get(), "arrivals at the old address");
            assertEquals(1, atSecond.get(), "arrivals at the new address");
        } finally {
            first.close();
            second.close();
        }
    }

    private EntityDepartureEvent departureTo(UUID target) {
        return new EntityDepartureEvent(UUID.randomUUID(), UUID.randomUUID(), target,
                                        EntityMigrationState.MIGRATING_OUT, 0L);
    }

    /**
     * Send as many departures as it takes to close the node, and no more: once it is closed each of them has failed
     * and been counted, so none is left to add to the count after the test clears it.
     */
    private void driveUntilUnreachable(UUID dead) throws InterruptedException {
        for (int i = 0; i < 3; i++) {
            channel.sendEntityDeparture(dead, departureTo(dead));
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        while (channel.isNodeReachable(dead) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(channel.isNodeReachable(dead),
                    "a registered-but-dead node must become unreachable after three terminal delivery failures "
                    + "(Luciferase-0frcy.99)");
    }
}
