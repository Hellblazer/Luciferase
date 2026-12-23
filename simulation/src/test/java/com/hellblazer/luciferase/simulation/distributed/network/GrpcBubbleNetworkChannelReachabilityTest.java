/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 * Part of Luciferase Simulation Framework. Licensed under AGPL v3.0.
 */
package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.events.EntityDepartureEvent;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.UUID;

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
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            var dead = UUID.randomUUID();
            // Register a dead peer: a port with no server. Deliveries terminally fail after retries.
            channel.registerNode(dead, "localhost:1");

            var event = new EntityDepartureEvent(
                UUID.randomUUID(), UUID.randomUUID(), dead, EntityMigrationState.MIGRATING_OUT, 0L);

            // Issue enough departures to accumulate the terminal-failure threshold.
            for (int i = 0; i < 6; i++) {
                channel.sendEntityDeparture(dead, event);
            }

            // Reachability must flip to false once consecutive terminal failures cross the threshold.
            long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
            boolean unreachable = false;
            while (System.nanoTime() < deadline) {
                if (!channel.isNodeReachable(dead)) {
                    unreachable = true;
                    break;
                }
                Thread.sleep(50);
            }
            assertTrue(unreachable,
                       "a registered-but-dead node must become unreachable after repeated terminal "
                       + "delivery failures (Luciferase-0frcy.99)");

            // Recovery clears the failure streak.
            channel.markNodeRecovered(dead);
            assertTrue(channel.isNodeReachable(dead), "markNodeRecovered must restore reachability");
        });
    }

    @Test
    void anUnreachableNodeIsTriedAgainAfterTheRetryDelay() {
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            var clock = new TestClock(1_000L);
            channel.setClock(clock);
            var dead = UUID.randomUUID();
            channel.registerNode(dead, "localhost:1");
            driveUntilUnreachable(dead);

            clock.advance(GrpcBubbleNetworkChannel.UNREACHABLE_RETRY_MS - 1);
            assertFalse(channel.isNodeReachable(dead), "still within the retry delay");
            assertFalse(channel.sendEntityDeparture(dead, departureTo(dead)), "refused without an attempt");

            clock.advance(1);
            assertTrue(channel.isNodeReachable(dead),
                       "a peer that restarted at its address must be tried again, or it is never reached");
            assertTrue(channel.sendEntityDeparture(dead, departureTo(dead)), "the probe is attempted");

            // The probe finds nobody: the node is closed again for another delay.
            long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
            while (channel.isNodeReachable(dead) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertFalse(channel.isNodeReachable(dead), "a failed probe makes the node unreachable again");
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

    private EntityDepartureEvent departureTo(UUID target) {
        return new EntityDepartureEvent(UUID.randomUUID(), UUID.randomUUID(), target,
                                        EntityMigrationState.MIGRATING_OUT, 0L);
    }

    private void driveUntilUnreachable(UUID dead) throws InterruptedException {
        for (int i = 0; i < 6; i++) {
            channel.sendEntityDeparture(dead, departureTo(dead));
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        while (channel.isNodeReachable(dead) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(channel.isNodeReachable(dead), "six terminal failures should have closed the node");
    }
}
