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

import com.hellblazer.luciferase.simulation.von.MessageConverter;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every wire type through the real {@link SocketServer} and {@link SocketClient} on loopback, port 0
 * (RDR-004 Direction B, Luciferase-irh). The server hands each decoded message to a queue; the tests wait
 * on the queue, not on a sleep.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class VonWireSocketRoundTripTest {

    private final BlockingQueue<TransportVonMessage> received = new LinkedBlockingQueue<>();
    private SocketServer server;
    private SocketClient client;

    @BeforeEach
    void start() throws IOException {
        server = new SocketServer(ProcessAddress.localhost("server", 0), received::add);
        server.start();
        client = new SocketClient(ProcessAddress.localhost("server", server.getPort()), msg -> {});
        client.connect();
    }

    @AfterEach
    void stop() throws IOException {
        client.close();
        server.shutdown();
    }

    private TransportVonMessage next() throws InterruptedException {
        var m = received.poll(10, TimeUnit.SECONDS);
        assertNotNull(m, "server did not deliver a message within 10 s");
        return m;
    }

    /** Every component of every Transport* record carries a distinct value; each must arrive unchanged. */
    @Test
    void fullyPopulatedMessageArrivesFieldByField() throws Exception {
        var sent = VonWireTestData.fullyPopulated();

        client.send(sent);
        var got = next();

        assertEquals(sent.type(), got.type());
        assertEquals(sent.sourceBubbleId(), got.sourceBubbleId());
        assertEquals(sent.targetBubbleId(), got.targetBubbleId());
        assertEquals(sent.posX(), got.posX());
        assertEquals(sent.posY(), got.posY());
        assertEquals(sent.posZ(), got.posZ());
        assertEquals(sent.entityId(), got.entityId());
        assertEquals(sent.timestamp(), got.timestamp());
        assertEquals(sent.bucket(), got.bucket());
        assertEquals(sent.queryId(), got.queryId());

        assertEquals(2, got.ghosts().size());
        for (int i = 0; i < 2; i++) {
            var s = sent.ghosts().get(i);
            var g = got.ghosts().get(i);
            assertEquals(s.entityId(), g.entityId());
            assertEquals(s.posX(), g.posX());
            assertEquals(s.posY(), g.posY());
            assertEquals(s.posZ(), g.posZ());
            assertEquals(s.contentClass(), g.contentClass());
            assertEquals(s.contentValue(), g.contentValue());
            assertEquals(s.sourceTreeId(), g.sourceTreeId());
            assertEquals(s.epoch(), g.epoch());
            assertEquals(s.version(), g.version());
            assertEquals(s.timestamp(), g.timestamp());
            assertEquals(s.velX(), g.velX());
            assertEquals(s.velY(), g.velY());
            assertEquals(s.velZ(), g.velZ());
        }

        assertEquals(2, got.neighbors().size());
        for (int i = 0; i < 2; i++) {
            var s = sent.neighbors().get(i);
            var n = got.neighbors().get(i);
            assertEquals(s.nodeId(), n.nodeId());
            assertEquals(s.posX(), n.posX());
            assertEquals(s.posY(), n.posY());
            assertEquals(s.posZ(), n.posZ());
            assertEquals(s.bounds(), n.bounds());
        }

        assertEquals(sent.bounds(), got.bounds());
        assertEquals(sent.migration(), got.migration());
        assertEquals(sent, got);
    }

    @Test
    void everyMessageKindArrivesAndRebuildsTheSameDomainMessage() throws Exception {
        for (var message : VonWireTestData.everyMessageKind()) {
            var wire = MessageConverter.toTransport(message);

            client.send(wire);
            var got = next();

            assertEquals(wire, got, () -> message.getClass().getSimpleName() + " wire form");
            assertEquals(message, MessageConverter.fromTransport(got),
                         () -> message.getClass().getSimpleName() + " domain message");
        }
        assertTrue(received.isEmpty());
    }

    @Test
    void messagesOnOneConnectionArriveInOrder() throws Exception {
        for (int i = 0; i < 200; i++) {
            client.send(new TransportVonMessage("Leave", VonWireTestData.A.toString(), VonWireTestData.A.toString(),
                                                0, 0, 0, "", i));
        }
        for (int i = 0; i < 200; i++) {
            assertEquals(i, next().timestamp());
        }
    }
}
