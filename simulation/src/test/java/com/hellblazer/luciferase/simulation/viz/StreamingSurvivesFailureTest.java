// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/** A broadcast that throws does not end a server's streaming schedule. */
class StreamingSurvivesFailureTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /**
     * A bubble whose first read by the scheduled broadcast throws; {@code later} counts down on a broadcast after that
     * one. Reads from elsewhere (a connection's first frame) are left alone.
     */
    private static EnhancedBubble failingOnce(CountDownLatch later) {
        var bubble = spy(new EnhancedBubble(new UUID(1, 2), (byte) 5, 16L));
        var failed = new AtomicBoolean();
        doAnswer(invocation -> {
            var broadcasting = StackWalker.getInstance()
                                          .walk(s -> s.anyMatch(f -> f.getMethodName().equals("broadcastEntities")));
            if (broadcasting) {
                if (failed.compareAndSet(false, true)) {
                    throw new IllegalStateException("injected");
                }
                later.countDown();
            }
            return List.of();
        }).when(bubble).getAllEntityRecords();
        return bubble;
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
        var health = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/health")).build();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!HTTP.send(health, HttpResponse.BodyHandlers.ofString()).body().contains("\"" + counter + "\":1")) {
            assertTrue(System.nanoTime() < deadline, "the client is registered");
            Thread.onSpinWait();
        }
        return socket;
    }

    @Test
    void entityStreamingSurvivesABroadcastThatThrows() throws Exception {
        var server = new EntityVisualizationServer(0);
        server.start();
        try {
            var socket = connect(server.port(), "clients");
            var later = new CountDownLatch(1);

            server.setBubble(failingOnce(later));

            assertTrue(later.await(10, TimeUnit.SECONDS), "the broadcast after the one that threw");
            socket.abort();
        } finally {
            server.stop();
        }
    }

    @Test
    void multiBubbleStreamingSurvivesABroadcastThatThrows() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        server.start();
        try {
            var socket = connect(server.port(), "entityClients");
            var later = new CountDownLatch(1);

            server.setBubbles(List.of(failingOnce(later)));

            assertTrue(later.await(10, TimeUnit.SECONDS), "the broadcast after the one that threw");
            socket.abort();
        } finally {
            server.stop();
        }
    }
}
