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


package com.hellblazer.luciferase.simulation.von;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.entity.StringEntityID;
import com.hellblazer.luciferase.simulation.ghost.P2PGhostChannel;
import com.hellblazer.luciferase.simulation.von.transport.VonWireConverter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Text that a peer controls must reach the log bounded and free of control characters, whichever handler it passes
 * through (Luciferase-irh). Each test feeds a 50,000-character value with control characters into one handler path
 * of the von and ghost packages and checks every log event that path produced: the formatted message, the string
 * arguments and the messages of the throwable chain. A path that logs nothing fails the test, so a path that stopped
 * logging cannot make it pass.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class WireTextLogHygieneTest {

    /** 50,000 characters of one letter after a bell, a right-to-left override and a line feed. */
    private static final String PAYLOAD = "ATTACK\u0007\u202e\n" + "x".repeat(50_000);

    private static final int LOG_EVENT_LIMIT = 1_000;

    private static final class Capture extends AppenderBase<ILoggingEvent> {
        final List<ILoggingEvent> events = new CopyOnWriteArrayList<>();

        @Override
        protected void append(ILoggingEvent event) {
            events.add(event);
        }
    }

    /** A transport that keeps the registered handler so a test can deliver a message to it. */
    private static final class StubTransport implements Transport {
        final UUID id = UUID.randomUUID();
        final List<Consumer<Message>> handlers = new CopyOnWriteArrayList<>();
        final List<Message> sent = new CopyOnWriteArrayList<>();
        volatile RuntimeException failSendWith;

        @Override
        public void sendToNeighbor(UUID neighborId, Message message) {
            if (failSendWith != null) {
                throw failSendWith;
            }
            sent.add(message);
        }

        @Override
        public CompletableFuture<Message.Ack> sendToNeighborAsync(UUID neighborId, Message message) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void onMessage(Consumer<Message> handler) {
            handlers.add(handler);
        }

        @Override
        public void removeMessageHandler(Consumer<Message> handler) {
            handlers.remove(handler);
        }

        @Override
        public Optional<MemberInfo> lookupMember(UUID memberId) {
            return Optional.empty();
        }

        @Override
        public MemberInfo routeToKey(TetreeKey<?> key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public UUID getLocalId() {
            return id;
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public void close() {
        }

        void deliver(Message message) {
            for (var handler : handlers) {
                handler.accept(message);
            }
        }
    }

    private final UUID peer = UUID.randomUUID();
    private StubTransport transport;
    private Bubble bubble;
    private Capture capture;
    private Logger logger;
    private Level savedLevel;

    @BeforeEach
    void setup() {
        logger = (Logger) LoggerFactory.getLogger("com.hellblazer.luciferase.simulation");
        savedLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        capture = new Capture();
        capture.setContext(logger.getLoggerContext());
        capture.start();
        logger.addAppender(capture);
        transport = new StubTransport();
        bubble = new Bubble(transport.id, (byte) 10, 10, transport);
    }

    @AfterEach
    void teardown() {
        bubble.close();
        logger.detachAppender(capture);
        logger.setLevel(savedLevel);
    }

    /** Every captured event is short and free of the payload's control characters, and so is its throwable chain. */
    private void assertBounded() {
        for (var event : capture.events) {
            var text = event.getFormattedMessage();
            assertTrue(text.length() < LOG_EVENT_LIMIT, "unbounded log text (" + text.length() + "): " + head(text));
            assertNoControl(text);
            if (event.getArgumentArray() != null) {
                for (var arg : event.getArgumentArray()) {
                    if (arg instanceof String s) {
                        assertTrue(s.length() < LOG_EVENT_LIMIT, "unbounded argument of: " + text);
                    }
                }
            }
            for (IThrowableProxy t = event.getThrowableProxy(); t != null; t = t.getCause()) {
                var message = String.valueOf(t.getMessage());
                assertTrue(message.length() < LOG_EVENT_LIMIT, "unbounded throwable message of: " + text);
                assertNoControl(message);
            }
        }
    }

    private static String head(String text) {
        return text.substring(0, Math.min(120, text.length()));
    }

    private static void assertNoControl(String text) {
        assertFalse(text.contains("\u0007") || text.contains("\u202e") || text.contains("\n"),
                    "control characters in: " + head(text));
    }

    private long eventsContaining(String fragment) {
        return capture.events.stream().filter(e -> e.getFormattedMessage().contains(fragment)).count();
    }

    @Test
    void aQueryTypeFromTheWireIsBoundedWhereItIsLogged() {
        transport.deliver(new Message.Query(UUID.randomUUID(), peer, transport.id, PAYLOAD, 1L));

        assertEquals(1, eventsContaining("Received Query"));
        assertEquals(1, eventsContaining("Unknown query type"));
        assertBounded();
    }

    @Test
    void aFailureWhileAnsweringAQueryLogsABoundedMessageAndAnAbbreviatedThrowable() {
        transport.failSendWith = new IllegalStateException(PAYLOAD);

        transport.deliver(new Message.Query(UUID.randomUUID(), peer, transport.id, "position", 1L));

        assertEquals(1, eventsContaining("Error handling query"));
        assertEquals(1, eventsContaining("Failed to send error response"));
        assertBounded();
    }

    @Test
    void aNeighborsReplyIsCutAtTheWireLimitWithABoundedWarnAndStillFitsTheWire() throws Exception {
        for (int i = 0; i < VonWireConverter.MAX_NEIGHBORS + 100; i++) {
            bubble.addNeighbor(UUID.randomUUID());
        }

        transport.deliver(new Message.Query(UUID.randomUUID(), peer, transport.id, "neighbors", 1L));

        var reply = transport.sent.stream().filter(Message.QueryResponse.class::isInstance)
                                .map(Message.QueryResponse.class::cast).findFirst().orElseThrow();
        assertEquals(VonWireConverter.MAX_NEIGHBORS, reply.responseData().split(",").length);
        assertTrue(reply.responseData().length() <= VonWireConverter.MAX_MESSAGE_TEXT_CHARS);
        assertEquals(1, eventsContaining("replying with " + VonWireConverter.MAX_NEIGHBORS + " of "
                                         + (VonWireConverter.MAX_NEIGHBORS + 100) + " neighbors"));
        VonWireConverter.toProto(MessageConverter.toTransport(reply));   // the wire accepts it
        assertBounded();
    }

    @Test
    void aMigrationHandlerThatFailsOnAPeerStringLogsABoundedMessage() {
        bubble.setMigrationHandler(m -> {
            throw new IllegalArgumentException("rejected " + ((MigrationProtocolMessages.PrepareResponse) m).reason());
        });

        transport.deliver(new MigrationProtocolMessages.PrepareResponse(UUID.randomUUID(), false, PAYLOAD, null, 1L));

        assertEquals(1, eventsContaining("Migration handler error"));
        assertBounded();
    }

    @Test
    void anEventListenerThatFailsOnAPeerStringLogsABoundedMessage() {
        bubble.addEventListener(event -> {
            throw new IllegalStateException(PAYLOAD);
        });

        transport.deliver(new Message.GhostSync(peer, List.of(), 1L, 1L));

        assertEquals(1, eventsContaining("Event listener error"));
        assertBounded();
    }

    @Test
    void aGhostWhoseContentValueAndEntityIdAreHostileIsDroppedWithBoundedLogs() {
        var channel = new P2PGhostChannel<StringEntityID, Object>(bubble, id -> {
            throw new IllegalStateException("cannot build an id from " + id);
        }, null);
        channel.onReceive((from, ghosts) -> {
            throw new RuntimeException(PAYLOAD);
        });
        try {
            var hostile = new Message.TransportGhost(PAYLOAD, new Point3f(1, 2, 3), EntityType.class.getName(), PAYLOAD,
                                                     PAYLOAD, 1L, 1L, 1L, new Vector3f());
            transport.deliver(new Message.GhostSync(peer, List.of(hostile), 1L, 1L));

            assertEquals(1, eventsContaining("Invalid EntityType value"));
            assertEquals(1, eventsContaining("Dropping un-decodable ghost"));
            assertEquals(1, eventsContaining("Handler threw exception processing ghost batch"));
            assertBounded();
        } finally {
            channel.close();
        }
    }

    @Test
    void aHandlerThatFailsInTheLocalTransportLogsABoundedMessageAndAnAbbreviatedThrowable() throws Exception {
        try (var registry = LocalServerTransport.Registry.create()) {
            var local = registry.register(UUID.randomUUID());
            local.onMessage(message -> {
                throw new IllegalStateException(PAYLOAD);
            });

            local.deliver(new Message.Query(UUID.randomUUID(), peer, local.getLocalId(), PAYLOAD, 1L));

            assertEquals(1, eventsContaining("Handler error for Query"));
            assertBounded();
        }
    }
}
