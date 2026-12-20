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

import com.hellblazer.luciferase.simulation.von.MessageFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A handler that fails on a message from a peer must not put the exception's full message into the log through its
 * stack trace (Luciferase-irh): {@code SocketTransport.handleIncomingMessage} logs a bounded message and the
 * throwable, and the throwable it logs is {@link LogText#loggable}.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class SocketTransportLogHygieneTest {

    private SocketTransport transport1;
    private SocketTransport transport2;

    @AfterEach
    void tearDown() throws Exception {
        if (transport1 != null) {
            transport1.close();
        }
        if (transport2 != null) {
            transport2.close();
        }
    }

    @Test
    void aHandlerFailureLogsBoundedTextAndABoundedStackTraceMessage() throws Exception {
        var uuid1 = UUID.randomUUID();
        var uuid2 = UUID.randomUUID();
        var bind1 = ProcessAddress.localhost("p1", 0);
        var bind2 = ProcessAddress.localhost("p2", 0);
        transport1 = TestTransportFactory.createTestTransport(uuid1, bind1);
        transport2 = TestTransportFactory.createTestTransport(uuid2, bind2);
        transport1.listenOn(bind1);
        transport2.listenOn(bind2);
        transport1.registerMember(uuid2, transport2.getBoundAddress());
        transport1.connectTo(transport2.getBoundAddress());
        transport2.onMessage(m -> {
            throw new IllegalStateException("peer\nforged line " + "z".repeat(50_000));
        });

        try (var logs = new LogCapture(SocketTransport.class)) {
            transport1.sendToNeighbor(uuid2, MessageFactory.system().createAck(uuid1, uuid2));

            var errors = logs.await("Handler error", 1, 10_000);
            assertEquals(1, errors.size());
            var event = errors.get(0);
            assertTrue(event.getFormattedMessage().length() < 300, "bounded: " + event.getFormattedMessage().length());
            assertFalse(event.getFormattedMessage().contains("\n"));
            var proxy = event.getThrowableProxy();
            assertNotNull(proxy, "the throwable is still logged, for a real handler bug");
            assertTrue(proxy.getMessage().startsWith("java.lang.IllegalStateException: peer?forged line"), proxy.getMessage());
            assertTrue(proxy.getMessage().length() < 200, "the stack trace's message is bounded: " + proxy.getMessage().length());
            assertTrue(proxy.getStackTraceElementProxyArray().length > 0);
        }
    }
}
