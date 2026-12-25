// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.viz;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/** A broadcast that throws does not end a server's streaming schedule. */
class StreamingSurvivesFailureTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /**
     * A bubble whose every read by the scheduled broadcast throws, with a message that counts; {@code broadcasts}
     * counts down on each. Reads from elsewhere (a connection's first frame) are left alone.
     */
    private static EnhancedBubble failing(AtomicReference<CountDownLatch> broadcasts) {
        var bubble = spy(new EnhancedBubble(new UUID(1, 2), (byte) 5, 16L));
        var count = new AtomicInteger();
        doAnswer(invocation -> {
            var broadcasting = StackWalker.getInstance()
                                          .walk(s -> s.anyMatch(f -> f.getMethodName().equals("broadcastEntities")));
            if (broadcasting) {
                broadcasts.get().countDown();
                throw new IllegalStateException("injected at broadcast " + count.incrementAndGet());
            }
            return List.of();
        }).when(bubble).getAllEntityRecords();
        return bubble;
    }

    private static ListAppender<ILoggingEvent> capture(Class<?> owner) {
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(owner)).addAppender(appender);
        return appender;
    }

    private static void assertOneError(Class<?> owner, ListAppender<ILoggingEvent> log) {
        ((Logger) LoggerFactory.getLogger(owner)).detachAppender(log);
        assertEquals(1, log.list.stream().filter(e -> e.getLevel() == Level.ERROR).count(), log.list.toString());
    }

    /** Disconnect, and wait until the server has stopped streaming for want of clients. */
    private static void leave(int port, WebSocket socket) throws Exception {
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(10, TimeUnit.SECONDS);
        awaitHealth(port, "\"streaming\":false");
    }

    private static void awaitHealth(int port, String part) throws Exception {
        var health = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/health")).build();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!HTTP.send(health, HttpResponse.BodyHandlers.ofString()).body().contains(part)) {
            assertTrue(System.nanoTime() < deadline, "the health check says " + part);
            Thread.onSpinWait();
        }
    }

    /**
     * Connect an entity client and wait until the server counts it: a connection is registered on the server's thread.
     *
     * @param counter the health check's name for the entity clients
     */
    private static WebSocket connect(int port, String counter) throws Exception {
        var socket = HTTP.newWebSocketBuilder()
                         .buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws/entities"), new WebSocket.Listener() {
                         })
                         .get(10, TimeUnit.SECONDS);
        awaitHealth(port, "\"" + counter + "\":1");
        return socket;
    }

    @Test
    void entityStreamingSurvivesABroadcastThatThrows() throws Exception {
        var log = capture(EntityVisualizationServer.class);
        var server = new EntityVisualizationServer(0);
        server.start();
        try {
            var socket = connect(server.port(), "clients");
            var broadcasts = new AtomicReference<>(new CountDownLatch(3));

            server.setBubble(failing(broadcasts));
            assertTrue(broadcasts.get().await(10, TimeUnit.SECONDS), "broadcasts after the one that threw");
            leave(server.port(), socket);
            broadcasts.set(new CountDownLatch(3));
            var again = connect(server.port(), "clients");

            assertTrue(broadcasts.get().await(10, TimeUnit.SECONDS), "streaming again, and failing again");
            again.abort();
        } finally {
            server.stop();
        }
        assertOneError(EntityVisualizationServer.class, log);
    }

    @Test
    void multiBubbleStreamingSurvivesABroadcastThatThrows() throws Exception {
        var log = capture(MultiBubbleVisualizationServer.class);
        var server = new MultiBubbleVisualizationServer(0);
        server.start();
        try {
            var socket = connect(server.port(), "entityClients");
            var broadcasts = new AtomicReference<>(new CountDownLatch(3));

            server.setBubbles(List.of(failing(broadcasts)));
            assertTrue(broadcasts.get().await(10, TimeUnit.SECONDS), "broadcasts after the one that threw");
            leave(server.port(), socket);
            broadcasts.set(new CountDownLatch(3));
            var again = connect(server.port(), "entityClients");

            assertTrue(broadcasts.get().await(10, TimeUnit.SECONDS), "streaming again, and failing again");
            again.abort();
        } finally {
            server.stop();
        }
        assertOneError(MultiBubbleVisualizationServer.class, log);
    }
}
